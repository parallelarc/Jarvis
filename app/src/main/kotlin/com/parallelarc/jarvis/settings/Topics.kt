package com.parallelarc.jarvis.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.offeredOn
import com.parallelarc.jarvis.features.Feature
import com.parallelarc.jarvis.home.LastSeen
import com.parallelarc.jarvis.ui.JarvisIcons

/** The curated settings, by what they are about, in the sections a topic page shows. */
enum class Topic(val title: Int, val icon: ImageVector, val sections: List<Pair<Int?, List<String>>> = emptyList()) {
    META_AI(R.string.topic_meta_ai, JarvisIcons.Voice),
    NOTIFICATIONS(
        R.string.topic_notifications, JarvisIcons.Bell,
        listOf(
            R.string.section_on_glasses to listOf("sg_do_not_disturb", "attention_deferral_user_enabled", "notification_led_brightness", "smart_reply_enabled"),
            R.string.section_calls to listOf("user_setup_ica_toggle_enabled", "mute_announcements_default_duration"),
        ),
    ),
    CONTROLS(
        R.string.topic_controls, JarvisIcons.Touch,
        listOf(
            R.string.section_capture_button to listOf(
                "capture_button_short_long_press", "capture_mode", "assignable_action_button_short_press_mapping", "assignable_action_button_long_press_mapping",
            ),
            R.string.section_touchpad to listOf(
                "captouch_enabled", "tap_and_hold_mapping", "quick_actions", "sg_captouch_invert_swipe_direction_horizontal",
                "sg_captouch_invert_swipe_direction_vertical", "wake_handedness",
            ),
        ),
    ),
    BAND(R.string.topic_band, JarvisIcons.Pulse),
    // Spatial audio is the feature row: the setting does nothing while Meta's switch is off.
    SOUND(
        R.string.topic_sound, JarvisIcons.Speaker,
        listOf(R.string.section_on_glasses to listOf("notification_volume", "avc_enabled", "mono_audio_enabled", "sg_headphone_mode_enabled")),
    ),
    // Conversation focus, hearing correction and group conversations, all the glasses' hearing app.
    HEARING(R.string.topic_hearing, JarvisIcons.Ear),
    WEAR(
        R.string.topic_wear, JarvisIcons.Battery,
        listOf(null to listOf("battery_saver_mode_enabled", "wear_detection_enabled", "auto_play_pause_on_don_doff", "water_eject_enabled")),
    ),
    CAMERA(
        R.string.topic_camera, JarvisIcons.Camera,
        listOf(
            R.string.section_video to listOf(
                "resolution_and_framerate", "eis_mode", "video_duration_ms", "capture_aspect_ratio", "motion_blur_reduction_enabled",
            ),
            R.string.section_picture to listOf(
                "quick_clips_photo_capture_enabled", "media_auto_leveling_enabled", "media_occlusion_removal_enabled", "occlusion_detection_enabled", "capture_auto_review",
            ),
            R.string.section_audio to listOf("audio_playback_during_capture_enabled", "music_concurrency_enabled", "audio_noise_reduction_enabled"),
        ),
    ),
    PHOTOS(R.string.topic_photos, JarvisIcons.Gallery),
    PRIVACY(
        R.string.topic_privacy, JarvisIcons.Shield,
        listOf(
            R.string.section_location to listOf("location_global_enabled", "location_chatbot_enabled"),
            R.string.section_camera to listOf("passive_visual_capture_enabled"),
            R.string.section_data to listOf(
                "assistant_store_voice_recordings", "assistant_store_voice_transcripts", "cloud_media_processing_enabled",
                "media_cloud_enabled", "device_share_additional_data_enabled",
            ),
            R.string.section_phone to listOf("passive_phone_unlock_enabled", "verified_session_enabled"),
        ),
    ),
    PHONE(R.string.topic_phone, JarvisIcons.Phone),
    ;

    /** The glasses' keys on this topic, in page order. */
    val keys: List<String> = sections.flatMap { it.second }

    companion object {
        /** Settings cards below the dedicated Jarvis assistant row. */
        val CARDS = listOf(
            listOf(NOTIFICATIONS, CONTROLS, SOUND, HEARING, WEAR),
            listOf(CAMERA, PHOTOS),
            listOf(PRIVACY, PHONE),
        )

        val deviceTopics = CARDS.flatten()

        fun of(key: String): Topic? = deviceTopics.firstOrNull { key in it.keys }
    }
}

/** A tile's icon: the setting's own where it has one, else its topic's. */
fun tileIcon(id: String): ImageVector = when (id) {
    "g:sg_do_not_disturb" -> JarvisIcons.Moon
    "v:notifications" -> JarvisIcons.Bell
    "g:battery_saver_mode_enabled" -> JarvisIcons.Battery
    "g:wear_detection_enabled" -> JarvisIcons.Glasses
    "g:sg_headphone_mode_enabled", "g:spatial_media_enabled" -> JarvisIcons.Speaker
    else -> when (val p = pinOf(id)) {
        is GlassesPin -> Topic.of(p.key)?.icon
        is FeaturePin -> Feature.byId(p.id)?.icon
        else -> null
    } ?: JarvisIcons.Settings
}

/** Groups the firmware keeps for glasses with a display; they matter only to a model that has one. */
val DISPLAY_GROUPS = setOf("Display", "Neural band gestures")

/** The selected pair's model: as read now, else as it last said. */
@Composable
internal fun rememberProduct(settings: GlassesSettings, lastSeen: LastSeen): Int? {
    val state by settings.state.collectAsStateWithLifecycle()
    val seen by lastSeen.product.collectAsStateWithLifecycle()
    return state.product ?: seen
}

/** Only sections in the device cards can supply search results or shortcuts. */
fun Topic.shownOn(product: Int?): Boolean = this in Topic.deviceTopics &&
    (this != Topic.HEARING || Feature.entries.any { it.topic == Topic.HEARING && it.offeredOn(product) })

internal fun GlassesSettings.offeredInSettings(key: String, product: Int?): Boolean =
    Topic.of(key)?.shownOn(product) == true && key in specs && specOf(this, key).offeredOn(product)
