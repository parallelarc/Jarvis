@file:OptIn(KitInternal::class)

package com.parallelarc.jarvis.dat

import com.parallelarc.jarvis.appString
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.connection.GlassesLink
import com.parallelarc.jarvis.core.identity.appstore.fetchEntitlements
import com.parallelarc.jarvis.core.identity.appstore.grantEntitlement
import com.parallelarc.jarvis.core.identity.token.withToken
import com.parallelarc.jarvis.core.media.AirshipReceiver
import com.parallelarc.jarvis.core.media.AppInstall
import com.parallelarc.jarvis.core.session.LinkState
import com.parallelarc.jarvis.core.settings.GlassesSettings
import com.parallelarc.jarvis.core.settings.PERMISSIONS_NAMESPACE
import com.parallelarc.jarvis.core.settings.permissionObject
import com.macedonga.visor.kit.KitException
import com.macedonga.visor.kit.protocol.ErrorCode
import com.macedonga.visor.kit.protocol.KitInternal
import com.parallelarc.jarvis.log.EventLog
import com.parallelarc.jarvis.login.MetaLogin
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.PrivateKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The steps of setting a pair up for Meta's toolkit, in order. */
enum class ToolkitStep { KEY, APP, MANIFEST, PERMISSIONS }

/** Where the setup is, for its screen and its notification. */
sealed interface ToolkitProgress {
    data object Idle : ToolkitProgress

    /** Waiting for the person to allow the setup that [app] needs. */
    data class Asking(val app: String) : ToolkitProgress

    /** At [step]; [fraction] while the toolkit app downloads. */
    data class Running(val step: ToolkitStep, val fraction: Float? = null) : ToolkitProgress
    data object Ready : ToolkitProgress
    data class Failed(val step: ToolkitStep?, val reason: String, val code: String) : ToolkitProgress
}

/** A pair set up for the toolkit: what an app link to it needs. */
class ToolkitReady(val address: String, val appKey: PrivateKey, val appPublicKey: ByteArray, val version: Long, val salt: ByteArray)

/**
 * Sets the active pair up for Meta's device access toolkit, once, as the Meta app sets one up for a DAT app: the
 * developer toolkit app from Meta's store, a constellation manifest that lists Jarvis's app key (Jarvis signs it and
 * becomes its authority, as the Meta app was), and the glasses' grants to Jarvis (developer mode, motion, display,
 * inputs). The person allows it once; every step shows on [progress].
 */
