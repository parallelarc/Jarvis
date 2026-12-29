package com.parallelarc.jarvis.core.identity

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Where the single paired glasses' identity bundle lives. */
class IdentityStore(directory: File, private val sealer: Sealer) {

    private val directory: File = directory.absoluteFile

    private val firstPairing = AtomicBoolean(false)

    private val path: File get() = File(directory, STORE_FILE)

    @Synchronized
    private fun readRaw(): List<IdentityBundle> {
        if (!path.exists()) return emptyList()
        return bundlesFromJson(String(sealer.unseal(path.readBytes()), Charsets.UTF_8))
    }

    /** Whether a pair record, an unreadable store or a stale selector must be protected. */
    @Synchronized
    fun hasPairRecord(): Boolean = try {
        currentPath.exists() || readRaw().isNotEmpty()
    } catch (_: Exception) {
        true
    }

    /** Reserve first pairing, run [block] without holding a lock, and commit only while the store stays empty. */
    suspend fun provisionFirst(block: suspend () -> IdentityBundle): IdentityBundle? {
        if (!reserveFirstPairing()) return null
        return try {
            val bundle = block()
            synchronized(this) {
                if (hasPairRecord()) null else {
                    write(listOf(bundle))
                    writeChoice(bundle.serial)
                    bundle
                }
            }
        } finally {
            firstPairing.set(false)
        }
    }

    @Synchronized
    private fun reserveFirstPairing(): Boolean {
        if (firstPairing.get() || hasPairRecord()) return false
        firstPairing.set(true)
        return true
    }

    private fun rejectDuringFirstPairing() {
        check(!firstPairing.get()) { "first pairing is in progress" }
    }

    /** At most one active pair (even when migrating from a legacy multi-pair file). */
    @Synchronized
    fun all(): List<IdentityBundle> = listOfNotNull(chosen())

    /** The bundle for [serial], if it is the paired glasses. */
    @Synchronized
    fun load(serial: String): IdentityBundle? = chosen()?.takeIf { it.serial == serial }

    /** The single paired glasses (migrating legacy stores by picking [currentSerial] or newest). */
    @Synchronized
    fun chosen(): IdentityBundle? {
        val bundles = readRaw()
        if (bundles.isEmpty()) return null
        val current = currentSerial()
        return bundles.firstOrNull { it.serial == current } ?: bundles.maxByOrNull { it.createdAt }
    }

    /** The paired serial, kept beside the store and unsealed: it is no secret, and reading it needs no key. */
    fun currentSerial(): String? = currentPath.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun choose(serial: String) {
        rejectDuringFirstPairing()
        writeChoice(serial)
    }

    private fun writeChoice(serial: String) {
        if (serial == currentSerial()) return
        directory.mkdirs()
        currentPath.writeText(serial)
    }

    private val currentPath: File get() = File(directory, CURRENT_FILE)

    /** The one owner key this account uses, or null before the first setup. */
    fun ownerKeyPem(): ByteArray? = chosen()?.privateKeyPem

    /** Store [bundle] only while no pair record exists; false when pairing or an existing record protects it. */
    @Synchronized
    fun saveIfEmpty(bundle: IdentityBundle): Boolean {
        if (firstPairing.get() || hasPairRecord()) return false
        write(listOf(bundle))
        choose(bundle.serial)
        return true
    }

    /** Store [bundle] as the sole paired glasses, replacing any previous pair. */
    @Synchronized
    fun save(bundle: IdentityBundle) {
        rejectDuringFirstPairing()
        write(listOf(bundle))
        choose(bundle.serial)
    }

    /** Change the bundle for [serial] in place; false when it is gone or unchanged. */
    @Synchronized
    fun update(serial: String, change: (IdentityBundle) -> IdentityBundle): Boolean {
        val old = load(serial) ?: return false
        val new = change(old)
        if (new == old) return false
        write(listOf(new))
        choose(new.serial)
        return true
    }

    /** Forget the glasses with [serial]. */
    @Synchronized
    fun remove(serial: String) {
        if (load(serial) == null && currentSerial() != serial) return
        write(emptyList())
        currentPath.delete()
    }

    /** Restore a single pair from [bundles] (picking [current] or the newest) and reseal under this phone's keystore. */
    @Synchronized
    fun importAll(bundles: List<IdentityBundle>, current: String? = null) {
        rejectDuringFirstPairing()
        if (bundles.isEmpty()) return
        val chosen = current?.takeIf { it.isNotEmpty() }?.let { s -> bundles.firstOrNull { it.serial == s } }
            ?: bundles.maxByOrNull { it.createdAt }
            ?: bundles.last()
        save(chosen)
    }

    private fun write(bundles: List<IdentityBundle>) {
        directory.mkdirs()
        writeAtomically(sealer.seal(bundlesToJson(bundles).toByteArray(Charsets.UTF_8)))
    }

    /** Write to a temporary file, then rename it over the store. */
    private fun writeAtomically(blob: ByteArray) {
        val temporary = File(directory, "$STORE_FILE.new")
        temporary.writeBytes(blob)
        if (!temporary.renameTo(path)) throw IOException("could not replace $path")
    }

    companion object {
        /** The store's folder under the app's files. */
        const val DIRECTORY = "identity"
        private const val STORE_FILE = "identities.sealed"
        private const val CURRENT_FILE = "current"
    }
}
