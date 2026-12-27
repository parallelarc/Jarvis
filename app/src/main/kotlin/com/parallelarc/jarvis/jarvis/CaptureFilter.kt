package com.parallelarc.jarvis.jarvis

import org.json.JSONObject
import org.json.JSONArray
import java.text.DateFormat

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
