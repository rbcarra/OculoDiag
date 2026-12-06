package br.oculodiag

import android.util.Log
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.RotatedRect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import org.opencv.videoio.VideoCapture
import org.opencv.videoio.Videoio
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// Tamanho do olho na posição atual das câmeras, em PIXELS: raio da íris ~54
// px, o mesmo nos dois modos (o GC0308 em 320×240 entrega o centro do sensor
// na mesma escala). Círculos fora da faixa são descartados; depois de ~15
// medidas boas a faixa se estreita em volta da íris real do paciente.
const val IRIS_R_PX = 54.0
val IRIS_R_RANGE = 0.70 to 1.35       // tolerância sobre o esperado: 38–73 px
val PUPIL_IRIS_RANGE = 0.12 to 0.72   // pupila / íris: ~1,4 a 8,4 mm numa íris de 11,7 mm
const val HVID_MM = 11.7              // diâmetro horizontal médio da íris (adulto)
const val PUPIL_MIN_CONF = 0.35

class PupilReading(
    val x: Double, val y: Double,      // centro da pupila (px do quadro analisado)
    val r: Double,                     // raio da pupila = semieixo MAIOR da elipse
    val ellipse: RotatedRect,          // para desenhar
    val iris: Triple<Double, Double, Double>,  // (cx, cy, raio) -- raio = mediana aprendida
    val ratio: Double,                 // diâmetro pupila / diâmetro íris
    val mm: Double,                    // estimativa: ratio × HVID_MM
    val conf: Double,                  // 0..1
)

private class Ring(val mean: Double, val px: IntArray)

/** (média, pixels) do anel r0..r1 em volta de (cx, cy), ou null. */
private fun diskMean(g: Gray, cx: Double, cy: Double, r0: Double, r1: Double): Ring? {
    val x0 = max(0, (cx - r1).toInt()); val x1 = min(g.w, (cx + r1).toInt() + 1)
    val y0 = max(0, (cy - r1).toInt()); val y1 = min(g.h, (cy + r1).toInt() + 1)
    if (x1 - x0 < 2 || y1 - y0 < 2) return null
    val a = r0 * r0; val b = r1 * r1
    var cnt = 0
    val buf = IntArray((x1 - x0) * (y1 - y0))
    var sum = 0L
    for (y in y0 until y1) {
        val dy = y - cy
        for (x in x0 until x1) {
            val dx = x - cx
            val d2 = dx * dx + dy * dy
            if (d2 >= a && d2 <= b) {
                val v = g[x, y]
                buf[cnt++] = v
                sum += v
            }
        }
    }
    if (cnt < 8) return null
    return Ring(sum.toDouble() / cnt, buf.copyOf(cnt))
}

/** Reflexo corneano dos LEDs IR dentro da íris: pele, pálpebra fechada e
 *  sobrancelha não têm. `base` = nível de cinza da íris. */
private fun hasGlint(g: Gray, x: Double, y: Double, r: Double, base: Double): Boolean {
    val inner = diskMean(g, x, y, 0.0, r * 0.85) ?: return false
    val thr = max(150.0, base + 70)
    val bright = inner.px.count { it >= thr }
    return bright > 0 && bright.toDouble() / inner.px.size < 0.05
}

private fun std(v: IntArray): Double {
    val m = v.average()
    var s = 0.0
    for (x in v) s += (x - m) * (x - m)
    return sqrt(s / v.size)
}

const val LIMBUS_SECTOR_DEG = 35.0    // meia abertura dos setores horizontais (3 e 9 h)
const val LIMBUS_STEP_DEG = 2.5

/** Círculo de mínimos quadrados (Kåsa) pelos pontos, ou null. */
private fun circleLsq(xs: DoubleArray, ys: DoubleArray): Triple<Double, Double, Double>? {
    // [2x 2y 1]·[cx cy c] = x²+y²  ->  equações normais 3×3 (Cramer)
    var a11 = 0.0; var a12 = 0.0; var a13 = 0.0; var a22 = 0.0; var a23 = 0.0; val a33 = xs.size.toDouble()
    var b1 = 0.0; var b2 = 0.0; var b3 = 0.0
    for (i in xs.indices) {
        val x = 2 * xs[i]; val y = 2 * ys[i]; val q = xs[i] * xs[i] + ys[i] * ys[i]
        a11 += x * x; a12 += x * y; a13 += x; a22 += y * y; a23 += y
        b1 += x * q; b2 += y * q; b3 += q
    }
    fun det(m11: Double, m12: Double, m13: Double, m21: Double, m22: Double, m23: Double,
            m31: Double, m32: Double, m33: Double) =
        m11 * (m22 * m33 - m23 * m32) - m12 * (m21 * m33 - m23 * m31) + m13 * (m21 * m32 - m22 * m31)
    val d = det(a11, a12, a13, a12, a22, a23, a13, a23, a33)
    if (abs(d) < 1e-9) return null
    val cx = det(b1, a12, a13, b2, a22, a23, b3, a23, a33) / d
    val cy = det(a11, b1, a13, a12, b2, a23, a13, b3, a33) / d
    val c = det(a11, a12, b1, a12, a22, b2, a13, a23, b3) / d
    return Triple(cx, cy, sqrt(max(1e-9, c + cx * cx + cy * cy)))
}

/**
 * Borda da íris (limbo) medida só nos setores HORIZONTAIS, onde pálpebra,
 * cílios e sobrancelha não cobrem a íris -- é também onde se define o
 * diâmetro horizontal (HVID) de 11,7 mm. Em cada raio a partir de (cx, cy), a
 * borda escuro->claro (íris->esclera) mais forte; círculo por RANSAC (amostras
 * com os dois lados) e refinado nos inliers. `rMin` (além da borda da pupila)
 * evita confundir a pupila dilatada com o limbo. (cx, cy, r) ou null.
 */
