@file:OptIn(KitInternal::class)

package com.parallelarc.jarvis.jarvis

import android.graphics.BitmapFactory
import com.macedonga.visor.kit.protocol.KitInternal
import com.macedonga.visor.kit.protocol.Layout
import com.parallelarc.jarvis.BuildConfig
import com.parallelarc.jarvis.dat.ToolkitSession
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** One in-memory response image. DAT fits data URIs to the display and preserves aspect ratio. */
class LensImage @Inject constructor(private val toolkit: Provider<ToolkitSession>) {
    private val owner = AtomicReference<Job?>(null)
    val active: Boolean get() = owner.get() != null

    fun dismiss() {
        owner.get()?.cancel()
    }

    suspend fun show(data: String, submitted: () -> Unit, restore: () -> Unit) = coroutineScope {
        require(data.length in 1..12_000_000)
        val bytes = Base64.getDecoder().decode(data)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outMimeType in setOf("image/png", "image/jpeg"))
        val card = Layout {
            image("data:${bounds.outMimeType};base64,$data") { height = 440 }
            buttons { button("return", "返回文字") }
        }
        val session = toolkit.get()
        val app = BuildConfig.APPLICATION_ID
        val job = coroutineContext[Job]!!
        check(owner.compareAndSet(null, job))
        var opened = false
        var restoreText = false
        try {
            val close = async(start = CoroutineStart.UNDISPATCHED) {
                merge(session.clicks(app).filter { it.id == "return" }.map { },
                    session.state(app).drop(1).filter { !it.showing }.map { }).first()
            }
            try {
                withTimeout(15_000L) { session.show(app, card) }
                opened = true
                submitted()
                withTimeoutOrNull(60_000L) { close.await() }
                restoreText = true
            } finally {
                close.cancel()
            }
        } finally {
            if (opened) withContext(NonCancellable) { runCatching { session.close(app) } }
            owner.compareAndSet(job, null)
            if (restoreText) restore()
        }
    }
}
