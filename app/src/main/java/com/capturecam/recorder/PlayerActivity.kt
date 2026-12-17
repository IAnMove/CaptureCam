package com.capturecam.recorder

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Vista previa de una grabación con acciones para compartirla, abrirla en otra app, comprimirla o borrarla.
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
            if (!prepared) return@setOnClickListener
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
        releasePlayerAsync()
        super.onDestroy()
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
