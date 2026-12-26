package com.capturecam.recorder

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Mantiene viva la app mientras comprime o recorta un vídeo aunque el usuario cambie de app.
 *
 * El trabajo de verdad va en su propio hilo y empieza al momento (no espera a este job). Sin nada más,
 * en Android 14+ la app pasa a «en caché» al salir y el sistema congela su proceso, con lo que la copia se
 * queda a medias. Un job de JobScheduler en marcha evita esa congelación sin servicio en primer plano, así
 * que no hace falta ningún permiso ni declaración nueva en Google Play. El sistema puede pararlo (poca
 * batería, Doze o, si va justo de recursos, a los 10 minutos): entonces se vuelve a programar mientras quede
 * trabajo, y en el peor caso la copia sigue al volver a la app, como antes.
 *
 * Solo se usa desde el hilo principal.
 */
class KeepAliveJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        if (holders == 0) return false
        finishCurrent = { jobFinished(params, false) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        finishCurrent = null
        // true = reprogramar: si aún queda trabajo, que vuelva en cuanto el sistema lo permita.
        return holders > 0
    }

    companion object {
        private const val JOB_ID = 3001

        /** Trabajos en marcha (compresión, recorte). */
        private var holders = 0

        /** Termina el job que está corriendo ahora, si lo hay. */
        private var finishCurrent: (() -> Unit)? = null

        /** Un trabajo empieza: con el primero se programa el job. */
        fun hold(context: Context) {
            holders++
            if (holders > 1) return
            val app = context.applicationContext
            val job = JobInfo.Builder(JOB_ID, ComponentName(app, KeepAliveJob::class.java)).build()
            try {
                if (app.getSystemService(JobScheduler::class.java).schedule(job) != JobScheduler.RESULT_SUCCESS) {
                    Log.w(TAG, "JobScheduler no aceptó el job: la copia sigue solo con la app abierta")
                }
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo programar el job", e)
            }
        }

        /** Un trabajo termina: con el último se suelta el job (o se anula si aún no había empezado). */
        fun release(context: Context) {
            if (holders == 0) return
            holders--
            if (holders > 0) return
            val finish = finishCurrent
            finishCurrent = null
            if (finish != null) {
                runCatching { finish() }
            } else {
                runCatching { context.applicationContext.getSystemService(JobScheduler::class.java).cancel(JOB_ID) }
            }
        }

        private const val TAG = "CaptureCam"
    }
}
