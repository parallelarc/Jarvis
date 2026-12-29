package com.parallelarc.jarvis

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.parallelarc.jarvis.connection.GlassesService
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.GlassesLink
import com.parallelarc.jarvis.core.design.JarvisTheme
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.log.EventLog
import com.parallelarc.jarvis.phone.askCompanionOnce
import com.parallelarc.jarvis.phone.observeCompanions
import com.parallelarc.jarvis.update.Updates
import com.parallelarc.jarvis.update.openLink
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** Hosts every screen; notifications, shortcuts and the tile open their place here. */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var updates: Updates
    @Inject lateinit var connection: GlassesConnection
    @Inject lateinit var log: EventLog

    private val association = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }

    /** Places to open, from a notification: each is taken once. */
    private val opens = Channel<OpenRequest>(Channel.CONFLATED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val open = if (savedInstanceState == null) intent?.getStringExtra(EXTRA_OPEN) else null
        if (open != null) take(open, intent)
        // The mark opens the app where the system splash leaves it, unless the launch goes straight somewhere else.
        val mark = savedInstanceState == null && open == null
        setContent {
            JarvisTheme { JarvisNav(opens.receiveAsFlow(), mark) }
        }
        // Connected glasses, with Jarvis in front: the moment to ask for them as companion device.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                connection.state.map { s -> (s.target?.link as? GlassesLink.Bluetooth)?.address?.takeIf { s.link == LinkState.READY } }
                    .distinctUntilChanged().filterNotNull()
                    .collect { address -> askCompanionOnce(this@MainActivity, address) { association.launch(IntentSenderRequest.Builder(it).build()) } }
            }
        }
    }

    // Also after the system's association dialog, which returns here.
    override fun onResume() {
        super.onResume()
        observeCompanions(this, log)
        GlassesService.hearInBackground(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN)?.let { take(it, intent) }
    }

    // The update notification comes here, not to the browser: a PendingIntent stays explicit.
    private fun take(open: String, intent: Intent) {
        if (open == OPEN_UPDATE) updates.newer.value?.let { openLink(this, it.url) }
        else opens.trySend(OpenRequest(open, intent.getStringExtra(EXTRA_MEDIA)))
    }

    companion object {
        const val OPEN_UPDATE = "update"
        const val EXTRA_MEDIA = "media"
        const val EXTRA_OPEN = "open"
        const val OPEN_GALLERY = "gallery"
        const val OPEN_LIVE = "live"
        const val OPEN_JARVIS_CHAT = "jarvis_chat"
        const val OPEN_META_AI = "metaai"
        const val OPEN_ACCOUNTS = "accounts"
    }
}

internal data class OpenRequest(val place: String, val media: String? = null)
