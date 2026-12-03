package br.oculodiag

import android.util.Log
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.RotatedRect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import org.opencv.videoio.VideoCapture
import org.opencv.videoio.Videoio
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// Tamanho do olho na posição atual das câmeras, em PIXELS: raio da íris ~54
// px, o mesmo nos dois modos (o GC0308 em 320×240 entrega o centro do sensor
// na mesma escala). Círculos fora da faixa são descartados; depois de ~15
// medidas boas a faixa se estreita em volta da íris real do paciente.
const val IRIS_R_PX = 54.0
val IRIS_R_RANGE = 0.70 to 1.35       // tolerância sobre o esperado: 38–73 px
val PUPIL_IRIS_RANGE = 0.12 to 0.72   // pupila / íris: ~1,4 a 8,4 mm numa íris de 11,7 mm
const val HVID_MM = 11.7              // diâmetro horizontal médio da íris (adulto)
const val PUPIL_MIN_CONF = 0.35

class PupilReading(
    val x: Double, val y: Double,      // centro da pupila (px do quadro analisado)
    val r: Double,                     // raio da pupila = semieixo MAIOR da elipse
    val ellipse: RotatedRect,          // para desenhar
    val iris: Triple<Double, Double, Double>,  // (cx, cy, raio) -- raio = mediana aprendida
    val ratio: Double,                 // diâmetro pupila / diâmetro íris
    val mm: Double,                    // estimativa: ratio × HVID_MM
    val conf: Double,                  // 0..1
)

private class Ring(val mean: Double, val px: IntArray)

/** (média, pixels) do anel r0..r1 em volta de (cx, cy), ou null. */
private fun diskMean(g: Gray, cx: Double, cy: Double, r0: Double, r1: Double): Ring? {
    val x0 = max(0, (cx - r1).toInt()); val x1 = min(g.w, (cx + r1).toInt() + 1)
    val y0 = max(0, (cy - r1).toInt()); val y1 = min(g.h, (cy + r1).toInt() + 1)
    if (x1 - x0 < 2 || y1 - y0 < 2) return null
    val a = r0 * r0; val b = r1 * r1
    var cnt = 0
    val buf = IntArray((x1 - x0) * (y1 - y0))
    var sum = 0L
    for (y in y0 until y1) {
        val dy = y - cy
        for (x in x0 until x1) {
            val dx = x - cx
            val d2 = dx * dx + dy * dy
            if (d2 >= a && d2 <= b) {
                val v = g[x, y]
                buf[cnt++] = v
                sum += v
            }
        }
    }
    if (cnt < 8) return null
    return Ring(sum.toDouble() / cnt, buf.copyOf(cnt))
}

/** Reflexo corneano dos LEDs IR dentro da íris: pele, pálpebra fechada e
 *  sobrancelha não têm. `base` = nível de cinza da íris. */
private fun hasGlint(g: Gray, x: Double, y: Double, r: Double, base: Double): Boolean {
    val inner = diskMean(g, x, y, 0.0, r * 0.85) ?: return false
    val thr = max(150.0, base + 70)
    val bright = inner.px.count { it >= thr }
    return bright > 0 && bright.toDouble() / inner.px.size < 0.05
}

private fun std(v: IntArray): Double {
    val m = v.average()
    var s = 0.0
    for (x in v) s += (x - m) * (x - m)
    return sqrt(s / v.size)
}

/**
 * Acha íris e pupila quadro a quadro (um por olho, guarda estado).
 *
 * 1. Íris: círculo de Hough só na faixa de tamanho esperada, mais escuro que
 *    a volta e com o reflexo dos LEDs dentro.
 * 2. Pupila: 'starburst' a partir de alguns pontos de partida dentro da íris;
 *    em cada raio, a borda escuro->claro mais forte na faixa possível; elipse
 *    nas bordas coerentes. Reflexos são apagados antes.
 * O raio da íris não muda: a mediana das medidas serve para estreitar a busca
 * e é a régua da pupila (mm = razão × 11,7 mm).
 */
