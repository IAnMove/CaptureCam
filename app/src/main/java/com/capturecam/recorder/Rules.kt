package com.capturecam.recorder

import java.util.Locale
import kotlin.math.min

/** Reglas sin Android (se prueban en la JVM con app/src/test). */
object Rules {
    /** Grabaciones guardadas tras las que se sugiere, una sola vez, valorar la app. */
    const val RATE_AFTER_SAVED = 3

    fun shouldShowRateHint(savedCount: Int, alreadyShown: Boolean): Boolean =
        !alreadyShown && savedCount >= RATE_AFTER_SAVED

    /** Minutos de cada opción de «Parar después de»; 0 = sin límite. Mismo orden que max_duration_labels. */
    val MAX_MINUTES = intArrayOf(0, 1, 5, 10, 30, 60)

    fun maxDurationMs(index: Int): Long = MAX_MINUTES.getOrElse(index) { 0 } * 60_000L

    /** Lo mínimo que puede durar un recorte. */
    const val MIN_TRIM_MS = 1_000

    /** El inicio que mueve el usuario no puede pasar del fin menos [MIN_TRIM_MS]. */
    fun clampTrimStart(start: Int, end: Int): Int =
        start.coerceIn(0, (end - MIN_TRIM_MS).coerceAtLeast(0))

    /** El fin que mueve el usuario no puede quedar antes del inicio más [MIN_TRIM_MS] ni pasar de la duración. */
    fun clampTrimEnd(start: Int, end: Int, duration: Int): Int =
        end.coerceIn(min(start + MIN_TRIM_MS, duration), duration.coerceAtLeast(0))

    /** Solo tiene sentido guardar una copia si se quita algo del principio o del final. */
    fun trimChangesSomething(start: Int, end: Int, duration: Int): Boolean =
        duration > 0 && end > start && (start > 0 || end < duration)

    /** Tiempo de una muestra en la copia recortada: todo se desplaza para que empiece en 0. */
    fun rebase(sampleUs: Long, baseUs: Long): Long = (sampleUs - baseUs).coerceAtLeast(0L)

    /** Avance de una copia, de 0 a 99 (el 100 lo pone quien termina). */
    fun percent(doneUs: Long, totalUs: Long): Int =
        if (totalUs <= 0) 0 else (doneUs * 100 / totalUs).toInt().coerceIn(0, 99)

    /** Valida si la duración real [outMs] del MP4 recortado encaja con el tramo copiado [spanMs]. */
    fun trimDurationValid(outMs: Long, spanMs: Long): Boolean {
        if (outMs <= 0 || spanMs < 0) return false
        val toleranceMs = kotlin.math.max(1_500L, spanMs / 20)
        return kotlin.math.abs(outMs - spanMs) <= toleranceMs
    }

    /** «CaptureCam_20261219_101500_frame_01m05s.png» para el fotograma en [positionMs] de esa grabación. */
    fun frameName(recordingName: String, positionMs: Long): String {
        val base = recordingName.substringBeforeLast('.').ifBlank { "CaptureCam" }
        val s = positionMs.coerceAtLeast(0) / 1000
        val time = if (s >= 3600) {
            String.format(Locale.US, "%dh%02dm%02ds", s / 3600, s % 3600 / 60, s % 60)
        } else {
            String.format(Locale.US, "%02dm%02ds", s / 60, s % 60)
        }
        return "${base}_frame_$time.png"
    }
}