fun limbusFit(gMat: Mat, cx: Double, cy: Double, rRef: Double, rMin: Double? = null): Triple<Double, Double, Double>? {
    val w = gMat.cols(); val h = gMat.rows()
    val r0 = max(rRef * 0.70, rMin ?: 0.0); val r1 = rRef * 1.35
    val nr = r1.toInt() - r0.toInt() + 1
    if (nr < 6) return null
    val rs = DoubleArray(nr) { (r0.toInt() + it).toDouble() }
    val half = ArrayList<Double>()
    run { var a = -LIMBUS_SECTOR_DEG; while (a <= LIMBUS_SECTOR_DEG + 1e-6) { half += a; a += LIMBUS_STEP_DEG } }
    val nh = half.size
    val nAng = 2 * nh
    val angs = DoubleArray(nAng) { Math.toRadians(if (it < nh) half[it] else 180.0 + half[it - nh]) }
    // só a região dos raios (mais rápido que a imagem inteira)
    val m = r1.toInt() + 8
    val x0 = max(0, cx.toInt() - m); val y0 = max(0, (cy - r1 * 0.6).toInt() - 8)
    val x1 = min(w, cx.toInt() + m + 1); val y1 = min(h, (cy + r1 * 0.6).toInt() + 9)
    if (x1 - x0 < 8 || y1 - y0 < 8) return null
    val sub = gMat.submat(y0, y1, x0, x1)
    val bl = Mat()
    Imgproc.GaussianBlur(sub, bl, Size(0.0, 0.0), max(1.0, rRef * 0.035))
    sub.release()
    val bg = Gray.of(bl)
    bl.release()
    val bw = bg.w; val bh = bg.h
    /** Amostra bilinear (fora do recorte = 0, como o cv2.remap). */
    fun sample(x: Double, y: Double): Double {
        val xi = kotlin.math.floor(x).toInt(); val yi = kotlin.math.floor(y).toInt()
        val fx = x - xi; val fy = y - yi
        fun v(xx: Int, yy: Int) = if (xx in 0 until bw && yy in 0 until bh) bg[xx, yy].toDouble() else 0.0
        return (v(xi, yi) * (1 - fx) + v(xi + 1, yi) * fx) * (1 - fy) + (v(xi, yi + 1) * (1 - fx) + v(xi + 1, yi + 1) * fx) * fy
    }
    val kIdx = IntArray(nAng); val strength = DoubleArray(nAng); val inside = BooleanArray(nAng)
    val prof = DoubleArray(nr)
    for (a in 0 until nAng) {
        val ca = cos(angs[a]); val sa = sin(angs[a])
        var ins = true
        for (j in 0 until nr) {
            val x = cx + ca * rs[j]; val y = cy + sa * rs[j]
            if (x < 1 || x > w - 2 || y < 1 || y > h - 2) ins = false
            prof[j] = sample(x - x0, y - y0)
        }
        inside[a] = ins
        var bi = 0; var bv = Double.NEGATIVE_INFINITY
        for (j in 0 until nr - 3) {
            val d = prof[j + 3] - prof[j]
            if (d > bv) { bv = d; bi = j }
        }
        kIdx[a] = bi; strength[a] = bv
    }
    val ok = BooleanArray(nAng) { inside[it] && strength[it] > 0 }
    if (ok.count { it } < 10) return null
    val thr = max(4.0, 0.4 * median(DoubleArray(ok.count { it }).also { arr ->
        var k = 0
        for (a in 0 until nAng) if (ok[a]) arr[k++] = strength[a]
    }))
    for (a in 0 until nAng) ok[a] = ok[a] && strength[a] > thr
    val side = IntArray(nAng) { if (it < nh) 0 else 1 }     // 0 = direita da imagem, 1 = esquerda
    if ((0 until nAng).count { ok[it] && side[it] == 0 } < 4 || (0 until nAng).count { ok[it] && side[it] == 1 } < 4) return null
    val px = ArrayList<Double>(); val py = ArrayList<Double>(); val ps = ArrayList<Int>()
    for (a in 0 until nAng) if (ok[a]) {
        val rr = rs[kIdx[a]] + 1.5
        px += cx + cos(angs[a]) * rr; py += cy + sin(angs[a]) * rr; ps += side[a]
    }
    val n = px.size
    val i0 = (0 until n).filter { ps[it] == 0 }; val i1 = (0 until n).filter { ps[it] == 1 }
    // RANSAC: 80 círculos, cada um com 2 pontos de um lado e 1 do outro
    val rnd = java.util.Random(1)
    val tol = max(1.5, rRef * 0.03)
    var best: BooleanArray? = null; var bestN = 0
    for (iter in 0 until 80) {
        val (a_, b_) = if (iter < 40) i0 to i1 else i1 to i0
        val p1 = a_[rnd.nextInt(a_.size)]; val p2 = a_[rnd.nextInt(a_.size)]; val p3 = b_[rnd.nextInt(b_.size)]
        if (p1 == p2) continue
        val xa = px[p1]; val ya = py[p1]; val xb = px[p2]; val yb = py[p2]; val xc = px[p3]; val yc = py[p3]
        val dd = 2 * (xa * (yb - yc) + xb * (yc - ya) + xc * (ya - yb))
        if (abs(dd) < 1e-6) continue
        val qa = xa * xa + ya * ya; val qb = xb * xb + yb * yb; val qc = xc * xc + yc * yc
        val ux = (qa * (yb - yc) + qb * (yc - ya) + qc * (ya - yb)) / dd
        val uy = (qa * (xc - xb) + qb * (xa - xc) + qc * (xb - xa)) / dd
        val ur = hypot(xa - ux, ya - uy)
        if (ur < r0 || ur > r1) continue
        val inl = BooleanArray(n) { abs(hypot(px[it] - ux, py[it] - uy) - ur) <= tol }
        var cnt = 0; var c0 = 0; var c1 = 0
        for (k in 0 until n) if (inl[k]) { cnt++; if (ps[k] == 0) c0++ else c1++ }
        if (cnt > bestN && c0 >= 3 && c1 >= 3) { best = inl; bestN = cnt }
    }
    val b = best ?: return null
    if (bestN < 12) return null
    val xs = DoubleArray(bestN); val ys = DoubleArray(bestN)
    var k = 0
    for (i in 0 until n) if (b[i]) { xs[k] = px[i]; ys[k] = py[i]; k++ }
    val (fx, fy, fr) = circleLsq(xs, ys) ?: return null
    if (fr < r0 || fr > r1 || hypot(fx - cx, fy - cy) > 0.35 * rRef) return null
    return Triple(fx, fy, fr)
}

