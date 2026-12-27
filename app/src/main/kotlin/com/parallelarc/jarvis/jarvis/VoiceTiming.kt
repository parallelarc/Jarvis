package com.parallelarc.jarvis.jarvis

import org.json.JSONObject

/** All intervals use the same phone monotonic clock. An acknowledgement is a round trip. */
internal class VoiceTiming(val turnId: String, private val sent: Long) {
    private var accepted: Long? = null
    private var clause: Long? = null
    private var pcm: Long? = null
    private var progress: Long? = null

    @Synchronized fun accepted(id: String, now: Long) {
        if (id == turnId && accepted == null) accepted = now
    }

    @Synchronized fun clause(now: Long) {
        if (clause == null) clause = now
    }

    @Synchronized fun pcm(now: Long) {
        if (pcm == null) pcm = now
    }

    @Synchronized fun played(frames: Long, now: Long) {
        if (frames > 0 && progress == null) progress = now
    }

    @Synchronized fun snapshot(): JSONObject = JSONObject().apply {
        accepted?.let { put("uploadAckMs", it - sent) }
        progress?.let { put("uploadToPlaybackMs", it - sent) }
        clause?.let { start ->
            pcm?.let { put("clauseToPcmMs", it - start) }
            progress?.let { put("clauseToPlaybackMs", it - start) }
        }
    }
}
