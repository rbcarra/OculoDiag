package br.oculodiag

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.CameraSelector
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class CamKind { UVC, PHONE, SIM }

/** Uma câmera disponível. `index` identifica a câmera nesta sessão; `id` é
 *  o que fica salvo na configuração para reconhecê-la depois. */
class CamEntry(
    val index: Int, val id: String, val label: String, val kind: CamKind,
    val usb: UsbDevice? = null, val back: Boolean = true,
)

const val PHONE_BACK = 100
const val PHONE_FRONT = 101
private const val ACTION_USB_PERMISSION = "br.oculodiag.USB_PERMISSION"

/**
 * As câmeras dos dois olhos, a extra (opcional) e a configuração. A extra só
 * abre se o usuário escolheu uma câmera para ela, e nunca tira a câmera de um
 * olho. Abrir/fechar é lento, então toda operação de hardware roda
 * serializada numa thread própria.
 *
 * Os olhos só usam câmeras USB (UVC); a extra pode ser também a câmera
 * traseira ou frontal do aparelho.
 */
class CameraRig(private val ctx: Context, val cfg: Config, private val saveCb: () -> Unit) {
    val sim get() = cfg.simular
    @Volatile var cams: Map<String, Camera> = ROLES.associateWith { Camera(it) }
        private set
    @Volatile var modeKey: String? = null
    @Volatile var available: List<CamEntry> = emptyList()
        private set
    private val jobs = Executors.newSingleThreadExecutor { r -> Thread(r, "rig").apply { isDaemon = true } }
    private val pending = AtomicInteger(0)
    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    init {
        applyCfg()
    }

    private fun applyCfg() {
        for (e in ROLES) {
            val c = cfg.cameras.getValue(e)
            cams.getValue(e).rotation = c.rotation
            cams.getValue(e).flip = c.flip
            cams.getValue(e).roi = cleanRoi(c.roi)
        }
    }