/**
 * Acha íris e pupila quadro a quadro (um por olho, guarda estado).
 *
 * 1. Íris (localização): círculo de Hough só na faixa de tamanho esperada,
 *    mais escuro que a volta e com o reflexo dos LEDs dentro.
 * 2. Pupila: 'starburst' a partir de alguns pontos de partida dentro da íris;
 *    em cada raio, a borda escuro->claro mais forte na faixa possível; elipse
 *    nas bordas coerentes. Reflexos são apagados antes.
 * 3. Íris (medida): limbo só nos setores horizontais (limbusFit), a partir do
 *    centro da pupila; se o centro mudou, a pupila é refeita. Pupila fora do
 *    centro da íris (> 0,3 raio) = medida descartada.
 * O raio da íris não muda: a mediana das medidas do limbo serve para
 * estreitar a busca e é a régua da pupila (mm = razão × 11,7 mm).
 */
class PupilTracker(irisRPx: Double = IRIS_R_PX) {
    private val rPrior = irisRPx
    private val irisR = ArrayDeque<Double>()
    private var prev: Triple<Double, Double, Double>? = null
    private var miss = 0

    val learned get() = irisR.size >= 15
    val rIris get() = if (learned) median(irisR.toDoubleArray()) else rPrior

    private fun findIris(g: Gray, gMat: Mat): Triple<Double, Double, Double>? {
        val r = rIris
        val (lo, hi) = if (learned) 0.85 to 1.18 else IRIS_R_RANGE
        val s = min(1.0, 36.0 / r)
        val scaled = Mat()
        if (s < 1) Imgproc.resize(gMat, scaled, Size(), s, s, Imgproc.INTER_AREA) else gMat.copyTo(scaled)
        val small = Mat()
        Imgproc.medianBlur(scaled, small, 5)
        scaled.release()
        val rs = r * s
        val circles = Mat()
        Imgproc.HoughCircles(small, circles, Imgproc.HOUGH_GRADIENT, 1.5, max(4.0, rs * 0.5), 60.0, 18.0,
            max(3, (rs * lo).toInt()), (rs * hi).toInt() + 1)
        val sg = Gray.of(small)
        small.release()
        var best: Triple<Double, Double, Double>? = null
        var bestSc = -1e9
        val nc = min(8, circles.cols())
        for (i in 0 until nc) {
            val c = circles.get(0, i) ?: continue
            val x = c[0]; val y = c[1]; val rr = c[2]
            val a = diskMean(sg, x, y, 0.0, rr * 0.85)
            val b = diskMean(sg, x, y, rr * 1.1, rr * 1.4)
            if (a == null || b == null || b.mean - a.mean < 6) continue
            if (!hasGlint(g, x / s, y / s, rr / s, a.mean)) continue
            var sc = b.mean - a.mean
            val p = prev
            if (p != null && miss < 15) sc -= 20 * hypot(x / s - p.first, y / s - p.second) / r
            if (sc > bestSc) {
                best = Triple(x / s, y / s, rr / s)
                bestSc = sc
            }
        }
        circles.release()
        return best
    }

    private class Fit(val px: Double, val py: Double, val rp: Double, val ell: RotatedRect, val conf: Double)

