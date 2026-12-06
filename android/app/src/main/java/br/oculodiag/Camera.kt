package br.oculodiag

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Display
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.ProcessLifecycleOwner
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size as CvSize
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

class Frame(
    val img: Img,          // já rotacionada/espelhada/recortada (vista do examinador)
    val t: Double,         // monotonic() na chegada do quadro
    val tDrv: Double,      // instante em que o último pacote USB chegou (NaN se indisponível)
    val n: Int,            // contador de quadros da câmera
    val full: Img? = null, // quadro inteiro antes do recorte (só para a tela de recorte)
)

/** Origem dos quadros de uma câmera. `sink` recebe uma Mat BGR (quem recebe
 *  libera), o instante de chegada e o do driver, em segundos monotônicos. */
interface FrameSource {
    val note: String
    fun start(w: Int, h: Int, fps: Int, sink: (Mat, Double, Double) -> Unit): String?
    fun close()
}

// ── câmeras UVC pelo USB (libuvc) ──────────────────────────────────────

interface UvcCallback {
    fun onFrame(jpeg: ByteArray, tArrivalNs: Long, tDrvNs: Long, seq: Int)
}

object UvcNative {
    init {
        System.loadLibrary("oculouvc")
    }

    @JvmStatic external fun open(fd: Int): Long
    @JvmStatic external fun start(handle: Long, w: Int, h: Int, fps: Int, cb: UvcCallback): Int
    @JvmStatic external fun stop(handle: Long)
    @JvmStatic external fun close(handle: Long)
    @JvmStatic external fun describe(handle: Long): String
    @JvmStatic external fun strerror(code: Int): String
}

fun isUvc(dev: UsbDevice): Boolean =
    (0 until dev.interfaceCount).any { dev.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }

class UvcSource(private val ctx: Context, private val dev: UsbDevice) : FrameSource {
    override var note = ""
        private set
    var modes = ""
        private set
    private var conn: UsbDeviceConnection? = null
    private var handle = 0L

    override fun start(w: Int, h: Int, fps: Int, sink: (Mat, Double, Double) -> Unit): String? {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!um.hasPermission(dev)) return "sem permissão USB"
        val c = um.openDevice(dev) ?: return "não abriu (USB)"
        conn = c
        // tira o driver do sistema (Android 14+ tem uvcvideo) das interfaces de vídeo
        for (i in 0 until dev.interfaceCount) {
            val itf = dev.getInterface(i)
            if (itf.interfaceClass == UsbConstants.USB_CLASS_VIDEO) c.claimInterface(itf, true)
        }
        handle = UvcNative.open(c.fileDescriptor)
        if (handle == 0L) return "não abriu (libuvc)"
        modes = UvcNative.describe(handle)
        val cb = object : UvcCallback {
            override fun onFrame(jpeg: ByteArray, tArrivalNs: Long, tDrvNs: Long, seq: Int) {
                val buf = Mat(1, jpeg.size, CvType.CV_8UC1)
                buf.put(0, 0, jpeg)
                val img = Imgcodecs.imdecode(buf, Imgcodecs.IMREAD_COLOR)
                buf.release()
                if (img.empty()) {
                    img.release()
                    return
                }
                sink(img, tArrivalNs / 1e9, tDrvNs / 1e9)
            }
        }
        val r = UvcNative.start(handle, w, h, fps, cb)
        if (r < 0) {
            return if (r == -51) "a câmera não tem ${w}×$h MJPEG (tem: ${modes.ifEmpty { "?" }})"
            else "falhou: ${UvcNative.strerror(r)}"
        }
        note = if (fps > 0 && r != fps) "a câmera usa $r fps nesse modo (pedido $fps)" else ""
        return null
    }

    override fun close() {
        if (handle != 0L) {
            try {
                UvcNative.close(handle)
            } catch (ex: Throwable) {
                Log.w("OculoDiag", "uvc close: $ex")
            }
            handle = 0L
        }
        conn?.close()
        conn = null
    }
}

// ── câmera do próprio aparelho (CameraX) ──────────────────────────────

class PhoneSource(private val ctx: Context, private val back: Boolean) : FrameSource {
    override val note = ""
    private val exec = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null

