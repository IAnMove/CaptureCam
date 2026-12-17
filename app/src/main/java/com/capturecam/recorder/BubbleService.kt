package com.capturecam.recorder

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Mantiene el botón flotante de control mientras está activado en los ajustes.
 *
 * Es un servicio normal (sin notificación): la ventana flotante visible ya hace que Android trate a la app
 * como perceptible y no la pare. Mientras se graba, el que mantiene viva la app es [RecorderService].
 *
 * Android no deja excluir una ventana flotante de la grabación de pantalla (FLAG_SECURE la pintaría
 * en negro), así que si el usuario quiere que no salga en el vídeo se quita mientras se graba y se
 * recupera desde la notificación de la grabación.
 */
class BubbleService : Service() {

    private lateinit var settings: Settings
    private var bubble: ControlBubble? = null
    private val observer: () -> Unit = { refresh() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        RecorderState.addObserver(observer)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        refresh()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        RecorderState.removeObserver(observer)
        bubble?.remove()
        bubble = null
        super.onDestroy()
    }

    private fun refresh() {
        if (!settings.controlBubble || !android.provider.Settings.canDrawOverlays(this)) {
            bubble?.remove()
            bubble = null
            stopSelf()
            return
        }
        val recordingOrAsking = RecorderState.capturing || RecorderState.phase != Phase.IDLE
        if (settings.hideBubble && recordingOrAsking && !RecorderState.bubbleRevealed) {
            bubble?.remove()
            bubble = null
            return
        }
        val b = bubble ?: ControlBubble(this, settings).also { bubble = it }
        if (!b.show()) {
            bubble = null
            return
        }
        b.update()
    }

    companion object {
        /** Arranca el servicio (o le pide que se ponga al día). No falla si Android no lo deja ahora. */
        fun refresh(context: Context) {
            try {
                context.startService(Intent(context, BubbleService::class.java))
            } catch (e: Exception) {
                Log.w("CaptureCam", "No se pudo mostrar el botón flotante", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BubbleService::class.java))
        }
    }
}

/**
 * El botón redondo y, al tocarlo, sus controles al lado: grabar y cerrar si no hay grabación;
 * pausar o reanudar, parar y la cámara si la hay. Se arrastra a cualquier sitio.
 */
