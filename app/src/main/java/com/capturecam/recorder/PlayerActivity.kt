package com.capturecam.recorder

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Vista previa de una grabación con acciones para compartirla, abrirla en otra app, recortarla, guardar un
 * fotograma como imagen, comprimirla o borrarla.
 * Usa SurfaceView + MediaPlayer directo en vez de VideoView para liberar el reproductor fuera del hilo
 * principal: VideoView llama a MediaPlayer.reset()/release() en el hilo principal y causaba ANR en segundo plano.
 */
class PlayerActivity : Activity(), SurfaceHolder.Callback, MediaController.MediaPlayerControl {

    private lateinit var videoContainer: View
    private lateinit var surfaceView: SurfaceView
    private var controller: MediaController? = null
    private var player: MediaPlayer? = null
    private var uri: Uri? = null
    private var prepared = false
    private var playWhenPrepared = true
    private var seekWhenPrepared = 0
    private var videoWidth = 0
    private var videoHeight = 0
    private val compressUi = CompressUi(this) { }
    private val main = Handler(Looper.getMainLooper())

    /** La grabación (nombre, tamaño…), leída en segundo plano al abrir. */
    private var recording: Recording? = null

    private lateinit var bottomBar: View
    private lateinit var trimPanel: View
    private lateinit var sbTrimStart: SeekBar
    private lateinit var sbTrimEnd: SeekBar
    private lateinit var tvTrimStart: TextView
    private lateinit var tvTrimEnd: TextView
    private lateinit var btnTrimSave: View
    /** El panel de recortar está abierto. */
    private var trimming = false
    private var trimDurationMs = 0
    private var trimDialog: AlertDialog? = null
    private var trimMessage: TextView? = null
    private var trimBar: ProgressBar? = null
    /** OnBackInvokedCallback (Android 13+) que cierra el panel de recortar; Any para no cargar la clase antes. */
    private var trimBack: Any? = null
    private var savingFrame = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (uri == null) {
            finish()
            return
        }
        this.uri = uri
        setContentView(R.layout.activity_player)

        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }

        // Los datos se leen en segundo plano: el vídeo empieza a cargar sin esperar.
        Recordings.findAsync(this, uri) { recording ->
            if (isDestroyed) return@findAsync
            this.recording = recording
            findViewById<TextView>(R.id.tvTitle).text = recording?.dateLabel ?: ""
            findViewById<TextView>(R.id.tvMeta).text = recording?.infoLabel(this) ?: ""
        }
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnShare).setOnClickListener { Recordings.share(this, uri) }
        findViewById<View>(R.id.btnOpenWith).setOnClickListener { Recordings.openWith(this, uri) }
        var checkingCompress = false
        findViewById<View>(R.id.btnCompress).setOnClickListener {
            if (checkingCompress) return@setOnClickListener
            checkingCompress = true
            // Se vuelve a leer: el tamaño puede no estar completo si se abrió nada más grabar.
            Recordings.findAsync(this, uri) { current ->
                checkingCompress = false
                if (current != null && !isFinishing && !isDestroyed) {
                    Recordings.confirmCompress(this, current) { pause() }
                }
            }
        }
        findViewById<View>(R.id.btnDelete).setOnClickListener {
            Recordings.confirmDelete(this, uri) { finish() }
        }
        findViewById<View>(R.id.btnFrame).setOnClickListener { saveFrame(uri) }

        bottomBar = findViewById(R.id.bottomBar)
        trimPanel = findViewById(R.id.trimPanel)
        sbTrimStart = findViewById(R.id.sbTrimStart)
        sbTrimEnd = findViewById(R.id.sbTrimEnd)
        tvTrimStart = findViewById(R.id.tvTrimStart)
        tvTrimEnd = findViewById(R.id.tvTrimEnd)
        btnTrimSave = findViewById(R.id.btnTrimSave)
        findViewById<View>(R.id.btnTrim).setOnClickListener { openTrim() }
        findViewById<View>(R.id.btnTrimCancel).setOnClickListener { closeTrim() }
        var checkingTrim = false
        btnTrimSave.setOnClickListener {
            if (checkingTrim || Trimmer.running) return@setOnClickListener
            checkingTrim = true
            val startMs = sbTrimStart.progress.toLong()
            val endMs = sbTrimEnd.progress.toLong()
            // Se vuelve a leer, como al comprimir: el nombre y la carpeta salen de la grabación.
            Recordings.findAsync(this, uri) { current ->
                checkingTrim = false
                if (current != null && !isFinishing && !isDestroyed) startTrim(current, startMs, endMs)
            }
        }
        sbTrimStart.setOnSeekBarChangeListener(trimListener(isStart = true))
        sbTrimEnd.setOnSeekBarChangeListener(trimListener(isStart = false))

        videoContainer = findViewById(R.id.videoContainer)
        surfaceView = findViewById(R.id.video)
        surfaceView.holder.addCallback(this)
        videoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }

        controller = MediaController(this).apply {
            setMediaPlayer(this@PlayerActivity)
            setAnchorView(videoContainer)
            isEnabled = false
        }
        videoContainer.setOnClickListener {
            if (!prepared || trimming) return@setOnClickListener
            controller?.let { if (it.isShowing) it.hide() else it.show() }
        }
    }

    override fun onStart() {
        super.onStart()
        compressUi.attach()
    }

    override fun onStop() {
        compressUi.detach()
        super.onStop()
    }

    override fun onPause() {
        if (prepared) {
            seekWhenPrepared = runCatching { player?.currentPosition ?: seekWhenPrepared }.getOrDefault(seekWhenPrepared)
            runCatching { if (player?.isPlaying == true) player?.pause() }
        }
        playWhenPrepared = false
        controller?.hide()
        super.onPause()
    }

    override fun onDestroy() {
        controller?.hide()
        interceptBack(false)
        trimDialog?.let { runCatching { it.dismiss() } }
        trimDialog = null
        releasePlayerAsync()
        super.onDestroy()
    }

    // Hace falta además de interceptBack(): sin android:enableOnBackInvokedCallback en el manifiesto, Android
    // 11 a 15 sigue llamando a onBackPressed (e ignora el OnBackInvokedCallback); con targetSdk 36, Android 16+
    // usa el OnBackInvokedCallback y ya no llama a esto. No borrar ninguno de los dos.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (trimming) closeTrim() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ------------------------------------------------------------------ recortar

    /** Abre el panel de recortar en lugar de los botones de abajo, con el vídeo en pausa. */
    private fun openTrim() {
        if (trimming || Trimmer.running) return
        val duration = getDuration()
        if (!prepared || duration < 2 * Rules.MIN_TRIM_MS) {
            if (prepared) Toast.makeText(this, R.string.trim_too_short, Toast.LENGTH_SHORT).show()
            return
        }
        pause()
        controller?.hide()
        trimDurationMs = duration
        sbTrimStart.max = duration
        sbTrimEnd.max = duration
        sbTrimStart.progress = 0
        sbTrimEnd.progress = duration
        renderTrim()
        bottomBar.visibility = View.GONE
        trimPanel.visibility = View.VISIBLE
        trimming = true
        interceptBack(true)
    }

    private fun closeTrim() {
        if (!trimming) return
        trimming = false
        interceptBack(false)
        trimPanel.visibility = View.GONE
        bottomBar.visibility = View.VISIBLE
    }

    private fun trimListener(isStart: Boolean) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser) return
            val value = if (isStart) {
                Rules.clampTrimStart(progress, sbTrimEnd.progress)
            } else {
                Rules.clampTrimEnd(sbTrimStart.progress, progress, trimDurationMs)
            }
            if (value != progress) bar.progress = value
            // El inicio se enseña donde de verdad empezará la copia (el fotograma clave anterior);
            // el fin, en el fotograma exacto.
            previewAt(value, if (isStart) MediaPlayer.SEEK_PREVIOUS_SYNC else MediaPlayer.SEEK_CLOSEST)
            renderTrim()
        }

        override fun onStartTrackingTouch(bar: SeekBar) = Unit
        override fun onStopTrackingTouch(bar: SeekBar) = Unit
    }

    private fun previewAt(ms: Int, mode: Int) {
        seekWhenPrepared = ms
        if (prepared) runCatching { player?.seekTo(ms.toLong(), mode) }
    }

    private fun renderTrim() {
        val start = sbTrimStart.progress
        val end = sbTrimEnd.progress
        tvTrimStart.text = getString(R.string.trim_start, RecorderService.formatTime(start.toLong()))
        tvTrimEnd.text = getString(R.string.trim_end, RecorderService.formatTime(end.toLong()))
        val changes = Rules.trimChangesSomething(start, end, trimDurationMs)
        btnTrimSave.isEnabled = changes
        btnTrimSave.alpha = if (changes) 1f else 0.4f
    }

    private fun startTrim(rec: Recording, startMs: Long, endMs: Long) {
        closeTrim()
        showTrimProgress()
        Trimmer.start(this, rec, startMs, endMs,
            onProgress = { percent ->
                trimMessage?.text = getString(R.string.trim_progress, percent)
                trimBar?.progress = percent
            },
            onDone = { result -> trimFinished(result) })
    }

    private fun showTrimProgress() {
        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val text = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER_HORIZONTAL
            text = getString(R.string.trim_progress, 0)
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(text, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = pad / 2 })
        }
        trimMessage = text
        trimBar = bar
        // No se recodifica: suele tardar unos segundos, así que no hace falta botón de cancelar.
        trimDialog = AlertDialog.Builder(this).setView(content).setCancelable(false).show()
    }

    private fun trimFinished(result: Trimmer.Result?) {
        trimDialog?.let { runCatching { it.dismiss() } }
        trimDialog = null
        trimMessage = null
        trimBar = null
        if (isFinishing || isDestroyed) {
            // Se cerró el reproductor mientras tanto: basta un aviso.
            Toast.makeText(applicationContext,
                if (result != null) R.string.trim_done_title else R.string.trim_failed, Toast.LENGTH_LONG).show()
            return
        }
        if (result == null) {
            Toast.makeText(this, R.string.trim_failed, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.trim_done_title)
            .setMessage(RecorderService.formatTime(result.durationMs) + " · " +
                Formatter.formatShortFileSize(this, result.sizeBytes))
            .setNegativeButton(android.R.string.ok, null)
            .setPositiveButton(R.string.trim_open) { _, _ ->
                startActivity(PlayerActivity.intent(this, result.uri))
            }
            .show()
    }

    /** Con el panel abierto, «atrás» lo cierra en vez de salir del reproductor (Android 13+). */
    private fun interceptBack(on: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        if (on) {
            if (trimBack != null) return
            val callback = OnBackInvokedCallback { closeTrim() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            trimBack = callback
        } else {
            val callback = trimBack as? OnBackInvokedCallback ?: return
            trimBack = null
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
        }
    }

    // ------------------------------------------------------------- fotograma

    /** Guarda como imagen el fotograma que se ve ahora (con el vídeo en pausa). */
    private fun saveFrame(source: Uri) {
        if (savingFrame) return
        savingFrame = true
        pause()
        val positionMs = getCurrentPosition().toLong()
        val name = recording?.name.orEmpty()
        val app = applicationContext
        Thread({
            val saved = Frames.save(app, source, name, positionMs) != null
            main.post {
                savingFrame = false
                Toast.makeText(app, if (saved) R.string.frame_saved else R.string.frame_failed, Toast.LENGTH_LONG).show()
            }
        }, "cc-frame").start()
    }

    // -------------------------------------------------------- SurfaceHolder.Callback

    override fun surfaceCreated(holder: SurfaceHolder) {
        val target = uri ?: return
        releasePlayerAsync()
        val mp = MediaPlayer()
        player = mp
        prepared = false
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            mp.setDisplay(holder)
            mp.setScreenOnWhilePlaying(true)
            mp.setDataSource(this, target)
            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoWidth = w
                videoHeight = h
                fitVideo()
            }
            mp.setOnPreparedListener { ready ->
                if (ready !== player || isFinishing || isDestroyed) return@setOnPreparedListener
                prepared = true
                videoWidth = ready.videoWidth
                videoHeight = ready.videoHeight
                fitVideo()
                if (seekWhenPrepared > 0) runCatching { ready.seekTo(seekWhenPrepared) }
                if (playWhenPrepared) runCatching { ready.start() }
                controller?.isEnabled = true
            }
            mp.setOnErrorListener { failed, _, _ ->
                if (failed !== player) return@setOnErrorListener true
                Toast.makeText(this, R.string.toast_play_failed, Toast.LENGTH_SHORT).show()
                releasePlayerAsync()
                true
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            Toast.makeText(this, R.string.toast_play_failed, Toast.LENGTH_SHORT).show()
            releasePlayerAsync()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (prepared) {
            seekWhenPrepared = runCatching { player?.currentPosition ?: seekWhenPrepared }.getOrDefault(seekWhenPrepared)
        }
        controller?.hide()
        releasePlayerAsync()
    }

    private fun releasePlayerAsync() {
        val mp = player ?: return
        player = null
        prepared = false
        controller?.isEnabled = false
        // MediaPlayer.reset()/release() hace Binder síncrono con mediaserver: en hilo aparte evita ANR.
        playerExecutor.execute {
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
    }

    private fun fitVideo() {
        val cw = videoContainer.width
        val ch = videoContainer.height
        if (cw <= 0 || ch <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val scale = minOf(cw.toFloat() / videoWidth, ch.toFloat() / videoHeight)
        val targetW = (videoWidth * scale).toInt().coerceAtLeast(1)
        val targetH = (videoHeight * scale).toInt().coerceAtLeast(1)
        val lp = surfaceView.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            surfaceView.layoutParams = lp
        }
    }

    // --------------------------------------------------- MediaController.MediaPlayerControl

    override fun start() {
        playWhenPrepared = true
        if (prepared) runCatching { player?.start() }
    }

    override fun pause() {
        playWhenPrepared = false
        if (prepared) runCatching { player?.pause() }
    }

    override fun getDuration(): Int =
        if (prepared) runCatching { player?.duration ?: 0 }.getOrDefault(0) else 0

    override fun getCurrentPosition(): Int =
        if (prepared) runCatching { player?.currentPosition ?: 0 }.getOrDefault(0) else seekWhenPrepared

    override fun seekTo(pos: Int) {
        seekWhenPrepared = pos
        if (prepared) runCatching { player?.seekTo(pos) }
    }

    override fun isPlaying(): Boolean =
        if (prepared) runCatching { player?.isPlaying == true }.getOrDefault(false) else false

    override fun getBufferPercentage(): Int = 100
    override fun canPause(): Boolean = true
    override fun canSeekBackward(): Boolean = true
    override fun canSeekForward(): Boolean = true
    override fun getAudioSessionId(): Int =
        if (prepared) runCatching { player?.audioSessionId ?: 0 }.getOrDefault(0) else 0

    companion object {
        private val playerExecutor = Executors.newSingleThreadExecutor { Thread(it, "cc-player") }

        fun intent(context: Context, uri: Uri): Intent =
            Intent(context, PlayerActivity::class.java).setData(uri)
    }
}
