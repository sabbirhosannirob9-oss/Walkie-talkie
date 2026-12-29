package com.walkietalkie.app

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Best-effort nearby mesh peer discovery on the current local broadcast domain.
 * It advertises no room secret; connecting still requires the encrypted invite handshake.
 */
class MeshPeerDiscovery(
    private val onPeerFound: (DiscoveredPeer) -> Unit,
    private val onStatus: (String) -> Unit = {}
) {
    companion object {
        const val DISCOVERY_PORT = 47893
        const val MESH_PORT = 47892
        private const val PROTOCOL = "WALKIE_MESH_DISCOVERY"
        private const val VERSION = "1"
    }

    data class DiscoveredPeer(val address: String, val nodeId: String, val port: Int)

    private val advertising = AtomicBoolean(false)
    private val scanning = AtomicBoolean(false)
    @Volatile private var advertiser: DatagramSocket? = null
    @Volatile private var scanner: DatagramSocket? = null
    @Volatile private var advertiserThread: Thread? = null
    @Volatile private var scannerThread: Thread? = null

    fun startAdvertising(nodeId: String) {
        if (nodeId.isBlank() || !advertising.compareAndSet(false, true)) return
        advertiserThread = Thread {
            var socket: DatagramSocket? = null
            try {
                val active = DatagramSocket()
                socket = active
                active.broadcast = true
                advertiser = active
                val payload = "$PROTOCOL|$VERSION|$MESH_PORT|$nodeId".toByteArray(Charsets.UTF_8)
                val target = InetAddress.getByName("255.255.255.255")
                while (advertising.get()) {
                    active.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                    Thread.sleep(2000)
                }
            } catch (e: Exception) {
                if (advertising.get()) onStatus("Mesh peer advertising unavailable: ${e.localizedMessage}")
            } finally {
                socket?.close()
                advertiser = null
                advertising.set(false)
            }
        }.apply {
            name = "Walkie-Mesh-Advertiser"
            isDaemon = true
            start()
        }
    }

    fun startScanning(localNodeId: String) {
        if (!scanning.compareAndSet(false, true)) return
        scannerThread = Thread {
            var socket: DatagramSocket? = null
            try {
                val active = DatagramSocket(null)
                socket = active
                active.reuseAddress = true
                active.broadcast = true
                active.soTimeout = 1200
                active.bind(InetSocketAddress(DISCOVERY_PORT))
                scanner = active
                val buffer = ByteArray(512)
                while (scanning.get()) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        active.receive(packet)
                        val fields = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).split("|")
                        if (fields.size != 4 || fields[0] != PROTOCOL || fields[1] != VERSION) continue
                        val port = fields[2].toIntOrNull() ?: continue
                        val id = fields[3]
                        if (port !in 1..65535 || id.isBlank() || id == localNodeId) continue
                        val address = packet.address.hostAddress ?: continue
                        if (address == "0.0.0.0" || address == "127.0.0.1") continue
                        onPeerFound(DiscoveredPeer(address, id, port))
                    } catch (_: java.net.SocketTimeoutException) {
                        // Keep scanning until the screen is paused or discovery is stopped.
                    } catch (e: SocketException) {
                        if (scanning.get()) onStatus("Mesh discovery stopped: ${e.localizedMessage}")
                        break
                    }
                }
            } catch (e: Exception) {
                if (scanning.get()) onStatus("Could not find mesh peers: ${e.localizedMessage}")
            } finally {
                socket?.close()
                scanner = null
                scanning.set(false)
            }
        }.apply {
            name = "Walkie-Mesh-Scanner"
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
