package com.capturecam.recorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.lang.ref.WeakReference

class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var btnRecord: ImageButton
    private lateinit var btnPause: Button
    private lateinit var tvTimer: TextView
    private lateinit var tvState: TextView
    private lateinit var tvCaptureMode: TextView
    private lateinit var tvSummary: TextView
    private lateinit var tvSavedIn: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var btnAll: View
    private lateinit var recentGrid: LinearLayout
    private lateinit var settingsViews: List<View>
    private lateinit var spCaptureMode: Spinner
    private lateinit var swFaceCam: Switch
    private lateinit var swControlBubble: Switch
    private lateinit var swHideBubble: Switch
    private lateinit var rateCard: View

    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var syncingSwitches = false
    private val compressUi = CompressUi(this) { renderRecents() }
    private var recentsRetries = 0
    private var recentsGeneration = 0
    private val recentsRetry = Runnable { renderRecents() }
    private val ticker = object : Runnable {
        override fun run() {
            render()
            if (RecorderState.phase == Phase.RECORDING) handler.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = Settings(this)
        instance = WeakReference(this)

        // Con targetSdk 35+ la app va de borde a borde: hay que respetar las barras del sistema.
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }

        btnRecord = findViewById(R.id.btnRecord)
        btnPause = findViewById(R.id.btnPause)
        tvTimer = findViewById(R.id.tvTimer)
        tvState = findViewById(R.id.tvState)
        tvCaptureMode = findViewById(R.id.tvCaptureMode)
        tvSummary = findViewById(R.id.tvSummary)
        tvSavedIn = findViewById(R.id.tvSavedIn)
        tvEmpty = findViewById(R.id.tvEmpty)
        btnAll = findViewById(R.id.btnAll)
        recentGrid = findViewById(R.id.recentGrid)

        btnRecord.setOnClickListener {
            if (RecorderState.saving) return@setOnClickListener
            if (RecorderState.phase == Phase.IDLE) {
                startRecordingFlow()
            } else {
                RecorderService.send(this, RecorderService.ACTION_STOP)
            }
        }
        btnPause.setOnClickListener {
            RecorderService.send(this, RecorderService.ACTION_TOGGLE_PAUSE)
        }
        btnAll.setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }

        // Sugerencia de valorar la app: sale una sola vez (ver maybeShowRateHint) y se quita con cualquiera
        // de sus dos botones. Al girar la pantalla se conserva si estaba a la vista.
        rateCard = findViewById(R.id.rateCard)
        if (savedInstanceState?.getBoolean(STATE_RATE_CARD) == true) rateCard.visibility = View.VISIBLE
        findViewById<View>(R.id.btnRateNow).setOnClickListener {
            rateCard.visibility = View.GONE
            PlayStore.open(this)
        }
        findViewById<View>(R.id.btnRateLater).setOnClickListener { rateCard.visibility = View.GONE }
        findViewById<View>(R.id.tvAbout).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }

        val spResolution = bindSpinner(R.id.spResolution, R.array.resolution_labels,
            settings.resolution) { settings.resolution = it }
        val spFps = bindSpinner(R.id.spFps, R.array.fps_labels,
            settings.fps) { settings.fps = it }
        val spQuality = bindSpinner(R.id.spQuality, R.array.quality_labels,
            settings.quality) { settings.quality = it }
        val spOrientation = bindSpinner(R.id.spOrientation, R.array.orientation_labels,
            settings.orientation) { settings.orientation = it }
        val spStorage = bindSpinner(R.id.spStorage, R.array.storage_labels,
            settings.storage) { settings.storage = it }

        val swMic = findViewById<Switch>(R.id.swMic).apply {
            isChecked = settings.mic
            setOnCheckedChangeListener { _, checked -> settings.mic = checked }
        }
        val swAppAudio = findViewById<Switch>(R.id.swAppAudio).apply {
            isChecked = settings.appAudio
            setOnCheckedChangeListener { _, checked -> settings.appAudio = checked }
        }
        val swCountdown = findViewById<Switch>(R.id.swCountdown).apply {
            isChecked = settings.countdown
            setOnCheckedChangeListener { _, checked ->
                settings.countdown = checked
                if (checked && !canDrawOverlay()) askOverlayPermission(onSkip = null)
            }
        }
        val spMaxDuration = bindSpinner(R.id.spMaxDuration, R.array.max_duration_labels,
            settings.maxDuration) { settings.maxDuration = it }
        val swStopScreenOff = findViewById<Switch>(R.id.swStopScreenOff).apply {
            isChecked = settings.stopOnScreenOff
            setOnCheckedChangeListener { _, checked -> settings.stopOnScreenOff = checked }
        }
        swFaceCam = findViewById<Switch>(R.id.swFaceCam).apply {
            isChecked = settings.faceCam
            setOnCheckedChangeListener { _, checked ->
                if (syncingSwitches) return@setOnCheckedChangeListener
                settings.faceCam = checked
                if (!checked) return@setOnCheckedChangeListener
                // Primero la cámara (diálogo del sistema) y después, si falta, "Aparecer encima".
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
                } else if (!canDrawOverlay()) {
                    askFaceCamOverlay(onSkip = null)
                }
            }
        }
        // Qué grabar (preguntar app/pantalla o solo pantalla completa): solo Android 14+. Se recuerda la elección.
        spCaptureMode = bindSpinner(R.id.spCaptureMode, R.array.capture_mode_labels,
            settings.captureMode) {
            settings.captureMode = it
            renderCaptureMode()
        }
        if (android.os.Build.VERSION.SDK_INT < 34) {
            findViewById<View>(R.id.rowCaptureMode).visibility = View.GONE
        } else {
            tvCaptureMode.setOnClickListener { chooseCaptureMode() }
        }

        swControlBubble = findViewById<Switch>(R.id.swControlBubble).apply {
            isChecked = settings.controlBubble
            setOnCheckedChangeListener { _, checked ->
                if (syncingSwitches) return@setOnCheckedChangeListener
                settings.controlBubble = checked
                renderBubbleOptions()
                if (!checked) {
                    BubbleService.stop(this@MainActivity)
                } else if (canDrawOverlay()) {
                    BubbleService.refresh(this@MainActivity)
                } else {
                    askBubbleOverlay()
                }
            }
        }
        swHideBubble = findViewById<Switch>(R.id.swHideBubble).apply {
            isChecked = settings.hideBubble
            setOnCheckedChangeListener { _, checked -> settings.hideBubble = checked }
        }
        renderBubbleOptions()
        // Hasta que llegue la lista no se dice "no hay grabaciones".
        tvEmpty.visibility = View.GONE

        settingsViews = listOf(spCaptureMode, spResolution, spFps, spQuality, spOrientation, spStorage,
            swAppAudio, swMic, swCountdown, spMaxDuration, swStopScreenOff, swFaceCam, swHideBubble)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        if (requestCode != REQ_CAMERA) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (!canDrawOverlay()) askFaceCamOverlay(onSkip = null)
        } else {
            // Sin cámara la opción no sirve: se vuelve a apagar para que no engañe.
            swFaceCam.isChecked = false
            Toast.makeText(this, R.string.toast_camera_denied, Toast.LENGTH_LONG).show()
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        RecorderState.listener = {
            render()
            handler.removeCallbacks(ticker)
            if (RecorderState.phase == Phase.RECORDING) handler.post(ticker)
            // Al terminar una grabación aparece en Recientes.
            if (RecorderState.phase == Phase.IDLE) {
                recentsRetries = 0
                renderRecents()
                maybeShowRateHint()
            }
        }
        compressUi.attach()
    }

    override fun onResume() {
        super.onResume()
        // Puede haberse cerrado desde el propio botón, o volver de los ajustes de "Aparecer encima":
        // sin el permiso, el botón no puede existir y el interruptor se apaga.
        if (settings.controlBubble && !canDrawOverlay()) settings.controlBubble = false
        syncSwitches()
        if (settings.controlBubble) BubbleService.refresh(this) else BubbleService.stop(this)
        render()
        renderRecents()
        maybeShowRateHint()
        handler.removeCallbacks(ticker)
        if (RecorderState.phase == Phase.RECORDING) handler.post(ticker)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_RATE_CARD, rateCard.visibility == View.VISIBLE)
    }

    override fun onStop() {
        started = false
        RecorderState.listener = null
        compressUi.detach()
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(recentsRetry)
        super.onStop()
    }

    override fun onDestroy() {
        if (instance?.get() === this) instance = null
        super.onDestroy()
    }

    private fun canDrawOverlay() = android.provider.Settings.canDrawOverlays(this)

    /**
     * Tras la tercera grabación guardada sugiere, una sola vez y sin diálogo, valorar la app en Google Play.
     * Se marca como enseñada en cuanto aparece, aunque el usuario no la toque.
     */
    private fun maybeShowRateHint() {
        if (RecorderState.phase != Phase.IDLE || RecorderState.saving) return
        if (!Rules.shouldShowRateHint(settings.savedCount, settings.rateHintShown)) return
        settings.rateHintShown = true
        rateCard.visibility = View.VISIBLE
    }

    /** Empieza el flujo de grabación; la primera vez, antes explica el permiso de la cuenta atrás. */
    private fun startRecordingFlow() {
        // Con la burbuja activada se recuerda el permiso cada vez: sin él la cara no sale en el vídeo.
        if (settings.faceCam && !canDrawOverlay()) {
            askFaceCamOverlay(onSkip = { CaptureActivity.launch(this) })
            return
        }
        if (settings.countdown && !canDrawOverlay() && !settings.overlayPrompted) {
            settings.overlayPrompted = true
            askOverlayPermission(onSkip = { CaptureActivity.launch(this) })
        } else {
            CaptureActivity.launch(this)
        }
    }

    private fun askOverlayPermission(onSkip: (() -> Unit)?) {
        AlertDialog.Builder(this)
            .setTitle(R.string.overlay_title)
            .setMessage(R.string.overlay_message)
            .setPositiveButton(R.string.overlay_grant) { _, _ ->
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            .setNegativeButton(R.string.overlay_skip) { _, _ -> onSkip?.invoke() }
            .setOnCancelListener { onSkip?.invoke() }
            .show()
    }

    /** "Ocultar al grabar" solo tiene sentido con el botón flotante activado. */
    private fun renderBubbleOptions() {
        val visibility = if (settings.controlBubble) View.VISIBLE else View.GONE
        findViewById<View>(R.id.rowHideBubble).visibility = visibility
        findViewById<View>(R.id.tvHideBubbleHint).visibility = visibility
    }

    private fun askBubbleOverlay() {
        AlertDialog.Builder(this)
            .setTitle(R.string.bubble_overlay_title)
            .setMessage(R.string.bubble_overlay_message)
            .setPositiveButton(R.string.overlay_grant) { _, _ ->
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            // Sin el permiso el botón no puede existir: se apaga el interruptor para que no engañe.
            .setNegativeButton(R.string.overlay_skip) { _, _ -> swControlBubble.isChecked = false }
            .setOnCancelListener { swControlBubble.isChecked = false }
            .show()
    }

    private fun askFaceCamOverlay(onSkip: (() -> Unit)?) {
        AlertDialog.Builder(this)
            .setTitle(R.string.face_cam_overlay_title)
            .setMessage(R.string.face_cam_overlay_message)
            .setPositiveButton(R.string.overlay_grant) { _, _ ->
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            .setNegativeButton(R.string.overlay_skip) { _, _ -> onSkip?.invoke() }
            .setOnCancelListener { onSkip?.invoke() }
            .show()
    }

    private fun bindSpinner(
        id: Int, labels: Int, selected: Int, onSelected: (Int) -> Unit
    ): Spinner {
        val spinner = findViewById<Spinner>(id)
        spinner.adapter = ArrayAdapter.createFromResource(
            this, labels, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinner.setSelection(selected, false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, rowId: Long) {
                onSelected(pos)
                renderSummary()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        return spinner
    }

    /** Refleja cambios hechos fuera de esta pantalla (cámara desde la notificación, cierre del botón flotante). */
    private fun syncSwitches() {
        syncingSwitches = true
        if (swFaceCam.isChecked != settings.faceCam) swFaceCam.isChecked = settings.faceCam
        if (swControlBubble.isChecked != settings.controlBubble) {
            swControlBubble.isChecked = settings.controlBubble
            renderBubbleOptions()
        }
        syncingSwitches = false
    }

    /** Pinta el estado actual de la grabación. */
    private fun render() {
        val phase = RecorderState.phase
        val idle = phase == Phase.IDLE
        val saving = RecorderState.saving

        btnRecord.isEnabled = !saving
        btnRecord.alpha = if (saving) 0.5f else 1f
        btnRecord.setImageResource(if (idle) R.drawable.ic_record else R.drawable.ic_stop)
        btnRecord.contentDescription = getString(if (idle) R.string.btn_record else R.string.btn_stop)

        tvTimer.text = RecorderService.formatTime(RecorderState.elapsedMs())
        tvState.text = when (phase) {
            Phase.IDLE -> getString(R.string.state_idle)
            Phase.COUNTDOWN -> RecorderState.countdownLeft.let {
                if (it > 0) getString(R.string.notif_countdown_title, it) else getString(R.string.state_countdown)
            }
            Phase.RECORDING -> getString(R.string.state_recording)
            Phase.PAUSED -> getString(R.string.state_paused)
        }

        val canPause = phase == Phase.RECORDING || phase == Phase.PAUSED
        btnPause.visibility = if (canPause) View.VISIBLE else View.GONE
        btnPause.setText(if (phase == Phase.PAUSED) R.string.btn_resume else R.string.btn_pause)

        val showCaptureMode = android.os.Build.VERSION.SDK_INT >= 34 && idle
        tvCaptureMode.visibility = if (showCaptureMode) View.VISIBLE else View.GONE
        tvCaptureMode.isEnabled = !saving
        if (showCaptureMode) renderCaptureMode()

        settingsViews.forEach { it.isEnabled = idle && !saving }
        syncSwitches()
        renderSummary()
    }

    /** Muestra bajo «Listo para grabar» el modo recordado en Android 14+ y permite cambiarlo con un toque. */
    private fun renderCaptureMode() {
        val labels = resources.getStringArray(R.array.capture_mode_labels)
        val label = labels.getOrElse(settings.captureMode) { labels[0] }
        tvCaptureMode.text = getString(R.string.capture_mode_banner, label)
    }

    private fun chooseCaptureMode() {
        AlertDialog.Builder(this)
            .setTitle(R.string.setting_capture_mode)
            .setSingleChoiceItems(R.array.capture_mode_labels, settings.captureMode) { dialog, which ->
                settings.captureMode = which
                spCaptureMode.setSelection(which, false)
                renderCaptureMode()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /** Muestra la resolución real con la que se grabará y la carpeta de destino. */
    private fun renderSummary() {
        val video = settings.videoParams(this)
        tvSummary.text = getString(R.string.summary_resolution, video.width, video.height)
        tvSavedIn.setText(
            if (settings.storage == 1) R.string.saved_in_downloads else R.string.saved_in_movies
        )
    }

    /** Pide la lista en segundo plano y la pinta al llegar. */
    private fun renderRecents() {
        val generation = ++recentsGeneration
        Recordings.listAsync(this) { recordings ->
            // Solo cuenta la última petición, y nunca con la actividad ya cerrada.
            if (generation == recentsGeneration && !isDestroyed) showRecents(recordings)
        }
    }

    /** Hasta 6 grabaciones recientes en filas de 3. */
    private fun showRecents(recordings: List<Recording>) {
        // Si la que acaba de terminar todavía no sale en el listado de MediaStore, se vuelve a mirar enseguida.
        handler.removeCallbacks(recentsRetry)
        if (RecorderState.lastSaved != null && recentsRetries++ < MAX_RECENTS_RETRIES) {
            handler.postDelayed(recentsRetry, RECENTS_RETRY_MS)
        }
        recentGrid.removeAllViews()
        tvEmpty.visibility = if (recordings.isEmpty()) View.VISIBLE else View.GONE
        btnAll.visibility = if (recordings.isEmpty()) View.GONE else View.VISIBLE

        val gap = (6 * resources.displayMetrics.density).toInt()
        recordings.take(RECENT_COUNT).chunked(COLUMNS).forEachIndexed { rowIndex, rowItems ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (col in 0 until COLUMNS) {
                val cell = rowItems.getOrNull(col)?.let { recording ->
                    RecordingCell.bind(this, row, null, recording).apply {
                        setOnClickListener { startActivity(PlayerActivity.intent(this@MainActivity, recording.uri)) }
                        setOnLongClickListener {
                            Recordings.showActions(this@MainActivity, recording) { renderRecents() }
                            true
                        }
                    }
                } ?: View(this) // hueco para que la última fila mantenga el ancho de las celdas
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (col > 0) marginStart = gap })
            }
            recentGrid.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (rowIndex > 0) topMargin = gap })
        }
    }

    companion object {
        private const val COLUMNS = 3
        private const val RECENT_COUNT = 6
        private const val RECENTS_RETRY_MS = 500L
        private const val MAX_RECENTS_RETRIES = 10
        private const val REQ_CAMERA = 10
        private const val STATE_RATE_CARD = "rate_card"

        private var instance: WeakReference<MainActivity>? = null

        /**
         * Aparta la ventana de CaptureCam para que no salga en la grabación. Si la app a grabar ya
         * está delante (una sola app elegida en el diálogo), mover nuestra tarea al fondo no cambia
         * nada de lo que se ve; si CaptureCam estaba delante, deja ver lo que había debajo.
         */
        fun sendToBack() {
            // Solo si se ve: mover al fondo una tarea que Android está deteniendo o arrancando provocaba
            // "Can't start activity that is not stopped" en algunos Android 15-17.
            val activity = instance?.get() ?: return
            if (activity.started && !activity.isFinishing) activity.moveTaskToBack(true)
        }
    }
}
