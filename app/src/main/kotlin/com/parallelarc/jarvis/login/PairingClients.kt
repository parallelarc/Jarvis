package com.parallelarc.jarvis.login

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Properties

/** One imported Meta app configuration, kept only for this process. */
class PairingClients {
    enum class Role { HARDWARE, AR, FRL }

    private class Config(val hardware: String, val ar: String, val frl: String) {
        fun token(role: Role): String = when (role) {
            Role.HARDWARE -> hardware
            Role.AR -> ar
            Role.FRL -> frl
        }
    }

    @Volatile private var imported: Config? = null

    /** Validate all of [input] before replacing the current imported configuration. */
    @Synchronized
    fun load(input: InputStream) {
        val bytes = try {
            readBounded(input)
        } catch (error: IOException) {
            throw invalid("the input could not be read")
        }
        val properties = try {
            UniqueProperties().apply { load(ByteArrayInputStream(bytes)) }
        } catch (error: Exception) {
            throw invalid("the properties could not be parsed")
        }
        val keys = properties.stringPropertyNames()
        val family = FAMILIES.firstOrNull { candidate -> keys.all { candidate.values.contains(it) } }
            ?: throw invalid("keys must be one complete JARVIS_ or VISOR_ set")
        if (keys.size != family.size) throw invalid("keys must be one complete JARVIS_ or VISOR_ set")

        val config = Config(
            hardware = value(properties, family.getValue(Role.HARDWARE), "HW|"),
            ar = value(properties, family.getValue(Role.AR), "AR|"),
            frl = value(properties, family.getValue(Role.FRL), "FRL|"),
        )
        imported = config
    }

    /** The imported token for [role], or null when no valid configuration was imported. */
    fun token(role: Role): String? = imported?.token(role)

    /** Forget only the imported configuration. */
    @Synchronized
    fun clear() {
        imported = null
    }

    private fun value(properties: Properties, key: String, prefix: String): String {
        val token = properties.getProperty(key).trim()
        if (token.isEmpty()) throw invalid("$key is blank")
        if (token.contains("...")) throw invalid("$key is a placeholder")
        if (!token.startsWith(prefix) || token.length == prefix.length || token.any { it.isWhitespace() || it.isISOControl() }) throw invalid("$key has the wrong role prefix")
        return token
    }

    private fun readBounded(input: InputStream): ByteArray {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next == -1) return bytes.toByteArray()
            if (bytes.size() >= MAX_BYTES) throw invalid("the input is larger than 8 KiB")
            bytes.write(next)
        }
    }

    private class UniqueProperties : Properties() {
        override fun put(key: Any?, value: Any?): Any? {
            if (containsKey(key)) throw IllegalArgumentException("duplicate key")
            return super.put(key, value)
        }
    }

    companion object {
        const val MAX_BYTES = 8 * 1024

        private val FAMILIES = listOf(
            mapOf(
                Role.HARDWARE to "JARVIS_META_HW_TOKEN",
                Role.AR to "JARVIS_META_AR_TOKEN",
                Role.FRL to "JARVIS_META_FRL_TOKEN",
            ),
            mapOf(
                Role.HARDWARE to "VISOR_META_HW_TOKEN",
                Role.AR to "VISOR_META_AR_TOKEN",
                Role.FRL to "VISOR_META_FRL_TOKEN",
            ),
        )

        private fun invalid(reason: String) = IllegalArgumentException("invalid pairing config: $reason")
    }
}
