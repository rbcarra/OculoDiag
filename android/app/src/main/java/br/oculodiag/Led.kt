package br.oculodiag

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// ════════════════════════════════════════════════════════════════════════
//  Estímulo LED padronizado (estimulador DPAR Digispark, ver modoled.md)
// ════════════════════════════════════════════════════════════════════════
// O estimulador acende 2 LEDs brancos em cada olho dentro do headset. Ao
// apertar o botão ele pisca os DOIS lados N vezes (100 ms aceso / 150 ms
// apagado; N diz o protocolo), espera 10 s no escuro (recuperação + basal) e
// roda o protocolo (t = 0 no acendimento do 1º passo). A sincronia é óptica:
// o app vê os LEDs pelo brilho das próprias câmeras dos olhos.

val LED_SCEN = listOf("OD", "OE", "ambos", "escuro")      // os quatro cenários
val LED_SCEN_NAMES = mapOf("OD" to "Luz em OD", "OE" to "Luz em OE", "ambos" to "Ambos acesos",
    "escuro" to "Ambos apagados")
val LED_LIT: Map<String, Set<String>> = mapOf("OD" to setOf("OD"), "OE" to setOf("OE"), "ambos" to EYES.toSet(),
    "escuro" to emptySet())

class LedProtocol(val key: String, val nome: String, val curto: String, val passos: List<Pair<String, Int>>)

val LED_PROTOCOLS = mapOf(     // nº de flashes do código -> protocolo
    4 to LedProtocol("completo", "Protocolo completo (39 s)", "Completo · 4 flashes", listOf(
        "OD" to 1, "OE" to 1, "OD" to 1, "OE" to 1, "escuro" to 5, "OD" to 8, "OE" to 8,
        "ambos" to 5, "escuro" to 5, "OD" to 1, "OE" to 1, "OD" to 1, "OE" to 1)),
    2 to LedProtocol("1s", "Trials de 1 s: OD, OE, OD, OE", "1 s · 2 flashes",
        listOf("OD" to 1, "OE" to 1, "OD" to 1, "OE" to 1)),
    3 to LedProtocol("8s", "Trials de 8 s: OD, OE", "8 s · 3 flashes", listOf("OD" to 8, "OE" to 8)),
)
val LED_ORDER = listOf(4, 2, 3)        // ordem dos protocolos na tela
const val LED_BASAL_S = 10.0           // escuro entre o código e o 1º passo
const val LED_PULSE_MAX_S = 0.25       // pulso do código: 100 ms (folga para a cadência das câmeras)
const val LED_GAP_MAX_S = 0.40         // apagado entre pulsos do código: 150 ms
const val LED_CODE_END_S = 1.0         // escuro que fecha o código
const val LED_ON_DELTA = 8.0           // LED aceso: luz (pontos %) acima do fundo do último 1 s
const val LED_EDGE = 6.0               // degrau mínimo de luz (pontos %) para aceitar a troca de etapa
const val LED_EDGE_PRE = 0.2           // janelas (s) antes/depois de uma troca
const val LED_EDGE_POST = 0.15
const val LED_REG_S = 0.1              // registro: últimos 0,1 s de cada etapa
val LED_REG_WIDEN = listOf(0.3, 0.5)   // sem medida válida nos 0,1 s (piscada): janela maior
const val LED_BUFFER_S = 15.0          // buffer circular enquanto armado
const val LED_FRAMES_S = 2.5           // quadros guardados para as fotos dos registros
const val LED_TAIL_S = 1.0             // gravação depois do último passo
const val LED_T0_MIN = 8.5             // onde procurar o 1º passo depois do código (relógio do ATtiny ±10 %)
const val LED_T0_MAX = 12.0
const val LED_SCALE_MIN = 0.9
const val LED_SCALE_MAX = 1.1

class LedStep(val k: Int, val cenario: String, val dur: Double, val nome: String) {
    var ini: Double? = null
    var fim: Double? = null
    var degraus: Map<String, Double>? = null
    var valida = false
    var fimPrevisto = false            // aborto ignorado: a troca de luz não foi vista, fim = tempo previsto

    fun shifted(z: Double, valid: Boolean) = LedStep(k, cenario, dur, nome).also {
        it.ini = ini?.minus(z); it.fim = fim?.minus(z); it.degraus = degraus; it.valida = valid
        it.fimPrevisto = fimPrevisto
    }
}