    private fun findPupil(g: Gray, gMat: Mat, iris: Triple<Double, Double, Double>): Fit? {
        val (icx, icy, ir) = iris
        val R = (ir * 0.95).toInt()
        val x0 = max(0, (icx - R).toInt()); val y0 = max(0, (icy - R).toInt())
        val x1 = min(g.w, (icx + R).toInt() + 1); val y1 = min(g.h, (icy + R).toInt() + 1)
        if (y1 - y0 < 12 || x1 - x0 < 12) return null
        val sub = gMat.submat(y0, y1, x0, x1)
        var crop = sub.clone()
        sub.release()
        val cw = x1 - x0; val ch = y1 - y0
        val cg = Gray.of(crop)
        // mediana do recorte (np.median)
        val hist = IntArray(256)
        for (b in cg.d) hist[b.toInt() and 0xFF]++
        val med = histMedian(hist, cg.d.size)
        val thr = max(200.0, med + 90)
        val glint = Mat.zeros(ch, cw, CvType.CV_8UC1)
        var anyGlint = false
        run {
            val gb = ByteArray(cw * ch)
            for (k in gb.indices) if ((cg.d[k].toInt() and 0xFF) >= thr) { gb[k] = 1; anyGlint = true }
            if (anyGlint) glint.put(0, 0, gb)
        }
        val seeds = mutableListOf<Pair<Double, Double>>()
        if (anyGlint) {
            Imgproc.dilate(glint, glint, Mat.ones(5, 5, CvType.CV_8UC1))
            val inp = Mat()
            Photo.inpaint(crop, glint, inp, 3.0, Photo.INPAINT_TELEA)
            crop.release()
            crop = inp
            val m = Imgproc.moments(glint, true)
            if (m.m00 > 0) seeds += (m.m10 / m.m00) to (m.m01 / m.m00)
        }
        val blur = Mat()
        Imgproc.GaussianBlur(crop, blur, Size(0.0, 0.0), max(1.0, ir * 0.025))
        val dark = Mat()
        Imgproc.GaussianBlur(crop, dark, Size(0.0, 0.0), max(1.5, ir * 0.08))
        crop.release()
        val cx = icx - x0; val cy = icy - y0
        // ponto mais escuro a até meia íris do centro
        val dg = Gray.of(dark)
        dark.release()
        var dminV = 256; var dmx = 0; var dmy = 0
        val lim = (0.5 * ir) * (0.5 * ir)
        for (y in 0 until ch) for (x in 0 until cw) {
            val v = if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= lim) dg[x, y] else 255
            if (v < dminV) { dminV = v; dmx = x; dmy = y }
        }
        val glintArg = if (anyGlint) glint else null
        val blurG = Gray.of(blur)
        var best: Fit? = null
        for (seed in listOf(dmx.toDouble() to dmy.toDouble(), cx to cy) + seeds) {
            val fit = fitPupil(blur, blurG, glintArg, seed, cx to cy, ir)
            if (fit != null && (best == null || fit.conf > best.conf)) best = fit
        }
        blur.release()
        glint.release()
        val b = best ?: return null
        val e = b.ell
        return Fit(b.px + x0, b.py + y0, b.rp,
            RotatedRect(Point(e.center.x + x0, e.center.y + y0), e.size, e.angle), b.conf)
    }

    private fun histMedian(hist: IntArray, n: Int): Double {
        fun kth(k: Int): Int {
            var acc = 0
            for (v in 0 until 256) {
                acc += hist[v]
                if (acc > k) return v
            }
            return 255
        }
        return if (n % 2 == 1) kth(n / 2).toDouble() else (kth(n / 2 - 1) + kth(n / 2)) / 2.0
    }

    /** Raios a partir do `seed`; raios cuja borda cai sobre um reflexo são
     *  ignorados. Elipse nas bordas coerentes, duas passadas (a 2ª parte do
     *  centro da 1ª elipse). */
    private fun fitPupil(blur: Mat, blurG: Gray, glint: Mat?, seed: Pair<Double, Double>,
                         center: Pair<Double, Double>, ir: Double): Fit? {
        var px = seed.first; var py = seed.second
        val rmin = max(2, (PUPIL_IRIS_RANGE.first * ir).toInt())
        val rmax = max(rmin + 3, (PUPIL_IRIS_RANGE.second * ir).toInt())
        val nAng = 64
        val W = rmax + 3
        val fl = Imgproc.WARP_POLAR_LINEAR + Imgproc.INTER_LINEAR + Imgproc.WARP_FILL_OUTLIERS
        var ell: RotatedRect? = null
        var inlCount = 0
        val pol = Mat()
        val pb = ByteArray(W * nAng)
        val idx = IntArray(nAng)
        val strength = DoubleArray(nAng)
        val good = BooleanArray(nAng)
        try {
            repeat(2) {
                Imgproc.warpPolar(blur, pol, Size(W.toDouble(), nAng.toDouble()), Point(px, py), W.toDouble(), fl)
                pol.get(0, 0, pb)
                for (a in 0 until nAng) {
                    var bi = 0
                    var bv = Double.NEGATIVE_INFINITY
                    // borda em cada raio: diferença central, só na faixa rmin..rmax-1
                    for (j in (rmin - 1) until (rmax - 1)) {
                        val d = (pb[a * W + j + 2].toInt() and 0xFF) - (pb[a * W + j].toInt() and 0xFF)
                        if (d > bv) { bv = d.toDouble(); bi = j - (rmin - 1) }
                    }
                    idx[a] = bi + rmin
                    strength[a] = bv
                }
                val thr = max(1.0, 0.35 * median(strength))
                for (a in 0 until nAng) good[a] = strength[a] > thr
                if (glint != null) {
                    val gp = Mat()
                    val g255 = Mat()
                    Core.multiply(glint, Scalar(255.0), g255)
                    Imgproc.warpPolar(g255, gp, Size(W.toDouble(), nAng.toDouble()), Point(px, py), W.toDouble(), fl)
                    g255.release()
                    val gb = ByteArray(W * nAng)
                    gp.get(0, 0, gb)
                    gp.release()
                    for (a in 0 until nAng) {
                        if (!good[a]) continue
                        val lo = max(idx[a] - 3, 0); val hi = min(idx[a] + 4, W)
                        for (j in lo until hi) if (gb[a * W + j].toInt() != 0) { good[a] = false; break }
                    }
                }
                val nGood = good.count { it }
                if (nGood < nAng * 0.3) return null
                val rmed = median(DoubleArray(nGood).also { arr ->
                    var k = 0
                    for (a in 0 until nAng) if (good[a]) arr[k++] = idx[a].toDouble()
                })
                val tol = max(2.0, 0.2 * rmed)
                val pts = ArrayList<Point>()
                for (a in 0 until nAng) {
                    if (good[a] && abs(idx[a] - rmed) <= tol) {
                        val ang = a * 2 * PI / nAng
                        pts += Point(px + idx[a] * cos(ang), py + idx[a] * sin(ang))
                    }
                }
                inlCount = pts.size
                if (inlCount < 10) return null
                val mp = MatOfPoint2f(*pts.toTypedArray())
                val e = Imgproc.fitEllipse(mp)
                mp.release()
                val a1 = e.size.width; val a2 = e.size.height
                if (!a1.isFinite() || !a2.isFinite() || min(a1, a2) < 0.6 * max(a1, a2)) return null
                px = e.center.x; py = e.center.y
                ell = e
            }
        } finally {
            pol.release()
        }
        val e = ell ?: return null
        val rp = max(e.size.width, e.size.height) / 2
        if (rp < PUPIL_IRIS_RANGE.first * ir || rp > PUPIL_IRIS_RANGE.second * ir) return null
        if (hypot(px - center.first, py - center.second) > 0.5 * ir) return null
        val a = diskMean(blurG, px, py, 0.0, rp * 0.7)
        val b = diskMean(blurG, px, py, rp * 1.15, rp * 1.45)
        if (a == null || b == null || b.mean - a.mean < 4) return null
        // contraste em relação ao ruído da íris: vale em imagem escura e clara
        val noise = max(1.5, std(b.px))
        val conf = inlCount.toDouble() / nAng * min(1.0, (b.mean - a.mean) / (2.5 * noise))
        return Fit(px, py, rp, e, conf)
    }

    fun update(img: Img): PupilReading? {
        val g = img.toGray()
        val gMat = g.toMat()
        try {
            var iris = findIris(g, gMat)
            val p0 = prev
            if (iris == null && p0 != null && miss < 10) {
                val a = diskMean(g, p0.first, p0.second, 0.0, p0.third * 0.85)
                if (a != null && hasGlint(g, p0.first, p0.second, p0.third, a.mean)) iris = p0
            }
            if (iris == null) {
                miss += 1
                return null
            }
            // O Hough só LOCALIZA: o círculo inteiro é puxado para cima pelos
            // cílios e pela dobra da pálpebra. Centro e raio vêm do limbo medido
            // nos lados (3 e 9 h), a partir do centro da pupila e além da borda
            // dela; só essas medidas ensinam o raio da íris.
            val rRef = if (learned) rIris else iris.third
            var p = findPupil(g, gMat, Triple(iris.first, iris.second, rRef))
            var limb = if (p != null && p.conf >= PUPIL_MIN_CONF) limbusFit(gMat, p.px, p.py, rRef, 1.15 * p.rp + 2)
            else limbusFit(gMat, iris.first, iris.second, rRef)
            if (limb != null && learned && (limb.third < 0.88 * rRef || limb.third > 1.12 * rRef)) limb = null
            var ir: Double
            if (limb != null) {
                ir = if (learned) rIris else limb.third
                if (p == null || hypot(p.px - limb.first, p.py - limb.second) > 0.15 * ir)
                    p = findPupil(g, gMat, Triple(limb.first, limb.second, ir))   // a íris mudou de lugar: procura de novo
                iris = limb
            } else ir = rRef
            if (p == null || p.conf < PUPIL_MIN_CONF) {
                miss += 1
                return null
            }
            // pupila e íris são quase concêntricas; um centro da íris fora do lugar
            // (pálpebra, sobrancelha) faz a "pupila" virar a própria íris
            if (limb != null && hypot(p.px - iris.first, p.py - iris.second) > 0.3 * ir) {
                miss += 1
                return null
            }
            miss = 0
            prev = Triple(iris.first, iris.second, ir)
            if (limb != null) {
                irisR.addLast(limb.third)
                while (irisR.size > 150) irisR.removeFirst()
                ir = if (learned) rIris else limb.third
            }
            val ratio = p.rp / ir
            return PupilReading(p.px, p.py, p.rp, p.ell, Triple(iris.first, iris.second, ir), ratio,
                ratio * HVID_MM, p.conf)
        } finally {
            gMat.release()
        }
    }
}

