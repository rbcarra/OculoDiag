package br.oculodiag

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import org.opencv.videoio.Videoio
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Codificador MP4 (H.264) com o MediaCodec do próprio aparelho — o OpenCV
 * do Android só grava AVI/MJPEG. Recebe quadros BGR (Mat) e grava com
 * carimbo de tempo exato de `fps`, então o vídeo toca na velocidade pedida
 * mesmo com FPS "quebrado" (ex. 122,7).
 */
class H264Encoder(out: File, srcW: Int, srcH: Int, private val fps: Double) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MIME)
    private val vc = codec.codecInfo.getCapabilitiesForType(MIME).videoCapabilities
    // H.264 exige dimensões pares; alguns codificadores pedem múltiplos maiores
    val w = alignUp(srcW, max(2, vc.widthAlignment))
    val h = alignUp(srcH, max(2, vc.heightAlignment))
    private lateinit var muxer: MediaMuxer
    private var track = -1
    private var muxing = false
    private var n = 0L
    private val info = MediaCodec.BufferInfo()
    private val padded = Mat()
    private val yuv = Mat()
    private val bytes = ByteArray(w * h * 3 / 2)
    private var released = false

    companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val WAIT_US = 10_000L
        private const val MAX_WAITS = 1000          // ~10 s sem resposta do codificador = erro
        private fun alignUp(v: Int, a: Int) = (v + a - 1) / a * a
    }

    init {
        try {
            if (!vc.isSizeSupported(w, h)) throw IllegalArgumentException("codificador não aceita ${w}×$h")
            // a taxa no formato só orienta o controle de bitrate; quem manda é o carimbo de tempo
            val rate = min(max(1, fps.roundToInt()), max(1, vc.getSupportedFrameRatesFor(w, h).upper.toInt()))
            val bitrate = vc.bitrateRange.clamp((w.toLong() * h * max(1, fps.roundToInt()) * 0.2)
                .toLong().coerceIn(1_000_000L, 40_000_000L).toInt())
            val fmt = MediaFormat.createVideoFormat(MIME, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, rate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (ex: Exception) {
            codec.release()
            padded.release()
            yuv.release()
            throw ex
        }
    }

    private fun pts(k: Long) = (k * 1_000_000.0 / fps).roundToLong()

    private fun inputIndex(): Int {
        repeat(MAX_WAITS) {
            val i = codec.dequeueInputBuffer(WAIT_US)
            if (i >= 0) return i
            drain(false)
        }
        throw IllegalStateException("codificador de vídeo não responde")
    }

    fun write(bgr: Mat) {
        val src = if (bgr.cols() != w || bgr.rows() != h) {
            Core.copyMakeBorder(bgr, padded, 0, max(0, h - bgr.rows()), 0, max(0, w - bgr.cols()),
                Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0))
            if (padded.cols() != w || padded.rows() != h) return     // quadro de tamanho diferente: ignora
            padded
        } else bgr
        Imgproc.cvtColor(src, yuv, Imgproc.COLOR_BGR2YUV_I420)      // Y (w×h), U, V (w/2×h/2) em sequência
        yuv.get(0, 0, bytes)
        val idx = inputIndex()
        val img = codec.getInputImage(idx) ?: throw IllegalStateException("codificador sem entrada YUV")
        copyPlane(0, w, h, img.planes[0])
        copyPlane(w * h, w / 2, h / 2, img.planes[1])
        copyPlane(w * h + w * h / 4, w / 2, h / 2, img.planes[2])
        codec.queueInputBuffer(idx, 0, bytes.size, pts(n), 0)
        n += 1
        drain(false)
    }

    /** Copia um plano I420 para o plano do codificador (respeita rowStride e
     *  pixelStride: serve para planar e semi-planar). */
    private fun copyPlane(off: Int, pw: Int, ph: Int, p: Image.Plane) {
        val buf = p.buffer
        val rs = p.rowStride
        val ps = p.pixelStride
        for (r in 0 until ph) {
            val o = off + r * pw
            if (ps == 1) {
                buf.position(r * rs)
                buf.put(bytes, o, pw)
            } else {
                val base = r * rs
                for (c in 0 until pw) buf.put(base + c * ps, bytes[o + c])
            }
        }
    }

    private fun drain(end: Boolean) {
        var waits = 0
        while (true) {
            val i = codec.dequeueOutputBuffer(info, if (end) WAIT_US else 0)
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!end) return
                    if (++waits > MAX_WAITS) throw IllegalStateException("codificador de vídeo não terminou")
                }
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxing = true
                }
                i >= 0 -> {
                    val b = codec.getOutputBuffer(i)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (b != null && info.size > 0 && muxing) {
                        b.position(info.offset)
                        b.limit(info.offset + info.size)
                        muxer.writeSampleData(track, b, info)
                    }
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** Fecha o arquivo. Exceção se não saiu nenhum quadro. */
    fun finish() {
        val idx = inputIndex()
        codec.queueInputBuffer(idx, 0, 0, pts(n), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(true)
        released = true
        try {
            codec.stop()
        } finally {
            codec.release()
            padded.release()
            yuv.release()
            try {
                if (muxing) muxer.stop()
            } finally {
                muxer.release()
            }
        }
        if (!muxing) throw IllegalStateException("nenhum quadro codificado")
    }

    /** Libera tudo sem garantir um arquivo válido (em caso de erro). */
    fun abort() {
        if (released) return
        released = true
        try { codec.stop() } catch (_: Exception) {}
        codec.release()
        try { if (muxing) muxer.stop() } catch (_: Exception) {}
        muxer.release()
        padded.release()
        yuv.release()
    }
}

/** Converte o AVI (MJPEG) em MP4 H.264 tocando a `fps`. false se falhar (o
 *  AVI fica intacto e o MP4 incompleto é apagado). */
fun aviToMp4(src: File, dst: File, fps: Double, progress: ((Double) -> Unit)? = null): Boolean {
    val cap = openAvi(src)
    val total = max(1, cap.get(Videoio.CAP_PROP_FRAME_COUNT).toInt())
    val m = Mat()
    var enc: H264Encoder? = null
    try {
        if (!cap.read(m) || m.empty()) return false
        dst.delete()
        val e = H264Encoder(dst, m.cols(), m.rows(), fps)
        enc = e
        var n = 0
        do {
            e.write(m)
            n += 1
            if (progress != null && n % 50 == 0) progress(min(1.0, n.toDouble() / total))
        } while (cap.read(m) && !m.empty())
        enc = null
        e.finish()
        return dst.length() > 0
    } catch (ex: Exception) {
        Log.w("OculoDiag", "MP4 ${src.name}: $ex")
        enc?.abort()
        dst.delete()
        return false
    } finally {
        cap.release()
        m.release()
    }
}
