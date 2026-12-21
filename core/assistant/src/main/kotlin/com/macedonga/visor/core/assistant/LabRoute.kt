package com.macedonga.visor.core.assistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.net.InetAddress
import javax.net.SocketFactory

enum class LabNetwork { USB, LAN, MESH }

private fun octets(text: String): List<Int>? {
    val fields = text.split('.')
    if (fields.size != 4) return null
    return fields.map {
        val n = it.toIntOrNull() ?: return null
        if (n !in 0..255 || n.toString() != it) return null
        n
    }
}

/** Only numeric RFC 1918 addresses. Never treat a mesh address as a LAN peer. */
fun labPrivateAddress(text: String): Boolean {
    val parts = octets(text) ?: return false
    return parts[0] == 10 || (parts[0] == 172 && parts[1] in 16..31) ||
        (parts[0] == 192 && parts[1] == 168)
}

/** Restrict Tailscale to explicitly named IPv4 nodes. Exclude the DNS service. */
fun labMeshAddress(text: String): Boolean {
    val parts = octets(text) ?: return false
    return parts[0] == 100 && parts[1] in 64..127 &&
        text !in setOf("100.64.0.0", "100.127.255.255", "100.100.100.100")
}

data class LabRoute(val network: LabNetwork, val ip: String, val meshIp: String = "") {
    val address get() = when (network) {
        LabNetwork.USB -> null
        LabNetwork.LAN -> ip
        LabNetwork.MESH -> meshIp
    }
    val valid get() = when (network) {
        LabNetwork.USB -> true
        LabNetwork.LAN -> labPrivateAddress(ip)
        LabNetwork.MESH -> labMeshAddress(meshIp)
    }
}

/** Resolve at connection time, including each reconnect. Binding to the VPN prevents a
 * disappearing route from falling back to the mobile carrier's own shared address space. */
internal class LabDestination(val route: LabRoute, private val context: Context?) {
    init { require(context != null || route.network == LabNetwork.USB) }

    companion object {
        fun loopback() = LabDestination(LabRoute(LabNetwork.USB, ""), null)
    }

    fun meshSockets(): SocketFactory {
        check(route.network == LabNetwork.MESH && route.valid) { "MESH_IP" }
        val address = InetAddress.getByName(route.meshIp)
        val cm = checkNotNull(context).getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: error("MESH_VPN")
        check(cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) { "MESH_VPN" }
        val link = cm.getLinkProperties(network) ?: error("MESH_VPN")
        check(link.linkAddresses.none { it.address == address } &&
            link.linkAddresses.any { labMeshAddress(it.address.hostAddress.orEmpty()) } &&
            link.routes.any { it.type == RouteInfo.RTN_UNICAST && it.destination.prefixLength >= 10 && it.matches(address) }
        ) { "MESH_ROUTE" }
        return network.socketFactory
    }
}