private val ORANGE = Scalar(40.0, 160.0, 255.0)

/** Desenha íris (verde), pupila (laranja) e o diâmetro na Mat BGR `img`. */
fun drawPupil(img: Mat, rd: PupilReading?, label: Boolean = true): Mat {
    val h = img.rows(); val w = img.cols()
    val s = max(1, (min(h, w) / 240.0).roundToInt())
    if (rd != null) {
        val (ix, iy, ir) = rd.iris
        Imgproc.circle(img, Point(ix, iy), ir.toInt(), Scalar(90.0, 200.0, 90.0), s, Imgproc.LINE_AA)
        Imgproc.ellipse(img, rd.ellipse, ORANGE, s, Imgproc.LINE_AA)
        Imgproc.drawMarker(img, Point(rd.x, rd.y), ORANGE, Imgproc.MARKER_CROSS, 6 * s, s)
    }
    if (label) {
        val txt = if (rd != null) fmt("pupila %.1f mm  P/I %.2f", rd.mm, rd.ratio) else "pupila --"
        val fs = 0.42 * max(1.0, min(h, w) / 240.0)
        Imgproc.putText(img, txt, Point(6.0, h - 8.0), Imgproc.FONT_HERSHEY_SIMPLEX, fs, Scalar(0.0, 0.0, 0.0), 3 * s, Imgproc.LINE_AA)
        Imgproc.putText(img, txt, Point(6.0, h - 8.0), Imgproc.FONT_HERSHEY_SIMPLEX, fs,
            if (rd != null) ORANGE else Scalar(170.0, 170.0, 170.0), s, Imgproc.LINE_AA)
    }
    return img
}

/** Mede a pupila de uma câmera ao vivo numa thread própria. Pega sempre o
 *  quadro mais recente e pula os que chegam enquanto está ocupada (nunca
 *  atrasa a captura nem a gravação). `maxHz` limita o uso de CPU.
 *  `onReading(frame, leitura)` é chamado na thread do monitor. */
class PupilMonitor(val cam: Camera, private val maxHz: Double = 30.0,
                   private val onReading: ((Frame, PupilReading?) -> Unit)? = null) {
    @Volatile var latest: Pair<Frame, PupilReading?>? = null
    private val tracker = PupilTracker()   // um só: o olho tem o mesmo tamanho nos dois modos
    @Volatile private var slot: Frame? = null
    private val lock = Object()
    @Volatile private var running = true
    private val listener: (Frame) -> Unit = { fr ->
        slot = fr
        synchronized(lock) { lock.notifyAll() }
    }
    private val thread = Thread({ run() }, "pupila-${cam.eye}").apply { isDaemon = true }

    init {
        cam.listeners.add(listener)
        thread.start()
    }

    private fun run() {
        var lastN = -1
        var lastFr: Frame? = null
        while (running) {
            val fr = slot
            if (fr == null || fr === lastFr) {
                synchronized(lock) { lock.wait(250) }
                continue
            }
            lastFr = fr
            lastN = fr.n
            val t0 = monotonic()
            val rd = try {
                tracker.update(fr.img)
            } catch (ex: Exception) {
                Log.w("OculoDiag", "[pupila ${cam.eye}] $ex")
                null
            }
            latest = fr to rd
            onReading?.invoke(fr, rd)
            val wait = 1.0 / maxHz - (monotonic() - t0)
            if (wait > 0) Thread.sleep((wait * 1000).toLong())
        }
    }

    fun reading(maxAge: Double = 0.5): PupilReading? {
        val lt = latest ?: return null
        if (monotonic() - lt.first.t > maxAge) return null
        return lt.second
    }

    fun stop() {
        running = false
        cam.listeners.remove(listener)
        synchronized(lock) { lock.notifyAll() }
    }
}

fun openAvi(path: File): VideoCapture {
    var cap = VideoCapture(path.absolutePath, Videoio.CAP_OPENCV_MJPEG)
    if (!cap.isOpened) {
        cap.release()
        cap = VideoCapture(path.absolutePath)
    }
    return cap
}

/** Mede a pupila em todos os quadros de um vídeo: uma leitura (ou null) por quadro. */
fun analyzePupilVideo(path: File, total: Int = 0, progress: ((Double) -> Unit)? = null): List<PupilReading?> {
    val cap = openAvi(path)
    val tr = PupilTracker()
    val out = ArrayList<PupilReading?>()
    val m = Mat()
    while (cap.read(m) && !m.empty()) {
        out += tr.update(Img.of(m))
        if (progress != null && total > 0 && out.size % 50 == 0) progress(out.size.toDouble() / total)
    }
    m.release()
    cap.release()
    return out
}

