package br.oculodiag.ui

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import br.oculodiag.EXTRA
import br.oculodiag.EYES
import br.oculodiag.EYE_NAMES
import br.oculodiag.MOTILITY_MODE
import br.oculodiag.ROLE_TITLES
import br.oculodiag.Storage
import br.oculodiag.cleanRoi
import br.oculodiag.roiFromFrame
import br.oculodiag.roiToFrame

class CamerasCtl(app: OculoApp) : ScreenCtl(app) {
    var editing by mutableStateOf<String?>(null)     // olho cujo recorte está sendo editado
        private set
    var editRect: DoubleArray? = null
    var editVersion by mutableIntStateOf(0)
    var showHelp by mutableStateOf(false)

    // -- recorte ----------------------------------------------------------
    fun roiStart(eye: String) {
        if (editing != null && editing != eye) roiCancel()
        val cam = app.rig.cams.getValue(eye)
        if (cam.latest == null) {
            app.toast("Essa câmera está sem imagem.", "warn")
            return
        }
        editRect = roiToFrame(cam.roi, cam.modeKey)    // o editor trabalha no quadro do modo atual
        editing = eye
    }

    private fun roiEnd() {
        editing = null
        editRect = null
    }

    fun roiApply() {
        val eye = editing ?: return
        val rect = roiFromFrame(cleanRoi(editRect), app.rig.cams.getValue(eye).modeKey)
        app.rig.setRoi(eye, rect)
        roiEnd()
        app.toast(if (rect != null) "$eye: recorte aplicado." else "$eye: quadro inteiro.", "ok", 1800)
    }

    fun roiCancel() = roiEnd()

    fun roiResetEdit() {
        editRect = null
        editVersion++
    }

    fun roiClear(eye: String) {
        if (app.rig.cams.getValue(eye).roi != null) {
            app.rig.setRoi(eye, null)
            app.toast("$eye: quadro inteiro.", "ok", 1600)
        }
    }

    override fun onKey(key: String): Boolean {
        if (editing != null && key == "Return") { roiApply(); return true }
        if (editing != null && key == "Escape") { roiCancel(); return true }
        return false
    }

    override fun onHide() = roiEnd()

    fun rotate(eye: String, d: Int) {
        if (editing != null) roiCancel()
        app.rig.setOrientation(eye, rotation = app.rig.cams.getValue(eye).rotation + d)
    }

    fun flip(eye: String) {
        if (editing != null) roiCancel()
        app.rig.setOrientation(eye, flip = !app.rig.cams.getValue(eye).flip)
    }

    fun cycle(eye: String, step: Int) {
        val rig = app.rig
        if (rig.busy) return
        roiCancel()
        if (eye == EXTRA) {
            val eyesIdx = EYES.map { rig.cams.getValue(it).index }.toSet()
            if (rig.available.none { it.index !in eyesIdx }) {
                app.toast("Nenhuma câmera livre para a extra (as outras estão nos olhos).", "warn")
                return
            }
        } else if (rig.available.count { it.kind != br.oculodiag.CamKind.PHONE } < 2 && rig.cams.getValue(eye).index != null) {
            app.toast("Só uma câmera USB encontrada.", "warn")
        }
        rig.cycle(eye, step)
    }

    fun swap() {
        if (!app.rig.busy) {
            roiCancel()
            app.rig.swap()
            app.toast("OD e OE trocados.", "ok", 1800)
        }
    }

    fun reconnect() {
        if (!app.rig.busy) {
            app.rig.start(app.rig.modeKey ?: MOTILITY_MODE)
            app.toast("Procurando câmeras…", "info", 2000)
        }
    }

    fun toggleSim() {
        if (app.rig.busy) return
        if (app.rec.rec?.activeRegistro == true || app.pup.running) {
            app.toast("Termine o registro antes de mudar.", "warn")
            return
        }
        roiCancel()
        app.cfg.simular = !app.cfg.simular
        app.saveCfg()
        app.rig.reload()
        app.toast(if (app.cfg.simular) "Simulação ligada: olhos sintéticos, sem câmeras." else "Simulação desligada.", "info")
    }
}

private val STEPS = listOf(
    "1" to "Peça ao paciente que olhe para CIMA → a pupila deve SUBIR na tela. Se não, gire 90° com ↺ / ↻.",
    "2" to "Peça que olhe para a DIREITA DELE → a pupila deve ir para a ESQUERDA da tela (vista de frente). " +
        "Se for para o outro lado, use Espelhar.",
    "3" to "O olho direito (OD) fica à esquerda da tela. Se estiverem trocados, use ⇄ Trocar.",
    "4" to "Recorte (✂) a região de cada olho para centralizá-lo. O recorte vale para a motilidade, a pupila e a gravação.",
    "5" to "Câmera extra (opcional: a câmera do aparelho ou outra USB): escolha com ◀ ▶. Ela só é gravada na tela Gravação.",
)