/** Etapas de um protocolo: a basal (k = 0) e os passos (k = 1..). */
fun ledSteps(n: Int): List<LedStep> {
    val out = arrayListOf(LedStep(0, "escuro", LED_BASAL_S, "Basal (escuro)"))
    for ((i, p) in LED_PROTOCOLS.getValue(n).passos.withIndex())
        out += LedStep(i + 1, p.first, p.second.toDouble(), "${LED_SCEN_NAMES.getValue(p.first)} ${p.second} s")
    return out
}

/** Registro de um olho no fim de uma etapa: mediana das medidas válidas e a foto. */
class LedEyeReg(val mm: Double, val ratio: Double, val t: Double, val n: Int, val janela: Double,
                val frame: Frame, val reading: PupilReading)

class LedReg(val t: Double, val luzes: Map<String, Double?>, val eyes: Map<String, LedEyeReg?>)

class LedInfo(
    val protocolo: Int?,
    val codigo: List<Pair<Double, Double>>?,
    val etapas: List<LedStep>,
    val registros: Map<Int, LedReg>,
    val escala: Double,
    val abortado: String?,
    val estado: String,
    val ignorarAborto: Boolean = false,
)

class LedStatus(val state: String, val n: Int?, val manual: Boolean, val pulsos: Int, val abort: String?,
                val t: Double?, val etapa: Triple<Int, Int, String>?)

private fun lowerBound(l: List<LightSample>, t: Double): Int {
    var lo = 0; var hi = l.size
    while (lo < hi) {
        val m = (lo + hi) ushr 1
        if (l[m].t < t) lo = m + 1 else hi = m
    }
    return lo
}

private fun lowerBoundS(l: List<PupilSample>, t: Double): Int {
    var lo = 0; var hi = l.size
    while (lo < hi) {
        val m = (lo + hi) ushr 1
        if (l[m].t < t) lo = m + 1 else hi = m
    }
    return lo
}

/**
 * Modo LED: armado ("prontidão"), espera o código de flashes de um dos
 * protocolos marcados e registra a prova inteira.
 *
 * armado    buffer circular (LED_BUFFER_S) de pupila e luz; um detector procura
 *           pulsos curtos SIMULTÂNEOS nas duas câmeras; > 1 s de escuro fecha o
 *           código e o nº de pulsos diz o protocolo (≥ 2: um toque isolado no
 *           botão não dispara nada).
 * basal     10 s de escuro; o 1º passo (sempre OD) marca t = 0.
 * protocolo cada troca de etapa é achada pelo degrau de luz esperado (sobe/desce
 *           em cada olho) perto do tempo previsto pela tabela, corrigindo a
 *           escala do relógio do estimulador. Degrau que não aparece = execução
 *           abortada (botão) ou ruído: a prova termina e as etapas dali em
 *           diante não valem.
 * fim       nos últimos 0,1 s de cada etapa: registro da pupila dos dois olhos
 *           (mediana das medidas válidas), da luz de cada lado e do tempo, com a
 *           foto de cada olho.
 *
 * `ignoreAbort`: degrau que não aparece NÃO termina a prova; a troca fica no
 * tempo previsto pela tabela (etapa marcada "fim previsto") e a prova segue até
 * o fim. Para quando a exposição automática da câmera apaga os degraus de luz
 * (o botão do estimulador deixa de abortar aqui; use Desarmar).
 *
 * A luz vem de TODOS os quadros das câmeras (addLight, listener da câmera); a
 * pupila, dos monitores (add).
 */