    private fun onMain(fn: () -> Unit) {
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        Handler(Looper.getMainLooper()).post {
            try {
                fn()
            } catch (ex: Throwable) {
                err = ex
            }
            latch.countDown()
        }
        latch.await(10, TimeUnit.SECONDS)
        err?.let { throw it }
    }

    override fun start(w: Int, h: Int, fps: Int, sink: (Mat, Double, Double) -> Unit): String? {
        val p = try {
            ProcessCameraProvider.getInstance(ctx).get(10, TimeUnit.SECONDS)
        } catch (ex: Exception) {
            return "câmera do aparelho indisponível"
        }
        provider = p
        val selector = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val has = try {
            p.hasCamera(selector)
        } catch (_: Exception) {
            false
        }
        if (!has) return "o aparelho não tem essa câmera"
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
        val a = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(w, h), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
            )
            .setTargetRotation(rot)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        a.setAnalyzer(exec) { proxy ->
            val t = monotonic()
            try {
                sink(toBgr(proxy), t, Double.NaN)
            } catch (ex: Exception) {
                Log.w("OculoDiag", "câmera do aparelho: $ex")
            } finally {
                proxy.close()
            }
        }
        analysis = a
        return try {
            onMain { p.bindToLifecycle(ProcessLifecycleOwner.get(), selector, a) }
            null
        } catch (ex: Throwable) {
            "falhou: ${ex.message}"
        }
    }

    private fun toBgr(proxy: ImageProxy): Mat {
        val plane = proxy.planes[0]
        val buf = plane.buffer
        buf.rewind()
        val w = proxy.width
        val h = proxy.height
        val rs = plane.rowStride
        val bytes = ByteArray(w * h * 4)
        if (rs == w * 4) {
            buf.get(bytes, 0, bytes.size)
        } else {
            for (y in 0 until h) {
                buf.position(y * rs)
                buf.get(bytes, y * w * 4, w * 4)
            }
        }
        val rgba = Mat(h, w, CvType.CV_8UC4)
        rgba.put(0, 0, bytes)
        val bgr = Mat()
        Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
        rgba.release()
        val code = when (proxy.imageInfo.rotationDegrees) {
            90 -> Core.ROTATE_90_CLOCKWISE
            180 -> Core.ROTATE_180
            270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> -1
        }
        if (code < 0) return bgr
        val out = Mat()
        Core.rotate(bgr, out, code)
        bgr.release()
        return out
    }

    override fun close() {
        val a = analysis ?: return
        try {
            onMain { provider?.unbind(a) }
        } catch (_: Throwable) {
        }
        a.clearAnalyzer()
        analysis = null
        exec.shutdown()
    }
}

// ── olho sintético (modo simulação) ───────────────────────────────────

/** Imita uma câmera com um olho sintético. `target` é ajustado pela tela de
 *  motilidade; null = sacadas aleatórias. O movimento é conjugado. Uma
 *  "lanterna" alterna em ciclos de 9 s (escuro, câmera par, câmera ímpar): o
 *  olho iluminado fica mais claro e as DUAS pupilas contraem, menos quando a
 *  luz está no olho da câmera par (simula DPAR nesse olho). `scene` (câmera
 *  extra) desenha um rosto. */
class SimSource(private val index: Int, private val scene: Boolean) : FrameSource {
    companion object {
        @Volatile var target: Pair<Double, Double>? = null
        @Volatile private var goal = 0.0 to 0.0
        @Volatile private var nextSacc = 0.0
    }

    override val note = ""
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun start(w: Int, h: Int, fps: Int, sink: (Mat, Double, Double) -> Unit): String? {
        val rate = if (fps > 0) fps.toDouble() else 30.0
        running = true
        thread = Thread({ loop(w, h, rate, sink) }, "sim-$index").apply { isDaemon = true; start() }
        return null
    }

