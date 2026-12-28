package com.parallelarc.jarvis.connection

/** Observe only answers to a single portal question. Never rewrite the resolver's bytes. */
internal class PortalAnswers(private val now: () -> Long) {
    private val expires = mutableMapOf<List<Byte>, Long>()

    @Synchronized fun matches(address: ByteArray, port: Int): Boolean =
        port == 80 && (expires[address.toList()] ?: Long.MIN_VALUE) > now()

    @Synchronized fun observe(data: ByteArray) {
        val records = runCatching { parse(data) }.getOrNull() ?: return
        val time = now()
        expires.entries.removeAll { it.value <= time }
        for ((ip, ttl) in records) {
            if (expires.size < 32 || ip in expires) expires[ip] = time + ttl * 1_000L
        }
    }

    private fun parse(data: ByteArray): List<Pair<List<Byte>, Long>> {
        var pos = 0
        fun byte(i: Int) = data[i].toInt() and 255
        fun word(): Int {
            pos += 2
            return (byte(pos - 2) shl 8) or byte(pos - 1)
        }
        fun name(): String {
            val labels = mutableListOf<String>()
            var i = pos
            var afterPointer = -1
            repeat(64) {
                val n = byte(i++)
                when {
                    n == 0 -> {
                        pos = if (afterPointer < 0) i else afterPointer
                        return labels.joinToString(".").lowercase()
                    }
                    n >= 192 -> {
                        if (afterPointer < 0) afterPointer = i + 1
                        val target = ((n and 63) shl 8) or byte(i)
                        require(target in 12 until i - 1)
                        i = target
                    }
                    else -> {
                        require(n in 1..63)
                        val label = data.decodeToString(i, i + n)
                        require('.' !in label)
                        labels += label
                        i += n
                    }
                }
            }
            error("invalid DNS name")
        }
        pos = 2
        if ((word() and 0xfa0f) != 0x8000 || word() != 1) return emptyList()
        val count = word()
        pos = 12
        val portal = "portal.fb.com"
        if (name() != portal) return emptyList()
        val question = word()
        if (question !in setOf(1, 28) || word() != 1 || count !in 1..64) return emptyList()
        val names = mutableMapOf(portal to 300L)
        val result = mutableListOf<Pair<List<Byte>, Long>>()
        repeat(count) {
            val owner = name()
            val type = word()
            val klass = word()
            val ttl = ((word().toLong() shl 16) or word().toLong()).coerceAtLeast(1)
            val size = word()
            val end = pos + size
            require(end <= data.size)
            val limit = names[owner]
            if (limit != null && klass == 1) {
                val validity = minOf(ttl, limit)
                if (type == 5) {
                    names[name()] = validity
                    require(pos == end)
                } else if (type == question && size == (if (type == 1) 4 else 16)) {
                    result += data.copyOfRange(pos, end).toList() to validity
                }
            }
            pos = end
        }
        return result
    }
}
