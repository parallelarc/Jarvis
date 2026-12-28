package com.parallelarc.jarvis.connection

import android.app.KeyguardManager
import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import com.parallelarc.jarvis.jarvis.LiveLens
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import java.io.File
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import okhttp3.WebSocket
import org.json.JSONObject

@Module
@InstallIn(SingletonComponent::class)
interface PairedLensBindings {
    @Binds @IntoSet fun bind(probe: PairedLens): InternetProbe
}

/** Opt-in only. The public development certificate is for browser compatibility, never peer authentication. */
@Singleton
class PairedLens @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lens: LiveLens,
) : InternetProbe {
    internal val measurement = LensCheck(SystemClock::elapsedRealtime) {
        !context.getSystemService(PowerManager::class.java).isInteractive &&
            context.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
            !context.getSystemService(BatteryManager::class.java).isCharging
    }
    private val prefs = context.getSharedPreferences("paired_lens", Context.MODE_PRIVATE)
    private val key = File(context.noBackupFilesDir, "lens.p12")
    val installed get() = lens.enabled
    val url get() = prefs.getString("path", null)?.let { LensServer.ORIGIN + it }
    @Volatile private var running: LensServer? = null
    @Volatile private var fault = "-"

    init { lens.enable(url != null && key.isFile) }

    private fun load(file: File): SSLContext {
        val store = KeyStore.getInstance("PKCS12")
        val empty = charArrayOf()
        file.inputStream().use { store.load(it, empty) }
        val name = store.aliases().toList().single { store.isKeyEntry(it) }
        val leaf = store.getCertificate(name) as X509Certificate
        leaf.checkValidity()
        require(leaf.subjectAlternativeNames.any { it[1] == "*.lanip.dev" })
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(store, empty)
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    private fun bundle(): String {
        fun asset(name: String) = context.assets.open("live/$name").bufferedReader().use { it.readText() }
        return asset("index.html").replace("/*LENS_CSS*/", asset("lens.css"))
            .replace("/*ORB_JS*/", asset("orb.js")).replace("/*LIVE_JS*/", asset("live.js"))
    }

    fun prepare() = if (context.getExternalFilesDir(null) != null) "ready to import" else "storage unavailable"

    @Synchronized fun install(): String {
        val incoming = File(requireNotNull(context.getExternalFilesDir(null)), "lens.p12")
        require(incoming.length() in 1..65_536L)
        val tls = load(incoming)
        val path = prefs.getString("path", null) ?: "/lens/" + UUID.randomUUID().toString().replace("-", "") + "/"
        val next = LensServer(tls, path, bundle(), lens, measurement)
        try {
            incoming.copyTo(key, overwrite = true)
            check(prefs.edit().putString("path", path).commit())
        } catch (e: Exception) {
            next.close()
            throw e
        } finally {
            incoming.delete()
        }
        running?.close()
        running = next
        lens.enable(true)
        return LensServer.ORIGIN + path
    }

    @Synchronized fun remove() {
        lens.enable(false)
        running?.close()
        running = null
        prefs.edit().clear().commit()
        key.delete()
    }

    fun status() = "installed=${lens.enabled} " + (running?.status() ?: "waiting fault=$fault")

    override fun ownsLocalPage(port: Int) = lens.enabled && port == LensServer.PORT
    override fun observeDns(packet: ByteArray) = Unit
    override fun online(ws: WebSocket, supportsPortal: Boolean) = Unit
    override fun offline(ws: WebSocket) = Unit
    override fun receive(ws: WebSocket, message: JSONObject) = Unit

    @Synchronized override fun connect(address: ByteArray, port: Int): Socket? {
        if (!lens.enabled || !LensServer.matches(address, port)) return null
        // Fail closed here. This virtual destination is never a request to a host on the LAN.
        try {
            val server = running ?: LensServer(load(key), requireNotNull(prefs.getString("path", null)), bundle(), lens, measurement)
                .also { running = it }
            return server.connect()
        } catch (e: Exception) {
            fault = e.javaClass.simpleName
            throw e
        }
    }
}