@Composable
fun CamerasScreen(app: OculoApp) {
    val ctl = app.cam
    @Suppress("UNUSED_VARIABLE") val t = app.tick
    val rig = app.rig
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.card)
                .clickable { ctl.showHelp = !ctl.showHelp }.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label("Identifique e oriente cada câmera", C.text, 14.sp, bold = true, modifier = Modifier.weight(1f))
            Label(if (ctl.showHelp) "ocultar ▴" else "como fazer ▾", C.accent, 12.sp)
        }
        if (ctl.showHelp) {
            Column(Modifier.fillMaxWidth().background(C.card).padding(horizontal = 12.dp, vertical = 4.dp)) {
                for ((n, s) in STEPS) Row(Modifier.padding(vertical = 2.dp)) {
                    Label(n, C.accent, 12.sp, bold = true, modifier = Modifier.width(18.dp))
                    Label(s, C.muted, 12.sp)
                }
            }
        }
        Row(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            CamColumn(app, "OD", Modifier.weight(1f))
            Column(Modifier.fillMaxHeight().padding(horizontal = 8.dp), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(if (rig.busy) C.disBg else C.accent)
                        .clickable(enabled = !rig.busy) { ctl.swap() },
                    contentAlignment = Alignment.Center,
                ) { Text("⇄", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold) }
                Label("Trocar\nOD ↔ OE", C.muted, 11.sp, modifier = Modifier.padding(top = 4.dp))
            }
            CamColumn(app, "OE", Modifier.weight(1f))
            HSpace(12.dp)
            CamColumn(app, EXTRA, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RBtn("Procurar / reconectar câmeras", { ctl.reconnect() }, enabled = !rig.busy)
            HSpace(8.dp)
            RBtn(if (app.cfg.simular) "Simulação: ligada" else "Simulação: desligada", { ctl.toggleSim() },
                kind = "ghost", selected = app.cfg.simular)
            Label("Salvar em: Documentos/${Storage.PUBLIC_DIR}", C.muted, 12.sp,
                modifier = Modifier.weight(1f).padding(start = 12.dp))
        }
    }
}

@Composable
private fun CamColumn(app: OculoApp, eye: String, modifier: Modifier) {
    val ctl = app.cam
    val rig = app.rig
    val cam = rig.cams.getValue(eye)
    val (fr, info0, msg) = ctl.camView(eye)
    val isEditing = ctl.editing == eye
    @Suppress("UNUSED_VARIABLE") val ev = ctl.editVersion
    var info = if (fr != null) "${cam.fps.toInt()} fps" else info0
    var extra = " · ${cam.rotation}°" + (if (cam.flip) " · esp." else "")
    if (isEditing && fr != null) info = "editando recorte"
    else if (fr != null && cam.roi != null) extra += " · ✂"
    Column(modifier) {
        PreviewCard(ROLE_TITLES.getValue(eye), EYE_NAMES.getValue(eye), if (fr != null) info + extra else info,
            Modifier.weight(1f).fillMaxWidth()) { v ->
            v.provider = {
                val (f, _, m) = ctl.camView(eye)
                Shown(f, m, full = ctl.editing == eye)
            }
            v.editing = ctl.editing == eye
            v.editRect = ctl.editRect
            v.onEdit = { r -> ctl.editRect = r }
            if (ctl.editing == eye) v.invalidate()
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            RBtn("↺", { ctl.rotate(eye, -90) }, fontSize = 17.sp, height = 34.dp)
            RBtn("↻", { ctl.rotate(eye, 90) }, fontSize = 17.sp, height = 34.dp)
            RBtn("Espelhar", { ctl.flip(eye) }, selected = cam.flip, height = 34.dp, fontSize = 12.sp,
                modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RBtn("◀", { ctl.cycle(eye, -1) }, height = 34.dp)
            Label(if (cam.index != null) rig.labelFor(cam.index) else if (eye == EXTRA) "nenhuma" else "—",
                C.muted, 11.sp, maxLines = 2, modifier = Modifier.weight(1f).padding(horizontal = 4.dp))
            RBtn("▶", { ctl.cycle(eye, 1) }, height = 34.dp)
        }
        if (eye != EXTRA) {      // sem recorte na extra: ela é gravada inteira
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (isEditing) {
                    RBtn("✓ Aplicar", { ctl.roiApply() }, kind = "primary", height = 34.dp, fontSize = 12.sp,
                        modifier = Modifier.weight(1f))
                    RBtn("Cancelar", { ctl.roiCancel() }, height = 34.dp, fontSize = 12.sp)
                    RBtn("Limpar", { ctl.roiResetEdit() }, kind = "ghost", height = 34.dp, fontSize = 12.sp)
                } else {
                    RBtn("✂ Recortar", { ctl.roiStart(eye) }, height = 34.dp, fontSize = 12.sp,
                        modifier = Modifier.weight(1f))
                    RBtn("Quadro inteiro", { ctl.roiClear(eye) }, enabled = cam.roi != null, height = 34.dp,
                        fontSize = 12.sp)
                }
            }
        }
        // mensagem da câmera (ex. FPS diferente do pedido, modo não suportado)
        if (cam.note.isNotEmpty()) Label(cam.note, C.warn, 10.sp, maxLines = 2, modifier = Modifier.padding(top = 2.dp))
    }
}
