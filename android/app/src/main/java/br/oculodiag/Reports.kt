package br.oculodiag

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.imgcodecs.Imgcodecs
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Uma posição registrada na motilidade: o quadro de cada olho (ou null) e a hora. */
class Capture(val frames: Map<String, Frame?>, val hora: String)

class ReportInfo(
    val paciente: String,
    val data: String,
    val tecnico: List<String>,
    val cameras: JSONObject,
)

// ── desenho (equivalente ao PIL.ImageDraw) ─────────────────────────────

private fun rgb(r: Int, g: Int, b: Int) = Color.rgb(r, g, b)
private val INK = rgb(17, 24, 39)
private val MUTED = rgb(107, 114, 128)
private val CARD = rgb(243, 245, 248)
private val ACCENT = rgb(37, 99, 235)
private val LINE = rgb(226, 230, 236)
private val EMPTY = rgb(225, 228, 233)
val EYE_RGB = mapOf("OD" to rgb(37, 99, 235), "OE" to rgb(234, 88, 12))

private fun font(size: Int, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = size.toFloat()
    typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
}

private class Draw(val c: Canvas) {
    /** Texto com (x, y) no canto superior esquerdo, como no PIL. */
    fun text(x: Number, y: Number, s: String, p: Paint, color: Int) {
        p.color = color
        c.drawText(s, x.toFloat(), y.toFloat() - p.ascent(), p)
    }

    fun len(s: String, p: Paint) = p.measureText(s)

    fun rrect(x0: Number, y0: Number, x1: Number, y1: Number, r: Number, fill: Int?, outline: Int? = null, width: Float = 0f) {
        val rf = RectF(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat())
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        if (fill != null) {
            p.style = Paint.Style.FILL; p.color = fill
            c.drawRoundRect(rf, r.toFloat(), r.toFloat(), p)
        }
        if (outline != null && width > 0) {
            p.style = Paint.Style.STROKE; p.color = outline; p.strokeWidth = width
            c.drawRoundRect(rf, r.toFloat(), r.toFloat(), p)
        }
    }

    fun line(x0: Number, y0: Number, x1: Number, y1: Number, color: Int, width: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; strokeWidth = width; strokeCap = Paint.Cap.ROUND }
        c.drawLine(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat(), p)
    }

    fun polyline(pts: List<Pair<Float, Float>>, color: Int, width: Float) {
        if (pts.size < 2) return
        val path = android.graphics.Path()
        path.moveTo(pts[0].first, pts[0].second)
        for (k in 1 until pts.size) path.lineTo(pts[k].first, pts[k].second)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; strokeWidth = width; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
        }
        c.drawPath(path, p)
    }

    fun circle(cx: Float, cy: Float, r: Float, outline: Int, fill: Int, width: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.style = Paint.Style.FILL; p.color = fill
        c.drawCircle(cx, cy, r, p)
        p.style = Paint.Style.STROKE; p.color = outline; p.strokeWidth = width
        c.drawCircle(cx, cy, r, p)
    }

    /** Encaixa sem cortar (tarja preta nas sobras). */
    fun fit(bmp: Bitmap, x: Int, y: Int, w: Int, h: Int) {
        val p = Paint().apply { color = Color.BLACK }
        c.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), p)
        val s = min(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
        val nw = max(1, (bmp.width * s).toInt()); val nh = max(1, (bmp.height * s).toInt())
        val dx = x + (w - nw) / 2; val dy = y + (h - nh) / 2
        c.drawBitmap(bmp, null, Rect(dx, dy, dx + nw, dy + nh), Paint(Paint.FILTER_BITMAP_FLAG))
    }

    fun wrap(text: String, p: Paint, width: Int): List<String> {
        val out = ArrayList<String>()
        var line = ""
        for (word in text.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            val cand = "$line $word".trim()
            if (line.isNotEmpty() && p.measureText(cand) > width) {
                out += line
                line = if (text.startsWith("•")) "  $word" else word
            } else line = cand
        }
        if (line.isNotEmpty()) out += line
        return out
    }
}

private fun now(p: String) = SimpleDateFormat(p, Locale.US).format(Date())

