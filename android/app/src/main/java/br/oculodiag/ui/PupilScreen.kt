package br.oculodiag.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import br.oculodiag.EYES
import br.oculodiag.EYE_NAMES
import br.oculodiag.MODES
import br.oculodiag.PUPIL_KINDS
import br.oculodiag.PUPIL_MODE
import br.oculodiag.PUPIL_TITLES
import br.oculodiag.dparSummary
import br.oculodiag.frameLight
import br.oculodiag.PupilExam
import br.oculodiag.PupilMonitor
import br.oculodiag.PupilSnapshot
import br.oculodiag.ReportInfo
import br.oculodiag.Storage
import br.oculodiag.f1
import br.oculodiag.f2
import br.oculodiag.fmtTime
import br.oculodiag.markedBitmap
import br.oculodiag.safeName
import br.oculodiag.savePupilExam
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** Pupilometria, dois modos: "luz" (resposta à luz: maior e menor pupila de
 *  cada olho) e "dpar" (lanterna alternada em penumbra: pupila de cada olho com
 *  a luz em OD, com a luz em OE e com a menor luz, mais a luz de cada câmera).
 *  Mede os dois olhos ao vivo; guarda os extremos com a foto e salva a página. */
class PupilCtl(app: OculoApp) : ScreenCtl(app) {
    companion object {
        val EYE_COLORS = mapOf("OD" to Color(0xFF4C8DFF), "OE" to Color(0xFFF59E4B))
        val LIGHT_COLORS = mapOf("OD" to Color(0xFF2B4A80), "OE" to Color(0xFF7A5530))
        val GUIDE = mapOf(
            "luz" to "Paciente olhando para longe, à frente. Inicie a avaliação e varie a luz (apague a sala, acenda a " +
                "lanterna em cada olho). O app guarda o MAIOR e o MENOR diâmetro de cada olho, com a foto.",
            "dpar" to "Sala em PENUMBRA, paciente olhando para longe. Lanterna de foco estreito: ilumine um olho ~3 s e " +
                "passe rápido para o outro, 3–4 vezes, à mesma distância e ângulo. O app guarda a pupila de cada olho " +
                "com a luz em OD, com a luz em OE e com a menor luz.",
        )
    }

    var mode by mutableStateOf("luz")
        private set
    var exam by mutableStateOf<PupilExam?>(null)
    var saving by mutableStateOf(false)
    var savedText by mutableStateOf("")
    var exported by mutableStateOf<Storage.Exported?>(null)
    val thumbs = mutableStateMapOf<String, Bitmap>()    // "OD:max" -> foto marcada
    var snap by mutableStateOf<PupilSnapshot?>(null)
    private var shownChanged = -1
    private var n = 0
    private val monitors = HashMap<String, PupilMonitor>()

    val running get() = exam?.let { it.tEnd == null } ?: false

    fun monitor(eye: String) = monitors[eye]

    private fun onReading(eye: String, fr: br.oculodiag.Frame, rd: br.oculodiag.PupilReading?) {
        val ex = exam
        if (ex != null && ex.tEnd == null) ex.add(eye, fr, rd)
    }

    private fun syncMonitors(on: Boolean) {
        for (e in EYES) {
            val cam = app.rig.cams.getValue(e)
            val m = monitors[e]
            if (m != null && (!on || m.cam !== cam)) {
                m.stop()
                monitors.remove(e)
            }
            if (on && e !in monitors) monitors[e] = PupilMonitor(cam, 30.0) { fr, rd -> onReading(e, fr, rd) }
        }
    }

    override fun onShow() {
        app.rig.setMode(PUPIL_MODE)
        syncMonitors(true)
    }

    override fun onHide() = syncMonitors(false)

    override fun canLeave(): Pair<Boolean, String> = when {
        running -> false to "Encerre a avaliação da pupila antes de sair."
        saving -> false to "Aguarde terminar de salvar…"
        else -> true to ""
    }

    override fun onKey(key: String): Boolean {
        if (key == "space" || key == "volume") {
            if (running) stop() else start()
            return true
        }
        return false
    }

    fun chooseMode(m: String) {
        if (saving || running || m == mode) return
        mode = m
        reset()
        savedText = ""
        exported = null
        if (m == "dpar") app.toast("DPAR: apague as luzes da sala e use uma lanterna de foco estreito.", "info", 5000)
    }

