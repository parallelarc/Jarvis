package com.parallelarc.jarvis

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.Choreographer
import android.view.MotionEvent
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.platform.AndroidUiFrameClock
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import com.parallelarc.jarvis.core.design.JarvisTheme
import com.parallelarc.jarvis.core.media.CaptureType
import com.parallelarc.jarvis.core.media.Darkroom
import com.parallelarc.jarvis.core.media.GalleryIndex
import com.parallelarc.jarvis.core.media.Kept
import com.parallelarc.jarvis.gallery.ClipSource
import com.parallelarc.jarvis.gallery.Editor
import com.parallelarc.jarvis.gallery.FrameStrip
import com.parallelarc.jarvis.gallery.GalleryItem
import com.parallelarc.jarvis.gallery.Images
import com.parallelarc.jarvis.gallery.PhoneItem
import com.parallelarc.jarvis.gallery.Playback
import com.parallelarc.jarvis.gallery.Viewer
import com.parallelarc.jarvis.gallery.rememberPicture
import com.parallelarc.jarvis.gallery.rememberPlayback
import com.parallelarc.jarvis.home.Memories
import com.parallelarc.jarvis.home.MomentCard
import com.parallelarc.jarvis.home.PhoneShot
import com.parallelarc.jarvis.jarvis.AgentAnswer
import com.parallelarc.jarvis.jarvis.JarvisChatImage
import com.parallelarc.jarvis.jarvis.AgentBlock
import com.parallelarc.jarvis.jarvis.AgentPanel
import com.parallelarc.jarvis.jarvis.agentContent
import com.parallelarc.jarvis.jarvis.ChatHistoryState
import com.parallelarc.jarvis.jarvis.HistorySearchBack
import com.parallelarc.jarvis.jarvis.rememberChatHistoryState
import com.parallelarc.jarvis.settings.JarvisSheet
import com.parallelarc.jarvis.settings.LocalBack
import com.parallelarc.jarvis.settings.TopBar
import com.parallelarc.jarvis.settings.needsPermissionSettings
import com.parallelarc.jarvis.settings.rememberJarvisSheetState
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

