package com.parallelarc.jarvis.jarvis

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.parallelarc.jarvis.core.media.wifiDirectAllowed
import com.parallelarc.jarvis.core.media.wifiIsOn
import org.json.JSONObject

/** Sample only when the master asks. No location, network identifier or handset media. */
internal fun phoneRuntime(context: Context): JSONObject {
    val battery = context.getSystemService(BatteryManager::class.java)
    val net = context.getSystemService(ConnectivityManager::class.java)?.let {
        it.getNetworkCapabilities(it.activeNetwork)
    }
    fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    return JSONObject()
        .put("sampledAtMs", System.currentTimeMillis())
        .put("locked", context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked ?: JSONObject.NULL)
        .put("batteryPercent", battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 } ?: JSONObject.NULL)
        .put("charging", battery?.isCharging ?: JSONObject.NULL)
        .put("freeAppStorageBytes", context.filesDir.usableSpace)
        .put("wifiEnabled", wifiIsOn(context))
        .put("network", when {
            net == null -> "unknown"
            net.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            net.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            net.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        })
        .put("validatedInternet", net?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: JSONObject.NULL)
        .put("estimatedDownKbps", net?.linkDownstreamBandwidthKbps?.takeIf { it > 0 } ?: JSONObject.NULL)
        .put("estimatedUpKbps", net?.linkUpstreamBandwidthKbps?.takeIf { it > 0 } ?: JSONObject.NULL)
        .put("permissions", JSONObject()
            .put("bluetoothConnect", granted(Manifest.permission.BLUETOOTH_CONNECT))
            .put("bluetoothScan", granted(Manifest.permission.BLUETOOTH_SCAN))
            .put("wifiDirect", wifiDirectAllowed(context)))
}
