package br.oculodiag.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import br.oculodiag.Frame
import br.oculodiag.PupilReading
import br.oculodiag.ROI_MIN
import br.oculodiag.drawPupil
import br.oculodiag.matToBitmap
import br.oculodiag.roiText
import kotlin.math.abs
import kotlin.math.min

/** O que uma FrameView deve mostrar agora. `full` = quadro inteiro (edição
 *  do recorte); `pupil` = desenhar a leitura por cima. */
class Shown(
    val frame: Frame? = null,
    val msg: String = "",
    val reading: PupilReading? = null,
    val pupil: Boolean = false,
    val full: Boolean = false,
)

/**
 * Vídeo ao vivo de uma câmera, reescalado para caber (equivale ao Preview do
 * Python). Busca o quadro mais recente a cada vsync (até ~30 por segundo),
 * sem passar pelo Compose. No modo de edição mostra o quadro INTEIRO com o
 * recorte por cima: arrastar desenha um novo, arrastar dentro move, arrastar
 * um canto redimensiona.
 */
@SuppressLint("ViewConstructor")
class FrameView(ctx: Context) : View(ctx) {
    var provider: () -> Shown = { Shown() }
    var editing = false
        set(v) {
            if (field != v) { field = v; drag = null; invalidate() }
        }
    var editRect: DoubleArray? = null
    var onEdit: ((DoubleArray?) -> Unit)? = null
    var highlight: Int = 0
        set(v) { if (field != v) { field = v; invalidate() } }
    var badge: String? = null
        set(v) { if (field != v) { field = v; invalidate() } }
    var badgeColor: Int = Color.DKGRAY

    private val dp = resources.displayMetrics.density
    private var bmp: Bitmap? = null
    private var lastFrame: Frame? = null
    private var lastReading: PupilReading? = null
    private var lastFull = false
    private var lastPupil = false
    private var msg = ""
    private var lastRender = 0L
    private var attached = false
    private var map: RectF? = null      // onde a imagem está dentro da view

