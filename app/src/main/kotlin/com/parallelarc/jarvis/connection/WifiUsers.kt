package com.parallelarc.jarvis.connection

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * System leases and gallery transfers use a single added transport. Register a lease synchronously:
 * an import already holding the lock must see it before deciding to remove its group.
 */
internal class WifiUsers(
    private val connected: () -> Boolean,
    private val open: suspend (forImport: Boolean) -> Unit,
    private val close: suspend () -> Unit,
) {
    private val lock = Mutex()
    private val leases = ConcurrentHashMap.newKeySet<String>()

    fun hold(id: String) { leases.add(id) }

    fun release(id: String): Boolean = leases.remove(id) && leases.isEmpty()

    suspend fun connectIfNeeded() = lock.withLock {
        if (leases.isNotEmpty() && !connected()) open(false)
    }

    suspend fun closeIfIdle() = lock.withLock {
        if (leases.isEmpty() && connected()) withContext(NonCancellable) { close() }
    }

    suspend fun lost(stillCurrent: () -> Boolean, cleanup: suspend () -> Unit) = lock.withLock {
        if (stillCurrent()) {
            leases.clear()
            cleanup()
        }
    }

    suspend fun transfer(receive: suspend () -> Boolean): Boolean = lock.withLock {
        val borrowed = connected()
        if (!borrowed) open(true)
        try {
            receive()
        } finally {
            if (!borrowed && leases.isEmpty()) withContext(NonCancellable) { close() }
        }
    }
}
