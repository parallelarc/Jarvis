package com.parallelarc.jarvis.connection

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Inject
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
interface LabPageBindings {
    @Binds @IntoSet fun page(p: LabPage): LocalProbePage
}

/** Can this browser use the phone's structured HTTP relay, like a briefing image? */
@Singleton
class LabPage @Inject constructor() : LocalProbePage {
    companion object { const val BASE = "https://jarvis-lab.invalid/" }
    private var url: String? = null
    private var loads = 0
    private var replies = 0
    private var end = 0L
    @Synchronized fun start(address: String): String {
        require(address.startsWith(BASE) && Regex("lab/[0-9a-f]{24}/").matches(address.removePrefix(BASE)))
        url = address
        loads = 0
        replies = 0
        end = System.nanoTime() + 600_000_000_000L
        return "started"
    }
    @Synchronized fun stop() { url = null }
    @Synchronized fun status() = if (url == null) null else
        "mode=http running=${System.nanoTime() < end} loads=$loads replies=$replies"

    @Synchronized override fun get(url: String): ByteArray? {
        val target = this.url ?: return null
        if (System.nanoTime() >= end) return null
        if (url == target + "ack" && loads > 0) {
            replies++
            return "OK".encodeToByteArray()
        }
        if (url != target) return null
        loads++
        return """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">
            <style>body{background:black;color:#29d8ff;font:7vmin system-ui;text-align:center;padding-top:20vmin}</style>
            <h1>◆</h1><p>手机已发送</p><script>
            fetch('ack',{cache:'no-store'}).then(r=>r.text()).then(t=>{
            if(t==='OK')document.querySelector('p').textContent='本地双向已通'})</script>""".encodeToByteArray()
    }
}
