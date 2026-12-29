package com.parallelarc.jarvis.core.settings

import com.parallelarc.jarvis.core.connection.isDisplayProduct

// Only independent opt-ins. The assistant, wake engine, on-demand camera and safety gates are shared.
internal val META_BACKGROUND_OFF = setOf(
    "hatch_enabled",
    // Jarvis opens its own follow-up turn with startLocalMic.
    "assistant_follow_up_enabled",
    "assistant_llm_enabled",
    "natural_invocation_enabled",
    "live_ai_enabled",
    "live_ai_mss_start_async_enabled",
    "sg_meta_ai_live_transcription_enabled",
    "smart_reply_enabled",
    "web_ai_link_preview_for_comms_enabled",
    "enable_phone_to_wearable_call_log_sync",
    "enable_phone_to_wearable_contacts_sync",
    // Passive, continuous and sensor-triggered capture. Leave the recording indicators alone.
    "passive_audio_capture_enabled",
    "passive_visual_capture_enabled",
    "passive_meal_capture_enabled",
    "continuous_ai_camera_enabled",
    "autocapture_enable_imu_stream",
    "autocapture_imu_enabled",
    "autocapture_timed_imu_exp_enabled",
    "autocapture_motion_exp_enabled",
    "autocapture_action_exp_enabled",
    "autocapture_interactive_exp_enabled",
    "autocapture_long_capture_exp_enabled",
    "autocapture_timed_interval_enabled",
    "hand_tracking_without_wake_enabled",
    // Optional Meta processing, retention, diagnostics and crowdsourcing. Jarvis keeps its own archive.
    "cloud_media_processing_enabled",
    "media_cloud_enabled",
    "assistant_store_mmai_media",
    "assistant_store_voice_recordings",
    "assistant_store_voice_transcripts",
    "assistant_detailed_logging_enabled",
    "device_share_additional_data_enabled",
    "crowdsourcing_enabled",
    "crowdsourcing_location_enabled",
    "crowdsourcing_wifi_enabled",
    "location_chatbot_enabled",
    "qva_wellness_sync_enabled",
)

/** A delta says nothing about missing keys. Only a complete Display sync can establish factory defaults. */
internal fun SettingsState.metaSettingsToDisable(
    catalogue: Map<String, SettingInfo>,
    connectedPair: String?,
    reported: Set<String>,
    complete: Boolean,
): List<String> {
    if (readAt == null || unserved || connectedPair == null || pair != connectedPair) return emptyList()
    val useDefaults = complete && isDisplayProduct(product)
    return META_BACKGROUND_OFF.filter { key ->
        if (key in pending || key in kept || (!useDefaults && key !in reported)) return@filter false
        val info = catalogue[key] ?: return@filter false
        info.kind == Kind.BOOL && asBool(stored[key] ?: info.default)
    }
}