@Singleton
class Toolkit @Inject constructor(
    @ApplicationContext private val context: Context,
    private val connection: GlassesConnection,
    private val store: ToolkitStore,
    private val manifests: Manifests,
    private val settings: GlassesSettings,
    private val login: MetaLogin,
    private val airship: AirshipReceiver,
    private val log: EventLog,
) {
    private val _progress = MutableStateFlow<ToolkitProgress>(ToolkitProgress.Idle)
    val progress: StateFlow<ToolkitProgress> = _progress.asStateFlow()

    private val setup = Mutex()
    private var answer: CompletableDeferred<Boolean>? = null

    /** The active pair, set up, or a [KitException] saying why not. [app] is the name the request shows. */
    suspend fun ready(app: String, onSetup: (asking: Boolean) -> Unit = {}): ToolkitReady = setup.withLock {
        val info = connection.state.value.info
        val address = (connection.state.value.target?.link as? GlassesLink.Bluetooth)?.address
        if (connection.state.value.link != LinkState.READY || info == null || address == null) {
            throw KitException(ErrorCode.NOT_CONNECTED, "The glasses are not connected.")
        }
        val (appKey, appPublic) = store.appKey()
        val current = store.pair(info.serial)
        if (current != null && current.granted && current.format == MANIFEST_FORMAT && manifests.devices(info.serial, address, info.build).map { it.publicKey.toHexString() }.toSet() == current.devices) {
            return ToolkitReady(address, appKey, appPublic, current.version, current.salt)
        }
        try {
            runToolkitSetup(_progress, context::getString) {
                if (!store.allowed) {
                    onSetup(true)
                    ask(app)
                    store.allowed = true
                } else {
                    step(ToolkitStep.KEY)
                    open()
                }
                onSetup(false)
                val pair = run(info.serial, address, info.build, info.wearablesRelease)
                ToolkitReady(address, appKey, appPublic, pair.version, pair.salt)
            }
        } finally {
            notification(null)
            (_progress.value as? ToolkitProgress.Failed)?.let {
                log.add("Toolkit: setup failed at ${it.step}: ${it.code}")
            }
        }
    }

    /** The person's answer from [ToolkitActivity]. */
    fun answer(allowed: Boolean) {
        answer?.complete(allowed)
    }

    /** Forgets the outcome shown, once its screen is gone. */
    fun dismiss() {
        if (_progress.value is ToolkitProgress.Ready || _progress.value is ToolkitProgress.Failed) _progress.value = ToolkitProgress.Idle
    }

    private suspend fun ask(app: String) {
        val waiting = CompletableDeferred<Boolean>().also { answer = it }
        try {
            _progress.value = ToolkitProgress.Asking(app)
            open()
            val allowed = withTimeoutOrNull(ASK_MS) { waiting.await() }
                ?: throw KitException(ErrorCode.TIMEOUT, "Setup confirmation timed out.", reason = "setup_timeout")
            if (!allowed) throw KitException(ErrorCode.REFUSED, "Setup declined.", reason = "setup_declined")
        } finally {
            answer = null
            waiting.cancel()
        }
    }

    // Jarvis's companion device association lets it open its screen from the background.
    private fun open() {
        context.startActivity(Intent(context, ToolkitActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private suspend fun run(serial: String, address: String, build: String, release: String): ToolkitPair {
        step(ToolkitStep.KEY)
        manifests.receiptKey(address, serial)

        step(ToolkitStep.APP)
        installToolkitApp(serial, release)

        step(ToolkitStep.MANIFEST)
        val pair = manifests.install(serial, address, build)

        step(ToolkitStep.PERMISSIONS)
        val grants = GRANTS.map { permissionObject(context.packageName, "android.permission.$it", "ALWAYS") }
        settings.readNamespace(PERMISSIONS_NAMESPACE, grants) ?: throw KitException(ErrorCode.FAILED, "The glasses did not take the toolkit's permissions.")
        return pair.copy(granted = true).also { store.save(serial, it) }
    }

    private suspend fun installToolkitApp(serial: String, release: String) {
        val install = AppInstall(connection, airship)
        if ("installed=true" in install.query(TOOLKIT_APP)) return
        // The store lists the toolkit app only once the account holds it; the Meta app grants it on its first install.
        suspend fun offers() = withContext(Dispatchers.IO) {
            login.source.withToken { fetchEntitlements(it, serial, release) }
        }
        var held = offers()
        if (held.none { it.packageName == TOOLKIT_APP }) {
            withContext(Dispatchers.IO) { login.source.withToken { grantEntitlement(it, TOOLKIT_APP_ID) } }
            held = offers()
        }
        val offer = held.firstOrNull { it.packageName == TOOLKIT_APP }
        if (offer == null) {
            log.add("Toolkit: the store lists ${held.size} apps for these glasses on release \"$release\": ${held.joinToString { "${it.name} (${it.packageName})" }}")
            throw KitException(ErrorCode.UNSUPPORTED, "Meta's store has no toolkit app for these glasses on this account.", reason = "no_toolkit_app")
        }
        val apk = File(context.cacheDir, "toolkit/${offer.packageName}-${offer.versionCode}.apk")
        download(offer.downloadUrl, offer.sha256, apk)
        step(ToolkitStep.APP, null)
        val result = install.install(apk, offer.packageName, offer.versionCode) { log.add("Toolkit: $it") }
        apk.delete()
        if ("installed=true" !in install.query(TOOLKIT_APP)) throw KitException(ErrorCode.FAILED, "The glasses did not install the toolkit app: $result")
    }

    private suspend fun download(url: String, sha256: String, file: File) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.setRequestProperty("Authorization", "OAuth ${login.source.get().value}")
            c.connectTimeout = 30_000
            c.readTimeout = 60_000
            if (c.responseCode != 200) throw KitException(ErrorCode.FAILED, "Meta's store answered ${c.responseCode} for the toolkit app.")
            val total = c.contentLengthLong.takeIf { it > 0 }
            val digest = MessageDigest.getInstance("SHA-256")
            var have = 0L
            file.outputStream().use { out ->
                c.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        have += n
                        if (total != null) step(ToolkitStep.APP, have.toFloat() / total)
                    }
                }
            }
            if (sha256.isNotEmpty() && digest.digest().toHexString() != sha256.lowercase()) {
                file.delete()
                throw KitException(ErrorCode.FAILED, "The toolkit app's download did not match Meta's checksum.")
            }
        } finally {
            c.disconnect()
        }
    }

    /** svc10's answer to GET_VERSION, or null when the glasses say nothing within five seconds. */
    private fun step(step: ToolkitStep, fraction: Float? = null) {
        val next = ToolkitProgress.Running(step, fraction)
        if (_progress.value == next) return
        _progress.value = next
        if (fraction == null) log.add("Toolkit: ${step.name.lowercase()}")
        notification(next)
    }

    // While the setup runs, a notification shows its step; tapping it opens the setup's screen.
    private fun notification(running: ToolkitProgress.Running?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (running == null) return manager.cancel(NOTIFICATION_ID)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, appString(R.string.toolkit_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, ToolkitActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
        val percent = running.fraction?.let { (it * 100).toInt() }
        manager.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_jarvis)
                .setContentTitle(appString(R.string.toolkit_notification))
                .setContentText(appString(stepText(running.step)))
                .setProgress(100, percent ?: 0, percent == null)
                .setOngoing(true)
                .setContentIntent(open)
                .build(),
        )
    }

    companion object {
        const val TOOLKIT_APP = "com.meta.wearable.dat.developer"
        // Its store item, the same for every model ("DevMode DWA").
        private const val TOOLKIT_APP_ID = "959779766592476"
        private const val CHANNEL = "toolkit"
        private const val NOTIFICATION_ID = 7009
        private const val ASK_MS = 120_000L

        /** The glasses' permissions the toolkit app checks for Jarvis's package. */
        private val GRANTS = listOf("DEV_MODE", "IMU", "DISPLAY", "INPUTS")

        fun stepText(step: ToolkitStep): Int = when (step) {
            ToolkitStep.KEY -> R.string.toolkit_step_key
            ToolkitStep.APP -> R.string.toolkit_step_app
            ToolkitStep.MANIFEST -> R.string.toolkit_step_manifest
            ToolkitStep.PERMISSIONS -> R.string.toolkit_step_permissions
        }
    }
}
