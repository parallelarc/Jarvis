package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.core.protocol.Wire

/** A subscription and its short-lived inputs share a page prefix. No location or nearby device data. */
internal object LabFrames {
    private const val COMPANY = 0xffff
    private val MAGIC = "JLV1".encodeToByteArray()
    const val PREFIX_SIZE = 4 + 12 + 4 // marker, URL nonce, page instance
    const val MAX_INPUT = PREFIX_SIZE + 512

    fun nonce(hex: String) = MAGIC + hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun find(filters: List<ByteArray>): ByteArray? {
        for (filter in filters) {
            val fields = runCatching { Wire.parse(filter).repeatedBytes(4) }.getOrNull() ?: continue
            for (field in fields) {
                val frame = runCatching {
                    val data = Wire.parse(field)
                    if (data.varint(1) != COMPANY.toLong()) return@runCatching null
                    Wire.parse(data.bytes(2)).bytes(1)
                }.getOrNull() ?: continue
                if (frame.size >= MAGIC.size && MAGIC.indices.all { frame[it] == MAGIC[it] }) return frame
            }
        }
        return null
    }

    fun advertisement(request: String, frame: ByteArray): ByteArray =
        Wire.fieldString(1, request) + Wire.fieldString(2, "02:00:00:00:00:01") + Wire.fieldString(3, "Jarvis Lab") +
            Wire.fieldVarintUnsigned(4, -40L) + Wire.fieldBytes(8, Wire.fieldVarint(1, COMPANY.toLong()) + Wire.fieldBytes(2, frame)) +
            Wire.fieldVarint(10, System.currentTimeMillis()) + Wire.fieldVarint(11, 1)
}

/** All calls serialized by LabScanTransport. A second page replaces the old subscriber. */
internal class LocalCards(private val nonce: ByteArray) {
    private val cards = LabCards()
    private var prefix: ByteArray? = null

    fun status() = cards.status()
    fun accepts(frame: ByteArray) = frame.size in LabFrames.PREFIX_SIZE..LabFrames.MAX_INPUT &&
        nonce.indices.all { frame[it] == nonce[it] }

    fun subscribe(frame: ByteArray): ByteArray {
        require(accepts(frame) && frame.size == LabFrames.PREFIX_SIZE)
        prefix = frame.copyOf()
        return frame + cards.snapshot().encodeToByteArray()
    }

    fun event(frame: ByteArray): ByteArray? {
        val key = prefix ?: return null
        if (!accepts(frame) || !key.indices.all { frame[it] == key[it] }) return null
        val reply = cards.receive(frame.decodeToString(key.size)) ?: return null
        return key + reply.encodeToByteArray()
    }

    fun next(): ByteArray? {
        val state = cards.next()
        return prefix?.plus(state.encodeToByteArray())
    }

    fun disconnect() {
        prefix = null
        cards.receive("""{"type":"offline"}""")
    }
}
