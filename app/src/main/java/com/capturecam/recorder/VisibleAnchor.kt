package com.capturecam.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Ventana transparente de un píxel que mantiene a CaptureCam «visible» desde el diálogo de Android hasta que
 * arranca la grabación. Al grabar una sola app, Android la pone delante antes de avisarnos, y a una app que ya
 * no se ve no le deja usar la cámara ni el micrófono: se grababa sin cara según quién llegase antes.
 *
 * Necesita "Aparecer encima" (la burbuja también); sin ese permiso no hace nada. Siempre en el hilo principal.
 */
object VisibleAnchor {
    private const val TAG = "CaptureCam"
    private var view: View? = null

    @SuppressLint("RtlHardcoded")
    fun show(context: Context) {
        if (view != null || !android.provider.Settings.canDrawOverlays(context)) return
        val app = context.applicationContext
        val v = View(app)
        val params = WindowManager.LayoutParams(
            1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }
        try {
            app.getSystemService(WindowManager::class.java).addView(v, params)
            view = v
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo mostrar el punto de anclaje", e)
        }
    }

    fun hide() {
        val v = view ?: return
        view = null
        runCatching { v.context.getSystemService(WindowManager::class.java).removeViewImmediate(v) }
    }
}
