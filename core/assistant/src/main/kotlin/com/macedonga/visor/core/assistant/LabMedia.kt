package com.macedonga.visor.core.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeout

/**
 * Some English firmware turns end with no fulfillment request for Chinese. The
 * s0 stream is then unusable. Play the independent Codex reply on the *same*
 * glasses' media route. Start with silence, abort if Android routes elsewhere.
 */
internal suspend fun streamLabMedia(
    context: Context, address: String?, pcm: Flow<ByteArray>, onFirst: () -> Unit,
): Int {
    val am = context.getSystemService(AudioManager::class.java)
    check(!address.isNullOrBlank() && am.mode == AudioManager.MODE_NORMAL) { "NO_HEADSET" }
    val device = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
        it.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET) &&
            it.address.equals(address, ignoreCase = true)
    } ?: error("NO_HEADSET")
    val rate = 24_000
    val channel = AudioFormat.CHANNEL_OUT_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(encoding).setSampleRate(rate).setChannelMask(channel).build())
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(maxOf(7680, AudioTrack.getMinBufferSize(rate, channel, encoding)))
        .build()
    val lost = AtomicBoolean()
    val routing = AudioRouting.OnRoutingChangedListener { router ->
        if (router.routedDevice?.id != device.id) {
            lost.set(true)
            runCatching { track.setVolume(0f); track.pause(); track.flush() }
        }
    }
    var frames = 0
    fun confirm() {
        check(!lost.get() && track.routedDevice?.id == device.id && am.mode == AudioManager.MODE_NORMAL) { "ROUTE_LOST" }
    }
    suspend fun write(chunk: ByteArray, speech: Boolean) {
        var offset = 0
        while (offset < chunk.size) {
            currentCoroutineContext().ensureActive()
            if (speech) confirm()
            val size = track.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_NON_BLOCKING)
            check(size >= 0) { "MEDIA_WRITE" }
            if (size == 0) delay(5) else offset += size
        }
        frames += chunk.size / 2
    }
    try {
        check(track.setPreferredDevice(device)) { "ROUTE_REFUSED" }
        track.setVolume(0f)
        track.play()
        withTimeout(2000) {
            val silence = ByteArray(1920)
            do {
                write(silence, false)
                delay(10)
            } while (track.routedDevice?.id != device.id || frames < 4800)
        }
        track.addOnRoutingChangedListener(routing, Handler(Looper.getMainLooper()))
        confirm()
        val lead = frames
        track.setVolume(1f)
        pcm.collect { chunk ->
            val first = frames == lead
            write(chunk, true)
            if (first) onFirst()
        }
        withTimeout(3000) {
            while (track.playbackHeadPosition < frames) {
                confirm()
                delay(15)
            }
        }
        delay(200)
        confirm()
        return (frames - lead) / 24
    } finally {
        track.removeOnRoutingChangedListener(routing)
        runCatching { track.pause(); track.flush() }
        track.release()
    }
}
