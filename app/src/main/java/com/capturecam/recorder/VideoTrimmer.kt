package com.capturecam.recorder

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Copia un tramo de un MP4 sin recodificar: MediaExtractor -> MediaMuxer, muestra a muestra, como el audio
 * de [VideoCompressor]. Es rápido y no pierde calidad, pero el vídeo solo se puede empezar en un fotograma
 * clave: la copia empieza en el último antes de [startUs] (hasta 1 s antes en las grabaciones, 2 s en las
 * copias comprimidas). El final se corta en el último fotograma que no pasa de [endUs].
 *
 * Bloquea el hilo que lo llama. Devuelve el tramo real (inicio y última muestra, en microsegundos del
 * original) que ha quedado escrito en la copia.
 */
class VideoTrimmer(
    private val context: Context,
    private val source: Uri,
    private val startUs: Long,
    private val endUs: Long,
    private val output: FileDescriptor,
    private val onProgress: (Int) -> Unit,
) {
    /** Tramo real copiado del archivo original (en microsegundos). */
    class Span(val startUs: Long, val lastUs: Long) {
        val durationMs: Long get() = ((lastUs - startUs).coerceAtLeast(0L)) / 1000
    }

    private val videoEx = MediaExtractor()
    private val audioEx = MediaExtractor()
    private val info = MediaCodec.BufferInfo()
    private var lastPercent = -1

    fun run(): Span {
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            videoEx.setDataSource(context, source, null)
            val vIndex = findTrack(videoEx, "video/")
            if (vIndex < 0) error("El archivo no tiene vídeo")
            videoEx.selectTrack(vIndex)
            val vFormat = videoEx.getTrackFormat(vIndex)

            audioEx.setDataSource(context, source, null)
            val aIndex = findTrack(audioEx, "audio/")
            val aFormat = if (aIndex >= 0) {
                audioEx.selectTrack(aIndex)
                audioEx.getTrackFormat(aIndex)
            } else null

            // El inicio real es el fotograma clave anterior (o igual) al pedido.
            videoEx.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val baseUs = videoEx.sampleTime
            if (baseUs < 0 || baseUs >= endUs) error("No hay vídeo en el tramo elegido")
            // El audio empieza a la vez que el vídeo: se salta lo que quede antes.
            if (aFormat != null) {
                audioEx.seekTo(baseUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (audioEx.sampleTime in 0 until baseUs && audioEx.advance()) {
                    // avanza hasta alcanzar baseUs
                }
            }
            // MediaMuxer.stop() falla si se añade una pista y luego queda con 0 muestras en [baseUs, endUs].
            val hasAudioInWindow = aFormat != null && audioEx.sampleTime in baseUs..endUs

            val buffer = ByteBuffer.allocate(bufferSize(vFormat, aFormat))
            val m = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val videoTrack = m.addTrack(vFormat)
            val audioTrack = if (hasAudioInWindow) m.addTrack(aFormat!!) else -1
            if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val rotation = vFormat.getInteger(MediaFormat.KEY_ROTATION)
                if (rotation != 0) m.setOrientationHint(rotation)
            }
            m.start()
            muxerStarted = true

            var videoSamples = 0
            var lastWrittenUs = baseUs
            while (true) {
                val vt = videoEx.sampleTime.takeIf { it in 0..endUs } ?: -1L
                val at = if (audioTrack >= 0) audioEx.sampleTime.takeIf { it in 0..endUs } ?: -1L else -1L
                if (vt < 0 && at < 0) break
                // Siempre la muestra más temprana de las dos pistas, para que el archivo quede intercalado.
                val useVideo = vt >= 0 && (at < 0 || vt <= at)
                val ex = if (useVideo) videoEx else audioEx
                val t = if (useVideo) vt else at
                buffer.clear()
                val n = ex.readSampleData(buffer, 0)
                if (n < 0) {
                    // Sin más datos en esta pista aunque sampleTime dijera otra cosa: se da por terminada.
                    if (useVideo) break else { ex.unselectTrack(aIndex); continue }
                }
                val key = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(0, n, Rules.rebase(t, baseUs), if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(if (useVideo) videoTrack else audioTrack, buffer, info)
                if (t > lastWrittenUs) lastWrittenUs = t
                ex.advance()
                if (useVideo) {
                    videoSamples++
                    report(t - baseUs, endUs - baseUs)
                }
            }
            if (videoSamples == 0) error("No se copió ningún fotograma")
            m.stop()
            muxerStarted = false
            return Span(baseUs, lastWrittenUs)
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoEx.release() }
            runCatching { audioEx.release() }
        }
    }

    private fun report(doneUs: Long, totalUs: Long) {
        val percent = Rules.percent(doneUs, totalUs)
        if (percent != lastPercent) {
            lastPercent = percent
            onProgress(percent)
        }
    }

    /** Cabe la muestra más grande: la que diga el archivo o, si no lo dice, un fotograma sin comprimir. */
    private fun bufferSize(vFormat: MediaFormat, aFormat: MediaFormat?): Int {
        fun declared(f: MediaFormat?) =
            if (f != null && f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        val w = if (vFormat.containsKey(MediaFormat.KEY_WIDTH)) vFormat.getInteger(MediaFormat.KEY_WIDTH) else 1920
        val h = if (vFormat.containsKey(MediaFormat.KEY_HEIGHT)) vFormat.getInteger(MediaFormat.KEY_HEIGHT) else 1080
        val raw = w.toLong() * h * 3 / 2
        return maxOf(declared(vFormat).toLong(), declared(aFormat).toLong(), raw, MIN_BUFFER_BYTES)
            .coerceAtMost(MAX_BUFFER_BYTES).toInt()
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private companion object {
        const val MIN_BUFFER_BYTES = 1L shl 20
        const val MAX_BUFFER_BYTES = 64L shl 20
    }
}
