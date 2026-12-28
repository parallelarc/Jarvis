package com.parallelarc.jarvis.connection

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import java.net.Socket
import okhttp3.WebSocket
import org.json.JSONObject

/** Paired lens routes return null for traffic the phone should dial normally. */
interface InternetProbe {
    fun ownsLocalPage(port: Int): Boolean
    fun observeDns(packet: ByteArray)
    fun connect(address: ByteArray, port: Int): Socket?
    fun online(ws: WebSocket, supportsPortal: Boolean)
    fun offline(ws: WebSocket)
    fun receive(ws: WebSocket, message: JSONObject)
}

@Module
@InstallIn(SingletonComponent::class)
interface InternetProbeBindings {
    @Multibinds fun probes(): Set<InternetProbe>
}
