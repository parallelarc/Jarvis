package com.parallelarc.jarvis.home

import com.parallelarc.jarvis.AppLanguage
import com.parallelarc.jarvis.gallery.dayTitle
import java.time.format.DateTimeFormatter
import java.time.ZoneId
import java.time.Instant
import android.content.ContentUris
import android.content.Context
import android.content.res.Resources
import android.net.Uri
import android.provider.MediaStore
import android.text.format.DateFormat
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.media.Albums
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A photo or video the app has already brought to this phone. */
data class PhoneShot(val uri: Uri, val video: Boolean, val takenAt: Long)

/** The newest shots in the photos and videos albums, which Jarvis wrote and so reads back without a media permission. */
suspend fun recentShots(context: Context, albums: Albums, limit: Int = 80): List<PhoneShot> = withContext(Dispatchers.IO) {
    val photos = query(context, MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), albums.photosPattern(), video = false, limit)
    val videos = query(context, MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), albums.videosPattern(), video = true, limit)
    (photos + videos).sortedByDescending { it.takenAt }.take(limit)
}

/** Newest-first shots cut into moments wherever more than [GAP_MS] passed between two, the newest [max]. */
fun moments(shots: List<PhoneShot>, max: Int = 5): List<List<PhoneShot>> {
    val out = ArrayList<List<PhoneShot>>()
    var start = 0
    for (i in 1..shots.size) {
        if (i == shots.size || shots[i - 1].takenAt - shots[i].takenAt > GAP_MS) {
            out += shots.subList(start, i)
            if (out.size == max) break
            start = i
        }
    }
    return out
}

/** When a moment was: "Yesterday, 18:42". */
fun momentDay(context: Context, at: Long, now: Long = System.currentTimeMillis()): String {
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(at).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val resources = AppLanguage.resources
    val locale = resources.configuration.locales[0]
    val pattern = DateFormat.getBestDateTimePattern(locale, if (DateFormat.is24HourFormat(context)) "Hm" else "hm")
    return dayTitle(date.toLocalDate(), today, resources) + " · " + date.format(DateTimeFormatter.ofPattern(pattern, locale))
}

/** "3 photos", "2 videos": the counts that are not zero. */
fun countWords(resources: Resources, photos: Int, videos: Int): List<String> = listOfNotNull(
    photos.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.home_photos, it, it) },
    videos.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.home_videos, it, it) },
)

private fun query(context: Context, collection: Uri, path: String, video: Boolean, limit: Int): List<PhoneShot> {
    val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_ADDED)
    val out = ArrayList<PhoneShot>()
    runCatching {
        context.contentResolver.query(
            collection, columns, Albums.MATCH, arrayOf(path),
            "${MediaStore.MediaColumns.DATE_TAKEN} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < limit) {
                val taken = c.getLong(1).takeIf { it > 0 } ?: (c.getLong(2) * 1000)
                out += PhoneShot(ContentUris.withAppendedId(collection, c.getLong(0)), video, taken)
            }
        }
    }
    return out
}

private const val GAP_MS = 2 * 60 * 60 * 1000L
