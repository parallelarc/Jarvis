package com.parallelarc.jarvis

import android.app.Application
import android.app.LocaleManager
import android.os.LocaleList
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import java.util.Locale
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 35], application = Application::class, manifest = Config.NONE, qualifiers = "en-rUS")
class AppLanguageTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun switchesOpenScreenNotificationsAndGlassesWithoutLosingState() = withTestFrames {
        AppLanguage.start(app)
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            var label = ""
            var language = ""
            var state: Any? = null
            controller.get().setContent {
                LocalizedJarvisTheme {
                    val words = stringResource(R.string.app_language_system)
                    val code = LocalConfiguration.current.locales[0].language
                    val identity = remember { Any() }
                    SideEffect {
                        label = words
                        language = code
                        state = identity
                    }
                }
            }
            fun verify(expected: String, wording: String) {
                repeat(3) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                }
                assertEquals(expected, AppLanguage.display.value)
                assertEquals(expected, language)
                assertEquals(wording, label)
                assertEquals(wording, appString(R.string.app_language_system))
            }
            verify("en", "Follow system")
            val original = state
            assertNotNull(original)
            AppLanguage.select(app, "zh")
            verify("zh", "跟随系统")
            AppLanguage.start(app)
            assertEquals("zh", AppLanguage.choice.value)
            verify("zh", "跟随系统")
            AppLanguage.select(app, "en")
            verify("en", "Follow system")
            AppLanguage.select(app, "")
            assertEquals("", AppLanguage.choice.value)
            verify("en", "Follow system")
            assertSame(original, state)
        }
    }

    @Test @Config(sdk = [35]) fun changingTheAndroidSettingAlsoUpdatesTheGlasses() {
        AppLanguage.start(app)
        val manager = app.getSystemService(LocaleManager::class.java)
        manager.applicationLocales = LocaleList(Locale.SIMPLIFIED_CHINESE)
        AppLanguage.refresh(app)
        assertEquals("zh", AppLanguage.display.value)
        assertEquals("语言", appString(R.string.app_language))
        manager.applicationLocales = LocaleList.getEmptyLocaleList()
        AppLanguage.refresh(app)
        assertEquals("en", AppLanguage.display.value)
        assertEquals("Language", appString(R.string.app_language))
    }

    @Test fun followsSystemChangesUntilTheUserPinsALanguage() {
        AppLanguage.start(app)
        assertEquals("en", AppLanguage.display.value)
        RuntimeEnvironment.setQualifiers("zh-rCN")
        AppLanguage.refresh(app)
        assertEquals(AppLanguage.SYSTEM, AppLanguage.choice.value)
        assertEquals("zh", AppLanguage.display.value)
        assertEquals("语言", appString(R.string.app_language))

        AppLanguage.select(app, AppLanguage.ENGLISH)
        RuntimeEnvironment.setQualifiers("zh-rTW")
        AppLanguage.refresh(app)
        assertEquals("en", AppLanguage.display.value)
        assertEquals("Language", appString(R.string.app_language))
        AppLanguage.select(app, AppLanguage.SYSTEM)
        assertEquals("zh", AppLanguage.display.value)
    }

    @Test @Config(sdk = [35]) fun migratesAnAndroid12ChoiceOnceAndHonorsAnExistingAndroidOverride() {
        val prefs = app.getSharedPreferences("app_language", Application.MODE_PRIVATE)
        val manager = app.getSystemService(LocaleManager::class.java)
        prefs.edit().putString("language", "zh").apply()
        AppLanguage.start(app)
        assertEquals(Locale.SIMPLIFIED_CHINESE, manager.applicationLocales[0])
        assertFalse(prefs.contains("language"))
        AppLanguage.select(app, AppLanguage.SYSTEM)
        AppLanguage.start(app)
        assertTrue(manager.applicationLocales.isEmpty)

        manager.applicationLocales = LocaleList(Locale.ITALIAN)
        prefs.edit().putString("language", "zh").apply()
        AppLanguage.start(app)
        assertEquals(Locale.ITALIAN, AppLanguage.locale.value)
        assertEquals("it", AppLanguage.choice.value)
        assertEquals("en", AppLanguage.display.value)
        assertFalse(prefs.contains("language"))
    }
}
