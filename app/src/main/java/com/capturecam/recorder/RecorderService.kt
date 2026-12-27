package com.capturecam.recorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.service.quicksettings.TileService
import android.util.Log
import android.view.Surface
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Servicio en primer plano que hace toda la grabación:
 * MediaProjection -> VirtualDisplay -> ScreenEncoder (H.264 + AAC) -> MP4 en MediaStore.
 */
class RecorderService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var settings: Settings

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var encoder: ScreenEncoder? = null
    private var virtualDisplay: VirtualDisplay? = null
    /** Solo si puede haber que pintar la cara en el vídeo (se eligió grabar una sola app). */
    private var compositor: FaceCompositor? = null
    private var probe: CaptureProbe? = null
    private var contentSize: Pair<Int, Int>? = null
    private var outputUri: Uri? = null
    private var outputFd: ParcelFileDescriptor? = null
    private var overlay: CountdownOverlay? = null
    private var faceCam: FaceCamOverlay? = null

    /** Marca de los mensajes de la cuenta atrás, para poder cancelarlos sin tocar otros del handler. */
    private val countdownToken = Any()
    private val beginRunnable = Runnable { beginRecording() }
    private var micEnabled = false
    private var appAudioEnabled = false
    private var faceCamEnabled = false
    /** Hay permiso de cámara y de "Aparecer encima": la cara se puede encender durante la grabación. */
    private var faceCamAllowed = false

    /** «Parar al apagar la pantalla»: solo registrado mientras dura una grabación con esa opción. */
    private var screenOffReceiver: BroadcastReceiver? = null

    /** «Parar después de»: tiempo grabado (sin contar las pausas) tras el que se para sola; 0 = sin límite. */
    private var maxDurationMs = 0L
    private val limitCheck = object : Runnable {
        override fun run() {
            if (maxDurationMs <= 0 || RecorderState.phase == Phase.IDLE) return
            val left = maxDurationMs - RecorderState.elapsedMs()
            if (left <= 0) {
                Log.i(TAG, "Duración máxima alcanzada")
                stopRecording()
            } else {
                handler.postDelayed(this, left.coerceIn(LIMIT_CHECK_MIN_MS, LIMIT_CHECK_MAX_MS))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopRecording()
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_TOGGLE_FACECAM -> toggleFaceCam()
            ACTION_SHOW_BUBBLE -> showControlBubble()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Si el sistema nos mata a mitad de grabación, intenta cerrar el MP4 (con límite para no causar ANR).
        if (RecorderState.phase != Phase.IDLE) {
            runCatching { finishRecording { }.join(DESTROY_JOIN_MS) }
        }
        unwatchScreenOff()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- inicio

    private fun handleStart(intent: Intent) {
        // Sigue en primer plano mientras se guarda la anterior, así que no hace falta startForeground aquí.
        if (RecorderState.phase != Phase.IDLE || RecorderState.saving) {
            RecorderState.capturing(false)
            return
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            VisibleAnchor.hide()
            RecorderState.capturing(false)
            stopSelf()
            return
        }

        // El sonido de las apps también exige RECORD_AUDIO, aunque no se use el micrófono.
        val audioGranted =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        micEnabled = settings.mic && audioGranted
        appAudioEnabled = settings.appAudio && audioGranted
        // La burbuja necesita cámara y "Aparecer encima"; si falta algo se graba sin ella. Con los dos
        // permisos se pide el tipo "camera" aunque empiece apagada, para poder encenderla desde los controles.
        // Decidido en la 1.3 mantenerlo así: pedir el tipo no abre la cámara ni enciende su indicador (eso solo
        // pasa al mostrar la burbuja), el manifiesto y la declaración de Play no cambian, y añadir el tipo a
        // mitad de grabación (startForeground otra vez con la app en segundo plano) no está garantizado en
        // Android 14+. Ver store/PLAY_CONSOLE.md, «Cambios de la 1.3».
        faceCamAllowed =
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            android.provider.Settings.canDrawOverlays(this)
        faceCamEnabled = settings.faceCam && faceCamAllowed

        createChannels()

        // Android 14+: startForeground con el tipo mediaProjection va ANTES de getMediaProjection.
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (micEnabled) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        // Sin el tipo "camera" Android no deja usar la cámara con la app en segundo plano.
        if (faceCamAllowed) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        RecorderState.countdown(if (settings.countdown) COUNTDOWN_SECONDS else 0)
        RecorderState.capturing(false)
        notifGen++
        val notification = buildNotification()
        try {
            startForeground(NOTIF_ID, notification, type)
        } catch (e: Exception) {
            if (!faceCamAllowed) {
                Log.e(TAG, "startForeground falló", e)
                fail()
                return
            }
            // Si Android rechaza el tipo "camera" (política, privacidad o inicio en segundo plano), se graba sin burbuja.
            Log.w(TAG, "startForeground con tipo camera falló; se graba sin burbuja", e)
            val wantedFaceCam = faceCamEnabled
            faceCamAllowed = false
            faceCamEnabled = false
            try {
                startForeground(NOTIF_ID, notification, type and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA.inv())
                if (wantedFaceCam) toast(R.string.toast_camera_unavailable)
            } catch (e2: Exception) {
                Log.e(TAG, "startForeground falló", e2)
                fail()
                return
            }
        }

        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val p = manager.getMediaProjection(resultCode, data)
                ?: error("getMediaProjection devolvió null")
            // Android 14+: hay que registrar el callback antes de crear el VirtualDisplay.
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    // El usuario paró la captura desde el sistema (chip de la barra de estado, etc.).
                    projectionCallback = null
                    handler.post { stopRecording() }
                }

                /** Android 14+: tamaño de la app (o de la pantalla) que se captura. */
                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (width <= 0 || height <= 0) return
                    contentSize = width to height
                    compositor?.contentSize = contentSize
                }
            }
            p.registerCallback(cb, handler)
            projection = p
            projectionCallback = cb
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection falló", e)
            fail()
            return
        }

        maxDurationMs = Rules.maxDurationMs(settings.maxDuration)
        if (settings.stopOnScreenOff) watchScreenOff()

        // La cámara y el micrófono ya están concedidos a este servicio mientras dure.
        VisibleAnchor.hide()

        // La burbuja sale ya durante la cuenta atrás, para poder colocarse antes de que empiece.
        if (faceCamEnabled) showFaceCam()
        RecorderState.faceCam(faceCamAllowed, faceCam != null)

        if (settings.countdown) {
            startCountdown()
        } else {
            beginRecording()
        }
    }

    private fun showFaceCam() {
        val bubble = FaceCamOverlay(this) {
            faceCam = null
            RecorderState.faceCam(faceCamAllowed, false)
            updateNotification()
            toast(R.string.toast_camera_unavailable)
        }
        // La burbuja es opcional: si algo falla se graba sin ella, nunca se pierde la grabación.
        val shown = try {
            bubble.show()
        } catch (e: Exception) {
            Log.w(TAG, "Burbuja de cámara no disponible", e)
            false
        }
        if (shown) {
            faceCam = bubble
            compositor?.let { if (probe == null) bubble.recordInto(it.faceTexture, it.faceSurface) }
        } else {
            toast(R.string.toast_camera_unavailable)
        }
    }

    /** Enciende o apaga la cara desde la notificación o la burbuja de control; se recuerda para la próxima. */
    private fun toggleFaceCam() {
        if (RecorderState.phase == Phase.IDLE || !faceCamAllowed) return
        val current = faceCam
        if (current != null) {
            current.hide()
            faceCam = null
            settings.faceCam = false
        } else {
            settings.faceCam = true
            showFaceCam()
        }
        RecorderState.faceCam(faceCamAllowed, faceCam != null)
        updateNotification()
    }

    /** Vuelve a mostrar la burbuja de control oculta durante la grabación (saldrá en el vídeo). */
    private fun showControlBubble() {
        if (RecorderState.phase == Phase.IDLE) return
        RecorderState.revealBubble()
        BubbleService.refresh(this)
        updateNotification()
    }

    /**
     * 3, 2, 1 con mensajes programados en vez de CountDownTimer: este se salta el último tick
     * si llega con unos milisegundos de retraso, y entonces el "1" no llegaría a verse.
     */
    private fun startCountdown() {
        RecorderState.countdown(COUNTDOWN_SECONDS)
        // Sin el permiso "Aparecer encima" la cuenta atrás solo se ve en la notificación.
        if (android.provider.Settings.canDrawOverlays(this)) overlay = CountdownOverlay(this)

        for (step in 0 until COUNTDOWN_SECONDS) {
            val left = COUNTDOWN_SECONDS - step
            handler.postDelayed({
                RecorderState.countdown(left)
                overlay?.show(left)
                updateNotification()
            }, countdownToken, step * 1000L)
        }
        handler.postDelayed({
            // La cuenta atrás se retira antes de grabar para que no salga en el vídeo;
            // la pausa deja que el sistema deje de componerla.
            overlay?.hide()
            overlay = null
            handler.postDelayed(beginRunnable, countdownToken, OVERLAY_GONE_DELAY_MS)
        }, countdownToken, COUNTDOWN_SECONDS * 1000L)
    }

    private fun beginRecording() {
        val p = projection ?: return fail()
        // Solo desde Android 14 se puede elegir una sola app, y solo si no se pidió pantalla completa.
        val mayBeSingleApp = Build.VERSION.SDK_INT >= 34 && settings.captureMode == Settings.CAPTURE_ASK
        if (!mayBeSingleApp || !faceCamAllowed) return record(p, settings.videoParams(this))
        try {
            val video = settings.videoParams(this)
            val c = FaceCompositor(video.width, video.height, video.fps, { faceCam?.placement }) {
                handler.post { stopRecording() }
            }
            c.contentSize = contentSize
            compositor = c
            virtualDisplay = createDisplay(p, video, c.screenSurface)
            probe = CaptureProbe(this, c, video.width, video.height) { singleApp ->
                probe = null
                if (projection === p) {
                    if (singleApp) faceCam?.recordInto(c.faceTexture, c.faceSurface)
                    record(p, video, singleApp)
                }
            }.also { it.start() }
        } catch (e: Exception) {
            // Sin OpenGL se graba como siempre: la cara solo sale con la pantalla completa.
            Log.w(TAG, "No se puede pintar la cara en el vídeo", e)
            probe?.cancel()
            probe = null
            // Android 14+ solo deja crear una pantalla virtual por permiso: si ya existe, se aprovecha.
            record(p, video = settings.videoParams(this))
        }
    }

    private fun createDisplay(p: MediaProjection, video: Settings.VideoParams, surface: Surface) =
        p.createVirtualDisplay(
            "CaptureCam",
            video.width, video.height, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface, null, null
        )

    private fun record(p: MediaProjection, video: Settings.VideoParams, singleApp: Boolean = false) {
        try {
            Log.i(TAG, "Grabando ${video.width}x${video.height} @${video.fps}fps " +
                "${video.bitrate / 1000}kbps mic=$micEnabled apps=$appAudioEnabled")

            val name = "CaptureCam_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val toDownloads = settings.storage == 1
            val collection = if (toDownloads) MediaStore.Downloads.EXTERNAL_CONTENT_URI
                else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val folder = (if (toDownloads) Environment.DIRECTORY_DOWNLOADS
                else Environment.DIRECTORY_MOVIES) + "/CaptureCam"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(collection, values)
                ?: error("MediaStore no creó el archivo")
            outputUri = uri
            // Modo "rw": el escritor MP4 necesita poder leer y hacer seek.
            val fd = contentResolver.openFileDescriptor(uri, "rw") ?: error("No se pudo abrir $uri")
            outputFd = fd

            val audio = if (micEnabled || appAudioEnabled) {
                AudioCapture.create(p, appAudioEnabled, micEnabled)
            } else null
            val enc = try {
                ScreenEncoder(fd.fileDescriptor, video, audio) { handler.post { stopRecording() } }
            } catch (ex: Exception) {
                audio?.stop()
                throw ex
            }
            encoder = enc
            enc.start()

            val c = compositor
            if (singleApp && c != null) {
                c.start(enc.surface)
            } else {
                // La pantalla va directa al codificador; si se llegó a crear el mezclador, ya no hace falta.
                val display = virtualDisplay
                if (display != null) display.surface = enc.surface
                else virtualDisplay = createDisplay(p, video, enc.surface)
                compositor = null
                c?.release()
            }

            RecorderState.recording()
            updateNotification()
            refreshTile()
            if (maxDurationMs > 0) handler.postDelayed(limitCheck, LIMIT_CHECK_MAX_MS)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo empezar a grabar", e)
            fail()
        }
    }

    // ------------------------------------------------------- pausa y final

    private fun togglePause() {
        val e = encoder ?: return
        when (RecorderState.phase) {
            Phase.RECORDING -> {
                e.pause()
                RecorderState.paused()
            }
            Phase.PAUSED -> {
                e.resume()
                RecorderState.resumed()
            }
            else -> return
        }
        updateNotification()
    }

    private fun stopRecording() {
        if (RecorderState.phase == Phase.IDLE) {
            // Si se está guardando, el propio guardado para el servicio al terminar.
            if (!RecorderState.saving) stopSelf()
            return
        }
        finishRecording {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Libera todo y deja el archivo finalizado en MediaStore (o lo borra si quedó vacío).
     * Cerrar el MP4 espera a los hilos del codificador y escribe en disco: va en otro hilo para no
     * bloquear la app (ANR). [then] se llama en el hilo principal al terminar.
     */
    private fun finishRecording(then: () -> Unit): Thread {
        // Invalida cualquier notify() en cola en cc-notif para no resucitar la notificación al parar.
        notifGen++
        VisibleAnchor.hide()
        handler.removeCallbacksAndMessages(countdownToken)
        handler.removeCallbacks(limitCheck)
        unwatchScreenOff()
        overlay?.hide()
        overlay = null
        faceCam?.hide()
        faceCam = null

        val hadRecording = RecorderState.phase == Phase.RECORDING || RecorderState.phase == Phase.PAUSED
        val enc = encoder
        encoder = null
        // Primero se deja de pintar en la superficie del codificador.
        probe?.cancel()
        probe = null
        virtualDisplay?.release()
        virtualDisplay = null
        val mixer = compositor
        compositor = null
        contentSize = null
        val p = projection
        projection = null
        // Se desregistra antes de parar para no reentrar en onStop().
        projectionCallback?.let { p?.unregisterCallback(it) }
        projectionCallback = null
        val fd = outputFd
        outputFd = null
        val uri = outputUri
        outputUri = null

        RecorderState.saving(true)
        RecorderState.idle()
        refreshTile()

        return Thread({
            // El mezclador pinta en el codificador: se suelta antes.
            mixer?.release()
            // El codificador se cierra siempre (también si falló al arrancar); solo cuenta si hubo grabación.
            val saved = try {
                enc?.stop() == true && hadRecording
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo cerrar el MP4", e)
                false
            }
            runCatching { p?.stop() }
            fd?.let { runCatching { it.close() } }
            if (uri != null) publish(uri, saved, hadRecording)
            handler.post {
                RecorderState.saving(false)
                refreshTile()
                then()
            }
        }, "cc-finish").also { it.start() }
    }

    /** Hace visible el archivo terminado o borra el que no sirve. Fuera del hilo principal. */
    private fun publish(uri: Uri, saved: Boolean, hadRecording: Boolean) {
        if (!saved) {
            runCatching { applicationContext.contentResolver.delete(uri, null, null) }
            if (hadRecording) toast(R.string.notif_nothing_captured)
            return
        }
        if (markFinished(uri)) {
            RecorderState.lastSaved = uri
            // Para sugerir valorar la app tras la tercera grabación (lo enseña MainActivity).
            settings.savedCount = settings.savedCount + 1
            notifySaved(uri)
        } else {
            toast(R.string.toast_save_failed)
        }
    }

    /**
     * Quita la marca "pendiente". Algunos móviles (Galaxy con Android 14) lanzan SecurityException con la
     * URI de Descargas aunque el archivo lo haya creado esta app: se reintenta con la del mismo archivo como
     * vídeo. Nunca se borra el archivo por esto.
     */
    private fun markFinished(uri: Uri): Boolean {
        val resolver = applicationContext.contentResolver
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        val asVideo = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentUris.parseId(uri))
        for (target in listOf(uri, asVideo).distinct()) {
            try {
                if (resolver.update(target, done, null, null) > 0) return true
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo terminar $target", e)
            }
        }
        return false
    }

    private fun fail() {
        toast(R.string.toast_error)
        // finishRecording borra el archivo a medio crear si lo hubiera.
        finishRecording {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Para la grabación cuando se apaga la pantalla (botón de encendido o tiempo de espera). ACTION_SCREEN_OFF
     * solo llega a receptores registrados en código, y solo mientras dura esta grabación.
     */
    private fun watchScreenOff() {
        if (screenOffReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF && RecorderState.phase != Phase.IDLE) {
                    Log.i(TAG, "Pantalla apagada: se para la grabación")
                    stopRecording()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            screenOffReceiver = receiver
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo vigilar el apagado de la pantalla", e)
        }
    }

    private fun unwatchScreenOff() {
        val receiver = screenOffReceiver ?: return
        screenOffReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    // ---------------------------------------------------------- notificaciones

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_RECORDING, getString(R.string.channel_recording),
                NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_SAVED, getString(R.string.channel_saved),
                NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun updateNotification() {
        val notification = buildNotification()
        val gen = notifGen
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        // NotificationManager.notify() es un Binder síncrono que puede provocar ANR en dispositivos lentos.
        notifExecutor.execute {
            if (gen == notifGen) runCatching { nm.notify(NOTIF_ID, notification) }
        }
    }

    private fun serviceIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this, requestCode,
            Intent(this, RecorderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun action(label: Int, action: String, requestCode: Int): Notification.Action =
        Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stat_record),
            getString(label), serviceIntent(action, requestCode)
        ).build()

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(this, CH_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setColor(getColor(R.color.accent))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        when (RecorderState.phase) {
            Phase.COUNTDOWN -> {
                val left = RecorderState.countdownLeft
                b.setContentTitle(
                    if (left > 0) getString(R.string.notif_countdown_title, left)
                    else getString(R.string.state_countdown)
                )
                b.addAction(action(R.string.btn_cancel, ACTION_STOP, 1))
            }
            Phase.RECORDING -> {
                b.setContentTitle(getString(R.string.notif_recording_title))
                b.setUsesChronometer(true)
                b.setShowWhen(true)
                b.setWhen(System.currentTimeMillis() - RecorderState.elapsedMs())
                b.addAction(action(R.string.btn_pause, ACTION_TOGGLE_PAUSE, 2))
                b.addAction(action(R.string.btn_stop, ACTION_STOP, 1))
                extraAction()?.let { b.addAction(it) }
            }
            Phase.PAUSED -> {
                b.setContentTitle(getString(R.string.notif_paused_title))
                b.setContentText(formatTime(RecorderState.elapsedMs()))
                b.setShowWhen(false)
                b.addAction(action(R.string.btn_resume, ACTION_TOGGLE_PAUSE, 2))
                b.addAction(action(R.string.btn_stop, ACTION_STOP, 1))
                extraAction()?.let { b.addAction(it) }
            }
            Phase.IDLE -> b.setContentTitle(getString(R.string.app_name))
        }
        return b.build()
    }

    /**
     * Tercer botón (Android enseña tres): recuperar la burbuja de control si está oculta; si no,
     * encender o apagar la cara. Con la burbuja visible, la cara también se controla desde ella.
     */
    private fun extraAction(): Notification.Action? = when {
        settings.controlBubble && settings.hideBubble && !RecorderState.bubbleRevealed &&
            android.provider.Settings.canDrawOverlays(this) ->
            action(R.string.notif_show_bubble, ACTION_SHOW_BUBBLE, 4)
        faceCamAllowed ->
            action(if (faceCam != null) R.string.notif_camera_hide else R.string.notif_camera_show,
                ACTION_TOGGLE_FACECAM, 5)
        else -> null
    }

    private fun notifySaved(uri: Uri) {
        val app = applicationContext
        // Duración y tamaño del archivo ya terminado, para que se vea al momento que se ha guardado.
        val info = Recordings.find(app, uri)?.infoLabel(app)
        if (info != null) {
            handler.post {
                Toast.makeText(
                    app, app.getString(R.string.notif_saved_title) + ": " + info, Toast.LENGTH_LONG
                ).show()
            }
        }
        val pi = PendingIntent.getActivity(
            app, 3, PlayerActivity.intent(app, uri),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(app, CH_SAVED)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setColor(app.getColor(R.color.accent))
            .setContentTitle(app.getString(R.string.notif_saved_title))
            .setContentText(app.getString(R.string.notif_saved_text))
            .setSubText(info)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        app.getSystemService(NotificationManager::class.java).notify(NOTIF_SAVED_ID, n)
    }

    private fun refreshTile() {
        TileService.requestListeningState(
            applicationContext, ComponentName(applicationContext, RecordingTileService::class.java)
        )
    }

    private fun toast(res: Int) {
        handler.post { Toast.makeText(applicationContext, res, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "CaptureCam"

        const val ACTION_START = "com.capturecam.recorder.START"
        const val ACTION_STOP = "com.capturecam.recorder.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.capturecam.recorder.TOGGLE_PAUSE"
        const val ACTION_TOGGLE_FACECAM = "com.capturecam.recorder.TOGGLE_FACECAM"
        const val ACTION_SHOW_BUBBLE = "com.capturecam.recorder.SHOW_BUBBLE"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_DATA = "data"

        private const val CH_RECORDING = "recording"
        private const val CH_SAVED = "saved"
        private const val NOTIF_ID = 1
        private const val NOTIF_SAVED_ID = 2
        private const val COUNTDOWN_SECONDS = 3
        private const val OVERLAY_GONE_DELAY_MS = 300L
        private const val DESTROY_JOIN_MS = 3_000L
        private const val LIMIT_CHECK_MIN_MS = 200L
        private const val LIMIT_CHECK_MAX_MS = 1_000L

        private val notifExecutor = Executors.newSingleThreadExecutor { Thread(it, "cc-notif") }
        @Volatile private var notifGen = 0

        /** Arranca el servicio con el resultado del diálogo de consentimiento de captura. */
        fun start(context: Context, resultCode: Int, data: Intent) {
            context.startForegroundService(
                Intent(context, RecorderService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_DATA, data)
            )
        }

        /** Envía una acción (parar, pausar) a un servicio que ya está en marcha. */
        fun send(context: Context, action: String) {
            context.startService(Intent(context, RecorderService::class.java).setAction(action))
        }

        fun formatTime(ms: Long): String {
            val s = ms / 1000
            return if (s >= 3600) {
                String.format(Locale.US, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
            } else {
                String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
            }
        }
    }
}
