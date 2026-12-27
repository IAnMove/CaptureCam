package com.capturecam.recorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast

/**
 * Actividad transparente que pide los permisos y el consentimiento de captura de pantalla
 * y después arranca el servicio. La usan el botón de la app, el ajuste rápido y la burbuja de control.
 */
class CaptureActivity : Activity() {

    private lateinit var settings: Settings
    private val handler = Handler(Looper.getMainLooper())

    /** Consentimiento recibido pero Android no dejó arrancar el servicio todavía: se reintenta en onResume. */
    private var pendingCode = 0
    private var pendingData: Intent? = null
    /** Ya se llamó a RecorderService.start(); él limpiará capturing al arrancar para no parpadear el botón. */
    private var startedService = false
    private val giveUp = Runnable {
        // La actividad no volvió a primer plano (se eligió grabar otra app): ya no se puede reintentar.
        if (pendingData != null) {
            pendingData = null
            toast(R.string.toast_start_failed)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)

        launchingAtMs = 0L
        if (RecorderState.phase != Phase.IDLE || RecorderState.saving ||
            (savedInstanceState == null && active != null && !active!!.isFinishing)
        ) {
            finish()
            return
        }
        active = this
        RecorderState.capturing(true)
        // Tras una rotación la actividad se recrea y ya hay un diálogo en pantalla.
        if (savedInstanceState != null) return

        val missing = buildList {
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            // El sonido de las apps también exige RECORD_AUDIO, aunque el micrófono no se use.
            if ((settings.mic || settings.appAudio) && !granted(Manifest.permission.RECORD_AUDIO)) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (settings.faceCam && !granted(Manifest.permission.CAMERA)) {
                add(Manifest.permission.CAMERA)
            }
        }
        if (missing.isEmpty()) askConsent() else requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
    }

    override fun onResume() {
        super.onResume()
        val data = pendingData ?: return
        // Ahora la actividad está delante y Android ya deja arrancar el servicio en primer plano.
        pendingData = null
        handler.removeCallbacks(giveUp)
        if (startRecorder(pendingCode, data)) done() else {
            toast(R.string.toast_start_failed)
            finish()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(giveUp)
        if (active === this && !isChangingConfigurations) {
            active = null
            if (!startedService) {
                RecorderState.capturing(false)
                VisibleAnchor.hide()
            }
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        if (requestCode != REQ_PERMISSIONS) return
        fun denied(permission: String) = permissions.indices.any {
            permissions[it] == permission && grantResults[it] != PackageManager.PERMISSION_GRANTED
        }
        if (denied(Manifest.permission.RECORD_AUDIO)) toast(R.string.toast_mic_denied)
        if (denied(Manifest.permission.CAMERA)) toast(R.string.toast_camera_denied)
        // Si deniega las notificaciones, grabar sigue funcionando; solo no verá los controles.
        askConsent()
    }

    private fun askConsent() {
        VisibleAnchor.show(this)
        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            // Por defecto se abre el selector del sistema (una app o pantalla completa);
            // si el usuario elige «Solo pantalla completa», se recuerda y se salta el selector.
            if (settings.captureMode == Settings.CAPTURE_FULL_SCREEN) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
            }
        } else {
            manager.createScreenCaptureIntent()
        }
        try {
            startActivityForResult(intent, REQ_CAPTURE)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir el diálogo de captura", e)
            toast(R.string.toast_error)
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return

        if (resultCode != RESULT_OK || data == null) {
            toast(R.string.toast_no_consent)
            finish()
            return
        }
        if (startRecorder(resultCode, data)) {
            done()
        } else {
            // Algunos Android 15 (Xiaomi) entregan el resultado con la actividad aún en segundo plano y
            // rechazan startForegroundService. Se espera a onResume, que llega justo después.
            pendingCode = resultCode
            pendingData = data
            handler.postDelayed(giveUp, GIVE_UP_MS)
        }
    }

    /** Arranca el servicio. Devuelve false si Android no lo permite ahora (en vez de cerrar la app). */
    private fun startRecorder(resultCode: Int, data: Intent): Boolean = try {
        RecorderService.start(this, resultCode, data)
        startedService = true
        true
    } catch (e: IllegalStateException) {
        // ForegroundServiceStartNotAllowedException hereda de IllegalStateException.
        Log.w(TAG, "Android no dejó arrancar el servicio de grabación", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Android no dejó arrancar el servicio de grabación", e)
        false
    }

    private fun done() {
        // Si el usuario eligió "una sola app", el sistema ya la ha puesto delante y no hay
        // que tocarla. Solo se aparta CaptureCam para que no salga en la grabación.
        MainActivity.sendToBack()
        finish()
    }

    private fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun toast(res: Int) = Toast.makeText(applicationContext, res, Toast.LENGTH_LONG).show()

    companion object {
        private const val TAG = "CaptureCam"
        private const val REQ_PERMISSIONS = 1
        private const val REQ_CAPTURE = 2
        private const val GIVE_UP_MS = 2_000L
        private const val LAUNCH_GUARD_MS = 1_500L

        /** Instancia abierta actualmente (no se toca si se recrea al girar la pantalla). */
        private var active: CaptureActivity? = null
        /** Marca temporal mientras Android crea la actividad, para bloquear dos toques muy seguidos. */
        private var launchingAtMs = 0L

        /** Hay una abierta o abriéndose: no se lanza otra (dos toques, ajuste rápido y botón…). */
        val open: Boolean
            get() = active != null ||
                (launchingAtMs > 0L && SystemClock.elapsedRealtime() - launchingAtMs < LAUNCH_GUARD_MS)

        fun prepareLaunch(context: android.content.Context): Intent? {
            if (open || RecorderState.saving || RecorderState.phase != Phase.IDLE) return null
            launchingAtMs = SystemClock.elapsedRealtime()
            return Intent(context, CaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun clearLaunchGuard() {
            launchingAtMs = 0L
        }

        fun launch(context: android.content.Context) {
            val intent = prepareLaunch(context) ?: return
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                launchingAtMs = 0L
                Log.w(TAG, "No se pudo abrir la captura", e)
            }
        }
    }
}
