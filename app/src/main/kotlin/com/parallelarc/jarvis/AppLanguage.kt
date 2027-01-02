package com.parallelarc.jarvis

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import android.view.ContextThemeWrapper
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.parallelarc.jarvis.core.design.JarvisTheme
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** An empty choice follows the system. Android 13+ owns the per-app setting, including changes made outside Jarvis. */
internal object AppLanguage {
    const val SYSTEM = ""
    const val CHINESE = "zh"
    const val ENGLISH = "en"
    private const val KEY = "language"
    private val selection = MutableStateFlow(SYSTEM)
    private val resolved = MutableStateFlow(Locale.getDefault())
    private val lens = MutableStateFlow(displayCode(resolved.value))
    val choice = selection.asStateFlow()
    val locale = resolved.asStateFlow()
    val display = lens.asStateFlow()

    // Only application resources are retained, never an Activity or a screen.
    @Volatile lateinit var resources: Resources
        private set

    private fun displayCode(locale: Locale) = if (locale.language == CHINESE) CHINESE else ENGLISH
    private fun preferences(context: Context) = context.getSharedPreferences("app_language", Context.MODE_PRIVATE)
    private fun overrides(tag: String) = when (tag) {
        SYSTEM -> LocaleList.getEmptyLocaleList()
        CHINESE -> LocaleList(Locale.SIMPLIFIED_CHINESE)
        ENGLISH -> LocaleList(Locale.ENGLISH)
        else -> error("Unsupported app language")
    }

    fun start(app: Context) {
        // A device upgraded from Android 12 may have a local preference. Never overwrite a newer system choice.
        if (Build.VERSION.SDK_INT >= 33) {
            val prefs = preferences(app)
            val old = prefs.getString(KEY, null)
            if (old != null) {
                val manager = app.getSystemService(LocaleManager::class.java)
                if (manager.applicationLocales.isEmpty && old in setOf(CHINESE, ENGLISH)) {
                    manager.applicationLocales = overrides(old)
                }
                prefs.edit().remove(KEY).apply()
            }
        }
        refresh(app)
    }

    fun select(context: Context, tag: String) {
        val app = context.applicationContext
        val selected = overrides(tag)
        if (Build.VERSION.SDK_INT >= 33) {
            app.getSystemService(LocaleManager::class.java).applicationLocales = selected
        } else {
            preferences(app).edit().putString(KEY, tag).apply()
        }
        refresh(app)
    }

    fun refresh(app: Context) {
        val selected: LocaleList
        val system: LocaleList
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = app.getSystemService(LocaleManager::class.java)
            selected = manager.applicationLocales
            system = manager.systemLocales
        } else {
            selected = overrides(preferences(app).getString(KEY, SYSTEM).orEmpty())
            system = app.resources.configuration.locales
        }
        val explicit = if (selected.isEmpty) null else selected[0]
        val effective = explicit ?: system.getFirstMatch(arrayOf("en", "es", "it", "ko", "ru", "vi", "zh")) ?: Locale.ENGLISH
        resources = app.createConfigurationContext(Configuration().apply { setLocale(effective) }).resources
        selection.value = explicit?.language.orEmpty()
        resolved.value = effective
        lens.value = displayCode(effective)
    }
}

/** For service notifications and transient prompts built outside a composition. */
internal fun appString(@StringRes id: Int, vararg args: Any): String =
    if (args.isEmpty()) AppLanguage.resources.getString(id) else AppLanguage.resources.getString(id, *args)

/** Keep the navigation stack, recording and history state intact when only the display language changes. */
@Composable
internal fun LocalizedJarvisTheme(content: @Composable () -> Unit) {
    val language by AppLanguage.locale.collectAsStateWithLifecycle()
    val base = LocalContext.current
    val config = LocalConfiguration.current
    val context = remember(base, language) {
        ContextThemeWrapper(base, base.theme).apply {
            applyOverrideConfiguration(Configuration().apply { setLocale(language) })
        }
    }
    val localized = remember(config, language) { Configuration(config).apply { setLocale(language) } }
    CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides localized) {
        JarvisTheme(content = content)
    }
}