class PupilTracker(irisRPx: Double = IRIS_R_PX) {
    private val rPrior = irisRPx
    private val irisR = ArrayDeque<Double>()
    private var prev: Triple<Double, Double, Double>? = null
    private var miss = 0

    val learned get() = irisR.size >= 15
    val rIris get() = if (learned) median(irisR.toDoubleArray()) else rPrior

    private fun findIris(g: Gray, gMat: Mat): Triple<Double, Double, Double>? {
        val r = rIris
        val (lo, hi) = if (learned) 0.85 to 1.18 else IRIS_R_RANGE
        val s = min(1.0, 36.0 / r)
        val scaled = Mat()
        if (s < 1) Imgproc.resize(gMat, scaled, Size(), s, s, Imgproc.INTER_AREA) else gMat.copyTo(scaled)
        val small = Mat()
        Imgproc.medianBlur(scaled, small, 5)
        scaled.release()
        val rs = r * s
        val circles = Mat()
        Imgproc.HoughCircles(small, circles, Imgproc.HOUGH_GRADIENT, 1.5, max(4.0, rs * 0.5), 60.0, 18.0,
            max(3, (rs * lo).toInt()), (rs * hi).toInt() + 1)
        val sg = Gray.of(small)
        small.release()
        var best: Triple<Double, Double, Double>? = null
        var bestSc = -1e9
        val nc = min(8, circles.cols())
        for (i in 0 until nc) {
            val c = circles.get(0, i) ?: continue
            val x = c[0]; val y = c[1]; val rr = c[2]
            val a = diskMean(sg, x, y, 0.0, rr * 0.85)
            val b = diskMean(sg, x, y, rr * 1.1, rr * 1.4)
            if (a == null || b == null || b.mean - a.mean < 6) continue
            if (!hasGlint(g, x / s, y / s, rr / s, a.mean)) continue
            var sc = b.mean - a.mean
            val p = prev
            if (p != null && miss < 15) sc -= 20 * hypot(x / s - p.first, y / s - p.second) / r
            if (sc > bestSc) {
                best = Triple(x / s, y / s, rr / s)
                bestSc = sc
            }
        }
        circles.release()
        return best
    }

    private class Fit(val px: Double, val py: Double, val rp: Double, val ell: RotatedRect, val conf: Double)

