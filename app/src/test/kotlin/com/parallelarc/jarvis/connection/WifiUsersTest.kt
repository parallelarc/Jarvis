package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.core.protocol.Wire
import com.parallelarc.jarvis.jarvis.LiveLens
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

    @Test fun onlyUnspecifiedHighBandwidthCanUseThePairedPage() {
        val high = Wire.fieldVarint(6, 2)
        assertEquals(LinkRequest.HIGH_BANDWIDTH, requestedLink(Wire.parse(high)))
        for (transport in 2L..4L) {
            assertEquals(LinkRequest.WIFI, requestedLink(Wire.parse(high + Wire.fieldVarint(7, transport))))
        }
        assertEquals(LinkRequest.BLUETOOTH, requestedLink(Wire.parse(high + Wire.fieldVarint(7, 1))))
        assertEquals(LinkRequest.BLUETOOTH, requestedLink(Wire.parse(Wire.fieldVarint(6, 1))))
        assertEquals(null, requestedLink(Wire.parse(Wire.fieldVarint(6, 0))))
        assertEquals(null, requestedLink(Wire.parse(byteArrayOf())))
        for ((field, limit) in listOf(4 to 1000L, 5 to 600L)) {
            assertEquals(LinkRequest.WIFI, requestedLink(Wire.parse(Wire.fieldVarint(field, limit))))
            assertEquals(LinkRequest.BLUETOOTH, requestedLink(Wire.parse(Wire.fieldVarint(field, limit - 1))))
        }
    }

    @Test fun pairedPageAppearingAfterRequestStaysOnBluetoothAndDoesNotKeepImportsOpen() = runBlocking {
        val f = Fixture()
        val lens = LiveLens().apply { enable(true) }
        val lease = f.users.hold("page")
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            f.users.connectIfNeeded(lease) { lens.awaitLocalPage() }
        }
        assertFalse(task.isCompleted)
        lens.attach(Any())
        task.await()
        f.users.connectIfNeeded(f.users.hold("renewal")) { lens.awaitLocalPage() }
        assertTrue(f.events.isEmpty())
        assertTrue(f.users.transfer { true })
        assertEquals(listOf("import", "drop"), f.events)
        assertFalse(f.users.release("page"))
        assertFalse(f.users.release("renewal"))
    }

    @Test fun noPairedPageOrExpiredSocketKeepsWifiAvailable() = runBlocking {
        val lens = LiveLens()
        assertFalse(lens.awaitLocalPage())
        lens.enable(true)
        var now = 1L
        lens.now = { now }
        lens.attach(Any())
        now += 90_000L
        val f = Fixture()
        f.users.connectIfNeeded(f.users.hold("other")) { lens.awaitLocalPage(10) }
        assertEquals(listOf("lease"), f.events)
    }

    @Test fun pendingPageDoesNotDelayMediaOrDropAnotherLease() = runBlocking {
        val f = Fixture()
        val ready = CompletableDeferred<Boolean>()
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            f.users.connectIfNeeded(f.users.hold("page")) { ready.await() }
        }
        assertTrue(f.users.transfer { true })
        assertTrue(f.active)
        f.users.connectIfNeeded(f.users.hold("other"))
        ready.complete(true)
        task.await()
        assertTrue(f.active)
        assertTrue(f.users.release("other"))
        f.users.closeIfIdle()
        assertEquals(listOf("import", "drop"), f.events)
    }

    @Test fun delayedDecisionCannotStartExpiredRequestOrRemoveItsReplacement() = runBlocking {
        for (local in listOf(false, true)) {
            val f = Fixture()
            val ready = CompletableDeferred<Boolean>()
            val task = async(start = CoroutineStart.UNDISPATCHED) {
                f.users.connectIfNeeded(f.users.hold("page")) { ready.await() }
            }
            assertTrue(f.users.release("page"))
            val replacement = f.users.hold("page")
            ready.complete(local)
            task.await()
            assertTrue(f.events.isEmpty())
            f.users.connectIfNeeded(replacement)
            assertTrue(f.active)
        }
    }

    @Test fun aLeaseArrivingDuringAnImportInheritsTheGroup() = runBlocking {
        val f = Fixture()
        val finish = CompletableDeferred<Boolean>()
        val task = async(start = CoroutineStart.UNDISPATCHED) { f.users.transfer { finish.await() } }
        val web = f.users.hold("web")
        val lease = async(start = CoroutineStart.UNDISPATCHED) { f.users.connectIfNeeded(web) }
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
        f.users.connectIfNeeded(f.users.hold("web"))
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
        f.users.connectIfNeeded(f.users.hold("web"))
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
        f.users.connectIfNeeded(f.users.hold("web"))
        cancel()
        assertEquals(listOf("import", "drop", "lease"), f.events)
        assertTrue(f.active)
    }

    @Test fun aStaleLossCannotForgetNewUsersAndAnExpiredRequestNeverConnects() = runBlocking {
        val f = Fixture()
        val gone = f.users.hold("gone")
        assertTrue(f.users.release("gone"))
        f.users.connectIfNeeded(gone)
        assertTrue(f.events.isEmpty())
        val web = f.users.hold("web")
        f.users.hold("gallery")
        f.users.lost({ false }) { error("stale watcher") }
        f.users.connectIfNeeded(web)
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

    @Test fun theGroupSurvivesQueueingAndAnUnconfirmedPeerExit() = runBlocking {
        val sent = CompletableDeferred<Boolean>()
        val peerLeft = CompletableDeferred<Boolean>()
        var polls = 0
        val departure = async(start = CoroutineStart.UNDISPATCHED) {
            awaitWifiDeparture({ sent.await() }, {
                when (++polls) {
                    1 -> true // The leave command was sent but the glasses are still associated.
                    2 -> null // A missing reply must not be mistaken for an empty client list.
                    else -> peerLeft.await()
                }
            })
        }
        assertEquals(0, polls)
        sent.complete(true)
        peerLeft.complete(false)
        assertEquals(WifiDeparture.LEFT, departure.await())
        assertEquals(3, polls)
    }

    @Test fun staleSessionCannotIssueALeaveOrWaitForSomeOtherGroup() = runBlocking {
        assertEquals(WifiDeparture.NOT_SENT, awaitWifiDeparture({ false }, { error("wrong group") }))
        assertEquals(WifiDeparture.UNKNOWN, awaitWifiDeparture({ true }, { throw SecurityException() }))
        assertEquals(WifiDeparture.UNKNOWN, awaitWifiDeparture({ true }, { error("channel closed") }))
    }

    @Test fun stalledSessionOrRadioCannotLeaveTheTransferLockHeld() = runBlocking {
        for (stallAtSend in listOf(true, false)) {
            val events = mutableListOf<String>()
            var connected = false
            val users = WifiUsers({ connected }, { connected = true }, {
                val result = awaitWifiDeparture(
                    { if (stallAtSend) awaitCancellation() else true },
                    { awaitCancellation() },
                    timeoutMs = 50,
                )
                events += result.name
                connected = false
            })
            assertTrue(users.transfer { true })
            users.connectIfNeeded(users.hold("next"))
            assertTrue(connected)
            assertEquals(listOf("TIMED_OUT"), events)
        }
    }
}
