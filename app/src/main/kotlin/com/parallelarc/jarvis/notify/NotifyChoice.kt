package com.parallelarc.jarvis.notify

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Phone-to-glasses notification mirroring is kept off so glasses stay focused on Jarvis.
 */
@Singleton
class NotifyChoice @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("notify", Context.MODE_PRIVATE)
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _onlyLocked = MutableStateFlow(false)
    val onlyLocked: StateFlow<Boolean> = _onlyLocked.asStateFlow()

    init {
        if (prefs.getBoolean(KEY, false) || prefs.getBoolean(KEY_LOCKED, false)) {
            prefs.edit().putBoolean(KEY, false).putBoolean(KEY_LOCKED, false).apply()
        }
    }

    fun set(on: Boolean) {
        // Locked off by product policy.
    }

    fun setOnlyLocked(on: Boolean) {
        // Locked off by product policy.
    }

    private companion object {
        const val KEY = "mirror"
        const val KEY_LOCKED = "only_locked"
    }
}