    private fun findPupil(g: Gray, gMat: Mat, iris: Triple<Double, Double, Double>): Fit? {
        val (icx, icy, ir) = iris
        val R = (ir * 0.95).toInt()
        val x0 = max(0, (icx - R).toInt()); val y0 = max(0, (icy - R).toInt())
        val x1 = min(g.w, (icx + R).toInt() + 1); val y1 = min(g.h, (icy + R).toInt() + 1)
        if (y1 - y0 < 12 || x1 - x0 < 12) return null
        val sub = gMat.submat(y0, y1, x0, x1)
        var crop = sub.clone()
        sub.release()
        val cw = x1 - x0; val ch = y1 - y0
        val cg = Gray.of(crop)
        // mediana do recorte (np.median)
        val hist = IntArray(256)
        for (b in cg.d) hist[b.toInt() and 0xFF]++
        val med = histMedian(hist, cg.d.size)
        val thr = max(200.0, med + 90)
        val glint = Mat.zeros(ch, cw, CvType.CV_8UC1)
        var anyGlint = false
        run {
            val gb = ByteArray(cw * ch)
            for (k in gb.indices) if ((cg.d[k].toInt() and 0xFF) >= thr) { gb[k] = 1; anyGlint = true }
            if (anyGlint) glint.put(0, 0, gb)
        }
        val seeds = mutableListOf<Pair<Double, Double>>()
        if (anyGlint) {
            Imgproc.dilate(glint, glint, Mat.ones(5, 5, CvType.CV_8UC1))
            val inp = Mat()
            Photo.inpaint(crop, glint, inp, 3.0, Photo.INPAINT_TELEA)
            crop.release()
            crop = inp
            val m = Imgproc.moments(glint, true)
            if (m.m00 > 0) seeds += (m.m10 / m.m00) to (m.m01 / m.m00)
        }
        val blur = Mat()
        Imgproc.GaussianBlur(crop, blur, Size(0.0, 0.0), max(1.0, ir * 0.025))
        val dark = Mat()
        Imgproc.GaussianBlur(crop, dark, Size(0.0, 0.0), max(1.5, ir * 0.08))
        crop.release()
        val cx = icx - x0; val cy = icy - y0
        // ponto mais escuro a até meia íris do centro
        val dg = Gray.of(dark)
        dark.release()
        var dminV = 256; var dmx = 0; var dmy = 0
        val lim = (0.5 * ir) * (0.5 * ir)
        for (y in 0 until ch) for (x in 0 until cw) {
            val v = if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= lim) dg[x, y] else 255
            if (v < dminV) { dminV = v; dmx = x; dmy = y }
        }
        val glintArg = if (anyGlint) glint else null
        val blurG = Gray.of(blur)
        var best: Fit? = null
        for (seed in listOf(dmx.toDouble() to dmy.toDouble(), cx to cy) + seeds) {
            val fit = fitPupil(blur, blurG, glintArg, seed, cx to cy, ir)
            if (fit != null && (best == null || fit.conf > best.conf)) best = fit
        }
        blur.release()
        glint.release()
        val b = best ?: return null
        val e = b.ell
        return Fit(b.px + x0, b.py + y0, b.rp,
            RotatedRect(Point(e.center.x + x0, e.center.y + y0), e.size, e.angle), b.conf)
    }

    private fun histMedian(hist: IntArray, n: Int): Double {
        fun kth(k: Int): Int {
            var acc = 0
            for (v in 0 until 256) {
                acc += hist[v]
                if (acc > k) return v
            }
            return 255
        }
        return if (n % 2 == 1) kth(n / 2).toDouble() else (kth(n / 2 - 1) + kth(n / 2)) / 2.0
    }

    /** Raios a partir do `seed`; raios cuja borda cai sobre um reflexo são
     *  ignorados. Elipse nas bordas coerentes, duas passadas (a 2ª parte do
     *  centro da 1ª elipse). */
    private fun fitPupil(blur: Mat, blurG: Gray, glint: Mat?, seed: Pair<Double, Double>,
                         center: Pair<Double, Double>, ir: Double): Fit? {
        var px = seed.first; var py = seed.second
        val rmin = max(2, (PUPIL_IRIS_RANGE.first * ir).toInt())
        val rmax = max(rmin + 3, (PUPIL_IRIS_RANGE.second * ir).toInt())
        val nAng = 64
        val W = rmax + 3
        val fl = Imgproc.WARP_POLAR_LINEAR + Imgproc.INTER_LINEAR + Imgproc.WARP_FILL_OUTLIERS
        var ell: RotatedRect? = null
        var inlCount = 0
        val pol = Mat()
        val pb = ByteArray(W * nAng)
        val idx = IntArray(nAng)
        val strength = DoubleArray(nAng)
        val good = BooleanArray(nAng)
        try {
            repeat(2) {
                Imgproc.warpPolar(blur, pol, Size(W.toDouble(), nAng.toDouble()), Point(px, py), W.toDouble(), fl)
                pol.get(0, 0, pb)
                for (a in 0 until nAng) {
                    var bi = 0
                    var bv = Double.NEGATIVE_INFINITY
                    // borda em cada raio: diferença central, só na faixa rmin..rmax-1
                    for (j in (rmin - 1) until (rmax - 1)) {
                        val d = (pb[a * W + j + 2].toInt() and 0xFF) - (pb[a * W + j].toInt() and 0xFF)
                        if (d > bv) { bv = d.toDouble(); bi = j - (rmin - 1) }
                    }
                    idx[a] = bi + rmin
                    strength[a] = bv
                }
                val thr = max(1.0, 0.35 * median(strength))
                for (a in 0 until nAng) good[a] = strength[a] > thr
                if (glint != null) {
                    val gp = Mat()
                    val g255 = Mat()
                    Core.multiply(glint, Scalar(255.0), g255)
                    Imgproc.warpPolar(g255, gp, Size(W.toDouble(), nAng.toDouble()), Point(px, py), W.toDouble(), fl)
                    g255.release()
                    val gb = ByteArray(W * nAng)
                    gp.get(0, 0, gb)
                    gp.release()
                    for (a in 0 until nAng) {
                        if (!good[a]) continue
                        val lo = max(idx[a] - 3, 0); val hi = min(idx[a] + 4, W)
                        for (j in lo until hi) if (gb[a * W + j].toInt() != 0) { good[a] = false; break }
                    }
                }
                val nGood = good.count { it }
                if (nGood < nAng * 0.3) return null
                val rmed = median(DoubleArray(nGood).also { arr ->
                    var k = 0
                    for (a in 0 until nAng) if (good[a]) arr[k++] = idx[a].toDouble()
                })
                val tol = max(2.0, 0.2 * rmed)
                val pts = ArrayList<Point>()
                for (a in 0 until nAng) {
                    if (good[a] && abs(idx[a] - rmed) <= tol) {
                        val ang = a * 2 * PI / nAng
                        pts += Point(px + idx[a] * cos(ang), py + idx[a] * sin(ang))
                    }
                }
                inlCount = pts.size
                if (inlCount < 10) return null
                val mp = MatOfPoint2f(*pts.toTypedArray())
                val e = Imgproc.fitEllipse(mp)
                mp.release()
                val a1 = e.size.width; val a2 = e.size.height
                if (!a1.isFinite() || !a2.isFinite() || min(a1, a2) < 0.6 * max(a1, a2)) return null
                px = e.center.x; py = e.center.y
                ell = e
            }
        } finally {
            pol.release()
        }
        val e = ell ?: return null
        val rp = max(e.size.width, e.size.height) / 2
        if (rp < PUPIL_IRIS_RANGE.first * ir || rp > PUPIL_IRIS_RANGE.second * ir) return null
        if (hypot(px - center.first, py - center.second) > 0.5 * ir) return null
        val a = diskMean(blurG, px, py, 0.0, rp * 0.7)
        val b = diskMean(blurG, px, py, rp * 1.15, rp * 1.45)
        if (a == null || b == null || b.mean - a.mean < 4) return null
        // contraste em relação ao ruído da íris: vale em imagem escura e clara
        val noise = max(1.5, std(b.px))
        val conf = inlCount.toDouble() / nAng * min(1.0, (b.mean - a.mean) / (2.5 * noise))
        return Fit(px, py, rp, e, conf)
    }

    fun update(img: Img): PupilReading? {
        val g = img.toGray()
        val gMat = g.toMat()
        try {
            var iris = findIris(g, gMat)
            val hough = iris != null
            val p0 = prev
            if (iris == null && p0 != null && miss < 10) {
                val a = diskMean(g, p0.first, p0.second, 0.0, p0.third * 0.85)
                if (a != null && hasGlint(g, p0.first, p0.second, p0.third, a.mean)) iris = p0
            }
            if (iris == null) {
                miss += 1
                return null
            }
            val p = findPupil(g, gMat, Triple(iris.first, iris.second, if (learned) rIris else iris.third))
            if (p == null || p.conf < PUPIL_MIN_CONF) {
                miss += 1
                return null
            }
            miss = 0
            prev = iris
            if (hough) {
                irisR.addLast(iris.third)
                while (irisR.size > 150) irisR.removeFirst()
            }
            val ir = if (learned) rIris else iris.third
            val ratio = p.rp / ir
            return PupilReading(p.px, p.py, p.rp, p.ell, Triple(iris.first, iris.second, ir), ratio,
                ratio * HVID_MM, p.conf)
        } finally {
            gMat.release()
        }
    }
}

