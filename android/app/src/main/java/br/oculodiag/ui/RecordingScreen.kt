package br.oculodiag.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import br.oculodiag.EXTRA
import br.oculodiag.EYES
import br.oculodiag.EYE_NAMES
import br.oculodiag.MODES
import br.oculodiag.PAIR_FILE
import br.oculodiag.PupilMonitor
import br.oculodiag.ROLES
import br.oculodiag.ROLE_TITLES
import br.oculodiag.Recorder
import br.oculodiag.SLOW_FACTOR
import br.oculodiag.SLOW_FILES
import br.oculodiag.VIDEO_FILES
import br.oculodiag.Storage
import br.oculodiag.f1
import br.oculodiag.fmt
import br.oculodiag.fmtTime
import br.oculodiag.monotonic
import kotlin.math.max
import kotlin.math.min

class RecordingCtl(app: OculoApp) : ScreenCtl(app) {
    var rec by mutableStateOf<Recorder?>(null)
    var fps by mutableIntStateOf(app.cfg.gravFps)
    var savedText by mutableStateOf("")
    var exported by mutableStateOf<Storage.Exported?>(null)
    /** Anotação: vai numa faixa abaixo da imagem dos vídeos lado a lado. */
    var note by mutableStateOf("")
        private set

    fun changeNote(t: String) {
        note = t
        rec?.setNote(t)
    }
    private val monitors = HashMap<String, PupilMonitor>()   // só com "Medir pupila" ligado
    private var lastSaved: Any? = null

    val state get() = rec?.state ?: "idle"

    // -- pupila ----------------------------------------------------------
    fun togglePupil() {
        if (rec?.activeRegistro == true) return
        app.cfg.gravPupila = !app.cfg.gravPupila
        app.saveCfg()
        syncMonitors()
    }

    /** Ao vivo só para mostrar a marcação: 15 Hz poupa CPU para a gravação.
     *  A medida de todos os quadros é feita ao salvar. */
    private fun syncMonitors(on0: Boolean? = null) {
        val on = on0 ?: (app.cfg.gravPupila && app.current == "rec")
        for (e in EYES) {
            val cam = app.rig.cams.getValue(e)
            val m = monitors[e]
            if (m != null && (!on || m.cam !== cam)) {
                m.stop()
                monitors.remove(e)
            }
            if (on && e !in monitors) monitors[e] = PupilMonitor(cam, 15.0)
        }
    }

    fun monitor(eye: String) = monitors[eye]

    override fun onHide() = syncMonitors(false)

    // -- configuração ----------------------------------------------------
    fun onMode(k: String) {
        if (rec?.activeRegistro == true) return
        app.cfg.gravModo = k
        fps = min(fps, MODES.getValue(k).fps)
        app.cfg.gravFps = fps
        app.saveCfg()
        app.rig.setMode(k)
    }

    fun onFps(v: Int) {
        fps = v
        app.cfg.gravFps = v
    }

    override fun onShow() {
        app.rig.setMode(app.cfg.gravModo)
        syncMonitors(app.cfg.gravPupila)
    }

    override fun canLeave(): Pair<Boolean, String> =
        if (rec?.activeRegistro == true) false to "Salve ou descarte o registro antes de sair da Gravação." else true to ""

    // -- ações ----------------------------------------------------------
    fun start() {
        if (rec?.activeRegistro == true) return
        val rig = app.rig
        if (rig.busy) {
            app.toast("As câmeras ainda estão sendo configuradas…", "warn")
            return
        }
        val live = EYES.filter { rig.cams.getValue(it).ok }
        if (live.isEmpty()) {
            app.toast("Nenhuma câmera com imagem.", "erro")
            return
        }
        if (live.size == 1) app.toast("Gravando só o ${live[0]} — a outra câmera está sem imagem.", "warn", 5000)
        else if (rig.cams.getValue(EXTRA).index != null && !rig.cams.getValue(EXTRA).ok)
            app.toast("Câmera extra sem imagem — gravando só os olhos.", "warn", 5000)
        app.saveCfg()
        val r = Recorder(rig, app.outRoot, app.patientRaw(), fps, rig.modeKey ?: app.cfg.gravModo, app.cfg.gravPupila, note) { folder ->
            val ex = Storage.export(app.ctx, folder)
            app.ui { exported = ex }
            ex?.display
        }
        try {
            r.start()
            rec = r
            savedText = ""
        } catch (ex: Exception) {
            app.toast("Não foi possível iniciar: ${ex.message}", "erro", 8000)
        }
    }

