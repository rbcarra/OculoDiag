package br.oculodiag.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import br.oculodiag.CameraRig
import br.oculodiag.Config
import br.oculodiag.EXTRA
import br.oculodiag.MODES
import br.oculodiag.MOTILITY_MODE
import br.oculodiag.ROLES
import br.oculodiag.ROLE_TITLES
import br.oculodiag.Storage
import br.oculodiag.f1
import java.io.File

class ToastMsg(val text: String, val kind: String, val until: Long)

class Confirm(val title: String, val text: String, val onYes: () -> Unit, val onNo: () -> Unit = {})

/** Uma tela: ciclo de vida igual ao da versão desktop. */
abstract class ScreenCtl(val app: OculoApp) {
    open fun onShow() {}
    open fun onHide() {}
    open fun tick() {}
    open fun onKey(key: String): Boolean = false
    open fun canLeave(): Pair<Boolean, String> = true to ""

    /** (quadro, info, mensagem) para uma prévia. */
    fun camView(eye: String): Triple<br.oculodiag.Frame?, String, String> {
        val cam = app.rig.cams.getValue(eye)
        val fr = cam.latest
        val st = cam.statusNow
        if (fr != null && st == "ok") return Triple(fr, "${f1(cam.fps)} fps · ${fr.img.w}×${fr.img.h}", "")
        val msg = when {
            app.rig.busy || st == "abrindo" -> "abrindo câmera…"
            st == "sem câmera" -> if (eye == EXTRA) "câmera extra desligada\n(opcional · escolha com ◀ ▶ na tela Câmeras)"
            else "nenhuma câmera atribuída\n(use ◀ ▶ na tela Câmeras)"
            else -> "sem imagem\n($st)"
        }
        return Triple(null, "", msg)
    }
}

/** Estado do app inteiro (o App do Python). Vive enquanto o processo vive:
 *  girar a tela ou trocar de app não fecha as câmeras. */
class OculoApp(val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    val cfgFile = File(ctx.filesDir, "oculodiag.json")
    val cfg: Config = Config.load(cfgFile).also { C.apply(it.tema) }
    val rig = CameraRig(ctx, cfg) { saveCfg() }
    val outRoot: File get() = Storage.workRoot(ctx)

    var tick by mutableLongStateOf(0L)
        private set
    var current by mutableStateOf<String?>(null)
        private set
    var patient by mutableStateOf("")
    var patientFocused = false
    var toast by mutableStateOf<ToastMsg?>(null)
        private set
    var confirm by mutableStateOf<Confirm?>(null)
    /** Preferências abertas? ("anotacoes" = abrir já no campo de novo texto) */
    var prefs by mutableStateOf<String?>(null)
    /** Lista de anotações (cópia observável de cfg.anotacoes). */
    val notes = androidx.compose.runtime.mutableStateListOf<String>().apply { addAll(cfg.anotacoes) }
    var statusLine by mutableStateOf("")
    /** Resolução atual das câmeras (quadrado na barra superior); "…" enquanto configura. */
    var resolution by mutableStateOf("—")
        private set
    private var started = false

    val cam = CamerasCtl(this)
    val mot = MotilityCtl(this)
    val rec = RecordingCtl(this)
    val pup = PupilCtl(this)
    val screens: Map<String, ScreenCtl> = mapOf("cam" to cam, "mot" to mot, "rec" to rec, "pup" to pup)

    fun saveCfg() = cfg.save(cfgFile)

    fun saveNotes() {
        cfg.anotacoes.clear()
        cfg.anotacoes.addAll(notes)
        saveCfg()
    }

    fun setTheme(name: String) {
        cfg.tema = name
        C.apply(name)
        saveCfg()
    }

    fun openOutput() {
        if (!Storage.openFolder(ctx)) toast("Os exames ficam em Documentos/${Storage.PUBLIC_DIR} (abra pelo gerenciador de arquivos).", "info", 6000)
    }

    fun patientRaw() = patient.trim()

    fun ui(fn: () -> Unit) = main.post(fn)

    /** Chamado quando a permissão de câmera foi respondida. */
    fun startOnce() {
        if (started) return
        started = true
        rig.start(MOTILITY_MODE)
        show("cam")
    }

    fun show(key: String) {
        if (current == key) return
        current?.let { cur ->
            val (ok, msg) = screens.getValue(cur).canLeave()
            if (!ok) {
                toast(msg, "warn")
                return
            }
            screens.getValue(cur).onHide()
        }
        current = key
        screens.getValue(key).onShow()
    }

    fun toast(msg: String, kind: String = "info", ms: Long = 3800) {
        val t = ToastMsg(msg, kind, System.currentTimeMillis() + ms)
        if (Looper.myLooper() == Looper.getMainLooper()) toast = t else ui { toast = t }
    }

    fun ask(title: String, text: String, onNo: () -> Unit = {}, onYes: () -> Unit) {
        confirm = Confirm(title, text, onYes, onNo)
    }

    /** Teclado (Bluetooth/USB) e botões de volume. */
    fun onKey(key: String): Boolean {
        if (key in listOf("F1", "F2", "F3", "F4")) {
            show(mapOf("F1" to "cam", "F2" to "mot", "F3" to "rec", "F4" to "pup").getValue(key))
            return true
        }
        val cur = current ?: return false
        return screens.getValue(cur).onKey(key)
    }

    /** ~15×/s: atualiza a tela atual (os vídeos se atualizam sozinhos). */
    fun onTick() {
        tick += 1
        toast?.let { if (System.currentTimeMillis() > it.until) toast = null }
        val cur = current ?: return
        try {
            screens.getValue(cur).tick()
        } catch (ex: Exception) {
            android.util.Log.w("OculoDiag", "[interface] $ex")
        }
        if (tick % 5 == 0L) {
            val parts = ArrayList<String>()
            for (e in ROLES) {
                val c = rig.cams.getValue(e)
                if (e == EXTRA && c.index == null) continue
                parts += if (c.ok) "${ROLE_TITLES[e]} ${rig.labelFor(c.index).split(" · ")[0]} ${f1(c.fps)} fps"
                else "${ROLE_TITLES[e]} ${c.statusNow}"
            }
            val mode = rig.modeKey?.let { MODES[it]?.rotulo } ?: "—"
            val busy = if (rig.busy) "   ·   configurando câmeras…" else ""
            resolution = if (rig.busy) "…" else rig.modeKey?.let { MODES[it] }?.let { "${it.w}×${it.h}" } ?: "—"
            statusLine = parts.joinToString("   ·   ") + "   ·   $mode$busy" + if (cfg.simular) "   ·   SIMULAÇÃO" else ""
        }
    }

    /** Uma câmera USB foi ligada: procura de novo, se nada está gravando. */
    fun onUsbChanged(attached: Boolean) {
        if (rec.rec?.activeRegistro == true || pup.running) {
            toast(if (attached) "Câmera USB conectada — termine o registro e use Procurar." else
                "Uma câmera USB foi desconectada!", "warn", 6000)
            return
        }
        if (attached) {
            toast("Câmera USB conectada — procurando câmeras…", "info", 2500)
            rig.start(rig.modeKey ?: MOTILITY_MODE)
        } else toast("Uma câmera USB foi desconectada.", "warn")
    }
}
