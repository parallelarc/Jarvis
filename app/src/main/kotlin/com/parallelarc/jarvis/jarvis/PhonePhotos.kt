package com.parallelarc.jarvis.jarvis

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Build
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import org.json.JSONArray
import org.json.JSONObject

internal val photoPermission: String
    get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

internal data class PhonePhoto(
    val volume: String, val id: Long, val generation: Long, val takenAt: Long, val screenshot: Boolean,
) {
    val key get() = "phone:$volume:$id:$generation"

    fun metadata(): JSONObject = JSONObject().put("photoId", key).put("takenAt", takenAt).put("screenshot", screenshot)
}

internal fun phonePhotoTime(taken: Long, addedSeconds: Long) = if (taken > 0) taken else addedSeconds * 1000L

internal fun isScreenshot(album: String?, name: String?): Boolean =
    listOfNotNull(album, name).any {
        it.startsWith("Screenshot", ignoreCase = true) || it.startsWith("Screen Shot", ignoreCase = true) ||
            it.startsWith("屏幕截图") || it.startsWith("截屏") || it.startsWith("截图")
    }

internal fun phonePhotoPage(rows: Sequence<PhonePhoto>, request: JSONObject): List<PhonePhoto> {
    val from = request.optLong("fromMs", 0)
    val end = request.optLong("untilMs", Long.MAX_VALUE)
    val screenshots = request.optBoolean("screenshotsOnly")
    val offset = request.optInt("offset", 0).coerceAtLeast(0)
    val limit = request.optInt("limit", 5).coerceIn(1, 20)
    // One extra entry signals another page. Never send gallery names or filesystem paths.
    return rows.filter { it.takenAt in from until end && (!screenshots || it.screenshot) }
        .sortedWith(compareByDescending<PhonePhoto> { it.takenAt }.thenByDescending { it.id }.thenBy { it.volume })
        .drop(offset).take(limit + 1).toList()
}

/** System gallery, independent of the glasses import index. No paths or arbitrary URIs from RPC. */
internal class PhonePhotos(private val context: Context) {
    private val resolver = context.contentResolver
    private val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)

    private fun allowed() = context.checkSelfPermission(photoPermission) == PackageManager.PERMISSION_GRANTED

    fun read(request: JSONObject, fetch: Boolean): JSONObject {
        fun failure(reason: String) = JSONObject().put("ok", false).put("error", reason)
        if (!allowed()) return failure("PHONE_PHOTOS_PERMISSION_REQUIRED")
        val key = if (fetch) request.optString("captureId") else "latest"
        val id = if (key == "latest") null else key.split(':').getOrNull(2)?.toLongOrNull()
            ?: return failure("INVALID_PHONE_PHOTO_ID")
        val columns = arrayOf(
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID, MediaStore.MediaColumns.GENERATION_MODIFIED,
            MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.DISPLAY_NAME,
        )
        val where = "is_pending = 0 AND is_trashed = 0" + if (id == null) "" else " AND _id = ?"
        return try {
            val page = resolver.query(images, columns, where, id?.let { arrayOf(it.toString()) }, null)?.use { c ->
                val rows = sequence {
                    while (c.moveToNext()) {
                        val volume = c.getString(0) ?: continue
                        yield(PhonePhoto(volume, c.getLong(1), c.getLong(2), phonePhotoTime(c.getLong(3), c.getLong(4)),
                            isScreenshot(c.getString(5), c.getString(6))))
                    }
                }
                if (id != null) rows.filter { it.key == key }.take(1).toList()
                else phonePhotoPage(rows, if (fetch) JSONObject().put("limit", 1) else request)
            } ?: return failure("PHONE_PHOTOS_UNAVAILABLE")
            if (!fetch) {
                val limit = request.optInt("limit", 5).coerceIn(1, 20)
                val offset = request.optInt("offset", 0).coerceAtLeast(0)
                JSONObject().put("ok", true).put("photos", JSONArray(page.take(limit).map { it.metadata() }))
                    .put("nextOffset", (offset + limit).takeIf { page.size > limit })
            } else {
                val photo = page.firstOrNull() ?: return failure("PHONE_PHOTO_NOT_FOUND")
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(photo.volume), photo.id)
                val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val size = info.size
                    val longest = maxOf(size.width, size.height)
                    if (longest > 1600) decoder.setTargetSize(
                        maxOf(1, (size.width * 1600L / longest).toInt()), maxOf(1, (size.height * 1600L / longest).toInt()),
                    )
                }
                try {
                    val out = ByteArrayOutputStream()
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) return failure("PHONE_PHOTO_DECODE_FAILED")
                    if (!allowed()) return failure("PHONE_PHOTOS_PERMISSION_REQUIRED")
                    // Do not return a replacement made between the index read and decode.
                    val unchanged = resolver.query(uri, arrayOf(MediaStore.MediaColumns.GENERATION_MODIFIED),
                        "is_pending = 0 AND is_trashed = 0", null, null)?.use {
                        it.moveToFirst() && it.getLong(0) == photo.generation
                    }
                    if (unchanged != true) return failure("PHONE_PHOTO_NOT_FOUND")
                    photo.metadata().put("ok", true).put("captureId", photo.key).put("width", bitmap.width)
                        .put("height", bitmap.height).put("jpegBytes", out.toByteArray())
                } finally {
                    bitmap.recycle()
                }
            }
        } catch (_: SecurityException) {
            failure("PHONE_PHOTOS_PERMISSION_REQUIRED")
        } catch (_: java.io.FileNotFoundException) {
            failure("PHONE_PHOTO_NOT_FOUND")
        } catch (_: Exception) {
            failure(if (fetch) "PHONE_PHOTO_DECODE_FAILED" else "PHONE_PHOTOS_UNAVAILABLE")
        }
    }
}
