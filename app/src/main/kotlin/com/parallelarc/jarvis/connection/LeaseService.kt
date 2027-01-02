package com.parallelarc.jarvis.connection

import com.parallelarc.jarvis.core.protocol.Wire
import com.parallelarc.jarvis.core.session.DataXConnection
import com.parallelarc.jarvis.core.session.DataXMessage
import com.parallelarc.jarvis.core.session.Responder
import com.parallelarc.jarvis.log.EventLog
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * svc41107, lease_service: the glasses ask for internet (type 1, InternetLeaseRequest) and for a link (type 4,
 * LinkLeaseRequest), and end a lease (type 3, no answer). Internet leases are answered as the Meta app answers them
 * (2, use the glasses' own Wi-Fi); a link lease (5) on Bluetooth is granted, and one that needs Wi-Fi is granted
 * when the phone can move the session to Wi-Fi ([WifiLink]), refused otherwise.
 */
@Singleton
class LeaseService @Inject constructor(
    private val log: EventLog,
    private val wifiLink: Provider<WifiLink>,
) : Responder {
    // Leases the glasses hold, by lease id, so an expiry can be named in the log.
    private val held = ConcurrentHashMap<String, String>()

    override suspend fun respond(message: DataXMessage, connection: DataXConnection) {
        if (message.info.flags.isClosed) return
        val channel = DataXConnection.mirror(message.info.channelId)
        val request = Wire.parse(message.payload)
        val id = request.bytes(1)
        val key = id.toHexString()
        when (message.info.messageType) {
            MT_INTERNET_REQUEST -> {
                val type = INTERNET_TYPES.getOrElse(request.varint(2).toInt()) { "UNKNOWN" }
                // As the Meta app does: a block is kept and not answered; any other kind is told to use the glasses' own Wi-Fi.
                // The phone's internet still reaches the Display's apps through the tunnel (svc41108, svc41111).
                if (type == "BLOCK") {
                    log.add("Lease: the glasses blocked internet leases")
                    return
                }
                log.add("Lease: the glasses asked for internet ($type); answered: use the glasses' Wi-Fi")
                connection.send(channel, Wire.fieldBytes(1, id) + refusal(ERROR_USE_DEVICE_WIFI, "ERROR_CODE_USE_DEVICE_WIFI"), messageType = MT_INTERNET_RESPONSE)
            }
            MT_LINK_REQUEST -> {
                val link = requestedLink(request)
                val wifi = link == LinkRequest.WIFI || link == LinkRequest.HIGH_BANDWIDTH
                val unavailable = if (wifi) wifiLink.get().refusal() else null
                val (reply, line) = when {
                    link == null -> Wire.fieldBytes(1, id) + refusal(ERROR_BAD_REQUEST, "Invalid Request") to
                        "Lease: the glasses asked for a link with no requirement; refused"
                    unavailable != null -> Wire.fieldBytes(1, id) + refusal(ERROR_WIFI_DIRECT_NOT_AVAILABLE, "Wi-Fi is not available for this link.") to
                        "Lease: the glasses asked for Wi-Fi; refused, $unavailable"
                    wifi -> Wire.fieldBytes(1, id) to "Lease: the glasses asked for Wi-Fi; answered OK"
                    else -> Wire.fieldBytes(1, id) to "Lease: the glasses asked for a link on Bluetooth; answered OK"
                }
                log.add(line)
                if (link == LinkRequest.BLUETOOTH) held[key] = "link"
                connection.send(channel, reply, messageType = MT_LINK_RESPONSE)
                // Answer first. The added Wi-Fi transport shares the existing session.
                if (wifi && unavailable == null) {
                    held[key] = "Wi-Fi link"
                    wifiLink.get().hold(key, allowLocalPage = link == LinkRequest.HIGH_BANDWIDTH)
                }
            }
            MT_LEASE_EXPIRATION -> {
                held.remove(key)?.let { log.add("Lease: a $it lease ended") }
                wifiLink.get().release(key)
            }
            else -> log.add("Lease: message type ${message.info.messageType} is not handled")
        }
    }

    private fun refusal(code: Int, text: String): ByteArray =
        Wire.fieldBytes(2, Wire.fieldVarint(1, code.toLong()) + Wire.fieldString(2, text))

    companion object {
        const val SVC = 41107
        private const val MT_INTERNET_REQUEST = 1
        private const val MT_INTERNET_RESPONSE = 2
        private const val MT_LEASE_EXPIRATION = 3
        private const val MT_LINK_REQUEST = 4
        private const val MT_LINK_RESPONSE = 5
        private val INTERNET_TYPES = listOf("AUTO_BIND", "WARM", "WARM_THEN_IDLE", "BLOCK")
        private const val ERROR_BAD_REQUEST = 0
        private const val ERROR_USE_DEVICE_WIFI = 4
        private const val ERROR_WIFI_DIRECT_NOT_AVAILABLE = 104
    }
}

internal enum class LinkRequest { BLUETOOTH, HIGH_BANDWIDTH, WIFI }

// LinkLeaseRequest field 7 names a transport (0 BLE, 1 Classic, 2 Direct, 3 SoftAP, 4 LAN).
// The Display browser instead asks for high bandwidth (field 6 = 2) without specifying Wi-Fi.
// Only that request can stay on Bluetooth after a local page opens. Keep explicit transports
// and the original throughput thresholds (fields 4 and 5) independent of page visibility.
internal fun requestedLink(request: Wire.Fields): LinkRequest? = when {
    request.has(7) -> if (request.varint(7) in 2..4) LinkRequest.WIFI else LinkRequest.BLUETOOTH
    request.has(6) -> when (request.varint(6)) {
        1L -> LinkRequest.BLUETOOTH
        2L -> LinkRequest.HIGH_BANDWIDTH
        else -> null
    }
    request.has(4) -> if (request.varint(4) >= 1000) LinkRequest.WIFI else LinkRequest.BLUETOOTH
    request.has(5) -> if (request.varint(5) >= 600) LinkRequest.WIFI else LinkRequest.BLUETOOTH
    else -> null
}