// ════════════════════════════════════════════════════════════════════════
//  Avaliação da pupila (tela 4)
// ════════════════════════════════════════════════════════════════════════

// Limpeza da série de medidas (vale para os dois exames). Uma medida só é
// aceita se estiver perto da TENDÊNCIA dos vizinhos (±0,5 s; filtro de Hampel
// sobre uma reta robusta de Theil–Sen, para não cortar a contração rápida
// real): pupila não muda 4 mm num quadro, então um quadro em que a íris caiu
// na pálpebra (e a "pupila" virou a íris) é descartado mesmo em rajadas. A
// decisão sai com 0,5 s de atraso (precisa dos vizinhos dos dois lados).
const val HAMPEL_HALF_S = 0.5
const val HAMPEL_K = 3.0             // desvios (MAD) aceitos
const val HAMPEL_MIN_MM = 0.3        // tolerância mínima, mm
const val HAMPEL_MIN_N = 5           // amostras na janela para poder julgar
const val HAMPEL_MAX_SPREAD_MM = 0.8 // janela espalhada demais em volta da reta (1,4826·MAD): nada é confiável
const val PUPIL_MAX_SPEED = 8.0      // mm/s: inclinação máxima aceita para a reta (fisiológico: ~3–6 mm/s)
// "Ilhas": trechos curtos separados do resto por saltos impossíveis (ou falhas)
// e diferentes do entorno -- p. ex. meia piscada: a pupila "pula" de 4 para 2
// mm num quadro, fica 0,3 s e volta. A reta robusta aceitaria se forem maioria.
const val JUMP_GAP_S = 0.25          // falha maior que isso separa trechos
const val JUMP_MM = 0.4              // salto entre quadros vizinhos > 0,4 mm + 6 mm/s·Δt
const val JUMP_SPEED = 6.0
const val ISLAND_S = 0.45            // trecho mais curto que isso pode ser ilha
const val ISLAND_MM = 0.5            // ... se a mediana dele difere do entorno (±1 s) por mais que isso
const val SMOOTH_S = 0.25            // extremos: mediana dos válidos dos últimos 0,25 s
const val LIGHT_S = 0.3              // luz: média dos últimos 0,3 s
const val DPAR_LIMIAR_MM = 0.3       // diferença entre os lados que o laudo destaca
const val DPAR_MIN_LUZ = 8.0         // variação mínima de luz (pontos %) para considerar o lado estimulado
const val DPAR_DIF_LUZ = 15.0        // estímulo muito diferente entre os lados: avisa

/** Luz relativa no olho: brilho médio da imagem da câmera, 0–100 %. A câmera
 *  regula a exposição sozinha, então é uma medida RELATIVA (serve para saber
 *  qual olho está sob a lanterna e quando). */
fun frameLight(img: Img): Double {
    val m = img.toMat()
    val small = Mat()
    Imgproc.resize(m, small, Size(64.0, 48.0), 0.0, 0.0, Imgproc.INTER_AREA)
    m.release()
    val mean = Core.mean(small)
    small.release()
    return (mean.`val`[0] + mean.`val`[1] + mean.`val`[2]) / 3.0 / 2.55
}

class PupilSample(val t: Double, val mm: Double, val ratio: Double, val diamPx: Double, val irisPx: Double,
                  val conf: Double, val valid: Boolean, val luz: Double?)

class LightSample(val t: Double, val v: Double)

/** Um extremo com a foto. No DPAR: `luzes` = luz nos dois olhos no instante;
 *  `estimulo` = quanto aquele lado estava estimulado (pontos %). */
class Extreme(val mm: Double, val ratio: Double, val t: Double, val frame: Frame, val reading: PupilReading,
              val luz: Double? = null, val luzes: Map<String, Double>? = null, val estimulo: Double? = null)

class PupilSnapshot(
    val mode: String,
    val series: Map<String, List<PupilSample>>,
    val light: Map<String, List<LightSample>>,
    val extremes: Map<String, Map<String, Extreme?>>,
    val duracao: Double,
    val led: LedInfo? = null,          // só no modo LED (Led.kt)
)

val PUPIL_KINDS = mapOf(
    "luz" to listOf(
        Triple("max", "Maior pupila", "menos luz · midríase"),
        Triple("min", "Menor pupila", "mais luz · miose"),
    ),
    "dpar" to listOf(
        Triple("luz_OD", "Luz em OD", "lanterna no olho direito"),
        Triple("luz_OE", "Luz em OE", "lanterna no olho esquerdo"),
        Triple("escuro", "Menor luz", "penumbra"),
    ),
    "led" to emptyList(),     // modo LED: registros por etapa, não extremos
)
val KIND_FILES = mapOf("max" to "maior", "min" to "menor", "luz_OD" to "luz_em_OD", "luz_OE" to "luz_em_OE",
    "escuro" to "menor_luz")
val PUPIL_TITLES = mapOf("luz" to "Pupila · resposta à luz", "dpar" to "DPAR · defeito pupilar aferente relativo",
    "led" to "Pupila · estímulo LED padronizado")

fun otherEye(e: String) = EYES[1 - EYES.indexOf(e)]

/**
 * Estado de uma avaliação de pupila (modo "luz" ou "dpar"): série de medidas,
 * luz de cada câmera e, por olho, os extremos com a foto.
 *
 * Medidas com confiança baixa nem entram; as outras passam pelo filtro (acima)
 * e só as válidas formam os extremos, pela mediana dos últimos 0,25 s (a foto é
 * a do quadro mais perto dessa mediana).
 *
 * "luz":  maior e menor pupila.
 * "dpar": a pupila de CADA olho com a lanterna em OD, com a lanterna em OE (a
 *         menor pupila enquanto aquele lado está perto do máximo de estímulo)
 *         e com a menor luz no próprio olho (a maior pupila). Estímulo de um
 *         lado = quanto a luz daquela câmera subiu acima do próprio mínimo,
 *         menos o quanto a do outro olho subiu (luz da sala não conta).
 */
open class PupilExam(val mode: String = "luz") {
    companion object {
        const val MIN_CONF = 0.5
    }

    protected class Pend(val t: Double, val fr: Frame, val rd: PupilReading)

