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
    const val LOG_FOLDER = "Download/IbnulHeysem"

    private fun collection(): Uri =
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /**
     * [writer] dosyayı yazar; [after] dosya henüz "bekliyor" durumundayken çalışır (ör. EXIF eklemek için).
     */
    fun save(
        resolver: ContentResolver,
        fileName: String,
        mime: String,
        after: ((Uri) -> Unit)? = null,
        writer: (OutputStream) -> Unit,
    ): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.Images.ImageColumns.DATE_TAKEN, System.currentTimeMillis())
        }
        val uri = resolver.insert(collection(), values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { writer(it) }
                ?: throw IllegalStateException("Dosya açılamadı")
            after?.let { try { it(uri) } catch (_: Exception) {} }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    /** Hata günlüğünü İndirilenler/IbnulHeysem klasörüne yazar (telefona bağlanmadan hata görebilmek için). */
    fun saveText(resolver: ContentResolver, fileName: String, text: String): Uri? = try {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, LOG_FOLDER)
        }
        resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)?.also { uri ->
            resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
        }
    } catch (e: Exception) {
        null
    }

    /** Deneme görüntüsünü (ör. portre derinlik haritası) İndirilenler/IbnulHeysem klasörüne PNG olarak yazar. */
    fun saveDownloadImage(resolver: ContentResolver, fileName: String, bmp: Bitmap): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, LOG_FOLDER)
        }
        val uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                ?: throw IllegalStateException("Dosya açılamadı")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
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
