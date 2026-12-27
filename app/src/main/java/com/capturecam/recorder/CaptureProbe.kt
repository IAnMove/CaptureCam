package com.capturecam.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * Averigua si se está capturando la pantalla completa o una sola app, que Android no lo dice. Enseña un
 * momento un cuadrito de dos colores seguidos: si los dos aparecen en la imagen capturada, es la pantalla
 * completa; si no, es una sola app. Si se equivocase, la cara se pintaría justo encima de la burbuja. Va antes de empezar a grabar, así que nunca sale en el vídeo.
 *
 * Todo en el hilo principal. [onResult] recibe true si es una sola app.
 */
class CaptureProbe(
    context: Context,
    private val compositor: FaceCompositor,
    private val videoWidth: Int,
    private val videoHeight: Int,
    private val onResult: (Boolean) -> Unit,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(context.mainLooper)
    private val side = (SIDE_DP * context.resources.displayMetrics.density).roundToInt()
    private val view = View(context)
    private var step = 0
    private var done = false
    /** Si se vio el primer color pero no el segundo a tiempo, también es la pantalla completa. */
    private val timeout = Runnable { finish(step == 0) }

    @SuppressLint("RtlHardcoded")
    fun start() {
        val screen = windowManager.maximumWindowMetrics.bounds
        val params = WindowManager.LayoutParams(
            side, side,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = (screen.width() - side) / 2
            y = (screen.height() - side) / 2
            windowAnimations = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        view.setBackgroundColor(COLORS[0])
        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            // Sin "Aparecer encima" tampoco hay burbuja: da igual el modo, no se pinta ninguna cara.
            Log.w(TAG, "No se pudo comprobar qué se graba", e)
            finish(false)
            return
        }
        handler.postDelayed(timeout, TIMEOUT_MS)
        look()
    }

    fun cancel() {
        done = true
        clean()
    }

    /** La pantalla completa queda centrada en el vídeo, así que su centro es siempre el del vídeo. */
    private fun look() {
        compositor.probe(0.5f, 0.5f, COLORS[step]) { handler.post { seen() } }
    }

    private fun seen() {
        if (done) return
        if (++step == COLORS.size) {
            finish(false)
            return
        }
        view.setBackgroundColor(COLORS[step])
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, TIMEOUT_MS)
        look()
    }

    private fun finish(singleApp: Boolean) {
        if (done) return
        done = true
        clean()
        Log.i(TAG, "Se graba ${if (singleApp) "una sola app" else "la pantalla completa"} (${videoWidth}x$videoHeight)")
        // Un respiro para que el cuadrito ya no esté en el primer fotograma.
        handler.postDelayed({ onResult(singleApp) }, GONE_DELAY_MS)
    }

    private fun clean() {
        handler.removeCallbacks(timeout)
        runCatching { windowManager.removeViewImmediate(view) }
    }

    companion object {
        private const val TAG = "CaptureCam"
        private const val SIDE_DP = 20
        private const val TIMEOUT_MS = 1_400L
        private const val GONE_DELAY_MS = 120L
        private val COLORS = intArrayOf(0xFFFF00FF.toInt(), 0xFF00FF00.toInt())
    }
}
