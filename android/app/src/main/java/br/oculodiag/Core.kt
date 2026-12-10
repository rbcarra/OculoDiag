package br.oculodiag

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/*
 * OculoDiag para Android -- tradução direta do oculo_diag.py 1.2.
 *
 * Duas câmeras IR near-eye (HBVCAM-1914S V44 / GC0308) num hub USB-C e uma
 * câmera extra opcional (a do próprio aparelho, ou outra UVC).
 * Quatro telas: Câmeras, Motilidade, Gravação e Pupila.
 * Toda imagem é mostrada e salva na VISTA DO EXAMINADOR: OD à esquerda.
 */

const val VERSION = "1.6-android"

/** Textos prontos para a anotação da gravação (editáveis em Preferências). */
val DEFAULT_NOTES = listOf("Dix-Hallpike para direita", "Dix-Hallpike para esquerda", "Oculocefálico")

val EYES = listOf("OD", "OE")
const val EXTRA = "EXT"               // câmera extra opcional (rosto, cena...), só gravada
val ROLES = EYES + EXTRA
val EYE_NAMES = mapOf("OD" to "olho direito", "OE" to "olho esquerdo", EXTRA to "opcional")
val ROLE_TITLES = mapOf("OD" to "OD", "OE" to "OE", EXTRA to "Extra")

/** Modo de captura. `fps` é o que se PEDE à câmera; o que ela entrega é
 *  medido ao vivo. `janela` = parte do sensor que o modo entrega (x, y, w, h
 *  em frações do sensor inteiro): o GC0308 em 320×240 entrega o CENTRO do
 *  sensor na mesma escala. */
class Mode(val key: String, val w: Int, val h: Int, val fps: Int, val rotulo: String, val janela: DoubleArray)

val MODES = linkedMapOf(
    "rapido" to Mode("rapido", 320, 240, 128, "320×240 · rápido", doubleArrayOf(0.25, 0.25, 0.5, 0.5)),
    "detalhe" to Mode("detalhe", 640, 480, 30, "640×480 · detalhe", doubleArrayOf(0.0, 0.0, 1.0, 1.0)),
)
const val MOTILITY_MODE = "detalhe"   // fotos estáticas: resolução vale mais que FPS
const val PUPIL_MODE = "detalhe"      // reflexo pupilar é lento: resolução vale mais que FPS
const val EXTRA_MODE = "detalhe"      // câmera extra: modo que qualquer câmera aceita

/** As 10 posições do exame. row/col = posição na página de resultado (vista
 *  do examinador); vec = para onde a pupila vai na tela (x: +direita, y: +baixo). */
class Position(
    val key: String, val nome: String, val descr: String, val comando: String,
    val row: Int, val col: Int, val vec: Pair<Int, Int>?,
)

val POSITIONS = listOf(
    Position("longe", "Longe · PPO", "posição primária, olhar distante",
        "Olhe para um ponto distante, bem à sua frente", 1, 1, 0 to 0),
    Position("supra", "Supraversão", "para cima", "Olhe para cima", 0, 1, 0 to -1),
    Position("supradextro", "Supradextroversão", "para cima e à direita do paciente",
        "Olhe para cima e para a sua direita", 0, 0, -1 to -1),
    Position("dextro", "Dextroversão", "à direita do paciente", "Olhe para a sua direita", 1, 0, -1 to 0),
    Position("infradextro", "Infradextroversão", "para baixo e à direita do paciente",
        "Olhe para baixo e para a sua direita", 2, 0, -1 to 1),
    Position("infra", "Infraversão", "para baixo", "Olhe para baixo", 2, 1, 0 to 1),
    Position("infralevo", "Infralevoversão", "para baixo e à esquerda do paciente",
        "Olhe para baixo e para a sua esquerda", 2, 2, 1 to 1),
    Position("levo", "Levoversão", "à esquerda do paciente", "Olhe para a sua esquerda", 1, 2, 1 to 0),
    Position("supralevo", "Supralevoversão", "para cima e à esquerda do paciente",
        "Olhe para cima e para a sua esquerda", 0, 2, 1 to -1),
    Position("perto", "Perto · convergência", "alvo a ~30 cm, na linha média",
        "Olhe para a ponta do meu dedo", 3, 1, null),
)

// ════════════════════════════════════════════════════════════════════════
//  Recorte (ROI)
// ════════════════════════════════════════════════════════════════════════
// Guardado em FRAÇÕES DO SENSOR INTEIRO já orientado (x, y, w, h em 0..1).
// Cada modo vê só a sua janela do sensor: roiToFrame/roiFromFrame convertem.

const val ROI_MIN = 0.03   // menor lado aceito, em fração

private fun r5(v: Double) = (v * 1e5).roundToLong() / 1e5

