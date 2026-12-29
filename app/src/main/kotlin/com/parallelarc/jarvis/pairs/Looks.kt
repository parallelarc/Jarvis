package com.parallelarc.jarvis.pairs

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.parallelarc.jarvis.BuildConfig
import com.parallelarc.jarvis.R
import com.parallelarc.jarvis.core.connection.GlassesConnection
import com.parallelarc.jarvis.core.identity.look.GlassesLook
import com.parallelarc.jarvis.core.identity.look.fetchGlassesLook
import com.parallelarc.jarvis.core.identity.look.fetchPairPictures
import com.parallelarc.jarvis.core.identity.token.withToken
import com.parallelarc.jarvis.log.EventLog
import com.parallelarc.jarvis.login.MetaLogin
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Why the look is not known. */
enum class LookProblem { LOGGED_OUT, NO_RECORD, FAILED }

/** The companion uses saved frame and lens details. Cloud lookups are retained for debug builds. */
@Singleton
class Looks @Inject constructor(
    @ApplicationContext private val appContext: Context,
    connection: GlassesConnection,
    private val login: MetaLogin,
    private val log: EventLog,
) {
    private val prefs = appContext.getSharedPreferences("look", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var serial: String? = null
    private val _look = MutableStateFlow<GlassesLook?>(null)
    private val _asking = MutableStateFlow(false)
    private val _problem = MutableStateFlow<LookProblem?>(null)

    /** The look of the glasses Jarvis is set up for, once known. */
    val look: StateFlow<GlassesLook?> = _look.asStateFlow()
    val asking: StateFlow<Boolean> = _asking.asStateFlow()
    val problem: StateFlow<LookProblem?> = _problem.asStateFlow()

    private val _all = MutableStateFlow(
        prefs.all.mapNotNull { (key, text) ->
            if (key.startsWith(LOOK) && text is String) decode(text)?.let { key.removePrefix(LOOK).let { s -> s to applied(s, it) } } else null
        }.toMap(),
    )

    /** Every pair's look known so far, by serial: the home shows each pair as it is. */
    val all: StateFlow<Map<String, GlassesLook>> = _all.asStateFlow()

    /** The lenses the person chose for [serial] over Meta's record, or null to go by Meta's. */
    fun lensChoice(serial: String): String? = prefs.getString(LENS + serial, null)

    /**
     * Sets [serial]'s lenses to [lens], one of [LENS_CHOICES], or back to Meta's record with null: lenses swapped at an
     * optician's, such as prescription ones, are not in Meta's records.
     */
    fun setLens(serial: String, lens: String?) {
        prefs.edit().apply { if (lens == null) remove(LENS + serial) else putString(LENS + serial, lens) }.apply()
        val meta = prefs.getString(LOOK + serial, null)?.let(::decode) ?: return
        val look = applied(serial, meta)
        _all.value = _all.value + (serial to look)
        if (this.serial == serial) _look.value = look
    }

    /** Meta's [look] with the lenses the person chose for [serial], if any. */
    private fun applied(serial: String, look: GlassesLook): GlassesLook {
        val lens = lensChoice(serial) ?: return look
        val name = LENS_NAMES[lens]?.let(appContext::getString) ?: lens
        return look.copy(lens = lens, lensName = name)
    }

    /** Ask again now, whatever was answered before. */
    fun retry() {
        val serial = serial ?: return
        scope.launch { ensure(serial, force = true) }
    }

    private val _pictures = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())

    /** Each pair as Meta pictures it, by serial: only in memory, asked for again at each launch. */
    val pictures: StateFlow<Map<String, ImageBitmap>> = _pictures.asStateFlow()
    private val picturing = Mutex()
    private val askedPictures = mutableSetOf<String>()

    init {
        scope.launch {
            val current = combine(connection.pair, connection.state.map { it.info?.serial }) { pair, told -> pair ?: told }
                .distinctUntilChanged()
            if (BuildConfig.DEBUG) {
                combine(current, login.status) { selected, _ -> selected }
                    .collect { selected -> if (selected != null) ensure(selected, force = false) }
            } else {
                current.collect { selected ->
                    serial = selected
                    _look.value = selected?.let { _all.value[it] }
                }
            }
        }
    }

    /** Ask Meta once per launch for the picture of [serial]; a failed query is asked again. */
    fun wantPicture(serial: String) {
        scope.launch {
            picturing.withLock {
                if (serial in _pictures.value || serial in askedPictures || !login.source.hasCachedLogin) return@withLock
                val where = runCatching { login.source.withToken { fetchPairPictures(it, listOf(serial)) } }
                    .onFailure { log.add("Pictures: ${it.message}") }.getOrNull() ?: return@withLock
                askedPictures += serial
                val picture = where[serial] ?: return@withLock
                // The app is dark: the picture made for a dark background.
                val bitmap = runCatching { download(picture.dark ?: picture.light) }.onFailure { log.add("Pictures: $serial: ${it.message}") }.getOrNull()
                if (bitmap != null) _pictures.value = _pictures.value + (serial to bitmap)
            }
        }
    }

    private fun download(url: String): ImageBitmap {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 20_000
            val bytes = connection.inputStream.use { it.readBytes() }
            return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "not an image" }.asImageBitmap()
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun ensure(serial: String, force: Boolean) = lock.withLock {
        this.serial = serial
        wantPicture(serial)
        val kept = _all.value[serial]
        _look.value = kept
        if (kept != null) {
            _problem.value = null
            return@withLock
        }
        _asking.value = true
        val (look, problem) = fetch(serial, force)
        // The pair may have changed while Meta answered.
        if (this.serial == serial) {
            if (look != null) _look.value = look
            _problem.value = problem
        }
        _asking.value = false
    }

    /** [serial]'s look from Meta, or why there is none. */
    private suspend fun fetch(serial: String, force: Boolean): Pair<GlassesLook?, LookProblem?> {
        if (!login.source.hasCachedLogin) return null to LookProblem.LOGGED_OUT
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(NO_RECORD + serial, 0) < RETRY_MS) return null to LookProblem.NO_RECORD
        // Only language and country: Android adds the regional preferences to the default locale's name.
        val locale = Locale.getDefault().let { if (it.country.isEmpty()) "en_US" else "${it.language}_${it.country}" }
        return runCatching { login.source.withToken { fetchGlassesLook(it, serial, locale) } }.fold(
            onSuccess = { look ->
                if (look == null) {
                    log.add("Look: Meta has no record of $serial")
                    prefs.edit().putLong(NO_RECORD + serial, now).apply()
                    null to LookProblem.NO_RECORD
                } else {
                    log.add("Look: ${look.style} ${look.color} ${look.lens}")
                    prefs.edit().putString(LOOK + serial, encode(look)).apply()
                    val shown = applied(serial, look)
                    _all.value = _all.value + (serial to shown)
                    shown to null
                }
            },
            onFailure = {
                log.add("Look: ${it.message}")
                null to LookProblem.FAILED
            },
        )
    }

    private fun encode(l: GlassesLook) = JSONObject()
        .put("style", l.style).put("styleName", l.styleName).put("color", l.color).put("colorName", l.colorName)
        .put("lens", l.lens).put("lensName", l.lensName).put("size", l.size).toString()

    private fun decode(text: String): GlassesLook? = runCatching {
        val o = JSONObject(text)
        fun s(k: String) = o.optString(k).takeIf { it.isNotEmpty() && o.has(k) && !o.isNull(k) }
        GlassesLook(s("style"), s("styleName"), s("color"), s("colorName"), s("lens"), s("lensName"), s("size"))
    }.getOrNull()

    companion object {
        private const val LOOK = "look_"
        private const val LENS = "lens_"

        /** The lenses the person may choose, as codes the stage tints, with their names. */
        val LENS_NAMES: Map<String, Int> = linkedMapOf(
            "BLUE" to R.string.glasses_lens_blue,
            "G15GREEN" to R.string.glasses_lens_green,
            "GRAPHITE" to R.string.glasses_lens_graphite,
            "CLEAR" to R.string.glasses_lens_clear,
        )
        val LENS_CHOICES: List<String> get() = LENS_NAMES.keys.toList()
        private const val NO_RECORD = "no_record_"
        private const val RETRY_MS = 24 * 60 * 60 * 1000L
    }
}
