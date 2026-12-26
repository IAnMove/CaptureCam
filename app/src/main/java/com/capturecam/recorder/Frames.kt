package com.capturecam.recorder

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log

/** Guarda un fotograma de una grabación como imagen PNG en Imágenes/CaptureCam. */
object Frames {
    /** Carpeta de las imágenes, tal como se le enseña al usuario. */
    val FOLDER = Environment.DIRECTORY_PICTURES + "/CaptureCam"

    /**
     * El fotograma exacto en [positionMs] (no el fotograma clave más cercano), a tamaño completo y sin
     * pérdida: es una captura de pantalla con texto. Bloquea: llamar fuera del hilo principal.
     * Devuelve la URI de la imagen o null si no se pudo.
     */
    fun save(context: Context, source: Uri, recordingName: String, positionMs: Long): Uri? {
        val bitmap = frameAt(context, source, positionMs) ?: return null
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, Rules.frameName(recordingName, positionMs))
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        var uri: Uri? = null
        var kept = false
        try {
            val target = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            uri = target
            val written = resolver.openOutputStream(target)?.use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            } == true
            if (!written) error("No se pudo escribir la imagen")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(target, done, null, null) <= 0) error("MediaStore no publicó la imagen")
            kept = true
            return target
        } catch (e: Exception) {
            Log.e("CaptureCam", "No se pudo guardar el fotograma", e)
            return null
        } finally {
            // Si algo falló a medias, no se deja un archivo vacío o pendiente.
            if (!kept) uri?.let { runCatching { resolver.delete(it, null, null) } }
            bitmap.recycle()
        }
    }

    private fun frameAt(context: Context, source: Uri, positionMs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, source)
            retriever.getFrameAtTime(positionMs.coerceAtLeast(0) * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (e: Exception) {
            Log.w("CaptureCam", "No se pudo leer el fotograma", e)
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