    private fun loop(w: Int, h: Int, fps: Double, sink: (Mat, Double, Double) -> Unit) {
        val rng = Random(index.toLong())
        val noise = List(5) { Mat(h, w, CvType.CV_8UC3).also { m -> Core.randu(m, 0.0, 14.0) } }
        // olho: mesmo tamanho em pixels nos dois modos, como o GC0308; o rosto escala
        val s = if (scene) h / 240.0 else 1.0
        val mask = Mat.zeros(h, w, CvType.CV_8UC1)
        Imgproc.ellipse(mask, Point(w / 2.0, h / 2.0), CvSize(125 * s, 68 * s), 0.0, 0.0, 360.0, Scalar(255.0), -1)
        var tNext = monotonic()
        var tLast = tNext
        var gx = 0.0
        var gy = 0.0
        var k = 0
        var prS = 22.0
        while (running) {
            var now = monotonic()
            if (tNext > now) Thread.sleep(((tNext - now) * 1000).toLong().coerceAtLeast(0))
            now = monotonic()
            tNext = max(tNext + 1.0 / fps, now - 0.05)
            val dt = now - tLast
            tLast = now
            val g = target ?: run {
                if (now >= nextSacc) {
                    goal = (rng.nextDouble() * 1.8 - 0.9) to (rng.nextDouble() * 1.2 - 0.6)
                    nextSacc = now + 0.5 + rng.nextDouble() * 0.7
                }
                goal
            }
            val a = 1.0 - exp(-dt / 0.015)
            gx += (g.first - gx) * a
            gy += (g.second - gy) * a

            val img: Mat
            if (scene) {
                img = Mat(h, w, CvType.CV_8UC3, Scalar(48.0, 48.0, 48.0))
                val cx = w / 2.0 + 10 * s * sin(now / 3)
                val cy = h / 2.0
                Imgproc.ellipse(img, Point(cx, cy), CvSize(80 * s, 105 * s), 0.0, 0.0, 360.0, gray(150), -1, Imgproc.LINE_AA)
                for (sx in listOf(-1, 1)) {
                    val ex = cx + sx * 34 * s
                    val ey = cy - 18 * s
                    Imgproc.ellipse(img, Point(ex, ey), CvSize(18 * s, 9 * s), 0.0, 0.0, 360.0, gray(215), -1, Imgproc.LINE_AA)
                    Imgproc.circle(img, Point(ex + gx * 9 * s, ey + gy * 4 * s), (6 * s).toInt(), gray(40), -1)
                }
                Imgproc.ellipse(img, Point(cx, cy + 48 * s), CvSize(24 * s, 8 * s), 0.0, 0.0, 180.0, gray(90), 2, Imgproc.LINE_AA)
            } else {
                val eye = Mat(h, w, CvType.CV_8UC3, gray(200))
                val ix = w / 2.0 + gx * 60 * s
                val iy = h / 2.0 + gy * 34 * s
                val lit = listOf(-1, 0, 1)[((now / 3.0).toLong() % 3).toInt()]   // -1 = escuro
                val drive = when (lit) { 0 -> 0.55; 1 -> 1.0; else -> 0.0 }      // câmera par: resposta menor (DPAR)
                prS += (22.0 * (1 - 0.5 * drive) - prS) * (1.0 - exp(-dt / 0.45))
                val pr = prS * s
                Imgproc.circle(eye, Point(ix, iy), (54 * s).toInt(), gray(92), -1, Imgproc.LINE_AA)
                Imgproc.circle(eye, Point(ix, iy), pr.toInt(), gray(28), -1, Imgproc.LINE_AA)
                Imgproc.circle(eye, Point(ix + 9 * s, iy - 9 * s), max(2, (4 * s).toInt()), gray(250), -1, Imgproc.LINE_AA)
                img = Mat(h, w, CvType.CV_8UC3, gray(62))
                eye.copyTo(img, mask)
                eye.release()
                img.convertTo(img, -1, if (lit == index % 2) 1.25 else 0.8, 0.0)
            }
            Core.add(img, noise[k % noise.size], img)
            k++
            Imgproc.putText(img, "SIM #$index", Point(8 * s, 22 * s), Imgproc.FONT_HERSHEY_SIMPLEX,
                0.5 * s, gray(170), 1, Imgproc.LINE_AA)
            sink(img, monotonic(), Double.NaN)
        }
        noise.forEach { it.release() }
        mask.release()
    }

    private fun gray(v: Int) = Scalar(v.toDouble(), v.toDouble(), v.toDouble())

    override fun close() {
        running = false
        thread?.join(2000)
        thread = null
    }
}

// ════════════════════════════════════════════════════════════════════════
//  Uma câmera
// ════════════════════════════════════════════════════════════════════════

/** Uma câmera. Cada quadro recebe o instante de chegada e é entregue a) como
 *  `latest` para a interface e b) aos `listeners` (o gravador), sem perder
 *  quadros. Os quadros chegam na thread da fonte (uma por câmera). */