private class ControlBubble(private val context: Context, private val settings: Settings) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val collapseLater = Runnable { collapse() }

    private val mainSize = dp(52)
    private val itemSize = dp(44)
    private val gap = dp(6)

    private val root = object : LinearLayout(context) {
        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            // Al girar la pantalla se recoloca en la misma fracción del espacio libre.
            collapse()
            placeFromSettings()
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        // Las coordenadas de arrastre y el lado hacia el que salen los controles son siempre físicas (izq./der.).
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    private val main = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(14), dp(14), dp(14), dp(14))
        contentDescription = context.getString(R.string.setting_control_bubble)
    }
    @SuppressLint("RtlHardcoded")
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.LEFT }

    private var attached = false
    private var expanded = false
    private var lastPhase = Phase.IDLE
    /** Posición en pantalla del botón principal (la ventana se desplaza si los controles van a su izquierda). */
    private var anchorX = 0
    private var anchorY = 0

    init {
        root.addView(main, LinearLayout.LayoutParams(mainSize, mainSize))
        enableDrag()
        collapseOnOutsideTouch()
        // Con TalkBack se activa con un clic normal.
        main.setOnClickListener { onMainClick() }
        placeFromSettings()
    }

    fun show(): Boolean {
        if (attached) return true
        return try {
            windowManager.addView(root, params)
            attached = true
            true
        } catch (e: Exception) {
            // Permiso "Aparecer encima" retirado.
            Log.w("CaptureCam", "No se pudo añadir el botón flotante", e)
            false
        }
    }

    fun remove() {
        handler.removeCallbacks(collapseLater)
        if (attached) runCatching { windowManager.removeViewImmediate(root) }
        attached = false
        expanded = false
        lastPhase = Phase.IDLE
    }

    /** Cambia el aspecto (y los controles) según el estado de la grabación. */
    fun update() {
        val phase = RecorderState.phase
        val justPaused = phase == Phase.PAUSED && lastPhase != Phase.PAUSED
        val leftPaused = phase != Phase.PAUSED && lastPhase == Phase.PAUSED
        lastPhase = phase

        val accent = context.getColor(R.color.accent)
        when (phase) {
            Phase.IDLE -> {
                root.alpha = 1f
                main.background = circle(0xE6202124.toInt())
                main.setImageResource(R.drawable.ic_record)
                main.imageTintList = android.content.res.ColorStateList.valueOf(accent)
                main.contentDescription = context.getString(R.string.setting_control_bubble)
            }
            Phase.COUNTDOWN -> {
                root.alpha = if (expanded) 1f else RECORDING_ALPHA
                main.background = circle(accent)
                main.setImageResource(R.drawable.ic_record)
                main.imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                main.contentDescription = context.getString(R.string.btn_cancel)
            }
            Phase.RECORDING -> {
                // Discreto y semitransparente mientras graba; un toque pausa al instante sin abrir menú en el vídeo.
                collapse()
                root.alpha = RECORDING_ALPHA
                main.background = circle(0xCC202124.toInt())
                main.setImageResource(R.drawable.ic_pause)
                main.imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                main.contentDescription = context.getString(R.string.btn_pause)
            }
            Phase.PAUSED -> {
                // En pausa no se graba nada: se ilumina en color vivo y ofrece Play (reanudar) y Parar.
                root.alpha = 1f
                main.background = circle(accent)
                main.setImageResource(R.drawable.ic_pause)
                main.imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                main.contentDescription = context.getString(R.string.state_paused)
            }
        }
        if (justPaused) {
            expand()
        } else if (leftPaused) {
            collapse()
        } else if (expanded) {
            expanded = false
            expand()
        }
    }

    // --------------------------------------------------------------- controles

    private fun onMainClick() {
        // Grabando: un toque pausa al instante (al pausar se ilumina y abre Reanudar + Parar).
        if (RecorderState.phase == Phase.RECORDING) {
            RecorderService.send(context, RecorderService.ACTION_TOGGLE_PAUSE)
        } else {
            toggle()
        }
    }

    private fun toggle() = if (expanded) collapse() else expand()

    private fun expand() {
        clearItems()
        val phase = RecorderState.phase
        val items = when (phase) {
            Phase.IDLE -> listOf(
                item(R.drawable.ic_record, R.string.btn_record, context.getColor(R.color.accent)) {
                    collapse()
                    CaptureActivity.launch(context)
                },
                item(R.drawable.ic_close, R.string.btn_close_bubble) {
                    settings.controlBubble = false
                    RecorderState.notifyChanged()
                    BubbleService.stop(context)
                },
            )
            Phase.COUNTDOWN -> listOf(
                item(R.drawable.ic_close, R.string.btn_cancel) { send(RecorderService.ACTION_STOP) },
            )
            Phase.RECORDING, Phase.PAUSED -> buildList {
                val paused = phase == Phase.PAUSED
                add(item(
                    icon = if (paused) R.drawable.ic_play else R.drawable.ic_pause,
                    label = if (paused) R.string.btn_resume else R.string.btn_pause,
                    bgColor = if (paused) PLAY_GREEN else DARK_BG,
                ) {
                    send(RecorderService.ACTION_TOGGLE_PAUSE)
                })
                add(item(R.drawable.ic_stop, R.string.btn_stop) { send(RecorderService.ACTION_STOP) })
                if (RecorderState.faceCamAvailable) {
                    val on = RecorderState.faceCamOn
                    add(item(if (on) R.drawable.ic_videocam_off else R.drawable.ic_videocam,
                        if (on) R.string.notif_camera_hide else R.string.notif_camera_show) {
                        RecorderService.send(context, RecorderService.ACTION_TOGGLE_FACECAM)
                    })
                }
            }
        }
        // Los controles salen hacia el lado con más sitio, sin mover el botón principal.
        val onRight = anchorX + mainSize / 2 > screenWidth() / 2
        for (view in items) {
            val lp = LinearLayout.LayoutParams(itemSize, itemSize).apply {
                if (onRight) rightMargin = gap else leftMargin = gap
            }
            // A la izquierda van en espejo: el primero (grabar, reanudar) queda junto al botón.
            if (onRight) root.addView(view, 0, lp) else root.addView(view, lp)
        }
        expanded = true
        root.alpha = 1f
        root.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        params.x = if (onRight) anchorX - (root.measuredWidth - mainSize) else anchorX
        params.y = anchorY - (root.measuredHeight - mainSize) / 2
        apply(clamp = false)
        handler.removeCallbacks(collapseLater)
        // En pausa los controles se quedan abiertos hasta reanudar, parar o tocar fuera.
        if (phase != Phase.PAUSED) handler.postDelayed(collapseLater, AUTO_COLLAPSE_MS)
    }

    private fun collapse() {
        handler.removeCallbacks(collapseLater)
        if (!expanded) return
        expanded = false
        clearItems()
        if (RecorderState.phase == Phase.COUNTDOWN || RecorderState.phase == Phase.RECORDING) {
            root.alpha = RECORDING_ALPHA
        }
        params.x = anchorX
        params.y = anchorY
        apply(clamp = false)
    }

    private fun clearItems() {
        for (i in root.childCount - 1 downTo 0) {
            if (root.getChildAt(i) !== main) root.removeViewAt(i)
        }
    }

    private fun item(
        icon: Int,
        label: Int,
        tint: Int = 0xFFFFFFFF.toInt(),
        bgColor: Int = DARK_BG,
        onClick: () -> Unit,
    ) = ImageView(context).apply {
        setImageResource(icon)
        imageTintList = android.content.res.ColorStateList.valueOf(tint)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(11), dp(11), dp(11), dp(11))
        background = circle(bgColor)
        contentDescription = context.getString(label)
        setOnClickListener { onClick() }
    }

    private fun send(action: String) {
        collapse()
        RecorderService.send(context, action)
    }

    // ------------------------------------------------------- posición y arrastre

    /** Un toque fuera del botón cierra los controles (solo se recibe el aviso, no el toque). */
    @SuppressLint("ClickableViewAccessibility")
    private fun collapseOnOutsideTouch() {
        root.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) collapse()
            false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag() {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        main.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = anchorX
                    startY = anchorY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && max(abs(dx), abs(dy)) > slop) {
                        dragging = true
                        collapse()
                    }
                    if (dragging) {
                        anchorX = startX + dx.roundToInt()
                        anchorY = startY + dy.roundToInt()
                        params.x = anchorX
                        params.y = anchorY
                        apply(clamp = true)
                    }
                }
                MotionEvent.ACTION_UP -> if (dragging) savePosition() else main.performClick()
            }
            true
        }
    }

    private fun placeFromSettings() {
        val screen = windowManager.currentWindowMetrics.bounds
        anchorX = ((screen.width() - mainSize) * settings.bubbleX).roundToInt()
        anchorY = ((screen.height() - mainSize) * settings.bubbleY).roundToInt()
        params.x = anchorX
        params.y = anchorY
        apply(clamp = true)
    }

    private fun apply(clamp: Boolean) {
        if (clamp) {
            val screen = windowManager.currentWindowMetrics.bounds
            anchorX = anchorX.coerceIn(0, max(0, screen.width() - mainSize))
            anchorY = anchorY.coerceIn(0, max(0, screen.height() - mainSize))
            params.x = anchorX
            params.y = anchorY
        }
        if (attached) runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun savePosition() {
        val screen = windowManager.currentWindowMetrics.bounds
        val freeW = screen.width() - mainSize
        val freeH = screen.height() - mainSize
        if (freeW > 0) settings.bubbleX = anchorX.toFloat() / freeW
        if (freeH > 0) settings.bubbleY = anchorY.toFloat() / freeH
    }

    private fun screenWidth() = windowManager.currentWindowMetrics.bounds.width()

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun dp(value: Int) = (value * density).roundToInt()

    companion object {
        private const val AUTO_COLLAPSE_MS = 5_000L
        private const val RECORDING_ALPHA = 0.42f
        private const val DARK_BG = 0xE6202124.toInt()
        private const val PLAY_GREEN = 0xFF2E7D32.toInt()
    }
}