class LedExam(protocols: Set<Int>, val ignoreAbort: Boolean = false) : PupilExam("led") {
    val allowed = protocols.toSet()
    override val lightFromReadings = false
    @Volatile var state = "armado"
        private set
    private val frames = EYES.associateWith { ArrayDeque<Triple<Double, Frame, PupilReading>>() }
    private val ix = HashMap<String, Int>().apply { for (e in EYES) put(e, 0) }
    private val onE = HashMap<String, Boolean>().apply { for (e in EYES) put(e, false) }
    private var on = false
    private var tOn = 0.0
    private var pulses = ArrayList<Pair<Double, Double>>()   // (t_on, t_off) do código em andamento
    private var manualSince: Double? = null
    private var code: List<Pair<Double, Double>>? = null
    var n: Int? = null
        private set
    private var steps: List<LedStep> = emptyList()
    private var tProto: Double? = null                       // t = 0 do protocolo (relógio interno)
    private val bounds = ArrayList<Double>()                 // fim de cada passo achado (k = 1..)
    private var scale = 1.0
    var abort: String? = null
        private set
    private val regs = HashMap<Int, LedReg>()
    private val regDue = ArrayList<Pair<Int, Double>>()      // (k, t do fim) à espera do filtro
    private var finishAt = Double.POSITIVE_INFINITY
    private val events = ArrayList<Pair<String, Any?>>()     // (tipo, dado) para a tela

    /** Há o que salvar: o protocolo começou. */
    val valid get() = tProto != null

    // -- entradas ---------------------------------------------------------
    fun addLight(eye: String, fr: Frame) {
        if (tEnd != null) return
        val lum = frameLight(fr.img)
        synchronized(lock) {
            if (tEnd == null) light.getValue(eye) += LightSample(fr.t - t0, lum)
        }
    }

    override fun onValid(eye: String, s: Pend, lum: Double?) {
        val q = frames.getValue(eye)
        q.addLast(Triple(s.t, Frame(s.fr.img, s.fr.t, s.fr.tDrv, s.fr.n), s.rd))
        while (q.isNotEmpty() && q.first().first < s.t - LED_FRAMES_S) q.removeFirst()
    }

    // -- luz --------------------------------------------------------------
    private fun win(eye: String, a: Double, b: Double): DoubleArray {
        val l = light.getValue(eye)
        val i = lowerBound(l, a); val j = lowerBound(l, b)
        return DoubleArray(max(0, j - i)) { l[i + it].v }
    }

    private fun meanLight(eye: String, a: Double, b: Double): Double? {
        val v = win(eye, a, b)
        return if (v.isNotEmpty()) v.average() else null
    }

    /** Até onde há luz das câmeras que estão mandando quadros. */
    private fun latest(): Double? {
        val ts = EYES.mapNotNull { light.getValue(it).lastOrNull()?.t }
        if (ts.isEmpty()) return null
        val top = ts.max()
        return ts.filter { it > top - 1.0 }.min()     // câmera parada não segura o relógio
    }

    // -- detector do código -----------------------------------------------
    private fun detectCode() {
        // funde as duas câmeras em ordem de tempo; LED aceso num olho = luz acima
        // do fundo (percentil 30 do último 1 s) por LED_ON_DELTA
        val new = ArrayList<Triple<Double, String, Int>>()
        for (e in EYES) {
            val l = light.getValue(e)
            for (i in ix.getValue(e) until l.size) new += Triple(l[i].t, e, i)
        }
        new.sortBy { it.first }
        for ((t, e, i) in new) {
            ix[e] = i + 1
            val base = win(e, t - 1.0, t - 0.3)
            if (base.size < 4) continue
            val thr = percentile(base, 30.0) + LED_ON_DELTA
            val v = light.getValue(e)[i].v
            onE[e] = if (onE.getValue(e)) v > thr - LED_ON_DELTA / 2 else v > thr
            val seen = EYES.filter { x -> (light.getValue(x).lastOrNull()?.t ?: -1e9) > t - 0.3 }
            val fused = seen.size == EYES.size && seen.all { onE.getValue(it) }
            if (fused && !on) {
                on = true; tOn = t
            } else if (!fused && on) {
                on = false
                val d = t - tOn
                if (d <= LED_PULSE_MAX_S) {
                    if (pulses.isNotEmpty() && tOn - pulses.last().second > LED_GAP_MAX_S) pulses = ArrayList()
                    pulses.add(tOn to t)
                } else {
                    pulses = ArrayList()
                    if (d >= 1.0) events += "manual" to d
                }
            }
            manualSince = if (on && t - tOn > LED_PULSE_MAX_S) tOn else null
        }
        val now = latest() ?: return
        if (pulses.isNotEmpty() && !on && now - pulses.last().second > LED_CODE_END_S) {
            val k = pulses.size
            val ps = pulses
            pulses = ArrayList()
            if (k < 2) return
            when {
                k !in LED_PROTOCOLS -> events += "desconhecido" to k
                k !in allowed -> events += "ignorado" to k
                else -> {
                    n = k; code = ps
                    steps = ledSteps(k)
                    state = "basal"
                    trim(ps.first().first - 1.0)
                    events += "codigo" to k
                    changed += 1
                }
            }
        }
    }