// Each Robolectric test gets a fresh Choreographer. Bind Compose to that test's frame clock.
@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
internal fun withTestFrames(block: () -> Unit) {
    val context = Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate +
        AndroidUiFrameClock(Choreographer.getInstance())
    WindowRecomposerPolicy.withFactory({ it.createLifecycleAwareWindowRecomposer(context) }, block)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi")
class InteractionTest {
    private fun screen(test: ComponentActivity.(ActivityController<ComponentActivity>) -> Unit) = withTestFrames {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().windowFocusChanged(true).use {
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            it.get().test(it)
        }
    }

    private fun frames(count: Int = 60) {
        repeat(count) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
    }

    private fun ComponentActivity.tap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            dispatchTouchEvent(event)
            event.recycle()
            frames(1)
        }
    }

    private fun ComponentActivity.drag(x: Float, y: Float, dx: Float, dy: Float, cancel: Boolean) {
        val down = SystemClock.uptimeMillis()
        for (step in 0..9) {
            val action = when (step) {
                0 -> MotionEvent.ACTION_DOWN
                9 -> if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val f = step.coerceAtMost(8) / 8f
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x + f * dx, y + f * dy, 0)
            dispatchTouchEvent(event)
            event.recycle()
            frames(1)
        }
    }

    @Test fun inlineImageRequestsOnlyTheMatchedAttachmentAndClearsThePriorTarget() = screen {
        val blocks = agentContent("![示意图](图1234567890af)")
        var attachments by mutableStateOf(listOf(JarvisChatImage("wrong.jpg", ref = "图1234567890aa")))
        val loaded = mutableListOf<String>()
        val opened = mutableListOf<String>()
        setContent {
            JarvisTheme {
                AgentAnswer(blocks, false, attachments, emptyList(), { loaded.add(it); image(200) }, { opened.add(it) })
            }
        }
        frames()
        assertTrue(loaded.isEmpty())
        attachments = attachments + JarvisChatImage("correct.jpg", ref = "图1234567890af")
        frames()
        tap(180f, 100f)
        assertEquals(listOf("correct.jpg"), loaded)
        assertEquals(listOf("correct.jpg"), opened)
        attachments = emptyList()
        frames()
        tap(180f, 100f)
        assertEquals(1, opened.size)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun chartRespondsToTapDragStepAndExpand() = screen {
        val panel = agentContent("### 趋势 · 气温\n- 上午：16°C\n- 中午：23°C\n- 晚上：17°C").single() as AgentBlock.Panel
        setContent { JarvisTheme { AgentPanel(panel, emptyList()) } }
        frames()
        val content = findViewById<android.view.ViewGroup>(android.R.id.content)
        val host = (content.getChildAt(0) as android.view.ViewGroup).getChildAt(0) as RootForTest
        fun nodes() = host.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        fun description(prefix: String) = nodes().first {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.startsWith(prefix) == true
        }.boundsInWindow
        fun text(label: String) = nodes().first {
            it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text == label
        }.boundsInWindow.center
        val chart = description("晚上，17°C")
        tap(chart.center.x, chart.center.y)
        frames(5)
        description("中午，23°C")
        drag(chart.center.x, chart.center.y, -chart.width * .45f, 0f, cancel = false)
        frames(5)
        description("上午，16°C")
        description("下一个数据点").center.let { tap(it.x, it.y) }
        frames(5)
        description("中午，23°C")
        text("查看全部 3 项数据").let { tap(it.x, it.y) }
        frames(5)
        text("收起数据")
        text("17°C")
        text("16°C")
    }

    private val uri = Uri.parse("content://fixture/item")
    private val kept = Kept("fixture", uri.toString(), CaptureType.PHOTO, 1000L)
    private val phone = PhoneItem(uri, false, 1000L, 100L, 240, 320, 0L, false, "fixture")
    private val item = GalleryItem("fixture", CaptureType.PHOTO, 1000L, phone, null, kept)
    private fun image(width: Int) = Bitmap.createBitmap(width, 320, Bitmap.Config.ARGB_8888).asImageBitmap()

    @Test fun editorGapsCannotDeleteOrFavoriteTheUnderlyingPhoto() = checkEditorGaps(400f)

    @Config(qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
    @Test fun editorGapsOnANarrowScreen() = checkEditorGaps(360f)

    @Config(qualifiers = "zh-rCN-w432dp-h800dp-mdpi")
    @Test fun editorGapsOnAWideScreen() = checkEditorGaps(432f)

    private fun checkEditorGaps(width: Float) = screen {
        assertEquals(width.toInt(), resources.configuration.screenWidthDp)
        val room = Darkroom(this, GalleryIndex(this))
        val shown = image(240)
        val touches = mutableListOf<String>()
        var editing by mutableStateOf(false)
        setContent {
            JarvisTheme {
                Box(Modifier.fillMaxSize()) {
                    Viewer(
                        listOf(item), item.key, emptyMap(), { null }, { false }, false, { null }, { null }, {},
                        onClose = { touches += "close" }, onFavorite = { touches += "favorite" },
                        onShare = { touches += "share" }, onDelete = { touches += "delete" },
                        onImport = {}, onEdit = { editing = true }, editing = editing,
                    )
                    if (editing) Editor(kept, room, null, shown, { touches += "save" }, { touches += "cancel" })
                }
            }
        }
        frames(100)
        tap(width / 2, 754f)
        frames()
        assertTrue(editing)
        tap(width - 55f, 750f)
        tap(55f, 750f)
        frames()
        assertEquals(emptyList<String>(), touches)
        onBackPressedDispatcher.onBackPressed()
        assertEquals(listOf("cancel"), touches)
    }

    @Test fun savingIgnoresRepeatedDoneCancelAndBack() = screen {
        val room = Darkroom(this, GalleryIndex(this))
        val shown = image(240)
        val finish = CompletableDeferred<Unit>()
        val actions = mutableListOf<String>()
        setContent {
            JarvisTheme {
                Editor(kept, room, null, shown, { actions += "saved" }, { actions += "cancel" }) { original, edit ->
                    actions += "start"
                    finish.await()
                    original.copy(edit = edit)
                }
            }
        }
        frames()
        tap(174f, 750f) // square crop
        frames()
        tap(354f, 43f)
        frames(3)
        assertEquals(listOf("start"), actions)
        tap(354f, 43f)
        tap(42f, 43f)
        onBackPressedDispatcher.onBackPressed()
        frames()
        assertEquals(listOf("start"), actions)
        finish.complete(Unit)
        frames()
        assertEquals(listOf("start", "saved"), actions)
    }

    @Test fun cancelledScrubRevertsPreviewAndDoesNotChangeTheSavedFrame() = screen {
        val strip = List(6) { Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888) }
        var preview: Int? = null
        var picked = 1
        var moved = false
        setContent {
            JarvisTheme {
                FrameStrip(strip, picked, null, { moved = true; preview = it }, { preview = null }, { picked = it }, Modifier)
            }
        }
        frames()
        drag(80f, 35f, 230f, 0f, cancel = true)
        frames()
        assertTrue(moved)
        assertEquals(null, preview)
        assertEquals(1, picked)
        drag(80f, 35f, 230f, 0f, cancel = false)
        assertTrue(picked > 1)
    }

    @Test fun cancelledDetailsGestureKeepsTheOriginalLayer() = screen {
        var closed = 0
        var detailsSeen = false
        setContent {
            JarvisTheme {
                Viewer(
                    listOf(item), item.key, emptyMap(), { null }, { false }, false, { null },
                    { detailsSeen = true; null }, {}, { closed++ }, {}, {}, {}, {}, {},
                )
            }
        }
        frames()
        drag(200f, 600f, 0f, -320f, cancel = true)
        frames()
        assertTrue(detailsSeen)
        onBackPressedDispatcher.onBackPressed()
        frames()
        assertEquals(1, closed)
    }

    @Test fun insertingAndFinishingAnImportKeepsAnOlderMomentInView() = screen {
        val shots = List(3) { PhoneShot(Uri.parse("content://fixture/shot/$it"), false, 1000L) }
        var waiting by mutableStateOf(false)
        var leaving by mutableStateOf(false)
        var opened: PhoneShot? = null
        var groups by mutableStateOf(shots.drop(1).map { listOf(it) })
        setContent {
            JarvisTheme {
                Memories(
                    groups, { opened = it }, Modifier.fillMaxSize(),
                    waiting = if (waiting) { modifier -> Box(modifier) } else null,
                    leaving = leaving,
                    onLeft = { waiting = false; leaving = false },
                )
            }
        }
        frames()
        drag(345f, 400f, -290f, 0f, cancel = false)
        frames()
        tap(200f, 400f)
        assertEquals(shots.last(), opened)
        opened = null
        waiting = true
        frames()
        tap(200f, 400f)
        assertEquals(shots.last(), opened)
        opened = null
        groups = shots.map { listOf(it) }
        leaving = true
        frames(110)
        assertFalse(leaving)
        tap(200f, 400f)
        assertEquals(shots.last(), opened)
    }

    @Test fun momentOpensThePhotoThatWasTapped() = screen {
        val shots = List(3) { PhoneShot(Uri.parse("content://fixture/shot/$it"), false, 1000L) }
        var opened: PhoneShot? = null
        setContent { JarvisTheme { MomentCard(shots, { opened = it }, Modifier.fillMaxSize()) } }
        frames()
        tap(325f, 140f)
        assertEquals(shots[1], opened)
        tap(325f, 545f)
        assertEquals(shots[2], opened)
        tap(100f, 360f)
        assertEquals(shots[0], opened)
    }

    @Test fun newPictureImmediatelyUsesItsOwnThumbnail() = screen {
        @Suppress("UNCHECKED_CAST")
        val cache = Images.javaClass.getDeclaredField("cache").apply { isAccessible = true }.get(Images) as LruCache<String, ImageBitmap>
        val other = GalleryItem("pending", CaptureType.PHOTO, 2000L, null, null, null)
        val first = image(240)
        val second = image(40)
        val oldKey = Images.pictureKey(item, 1600)
        val newKey = Images.thumbKey(other)
        cache.put(oldKey, first)
        cache.put(newKey, second)
        try {
            var target by mutableStateOf(item)
            var displayed: ImageBitmap? = null
            setContent { displayed = rememberPicture(target, emptyMap(), 1600).value }
            frames()
            assertSame(first, displayed)
            target = other
            frames(2)
            assertSame(second, displayed)
        } finally {
            cache.remove(oldKey)
            cache.remove(newKey)
        }
    }

    @Test fun backgroundStopsVideoAndReturningDoesNotRestartIt() = screen { controller ->
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(this, uri), ShadowMediaPlayer.MediaInfo(3600000, 10))
        lateinit var playback: Playback
        setContent { playback = rememberPlayback(ClipSource(uri), true) }
        frames()
        assertTrue(playback.playing && playback.player!!.isPlaying)
        controller.pause().stop()
        frames()
        assertFalse(playback.playing)
        assertFalse(playback.player!!.isPlaying)
        controller.restart().start().resume()
        frames()
        assertFalse(playback.playing)
        playback.play()
        assertTrue(playback.playing)
    }

    @Test fun preparingInBackgroundDoesNotAutoplayOnReturn() = screen { controller ->
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(this, uri), ShadowMediaPlayer.MediaInfo(3600000, 500))
        lateinit var playback: Playback
        setContent { playback = rememberPlayback(ClipSource(uri), true) }
        frames(3)
        assertFalse(playback.ready)
        controller.pause().stop()
        frames()
        assertTrue(playback.ready)
        assertFalse(playback.player!!.isPlaying)
        controller.restart().start().resume()
        frames()
        assertFalse(playback.playing)
        assertFalse(playback.player!!.isPlaying)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun busySheetKeepsItsWindowAndContentUntilDismissalIsAllowed() = screen {
        var mounted by mutableStateOf(true)
        var busy by mutableStateOf(false)
        lateinit var sheet: SheetState
        setContent {
            JarvisTheme {
                sheet = rememberJarvisSheetState(!busy)
                if (mounted) JarvisSheet(onDismiss = { mounted = false }, state = sheet, dismissible = !busy) {
                    Box(Modifier.fillMaxWidth().height(300.dp))
                }
            }
        }
        frames()
        val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
        val dispatcher = dialog.onBackPressedDispatcher
        assertEquals(SheetValue.Expanded, sheet.currentValue)
        val expandedY = sheet.requireOffset()
        val height = dialog.window!!.decorView.height
        assertTrue("sheet=$expandedY window=$height", expandedY >= 0f && expandedY + 299 <= height)
        dispatcher.onBackPressed()
        frames(2)
        busy = true
        frames()
        assertTrue(mounted && dialog.isShowing)
        assertEquals(SheetValue.Expanded, sheet.currentValue)
        dispatcher.onBackPressed()
        frames()
        assertTrue(mounted && dialog.isShowing)
        assertEquals(SheetValue.Expanded, sheet.currentValue)
        assertEquals(expandedY, sheet.requireOffset(), 1f)
        busy = false
        frames()
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, 0))
        dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 1f, 0))
        frames()
        assertTrue(mounted && dialog.isShowing)
        assertEquals(SheetValue.Expanded, sheet.currentValue)
        assertEquals(expandedY, sheet.requireOffset(), 1f)
        dispatcher.dispatchOnBackCancelled()
        frames()
        assertTrue(mounted && dialog.isShowing)
        dispatcher.onBackPressed()
        frames()
        assertFalse(mounted)
        assertFalse(dialog.isShowing)
    }

    @Test fun outgoingBackAndDelayedCompletionCannotPopTheCurrentPage() = screen {
        val stack = NavBackStack<NavKey>(HomeKey, SettingsKey)
        stack.openOnce(AboutKey)
        stack.openOnce(AboutKey)
        assertEquals(3, stack.size)
        lateinit var complete: () -> Unit
        setContent {
            JarvisTheme {
                JarvisNavDisplay(stack, { stack.removeLastOrNull() }, entryProvider {
                    entry<HomeKey> {}
                    entry<SettingsKey> {}
                    entry<AboutKey> {
                        complete = LocalBack.current
                        TopBar("About")
                    }
                })
            }
        }
        frames()
        val old = complete
        tap(32f, 42f)
        tap(32f, 42f)
        frames()
        assertEquals(listOf(HomeKey, SettingsKey), stack.toList())
        stack.openOnce(AboutKey)
        frames()
        old()
        assertEquals(AboutKey, stack.last())
        complete()
        assertEquals(SettingsKey, stack.last())
    }

    @Test fun returningToTheChatTabRetainsSearchAndBackClearsItFirst() = screen {
        val stack = NavBackStack<NavKey>(HomeKey, JarvisChatKey)
        lateinit var history: ChatHistoryState
        setContent {
            history = rememberChatHistoryState()
            JarvisNavDisplay(stack, { stack.removeLastOrNull() }, entryProvider {
                entry<HomeKey> {}
                entry<SettingsKey> {}
                entry<JarvisChatKey> { HistorySearchBack(history) }
            })
        }
        frames()
        history.search.value = "radio"
        frames()
        val filtered = history.matches
        val original = history.all
        stack[1] = SettingsKey
        frames()
        stack[1] = JarvisChatKey
        frames()
        assertEquals("radio", history.search.value)
        assertSame(filtered, history.matches)
        history.selected.value = "turn-one"
        frames()
        onBackPressedDispatcher.onBackPressed()
        frames()
        assertEquals(null, history.selected.value)
        assertEquals("radio", history.search.value)
        assertSame(filtered, history.matches)
        onBackPressedDispatcher.onBackPressed()
        frames()
        assertEquals("", history.search.value)
        assertSame(original, history.all)
        assertEquals(JarvisChatKey, stack.last())
        onBackPressedDispatcher.onBackPressed()
        assertEquals(HomeKey, stack.last())
    }

    @Test fun cancelledPermissionsNeverSuggestSettings() {
        assertFalse(needsPermissionSettings(emptyMap()) { error("nothing was requested") })
        assertFalse(needsPermissionSettings(mapOf("mic" to true)) { false })
        assertFalse(needsPermissionSettings(mapOf("mic" to false)) { true })
        assertTrue(needsPermissionSettings(mapOf("mic" to false)) { false })
    }
}
