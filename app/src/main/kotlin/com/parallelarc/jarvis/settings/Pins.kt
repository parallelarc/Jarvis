package com.parallelarc.jarvis.settings

import android.content.Context
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.notify.NotifyChoice
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** The quick tiles, in order: "g:<key>" for a glasses setting, "v:<id>" for one of Jarvis's own, "f:<id>" for a feature. */
@Singleton
class Pins @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("pins", Context.MODE_PRIVATE)
    private val _ids = MutableStateFlow(prefs.getString(KEY, null)?.split(',')?.filter { it.isNotEmpty() } ?: DEFAULT)
    val ids: StateFlow<List<String>> = _ids.asStateFlow()

    fun has(id: String) = id in _ids.value

    fun toggle(id: String) = save(if (has(id)) _ids.value - id else _ids.value + id)

    fun move(from: Int, to: Int) {
        val list = _ids.value.toMutableList()
        if (from !in list.indices || to !in list.indices) return
        list.add(to, list.removeAt(from))
        save(list)
    }

    fun set(ids: List<String>) = save(ids)

    private fun save(ids: List<String>) {
        _ids.value = ids
        prefs.edit().putString(KEY, ids.joinToString(",")).apply()
    }

    companion object {
        private const val KEY = "ids"
        val DEFAULT = listOf("g:sg_do_not_disturb", "v:notifications", "g:battery_saver_mode_enabled", "g:wear_detection_enabled")

        fun glasses(key: String) = "g:$key"
        fun visor(id: String) = "v:$id"
        fun feature(id: String) = "f:$id"
    }
}

/** A pin id taken apart. */
sealed interface Pin

data class GlassesPin(val key: String) : Pin

data class TogglePin(val id: String) : Pin

data class FeaturePin(val id: String) : Pin

fun pinOf(id: String): Pin? = when {
    id.startsWith("g:") -> GlassesPin(id.drop(2))
    id.startsWith("v:") -> TogglePin(id.drop(2))
    id.startsWith("f:") -> FeaturePin(id.drop(2))
    else -> null
}

/** One of Jarvis's own switches, as a tile or a search result can show it. */
class JarvisToggle(
    val id: String,
    val label: Int,
    val note: Int?,
    val topic: Topic,
    val on: StateFlow<Boolean>,
    val set: (Boolean) -> Unit,
)

/** Whether the phone steadies the videos the glasses did not: the user's choice, else on for Gen 2 and while the product is unknown. */
@Singleton
class PhoneSteady @Inject constructor(@ApplicationContext context: Context, settings: GlassesSettings) {
    private val prefs = context.getSharedPreferences("steady", Context.MODE_PRIVATE)
    private val choice = MutableStateFlow(if (prefs.contains(KEY)) prefs.getBoolean(KEY, true) else null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val on: StateFlow<Boolean> = combine(choice, settings.state) { c, s -> resolve(c, s.product) }
        .stateIn(scope, SharingStarted.Eagerly, resolve(choice.value, settings.state.value.product))

    fun set(on: Boolean) {
        choice.value = on
        prefs.edit().putBoolean(KEY, on).apply()
    }

    private companion object {
        const val KEY = "on"

        // 266 is the Ray-Ban Meta Gen 2, the one the phone stabilizer was calibrated on.
        fun resolve(choice: Boolean?, product: Int?) = choice ?: (product == null || product == 266)
    }
}

/** Whether imported captures stay on the glasses; off by default, as the Meta app deletes them (#153). */
@Singleton
class KeepOnGlasses @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("keep_on_glasses", Context.MODE_PRIVATE)
    private val choice = MutableStateFlow(prefs.getBoolean(KEY, false))
    val on: StateFlow<Boolean> = choice

    fun set(on: Boolean) {
        choice.value = on
        prefs.edit().putBoolean(KEY, on).apply()
    }

    private companion object {
        const val KEY = "on"
    }
}

/** Whether the assistant's calls and texts wait for a tap on the Display first; off by default (#106). */
@Singleton
class ConfirmOnDisplay @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("confirm_on_display", Context.MODE_PRIVATE)
    private val choice = MutableStateFlow(prefs.getBoolean(KEY, false))
    val on: StateFlow<Boolean> = choice

    fun set(on: Boolean) {
        choice.value = on
        prefs.edit().putBoolean(KEY, on).apply()
    }

    private companion object {
        const val KEY = "on"
    }
}

/** Whether the Display shows the calendar and the weather as cards when the assistant reads them (#106). */
@Singleton
class CardsOnDisplay @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("cards_on_display", Context.MODE_PRIVATE)
    private val choice = MutableStateFlow(prefs.getBoolean(KEY, false))
    val on: StateFlow<Boolean> = choice

    fun set(on: Boolean) {
        choice.value = on
        prefs.edit().putBoolean(KEY, on).apply()
    }

    private companion object {
        const val KEY = "on"
    }
}

/** Jarvis's own switches, the ones that live on the phone and work with the glasses away. */
@Singleton
class JarvisToggles @Inject constructor(
    notify: NotifyChoice,
    steady: PhoneSteady,
    keep: KeepOnGlasses,
) {
    val all: List<JarvisToggle> = listOf(
        JarvisToggle("notifications", R.string.settings_notifications, R.string.settings_notifications_sub, Topic.NOTIFICATIONS, notify.enabled, notify::set),
        JarvisToggle(
            "notifications_locked", R.string.settings_notifications_locked, R.string.settings_notifications_locked_sub, Topic.NOTIFICATIONS,
            notify.onlyLocked, notify::setOnlyLocked,
        ),
        JarvisToggle("phone_steady", R.string.phone_steady, null, Topic.CAMERA, steady.on, steady::set),
        JarvisToggle("keep_on_glasses", R.string.keep_on_glasses, null, Topic.PHOTOS, keep.on, keep::set),
    )

    fun byId(id: String): JarvisToggle? = all.firstOrNull { it.id == id }
}