class Camera(@Volatile var eye: String) {
    @Volatile var source: FrameSource? = null
    @Volatile var latest: Frame? = null
    val listeners = CopyOnWriteArrayList<(Frame) -> Unit>()
    @Volatile var rotation = 0
    @Volatile var flip = false
    @Volatile var roi: DoubleArray? = null      // [x, y, w, h] em frações do sensor, ou null
    @Volatile var index: Int? = null
    @Volatile var modeKey: String? = null
    @Volatile var status = "fechada"
    @Volatile var note = ""
    @Volatile private var running = false
    private var n = 0
    private val times = ArrayDeque<Double>()

    /** Bloqueante (chamar fora da thread da interface). */
    fun open(entry: CamEntry?, modeKey: String, make: (CamEntry) -> FrameSource): Boolean {
        close()
        index = entry?.index
        this.modeKey = modeKey
        if (entry == null) {
            status = "sem câmera"
            return false
        }
        status = "abrindo"
        val m = MODES.getValue(modeKey)
        // 1a tentativa pede o FPS; se a câmera não entregar, reabre sem pedir.
        for (setFps in listOf(true, false)) {
            val src = make(entry)
            val first = CountDownLatch(1)
            n = 0
            synchronized(times) { times.clear() }
            running = true
            val err = try {
                src.start(m.w, m.h, if (setFps) m.fps else 0) { mat, t, tDrv ->
                    first.countDown()
                    deliver(mat, t, tDrv)
                }
            } catch (ex: Throwable) {
                "falhou: ${ex.message}"
            }
            if (err != null) {
                running = false
                src.close()
                status = if (err.startsWith("falhou")) err else "falhou: $err"
                note = err
                return false
            }
            if (first.await(3, TimeUnit.SECONDS)) {
                source = src
                note = if (setFps) src.note else "a câmera recusou o pedido de FPS"
                status = "ok"
                return true
            }
            running = false
            src.close()
        }
        note = "abriu mas não entrega quadros"
        status = "falhou: $note"
        return false
    }

    fun close() {
        running = false
        source?.let {
            try {
                it.close()
            } catch (ex: Throwable) {
                Log.w("OculoDiag", "[$eye] close: $ex")
            }
        }
        source = null
        latest = null
        synchronized(times) { times.clear() }
        status = "fechada"
    }

    private fun orient(img: Mat): Mat {
        var cur = img
        val code = when (Math.floorMod(rotation, 360)) {
            90 -> Core.ROTATE_90_CLOCKWISE
            180 -> Core.ROTATE_180
            270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> -1
        }
        if (code >= 0) {
            val out = Mat()
            Core.rotate(cur, out, code)
            cur.release()
            cur = out
        }
        if (flip) Core.flip(cur, cur, 1)
        return cur
    }

    private fun deliver(mat: Mat, t: Double, tDrv: Double) {
        if (!running) {
            mat.release()
            return
        }
        val o = orient(mat)
        val full = Img.of(o)
        val px = roiPixels(roiToFrame(roi, modeKey), full.w, full.h)
        val img = if (px == null) full else {
            val sub = o.submat(px[1], px[3], px[0], px[2])
            Img.of(sub).also { sub.release() }
        }
        o.release()
        n += 1
        val fr = Frame(img, t, tDrv, n, full)
        latest = fr
        synchronized(times) {
            times.addLast(t)
            while (times.size > 300) times.removeFirst()
        }
        for (cb in listeners) {
            try {
                cb(fr)
            } catch (ex: Exception) {
                Log.w("OculoDiag", "[$eye] listener: $ex")
            }
        }
    }

    val fps: Double
        get() {
            val now = monotonic()
            val ts = synchronized(times) { times.filter { now - it < 1.5 } }
            if (ts.size < 3 || ts.last() - ts.first() <= 0) return 0.0
            return (ts.size - 1) / (ts.last() - ts.first())
        }

    /** Status com "sem sinal" quando os quadros pararam (cabo, hub, energia). */
    val statusNow: String
        get() {
            val fr = latest
            if (status == "ok" && (fr == null || monotonic() - fr.t > 1.5)) return "sem sinal"
            return status
        }

    val ok: Boolean get() = statusNow == "ok" && latest != null
}
