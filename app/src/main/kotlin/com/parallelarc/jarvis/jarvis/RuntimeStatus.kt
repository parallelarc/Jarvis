package com.parallelarc.jarvis.jarvis

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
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
            .put("wifiDirect", granted(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
                else Manifest.permission.ACCESS_FINE_LOCATION)))
}
