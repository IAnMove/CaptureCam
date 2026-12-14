package com.capturecam.recorder

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

enum class Phase { IDLE, COUNTDOWN, RECORDING, PAUSED }

/**
 * Estado de la grabación compartido entre el servicio y la interfaz.
 * Todo vive en el mismo proceso, así que basta un objeto con un único oyente.
 * Solo se modifica desde el hilo principal.
 */
object RecorderState {
    var phase = Phase.IDLE
        private set
    var countdownLeft = 0
        private set

    /** Lo registra la actividad principal mientras es visible. */
    var listener: (() -> Unit)? = null

    /** Otros oyentes (la burbuja de control), además de [listener]. */
    private val observers = LinkedHashSet<() -> Unit>()

    fun addObserver(observer: () -> Unit) {
        observers += observer
    }

    fun removeObserver(observer: () -> Unit) {
        observers -= observer
    }

    /** La última grabación terminada; las listas la enseñan aunque MediaStore aún no la devuelva. */
    @Volatile var lastSaved: Uri? = null

    /** Se está cerrando el MP4 de la grabación anterior (en otro hilo): aún no se puede empezar otra. */
    var saving = false
        private set

    /** Está abierto el diálogo de permisos y consentimiento de captura. */
    var capturing = false
        private set

    /** El usuario ha pedido ver la burbuja de control aunque esté puesto ocultarla al grabar. */
    var bubbleRevealed = false
        private set

    /** La grabación en marcha puede usar la cámara (la burbuja de la cara se puede encender y apagar). */
    var faceCamAvailable = false
        private set

    /** La burbuja de la cara se ve ahora mismo. */
    var faceCamOn = false
        private set

    fun saving(value: Boolean) {
        saving = value
        changed()
    }

    fun capturing(value: Boolean) {
        capturing = value
        changed()
    }

    fun revealBubble() {
        bubbleRevealed = true
        changed()
    }

    fun faceCam(available: Boolean, on: Boolean) {
        faceCamAvailable = available
        faceCamOn = on
        changed()
    }

    /** Avisa a la interfaz de un cambio externo en ajustes (p. ej. cerrar el botón flotante desde el propio botón). */
    fun notifyChanged() = changed()

    private var accumulatedMs = 0L
    private var segmentStart = 0L
    private val main = Handler(Looper.getMainLooper())

    fun elapsedMs(): Long =
        accumulatedMs + if (phase == Phase.RECORDING) SystemClock.elapsedRealtime() - segmentStart else 0L

    fun countdown(secondsLeft: Int) {
        phase = Phase.COUNTDOWN
        countdownLeft = secondsLeft
        changed()
    }

    fun recording() {
        accumulatedMs = 0L
        segmentStart = SystemClock.elapsedRealtime()
        phase = Phase.RECORDING
        changed()
    }

    fun paused() {
        accumulatedMs = elapsedMs()
        phase = Phase.PAUSED
        changed()
    }

    fun resumed() {
        segmentStart = SystemClock.elapsedRealtime()
        phase = Phase.RECORDING
        changed()
    }

    fun idle() {
        phase = Phase.IDLE
        accumulatedMs = 0L
        countdownLeft = 0
        capturing = false
        bubbleRevealed = false
        faceCamAvailable = false
        faceCamOn = false
        changed()
    }

    private fun changed() {
        main.post {
            listener?.invoke()
            observers.toList().forEach { it() }
        }
    }
}