private val ORANGE = Scalar(40.0, 160.0, 255.0)

/** Desenha íris (verde), pupila (laranja) e o diâmetro na Mat BGR `img`. */
fun drawPupil(img: Mat, rd: PupilReading?, label: Boolean = true): Mat {
    val h = img.rows(); val w = img.cols()
    val s = max(1, (min(h, w) / 240.0).roundToInt())
    if (rd != null) {
        val (ix, iy, ir) = rd.iris
        Imgproc.circle(img, Point(ix, iy), ir.toInt(), Scalar(90.0, 200.0, 90.0), s, Imgproc.LINE_AA)
        Imgproc.ellipse(img, rd.ellipse, ORANGE, s, Imgproc.LINE_AA)
        Imgproc.drawMarker(img, Point(rd.x, rd.y), ORANGE, Imgproc.MARKER_CROSS, 6 * s, s)
    }
    if (label) {
        val txt = if (rd != null) fmt("pupila %.1f mm  P/I %.2f", rd.mm, rd.ratio) else "pupila --"
        val fs = 0.42 * max(1.0, min(h, w) / 240.0)
        Imgproc.putText(img, txt, Point(6.0, h - 8.0), Imgproc.FONT_HERSHEY_SIMPLEX, fs, Scalar(0.0, 0.0, 0.0), 3 * s, Imgproc.LINE_AA)
        Imgproc.putText(img, txt, Point(6.0, h - 8.0), Imgproc.FONT_HERSHEY_SIMPLEX, fs,
            if (rd != null) ORANGE else Scalar(170.0, 170.0, 170.0), s, Imgproc.LINE_AA)
    }
    return img
}