private fun header(d: Draw, W: Int, margin: Int, headerH: Int, title: String, sub: String, info: ReportInfo) {
    val fTitle = font(30, true); val fH = font(18, true); val fB = font(15); val fS = font(13)
    d.text(margin, 34, title, fTitle, INK)
    d.text(margin, 78, sub, fS, MUTED)
    val right = listOf("Paciente: ${info.paciente.ifEmpty { "—" }}", info.data)
    for ((k, line) in right.withIndex()) {
        val f = if (k == 0) fH else fB
        d.text(W - margin - d.len(line, f), 34 + 28 * k, line, f, if (k == 0) INK else MUTED)
    }
    d.line(margin, headerH - 18, W - margin, headerH - 18, LINE, 2f)
}

// ════════════════════════════════════════════════════════════════════════
//  Motilidade
// ════════════════════════════════════════════════════════════════════════

fun composeMotilityReport(captures: Map<String, Capture>, info: ReportInfo): Bitmap {
    val sample = captures.values.flatMap { c -> EYES.mapNotNull { c.frames[it] } }.firstOrNull()?.img
    val ar = if (sample != null) sample.w.toDouble() / sample.h else 4.0 / 3
    val ih = if (ar < 1.1) 250 else 200               // retrato (câmera girada) x paisagem
    val iw = (ih * ar).roundToInt()
    val gap = 6; val pad = 16; val labelH = 54
    val cellW = 2 * iw + gap + 2 * pad
    val cellH = pad + labelH + ih + pad
    val margin = 44; val gx = 18; val gy = 18
    val headerH = 132; val footerH = 64
    val W = 2 * margin + 3 * cellW + 2 * gx
    val H = headerH + 4 * cellH + 3 * gy + footerH + margin / 2

    val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    c.drawColor(Color.WHITE)
    val d = Draw(c)
    val fH = font(18, true); val fS = font(13); val fTag = font(12, true)

    header(d, W, margin, headerH, "Motilidade ocular · versões",
        "Vista do examinador (como se o paciente olhasse para quem lê): OD à esquerda, OE à direita · " +
            "o lado DIREITO do paciente fica à ESQUERDA da página", info)

    fun cellXY(r: Int, col: Int) = (margin + col * (cellW + gx)) to (headerH + r * (cellH + gy))

    for (pos in POSITIONS) {
        val (x, y) = cellXY(pos.row, pos.col)
        val special = pos.key == "longe" || pos.key == "perto"
        d.rrect(x, y, x + cellW, y + cellH, 14, CARD, if (special) ACCENT else null, if (special) 2f else 0f)
        d.text(x + pad, y + pad - 2, pos.nome, fH, INK)
        d.text(x + pad, y + pad + 24, pos.descr, fS, MUTED)
        val cap = captures[pos.key]
        for ((k, e) in EYES.withIndex()) {
            val ex = x + pad + k * (iw + gap); val ey = y + pad + labelH
            val fr = cap?.frames?.get(e)
            if (fr == null) {
                d.rrect(ex, ey, ex + iw, ey + ih, 6, EMPTY)
                val msg = if (cap == null) "não registrado" else "sem imagem"
                d.text(ex + (iw - d.len(msg, fS)) / 2, ey + ih / 2 - 8, msg, fS, MUTED)
            } else {
                val b = fr.img.toBitmap()
                d.fit(b, ex, ey, iw, ih)
                b.recycle()
            }
            d.rrect(ex + 6, ey + 6, ex + 36, ey + 26, 4, INK)
            d.text(ex + 10, ey + 8, e, fTag, Color.WHITE)
        }
    }

    // linha 4: legenda à esquerda e dados técnicos à direita do "perto"
    fun note(col: Int, title: String, items: List<String>) {
        val (x, y) = cellXY(3, col)
        d.text(x + pad, y + pad, title, fH, INK)
        var yy = y + pad + 32
        for (item in items) {
            for (ln in d.wrap(item, fS, cellW - 2 * pad)) {
                d.text(x + pad, yy, ln, fS, MUTED)
                yy += 20
            }
            yy += 4
        }
    }
    note(0, "Como ler", listOf(
        "• Cada quadro mostra os dois olhos na mesma direção do olhar.",
        "• Colunas: direita do paciente à esquerda da página.",
        "• Centro = posição primária (longe).",
        "• Abaixo = perto, para avaliar a convergência."))
    note(2, "Registro", info.tecnico)

    d.text(margin, H - footerH + 14, "OculoDiag $VERSION · gerado em ${now("dd/MM/yyyy HH:mm")} · imagens " +
        "originais sem compressão na pasta imagens/", fS, MUTED)
    return bmp
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

fun motilityHtml(captures: Map<String, Capture>, info: ReportInfo, files: Map<Pair<String, String>, String>): String {
    val cells = StringBuilder()
    for (pos in POSITIONS) {
        val figs = StringBuilder()
        for (e in EYES) {
            val fn = files[pos.key to e]
            if (fn != null) figs.append("<figure><a href=\"$fn\"><img src=\"$fn\" alt=\"$e ${esc(pos.nome)}\"></a>" +
                "<span class=\"tag\">$e</span></figure>")
            else {
                val msg = if (pos.key !in captures) "não registrado" else "sem imagem"
                figs.append("<figure class=\"empty\"><span>$msg</span><span class=\"tag\">$e</span></figure>")
            }
        }
        val cls = if (pos.key == "longe" || pos.key == "perto") "cell hl" else "cell"
        cells.append("<div class=\"$cls\" style=\"grid-row:${pos.row + 1};grid-column:${pos.col + 1}\">" +
            "<h2>${esc(pos.nome)}</h2><p>${esc(pos.descr)}</p><div class=\"pair\">$figs</div></div>")
    }
    val tech = info.tecnico.joinToString("") { "<li>${esc(it.trimStart('•', ' '))}</li>" }
    val pac = esc(info.paciente.ifEmpty { "—" })
    return """<!doctype html>
<html lang="pt-BR"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Motilidade ocular — ${esc(info.paciente.ifEmpty { "sem ID" })}</title>
<style>
body{font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;margin:28px;color:#111827;background:#fff}
header{display:flex;justify-content:space-between;align-items:flex-start;gap:24px;border-bottom:2px solid #e2e6ec;padding-bottom:14px;margin-bottom:18px}
h1{margin:0 0 6px;font-size:26px} .sub{color:#6b7280;font-size:13px;margin:0}
.pt{text-align:right} .pt b{font-size:17px} .pt div{color:#6b7280;font-size:14px}
.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:14px}
.cell{background:#f3f5f8;border-radius:12px;padding:12px;border:2px solid transparent} .cell.hl{border-color:#2563eb}
.cell h2{font-size:15px;margin:0} .cell p{margin:3px 0 8px;color:#6b7280;font-size:12px}
.pair{display:flex;gap:6px} figure{margin:0;flex:1;position:relative;background:#000;border-radius:6px;overflow:hidden}
figure img{display:block;width:100%} figure.empty{background:#e1e4e9;min-height:120px;display:flex;align-items:center;justify-content:center;color:#6b7280;font-size:12px}
.tag{position:absolute;top:6px;left:6px;background:#111827;color:#fff;font:600 11px system-ui;padding:2px 6px;border-radius:4px}
.note{font-size:12px;color:#6b7280} .note ul{margin:4px 0 0;padding-left:16px}
@media print{body{margin:10mm} .cell{break-inside:avoid}}
</style></head><body>
<header><div><h1>Motilidade ocular · versões</h1>
<p class="sub">Vista do examinador: OD à esquerda, OE à direita · o lado DIREITO do paciente fica à ESQUERDA da página</p></div>
<div class="pt"><b>Paciente: $pac</b><div>${esc(info.data)}</div></div></header>
<div class="grid">$cells
<div class="note" style="grid-row:4;grid-column:1"><b>Como ler</b><ul><li>Cada quadro: os dois olhos na mesma direção do olhar.</li>
<li>Centro = posição primária (longe); abaixo = perto.</li><li>Clique numa imagem para abrir o original.</li></ul></div>
<div class="note" style="grid-row:4;grid-column:3"><b>Registro</b><ul>$tech</ul></div>
</div></body></html>"""
}

/** PNG + PDF (a 150 dpi, como o PIL) de uma página de resultado. */
fun savePngPdf(bmp: Bitmap, folder: File) {
    FileOutputStream(File(folder, "resultado.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    val doc = PdfDocument()
    val pw = (bmp.width * 72.0 / 150).roundToInt(); val ph = (bmp.height * 72.0 / 150).roundToInt()
    val page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, 1).create())
    page.canvas.drawBitmap(bmp, null, Rect(0, 0, pw, ph), Paint(Paint.FILTER_BITMAP_FLAG))
    doc.finishPage(page)
    FileOutputStream(File(folder, "resultado.pdf")).use { doc.writeTo(it) }
    doc.close()
}

private fun writePng(img: Img, file: File) {
    val m = img.toMat()
    Imgcodecs.imwrite(file.absolutePath, m)
    m.release()
}

/** Salva a motilidade; devolve a página de resultado (para mostrar na tela). */
fun saveMotilityExam(folder: File, captures: Map<String, Capture>, info: ReportInfo): Bitmap {
    folder.mkdirs()
    File(folder, "imagens").mkdirs()
    val files = HashMap<Pair<String, String>, String>()
    val posicoes = JSONArray()
    for ((i, pos) in POSITIONS.withIndex()) {
        val cap = captures[pos.key]
        val entry = JSONObject().apply {
            put("ordem", i + 1); put("posicao", pos.key); put("nome", pos.nome); put("registrado", cap != null)
        }
        if (cap != null) {
            entry.put("hora", cap.hora)
            for (e in EYES) {
                val fr = cap.frames[e]
                if (fr == null) {
                    entry.put(e, JSONObject.NULL)
                    continue
                }
                val fn = fmt("imagens/%02d_%s_%s.png", i + 1, pos.key, e)
                writePng(fr.img, File(folder, fn))
                files[pos.key to e] = fn
                entry.put(e, JSONObject().apply {
                    put("arquivo", fn); put("quadro", fr.n); put("t_monotonic", Math.round(fr.t * 1e6) / 1e6)
                    put("resolucao", JSONArray(listOf(fr.img.w, fr.img.h)))
                })
            }
            val od = cap.frames["OD"]; val oe = cap.frames["OE"]
            if (od != null && oe != null) entry.put("defasagem_OD_OE_ms", Math.round(kotlin.math.abs(od.t - oe.t) * 10000) / 10.0)
        }
        posicoes.put(entry)
    }
    val meta = JSONObject().apply {
        put("programa", "OculoDiag $VERSION"); put("paciente", info.paciente); put("data", info.data)
        put("vista", "examinador (OD à esquerda)"); put("posicoes", posicoes); put("cameras", info.cameras)
    }
    val report = composeMotilityReport(captures, info)
    savePngPdf(report, folder)
    File(folder, "resultado.html").writeText(motilityHtml(captures, info, files))
    File(folder, "exame.json").writeText(meta.toString(2))
    return report
}

// ════════════════════════════════════════════════════════════════════════
//  Pupila
// ════════════════════════════════════════════════════════════════════════

private fun pupilChart(d: Draw, box: IntArray, series: Map<String, List<PupilSample>>,
                       extremes: Map<String, Map<String, Extreme?>>, fS: Paint, fTag: Paint) {
    val (x0, y0, x1, y1) = box.toList()
    val vals = EYES.flatMap { e -> series[e].orEmpty().map { it.mm } }
    val ts = EYES.flatMap { e -> series[e].orEmpty().map { it.t } }
    if (vals.isEmpty()) {
        d.text(x0, (y0 + y1) / 2, "sem medidas", fS, MUTED)
        return
    }
    val lo = floor(vals.min() - 0.3); val hi = ceil(vals.max() + 0.3)
    val T = max(1.0, ts.max())
    val px0 = x0 + 46f; val py0 = y0 + 8f; val px1 = x1 - 10f; val py1 = y1 - 28f
    fun X(t: Double) = (px0 + (px1 - px0) * t / T).toFloat()
    fun Y(v: Double) = (py1 - (py1 - py0) * (v - lo) / max(1e-6, hi - lo)).toFloat()
    val step = if (hi - lo <= 8) 1 else 2
    var v = lo.toInt()
    while (v <= hi.toInt()) {
        d.line(px0, Y(v.toDouble()), px1, Y(v.toDouble()), LINE, 1f)
        d.text(x0, Y(v.toDouble()) - 8, "$v mm", fS, MUTED)
        v += step
    }
    val tstep = listOf(1, 2, 5, 10, 15, 30, 60, 120, 300).firstOrNull { T / it <= 12 } ?: 600
    var k = 0
    while (k <= T.toInt()) {
        d.line(X(k.toDouble()), py1, X(k.toDouble()), py1 + 4, MUTED, 1f)
        d.text(X(k.toDouble()) - 8, py1 + 8, "$k s", fS, MUTED)
        k += tstep
    }
    for (e in EYES) {
        val pts = series[e].orEmpty()
        var seg = ArrayList<Pair<Float, Float>>()
        for ((i, p) in pts.withIndex()) {
            if (seg.isNotEmpty() && p.t - pts[i - 1].t > 0.5) {   // falha de medida (piscada): quebra a linha
                d.polyline(seg, EYE_RGB.getValue(e), 2f)
                seg = ArrayList()
            }
            seg += X(p.t) to Y(p.mm)
        }
        d.polyline(seg, EYE_RGB.getValue(e), 2f)
        for ((kind, _, _) in PUPIL_EXTREMES) {
            val ex = extremes[e]?.get(kind) ?: continue
            d.circle(X(ex.t), Y(ex.mm), 5f, EYE_RGB.getValue(e), Color.WHITE, 2f)
        }
    }
    val lx = px1 - 150
    for ((i, e) in EYES.withIndex()) {
        d.line(lx + i * 75, py0 + 8, lx + i * 75 + 22, py0 + 8, EYE_RGB.getValue(e), 3f)
        d.text(lx + i * 75 + 28, py0, e, fTag, INK)
    }
}

fun markedBitmap(ex: Extreme, label: Boolean = false): Bitmap {
    val m = ex.frame.img.toMat()
    drawPupil(m, ex.reading, label)
    return matToBitmap(m, release = true)
}

fun composePupilReport(snap: PupilSnapshot, info: ReportInfo): Bitmap {
    val sample = EYES.flatMap { e -> snap.extremes[e].orEmpty().values.filterNotNull() }.firstOrNull()?.frame?.img
    val ar = if (sample != null) sample.w.toDouble() / sample.h else 4.0 / 3
    val ih = if (ar < 1.1) 230 else 190
    val iw = (ih * ar).roundToInt()
    val margin = 44; val pad = 18; val gap = 10; val gx = 24
    var cardW = 2 * iw + gap + 2 * pad
    val W = max(2 * margin + 2 * cardW + gx, 1100)
    cardW = (W - 2 * margin - gx) / 2
    val headerH = 132; val cardH = pad + 34 + ih + 84 + 54 + pad; val chartH = 300; val footerH = 54
    val H = headerH + cardH + 24 + chartH + footerH + margin / 2

    val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    c.drawColor(Color.WHITE)
    val d = Draw(c)
    val fH = font(18, true); val fB = font(15); val fS = font(13); val fTag = font(12, true); val fBig = font(26, true)

    header(d, W, margin, headerH, "Pupila · resposta à luz",
        "Vista do examinador: OD à esquerda, OE à direita · diâmetro relativo à íris " +
            "(mm estimado com íris de $HVID_MM mm)", info)

    for ((col, e) in EYES.withIndex()) {
        val x = margin + col * (cardW + gx); val y = headerH
        d.rrect(x, y, x + cardW, y + cardH, 14, CARD)
        d.text(x + pad, y + pad - 2, "$e · ${EYE_NAMES[e]}", fH, EYE_RGB.getValue(e))
        val ex = snap.extremes[e].orEmpty()
        val tw = (cardW - 2 * pad - gap) / 2
        for ((k, triple) in PUPIL_EXTREMES.withIndex()) {
            val (kind, title, sub) = triple
            val ex0 = x + pad + k * (tw + gap); val ey0 = y + pad + 34
            val r = ex[kind]
            if (r == null) {
                d.rrect(ex0, ey0, ex0 + tw, ey0 + ih, 6, EMPTY)
                val msg = "sem medida"
                d.text(ex0 + (tw - d.len(msg, fS)) / 2, ey0 + ih / 2 - 8, msg, fS, MUTED)
            } else {
                val b = markedBitmap(r)
                d.fit(b, ex0, ey0, tw, ih)
                b.recycle()
            }
            val ty = ey0 + ih + 8
            d.text(ex0, ty, title, fB, INK)
            d.text(ex0, ty + 20, sub, fS, MUTED)
            if (r != null) {
                val big = fmt("%.1f mm", r.mm)
                d.text(ex0, ty + 40, big, fBig, INK)
                d.text(ex0 + d.len(big, fBig) + 10, ty + 50, fmt("P/I %.2f · aos %.1f s", r.ratio, r.t), fS, MUTED)
            }
        }
        val mx = ex["max"]; val mn = ex["min"]
        val line = if (mx != null && mn != null) {
            val amp = mx.mm - mn.mm
            fmt("Amplitude %.1f mm  ·  constrição %.0f%% do maior diâmetro", amp, 100 * amp / mx.mm)
        } else "Amplitude: sem medidas suficientes"
        d.text(x + pad, y + cardH - pad - 22, line, fB, INK)
    }

    val cy = headerH + cardH + 24
    d.rrect(margin, cy, W - margin, cy + chartH, 14, CARD)
    d.text(margin + pad, cy + pad - 2, "Diâmetro ao longo da avaliação", fH, INK)
    pupilChart(d, intArrayOf(margin + pad, cy + 50, W - margin - pad, cy + chartH - 8), snap.series, snap.extremes, fS, fTag)

    d.text(margin, H - footerH + 8, info.tecnico.joinToString("  ·  "), fS, MUTED)
    d.text(margin, H - footerH + 28, "OculoDiag $VERSION · gerado em ${now("dd/MM/yyyy HH:mm")} · medidas " +
        "quadro a quadro em pupila.csv · fotos originais em imagens/", fS, MUTED)
    return bmp
}

fun savePupilExam(folder: File, snap: PupilSnapshot, info: ReportInfo) {
    folder.mkdirs()
    File(folder, "imagens").mkdirs()
    val olhos = JSONObject()
    for (e in EYES) {
        val ent = JSONObject().put("quadros_medidos", snap.series[e].orEmpty().size)
        for ((kind, title, sub) in PUPIL_EXTREMES) {
            val r = snap.extremes[e]?.get(kind)
            if (r == null) {
                ent.put(kind, JSONObject.NULL)
                continue
            }
            val name = if (kind == "max") "maior" else "menor"
            val raw = "imagens/${e}_$name.png"; val marked = "imagens/${e}_${name}_marcada.png"
            writePng(r.frame.img, File(folder, raw))
            val m = r.frame.img.toMat()
            drawPupil(m, r.reading)
            Imgcodecs.imwrite(File(folder, marked).absolutePath, m)
            m.release()
            val rd = r.reading
            ent.put(kind, JSONObject().apply {
                put("descricao", "$title ($sub)"); put("mm_estimado", round2(r.mm))
                put("razao_pupila_iris", Math.round(r.ratio * 1e4) / 1e4); put("pupila_diam_px", round2(2 * rd.r))
                put("iris_diam_px", round2(2 * rd.iris.third)); put("t_s", Math.round(r.t * 1e3) / 1e3)
                put("imagem", raw); put("imagem_marcada", marked)
            })
        }
        val mx = ent.optJSONObject("max"); val mn = ent.optJSONObject("min")
        if (mx != null && mn != null) ent.put("amplitude_mm", round2(mx.getDouble("mm_estimado") - mn.getDouble("mm_estimado")))
        olhos.put(e, ent)
    }
    val meta = JSONObject().apply {
        put("programa", "OculoDiag $VERSION"); put("paciente", info.paciente); put("data", info.data)
        put("duracao_s", round2(snap.duracao)); put("vista", "examinador (OD à esquerda)")
        put("regua", "mm = (diâmetro pupila / diâmetro íris) × $HVID_MM mm"); put("olhos", olhos)
        put("cameras", info.cameras)
    }
    File(folder, "pupila.csv").bufferedWriter().use { f ->
        f.write("olho,t_s,pupila_mm_estimado,razao_pupila_iris,pupila_diam_px,iris_diam_px,confianca\n")
        for (e in EYES) for (p in snap.series[e].orEmpty())
            f.write(fmt("%s,%.3f,%.2f,%.4f,%.2f,%.2f,%.2f\n", e, p.t, p.mm, p.ratio, p.diamPx, p.irisPx, p.conf))
    }
    savePngPdf(composePupilReport(snap, info), folder)
    File(folder, "exame.json").writeText(meta.toString(2))
}
