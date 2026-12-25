package com.parallelarc.jarvis.core.connection

import com.parallelarc.jarvis.core.transport.Transport

/** Builds the byte pipe for a link. */
fun interface TransportFactory {

    fun create(link: GlassesLink): Transport
}