fun cleanRoi(r: DoubleArray?): DoubleArray? {
    if (r == null || r.size != 4 || r.any { it.isNaN() }) return null
    val x = r[0].coerceIn(0.0, 1.0)
    val y = r[1].coerceIn(0.0, 1.0)
    val w = min(r[2], 1.0 - x)
    val h = min(r[3], 1.0 - y)
    if (w < ROI_MIN || h < ROI_MIN || (w > 0.999 && h > 0.999)) return null
    return doubleArrayOf(r5(x), r5(y), r5(w), r5(h))
}

/** Leva o recorte junto quando a imagem gira (múltiplos de 90°). */
fun roiRotate(r: DoubleArray?, deg: Int): DoubleArray? {
    if (r == null) return null
    var (x, y, w, h) = r.toList()
    repeat(Math.floorMod(deg / 90, 4)) {   // 90° horário por vez
        val nx = 1.0 - (y + h); val ny = x
        x = nx; y = ny
        val t = w; w = h; h = t
    }
    return cleanRoi(doubleArrayOf(x, y, w, h))
}

fun roiFlip(r: DoubleArray?): DoubleArray? {
    if (r == null) return null
    return cleanRoi(doubleArrayOf(1.0 - (r[0] + r[2]), r[1], r[2], r[3]))
}

/** Recorte no sensor -> recorte no quadro deste modo (null = inteiro). */
fun roiToFrame(r: DoubleArray?, modeKey: String?): DoubleArray? {
    val m = MODES[modeKey] ?: return r
    if (r == null) return null
    val (wx, wy, ww, wh) = m.janela.toList()
    val x0 = max(0.0, (r[0] - wx) / ww); val y0 = max(0.0, (r[1] - wy) / wh)
    val x1 = min(1.0, (r[0] + r[2] - wx) / ww); val y1 = min(1.0, (r[1] + r[3] - wy) / wh)
    if (x1 - x0 < ROI_MIN || y1 - y0 < ROI_MIN) return null   // recorte fora da janela: quadro inteiro
    if (x1 - x0 > 0.999 && y1 - y0 > 0.999) return null
    return doubleArrayOf(x0, y0, x1 - x0, y1 - y0)
}

/** Recorte desenhado no quadro deste modo -> recorte no sensor. */
fun roiFromFrame(r: DoubleArray?, modeKey: String?): DoubleArray? {
    val m = MODES[modeKey] ?: return cleanRoi(r)
    if (r == null) return null
    val (wx, wy, ww, wh) = m.janela.toList()
    return cleanRoi(doubleArrayOf(wx + r[0] * ww, wy + r[1] * wh, r[2] * ww, r[3] * wh))
}

/** (x0, y0, x1, y1) em pixels, ou null para quadro inteiro. */
fun roiPixels(r: DoubleArray?, W: Int, H: Int): IntArray? {
    if (r == null) return null
    var x0 = (r[0] * W).roundToInt(); var y0 = (r[1] * H).roundToInt()
    var x1 = ((r[0] + r[2]) * W).roundToInt(); var y1 = ((r[1] + r[3]) * H).roundToInt()
    x0 = min(max(x0, 0), W - 16); y0 = min(max(y0, 0), H - 16)
    x1 = min(max(x1, x0 + 16), W); y1 = min(max(y1, y0 + 16), H)
    return intArrayOf(x0, y0, x1, y1)
}

fun roiText(r: DoubleArray?, W: Int, H: Int): String {
    val px = roiPixels(r, W, H) ?: return "quadro inteiro $W×$H"
    return "recorte ${px[2] - px[0]}×${px[3] - px[1]} de $W×$H"
}

// ════════════════════════════════════════════════════════════════════════
//  Configuração (mesmo formato do ~/.oculodiag.json, sem "saida")
// ════════════════════════════════════════════════════════════════════════

class CamCfg(
    var id: String? = null,
    var index: Int? = null,
    var rotation: Int = 0,
    var flip: Boolean = false,
    var roi: DoubleArray? = null,
)

class Config(sim: Boolean = false) {
    val cameras: MutableMap<String, CamCfg> = ROLES.associateWith {
        CamCfg(rotation = if (it == EXTRA || sim) 0 else 90)
    }.toMutableMap()
    var gravModo = "rapido"
    var gravFps = 123
    var gravPupila = false
    var simular = sim
    val anotacoes: MutableList<String> = DEFAULT_NOTES.toMutableList()
    var tema = "escuro"