    private fun trim(cut: Double) {
        for (e in EYES) {
            val l = light.getValue(e)
            val k = lowerBound(l, cut)
            if (k > 0) {
                l.subList(0, k).clear()
                ix[e] = max(0, ix.getValue(e) - k)
            }
            val s = series.getValue(e)
            val j = lowerBoundS(s, cut)
            if (j > 0) s.subList(0, j).clear()
        }
    }

    // -- trocas de etapa --------------------------------------------------
    private class Edge(val t: Double, val degraus: Map<String, Double>)

    /** Primeiro instante em [lo, hi] em que a luz de cada olho de `changes`
     *  (olho -> +1 sobe / -1 desce) dá um degrau ≥ LED_EDGE. Devolve o Edge,
     *  EARLY se ainda não dá para decidir, ou null. */
    private fun edge(changes: Map<String, Int>, lo: Double, hi: Double, now: Double): Any? {
        val ref = light.getValue(changes.keys.first())
        var best: Triple<Double, Map<String, Double>, Double>? = null
        for (i in lowerBound(ref, lo) until ref.size) {
            val c = ref[i].t
            if (c > hi || c + LED_EDGE_POST > now) break
            if (best != null && c > best.first + 0.2) break
            val st = HashMap<String, Double>()
            var okWin = true
            for ((x, _) in changes) {
                val pre = win(x, c - LED_EDGE_PRE, c); val post = win(x, c, c + LED_EDGE_POST)
                if (pre.size < 2 || post.size < 2) { okWin = false; break }
                st[x] = post.average() - pre.average()
            }
            if (!okWin) continue
            val score = changes.minOf { (x, sg) -> sg * st.getValue(x) }
            if (score >= LED_EDGE && (best == null || score > best.third)) best = Triple(c, st, score)
        }
        val b = best
        if (b != null && (b.first + 0.2 + LED_EDGE_POST <= now || now >= hi + LED_EDGE_POST)) {
            // as câmeras não são sincronizadas: a troca vale a partir do 1º quadro
            // mudado em QUALQUER olho (o registro termina antes dele)
            var c0 = b.first
            for ((x, sg) in changes) {
                var bestX: Pair<Double, Double>? = null
                for (s in light.getValue(x)) {
                    if (kotlin.math.abs(s.t - b.first) > 0.1) continue
                    val pre = win(x, s.t - LED_EDGE_PRE, s.t); val post = win(x, s.t, s.t + LED_EDGE_POST)
                    if (pre.isEmpty() || post.isEmpty()) continue
                    val sc = sg * (post.average() - pre.average())
                    if (bestX == null || sc > bestX.first) bestX = sc to s.t
                }
                if (bestX != null) c0 = min(c0, bestX.second)
            }
            return Edge(c0, b.second)
        }
        return if (now < hi + LED_EDGE_POST) EARLY else null
    }

    private fun changesBetween(a: String, b: String?): Map<String, Int> {
        val la = LED_LIT.getValue(a); val lb = if (b != null) LED_LIT.getValue(b) else emptySet()
        return EYES.filter { (it in la) != (it in lb) }.associateWith { if (it in lb) 1 else -1 }
    }

