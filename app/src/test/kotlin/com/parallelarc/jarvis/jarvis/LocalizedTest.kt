package com.parallelarc.jarvis.jarvis

import android.app.Application
import com.parallelarc.jarvis.AppLanguage
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Run presentation checks against packaged Android resources, independent of the build machine locale. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE, qualifiers = "zh-rCN")
abstract class LocalizedTest {
    @Before fun loadLanguage() {
        AppLanguage.start(RuntimeEnvironment.getApplication())
    }
}
