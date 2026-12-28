package com.parallelarc.jarvis.jarvis

import org.json.JSONObject

/** All intervals use the same phone monotonic clock. An acknowledgement is a round trip. */
internal class VoiceTiming(val turnId: String, private val sent: Long, private val voiceEnd: Long? = null) {
    private var accepted: Long? = null
    private var text: Long? = null
    private var paint: Long? = null
    private var clause: Long? = null
    private var pcm: Long? = null
    private var progress: Long? = null

    @Synchronized fun accepted(id: String, now: Long) {
        if (id == turnId && accepted == null) accepted = now
    }

    @Synchronized fun answer(id: String, now: Long) {
        if (id == turnId && text == null) text = now
    }

    @Synchronized fun painted(frame: LensFrame, now: Long) {
        if (frame.turn == turnId && frame.mode in setOf("stream", "speak", "read") && paint == null && text != null) {
            paint = now
        }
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
        voiceEnd?.let { put("voiceEndToUploadMs", sent - it) }
        text?.let { put("uploadToTextMs", it - sent) }
        paint?.let { put("uploadToWebDrawMs", it - sent) }
        accepted?.let { put("uploadAckMs", it - sent) }
        progress?.let { put("uploadToPlaybackMs", it - sent) }
        clause?.let { start ->
            pcm?.let { put("clauseToPcmMs", it - start) }
            progress?.let { put("clauseToPlaybackMs", it - start) }
        }
    }
}