    private fun track(now: Double) {
        if (state == "basal") {
            val off = code!!.last().second
            var r0 = edge(mapOf("OD" to 1), off + LED_T0_MIN, off + LED_T0_MAX, now)
            if (r0 == null && ignoreAbort) {            // sem degrau: t = 0 no tempo previsto
                r0 = Edge(off + 0.15 + LED_BASAL_S, emptyMap())
                steps[0].fimPrevisto = true
            }
            when (val r = r0) {
                null -> abortWith("o 1º passo (luz em OD) não apareceu depois do código")
                is Edge -> {
                    tProto = r.t
                    if (!steps[0].fimPrevisto)
                        scale = ((r.t - off) / LED_BASAL_S).coerceIn(LED_SCALE_MIN, LED_SCALE_MAX)
                    steps[0].ini = off; steps[0].fim = r.t; steps[0].degraus = r.degraus
                    regDue += 0 to r.t
                    state = "protocolo"
                    events += "inicio" to n
                    changed += 1
                }
            }
        }
        while (state == "protocolo") {
            val k = bounds.size + 1                       // passo cujo fim procuramos
            val st = steps[k]
            val prev = if (k == 1) tProto!! else bounds.last()
            if (st.ini == null) st.ini = prev
            val nxt = if (k + 1 < steps.size) steps[k + 1].cenario else null
            val p = prev + st.dur * scale
            val tol = max(0.35, 0.08 * st.dur)
            var r = edge(changesBetween(st.cenario, nxt), p - tol, p + tol, now)
            if (r == null && ignoreAbort) {             // sem degrau: fim no tempo previsto
                r = Edge(p, emptyMap())
                st.fimPrevisto = true
            }
            if (r === EARLY) break
            if (r == null) {
                abortWith("a troca no fim da etapa $k (${st.nome}) não apareceu: execução interrompida no botão " +
                    "ou falha na leitura da luz")
                break
            }
            r as Edge
            st.fim = r.t; st.degraus = r.degraus
            bounds += r.t
            val nominal = steps.subList(1, k + 1).sumOf { it.dur }
            if (nominal >= 2 && !st.fimPrevisto) scale = ((r.t - tProto!!) / nominal).coerceIn(LED_SCALE_MIN, LED_SCALE_MAX)
            regDue += k to r.t
            changed += 1
            if (k == steps.size - 1) {
                state = "fim"
                finishAt = r.t + LED_TAIL_S
            }
        }
    }

    private fun abortWith(why: String) {
        abort = why
        state = "fim"
        finishAt = Double.NEGATIVE_INFINITY
        events += "abortado" to why
    }

    // -- registros (últimos 0,1 s de cada etapa) ---------------------------
    private fun registro(k: Int, b: Double) {
        val luzes = EYES.associateWith { meanLight(it, b - LED_REG_S, b) }
        val eyes = HashMap<String, LedEyeReg?>()
        for (e in EYES) {
            eyes[e] = null
            for (w in listOf(LED_REG_S) + LED_REG_WIDEN) {
                val v = frames.getValue(e).filter { it.first >= b - w && it.first < b }
                if (v.isEmpty()) continue
                val med = median(v.map { it.third.mm }.toDoubleArray())
                val near = v.minBy { kotlin.math.abs(it.third.mm - med) }
                eyes[e] = LedEyeReg(med, med / HVID_MM, near.first, v.size, w, near.second, near.third)
                break
            }
        }
        regs[k] = LedReg(b, luzes, eyes)
        changed += 1
    }

    private fun dueRegs(now: Double?, final: Boolean) {
        val keep = ArrayList<Pair<Int, Double>>()
        for ((k, b) in regDue) {
            val ready = final || (now != null && now >= b + HAMPEL_HALF_S + 0.2 &&
                EYES.all { e -> pending.getValue(e).let { it.isEmpty() || it.first().t >= b } })
            if (ready) registro(k, b) else keep += k to b
        }
        regDue.clear(); regDue += keep
    }

    // -- laço (chamado pela tela) -------------------------------------------
    /** Avança o detector e a prova; devolve os eventos novos. */
    fun poll(): List<Pair<String, Any?>> {
        val ev: List<Pair<String, Any?>>
        synchronized(lock) {
            if (tEnd == null) {
                val now = latest()
                if (state == "armado") {
                    detectCode()
                    if (state == "armado" && now != null) trim(now - LED_BUFFER_S)
                }
                if (now != null && (state == "basal" || state == "protocolo")) track(now)
                dueRegs(now, false)
                if (state == "fim" && now != null && now >= finishAt) events += "fim" to abort
            }
            ev = events.toList()
            events.clear()
        }
        if (ev.any { it.first == "fim" }) finish()
        return ev
    }

    /** Desarmar: se havia prova em andamento, ela termina abortada. */
    fun stop(why: String = "interrompido pelo operador") {
        synchronized(lock) {
            if (state == "basal" || state == "protocolo") abort = why
            state = "fim"
        }
        finish()
    }

    override fun finish() {
        super.finish()
        synchronized(lock) { dueRegs(null, true) }
    }

