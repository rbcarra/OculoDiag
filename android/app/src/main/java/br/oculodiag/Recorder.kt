package br.oculodiag

import org.json.JSONObject
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.videoio.VideoWriter
import org.opencv.videoio.Videoio
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Reescreve a taxa no cabeçalho do AVI. O FPS real só é conhecido no fim;
 *  gravar o vídeo com o FPS medido faz ele tocar em TEMPO REAL. */
fun patchAviFps(path: File, fps: Double): Boolean {
    if (fps <= 0 || !path.exists()) return false
    RandomAccessFile(path, "rw").use { f ->
        val head = ByteArray(min(f.length(), 1L shl 16).toInt())
        f.readFully(head)
        fun find(tag: String, from: Int = 0): Int {
            val t = tag.toByteArray()
            outer@ for (i in from..head.size - t.size) {
                for (k in t.indices) if (head[i + k] != t[k]) continue@outer
                return i
            }
            return -1
        }
        fun le(vararg v: Int) = ByteBuffer.allocate(4 * v.size).order(ByteOrder.LITTLE_ENDIAN)
            .apply { v.forEach { putInt(it) } }.array()
        val i = find("avih")
        if (i < 0) return false
        f.seek(i + 8L)
        f.write(le((1e6 / fps).roundToInt()))
        var j = find("strh")
        while (j >= 0) {
            if (String(head, j + 8, 4, Charsets.US_ASCII) == "vids") {
                f.seek(j + 8L + 20)    // dwScale, dwRate
                f.write(le(1000, (fps * 1000).roundToInt()))
                break
            }
            j = find("strh", j + 4)
        }
    }
    return true
}

/** Gravador AVI embutido do OpenCV (MJPEG): igual em qualquer sistema e com
 *  o layout de cabeçalho conhecido (patchAviFps). */
fun newWriter(path: File, fps: Double, w: Int, h: Int): VideoWriter =
    VideoWriter(path.absolutePath, Videoio.CAP_OPENCV_MJPEG, VideoWriter.fourcc('M', 'J', 'P', 'G'),
        fps, Size(w.toDouble(), h.toDouble()), true)

// ── câmera lenta ─────────────────────────────────────────────────────
const val SLOW_FACTOR = 3          // câmera lenta: toca a 1/3 da velocidade real
const val SLOW_MIN_FPS = 30.0      // ... só quando a gravação passou de 30 fps

// Fonte Hershey do OpenCV: só ASCII (sem acentos)
fun slowCaption(recFps: Double) =
    "CAMERA LENTA - 1/$SLOW_FACTOR da velocidade real (gravado a ${recFps.roundToInt()} fps)"

/** Nova imagem = `frame` + uma faixa ABAIXO com o texto (não cobre o olho). */
fun addCaptionBand(frame: Mat, text: String, s: Double): Mat {
    var bh = max(26, (32 * s).roundToInt())
    bh += bh % 2
    val band = Mat(bh, frame.cols(), CvType.CV_8UC3, Scalar(0.0, 0.0, 0.0))
    Imgproc.rectangle(band, Point(0.0, 0.0), Point(frame.cols().toDouble(), 1.0), Scalar(0.0, 165.0, 255.0), -1)
    var scale = max(0.42, 0.6 * s)
    val base = IntArray(1)
    var sz = Imgproc.getTextSize(text, Imgproc.FONT_HERSHEY_SIMPLEX, scale, 1, base)
    if (sz.width > frame.cols() - 12) {          // vídeo estreito: encolhe o texto
        scale *= (frame.cols() - 12) / sz.width
        sz = Imgproc.getTextSize(text, Imgproc.FONT_HERSHEY_SIMPLEX, scale, 1, base)
    }
    Imgproc.putText(band, text, Point(6.0, ((bh + sz.height) / 2 + 1).toDouble()), Imgproc.FONT_HERSHEY_SIMPLEX,
        scale, Scalar(0.0, 200.0, 255.0), 1, Imgproc.LINE_AA)
    val out = Mat()
    Core.vconcat(listOf(frame, band), out)
    band.release()
    return out
}

