package br.oculodiag.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import br.oculodiag.Capture
import br.oculodiag.EYES
import br.oculodiag.EYE_NAMES
import br.oculodiag.Frame
import br.oculodiag.MODES
import br.oculodiag.MOTILITY_MODE
import br.oculodiag.POSITIONS
import br.oculodiag.Position
import br.oculodiag.ReportInfo
import br.oculodiag.SimSource
import br.oculodiag.Storage
import br.oculodiag.roiJson
import br.oculodiag.safeName
import br.oculodiag.saveMotilityExam
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class MotilityCtl(app: OculoApp) : ScreenCtl(app) {
    val caps = mutableStateMapOf<String, Capture>()
    val order = mutableStateListOf<String>()
    var cur by mutableIntStateOf(0)
    var saving by mutableStateOf(false)
    var view by mutableStateOf("capture")
    var result by mutableStateOf<Bitmap?>(null)
    var exported by mutableStateOf<Storage.Exported?>(null)
    var localFolder by mutableStateOf<File?>(null)
    var saved = false
    var flashUntil = 0L

    private fun refresh() {
        val pos = POSITIONS[cur]
        if (app.rig.sim) {
            val v = pos.vec
            SimSource.target = if (v == null) 0.0 to 0.3 else v.first.toDouble() to v.second.toDouble()
        }
    }

    fun select(i: Int) {
        if (saving) return
        cur = Math.floorMod(i, POSITIONS.size)
        view = "capture"
        refresh()
    }

    override fun onShow() {
        app.rig.setMode(MOTILITY_MODE)
        refresh()
    }

    override fun onHide() {
        SimSource.target = null
    }

    override fun onKey(key: String): Boolean {
        if (saving) return false
        when (key) {
            "space", "volume" -> capture()
            "BackSpace" -> redoPrevious()
            "Up", "Down" -> select(cur + if (key == "Down") 1 else -1)
            else -> return false
        }
        return true
    }

    fun capture() {
        if (saving || view != "capture") return
        if (app.rig.busy) {
            app.toast("As câmeras ainda estão sendo configuradas…", "warn")
            return
        }
        val snap = app.rig.snapshot()
        if (snap.values.all { it == null }) {
            app.toast("Nenhuma câmera com imagem — nada foi registrado.", "erro")
            return
        }
        val pos = POSITIONS[cur]
        val hora = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).format(Date())
        caps[pos.key] = Capture(snap.mapValues { (_, fr) -> fr?.let { Frame(it.img, it.t, it.tDrv, it.n) } }, hora)
        order.remove(pos.key)
        order.add(pos.key)
        saved = false
        val missing = snap.filterValues { it == null }.keys
        if (missing.isNotEmpty()) app.toast("${pos.nome}: registrado sem o ${missing.first()} (câmera sem imagem).", "warn")
        flashUntil = System.currentTimeMillis() + 180
        val n = POSITIONS.size
        val nxt = ((cur + 1 until n) + (0 until cur)).firstOrNull { POSITIONS[it].key !in caps }
        if (nxt == null) {
            refresh()
            finalize(auto = true)
        } else {
            cur = nxt
            refresh()
        }
    }

    fun redoPrevious() {
        if (order.isEmpty() || saving) return
        val key = order.removeAt(order.size - 1)
        caps.remove(key)
        cur = POSITIONS.indexOfFirst { it.key == key }
        view = "capture"
        refresh()
        app.toast("${POSITIONS[cur].nome} apagada — registre de novo.", "info", 2200)
    }

    fun reset() {
        if (saving) return
        val go = {
            caps.clear(); order.clear(); cur = 0; saved = false
            result = null; exported = null; localFolder = null
            view = "capture"
            refresh()
        }
        if (caps.isNotEmpty() && !saved) app.ask("Novo exame", "Descartar as posições registradas e começar de novo?") { go() }
        else go()
    }

    fun backToCapture() {
        view = "capture"
        refresh()
    }

    fun finalize(auto: Boolean = false) {
        if (saving || caps.isEmpty()) return
        val missing = POSITIONS.size - caps.size
        if (missing > 0 && !auto) {
            app.ask("Gerar resultado", "Faltam $missing posição(ões). Gerar a página assim mesmo?") { doFinalize() }
            return
        }
        doFinalize()
    }

    private fun doFinalize() {
        val now = Date()
        val rig = app.rig
        val folder = File(app.outRoot,
            "${SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(now)}_${safeName(app.patientRaw())}_motilidade")
        val info = ReportInfo(
            paciente = app.patientRaw(),
            data = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US).format(now),
            tecnico = EYES.map { e ->
                val c = rig.cams.getValue(e)
                "• $e: ${rig.labelFor(c.index)}, ${c.rotation}°" + (if (c.flip) ", espelhado" else "") +
                    (if (c.roi != null) ", recortado" else "")
            } + listOf("• Modo: ${MODES.getValue(MOTILITY_MODE).rotulo}", "• Posições registradas: ${caps.size}/${POSITIONS.size}"),
            cameras = camerasJson(app),
        )
        val snapshot = HashMap(caps)
        saving = true
        app.toast("Gerando a página de resultado…", "info", 2000)
        Thread {
            try {
                val bmp = saveMotilityExam(folder, snapshot, info)
                val ex = Storage.export(app.ctx, folder)
                app.ui {
                    saving = false
                    saved = true
                    result = bmp
                    exported = ex
                    localFolder = if (ex == null) folder else null
                    view = "result"
                    app.toast(if (ex != null) "Resultado salvo em ${ex.display}." else
                        "Salvo só na pasta do app (não consegui copiar para Documentos).", if (ex != null) "ok" else "warn", 5000)
                }
            } catch (ex: Exception) {
                app.ui {
                    saving = false
                    app.toast("Erro ao salvar: ${ex.javaClass.simpleName}: ${ex.message}", "erro", 8000)
                }
            }
        }.start()
    }
}

