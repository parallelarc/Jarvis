package com.parallelarc.jarvis.jarvis

import com.parallelarc.jarvis.core.media.Capture
import com.parallelarc.jarvis.core.media.Kept
import org.json.JSONObject
import org.json.JSONArray
import java.text.DateFormat

/** The glasses album includes physical shutter captures and their imported copies, regardless of who triggered them. */
internal fun capturePage(
    glasses: List<Capture>,
    kept: Map<String, Kept>,
    previews: Set<String>,
    live: LivePhoto?,
    request: JSONObject,
    limit: Int,
): JSONObject {
    val items = linkedMapOf<String, JSONObject>()
    fun add(handle: String, type: String, time: Long, preview: Boolean, imported: Boolean, onGlasses: Boolean) {
        items[handle] = JSONObject().put("captureId", handle).put("type", type).put("takenAt", time)
            .put("hasPreview", preview).put("hasHdOnPhone", imported).put("onGlasses", onGlasses)
    }
    for (c in glasses) if (c.isMedia) {
        val copy = kept[c.handle]
        add(c.handle, c.type.name, c.takenAtMillis ?: copy?.takenAt ?: 0L,
            c.preview?.id in previews || copy != null, copy != null, true)
    }
    for (copy in kept.values) if (copy.handle !in items) {
        add(copy.handle, copy.type.name, copy.takenAt, true, true, false)
    }
    live?.let { add(it.handle, "PHOTO", it.takenAt, true, true, false) }
    val entries = filterCaptures(items.values, request)
    val start = request.optInt("offset", 0).coerceIn(0, entries.size)
    val page = entries.drop(start).take(limit.coerceIn(1, 20))
    return JSONObject().put("ok", true).put("filtersApplied", true).put("captures", JSONArray(page))
        .put("total", entries.size).put("nextOffset", (start + page.size).takeIf { it < entries.size })
}

internal fun filterCaptures(items: Collection<JSONObject>, request: JSONObject): List<JSONObject> {
    val type = request.optString("mediaType", "all")
    val start = request.optLong("fromMs", 0L)
    val end = request.optLong("untilMs", Long.MAX_VALUE)
    val dated = request.has("fromMs") || request.has("untilMs")
    return items.filter {
        val time = it.optLong("takenAt")
        val kind = when (it.optString("type")) {
            "VIDEO" -> "video"
            "PHOTO", "LIVE", "STILL" -> "photo"
            else -> "unknown"
        }
        (type == "all" || type == kind) && (!dated || time > 0L && time in start until end)
    }.sortedWith(compareByDescending<JSONObject> { it.optLong("takenAt") }.thenBy { it.optString("captureId") })
}

internal fun videoHistoryLabels(videos: JSONArray?): List<String> = buildList {
    if (videos == null) return@buildList
    for (i in 0 until videos.length()) {
        val video = videos.optJSONObject(i) ?: continue
        val taken = video.optLong("takenAt")
        val duration = video.optLong("durationMs")
        val label = mutableListOf("眼镜视频")
        if (taken > 0) label += DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(taken)
        if (duration > 0) label += "${(duration + 500) / 1000} 秒"
        if (!video.optBoolean("exists", true)) label += "文件不可用"
        add(label.joinToString(" · "))
    }
}