/** Faixa ABAIXO da imagem com a anotação do examinador (ex. "Dix-Hallpike para
 *  direita"). Desenhada com o Canvas do Android por causa dos acentos (a fonte
 *  Hershey do OpenCV é só ASCII). Altura par (o H.264 exige). */
fun noteBand(text: String, width: Int, s: Double): Mat {
    var bh = max(30, (40 * s).roundToInt())
    bh += bh % 2
    val bmp = android.graphics.Bitmap.createBitmap(width, bh, android.graphics.Bitmap.Config.ARGB_8888)
    val cv = android.graphics.Canvas(bmp)
    cv.drawColor(android.graphics.Color.BLACK)
    val line = android.graphics.Paint().apply { color = android.graphics.Color.rgb(76, 141, 255) }
    cv.drawRect(0f, 0f, width.toFloat(), 2f, line)
    if (text.isNotEmpty()) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            textSize = bh * 0.55f
        }
        while (paint.textSize > 9f && paint.measureText(text) > width - 16) paint.textSize -= 1f
        val fm = paint.fontMetrics
        cv.drawText(text, 8f, bh / 2f + 1f - (fm.ascent + fm.descent) / 2f, paint)
    }
    val rgba = Mat()
    org.opencv.android.Utils.bitmapToMat(bmp, rgba)
    bmp.recycle()
    val bgr = Mat()
    Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
    rgba.release()
    return bgr
}

class Row(val ncam: Int, val t: Double, val tDrv: Double, val seg: Int)

/** Codifica os quadros de um olho numa thread própria, para a captura nunca
 *  esperar o disco. A fila é limitada em bytes (o Android tem bem menos
 *  memória que um PC): passou do limite, o quadro é contado como perdido. */
class EyeWriter(val path: File, private val headerFps: Double) {
    private class Item(val fr: Frame, val seg: Int)

    private val q = LinkedBlockingQueue<Any>()
    private val queued = AtomicLong(0)
    val rows = ArrayList<Row>()
    @Volatile var count = 0
        private set
    @Volatile var dropped = 0
    var size: Pair<Int, Int>? = null
        private set
    var error: String? = null
        private set
    private var writer: VideoWriter? = null
    private val thread = Thread({ run() }, "grava-${path.name}").apply { isDaemon = true; start() }

    companion object {
        const val QUEUE_BYTES = 64L shl 20
        private val END = Any()
    }

    fun put(fr: Frame, seg: Int) {
        if (queued.get() > QUEUE_BYTES) {
            dropped += 1
            return
        }
        queued.addAndGet(fr.img.bytes.toLong())
        q.put(Item(Frame(fr.img, fr.t, fr.tDrv, fr.n), seg))   // sem o quadro inteiro
    }

    private fun run() {
        while (true) {
            val it = q.take()
            if (it === END) break
            val item = it as Item
            val img = item.fr.img
            queued.addAndGet(-img.bytes.toLong())
            if (writer == null && error == null) {
                size = img.w to img.h
                val wr = newWriter(path, headerFps, img.w, img.h)
                if (wr.isOpened) writer = wr else {
                    error = "não foi possível criar ${path.name}"
                    wr.release()
                }
            }
            val wr = writer
            if (wr == null || (img.w to img.h) != size) {
                dropped += 1
                continue
            }
            val m = img.toMat()
            wr.write(m)
            m.release()
            rows += Row(item.fr.n, item.fr.t, item.fr.tDrv, item.seg)
            count = rows.size
        }
        writer?.release()
    }

    fun finish() {
        q.put(END)
        thread.join()
    }
}

class Stream(val label: String, val path: File, val ts: List<Double>, val pupil: List<PupilReading?>?)

/** Vídeo com os streams lado a lado (ex. OD | OE | extra). O 1º stream é a
 *  referência de tempo: cada quadro dele é pareado com o quadro mais próximo
 *  no tempo de cada um dos outros (as câmeras não são sincronizadas por
 *  hardware; a extra, mais lenta, repete quadros). Altura = a do 1º stream. */