    val kinds = PUPIL_KINDS.getValue(mode).map { it.first }
    protected val lock = Object()
    protected val series = EYES.associateWith { ArrayList<PupilSample>() }
    protected val light = EYES.associateWith { ArrayList<LightSample>() }
    private val extremes = EYES.associateWith { kinds.associateWith<String, Extreme?> { null }.toMutableMap() }
    private val mmq = EYES.associateWith { ArrayDeque<Pair<Double, Double>>() }   // (t, mm) recentes
    protected val pending = EYES.associateWith { ArrayDeque<Pend>() }             // à espera dos vizinhos
    private val valid = EYES.associateWith { ArrayDeque<Pend>() }                 // válidos recentes
    private val lumRange = EYES.associateWith { doubleArrayOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY) }
    /** A luz vem das leituras da pupila (false: o modo LED a recebe de todos os quadros). */
    protected open val lightFromReadings = true
    val t0 = monotonic()
    @Volatile var tEnd: Double? = null
        private set
    @Volatile var changed = 0       // conta trocas de extremo (a tela redesenha)
        protected set

    val duration get() = (tEnd ?: monotonic()) - t0

    fun add(eye: String, fr: Frame, rd: PupilReading?) {
        if (tEnd != null) return
        val t = fr.t - t0
        val lum = if (lightFromReadings) frameLight(fr.img) else null
        synchronized(lock) {
            if (tEnd != null) return
            if (lum != null) light.getValue(eye) += LightSample(t, lum)
            if (rd != null && rd.conf >= MIN_CONF) {
                mmq.getValue(eye).addLast(t to rd.mm)
                pending.getValue(eye).addLast(Pend(t, fr, rd))
            }
            advance(eye, t, false)
        }
    }

    protected fun advance(eye: String, tNow: Double, final: Boolean) {
        val pend = pending.getValue(eye)
        val mq = mmq.getValue(eye)
        // no fim não há vizinhos depois: os últimos usam a última janela inteira
        val last = if (final && mq.isNotEmpty()) mq.last().first else null
        while (pend.isNotEmpty() && (final || pend.first().t <= tNow - HAMPEL_HALF_S)) judge(eye, pend.removeFirst(), last)
        while (mq.isNotEmpty() && mq.first().first < tNow - 2.5 * HAMPEL_HALF_S) mq.removeFirst()
    }

    private fun island(eye: String, t: Double, hi: Double): Boolean {
        val seq = mmq.getValue(eye).filter { it.first >= t - 1.0 && it.first <= hi }
        val k = seq.indexOfFirst { it.first == t }
        if (k < 0) return false
        fun brk(a: Pair<Double, Double>, b: Pair<Double, Double>) =
            b.first - a.first > JUMP_GAP_S || abs(b.second - a.second) > JUMP_MM + JUMP_SPEED * (b.first - a.first)
        var i0 = k; var i1 = k
        while (i0 > 0 && !brk(seq[i0 - 1], seq[i0])) i0--
        while (i1 < seq.size - 1 && !brk(seq[i1], seq[i1 + 1])) i1++
        val run = DoubleArray(i1 - i0 + 1) { seq[i0 + it].second }
        val ctx = (seq.subList(0, i0) + seq.subList(i1 + 1, seq.size)).map { it.second }.toDoubleArray()
        return seq[i1].first - seq[i0].first < ISLAND_S && ctx.size >= max(HAMPEL_MIN_N, run.size) &&
            abs(median(run) - median(ctx)) > ISLAND_MM
    }

    private fun lightAt(eye: String, t: Double): Double? {
        val l = light.getValue(eye)
        var sum = 0.0; var n = 0
        for (i in l.indices.reversed()) {
            val s = l[i]
            if (s.t > t) continue
            if (s.t < t - LIGHT_S) break
            sum += s.v; n++
        }
        return if (n > 0) sum / n else null
    }

    private fun judge(eye: String, s: Pend, last: Double?) {
        val t = s.t
        var lo = t - HAMPEL_HALF_S; var hi = t + HAMPEL_HALF_S
        if (last != null && hi > last) { lo = min(lo, last - 2 * HAMPEL_HALF_S); hi = last }
        val win = mmq.getValue(eye).filter { it.first in lo..hi }
        var ok = false
        if (win.size >= HAMPEL_MIN_N && !island(eye, t, hi)) {
            val tw = DoubleArray(win.size) { win[it].first - t }
            val w = DoubleArray(win.size) { win[it].second }
            // Theil–Sen: mediana das inclinações entre pares (robusta a rajadas)
            val slopes = ArrayList<Double>()
            for (i in tw.indices) for (j in i + 1 until tw.size) {
                val dt = tw[j] - tw[i]
                if (dt > 0.05) slopes += (w[j] - w[i]) / dt
            }
            val slope = (if (slopes.isNotEmpty()) median(slopes.toDoubleArray()) else 0.0)
                .coerceIn(-PUPIL_MAX_SPEED, PUPIL_MAX_SPEED)
            val res = DoubleArray(w.size) { w[it] - slope * tw[it] }
            val med = median(res)
            val mad = 1.4826 * median(DoubleArray(res.size) { abs(res[it] - med) })
            ok = mad <= HAMPEL_MAX_SPREAD_MM && abs(s.rd.mm - med) <= max(HAMPEL_MIN_MM, HAMPEL_K * mad)
        }
        val lum = lightAt(eye, t)
        series.getValue(eye) += PupilSample(t, s.rd.mm, s.rd.ratio, 2 * s.rd.r, 2 * s.rd.iris.third, s.rd.conf, ok, lum)
        if (ok) onValid(eye, s, lum)
    }

    /** Medida aceita pelo filtro (chamado com o lock). */
    protected open fun onValid(eye: String, s: Pend, lum: Double?) {
        val t = s.t
        val v = valid.getValue(eye)
        v.addLast(s)
        while (v.isNotEmpty() && v.first().t < t - SMOOTH_S) v.removeFirst()
        if (v.size < 3) return
        val med = median(v.map { it.rd.mm }.toDoubleArray())
        val near = v.minBy { abs(it.rd.mm - med) }
        update(eye, med, near, lum)
    }

    private fun update(eye: String, mm: Double, near: Pend, lum: Double?) {
        val ex = extremes.getValue(eye)
        val want = HashMap<String, Boolean>()
        val scores = HashMap<String, Double>()
        var lums: Map<String, Double>? = null
        if (mode == "luz") {
            for ((k, cur) in ex) want[k] = cur == null || (if (k == "max") mm > cur.mm else mm < cur.mm)
        } else {
            val l = EYES.associateWith { lightAt(it, near.t) }
            if (l.values.any { it == null }) return
            lums = l.mapValues { it.value!! }
            for (x in EYES) {
                val lr = lumRange.getValue(x)
                lr[0] = min(lr[0], lums.getValue(x)); lr[1] = max(lr[1], lums.getValue(x))
            }
            val exc = EYES.associateWith { lums.getValue(it) - lumRange.getValue(it)[0] }
            val tol = EYES.associateWith { max(3.0, 0.1 * (lumRange.getValue(it)[1] - lumRange.getValue(it)[0])) }
            for (x in EYES) {
                val sc = exc.getValue(x) - exc.getValue(otherEye(x))
                val k = "luz_$x"
                val cur = ex[k]
                scores[k] = sc
                // mais estímulo daquele lado que o recorde, ou parecido e pupila menor
                val ce = cur?.estimulo
                want[k] = cur == null || ce == null || sc > ce + tol.getValue(x) ||
                    (sc >= ce - tol.getValue(x) && mm < cur.mm)
            }
            val d = ex["escuro"]
            val own = lums.getValue(eye)
            // menos luz no próprio olho que o recorde, ou parecida e pupila maior
            val dl = d?.luz
            want["escuro"] = d == null || dl == null || own < dl - tol.getValue(eye) ||
                (own <= dl + tol.getValue(eye) && mm > d.mm)
        }
        for ((k, yes) in want) {
            if (!yes) continue
            val f = near.fr
            // sem o quadro inteiro: só a imagem recortada interessa
            ex[k] = Extreme(mm, mm / HVID_MM, near.t, Frame(f.img, f.t, f.tDrv, f.n), near.rd,
                lums?.get(eye) ?: lum, lums, scores[k])
            changed += 1
        }
    }

    open fun finish() {
        synchronized(lock) {
            tEnd = monotonic()
            for (e in EYES) advance(e, Double.POSITIVE_INFINITY, true)
            changed += 1
        }
    }

    open fun snapshot(): PupilSnapshot = synchronized(lock) {
        PupilSnapshot(mode, series.mapValues { it.value.toList() }, light.mapValues { it.value.toList() },
            extremes.mapValues { it.value.toMap() }, duration)
    }
}