fun camerasJson(app: OculoApp): JSONObject {
    val rig = app.rig
    return JSONObject().apply {
        for (e in EYES) {
            val c = rig.cams.getValue(e)
            put(e, JSONObject().apply {
                put("camera", rig.labelFor(c.index)); put("rotacao", c.rotation); put("espelhado", c.flip)
                put("recorte_fracao_xywh", roiJson(c.roi))
            })
        }
    }
}

@Composable
fun MotilityScreen(app: OculoApp) {
    val ctl = app.mot
    @Suppress("UNUSED_VARIABLE") val t = app.tick
    Row(Modifier.fillMaxSize()) {
        // barra lateral: sequência
        Column(Modifier.width(230.dp).fillMaxHeight().background(C.panel).padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("Sequência", C.text, 15.sp, bold = true, modifier = Modifier.weight(1f))
                Label("${ctl.caps.size}/${POSITIONS.size}", C.muted, 12.sp, mono = true)
            }
            LazyColumn(Modifier.weight(1f).padding(vertical = 6.dp)) {
                itemsIndexed(POSITIONS) { i, pos ->
                    val sel = i == ctl.cur
                    val done = pos.key in ctl.caps
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .background(if (sel) C.card2 else C.panel)
                            .clickable { ctl.select(i) }.padding(horizontal = 6.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Canvas(Modifier.size(14.dp)) {
                            if (done) {
                                drawCircle(C.ok)
                                drawLine(C.okInk, Offset(size.width * .28f, size.height * .52f), Offset(size.width * .45f, size.height * .72f), 2.5f)
                                drawLine(C.okInk, Offset(size.width * .45f, size.height * .72f), Offset(size.width * .75f, size.height * .3f), 2.5f)
                            } else drawCircle(if (sel) C.accent else C.faint, style = Stroke(2.dp.toPx()))
                        }
                        Label("%2d".format(i + 1), C.faint, 12.sp, mono = true, modifier = Modifier.padding(horizontal = 6.dp))
                        Label(pos.nome, if (sel || done) C.text else C.muted, 13.sp, maxLines = 1)
                    }
                }
            }
            RBtn("Gerar resultado", { ctl.finalize() }, kind = "success", enabled = ctl.caps.isNotEmpty() && !ctl.saving,
                modifier = Modifier.fillMaxWidth())
            RBtn("Refazer anterior", { ctl.redoPrevious() }, enabled = ctl.order.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            RBtn("Novo exame", { ctl.reset() }, kind = "ghost", modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }
        Box(Modifier.weight(1f).fillMaxHeight()) {
            if (ctl.view == "capture") CaptureView(app) else ResultView(app)
        }
    }
}

@Composable
private fun CaptureView(app: OculoApp) {
    val ctl = app.mot
    val pos = POSITIONS[ctl.cur]
    PreviewColumn(EYES.size) { ph ->
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.card).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            GazeDiagram(pos, Modifier.size(72.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Label("POSIÇÃO ${ctl.cur + 1} DE ${POSITIONS.size}" +
                    if (pos.key in ctl.caps) "  ·  já registrada — Registrar substitui" else "", C.muted, 11.sp)
                Label(pos.nome, C.text, 20.sp, bold = true)
                Label("“${pos.comando}”", C.accent, 15.sp, bold = true)
                Label("Olhar ${pos.descr}", C.muted, 11.sp)
            }
            RBtn("Registrar", { ctl.capture() }, kind = "primary", enabled = !ctl.saving && !app.rig.busy,
                height = 56.dp, fontSize = 17.sp, radius = 14.dp, modifier = Modifier.width(170.dp))
        }
        val flash = System.currentTimeMillis() < ctl.flashUntil
        Row(Modifier.fillMaxWidth().padding(top = 8.dp).height(ph), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (eye in EYES) {
                val (fr, info, _) = ctl.camView(eye)
                PreviewCard(eye, EYE_NAMES.getValue(eye), if (fr != null) info else "",
                    Modifier.weight(1f).fillMaxHeight(), highlight = if (flash) C.ok else null) { v ->
                    v.provider = { val (f, _, m) = ctl.camView(eye); Shown(f, m) }
                }
            }
        }
        Label("Vista do examinador · OD à esquerda, OE à direita · botão de volume também registra",
            C.faint, 11.sp, modifier = Modifier.padding(top = 4.dp).align(Alignment.CenterHorizontally))
    }
}

