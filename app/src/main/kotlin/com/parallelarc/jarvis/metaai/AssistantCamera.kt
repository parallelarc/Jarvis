package com.parallelarc.jarvis.metaai

import com.parallelarc.jarvis.core.assistant.AssistantConfigStore
import com.parallelarc.jarvis.core.assistant.CameraAction
import com.parallelarc.jarvis.core.assistant.LiveAiCamera
import com.parallelarc.jarvis.core.assistant.VOICE_PHOTOS_OFF
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.Shutter
import com.parallelarc.jarvis.core.connection.VideoKind
import com.parallelarc.jarvis.core.media.GlassesConfig
import com.parallelarc.jarvis.core.media.LivePhase
import com.parallelarc.jarvis.core.media.LiveStream
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.outside.ROBUSTA
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** The glasses' camera for the assistant: the Live AI stream, and the photos and videos asked by voice. */
@Singleton
class AssistantCamera @Inject constructor(
    private val live: LiveStream,
    private val shutter: Shutter,
    private val config: AssistantConfigStore,
    private val glassesConfig: GlassesConfig,
    private val connection: GlassesConnection,
) : LiveAiCamera {

    // A Live view already running is the camera; only a stream Live AI opened is Live AI's to close.
    override fun on() = live.startLiveAi()

    override fun off() {
        if (live.forLiveAi) live.stop()
    }

    override val frames: Flow<Boolean> = live.status.map { it.phase == LivePhase.RUNNING }.distinctUntilChanged()

    suspend fun act(action: CameraAction): Boolean = when (action) {
        CameraAction.TAKE_PHOTO -> {
            // The switch as the wearer left it, and the glasses told so: when Robusta is not yet active (e.g. AirShield 16),
            // capture directly over the Bluetooth Live AI camera stream and save to the phone's Jarvis album.
            check(config.config.value.voicePhotos) { VOICE_PHOTOS_OFF }
            if (glassesConfig.state.value.values[ROBUSTA] == true && shutter.photo()) {
                true
            } else {
                val snap = live.snapOverBluetooth() ?: error("the glasses did not send a photo")
                live.outputs.savePhoto(snap.bytes, System.currentTimeMillis(), heic = snap.heic) != null
            }
        }
        CameraAction.RECORD_VIDEO, CameraAction.RECORD_HYPERLAPSE -> {
            check(!shutter.recording.first()) { "a video is already recording; stop it before starting another" }
            shutter.video(if (action == CameraAction.RECORD_HYPERLAPSE) VideoKind.HYPERLAPSE else VideoKind.VIDEO)
        }
        CameraAction.STOP_RECORDING -> {
            // Away, or before the glasses said what the camera does, stop() would answer "stopped" unasked.
            val state = connection.state.value
            check(state.link == LinkState.READY) { "the glasses are not connected" }
            check(state.device?.camera != null) { "the glasses have not said whether they are recording" }
            shutter.stop()
        }
    }
}
