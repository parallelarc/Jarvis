package com.parallelarc.jarvis

import android.app.Application
import android.content.res.Configuration
import com.parallelarc.jarvis.core.session.DataXConnection
import com.parallelarc.jarvis.core.transport.FileTrace
import com.parallelarc.jarvis.jarvis.JarvisBridge
import com.parallelarc.jarvis.log.LogFeed
import com.parallelarc.jarvis.outside.KitHost
import com.parallelarc.jarvis.update.Updates
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import javax.inject.Inject

/** Starts the log feed, so the event log records from the first moment, the update check, and the VDK. */
@HiltAndroidApp
class JarvisApp : Application() {

    @Inject
    lateinit var logFeed: LogFeed

    @Inject
    lateinit var updates: Updates

    @Inject
    lateinit var kit: KitHost

    @Inject
    lateinit var jarvis: JarvisBridge

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLanguage.refresh(this)
    }

    override fun onCreate() {
        AppLanguage.start(this)
        super.onCreate()
        // Debug builds keep every DataX message in files/datax.log.
        if (BuildConfig.DEBUG) DataXConnection.trace = FileTrace(File(filesDir, "datax.log"))
        updates.start()
        kit.start()
        jarvis.ensureStarted()
    }
}
