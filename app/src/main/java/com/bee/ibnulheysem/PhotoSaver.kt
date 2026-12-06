package com.bee.ibnulheysem

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import java.io.OutputStream

/** Fotoğrafları MediaStore üzerinden DCIM/IbnulHeysem klasörüne yazar. İzin gerekmez. */
object PhotoSaver {

    const val FOLDER = "DCIM/IbnulHeysem"

    private fun collection(): Uri =
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun save(resolver: ContentResolver, fileName: String, mime: String, writer: (OutputStream) -> Unit): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection(), values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { writer(it) }
                ?: throw IllegalStateException("Dosya açılamadı")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    fun thumbnail(resolver: ContentResolver, uri: Uri): Bitmap? =
        try {
            resolver.loadThumbnail(uri, Size(240, 240), null)
        } catch (e: Exception) {
            null
        }

    /** Uygulamanın en son kaydettiği JPEG (küçük resim için). */
    fun latestJpeg(resolver: ContentResolver): Uri? {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.MIME_TYPE} = ?"
        val args = arrayOf("$FOLDER%", "image/jpeg")
        return try {
            resolver.query(
                collection(), projection, selection, args,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                if (c.moveToFirst()) Uri.withAppendedPath(collection(), c.getLong(0).toString()) else null
            }
        } catch (e: Exception) {
            null
        }
    }
}