    fun pause() { rec?.takeIf { it.state == "rec" }?.pause() }

    fun resume() { rec?.takeIf { it.state == "paused" }?.resume() }

    fun save() {
        val r = rec ?: return
        if (r.state !in listOf("rec", "paused")) return
        r.pause()
        if (r.frames("OD") + r.frames("OE") == 0) {
            r.discard()
            app.toast("Nada foi gravado — registro descartado.", "warn")
            return
        }
        r.saveAsync()
    }

    fun discard() {
        val r = rec ?: return
        if (r.state !in listOf("rec", "paused")) return
        val wasRec = r.state == "rec"
        r.pause()
        app.ask("Descartar registro", "Apagar o registro atual (${fmtTime(r.elapsed())})?\nIsso não pode ser desfeito.",
            onNo = { if (wasRec) r.resume() }) {
            r.discard()
            app.toast("Registro descartado.", "info")
        }
    }

    override fun onKey(key: String): Boolean {
        val st = state
        when {
            key == "r" && st !in listOf("rec", "paused", "saving") -> start()
            key == "volume" && st !in listOf("rec", "paused", "saving", "stopping") -> start()
            (key == "space" || key == "volume") && st in listOf("rec", "paused") -> if (st == "rec") pause() else resume()
            key == "s" && st in listOf("rec", "paused") -> save()
            key == "Delete" && st in listOf("rec", "paused") -> discard()
            else -> return false
        }
        return true
    }

    override fun tick() {
        if (monitors.isNotEmpty()) syncMonitors()   // OD/OE trocados ou câmera reaberta
        val r = rec ?: return
        if (r.state == "saved" && r.savedPath !== lastSaved) {
            lastSaved = r.savedPath
            val s = r.summary.getJSONObject("olhos")
            val x = r.summary.optJSONObject("camera_extra")
            val extra = if (x != null) " · extra ${x.getInt("quadros")} a ${f1(x.getDouble("fps_efetivo"))} fps" else ""
            var pup = if (r.pupil) " · pupila medida" else ""
            if (!r.summary.isNull("camera_lenta")) pup += " · câmera lenta 1/$SLOW_FACTOR"
            if (r.summary.has("aviso_mp4")) pup += " · alguns vídeos ficaram em AVI"
            val od = s.getJSONObject("OD"); val oe = s.getJSONObject("OE")
            val where = r.exportedTo ?: "pasta do app: ${r.savedPath?.absolutePath}"
            savedText = "✓ Salvo em $where   ·   OD ${od.getInt("quadros")} quadros a ${f1(od.getDouble("fps_efetivo"))} fps" +
                " · OE ${oe.getInt("quadros")} a ${f1(oe.getDouble("fps_efetivo"))} fps$extra$pup"
            app.toast("Registro salvo.", "ok")
        }
        if (r.state == "error" && !r.reported) {
            r.reported = true
            app.toast("Erro ao salvar: ${r.error}. Os arquivos ficaram em ${r.tmp.absolutePath}", "erro", 12000)
        }
    }
}

