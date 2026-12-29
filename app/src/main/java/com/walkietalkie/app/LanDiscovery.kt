package com.walkietalkie.app

import android.util.Base64
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight UDP broadcast discovery for phones on the same reachable LAN.
 * Discovery is best-effort: some hotspots/APs block client-to-client broadcasts.
 */
class LanDiscovery(
    private val onRoomFound: (DiscoveredRoom) -> Unit,
    private val onStatus: (String) -> Unit
) {
    companion object {
        const val DISCOVERY_PORT = 47891
        private const val PROTOCOL = "WALKIE_DISCOVERY"
        private const val VERSION = "1"
    }

    data class DiscoveredRoom(
        val hostAddress: String,
        val roomName: String,
        val tcpPort: Int
    )

    private val advertising = AtomicBoolean(false)
    private val scanning = AtomicBoolean(false)
    @Volatile private var advertiser: DatagramSocket? = null
    @Volatile private var scanner: DatagramSocket? = null
    @Volatile private var advertiserThread: Thread? = null
    @Volatile private var scannerThread: Thread? = null

    fun startAdvertising(roomName: String, tcpPort: Int = 47890) {
        if (!advertising.compareAndSet(false, true)) return
        advertiserThread = Thread {
            var socket: DatagramSocket? = null
            try {
                val activeSocket = DatagramSocket()
                socket = activeSocket
                activeSocket.broadcast = true
                advertiser = activeSocket
                val safeName = Base64.encodeToString(
                    roomName.toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP or Base64.URL_SAFE
                )
                val payload = "$PROTOCOL|$VERSION|$tcpPort|$safeName".toByteArray(Charsets.UTF_8)
                val target = InetAddress.getByName("255.255.255.255")
                while (advertising.get()) {
                    val packet = DatagramPacket(payload, payload.size, target, DISCOVERY_PORT)
                    activeSocket.send(packet)
                    Thread.sleep(1800)
                }
            } catch (e: Exception) {
                if (advertising.get()) onStatus("Room discovery broadcast unavailable: ${e.localizedMessage}")
            } finally {
                socket?.close()
                advertiser = null
                advertising.set(false)
            }
        }.apply {
            name = "Walkie-LAN-Advertiser"
            isDaemon = true
            start()
        }
    }

    fun startScanning() {
        if (!scanning.compareAndSet(false, true)) return
        scannerThread = Thread {
            var socket: DatagramSocket? = null
            try {
                val activeSocket = DatagramSocket(null)
                socket = activeSocket
                activeSocket.reuseAddress = true
                activeSocket.broadcast = true
                activeSocket.soTimeout = 1200
                activeSocket.bind(InetSocketAddress(DISCOVERY_PORT))
                scanner = activeSocket
                onStatus("Searching for nearby channels…")
                val buffer = ByteArray(1024)
                while (scanning.get()) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        activeSocket.receive(packet)
                        val raw = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        val parts = raw.split("|", limit = 4)
                        if (parts.size != 4 || parts[0] != PROTOCOL || parts[1] != VERSION) continue
                        val port = parts[2].toIntOrNull() ?: continue
                        if (port !in 1..65535) continue
                        val name = try {
                            String(Base64.decode(parts[3], Base64.NO_WRAP or Base64.URL_SAFE), Charsets.UTF_8)
                        } catch (_: Exception) { "Nearby channel" }
                        val ip = packet.address.hostAddress ?: continue
                        if (ip == "0.0.0.0" || ip == "127.0.0.1") continue
                        onRoomFound(DiscoveredRoom(ip, name.ifBlank { "Nearby channel" }, port))
                    } catch (_: java.net.SocketTimeoutException) {
                        // Keep scanning until the user stops discovery.
                    } catch (e: SocketException) {
                        if (scanning.get()) onStatus("Discovery stopped: ${e.localizedMessage}")
                        break
                    }
                }
            } catch (e: Exception) {
                if (scanning.get()) onStatus("Could not scan this network: ${e.localizedMessage}")
            } finally {
                socket?.close()
                scanner = null
                scanning.set(false)
            }
        }.apply {
            name = "Walkie-LAN-Scanner"
            isDaemon = true
            start()
        }
    }

    fun stopScanning() {
        scanning.set(false)
        try { scanner?.close() } catch (_: Exception) {}
        scannerThread?.interrupt()
        scannerThread = null
    }

    fun stopAdvertising() {
        advertising.set(false)
        try { advertiser?.close() } catch (_: Exception) {}
        advertiserThread?.interrupt()
        advertiserThread = null
    }

    fun stop() {
        stopScanning()
        stopAdvertising()
    }
}
