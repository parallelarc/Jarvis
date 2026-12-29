package com.parallelarc.jarvis.login

import android.content.Context
import android.os.Build
import com.parallelarc.jarvis.core.identity.HttpPost
import com.parallelarc.jarvis.core.identity.KeystoreSealer
import com.parallelarc.jarvis.core.identity.UrlConnectionPost
import com.parallelarc.jarvis.core.identity.bloks.BloksClient
import com.parallelarc.jarvis.core.identity.bloks.BloksHost
import com.parallelarc.jarvis.core.identity.bloks.BloksSession
import com.parallelarc.jarvis.core.identity.pyUrlencode
import com.parallelarc.jarvis.core.identity.token.AuthorizeRequest
import com.parallelarc.jarvis.core.identity.token.SessionEnded
import com.parallelarc.jarvis.core.identity.token.Token
import com.parallelarc.jarvis.core.identity.token.withToken
import com.parallelarc.jarvis.core.identity.token.WebLoginSource
import com.parallelarc.jarvis.log.EventLog
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/** The Meta login, sealed on disk. */
@Singleton
class MetaLogin @Inject constructor(
    @ApplicationContext private val context: Context,
    private val log: EventLog,
) {
    private val pairing = PairingClients()

    val source = WebLoginSource(
        cacheFile = File(context.filesDir, "meta_login.sealed"),
        sealer = KeystoreSealer(alias = "visor.meta.login"),
        appToken = { checkNotNull(configured(PairingClients.Role.AR)) { "Missing Meta app configuration" } },
    )

    sealed interface Status {
        data object LoggedOut : Status
        data object Working : Status
        data object LoggedIn : Status
        data object Failed : Status
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow<Status>(Status.LoggedOut)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** The request the login page is showing, or null when no login is under way. */
    var pending: AuthorizeRequest? = null
        private set

    init {
        refresh()
    }

    /** Reads the sealed login off the main thread; a login under way is left as it is. */
    fun refresh() {
        scope.launch {
            if (_status.value !is Status.Working) _status.value = if (source.hasCachedLogin) Status.LoggedIn else Status.LoggedOut
        }
    }

    fun begin(): AuthorizeRequest = source.begin().also {
        pending = it
        log.add("Login: opening Meta's login page")
    }

    private fun configured(role: PairingClients.Role): String? {
        pairing.token(role)?.let { return it }
        val built = when (role) {
            PairingClients.Role.HARDWARE -> com.parallelarc.jarvis.core.identity.BuildConfig.META_HW_TOKEN
            PairingClients.Role.AR -> com.parallelarc.jarvis.core.identity.BuildConfig.META_AR_TOKEN
            PairingClients.Role.FRL -> com.parallelarc.jarvis.core.identity.BuildConfig.META_FRL_TOKEN
        }
        return built.ifBlank { null }
    }

    /** Replace the build's Meta app configuration for this session only. Nothing is published unless the whole file is valid. */
    fun importPairingConfig(input: InputStream) {
        pairing.load(input)
    }

    /** True when provisioning has its app tokens and a cached Meta login. */
    fun canProvision(): Boolean =
        configured(PairingClients.Role.HARDWARE) != null &&
            configured(PairingClients.Role.AR) != null &&
            status.value == Status.LoggedIn

    /** True when a native Meta login can be started. */
    fun canSignIn(): Boolean =
        configured(PairingClients.Role.HARDWARE) != null &&
            configured(PairingClients.Role.AR) != null &&
            configured(PairingClients.Role.FRL) != null

    /** The imported hardware token, or this build's default. */
    fun hardwareToken(): String = configured(PairingClients.Role.HARDWARE)
        ?: throw IllegalStateException("no Meta hardware app token is configured")

    /** Forget only the imported application configuration; the build defaults and cached login remain. */
    fun clearPairingConfig() = pairing.clear()

    /** One query on Meta's ar GraphQL as the user, its answer as text. A token Meta has dropped is replaced, once. */
    fun graphql(name: String, doc: String, variables: String): String {
        val body = pyUrlencode(
            linkedMapOf(
                "fb_api_req_friendly_name" to name, "client_doc_id" to doc, "variables" to variables,
                "method" to "post", "locale" to "en_US", "pretty" to "false", "format" to "json",
            ),
        ).toByteArray()
        return source.withToken { token ->
            post(token, body).also { answer ->
                // OAuthException 190: the session behind the token has ended.
                if (runCatching { JSONObject(answer).optJSONObject("error")?.optInt("code") }.getOrNull() == 190) throw SessionEnded()
            }
        }
    }

    private fun post(token: Token, body: ByteArray): String =
        String(UrlConnectionPost.post(GRAPH_URL, mapOf("Authorization" to "OAuth ${token.value}", "Content-Type" to "application/x-www-form-urlencoded"), body).body)

    /** A native login session (Meta's Bloks screens) for the request [begin] made. */
    fun nativeSession(darkMode: Boolean, host: BloksHost): BloksSession {
        val http = HttpPost { url, headers, body -> UrlConnectionPost.post(url, headers, body) }
        val client = BloksClient(
            token = configured(PairingClients.Role.FRL).orEmpty(),
            locale = Locale.getDefault().toString(),
            androidRelease = Build.VERSION.RELEASE,
            apiLevel = Build.VERSION.SDK_INT,
            http = http,
        )
        return BloksSession(
            client,
            deviceId,
            darkMode,
            log = {},
            trace = {},
            host = host,
        )
    }

    /** How the native login ended: a code is exchanged for the FRLA, a token is the FRLA. */
    fun finishNative(outcome: BloksSession.Outcome) {
        pending = null
        when (outcome) {
            is BloksSession.Outcome.Cancelled -> {
                log.add("Login: closed before the end")
                refresh()
            }
            is BloksSession.Outcome.Failed -> {
                log.add("Login: authorization failed")
                _status.value = Status.Failed
            }
            is BloksSession.Outcome.Code -> complete("Login: Meta handed a code; exchanging it") { source.finishCode(outcome.code) }
            is BloksSession.Outcome.Token -> complete("Login: Meta handed the account token") { source.finishToken(outcome.accessToken) }
        }
    }

    private fun complete(note: String, work: () -> Unit) {
        _status.value = Status.Working
        scope.launch {
            _status.value = try {
                log.add(note)
                work()
                log.add("Login: logged in to Meta")
                Status.LoggedIn
            } catch (error: Exception) {
                log.add("Login: session exchange failed")
                Status.Failed
            }
        }
    }

    companion object {
        private const val GRAPH_URL = "https://ar-genai.graph.meta.com/graphql"

        /** Every Bloks call of the last native login, shared with the event log. */
        fun traceFile(context: Context): File = File(context.filesDir, "bloks-trace.log")
    }

    @Volatile
    private var cachedDeviceId: String? = null

    /** One id per install, as the Meta app keeps its `device_id`: the login's server state is tied to it. */
    val deviceId: String
        get() = cachedDeviceId ?: synchronized(this) {
            cachedDeviceId ?: run {
                val prefs = context.getSharedPreferences("meta_login", Context.MODE_PRIVATE)
                (prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() })
                    .also { cachedDeviceId = it }
            }
        }

    /** The cached FRLA and its device id for an encrypted backup, or null when logged out. */
    fun exportLogin(): Pair<String, String>? {
        val frla = source.cachedToken() ?: return null
        return frla to deviceId
    }

    /** Restores a cached Meta login from an encrypted backup, resealing it under this phone's keystore. */
    fun restoreLogin(frla: String, deviceId: String?) {
        if (!deviceId.isNullOrBlank()) {
            synchronized(this) {
                context.getSharedPreferences("meta_login", Context.MODE_PRIVATE).edit().putString("device_id", deviceId).apply()
                cachedDeviceId = deviceId
            }
        }
        source.finishToken(frla)
        _status.value = Status.LoggedIn
        log.add("Login: restored Meta login from backup")
    }

    /** Forget the cached login. */
    fun logOut() {
        source.logOut()
        _status.value = Status.LoggedOut
        log.add("Login: logged out of Meta")
    }
}
