package br.oculodiag

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * Imagem BGR de 8 bits (como o ndarray do Python), guardada no heap Java.
 * Os quadros ficam como ByteArray -- e não como Mat -- para a memória ser
 * contada pelo coletor de lixo; as Mat do OpenCV são criadas só durante o
 * processamento e liberadas na hora. Uma Img nunca é alterada depois de
 * criada (quem desenha por cima trabalha numa Mat nova).
 */
class Img(val w: Int, val h: Int, val data: ByteArray) {
    val bytes get() = data.size

    fun toMat(): Mat {
        val m = Mat(h, w, CvType.CV_8UC3)
        m.put(0, 0, data)
        return m
    }

    fun toGray(): Gray {
        val m = toMat()
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        m.release()
        return Gray.of(g).also { g.release() }
    }

    fun toBitmap(reuse: Bitmap? = null): Bitmap = matToBitmap(toMat(), reuse, release = true)

    companion object {
        /** Copia uma Mat (BGR, ou cinza/BGRA, convertida) para uma Img. Não libera `m`. */
        fun of(m: Mat): Img {
            var src = m
            var tmp: Mat? = null
            when (m.channels()) {
                1 -> { tmp = Mat(); Imgproc.cvtColor(m, tmp, Imgproc.COLOR_GRAY2BGR); src = tmp }
                4 -> { tmp = Mat(); Imgproc.cvtColor(m, tmp, Imgproc.COLOR_BGRA2BGR); src = tmp }
            }
            if (!src.isContinuous) {
                val c = src.clone()
                tmp?.release()
                tmp = c
                src = c
            }
            val b = ByteArray((src.total() * 3).toInt())
            src.get(0, 0, b)
            val img = Img(src.cols(), src.rows(), b)
            tmp?.release()
            return img
        }
    }
}

/** Mat BGR -> Bitmap ARGB (reaproveita `reuse` se tiver o mesmo tamanho). */
fun matToBitmap(bgr: Mat, reuse: Bitmap? = null, release: Boolean = false): Bitmap {
    val rgba = Mat()
    Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)
    val bmp = if (reuse != null && reuse.width == bgr.cols() && reuse.height == bgr.rows() && reuse.isMutable) reuse
    else Bitmap.createBitmap(bgr.cols(), bgr.rows(), Bitmap.Config.ARGB_8888)
    Utils.matToBitmap(rgba, bmp)
    rgba.release()
    if (release) bgr.release()
    return bmp
}

/** Imagem em tons de cinza (uint8) para as contas do rastreador de pupila. */
class Gray(val w: Int, val h: Int, val d: ByteArray) {
    operator fun get(x: Int, y: Int): Int = d[y * w + x].toInt() and 0xFF

    fun toMat(): Mat {
        val m = Mat(h, w, CvType.CV_8UC1)
        m.put(0, 0, d)
        return m
    }

    companion object {
        fun of(m: Mat): Gray {
            val src = if (m.isContinuous) m else m.clone()
            val b = ByteArray((src.total()).toInt())
            src.get(0, 0, b)
            val g = Gray(src.cols(), src.rows(), b)
            if (src !== m) src.release()
            return g
        }
    }
}