@Composable
private fun ResultView(app: OculoApp) {
    val ctl = app.mot
    val ex = ctl.exported
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Label("Resultado salvo", C.text, 18.sp, bold = true, modifier = Modifier.weight(1f))
            if (ex != null) {
                RBtn("Abrir PDF", { ex.uris["resultado.pdf"]?.let { Storage.open(app.ctx, it, "application/pdf") } })
                RBtn("Compartilhar", { Storage.share(app.ctx, listOfNotNull(ex.uris["resultado.pdf"]), "application/pdf") })
            }
            RBtn("Voltar e refazer uma posição", { ctl.backToCapture() })
            RBtn("Novo exame", { ctl.reset() }, kind = "primary")
        }
        Label(ex?.let { "${it.display}   ·   resultado.png · .pdf · .html · imagens/" }
            ?: "pasta do app: ${ctl.localFolder?.absolutePath ?: ""}", C.muted, 11.sp, modifier = Modifier.padding(vertical = 4.dp))
        ctl.result?.let { b ->
            Box(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                Image(b.asImageBitmap(), contentDescription = "resultado", contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/** A posição pedida na vista do examinador. */
@Composable
fun GazeDiagram(pos: Position, modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(14.dp)).background(C.card2)) {
        val s = size.width
        val x0 = s * 0.25f
        val step = (s - 2 * x0) / 2
        fun xy(c: Float, r: Float) = Offset(x0 + c * step, x0 + r * step)
        for (r in 0..2) for (c in 0..2) drawCircle(C.faint, 3.dp.toPx(), xy(c.toFloat(), r.toFloat()))
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = C.muted.argb(); textSize = 11.dp.toPx(); textAlign = android.graphics.Paint.Align.CENTER
            isFakeBoldText = true
        }
        drawContext.canvas.nativeCanvas.drawText("D", s * 0.09f, s / 2 + 4.dp.toPx(), paint)
        drawContext.canvas.nativeCanvas.drawText("E", s * 0.91f, s / 2 + 4.dp.toPx(), paint)
        val c0 = xy(1f, 1f)
        val v = pos.vec
        if (v == null) {   // perto: convergência
            for (sx in listOf(-1, 1)) arrow(Offset(c0.x + sx * s * 0.22f, c0.y + s * 0.15f), Offset(c0.x + sx * s * 0.08f, c0.y + s * 0.03f))
            dot(c0)
            return@Canvas
        }
        val tgt = xy(1f + v.first, 1f + v.second)
        if (v.first != 0 || v.second != 0) {
            arrow(c0, tgt)
            dot(tgt)
        } else {
            drawCircle(C.accent, 9.dp.toPx(), c0, style = Stroke(2.dp.toPx()))
            dot(c0)
        }
    }
}

private fun DrawScope.dot(c: Offset) {
    drawCircle(Color.White, 6.5.dp.toPx(), c)
    drawCircle(C.accent, 5.dp.toPx(), c)
}

private fun DrawScope.arrow(a: Offset, b: Offset) {
    val w = 3.dp.toPx()
    drawLine(C.accent, a, b, w)
    val ang = atan2(b.y - a.y, b.x - a.x)
    val l = 8.dp.toPx()
    for (d in listOf(2.6f, -2.6f)) {
        drawLine(C.accent, b, Offset(b.x + l * cos(ang + d), b.y + l * sin(ang + d)), w)
    }
}
