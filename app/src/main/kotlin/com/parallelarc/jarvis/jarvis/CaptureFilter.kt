package com.parallelarc.jarvis.jarvis

import org.json.JSONObject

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