class EyeSum(val diretaPct: Double?, val consensualPct: Double?, val luzMin: Double?, val luzMax: Double?)

class DparSummary(
    val olhos: Map<String, EyeSum>,
    val avisos: List<String>,
    val difPorOlho: Map<String, Double>,
    val diferencaMm: Double?,
    val lado: String?,
    val texto: String,
)

/** Comparação entre os lados no DPAR (teste da lanterna alternada). Com a
 *  lanterna num olho com DPAR as DUAS pupilas ficam maiores do que com a
 *  lanterna no outro olho. Para cada pupila: (com luz em OD) − (com luz em OE);
 *  a média dos dois olhos > 0 aponta OD, < 0 aponta OE. Cada pupila é
 *  comparada com ela mesma, o que cancela anisocoria. */
fun dparSummary(snap: PupilSnapshot): DparSummary {
    val ex = snap.extremes
    val avisos = ArrayList<String>()
    val olhos = LinkedHashMap<String, EyeSum>()
    for (e in EYES) {
        val vals = snap.light[e].orEmpty().map { it.v }
        val lo = vals.minOrNull(); val hi = vals.maxOrNull()
        val esc = ex[e]?.get("escuro"); val dire = ex[e]?.get("luz_$e"); val cons = ex[e]?.get("luz_${otherEye(e)}")
        fun pct(r: Extreme?) = if (r != null && esc != null && esc.mm > 0) 100 * (esc.mm - r.mm) / esc.mm else null
        olhos[e] = EyeSum(pct(dire), pct(cons), lo, hi)
        if (lo != null && hi != null && hi - lo < DPAR_MIN_LUZ)
            avisos += fmt("Pouca variação de luz em %s (%.0f pontos): a lanterna atingiu esse olho? A sala estava " +
                "em penumbra?", e, hi - lo)
    }
    // um lado só conta como estimulado se a luz dele subiu bem mais que a do outro
    val stim = EYES.associateWith { x -> EYES.mapNotNull { e -> ex[e]?.get("luz_$x")?.estimulo }.maxOrNull() }
    for (x in EYES) {
        val s = stim[x]
        if (s == null || s < DPAR_MIN_LUZ)
            avisos += "Lanterna em $x não detectada (a luz de $x quase não subiu acima da do outro olho)."
    }
    val dif = LinkedHashMap<String, Double>()
    if (EYES.all { (stim[it] ?: -1.0) >= DPAR_MIN_LUZ }) {
        for (e in EYES) {
            val a = ex[e]?.get("luz_OD"); val b = ex[e]?.get("luz_OE")
            if (a != null && b != null) dif[e] = a.mm - b.mm
        }
        val sOD = stim.getValue("OD")!!; val sOE = stim.getValue("OE")!!
        if (abs(sOD - sOE) > DPAR_DIF_LUZ)
            avisos += fmt("O estímulo foi diferente nos dois lados (OD +%.0f, OE +%.0f pontos): mantenha a mesma " +
                "distância e o mesmo ângulo.", sOD, sOE)
    }
    val diff = if (dif.isNotEmpty()) dif.values.average() else null
    var lado: String? = null
    val texto = when {
        diff == null -> "Sem medidas suficientes com a lanterna em cada olho."
        abs(diff) >= DPAR_LIMIAR_MM -> {
            val L = if (diff > 0) "OD" else "OE"
            lado = L
            fmt("Pupilas %.1f mm maiores com a luz em %s: resposta mais fraca ao estimular %s — compatível com " +
                "DPAR em %s.", abs(diff), L, L, L)
        }
        else -> fmt("Diferença de %.1f mm entre luz em OD e em OE (abaixo de %s mm): sem assimetria relevante.",
            abs(diff), DPAR_LIMIAR_MM.toString())
    }
    return DparSummary(olhos, avisos, dif, diff, lado, texto)
}
