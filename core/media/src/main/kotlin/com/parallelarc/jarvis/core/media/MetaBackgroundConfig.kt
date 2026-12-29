package com.parallelarc.jarvis.core.media

// Exact MobileConfig names only. Firmware may omit a flag or change its type.
internal val OPTIONAL_META_FLAGS = setOf(
    "cosimo_smd_greatwhite.enable_telemetry",
    "media_stream_service.live_streaming_device_telemetry_enabled",
    "fb_ford_wearables.enable_fb_reel_prefetch",
    "hn_facebook.enable_images_prefetch_in_prefetchjob",
    "hn_facebook.enable_reels_prefetch_job",
    "hn_facebook_ar.enable_images_prefetch_in_prefetchjob",
    "hn_facebook_ar.enable_reels_prefetch_job",
    "hn_instagram.enable_contacts_prefetch",
    "hn_instagram.enable_images_prefetch_in_prefetchjob",
    "hn_instagram.enable_reels_prefetch_job",
    "hn_instagram.enable_stories_paginated_background_prefetch",
    "hn_instagram.enable_stories_prefetch_job",
    "hn_instagram.is_prefetch_media_player_enabled",
    "hn_instagram.thread_prefetch_enabled",
    "hn_messaging.enable_fb_reel_prefetch",
    "hn_threads.enable_threads_images_prefetch",
    "hn_threads.enable_threads_prefetch",
    "hn_instagram.is_reels_comments_preload_enabled",
    "hn_messaging.enable_messenger_mailbox_service_preload",
    "on_phone_nextgen_tts_2.prefetch_ngtts_before_luna_ima",
    "on_phone_nextgen_tts_2.prefetch_ngtts_for_audio_only_glasses",
    "on_phone_nextgen_tts_2.prefetch_ngtts_for_stito",
    "smartglasses_locationservice.smartglasses_nsf_enable_telemetry",
    "wearable_hn_calling.enable_native_audio_link_telemetry",
    "wearables_ai_frame_simplification.frame_understanding_preload_enabled",
    "wearables_camera_sg.falco_telemetry",
    "wearables_fitness_integrations.wellness_partner_6_ciq_telemetry_enabled",
    "wearables_hatch.credential_prefetch_enabled",
    "wearables_telemetry.enabled",
    "wearables_telemetry.non_vogon_relay_enabled",
    "wearables_telemetry.persistence_enabled",
    "wearables_telemetry.tracing_enabled",
    "web_on_hn.discover_catalog_prefetch_enabled",
    "web_on_hn.webapp_telemetry_displayless",
    "web_on_hn.webapps_preload",
)

/** Keep optional background jobs off when writing an existing table, including a baseline restore. */
internal fun withoutMetaBackgroundJobs(params: Map<String, McParam>, values: Map<String, Any>): Map<String, Any> {
    val enabled = OPTIONAL_META_FLAGS.filter { params[it]?.type == 1 && values[it] == true }
    return if (enabled.isEmpty()) values else values + enabled.associateWith { false }
}