/** Mede a pupila de uma câmera ao vivo numa thread própria. Pega sempre o
 *  quadro mais recente e pula os que chegam enquanto está ocupada (nunca
 *  atrasa a captura nem a gravação). `maxHz` limita o uso de CPU.
 *  `onReading(frame, leitura)` é chamado na thread do monitor. */
class PupilMonitor(val cam: Camera, private val maxHz: Double = 30.0,
                   private val onReading: ((Frame, PupilReading?) -> Unit)? = null) {
    @Volatile var latest: Pair<Frame, PupilReading?>? = null
    private val tracker = PupilTracker()   // um só: o olho tem o mesmo tamanho nos dois modos
    @Volatile private var slot: Frame? = null
    private val lock = Object()
    @Volatile private var running = true
    private val listener: (Frame) -> Unit = { fr ->
        slot = fr
        synchronized(lock) { lock.notifyAll() }
    }
    private val thread = Thread({ run() }, "pupila-${cam.eye}").apply { isDaemon = true }

    init {
        cam.listeners.add(listener)
        thread.start()
    }

    private fun run() {
        var lastN = -1
        var lastFr: Frame? = null
        while (running) {
            val fr = slot
            if (fr == null || fr === lastFr) {
                synchronized(lock) { lock.wait(250) }
                continue
            }
            lastFr = fr
            lastN = fr.n
            val t0 = monotonic()
            val rd = try {
                tracker.update(fr.img)
            } catch (ex: Exception) {
                Log.w("OculoDiag", "[pupila ${cam.eye}] $ex")
                null
            }
            latest = fr to rd
            onReading?.invoke(fr, rd)
            val wait = 1.0 / maxHz - (monotonic() - t0)
            if (wait > 0) Thread.sleep((wait * 1000).toLong())
        }
    }

    fun reading(maxAge: Double = 0.5): PupilReading? {
        val lt = latest ?: return null
        if (monotonic() - lt.first.t > maxAge) return null
        return lt.second
    }

    fun stop() {
        running = false
        cam.listeners.remove(listener)
        synchronized(lock) { lock.notifyAll() }
    }
}

fun openAvi(path: File): VideoCapture {
    var cap = VideoCapture(path.absolutePath, Videoio.CAP_OPENCV_MJPEG)
    if (!cap.isOpened) {
        cap.release()
        cap = VideoCapture(path.absolutePath)
    }
    return cap
}