@Composable
fun RecordingScreen(app: OculoApp) {
    val ctl = app.rec
    @Suppress("UNUSED_VARIABLE") val t = app.tick
    val rig = app.rig
    val r = ctl.rec
    val st = ctl.state
    val active = st in listOf("rec", "paused")
    val busySave = st in listOf("saving", "stopping")
    val extraShown = rig.cams.getValue(EXTRA).index != null
    val roles = if (extraShown) ROLES else EYES
    PreviewColumn(roles.size) { ph ->
        Row(Modifier.fillMaxWidth().height(ph), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (eye in roles) {
                val (fr, info0, _) = ctl.camView(eye)
                val m = ctl.monitor(eye)
                var info = info0
                if (m != null && fr != null) {
                    val rd = m.latest?.second
                    info = "${rig.cams.getValue(eye).fps.toInt()} fps · pupila " + (rd?.let { f1(it.mm) + " mm" } ?: "--")
                }
                val hl = when (st) { "rec" -> C.rec; "paused" -> C.warn; else -> null }
                PreviewCard(ROLE_TITLES.getValue(eye), EYE_NAMES.getValue(eye), info, Modifier.weight(1f).fillMaxHeight(),
                    highlight = hl) { v ->
                    v.provider = {
                        val (f, _, msg) = ctl.camView(eye)
                        val lt = ctl.monitor(eye)?.latest
                        // quadro e medida do mesmo instante
                        if (f != null && lt != null && f.t - lt.first.t < 0.3) Shown(lt.first, msg, lt.second, pupil = true)
                        else Shown(f, msg)
                    }
                    when (ctl.state) {
                        "rec" -> {
                            v.badge = "●  REC"
                            v.badgeColor = if ((monotonic() * 2).toLong() % 2 == 0L) C.rec.argb() else 0xFFA8323D.toInt()
                        }
                        "paused" -> { v.badge = "❚❚  PAUSADO"; v.badgeColor = 0xFFA36D12.toInt() }
                        else -> v.badge = null
                    }
                }
            }
        }
        // a anotação como vai sair no vídeo: faixa abaixo da imagem
        if (ctl.note.isNotBlank()) {
            Box(Modifier.fillMaxWidth().padding(top = 8.dp).background(Color.Black)
                .border(2.dp, Color(0xFF4C8DFF)).padding(horizontal = 12.dp, vertical = 6.dp)) {
                Label(ctl.note.trim(), Color.White, 16.sp, bold = true, maxLines = 1)
            }
        }
        // controles
        Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp)).background(C.card).padding(10.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Label("Anotação", C.muted, 12.sp)
                HSpace(6.dp)
                var menu by remember { mutableStateOf(false) }
                Box {
                    RBtn("Textos ▾", { menu = true }, height = 34.dp, fontSize = 12.sp)
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false },
                        modifier = Modifier.background(C.card2)) {
                        for (t in app.notes) DropdownMenuItem(text = { Text(t, color = C.text) },
                            onClick = { menu = false; ctl.changeNote(t) })
                        DropdownMenuItem(text = { Text("Editar lista…", color = C.accent) },
                            onClick = { menu = false; app.prefs = "anotacoes" })
                    }
                }
                HSpace(6.dp)
                val focus = LocalFocusManager.current
                BasicTextField(
                    value = ctl.note,
                    onValueChange = { ctl.changeNote(it) },
                    singleLine = true,
                    textStyle = TextStyle(color = C.text, fontSize = 14.sp),
                    cursorBrush = SolidColor(C.text),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    modifier = Modifier.weight(1f)
                        .onFocusChanged { app.patientFocused = it.isFocused }
                        .clip(RoundedCornerShape(6.dp)).background(C.card2)
                        .border(1.dp, C.border, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
                HSpace(6.dp)
                RBtn("✕", { ctl.changeNote("") }, kind = "ghost", height = 34.dp, fontSize = 12.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("Resolução", C.muted, 12.sp)
                HSpace(6.dp)
                Segmented(MODES.values.map { it.key to it.rotulo }, app.cfg.gravModo, { ctl.onMode(it) },
                    enabled = !active && !busySave, height = 32.dp, fontSize = 12.sp)
                HSpace(14.dp)
                Label("FPS alvo", C.muted, 12.sp)
                val maxFps = MODES.getValue(app.cfg.gravModo).fps
                Slider(
                    value = ctl.fps.coerceIn(1, maxFps).toFloat(),
                    onValueChange = { ctl.onFps(it.toInt().coerceIn(1, maxFps)) },
                    onValueChangeFinished = { app.saveCfg() },
                    valueRange = 1f..maxFps.toFloat(),
                    enabled = !active && !busySave,
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.accent, inactiveTrackColor = C.card3),
                    modifier = Modifier.width(170.dp).height(32.dp).padding(horizontal = 6.dp),
                )
                Label("${ctl.fps}", C.text, 16.sp, bold = true, modifier = Modifier.width(40.dp))
                val cams = EYES.associateWith { rig.cams.getValue(it).fps }
                val live = cams.values.filter { it > 1 }
                val eff = if (live.isNotEmpty()) {
                    val ext = if (extraShown) " · extra ${f1(rig.cams.getValue(EXTRA).fps)}" else ""
                    "câmeras: OD ${f1(cams.getValue("OD"))} · OE ${f1(cams.getValue("OE"))}$ext fps\n" +
                        "grava ≈ ${min(ctl.fps.toDouble(), live.min()).toInt()} fps"
                } else "câmeras sem imagem"
                Label(eff, C.muted, 11.sp, modifier = Modifier.weight(1f))
                RBtn("◎ Medir pupila", { ctl.togglePupil() }, selected = app.cfg.gravPupila, enabled = !active && !busySave,
                    height = 32.dp, fontSize = 12.sp)
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                val (label, col) = when (st) {
                    "rec" -> "● GRAVANDO" to C.rec
                    "paused" -> "❚❚ PAUSADO" to C.warn
                    "saving", "stopping" -> "SALVANDO" to C.accent
                    "saved" -> "SALVO" to C.ok
                    "error" -> "ERRO" to C.rec
                    else -> "PRONTO" to C.muted
                }
                Column(Modifier.width(130.dp)) {
                    Label(label, col, 10.sp, bold = true)
                    Label(if (r != null && active) fmtTime(r.elapsed()) else if (busySave) fmtTime(r?.elapsed() ?: 0.0) else "00:00.0",
                        C.text, 24.sp, bold = true, mono = true)
                }
                val counts = when {
                    r != null && active -> {
                        val el = max(r.elapsed(), 1e-3)
                        val seg = if (r.segment > 1) "  ·  trecho ${r.segment}" else ""
                        val drop = if (r.dropped() > 0) "  ·  ${r.dropped()} perdidos" else ""
                        val lines = mutableListOf(
                            fmt("OD %6d q · %5.1f fps$seg", r.frames("OD"), r.frames("OD") / el),
                            fmt("OE %6d q · %5.1f fps$drop", r.frames("OE"), r.frames("OE") / el))
                        if (EXTRA in r.roles) lines += fmt("Ex %6d q · %5.1f fps", r.frames(EXTRA), r.frames(EXTRA) / el)
                        lines.joinToString("\n")
                    }
                    r != null && busySave -> "salvando… ${(r.progress * 100).toInt()}%"
                    else -> ""
                }
                Label(counts, C.muted, 11.sp, mono = true, modifier = Modifier.weight(1f))
                // Gravar / Pausar / Continuar ocupam o MESMO lugar
                when (st) {
                    "rec" -> RBtn("❚❚  Pausar", { ctl.pause() }, height = 44.dp, modifier = Modifier.width(150.dp))
                    "paused" -> RBtn("▶  Continuar", { ctl.resume() }, kind = "primary", height = 44.dp, modifier = Modifier.width(150.dp))
                    else -> RBtn("●  Gravar", { ctl.start() }, kind = "danger", enabled = !busySave, height = 44.dp,
                        modifier = Modifier.width(150.dp))
                }
                HSpace(6.dp)
                RBtn("✓  Salvar registro", { ctl.save() }, kind = "success", enabled = active, height = 44.dp)
                HSpace(6.dp)
                RBtn("Descartar", { ctl.discard() }, enabled = active, height = 44.dp)
                HSpace(6.dp)
                RBtn("Pasta ↗", { app.openOutput() }, kind = "ghost", height = 44.dp)
            }
            if (ctl.savedText.isNotEmpty() && st == "saved") {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label(ctl.savedText, C.ok, 11.sp, modifier = Modifier.weight(1f), maxLines = 2)
                    val ex = ctl.exported
                    val names = ctl.rec?.finalNames.orEmpty()
                    val main = listOf(PAIR_FILE, VIDEO_FILES.getValue("OD"), VIDEO_FILES.getValue("OE"))
                        .mapNotNull { names[it] }.firstOrNull { ex?.uris?.containsKey(it) == true }
                    val slow = names[SLOW_FILES.getValue(PAIR_FILE)]?.takeIf { ex?.uris?.containsKey(it) == true }
                    fun mime(n: String) = if (n.endsWith(".mp4")) "video/mp4" else "video/x-msvideo"
                    if (main != null) RBtn("Abrir vídeo", { Storage.open(app.ctx, ex!!.uris.getValue(main), mime(main)) },
                        height = 30.dp, fontSize = 12.sp)
                    if (slow != null) {
                        HSpace(6.dp)
                        RBtn("Câmera lenta", { Storage.open(app.ctx, ex!!.uris.getValue(slow), mime(slow)) },
                            height = 30.dp, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}