    fun start() {
        if (saving || running) return
        if (app.rig.busy) {
            app.toast("As câmeras ainda estão sendo configuradas…", "warn")
            return
        }
        if (EYES.none { app.rig.cams.getValue(it).ok }) {
            app.toast("Nenhuma câmera com imagem.", "erro")
            return
        }
        exam = PupilExam(mode)
        thumbs.clear()
        snap = null
        shownChanged = -1
        savedText = ""
        exported = null
    }

    fun reset() {
        if (saving) return
        exam = null
        thumbs.clear()
        snap = null
        shownChanged = -1
    }

    fun stop() {
        val ex = exam ?: return
        if (ex.tEnd != null || saving) return
        ex.finish()
        val s = ex.snapshot()
        snap = s
        if (s.series.values.all { it.isEmpty() }) {
            app.toast("Nenhuma medida de pupila — nada foi salvo. Confira foco, luz IR e recorte.", "warn", 6000)
            return
        }
        val rig = app.rig
        val now = Date()
        val folder = File(app.outRoot,
            "${SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(now)}_${safeName(app.patientRaw())}_" +
                if (ex.mode == "dpar") "dpar" else "pupila")
        val info = ReportInfo(
            paciente = app.patientRaw(),
            data = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US).format(now),
            tecnico = EYES.map { e ->
                val c = rig.cams.getValue(e)
                "$e: ${rig.labelFor(c.index)}" + if (c.roi != null) ", recortado" else ""
            } + listOf("Modo: ${MODES.getValue(PUPIL_MODE).rotulo}", "Duração: ${fmtTime(s.duracao)}"),
            cameras = camerasJson(app),
        )
        saving = true
        app.toast("Salvando a avaliação da pupila…", "info", 2000)
        Thread {
            try {
                savePupilExam(folder, s, info)
                val exp = Storage.export(app.ctx, folder)
                app.ui {
                    saving = false
                    exported = exp
                    savedText = "✓ Salvo em ${exp?.display ?: folder.absolutePath}   ·   resultado.png · .pdf · pupila.csv · luz.csv · imagens/"
                    if (s.mode == "dpar") app.toast("DPAR salvo. " + dparSummary(s).texto, "ok", 8000)
                    else app.toast("Avaliação da pupila salva.", "ok")
                }
            } catch (e: Exception) {
                app.ui {
                    saving = false
                    app.toast("Erro ao salvar: ${e.javaClass.simpleName}: ${e.message}", "erro", 8000)
                }
            }
        }.start()
    }

    override fun tick() {
        n += 1
        syncMonitors(true)
        val ex = exam ?: return
        if (ex.changed != shownChanged) {
            val s = ex.snapshot()
            shownChanged = ex.changed
            for (e in EYES) for (kind in ex.kinds) {
                val r = s.extremes[e]?.get(kind) ?: continue
                thumbs["$e:$kind"] = markedBitmap(r)
            }
            snap = s
        } else if (running && n % 3 == 0) {
            snap = ex.snapshot()      // gráfico ~5×/s durante a avaliação
        }
    }
}