/** Mede a pupila em todos os quadros de um vídeo: uma leitura (ou null) por quadro. */
fun analyzePupilVideo(path: File, total: Int = 0, progress: ((Double) -> Unit)? = null): List<PupilReading?> {
    val cap = openAvi(path)
    val tr = PupilTracker()
    val out = ArrayList<PupilReading?>()
    val m = Mat()
    while (cap.read(m) && !m.empty()) {
        out += tr.update(Img.of(m))
        if (progress != null && total > 0 && out.size % 50 == 0) progress(out.size.toDouble() / total)
    }
    m.release()
    cap.release()
    return out
}

// ════════════════════════════════════════════════════════════════════════
//  Avaliação da pupila (tela 4)
// ════════════════════════════════════════════════════════════════════════

class PupilSample(val t: Double, val mm: Double, val ratio: Double, val diamPx: Double, val irisPx: Double, val conf: Double)

class Extreme(val mm: Double, val ratio: Double, val t: Double, val frame: Frame, val reading: PupilReading)

class PupilSnapshot(
    val series: Map<String, List<PupilSample>>,
    val extremes: Map<String, Map<String, Extreme?>>,
    val duracao: Double,
)

val PUPIL_EXTREMES = listOf(
    Triple("max", "Maior pupila", "menos luz · midríase"),
    Triple("min", "Menor pupila", "mais luz · miose"),
)

/** Estado de uma avaliação de pupila: série de medidas e, por olho, o maior e
 *  o menor diâmetro com a foto. Um extremo só é aceito pela MEDIANA das
 *  últimas medidas (~0,2 s), não por um quadro isolado. A foto guardada é a
 *  do quadro cuja medida está mais perto dessa mediana. */
class PupilExam {
    companion object {
        const val WINDOW = 5
        const val MIN_CONF = 0.5
    }

    private val lock = Object()
    private val series = EYES.associateWith { ArrayList<PupilSample>() }
    private val extremes = EYES.associateWith { mutableMapOf<String, Extreme?>("max" to null, "min" to null) }
    private val recent = EYES.associateWith { ArrayDeque<Triple<Double, Frame, PupilReading>>() }
    val t0 = monotonic()
    @Volatile var tEnd: Double? = null
        private set
    @Volatile var changed = 0       // conta trocas de extremo (a tela redesenha)
        private set

    val duration get() = (tEnd ?: monotonic()) - t0

    fun add(eye: String, fr: Frame, rd: PupilReading?) {
        if (tEnd != null) return
        val t = fr.t - t0
        synchronized(lock) {
            val rec = recent.getValue(eye)
            if (rd == null || rd.conf < MIN_CONF) {
                rec.clear()    // piscada / perda: recomeça a janela
                return
            }
            series.getValue(eye) += PupilSample(t, rd.mm, rd.ratio, 2 * rd.r, 2 * rd.iris.third, rd.conf)
            rec.addLast(Triple(t, fr, rd))
            while (rec.size > WINDOW) rec.removeFirst()
            if (rec.size < WINDOW) return
            val med = median(rec.map { it.third.mm }.toDoubleArray())
            val near = rec.minBy { abs(it.third.mm - med) }
            for (kind in listOf("max", "min")) {
                val cur = extremes.getValue(eye)[kind]
                if (cur == null || (if (kind == "max") med > cur.mm else med < cur.mm)) {
                    // sem o quadro inteiro: só a imagem recortada interessa
                    val f = near.second
                    extremes.getValue(eye)[kind] = Extreme(med, med / HVID_MM, near.first,
                        Frame(f.img, f.t, f.tDrv, f.n), near.third)
                    changed += 1
                }
            }
        }
    }

    fun finish() {
        tEnd = monotonic()
    }

    fun snapshot(): PupilSnapshot = synchronized(lock) {
        PupilSnapshot(series.mapValues { it.value.toList() }, extremes.mapValues { it.value.toMap() }, duration)
    }
}