    /** Para a tela: estado, etapa atual e tempo no relógio do protocolo. */
    fun status(): LedStatus = synchronized(lock) {
        val now = latest()
        var t: Double? = null
        var etapa: Triple<Int, Int, String>? = null
        val c = code
        val z = tProto
        if (state == "basal" && c != null) t = now?.let { it - (c.last().second + LED_BASAL_S) }
        else if (z != null && now != null) {
            t = now - z
            val k = min(bounds.size + 1, steps.size - 1)
            etapa = Triple(k, steps.size - 1, steps[k].nome)
        }
        LedStatus(state, n, manualSince != null, pulses.size, abort, t, etapa)
    }

    override fun snapshot(): PupilSnapshot = synchronized(lock) {
        val c = code
        val z = tProto ?: c?.let { it.last().second + LED_BASAL_S } ?: (latest() ?: 0.0)
        val ser = series.mapValues { (_, v) ->
            v.map { PupilSample(it.t - z, it.mm, it.ratio, it.diamPx, it.irisPx, it.conf, it.valid, it.luz) }
        }
        val lig = light.mapValues { (_, v) -> v.map { LightSample(it.t - z, it.v) } }
        val nOk = if (abort != null) bounds.size else steps.size - 1
        val st = steps.map { s -> s.shifted(z, tProto != null && s.k <= nOk && s.fim != null) }
        val rg = regs.mapValues { (_, r) ->
            LedReg(r.t - z, r.luzes, r.eyes.mapValues { (_, e) ->
                e?.let { LedEyeReg(it.mm, it.ratio, it.t - z, it.n, it.janela, it.frame, it.reading) }
            })
        }
        val tEndRel = (tEnd ?: monotonic()) - t0
        val info = LedInfo(n, c?.map { (a, b) -> (a - z) to (b - z) }, st, rg, scale, abort, state, ignoreAbort)
        PupilSnapshot("led", ser, lig, EYES.associateWith { emptyMap<String, Extreme?>() },
            if (tProto != null) tEndRel - z else duration, info)
    }

    companion object {
        private val EARLY = Any()
    }
}

class LedEyeStats(val media: Double?, val dp: Double?, val n: Int, val regMedia: Double?, val regDp: Double?,
                  val regN: Int)

class LedScenStats(val etapas: Int, val olhos: Map<String, LedEyeStats>, val luz: Map<String, Double?>)

private fun meanSd(v: List<Double>): Pair<Double?, Double?> {
    if (v.isEmpty()) return null to null
    val m = v.average()
    val sd = if (v.size > 1) sqrt(v.sumOf { (it - m) * (it - m) } / (v.size - 1)) else null
    return m to sd
}

/** Média e desvio-padrão da pupila de cada olho em cada cenário (OD, OE, ambos
 *  acesos, ambos apagados), só nas etapas válidas:
 *    linha do tempo   todas as medidas válidas dentro das etapas do cenário
 *    fim das etapas   os registros (últimos 0,1 s de cada etapa)
 *  e a luz média de cada lado nas etapas do cenário. */
fun ledStats(snap: PupilSnapshot): Map<String, LedScenStats> {
    val led = snap.led ?: return emptyMap()
    val steps = led.etapas.filter { it.valida }
    val out = LinkedHashMap<String, LedScenStats>()
    for (s in LED_SCEN) {
        val ss = steps.filter { it.cenario == s }
        fun inside(t: Double) = ss.any { t >= it.ini!! && t < it.fim!! }
        val olhos = LinkedHashMap<String, LedEyeStats>()
        val luz = LinkedHashMap<String, Double?>()
        for (e in EYES) {
            val vals = snap.series[e].orEmpty().filter { it.valid && inside(it.t) }.map { it.mm }
            val regs = ss.mapNotNull { led.registros[it.k]?.eyes?.get(e)?.mm }
            val (m, sd) = meanSd(vals)
            val (rm, rsd) = meanSd(regs)
            olhos[e] = LedEyeStats(m, sd, vals.size, rm, rsd, regs.size)
            val lums = snap.light[e].orEmpty().filter { inside(it.t) }.map { it.v }
            luz[e] = if (lums.isNotEmpty()) lums.average() else null
        }
        out[s] = LedScenStats(ss.size, olhos, luz)
    }
    return out
}
