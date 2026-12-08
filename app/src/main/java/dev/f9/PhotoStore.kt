package dev.f9

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.time.LocalDateTime

/** Where F9's photos go: DCIM/Camera through MediaStore, like the phone's other cameras, so the
 *  gallery (G9) and every app see them at once. Needs no permission for photos F9 adds itself. */
object PhotoStore {

    private val FOLDER = Environment.DIRECTORY_DCIM + "/Camera"

    /** Saves [jpeg] and returns its MediaStore URI, or null when Android refused. Blocking. */
    fun save(context: Context, jpeg: ByteArray, width: Int, height: Int, at: LocalDateTime = LocalDateTime.now()): Uri? {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, CameraMath.fileName(at))
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.WIDTH, width)
            put(MediaStore.MediaColumns.HEIGHT, height)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return null
        return try {
            resolver.openOutputStream(uri)!!.use { it.write(jpeg) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            Log.w("F9", "saving the photo: $e")
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /** Writes [jpeg] to the [uri] another app handed over to receive a photo (EXTRA_OUTPUT).
     *  Blocking; false when it couldn't. */
    fun writeTo(context: Context, uri: Uri, jpeg: ByteArray): Boolean = try {
        context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(jpeg) }
        true
    } catch (e: Exception) {
        Log.w("F9", "writing the photo for the other app: $e")
        false
    }

    /** The newest photo F9 put in DCIM/Camera, for "0" after a restart. Blocking. */
    fun newest(context: Context): Uri? {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return runCatching {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
                arrayOf("$FOLDER/", context.packageName),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(collection, c.getLong(0)) else null }
        }.getOrNull()
    }
}
