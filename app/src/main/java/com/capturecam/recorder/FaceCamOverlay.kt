package com.capturecam.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Burbuja redonda con la cámara delantera, por encima de cualquier app, para que la cara salga
 * en la grabación. Si se graba una sola app, la burbuja no sale en la captura y la cara la pinta
 * [FaceCompositor] a partir de [placement] y de [recordInto]. Se arrastra a donde se quiera y un toque cambia el tamaño.
 *
 * Necesita "Aparecer encima" (SYSTEM_ALERT_WINDOW) y el permiso de cámara; el servicio que la
 * muestra tiene que estar en primer plano con el tipo "camera" para poder usar la cámara de fondo.
 * Solo usa el framework (Camera2), sin librerías.
 *
 * [onFailed] se llama en el hilo principal si la cámara no se puede usar (no hay, la tiene otra app…).
 */
class FaceCamOverlay(private val context: Context, private val onFailed: () -> Unit) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val settings = Settings(context)
    private val mainHandler = Handler(context.mainLooper)
    private val density = context.resources.displayMetrics.density

    private var container: Bubble? = null
    private var params: WindowManager.LayoutParams? = null
    private var textureView: TextureView? = null

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var ownedSurfaceTexture: SurfaceTexture? = null
    private var previewSize: Size? = null
    private var sensorOrientation = 270
    private var opening = false
    /** Segunda salida de la cámara, para pintar la cara en el vídeo. Solo se toca en el hilo de la cámara. */
    private var recordTexture: SurfaceTexture? = null
    private var recordSurface: Surface? = null
    private var pendingRecord: Pair<SurfaceTexture, Surface>? = null

    /** Dónde está la burbuja y cómo va girada su imagen; null si no hay. Se lee desde otros hilos. */
    @Volatile var placement: FacePlacement? = null
        private set

    private var forceQuit: Runnable? = null
    @Volatile private var closed = false

    /** Un giro de 180° no cambia la configuración; solo lo avisa la pantalla. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == textureView?.display?.displayId) updateTransform()
        }
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
    }

    /** Muestra la burbuja y abre la cámara. Devuelve false si no hay cámara delantera o falla la ventana. */
    @SuppressLint("RtlHardcoded")
    fun show(): Boolean {
        if (container != null) return true
        val cameraId = frontCameraId() ?: return false

        val texture = TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openCamera(cameraId, st)
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = updateTransform()
                // Si la cámara está usando este SurfaceTexture, lo liberamos nosotros tras cerrar la sesión.
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = st !== ownedSurfaceTexture
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
        }
        val bubble = Bubble(context).apply {
            // Recorte redondo; el TextureView se dibuja dentro de la jerarquía, así que lo respeta.
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) =
                    outline.setOval(0, 0, view.width, view.height)
            }
            clipToOutline = true
            setBackgroundColor(Color.BLACK)
            addView(texture, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            // Aro blanco fino para que la burbuja se distinga sobre fondos oscuros.
            foreground = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke((RING_DP * density).roundToInt(), 0xE6FFFFFF.toInt())
            }
        }

        val size = sizePx()
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Coordenadas físicas de pantalla: rawX siempre crece de izquierda a derecha, también en RTL.
            gravity = Gravity.TOP or Gravity.LEFT
            val screen = screenBounds()
            // Posición guardada como fracción de la pantalla, para que valga al girar el móvil.
            x = ((screen.width() - size) * settings.faceCamX).roundToInt()
            y = ((screen.height() - size) * settings.faceCamY).roundToInt()
        }
        enableDrag(bubble, lp)

        return try {
            windowManager.addView(bubble, lp)
            container = bubble
            params = lp
            textureView = texture
            publishPlacement()
            context.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, mainHandler)
            true
        } catch (e: Exception) {
            // Permiso "Aparecer encima" retirado: se graba sin burbuja.
            Log.w(TAG, "No se pudo mostrar la burbuja de cámara", e)
            false
        }
    }

    /** Manda también la imagen de la cámara a [surface] (de [texture]), para incluirla en el vídeo. */
    fun recordInto(texture: SurfaceTexture, surface: Surface) {
        val h = cameraHandler
        if (h == null) {
            // La cámara aún no se ha abierto: se usará al abrirla.
            pendingRecord = texture to surface
            return
        }
        h.post {
            recordTexture = texture
            recordSurface = surface
            val device = camera
            val preview = previewSurface
            if (!closed && device != null && preview != null) startPreview(device, preview, h)
        }
    }

    /** Cierra la cámara y quita la burbuja al instante. */
    fun hide() {
        closed = true
        placement = null
        runCatching { context.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
        container?.let { runCatching { windowManager.removeViewImmediate(it) } }
        container = null
        params = null
        textureView = null
        val thread = cameraThread
        val h = cameraHandler
        cameraThread = null
        cameraHandler = null
        if (h != null && thread != null) {
            // La cámara se cierra en su hilo para no bloquear el principal.
            h.post {
                if (opening) {
                    // openCamera sigue en curso: el hilo queda vivo para recibir onOpened y cerrar la cámara.
                    val fallback = Runnable { cleanupAndQuit(h, thread) }
                    forceQuit = fallback
                    h.postDelayed(fallback, OPEN_CLOSE_TIMEOUT_MS)
                } else {
                    cleanupAndQuit(h, thread)
                }
            }
        }
    }

    // ------------------------------------------------------------------ cámara

    private fun frontCameraId(): String? = try {
        cameraManager.cameraIdList.firstOrNull {
            cameraManager.getCameraCharacteristics(it)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        }
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo listar las cámaras", e)
        null
    }

    /** Cualquier fallo de la cámara quita la burbuja; nunca debe tumbar la grabación. */
    private fun openCamera(cameraId: String, texture: SurfaceTexture) {
        if (closed || cameraThread != null) return
        try {
            openCameraUnsafe(cameraId, texture)
        } catch (e: Exception) {
            fail("abrir cámara: $e")
        }
    }

    private fun openCameraUnsafe(cameraId: String, texture: SurfaceTexture) {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val size = choosePreviewSize(sizes)
        previewSize = size
        texture.setDefaultBufferSize(size.width, size.height)
        updateTransform()

        val thread = HandlerThread("FaceCam").also { it.start() }
        val h = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = h
        ownedSurfaceTexture = texture
        val record = pendingRecord
        h.post {
            record?.let { recordTexture = it.first; recordSurface = it.second }
            openOnCameraThread(cameraId, texture, h, thread)
        }
    }

    @SuppressLint("MissingPermission") // el servicio solo crea la burbuja si hay permiso de cámara
    private fun openOnCameraThread(
        cameraId: String, texture: SurfaceTexture, h: Handler, thread: HandlerThread
    ) {
        if (closed) {
            cleanupAndQuit(h, thread)
            return
        }
        val surface = Surface(texture)
        previewSurface = surface
        opening = true
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    opening = false
                    if (closed) {
                        runCatching { device.close() }
                        cleanupAndQuit(h, thread)
                        return
                    }
                    camera = device
                    startPreview(device, surface, h)
                }

                override fun onDisconnected(device: CameraDevice) {
                    // Otra app con más prioridad se ha quedado la cámara.
                    opening = false
                    runCatching { device.close() }
                    camera = null
                    if (closed) cleanupAndQuit(h, thread) else fail("cámara desconectada")
                }

                override fun onError(device: CameraDevice, error: Int) {
                    opening = false
                    runCatching { device.close() }
                    camera = null
                    if (closed) cleanupAndQuit(h, thread) else fail("error de cámara $error")
                }
            }, h)
        } catch (e: Exception) {
            opening = false
            if (closed) cleanupAndQuit(h, thread) else fail("abrir cámara: $e")
        }
    }

    private fun cleanupAndQuit(h: Handler, thread: HandlerThread) {
        forceQuit?.let { h.removeCallbacks(it) }
        forceQuit = null
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { previewSurface?.release() }
        runCatching { ownedSurfaceTexture?.release() }
        session = null
        camera = null
        previewSurface = null
        ownedSurfaceTexture = null
        thread.quitSafely()
    }

    private fun startPreview(device: CameraDevice, surface: Surface, h: Handler) {
        val executor = Executor { h.post(it) }
        val extra = recordSurface?.takeIf { it.isValid }
        if (extra != null) previewSize?.let { recordTexture?.setDefaultBufferSize(it.width, it.height) }
        val targets = listOfNotNull(surface, extra)
        val config = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            targets.map { OutputConfiguration(it) },
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) {
                        s.close()
                        return
                    }
                    session = s
                    if (extra != null) Log.i(TAG, "La cámara va también al vídeo")
                    try {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            targets.forEach { addTarget(it) }
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        }.build()
                        s.setRepeatingRequest(request, null, h)
                    } catch (e: Exception) {
                        fail("setRepeatingRequest: $e")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = fail("sesión no configurada")
            }
        )
        try {
            device.createCaptureSession(config)
        } catch (e: Exception) {
            fail("createCaptureSession: $e")
        }
    }

    private fun fail(reason: String) {
        Log.w(TAG, "Burbuja de cámara: $reason")
        mainHandler.post {
            if (closed) return@post
            hide()
            onFailed()
        }
    }

    /** La más pequeña que siga siendo nítida en una burbuja grande; mejor 4:3 o similar. */
    private fun choosePreviewSize(sizes: List<Size>): Size {
        val minSide = 480
        return sizes.filter { minOf(it.width, it.height) >= minSide }
            .minByOrNull { it.width.toLong() * it.height }
            ?: sizes.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(640, 480)
    }

    /**
     * El SurfaceTexture ya llega girado a la orientación natural del aparato (y en espejo, por ser
     * la cámara delantera), pero estirado al cuadrado de la burbuja. Aquí se recorta al centro sin
     * deformar y se gira lo que falte si la pantalla no está en su orientación natural.
     */
    private fun updateTransform() {
        try {
            applyTransform()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo ajustar la imagen de la burbuja", e)
        }
    }

    private fun applyTransform() {
        publishPlacement()
        val view = textureView ?: return
        val size = previewSize ?: return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w == 0f || h == 0f) return

        // Proporción de la imagen en la orientación natural del aparato.
        val swapped = sensorOrientation % 180 != 0
        val contentW = (if (swapped) size.height else size.width).toFloat()
        val contentH = (if (swapped) size.width else size.height).toFloat()

        val matrix = Matrix()
        val cx = w / 2
        val cy = h / 2
        if (contentW < contentH) {
            matrix.setScale(1f, contentH / contentW, cx, cy)
        } else {
            matrix.setScale(contentW / contentH, 1f, cx, cy)
        }
        // El giro se lee de la ventana de la burbuja: el contexto del servicio no tiene pantalla.
        val degrees = degrees(view)
        if (degrees != 0f) matrix.postRotate(degrees, cx, cy)
        view.setTransform(matrix)
    }

    private fun degrees(view: View): Float = when (view.display?.rotation ?: Surface.ROTATION_0) {
        Surface.ROTATION_90 -> -90f
        Surface.ROTATION_180 -> 180f
        Surface.ROTATION_270 -> 90f
        else -> 0f
    }

    // ------------------------------------------------------------- burbuja

    private fun publishPlacement() {
        val lp = params ?: return
        val view = textureView ?: return
        if (closed) return
        val screen = screenBounds()
        val image = previewSize ?: Size(1, 1)
        val swapped = sensorOrientation % 180 != 0
        placement = FacePlacement(
            x = lp.x, y = lp.y, size = lp.width,
            screenW = screen.width(), screenH = screen.height(),
            imageW = if (swapped) image.height else image.width,
            imageH = if (swapped) image.width else image.height,
            degrees = degrees(view),
            ring = RING_DP * density,
        )
    }

    private fun sizePx(): Int = (SIZES_DP.getOrElse(settings.faceCamSize) { SIZES_DP[1] } * density).roundToInt()

    private fun screenBounds() = windowManager.currentWindowMetrics.bounds

    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag(view: View, lp: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && max(abs(dx), abs(dy)) > slop) dragging = true
                    if (dragging) {
                        lp.x = startX + dx.roundToInt()
                        lp.y = startY + dy.roundToInt()
                        clampAndApply(lp)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) savePosition(lp) else cycleSize(lp)
                }
            }
            true
        }
    }

    /** Un toque: pequeña → mediana → grande → pequeña, sin moverse del centro. */
    private fun cycleSize(lp: WindowManager.LayoutParams) {
        settings.faceCamSize = (settings.faceCamSize + 1) % SIZES_DP.size
        val old = lp.width
        val size = sizePx()
        lp.width = size
        lp.height = size
        lp.x -= (size - old) / 2
        lp.y -= (size - old) / 2
        clampAndApply(lp)
        savePosition(lp)
    }

    private fun clampAndApply(lp: WindowManager.LayoutParams) {
        val screen = screenBounds()
        lp.x = lp.x.coerceIn(0, max(0, screen.width() - lp.width))
        lp.y = lp.y.coerceIn(0, max(0, screen.height() - lp.height))
        container?.let { runCatching { windowManager.updateViewLayout(it, lp) } }
        publishPlacement()
    }

    private fun savePosition(lp: WindowManager.LayoutParams) {
        val screen = screenBounds()
        val freeW = screen.width() - lp.width
        val freeH = screen.height() - lp.height
        if (freeW > 0) settings.faceCamX = lp.x.toFloat() / freeW
        if (freeH > 0) settings.faceCamY = lp.y.toFloat() / freeH
    }

    /** Contenedor que se recoloca al girar la pantalla (misma fracción, nueva orientación). */
    private inner class Bubble(context: Context) : FrameLayout(context) {
        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            val lp = params ?: return
            val screen = screenBounds()
            lp.x = ((screen.width() - lp.width) * settings.faceCamX).roundToInt()
            lp.y = ((screen.height() - lp.height) * settings.faceCamY).roundToInt()
            clampAndApply(lp)
            post { updateTransform() }
        }
    }

    companion object {
        private const val TAG = "CaptureCam"
        private const val OPEN_CLOSE_TIMEOUT_MS = 3_000L
        private const val RING_DP = 2f

        /** Diámetros de la burbuja: pequeña, mediana (por defecto) y grande. */
        private val SIZES_DP = intArrayOf(96, 136, 184)
    }
}
