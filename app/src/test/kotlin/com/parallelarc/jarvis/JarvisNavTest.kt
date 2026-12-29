package com.parallelarc.jarvis

import android.app.Application
import android.os.Looper
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class JarvisNavTest {
    @Test fun draggingNeverOpensThePreviousScreenAndOnlyCompletionPops() = withTestFrames {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val dispatcher = activity.onBackPressedDispatcher
            val stack = NavBackStack<NavKey>(HomeKey, SettingsKey, MediaKey)
            val entered = mutableListOf<NavKey>()
            val selecting = mutableStateOf(false)
            activity.setContent {
                JarvisNavDisplay(stack, { stack.removeLastOrNull() }, entryProvider {
                    entry<HomeKey> { DisposableEffect(Unit) { entered.add(HomeKey); onDispose {} } }
                    entry<SettingsKey> { DisposableEffect(Unit) { entered.add(SettingsKey); onDispose {} } }
                    entry<MediaKey> {
                        DisposableEffect(Unit) { entered.add(MediaKey); onDispose {} }
                        BackHandler(enabled = selecting.value) { selecting.value = false }
                    }
                })
            }
            fun settle() {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            }
            fun drag(edge: Int) {
                dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, edge))
                for (progress in listOf(0.5f, 1f)) {
                    dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, progress, edge))
                    settle()
                }
            }
            settle()
            drag(BackEventCompat.EDGE_LEFT)
            assertEquals(listOf(MediaKey), entered)
            dispatcher.dispatchOnBackCancelled()
            settle()
            assertEquals(listOf(MediaKey), entered)
            assertEquals(3, stack.size)

            selecting.value = true
            settle()
            dispatcher.onBackPressed()
            settle()
            assertFalse(selecting.value)
            assertEquals(MediaKey, stack.last())

            drag(BackEventCompat.EDGE_RIGHT)
            assertEquals(listOf(MediaKey), entered)
            dispatcher.onBackPressed()
            settle()
            assertEquals(listOf(HomeKey, SettingsKey), stack.toList())
            assertEquals(listOf(MediaKey, SettingsKey), entered)
            assertTrue(dispatcher.hasEnabledCallbacks())
            dispatcher.onBackPressed()
            settle()
            assertEquals(listOf(HomeKey), stack.toList())
            assertFalse(dispatcher.hasEnabledCallbacks())
        }
    }
}