@Composable
fun PupilScreen(app: OculoApp) {
    val ctl = app.pup
    @Suppress("UNUSED_VARIABLE") val t = app.tick
    val ex = ctl.exam
    val running = ctl.running
    PreviewColumn(EYES.size) { ph ->
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label(PUPIL_TITLES.getValue(ctl.mode), C.text, 17.sp, bold = true)
                    HSpace(12.dp)
                    Segmented(listOf("luz" to "Resposta à luz", "dpar" to "DPAR"), ctl.mode, { ctl.chooseMode(it) },
                        enabled = !running && !ctl.saving, height = 28.dp, fontSize = 11.sp)
                }
                Label(PupilCtl.GUIDE.getValue(ctl.mode), C.muted, 11.sp, maxLines = 3)
            }
            Column(Modifier.padding(horizontal = 12.dp)) {
                val (text, col) = when {
                    ctl.saving -> "SALVANDO" to C.accent
                    running -> "● AVALIANDO" to C.rec
                    ex != null -> "ENCERRADA" to C.ok
                    else -> "PRONTO" to C.muted
                }
                Label(text, col, 10.sp, bold = true)
                Label(if (ex != null) fmtTime(ex.duration) else "00:00.0", C.text, 22.sp, bold = true, mono = true)
            }
            if (running) RBtn("■  Encerrar e salvar", { ctl.stop() }, kind = "success", enabled = !ctl.saving, height = 44.dp)
            else RBtn("▶  Iniciar avaliação", { ctl.start() }, kind = "primary", enabled = !ctl.saving, height = 44.dp)
            HSpace(6.dp)
            RBtn("Zerar", { ctl.reset() }, kind = "ghost", enabled = ex != null && !running && !ctl.saving, height = 44.dp)
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (eye in EYES) {
                Column(Modifier.weight(1f)) {
                    val (fr, info, _) = ctl.camView(eye)
                    val lt = ctl.monitor(eye)?.latest
                    val rd = if (fr != null && lt != null && fr.t - lt.first.t < 0.5) lt.second else null
                    PreviewCard(eye, EYE_NAMES.getValue(eye), info, Modifier.height(ph).fillMaxWidth()) { v ->
                        v.provider = {
                            val (f, _, msg) = ctl.camView(eye)
                            val l = ctl.monitor(eye)?.latest
                            if (f != null && l != null && f.t - l.first.t < 0.5) Shown(l.first, msg, l.second, pupil = true)
                            else Shown(f, msg)
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(10.dp)).background(C.card)
                        .padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Label("AGORA", C.muted, 10.sp, bold = true)
                            Label(rd?.let { "${f1(it.mm)} mm" } ?: "--", PupilCtl.EYE_COLORS.getValue(eye), 22.sp, bold = true, mono = true)
                            val luz = if (ctl.mode == "dpar" && fr != null) " · luz ${frameLight(fr.img).toInt()}%" else ""
                            Label(rd?.let { "P/I ${f2(it.ratio)} · íris ${(2 * it.iris.third).toInt()} px · conf. ${f2(it.conf)}$luz" }
                                ?: if (fr != null) "sem medida (piscada, foco ou luz IR)" else "", C.muted, 10.sp, maxLines = 2)
                        }
                        val kinds = PUPIL_KINDS.getValue(ctl.mode)
                        val (tw, th) = if (kinds.size == 3) 80.dp to 54.dp else 96.dp to 64.dp
                        for ((kind, title, _) in kinds) {
                            val r = ctl.snap?.extremes?.get(eye)?.get(kind)
                            Column(Modifier.padding(start = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(tw, th).background(C.video), contentAlignment = Alignment.Center) {
                                    val b = ctl.thumbs["$eye:$kind"]
                                    if (r != null && b != null) Image(b.asImageBitmap(), null, contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize())
                                    else Label("—", C.faint, 14.sp)
                                }
                                Label(if (r != null) "$title: ${f1(r.mm)} mm" else "$title: --", C.text, 10.sp)
                            }
                        }
                    }
                }
            }
        }
        PupilChart(ctl.snap, Modifier.fillMaxWidth().height(96.dp).padding(top = 6.dp))
        if (ctl.savedText.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(ctl.savedText, C.ok, 11.sp, modifier = Modifier.weight(1f), maxLines = 2)
                ctl.exported?.uris?.get("resultado.pdf")?.let { u ->
                    RBtn("Abrir PDF", { Storage.open(app.ctx, u, "application/pdf") }, height = 30.dp, fontSize = 12.sp)
                    HSpace(6.dp)
                    RBtn("Compartilhar", { Storage.share(app.ctx, listOf(u), "application/pdf") }, height = 30.dp, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun PupilChart(snap: PupilSnapshot?, modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(10.dp)).background(C.card)) {
        val W = size.width; val H = size.height
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = C.muted.argb(); textSize = 10.dp.toPx()
        }
        val nc = drawContext.canvas.nativeCanvas
        val series = snap?.series.orEmpty()
        val vals = EYES.flatMap { e -> series[e].orEmpty().filter { it.valid }.map { it.mm } }
        if (snap == null || vals.isEmpty()) {
            paint.textAlign = android.graphics.Paint.Align.CENTER
            paint.color = C.faint.argb()
            nc.drawText("o gráfico do diâmetro aparece durante a avaliação (com ~0,5 s de atraso)", W / 2, H / 2, paint)
            return@Canvas
        }
        val dpar = snap.mode == "dpar"
        val lo = floor(vals.min() - 0.3); val hi = ceil(vals.max() + 0.3)
        val T = max(10.0, snap.duracao)
        val x0 = 46.dp.toPx(); val x1 = W - (if (dpar) 38.dp else 12.dp).toPx(); val y0 = 8.dp.toPx(); val y1 = H - 16.dp.toPx()
        fun X(t: Double) = (x0 + (x1 - x0) * t / T).toFloat()
        fun Y(v: Double) = (y1 - (y1 - y0) * (v.coerceIn(lo, hi) - lo) / max(1e-6, hi - lo)).toFloat()
        fun YL(v: Double) = (y1 - (y1 - y0) * v / 100.0).toFloat()
        val step = if (hi - lo <= 6) 1 else 2
        var v = lo.toInt()
        paint.textAlign = android.graphics.Paint.Align.RIGHT
        while (v <= hi.toInt()) {
            drawLine(C.border, Offset(x0, Y(v.toDouble())), Offset(x1, Y(v.toDouble())), 1f)
            nc.drawText("$v mm", x0 - 6.dp.toPx(), Y(v.toDouble()) + 4.dp.toPx(), paint)
            v += step
        }
        if (dpar) {
            paint.textAlign = android.graphics.Paint.Align.LEFT
            for (p in listOf(0, 50, 100)) nc.drawText("$p%", x1 + 4.dp.toPx(), YL(p.toDouble()) + 4.dp.toPx(), paint)
        }
        paint.textAlign = android.graphics.Paint.Align.CENTER
        val tstep = listOf(1, 2, 5, 10, 15, 30, 60, 120, 300).firstOrNull { T / it <= 12 } ?: 600
        var k = 0
        while (k <= T.toInt()) {
            nc.drawText("$k s", X(k.toDouble()), H - 3.dp.toPx(), paint)
            k += tstep
        }
        fun poly(all: List<Pair<Double, Float>>, col: Color) {
            val pts = if (all.size > 400) all.filterIndexed { i, _ -> i % (all.size / 400 + 1) == 0 } else all
            var path = Path()
            var len = 0
            for ((i, p) in pts.withIndex()) {
                if (len > 0 && p.first - pts[i - 1].first > 0.6) {
                    if (len > 1) drawPath(path, col, style = Stroke(2.dp.toPx()))
                    path = Path(); len = 0
                }
                if (len == 0) path.moveTo(X(p.first), p.second) else path.lineTo(X(p.first), p.second)
                len++
            }
            if (len > 1) drawPath(path, col, style = Stroke(2.dp.toPx()))
        }
        if (dpar) for (e in EYES) poly(snap.light[e].orEmpty().map { it.t to YL(it.v) }, PupilCtl.LIGHT_COLORS.getValue(e))
        for (e in EYES) {
            val col = PupilCtl.EYE_COLORS.getValue(e)
            for (p in series[e].orEmpty()) if (!p.valid) drawCircle(C.rec, 2.dp.toPx(), Offset(X(p.t), Y(p.mm)))
            poly(series[e].orEmpty().filter { it.valid }.map { it.t to Y(it.mm) }, col)
            for (r in snap.extremes[e].orEmpty().values) {
                if (r == null) continue
                drawCircle(C.card, 5.dp.toPx(), Offset(X(r.t), Y(r.mm)))
                drawCircle(col, 5.dp.toPx(), Offset(X(r.t), Y(r.mm)), style = Stroke(2.dp.toPx()))
            }
        }
        paint.textAlign = android.graphics.Paint.Align.LEFT
        paint.color = C.text.argb()
        val items = EYES.map { it to PupilCtl.EYE_COLORS.getValue(it) } +
            if (dpar) EYES.map { "luz $it" to PupilCtl.LIGHT_COLORS.getValue(it) } else emptyList()
        var lx = x1
        for ((label, col) in items.reversed()) {
            lx -= paint.measureText(label) + 30.dp.toPx()
            drawLine(col, Offset(lx, y0 + 6.dp.toPx()), Offset(lx + 18.dp.toPx(), y0 + 6.dp.toPx()), 3.dp.toPx())
            nc.drawText(label, lx + 24.dp.toPx(), y0 + 10.dp.toPx(), paint)
        }
    }
}