    private val ticker = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!attached) return
            poll()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        Choreographer.getInstance().postFrameCallback(ticker)
    }

    override fun onDetachedFromWindow() {
        attached = false
        Choreographer.getInstance().removeFrameCallback(ticker)
        super.onDetachedFromWindow()
    }

    private fun poll() {
        val now = System.nanoTime()
        if (now - lastRender < 30_000_000L) return
        val s = try { provider() } catch (_: Exception) { Shown(msg = "erro") }
        val fr = s.frame
        if (fr == null) {
            if (bmp != null || msg != s.msg) {
                bmp = null
                lastFrame = null
                msg = s.msg
                invalidate()
            }
            return
        }
        if (fr === lastFrame && s.reading === lastReading && s.full == lastFull && s.pupil == lastPupil) return
        val img = if (s.full) fr.full ?: fr.img else fr.img
        val m = img.toMat()
        if (s.pupil && !s.full) drawPupil(m, s.reading, label = false)
        bmp = matToBitmap(m, bmp, release = true)
        lastFrame = fr; lastReading = s.reading; lastFull = s.full; lastPupil = s.pupil
        lastRender = now
        invalidate()
    }

    private val pFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pBmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val pStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        pFill.color = C.video.argb()
        c.drawRect(0f, 0f, w, h, pFill)
        val b = bmp
        if (b == null) {
            map = null
            pText.color = C.muted.argb()
            pText.textSize = 13 * dp
            val lines = msg.split("\n")
            var y = h / 2 - (lines.size - 1) * 9 * dp
            for (ln in lines) {
                c.drawText(ln, w / 2, y, pText)
                y += 18 * dp
            }
        } else {
            val s = min(w / b.width, h / b.height)
            val nw = b.width * s; val nh = b.height * s
            val r = RectF((w - nw) / 2, (h - nh) / 2, (w + nw) / 2, (h + nh) / 2)
            map = r
            c.drawBitmap(b, null, r, pBmp)
            if (editing) drawRoi(c, r, b.width, b.height)
        }
        if (highlight != 0) {
            pStroke.color = highlight
            pStroke.strokeWidth = 4 * dp
            pStroke.pathEffect = null
            c.drawRect(2 * dp, 2 * dp, w - 2 * dp, h - 2 * dp, pStroke)
        }
        badge?.let { t ->
            pText.textSize = 12 * dp
            pText.color = Color.WHITE
            val tw = pText.measureText(t) + 20 * dp
            pFill.color = badgeColor
            c.drawRoundRect(RectF(8 * dp, 8 * dp, 8 * dp + tw, 32 * dp), 8 * dp, 8 * dp, pFill)
            c.drawText(t, 8 * dp + tw / 2, 25 * dp, pText)
        }
    }

    private fun toView(r: RectF, u: Double, v: Double) = (r.left + u * r.width()).toFloat() to (r.top + v * r.height()).toFloat()

    private fun drawRoi(c: Canvas, m: RectF, W: Int, H: Int) {
        val rect = editRect
        val label: String
        if (rect != null) {
            val (x0, y0) = toView(m, rect[0], rect[1])
            val (x1, y1) = toView(m, rect[0] + rect[2], rect[1] + rect[3])
            // escurece o que fica fora do recorte
            pFill.color = Color.argb(166, 0, 0, 0)
            c.drawRect(m.left, m.top, m.right, y0, pFill)
            c.drawRect(m.left, y1, m.right, m.bottom, pFill)
            c.drawRect(m.left, y0, x0, y1, pFill)
            c.drawRect(x1, y0, m.right, y1, pFill)
            pStroke.color = C.accent.argb()
            pStroke.strokeWidth = 2 * dp
            pStroke.pathEffect = null
            c.drawRect(x0, y0, x1, y1, pStroke)
            pStroke.strokeWidth = 1 * dp
            pStroke.pathEffect = DashPathEffect(floatArrayOf(3 * dp, 5 * dp), 0f)
            for (g in listOf(1f / 3, 2f / 3)) {      // terços: ajudam a centralizar o olho
                c.drawLine(x0 + (x1 - x0) * g, y0, x0 + (x1 - x0) * g, y1, pStroke)
                c.drawLine(x0, y0 + (y1 - y0) * g, x1, y0 + (y1 - y0) * g, pStroke)
            }
            pStroke.pathEffect = null
            for ((cx, cy) in listOf(x0 to y0, x1 to y0, x0 to y1, x1 to y1)) {
                pFill.color = Color.WHITE
                c.drawRect(cx - 7 * dp, cy - 7 * dp, cx + 7 * dp, cy + 7 * dp, pFill)
                pStroke.strokeWidth = 2 * dp
                c.drawRect(cx - 7 * dp, cy - 7 * dp, cx + 7 * dp, cy + 7 * dp, pStroke)
            }
            label = roiText(rect, W, H)
        } else label = "arraste sobre a imagem para marcar o olho"
        pText.textSize = 12 * dp
        pText.color = C.text.argb()
        val tw = pText.measureText(label) + 20 * dp
        val cx = m.centerX()
        pFill.color = C.card3.argb()
        c.drawRoundRect(RectF(cx - tw / 2, m.bottom - 34 * dp, cx + tw / 2, m.bottom - 8 * dp), 8 * dp, 8 * dp, pFill)
        c.drawText(label, cx, m.bottom - 16 * dp, pText)
    }

    // -- edição do recorte por toque ----------------------------------------
    private class Drag(val prev: DoubleArray?, var mode: String, var anchor: Pair<Double, Double>,
                       var off: Pair<Double, Double> = 0.0 to 0.0)

    private var drag: Drag? = null

    private fun toNorm(x: Float, y: Float): Pair<Double, Double>? {
        val m = map ?: return null
        return ((x - m.left) / m.width()).toDouble().coerceIn(0.0, 1.0) to
            ((y - m.top) / m.height()).toDouble().coerceIn(0.0, 1.0)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!editing) return false
        val m = map ?: return true
        val n = toNorm(ev.x, ev.y) ?: return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val r = editRect
                val d = Drag(r?.copyOf(), "new", n)
                if (r != null) {
                    val x0 = r[0]; val y0 = r[1]; val x1 = r[0] + r[2]; val y1 = r[1] + r[3]
                    val corners = listOf((x0 to y0) to (x1 to y1), (x1 to y0) to (x0 to y1),
                        (x0 to y1) to (x1 to y0), (x1 to y1) to (x0 to y0))
                    var hit = false
                    for ((corner, opp) in corners) {
                        val (px, py) = toView(m, corner.first, corner.second)
                        if (abs(px - ev.x) <= 24 * dp && abs(py - ev.y) <= 24 * dp) {
                            d.mode = "resize"; d.anchor = opp; hit = true
                            break
                        }
                    }
                    if (!hit && n.first in x0..x1 && n.second in y0..y1) {
                        d.mode = "move"; d.off = (n.first - x0) to (n.second - y0)
                    }
                }
                drag = d
            }
            MotionEvent.ACTION_MOVE -> {
                val d = drag ?: return true
                val r = editRect
                if (d.mode == "move" && r != null) {
                    val w = r[2]; val h = r[3]
                    val x = (n.first - d.off.first).coerceIn(0.0, 1.0 - w)
                    val y = (n.second - d.off.second).coerceIn(0.0, 1.0 - h)
                    editRect = doubleArrayOf(x, y, w, h)
                } else {
                    val (ax, ay) = d.anchor
                    editRect = doubleArrayOf(min(ax, n.first), min(ay, n.second), abs(n.first - ax), abs(n.second - ay))
                }
                onEdit?.invoke(editRect)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val d = drag ?: return true
                val r = editRect
                if (r == null || r[2] < ROI_MIN || r[3] < ROI_MIN) editRect = d.prev   // toque solto / área minúscula
                drag = null
                onEdit?.invoke(editRect)
                invalidate()
            }
        }
        return true
    }
}
