package com.parallelarc.jarvis.connection

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.parallelarc.jarvis.jarvis.JarvisPhase
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The foreground service owns this lease. An idle bridge and a paired device alone never renew it. */
@Singleton
class InteractionPower @Inject constructor(@ApplicationContext context: Context) {
    private val cpu by lazy {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis:GlassesInteraction")
            .apply { setReferenceCounted(false) }
    }
    internal val lease = InteractionLease(SystemClock::elapsedRealtime) { millis ->
        if (millis > 0) cpu.acquire(millis) else if (cpu.isHeld) cpu.release()
    }
}

/** One hard timeout per voice phase, rolling inactivity timeout per local display socket. */
internal class InteractionLease(
    private val now: () -> Long,
    private val holdFor: (Long) -> Unit,
) {
    private var available = false
    private var voiceUntil = 0L
    private val pages = mutableMapOf<Any, Long>()
    private var heldUntil = 0L

    // The caller de-duplicates by availability, phase and turn, not by UI countdown ticks.
    @Synchronized fun voice(worn: Boolean, phase: JarvisPhase) {
        available = worn
        val time = now()
        if (!worn) pages.clear()
        voiceUntil = if (!worn) 0L else time + when (phase) {
            JarvisPhase.IDLE -> 0L
            JarvisPhase.STARTING -> 15_000L
            JarvisPhase.RECORDING, JarvisPhase.SPEAKING -> 150_000L
            JarvisPhase.THINKING -> 30_000L
        }
        update(time)
    }

    @Synchronized fun active(): Boolean = heldUntil > now()

    @Synchronized fun traffic(key: Any) {
        if (!available) return
        val time = now()
        if ((pages[key] ?: 0L) > time + 15_000L) return
        pages[key] = time + 30_000L
        update(time)
    }

    @Synchronized fun closed(key: Any) {
        if (pages.remove(key) != null) update(now())
    }

    private fun update(time: Long) {
        pages.values.removeAll { it <= time }
        val deadline = maxOf(voiceUntil, pages.values.maxOrNull() ?: 0L).takeIf { it > time } ?: 0L
        if (heldUntil == deadline) return
        // A missing permission or a vendor power policy must not break the glasses service.
        try {
            holdFor((deadline - time).coerceAtLeast(0L))
            heldUntil = deadline
        } catch (_: SecurityException) {
            heldUntil = 0L
        }
    }
}
