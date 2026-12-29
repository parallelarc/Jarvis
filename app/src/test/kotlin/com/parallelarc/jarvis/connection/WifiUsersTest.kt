package com.parallelarc.jarvis.connection

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiUsersTest {
    private class Fixture {
        var active = false
        val events = mutableListOf<String>()
        val users = WifiUsers(
            connected = { active },
            open = { media ->
                check(!active)
                events += if (media) "import" else "lease"
                active = true
            },
            close = {
                check(active)
                events += "drop"
                active = false
            },
        )
    }

    @Test fun aLeaseArrivingDuringAnImportInheritsTheGroup() = runBlocking {
        val f = Fixture()
        val finish = CompletableDeferred<Boolean>()
        val task = async(start = CoroutineStart.UNDISPATCHED) { f.users.transfer { finish.await() } }
        f.users.hold("web")
        val lease = async(start = CoroutineStart.UNDISPATCHED) { f.users.connectIfNeeded() }
        finish.complete(true)
        assertTrue(task.await())
        lease.await()
        assertEquals(listOf("import"), f.events)
        assertTrue(f.users.release("web"))
        f.users.closeIfIdle()
        assertEquals(listOf("import", "drop"), f.events)
    }

    @Test fun lastReleaseDuringAnImportDropsTheLinkWhenTheImportFinishes() = runBlocking {
        val f = Fixture()
        f.users.hold("web")
        f.users.connectIfNeeded()
        val finish = CompletableDeferred<Boolean>()
        val task = async(start = CoroutineStart.UNDISPATCHED) { f.users.transfer { finish.await() } }
        assertTrue(f.users.release("web"))
        val cleanup = async(start = CoroutineStart.UNDISPATCHED) { f.users.closeIfIdle() }
        assertFalse(cleanup.isCompleted)
        finish.complete(true)
        assertTrue(task.await())
        cleanup.await()
        assertEquals(listOf("lease", "drop"), f.events)
    }

    @Test fun releaseWaitsForBorrowerAndRechecksRenewedLease() = runBlocking {
        val f = Fixture()
        f.users.hold("web")
        f.users.connectIfNeeded()
        assertTrue(f.users.release("web"))
        val finish = CompletableDeferred<Boolean>()
        val task = async(start = CoroutineStart.UNDISPATCHED) { f.users.transfer { finish.await() } }
        val cleanup = async(start = CoroutineStart.UNDISPATCHED) { f.users.closeIfIdle() }
        assertFalse(cleanup.isCompleted)
        f.users.hold("renewed")
        finish.complete(false)
        assertFalse(task.await())
        cleanup.await()
        assertEquals(listOf("lease"), f.events)
        assertFalse(f.users.release("web"))
        assertTrue(f.users.release("renewed"))
        f.users.closeIfIdle()
        assertEquals(listOf("lease", "drop"), f.events)
    }

    @Test fun aCancelledTransferClosesOnlyItsOwnTransport() = runBlocking {
        val f = Fixture()
        suspend fun cancel() {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.users.transfer { awaitCancellation() } }
            task.cancelAndJoin()
        }
        cancel()
        assertFalse(f.active)
        f.users.hold("web")
        f.users.connectIfNeeded()
        cancel()
        assertEquals(listOf("import", "drop", "lease"), f.events)
        assertTrue(f.active)
    }

    @Test fun aStaleLossCannotForgetNewUsersAndAnExpiredRequestNeverConnects() = runBlocking {
        val f = Fixture()
        f.users.hold("gone")
        assertTrue(f.users.release("gone"))
        f.users.connectIfNeeded()
        assertTrue(f.events.isEmpty())
        f.users.hold("web")
        f.users.hold("gallery")
        f.users.lost({ false }) { error("stale watcher") }
        f.users.connectIfNeeded()
        assertFalse(f.users.release("web"))
        f.users.closeIfIdle()
        assertTrue(f.active)
        assertTrue(f.users.release("gallery"))
        f.users.closeIfIdle()
        assertEquals(listOf("lease", "drop"), f.events)
    }

    @Test fun failedOpenDoesNotStartTransferOrDropAnUnownedLink() = runBlocking {
        val users = WifiUsers({ false }, { error("rejected") }, { error("wrong drop") })
        val failure = runCatching { users.transfer { error("wrong receive") } }.exceptionOrNull()
        assertEquals("rejected", failure?.message)
    }
}
