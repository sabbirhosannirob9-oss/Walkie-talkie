package com.walkietalkie.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.location.LocationManager

/**
 * Wi-Fi Direct peer discovery and connection lifecycle.
 * Voice data still uses the existing TCP room protocol over the formed P2P link.
 */
class WifiDirectController(
    private val context: Context,
    private val onPeers: (List<WifiP2pDevice>) -> Unit,
    private val onConnection: (isGroupOwner: Boolean, ownerAddress: String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val manager = context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    onStatus(if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) "Wi-Fi Direct is enabled" else "Turn on Wi-Fi to use Wi-Fi Direct")
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestConnectionInfo()
            }
        }
    }

    fun register() {
        if (registered || manager == null) return
        if (channel == null) {
            channel = manager.initialize(context.applicationContext, Looper.getMainLooper()) {
                channel = null
                onStatus("Wi-Fi Direct connection channel lost. Reopen the feature.")
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        registered = true
    }

    fun unregister() {
        if (!registered) return
        try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        registered = false
    }

    fun discover() {
        val m = manager ?: return onStatus("This phone does not provide Wi-Fi Direct")
        val ch = channel ?: return onStatus("Wi-Fi Direct is not initialized")
        if (!hasPermission()) return onStatus("Allow Nearby devices / Location permission for Wi-Fi Direct")
        if (Build.VERSION.SDK_INT < 33 && !isLocationEnabled()) return onStatus("Turn on Location services to discover nearby Wi-Fi Direct devices")
        m.discoverPeers(ch, actionListener("Searching for nearby Wi-Fi Direct devices"))
    }

    fun createGroup() {
        val m = manager ?: return onStatus("This phone does not provide Wi-Fi Direct")
        val ch = channel ?: return onStatus("Wi-Fi Direct is not initialized")
        if (!hasPermission()) return onStatus("Allow Nearby devices / Location permission for Wi-Fi Direct")
        m.createGroup(ch, actionListener("Creating a Wi-Fi Direct group"))
    }

    fun connect(device: WifiP2pDevice) {
        val m = manager ?: return onStatus("This phone does not provide Wi-Fi Direct")
        val ch = channel ?: return onStatus("Wi-Fi Direct is not initialized")
        if (!hasPermission()) return onStatus("Allow Nearby devices / Location permission for Wi-Fi Direct")
        val config = WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
        m.connect(ch, config, actionListener("Connecting to ${device.deviceName}"))
    }

    fun removeGroup() {
        val m = manager ?: return
        val ch = channel ?: return
        m.removeGroup(ch, actionListener("Leaving Wi-Fi Direct group"))
    }

    private fun requestPeers() {
        val m = manager ?: return
        val ch = channel ?: return
        if (!hasPermission()) return
        m.requestPeers(ch) { list -> onPeers(list.deviceList.toList()) }
    }

    private fun requestConnectionInfo() {
        val m = manager ?: return
        val ch = channel ?: return
        if (!hasPermission()) return
        m.requestConnectionInfo(ch) { info: WifiP2pInfo ->
            if (info.groupFormed) {
                onConnection(info.isGroupOwner, info.groupOwnerAddress?.hostAddress.orEmpty())
            }
        }
    }

    private fun actionListener(successMessage: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { onStatus(successMessage) }
        override fun onFailure(reason: Int) { onStatus("Wi-Fi Direct failed (code $reason)") }
    }

    private fun isLocationEnabled(): Boolean {
        val location = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 28) location.isLocationEnabled
            else location.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                location.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) { false }
    }

    private fun hasPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return Build.VERSION.SDK_INT < 23 ||
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}