    fun toJson(): JSONObject {
        val cams = JSONObject()
        for ((e, c) in cameras) {
            cams.put(e, JSONObject().apply {
                put("id", c.id ?: JSONObject.NULL)
                put("index", c.index ?: JSONObject.NULL)
                put("rotation", c.rotation)
                put("flip", c.flip)
                put("roi", c.roi?.let { r -> JSONArray().apply { r.forEach { put(it) } } } ?: JSONObject.NULL)
            })
        }
        return JSONObject().apply {
            put("cameras", cams)
            put("gravacao", JSONObject().apply {
                put("modo", gravModo); put("fps", gravFps); put("pupila", gravPupila)
            })
            put("simular", simular)
            put("anotacoes", JSONArray().apply { anotacoes.forEach { put(it) } })
            put("tema", tema)
        }
    }

    companion object {
        fun load(file: File): Config {
            val cfg = Config()
            try {
                val data = JSONObject(file.readText())
                val cams = data.optJSONObject("cameras")
                for (e in ROLES) {
                    val c = cams?.optJSONObject(e) ?: continue
                    val cc = cfg.cameras.getValue(e)
                    cc.id = if (c.isNull("id")) null else c.optString("id")
                    cc.index = if (c.isNull("index")) null else c.optInt("index")
                    cc.rotation = c.optInt("rotation", cc.rotation)
                    cc.flip = c.optBoolean("flip", false)
                    cc.roi = c.optJSONArray("roi")?.let { a -> DoubleArray(a.length()) { a.optDouble(it) } }
                }
                data.optJSONObject("gravacao")?.let { g ->
                    cfg.gravModo = g.optString("modo", cfg.gravModo)
                    cfg.gravFps = g.optInt("fps", cfg.gravFps)
                    cfg.gravPupila = g.optBoolean("pupila", false)
                }
                data.optJSONArray("anotacoes")?.let { a ->
                    cfg.anotacoes.clear()
                    for (i in 0 until a.length()) a.optString(i).trim().takeIf { it.isNotEmpty() }?.let { cfg.anotacoes += it }
                }
                data.optString("tema", "").takeIf { it in listOf("escuro", "claro", "contraste") }?.let { cfg.tema = it }
            } catch (_: java.io.FileNotFoundException) {
            } catch (ex: Exception) {   // arquivo corrompido: começa do padrão
                android.util.Log.w("OculoDiag", "[config] ignorando ${file.name}: $ex")
            }
            for (e in ROLES) cfg.cameras.getValue(e).roi = cleanRoi(cfg.cameras.getValue(e).roi)
            // versão mobile: sem câmera extra e sem simulação (mesmo em configurações antigas)
            cfg.cameras[EXTRA] = CamCfg(rotation = 0)
            cfg.simular = false
            if (cfg.gravModo !in MODES) cfg.gravModo = "rapido"
            return cfg
        }
    }

    fun save(file: File) {
        try {
            file.writeText(toJson().toString(2))
        } catch (ex: Exception) {
            android.util.Log.w("OculoDiag", "[config] não foi possível salvar ${file.name}: $ex")
        }
    }
}

// ════════════════════════════════════════════════════════════════════════
//  Utilidades
// ════════════════════════════════════════════════════════════════════════

fun safeName(text: String?): String {
    val s = Regex("[^\\p{L}\\p{N}_\\-]+").replace((text ?: "").trim(), "_").trim('_')
    return s.take(40).ifEmpty { "sem_id" }
}

fun fmtTime(s: Double): String {
    if (s < 0) return "-" + fmtTime(-s)         // modo LED: basal antes de t = 0
    val t = max(0.0, s)
    val m = (t / 60).toInt()
    return String.format(Locale.US, "%02d:%04.1f", m, t - 60 * m)
}

/** time.monotonic() do Python: segundos no relógio monotônico. */
fun monotonic(): Double = System.nanoTime() / 1e9

fun f1(v: Double) = String.format(Locale.US, "%.1f", v)
fun f2(v: Double) = String.format(Locale.US, "%.2f", v)
fun fmt(pattern: String, vararg a: Any?) = String.format(Locale.US, pattern, *a)

fun roiJson(r: DoubleArray?): Any = r?.let { JSONArray().apply { it.forEach { v -> put(v) } } } ?: JSONObject.NULL

/** Mediana como np.median (média dos dois do meio em quantidade par). */
fun median(v: DoubleArray): Double {
    if (v.isEmpty()) return Double.NaN
    val s = v.sortedArray()
    val n = s.size
    return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
}

/** np.percentile (interpolação linear). */
fun percentile(v: DoubleArray, p: Double): Double {
    val s = v.sortedArray()
    if (s.isEmpty()) return Double.NaN
    val k = (s.size - 1) * p / 100.0
    val f = kotlin.math.floor(k).toInt()
    val c = min(f + 1, s.size - 1)
    return s[f] + (s[c] - s[f]) * (k - f)
}
