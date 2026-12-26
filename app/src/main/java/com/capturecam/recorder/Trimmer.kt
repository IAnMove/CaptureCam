package com.capturecam.recorder

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Guarda una copia recortada (sin el principio o el final) junto a la grabación, como «Comprimir». El
 * original no se toca. Va en su propio hilo y suele tardar unos segundos porque no recodifica.
 * Solo un recorte a la vez; el estado se lee y se escribe desde el hilo principal.
 */
object Trimmer {
    /** Copia guardada: su URI, su duración en ms y su tamaño en bytes. */
    class Result(val uri: Uri, val durationMs: Long, val sizeBytes: Long)

    var running = false
        private set

    private val main = Handler(Looper.getMainLooper())

    /**
     * Empieza a recortar [rec] entre [startMs] y [endMs]. [onProgress] (0-99) y [onDone] (null si falló)
     * llegan en el hilo principal.
     */
    fun start(
        context: Context, rec: Recording, startMs: Long, endMs: Long,
        onProgress: (Int) -> Unit, onDone: (Result?) -> Unit,
    ) {
        if (running) return
        running = true
        val app = context.applicationContext
        KeepAliveJob.hold(app)
        Thread({
            val result = try {
                work(app, rec, startMs, endMs) { percent -> main.post { onProgress(percent) } }
            } catch (e: Throwable) {
                Log.e(TAG, "El recorte falló", e)
                null
            }
            main.post {
                running = false
                KeepAliveJob.release(app)
                onDone(result)
            }
        }, "cc-trim").start()
    }

    private fun work(app: Context, rec: Recording, startMs: Long, endMs: Long, onProgress: (Int) -> Unit): Result? {
        val resolver = app.contentResolver
        val outUri = Compressor.newCopy(app, rec, "_trimmed") ?: return null
        var pfd: ParcelFileDescriptor? = null
        var kept = false
        try {
            pfd = resolver.openFileDescriptor(outUri, "rw") ?: return null
            val span = VideoTrimmer(app, rec.uri, startMs * 1000, endMs * 1000, pfd.fileDescriptor, onProgress).run()
            val outBytes = pfd.statSize
            val outMs = Compressor.durationOf(pfd)
            pfd.close()
            pfd = null
            // Se compara con el tramo realmente escrito (en pantalla quieta sin audio el último fotograma
            // puede quedar varios segundos antes de endMs y seguir siendo una copia válida).
            val expectedMs = span.durationMs
            if (outBytes <= 0 || !Rules.trimDurationValid(outMs, expectedMs)) {
                Log.e(TAG, "La copia recortada dura $outMs ms (tramo escrito $expectedMs ms) y ocupa $outBytes bytes: se descarta")
                return null
            }
            if (!Compressor.publishCopy(app, outUri)) return null
            kept = true
            return Result(outUri, outMs, outBytes)
        } finally {
            runCatching { pfd?.close() }
            if (!kept) runCatching { resolver.delete(outUri, null, null) }
        }
    }

    private const val TAG = "CaptureCam"
}