/** `outputs`: (arquivo, legenda ou null). Os mesmos quadros vão para todas as
 *  saídas; a legenda vai numa faixa abaixo da imagem (versão em câmera lenta). */
/** `notes`: (t, texto) -- anotação vigente em cada instante, numa faixa logo
 *  abaixo da imagem (todos os quadros ganham a faixa, vazia quando não há
 *  texto, para o tamanho do vídeo não mudar). */
fun buildSideBySide(streams: List<Stream>, outputs: List<Pair<File, String?>>, fps: Double, t0: Double,
                    notes: List<Pair<Double, String>> = emptyList(), progress: ((Double) -> Unit)? = null): Int {
    val sortedNotes = notes.sortedBy { it.first }
    val withNotes = sortedNotes.any { it.second.isNotEmpty() }
    val bands = HashMap<String, Mat>()
    val caps = streams.map { openAvi(it.path) }
    val cur = arrayOfNulls<Mat>(streams.size)
    val idx = IntArray(streams.size)
    var n = 0
    var writers: List<VideoWriter>? = null
    try {
        for (k in 1 until streams.size) {
            val m = Mat()
            if (!caps[k].read(m) || m.empty()) return 0
            cur[k] = m
        }
        val ref = streams[0].ts
        val total = max(1, ref.size)
        for ((i, t) in ref.withIndex()) {
            val m0 = Mat()
            if (!caps[0].read(m0) || m0.empty()) {
                m0.release()
                break
            }
            cur[0]?.release()
            cur[0] = m0
            idx[0] = i
            for (k in 1 until streams.size) {
                val ts = streams[k].ts
                while (idx[k] + 1 < ts.size && abs(ts[idx[k] + 1] - t) <= abs(ts[idx[k]] - t)) {
                    val m = Mat()
                    if (!caps[k].read(m) || m.empty()) {
                        m.release()
                        break
                    }
                    idx[k] += 1
                    cur[k]?.release()
                    cur[k] = m
                }
            }
            val H = cur[0]!!.rows()
            val s = max(0.4, H / 480.0)
            val tiles = ArrayList<Mat>()
            val xs = ArrayList<Int>()
            var x = 0
            for ((k, st) in streams.withIndex()) {
                var img = cur[k]!!.clone()
                if (st.pupil != null) drawPupil(img, st.pupil.getOrNull(idx[k]))
                if (img.rows() != H) {
                    val r = Mat()
                    Imgproc.resize(img, r, Size((img.cols() * H / img.rows()).toDouble(), H.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                    img.release()
                    img = r
                }
                if (tiles.isNotEmpty()) {
                    tiles += Mat(H, 4, CvType.CV_8UC3, Scalar(40.0, 40.0, 40.0))
                    x += 4
                }
                xs += x
                tiles += img
                x += img.cols()
            }
            var frame = Mat()
            Core.hconcat(tiles, frame)
            tiles.forEach { it.release() }
            for ((st, xx) in streams.zip(xs)) {
                Imgproc.putText(frame, st.label, Point(xx + 6.0, (20 * s + 4).toInt().toDouble()),
                    Imgproc.FONT_HERSHEY_SIMPLEX, 0.6 * s, Scalar(255.0, 255.0, 255.0), max(1, (2 * s).toInt()), Imgproc.LINE_AA)
            }
            Imgproc.putText(frame, fmt("%8.3f s", t - t0), Point(frame.cols() - (125 * s).toInt().toDouble(), H - 8.0),
                Imgproc.FONT_HERSHEY_SIMPLEX, 0.5 * s, Scalar(220.0, 220.0, 220.0), 1, Imgproc.LINE_AA)
            if (withNotes) {
                val text = sortedNotes.lastOrNull { it.first <= t }?.second ?: ""
                var band = bands[text]
                if (band == null || band.cols() != frame.cols()) {
                    band?.release()
                    band = noteBand(text, frame.cols(), s)
                    bands[text] = band
                }
                val withBand = Mat()
                Core.vconcat(listOf(frame, band), withBand)
                frame.release()
                frame = withBand
            }
            val outs = outputs.map { (_, cap) -> if (cap == null) frame else addCaptionBand(frame, cap, s) }
            val ws = writers ?: outputs.zip(outs).map { (o, m) -> newWriter(o.first, fps, m.cols(), m.rows()) }
            writers = ws
            for ((wr, m) in ws.zip(outs)) wr.write(m)
            outs.forEach { if (it !== frame) it.release() }
            frame.release()
            n += 1
            if (progress != null && i % 25 == 0) progress(i.toDouble() / total)
        }
    } finally {
        writers?.forEach { it.release() }
        bands.values.forEach { it.release() }
        caps.forEach { it.release() }
        cur.forEach { it?.release() }
    }
    return n
}

val VIDEO_FILES = mapOf("OD" to "OD.avi", "OE" to "OE.avi", EXTRA to "extra.avi")
const val PAIR_FILE = "OD_OE_lado_a_lado.avi"
const val TRIPLE_FILE = "OD_OE_extra_lado_a_lado.avi"
val SLOW_FILES = mapOf(PAIR_FILE to "OD_OE_lado_a_lado_camera_lenta.avi",
    TRIPLE_FILE to "OD_OE_extra_lado_a_lado_camera_lenta.avi")

/**
 * Um registro: pode ser pausado e continuado várias vezes (cada trecho é um
 * 'segmento'), e no fim é salvo ou descartado. Grava os dois olhos e, se
 * estiver com imagem, a câmera extra.
 *
 * FPS: guarda o maior FPS possível até o alvo. Se a câmera entrega mais que o
 * alvo, os quadros são dizimados por relógio; se entrega menos, guarda todos.
 * O FPS gravado no arquivo é o EFETIVO medido.
 *
 * `pupil`: ao salvar, mede a pupila em cada quadro de cada olho (pupila.csv)
 * e desenha a medida nos vídeos lado a lado.
 *
 * Câmera lenta: gravando a mais de 30 fps, cada vídeo lado a lado ganha uma
 * cópia que toca a 1/3 da velocidade, com a indicação numa faixa abaixo.
 *
 * Os vídeos são capturados em AVI (MJPEG) e convertidos para MP4 (H.264) ao
 * salvar; se a conversão falhar, o AVI fica.
 *
 * `export`: chamado com a pasta pronta (copia para Documentos).
 */
class Recorder(
    private val rig: CameraRig, outRoot: File, val patient: String, targetFps: Int, val modeKey: String,
    val pupil: Boolean, note: String = "", private val export: (File) -> String?,
) {
    /** Linha do tempo da anotação: (instante monotônico, texto); o 1º vale desde o início. */
    private val notes = mutableListOf(0.0 to note.trim())
    private val outRoot = outRoot
    val target = targetFps.toDouble()
    @Volatile var state = "idle"     // idle rec paused saving stopping saved discarded error
    @Volatile var progress = 0.0
    var error: String? = null
    var savedPath: File? = null
    var exportedTo: String? = null
    var summary = JSONObject()
    val roles: List<String> = EYES + (if (rig.cams.getValue(EXTRA).ok) listOf(EXTRA) else emptyList())
    var reported = false
    /** nome interno (.avi) -> nome final do arquivo, depois de salvo */
    var finalNames: Map<String, String> = emptyMap()
        private set

    private lateinit var startedAt: Date
    lateinit var tmp: File
    private lateinit var camFps: Map<String, Double>
    private lateinit var camInfo: Map<String, JSONObject>
    private lateinit var writers: Map<String, EyeWriter>
    private lateinit var camPeriod: Map<String, Double>
    private val nextDue = HashMap<String, Double?>()
    var segment = 1
        private set
    private var t0 = 0.0
    @Volatile private var segStart = 0.0
    @Volatile private var active = 0.0
    private val hooks = ArrayList<Pair<Camera, (Frame) -> Unit>>()

    private fun stamp(p: String) = SimpleDateFormat(p, Locale.US).format(startedAt)

    // -- controle ---------------------------------------------------------
    fun start() {
        startedAt = Date()
        outRoot.mkdirs()
        tmp = File(outRoot, ".gravando_${stamp("yyyyMMdd_HHmmss")}")
        tmp.mkdirs()
        camFps = roles.associateWith { rig.cams.getValue(it).fps }
        camInfo = roles.associateWith { e ->
            val c = rig.cams.getValue(e)
            JSONObject().apply {
                put("camera", rig.labelFor(c.index))
                put("rotacao", c.rotation)
                put("espelhado", c.flip)
                put("recorte_fracao_xywh", roiJson(c.roi))
            }
        }
        val hdr = roles.associateWith { e -> if (camFps.getValue(e) > 1) min(target, camFps.getValue(e)) else target }
        writers = roles.associateWith { EyeWriter(File(tmp, VIDEO_FILES.getValue(it)), hdr.getValue(it)) }
        camPeriod = roles.associateWith { e -> if (camFps.getValue(e) > 1) 1.0 / camFps.getValue(e) else 1.0 / 120 }
        roles.forEach { nextDue[it] = null }
        segment = 1
        t0 = monotonic()
        synchronized(notes) { notes[0] = t0 to notes[0].second }
        segStart = t0
        active = 0.0
        for (e in roles) {
            val cam = rig.cams.getValue(e)
            val fn: (Frame) -> Unit = { fr -> onFrame(e, fr) }
            cam.listeners.add(fn)
            hooks += cam to fn
        }
        state = "rec"
    }

    private fun onFrame(eye: String, fr: Frame) {
        if (state != "rec" || fr.t < segStart) return
        val P = 1.0 / target
        synchronized(nextDue) {
            val nd = nextDue[eye]
            if (nd == null || fr.t >= nd - 0.5 * camPeriod.getValue(eye)) {
                val base = nd ?: fr.t
                var next = base + P
                if (next < fr.t - P) next = fr.t + P     // ficou para trás (câmera travou): ressincroniza
                nextDue[eye] = next
                writers.getValue(eye).put(fr, segment)
            }
        }
    }

    /** Troca a anotação a partir de agora (vale para os quadros seguintes). */
    fun setNote(text0: String) {
        val text = text0.trim()
        if (state !in listOf("rec", "paused")) return
        synchronized(notes) {
            if (text == notes.last().second) return
            val now = monotonic()
            if (notes.size > 1 && now - notes.last().first < 0.25) notes[notes.size - 1] = notes.last().first to text  // digitando
            else notes += now to text
        }
    }

    fun pause() {
        if (state == "rec") {
            state = "paused"
            active += monotonic() - segStart
        }
    }

    fun resume() {
        if (state == "paused") {
            segment += 1
            synchronized(nextDue) { roles.forEach { nextDue[it] = null } }
            segStart = monotonic()
            state = "rec"
        }
    }

    fun elapsed(): Double = if (state == "rec") active + monotonic() - segStart else active

    fun frames(eye: String): Int = if (::writers.isInitialized) writers[eye]?.count ?: 0 else 0

    fun dropped(): Int = if (::writers.isInitialized) writers.values.sumOf { it.dropped } else 0

    val activeRegistro get() = state in listOf("rec", "paused", "saving")

    private fun stopCapture() {
        if (state == "rec") active += monotonic() - segStart
        state = "stopping"
        for ((cam, fn) in hooks) cam.listeners.remove(fn)
        hooks.clear()
        writers.values.forEach { it.finish() }
    }

    // -- descartar / salvar ----------------------------------------------
    fun discard() {
        if (state in listOf("idle", "discarded", "saved")) return
        stopCapture()
        tmp.deleteRecursively()
        state = "discarded"
    }

    fun saveAsync() {
        progress = 0.0
        pause()             // fecha a contagem do trecho atual
        state = "saving"
        Thread({ save() }, "salvar").apply { isDaemon = true; start() }
    }

    /** Mede a pupila em todos os quadros dos dois olhos (uma thread por olho)
     *  e escreve pupila.csv. */
    private fun pupilPass(p0: Double, p1: Double): Map<String, List<PupilReading?>> {
        val eyes = EYES.filter { writers.getValue(it).rows.isNotEmpty() }
        val part = HashMap<String, Double>().apply { eyes.forEach { put(it, 0.0) } }
        val res = HashMap<String, List<PupilReading?>>()
        val threads = eyes.map { e ->
            Thread {
                val w = writers.getValue(e)
                val r = analyzePupilVideo(w.path, w.rows.size) { f ->
                    synchronized(part) {
                        part[e] = f
                        progress = p0 + (p1 - p0) * part.values.sum() / eyes.size
                    }
                }
                synchronized(res) { res[e] = r }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        File(tmp, "pupila.csv").bufferedWriter().use { f ->
            f.write("olho,quadro_video,t_s,pupila_diam_px,iris_diam_px,razao_pupila_iris,pupila_mm_estimado," +
                "confianca,pupila_x,pupila_y\n")
            for (e in eyes) {
                val rows = writers.getValue(e).rows
                for ((k, rd) in res.getValue(e).withIndex()) {
                    val t = if (k < rows.size) fmt("%.6f", rows[k].t - t0) else ""
                    if (rd == null) f.write("$e,$k,$t,,,,,,,\n")
                    else f.write(fmt("%s,%d,%s,%.2f,%.2f,%.4f,%.2f,%.2f,%.1f,%.1f\n", e, k, t, 2 * rd.r,
                        2 * rd.iris.third, rd.ratio, rd.mm, rd.conf, rd.x, rd.y))
                }
            }
        }
        return res
    }

    private fun pupilStats(readings: List<PupilReading?>): JSONObject {
        val mm = readings.filterNotNull().map { it.mm }.toDoubleArray()
        return JSONObject().apply {
            put("quadros_medidos", mm.size)
            put("quadros_total", readings.size)
            if (mm.isNotEmpty()) {
                put("mediana_mm", round2(percentile(mm, 50.0)))
                put("p5_mm", round2(percentile(mm, 5.0)))
                put("p95_mm", round2(percentile(mm, 95.0)))
            }
        }
    }

    private fun save() {
        try {
            stopCapture()
            state = "saving"
            progress = 0.08
            val act = max(active, 1e-3)
            val eff = HashMap<String, Double>()
            for ((e, w) in writers) {
                val n = w.rows.size
                eff[e] = if (n > 0) n / act else 0.0
                if (n > 0) patchAviFps(w.path, eff.getValue(e))
            }
            progress = 0.12

            File(tmp, "quadros.csv").bufferedWriter().use { f ->
                f.write("olho,quadro_video,quadro_camera,t_s,t_driver_s,segmento\n")
                for ((e, w) in writers) {
                    for ((k, r) in w.rows.withIndex()) {
                        val td = if (r.tDrv.isNaN()) "" else fmt("%.6f", r.tDrv - t0)
                        f.write(fmt("%s,%d,%d,%.6f,%s,%d\n", e, k, r.ncam, r.t - t0, td, r.seg))
                    }
                }
            }

            val notesNow = synchronized(notes) { notes.toList() }
            val hasNotes = notesNow.any { it.second.isNotEmpty() }
            if (hasNotes) File(tmp, "anotacoes.csv").bufferedWriter().use { f ->
                f.write("t_s,texto\n")
                for ((t, txt) in notesNow) f.write(fmt("%.3f", t - t0) + ",\"" + txt.replace('"', '\'') + "\"\n")
            }

            val pup = if (pupil) pupilPass(0.12, 0.40) else emptyMap()
            val p0 = if (pupil) 0.40 else 0.12
            progress = p0

            fun stream(e: String): Stream {
                val w = writers.getValue(e)
                return Stream(if (e == EXTRA) "extra" else e, w.path, w.rows.map { it.t }, pup[e])
            }

            val both = EYES.all { writers.getValue(it).rows.isNotEmpty() }
            val jobs = ArrayList<Pair<String, List<Stream>>>()
            if (both) {
                jobs += PAIR_FILE to listOf(stream("OD"), stream("OE"))
                if (EXTRA in writers && writers.getValue(EXTRA).rows.isNotEmpty())
                    jobs += TRIPLE_FILE to listOf(stream("OD"), stream("OE"), stream(EXTRA))
            }
            // FPS real do lado a lado = o do OD (1º stream, referência de tempo)
            val sbsFps = if (both) writers.getValue("OD").rows.size / act else 0.0
            val slow = sbsFps > SLOW_MIN_FPS + 0.5     // folga: 30 fps medidos dão 30,2 às vezes
            val p1 = 0.60
            val made = ArrayList<String>()
            val playFps = LinkedHashMap<String, Double>()
            for ((e, w) in writers) if (w.rows.isNotEmpty()) playFps[VIDEO_FILES.getValue(e)] = eff.getValue(e)
            for ((j, job) in jobs.withIndex()) {
                val (name, streams) = job
                val a = p0 + (p1 - p0) * j / jobs.size
                val b = p0 + (p1 - p0) * (j + 1) / jobs.size
                val outs = ArrayList<Pair<File, String?>>()
                outs += File(tmp, name) to null
                if (slow) outs += File(tmp, SLOW_FILES.getValue(name)) to slowCaption(sbsFps)
                val n = buildSideBySide(streams, outs, eff.getValue("OD"), t0, notesNow) { p -> progress = a + (b - a) * p }
                if (n > 0) {
                    playFps[name] = n / act
                    made += name
                    if (slow) {
                        playFps[SLOW_FILES.getValue(name)] = n / act / SLOW_FACTOR
                        made += SLOW_FILES.getValue(name)
                    }
                }
            }
            for ((name, f) in playFps) patchAviFps(File(tmp, name), f)
            progress = p1

            // MP4: converte cada AVI; se falhar, o AVI fica
            val finalName = HashMap<String, String>()
            playFps.keys.forEach { finalName[it] = it }
            val mp4Fail = ArrayList<String>()
            for ((j, name) in playFps.keys.withIndex()) {
                val a = p1 + (0.90 - p1) * j / playFps.size
                val b = p1 + (0.90 - p1) * (j + 1) / playFps.size
                val dst = File(tmp, name.substringBeforeLast('.') + ".mp4")
                if (aviToMp4(File(tmp, name), dst, playFps.getValue(name)) { p -> progress = a + (b - a) * p }) {
                    File(tmp, name).delete()
                    finalName[name] = dst.name
                } else mp4Fail += name
            }
            finalNames = finalName
            progress = 0.90

            fun info(e: String): JSONObject {
                val w = writers.getValue(e)
                return JSONObject().apply {
                    put("arquivo", if (w.rows.isNotEmpty()) finalName.getValue(VIDEO_FILES.getValue(e)) else JSONObject.NULL)
                    put("quadros", w.rows.size)
                    put("fps_efetivo", round2(eff.getValue(e)))
                    put("fps_camera_no_inicio", round2(camFps.getValue(e)))
                    put("resolucao", w.size?.let { org.json.JSONArray(listOf(it.first, it.second)) } ?: JSONObject.NULL)
                    put("perdidos_fila_memoria", w.dropped)
                    put("erro", w.error ?: JSONObject.NULL)
                    val ci = camInfo.getValue(e)
                    for (k in ci.keys()) put(k, ci.get(k))
                }
            }

            summary = JSONObject().apply {
                put("programa", "OculoDiag $VERSION")
                put("paciente", patient)
                put("inicio", stamp("yyyy-MM-dd'T'HH:mm:ss"))
                put("duracao_gravada_s", (active * 1000).roundToLong() / 1000.0)
                put("segmentos", segment)
                put("fps_alvo", target)
                put("modo", MODES.getValue(modeKey).rotulo)
                put("formato_video", "mp4")
                put("codec_mp4", if (mp4Fail.size < playFps.size) "H.264 (MediaCodec)" else JSONObject.NULL)
                put("video_lado_a_lado", if (PAIR_FILE in made) finalName.getValue(PAIR_FILE) else JSONObject.NULL)
                put("video_lado_a_lado_com_extra", if (TRIPLE_FILE in made) finalName.getValue(TRIPLE_FILE) else JSONObject.NULL)
                val slowMade = listOf(PAIR_FILE, TRIPLE_FILE).map { SLOW_FILES.getValue(it) }.filter { it in made }
                put("camera_lenta", if (slowMade.isEmpty()) JSONObject.NULL else JSONObject().apply {
                    put("fator", "1/$SLOW_FACTOR")
                    put("videos", org.json.JSONArray(slowMade.map { finalName.getValue(it) }))
                    put("fps_gravado", round2(sbsFps))
                    put("fps_reproducao", round2(sbsFps / SLOW_FACTOR))
                    put("observacao", "Mesmos quadros do vídeo lado a lado, tocando a 1/$SLOW_FACTOR da velocidade " +
                        "real (feito quando a gravação passa de ${SLOW_MIN_FPS.toInt()} fps). O tempo no canto " +
                        "continua em segundos reais.")
                })
                if (mp4Fail.isNotEmpty())
                    put("aviso_mp4", "Não foi possível converter para MP4; ficaram em AVI: " + mp4Fail.joinToString(", "))
                put("anotacoes", if (!hasNotes) JSONObject.NULL else JSONObject().apply {
                    put("arquivo", "anotacoes.csv")
                    put("trechos", org.json.JSONArray().apply {
                        notesNow.forEach { (t, txt) -> put(JSONObject().apply { put("t_s", round2(t - t0)); put("texto", txt) }) }
                    })
                    put("observacao", "Texto do examinador, numa faixa abaixo da imagem dos vídeos lado a lado, " +
                        "a partir de t_s (mesmo relógio de quadros.csv).")
                })
                put("olhos", JSONObject().apply { EYES.forEach { put(it, info(it)) } })
                put("camera_extra", if (EXTRA in writers) info(EXTRA) else JSONObject.NULL)
                put("observacao", "Vídeos na vista do examinador (OD à esquerda). Pausas não aparecem nos " +
                    "vídeos: veja t_s e 'segmento' em quadros.csv (olho EXT = câmera extra). t_s é o relógio " +
                    "monotônico do aparelho na chegada do quadro; t_driver_s é o instante em que o último " +
                    "pacote USB do quadro chegou (mesmo relógio).")
                if (pupil) {
                    put("pupila", JSONObject().apply {
                        put("arquivo", "pupila.csv")
                        put("olhos", JSONObject().apply { pup.forEach { (e, r) -> put(e, pupilStats(r)) } })
                        put("observacao", "Medida marcada só nos vídeos lado a lado. mm estimado = razão " +
                            "pupila/íris × $HVID_MM mm (diâmetro médio da íris de adulto).")
                    })
                }
            }
            File(tmp, "registro.json").writeText(summary.toString(2))
            var final = File(outRoot, "${stamp("yyyy-MM-dd_HHmmss")}_${safeName(patient)}_gravacao")
            var k = 2
            while (final.exists()) {
                final = File(outRoot, final.name.substringBeforeLast("~") + "~$k")
                k += 1
            }
            if (!tmp.renameTo(final)) throw java.io.IOException("não foi possível renomear ${tmp.name}")
            savedPath = final
            progress = 0.92
            exportedTo = export(final)
            progress = 1.0
            state = "saved"
        } catch (ex: Exception) {
            error = "${ex.javaClass.simpleName}: ${ex.message}"
            state = "error"
        }
    }
}

fun round2(v: Double) = (v * 100).roundToLong() / 100.0