    // -- fila de trabalho -------------------------------------------------
    private fun submit(fn: () -> Unit) {
        pending.incrementAndGet()
        jobs.execute {
            try {
                fn()
            } catch (ex: Throwable) {
                Log.w("OculoDiag", "[câmeras] $ex")
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    val busy: Boolean get() = pending.get() > 0

    // -- descoberta e atribuição -----------------------------------------
    private fun requestPermission(dev: UsbDevice): Boolean {
        if (usb.hasPermission(dev)) return true
        val latch = CountDownLatch(1)
        var granted = false
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d: UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                if (d == null || d.deviceName == dev.deviceName) {
                    granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    latch.countDown()
                }
            }
        }
        ContextCompat.registerReceiver(ctx, rcv, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(ctx, dev.deviceId,
                Intent(ACTION_USB_PERMISSION).setPackage(ctx.packageName), flags)
            usb.requestPermission(dev, pi)
            latch.await(60, TimeUnit.SECONDS)
        } finally {
            ctx.unregisterReceiver(rcv)
        }
        return granted || usb.hasPermission(dev)
    }

    fun scan() {
        if (sim) {
            available = (0 until 3).map { CamEntry(it, "sim$it", "#$it · câmera simulada", CamKind.SIM) }
            return
        }
        val out = mutableListOf<CamEntry>()
        val devs = usb.deviceList.values.filter { isUvc(it) }.sortedBy { it.deviceName }
        val perVidPid = HashMap<String, Int>()
        devs.forEachIndexed { i, dev ->
            val ok = requestPermission(dev)
            val vp = String.format("%04x:%04x", dev.vendorId, dev.productId)
            val k = perVidPid.getOrDefault(vp, 0)
            perVidPid[vp] = k + 1
            // número de série quando existe; senão a ordem entre câmeras iguais
            val serial = if (ok) try { dev.serialNumber } catch (_: SecurityException) { null } else null
            val id = "uvc:$vp:" + (serial?.takeIf { it.isNotBlank() } ?: "#$k")
            val name = (if (ok) dev.productName else null)?.trim()?.ifEmpty { null } ?: "câmera USB"
            val port = dev.deviceName.substringAfter("/dev/bus/usb/")
            out += CamEntry(i, id, "#$i · $name · USB $port" + (if (ok) "" else " · sem permissão"), CamKind.UVC, usb = dev)
        }
        try {
            val p = ProcessCameraProvider.getInstance(ctx).get(5, TimeUnit.SECONDS)
            if (p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA))
                out += CamEntry(PHONE_BACK, "phone:back", "aparelho · câmera traseira", CamKind.PHONE, back = true)
            if (p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA))
                out += CamEntry(PHONE_FRONT, "phone:front", "aparelho · câmera frontal", CamKind.PHONE, back = false)
        } catch (ex: Exception) {
            Log.w("OculoDiag", "câmeras do aparelho: $ex")
        }
        available = out
    }

    private fun entry(index: Int?) = available.firstOrNull { it.index == index }

    private fun eyeCandidates() = available.filter { it.kind != CamKind.PHONE }.map { it.index }

    private fun resolve(): Map<String, Int?> {
        val byId = available.associate { it.id to it.index }
        val idxs = available.map { it.index }
        val eyeIdx = eyeCandidates()
        val used = mutableSetOf<Int>()
        val out = mutableMapOf<String, Int?>()
        out[EXTRA] = null                 // versão mobile: só as câmeras dos olhos
        for (e in EYES) {
            val cc = cfg.cameras.getValue(e)
            var idx: Int? = cc.id?.let { byId[it] }
            // a extra só volta pelo número se não tinha id (o número muda entre conexões)
            if (idx == null && cc.index in idxs && cc.index !in used && (e != EXTRA || cc.id == null)) idx = cc.index
            if (e != EXTRA && idx != null && idx !in eyeIdx) idx = null
            if (idx in used) idx = null
            out[e] = idx
            if (idx != null) used += idx
        }
        for (e in EYES) {
            if (out[e] == null) {
                eyeIdx.firstOrNull { it !in used }?.let { out[e] = it; used += it }
            }
        }
        return out
    }

    private fun assign(eye: String, index: Int?) {
        val cc = cfg.cameras.getValue(eye)
        cc.index = index
        cc.id = entry(index)?.id
    }

    fun labelFor(index: Int?): String = entry(index)?.label ?: if (index == null) "—" else "#$index"

    private fun makeSource(e: CamEntry, extra: Boolean): FrameSource = when (e.kind) {
        CamKind.UVC -> UvcSource(ctx, e.usb!!)
        CamKind.PHONE -> PhoneSource(ctx, e.back)
        CamKind.SIM -> SimSource(e.index, scene = extra)
    }

    private fun openCam(role: String, index: Int?, mode: String) {
        val cam = cams.getValue(role)
        cam.open(entry(index), mode) { makeSource(it, role == EXTRA) }
    }

    // -- operações --------------------------------------------------------
    /** (Re)descobre as câmeras e abre as duas no modo pedido. */
    fun start(modeKey: String) {
        this.modeKey = modeKey
        submit {
            cams.values.forEach { it.close() }
            scan()
            val idx = resolve()
            this.modeKey = modeKey
            for (e in ROLES) {
                assign(e, idx[e])
                openCam(e, idx[e], if (e == EXTRA) EXTRA_MODE else modeKey)
            }
            saveCb()
        }
    }

    /** Liga/desliga a simulação: reabre tudo com a configuração do modo novo. */
    fun reload() {
        applyCfg()
        start(modeKey ?: MOTILITY_MODE)
    }

    fun setMode(modeKey: String, force: Boolean = false) {
        if (modeKey == this.modeKey && !force) return
        this.modeKey = modeKey
        submit {
            // fecha as duas antes de abrir: libera banda USB
            // (a extra fica como está: o modo dela não muda)
            val idx = EYES.associateWith { cams.getValue(it).index }
            EYES.forEach { cams.getValue(it).close() }
            EYES.forEach { openCam(it, idx[it], modeKey) }
        }
    }

    /** Troca OD <-> OE. Rotação e espelhamento acompanham a câmera física. */
    fun swap() {
        val a = cams.getValue("OD")
        val b = cams.getValue("OE")
        b.eye = "OD"
        a.eye = "OE"
        cams = mapOf("OD" to b, "OE" to a, EXTRA to cams.getValue(EXTRA))
        val c = cfg.cameras
        val od = c.getValue("OD")
        c["OD"] = c.getValue("OE")
        c["OE"] = od
        saveCb()
    }

    /** Gira/espelha e leva o recorte junto (ele continua sobre o olho). */
    fun setOrientation(eye: String, rotation: Int? = null, flip: Boolean? = null) {
        val cam = cams.getValue(eye)
        val cc = cfg.cameras.getValue(eye)
        var roi = cam.roi
        if (rotation != null) {
            roi = roiRotate(roi, Math.floorMod(rotation - cam.rotation, 360))
            cam.rotation = Math.floorMod(rotation, 360)
            cc.rotation = cam.rotation
        }
        if (flip != null && flip != cam.flip) {
            roi = roiFlip(roi)
            cam.flip = flip
            cc.flip = flip
        }
        cam.roi = roi
        cc.roi = roi
        saveCb()
    }

    fun setRoi(eye: String, roi: DoubleArray?) {
        val r = cleanRoi(roi)
        cams.getValue(eye).roi = r
        cfg.cameras.getValue(eye).roi = r
        saveCb()
    }

    /** Passa este papel para a próxima câmera da lista. Num olho: só câmeras
     *  USB; se a escolhida é a do outro olho, equivale a trocar OD <-> OE. Na
     *  extra: 'nenhuma' + o que não está nos olhos. */
    fun cycle(eye: String, step: Int) {
        var idxs: List<Int?> = if (eye == EXTRA) {
            val eyesIdx = EYES.map { cams.getValue(it).index }.toSet()
            listOf<Int?>(null) + available.map { it.index }.filter { it !in eyesIdx }
        } else eyeCandidates()
        if (idxs.isEmpty()) return
        val cur = cams.getValue(eye).index
        val pos = idxs.indexOf(cur)
        val new = idxs[Math.floorMod(pos + step, idxs.size)]
        if (eye != EXTRA) {
            val other = if (eye == "OD") "OE" else "OD"
            if (new == cams.getValue(other).index) {
                swap()
                return
            }
        }
        if (new == cur) return
        val mode = if (eye == EXTRA) EXTRA_MODE else (modeKey ?: MOTILITY_MODE)
        val steal = eye != EXTRA && new != null && new == cams.getValue(EXTRA).index
        submit {
            if (steal) {
                cams.getValue(EXTRA).open(null, EXTRA_MODE) { makeSource(it, true) }
                assign(EXTRA, null)
            }
            assign(eye, new)
            openCam(eye, new, mode)
            saveCb()
        }
    }

    fun snapshot(): Map<String, Frame?> = EYES.associateWith { cams.getValue(it).latest }

    fun shutdown() {
        submit { cams.values.forEach { it.close() } }
        jobs.shutdown()
    }
}
