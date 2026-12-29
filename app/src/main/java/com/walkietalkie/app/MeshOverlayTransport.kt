package com.walkietalkie.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Encrypted, bounded, store-free-and-forward overlay for peers on the same reachable IP network.
 * Peers are added by IP; this does not create Wi-Fi links or bypass Android network isolation.
 */
internal class MeshOverlayTransport(
    private val onMessage: (ByteArray, String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val listenPort: Int = PORT
) {
    companion object {
        const val PORT = 47892
        private const val MAGIC = 0x574D5348
        private const val VERSION = 1
        private const val ENCRYPTED_MESH_PACKET = 23
        private const val MAX_PACKET_BYTES = 4608
        private const val MAX_HOPS = 8
    }

    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private val peers = ConcurrentHashMap<String, Peer>()
    @Volatile private var localId = newNodeId()
    @Volatile private var crypto: RoomCrypto? = null
    @Volatile private var server: ServerSocket? = null
    private val delivered = ConcurrentHashMap.newKeySet<String>()
    private val router = MeshRouter(localId, maxNeighbors = 16, maxRoutes = 256)

    fun nodeId(): String = localId
    fun peerCount(): Int = peers.size
    fun listenPort(): Int = server?.localPort ?: 0
    fun isRunning(): Boolean = running.get()

    fun start(inviteCode: String) {
        if (!running.compareAndSet(false, true)) return
        crypto = RoomCrypto.fromInviteCode(inviteCode)
        delivered.clear()
        executor.execute {
            try {
                val listener = ServerSocket(listenPort)
                server = listener
                onStatus("Mesh relay listening · port ${listener.localPort} · node $localId")
                while (running.get()) {
                    val socket = listener.accept()
                    socket.tcpNoDelay = true
                    executor.execute { acceptPeer(socket) }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Mesh relay error: ${e.localizedMessage}")
            }
        }
    }

    fun connect(address: String, port: Int = PORT) {
        val host = address.trim()
        if (!running.get()) return onStatus("Start or join a channel before adding mesh peers")
        if (host.isBlank() || port !in 1..65535) return onStatus("Enter a valid peer IP and port")
        executor.execute {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(java.net.InetSocketAddress(host, port), 5000)
                socket.soTimeout = 10_000
                establish(socket, outbound = true)
            } catch (e: Exception) {
                onStatus("Mesh peer connection failed: ${e.localizedMessage}")
            }
        }
    }

    fun broadcast(payload: ByteArray) {
        if (!running.get() || payload.isEmpty() || payload.size > 2048) return
        val packet = MeshPacket(
            packetId = ByteArray(MeshPacket.PACKET_ID_BYTES).also(SecureRandom()::nextBytes),
            originId = localId,
            destinationId = "broadcast",
            hopLimit = MAX_HOPS,
            payload = payload
        )
        val encoded = packet.encode()
        val control = (payload[0].toInt() and 0xff) != 1
        peers.values.forEach { enqueue(it, encoded, control) }
    }

    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        peers.values.forEach { try { it.socket.close() } catch (_: Exception) {} }
        peers.clear()
        crypto = null
        router.clear()
        server = null
    }

    private fun acceptPeer(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            establish(socket, outbound = false)
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            if (running.get()) onStatus("Rejected mesh peer: ${e.localizedMessage}")
        }
    }

    private fun establish(socket: Socket, outbound: Boolean) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        val baseKey = crypto ?: throw IllegalStateException("Mesh invite code unavailable")
        val peerId: String
        val session: RoomCrypto
        if (outbound) {
            val challengeA = baseKey.newChallenge()
            synchronized(output) {
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeUTF(localId)
                output.write(challengeA)
                output.flush()
            }
            require(input.readInt() == MAGIC && input.readInt() == VERSION) { "Peer protocol mismatch" }
            peerId = input.readUTF()
            require(peerId != localId) { "Cannot connect to this device itself" }
            val challengeB = ByteArray(32).also(input::readFully)
            val proofB = ByteArray(32).also(input::readFully)
            require(baseKey.verifyProof(challengeA, proofB)) { "Wrong mesh invite code" }
            synchronized(output) { output.write(baseKey.createProof(challengeB)); output.flush() }
            session = baseKey.sessionFor(challengeA + challengeB)
        } else {
            require(input.readInt() == MAGIC && input.readInt() == VERSION) { "Peer protocol mismatch" }
            peerId = input.readUTF()
            require(peerId != localId) { "Cannot connect this device to itself" }
            val challengeA = ByteArray(32).also(input::readFully)
            val challengeB = baseKey.newChallenge()
            synchronized(output) {
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeUTF(localId)
                output.write(challengeB)
                output.write(baseKey.createProof(challengeA))
                output.flush()
            }
            val proofA = ByteArray(32).also(input::readFully)
            require(baseKey.verifyProof(challengeB, proofA)) { "Wrong mesh invite code" }
            session = baseKey.sessionFor(challengeA + challengeB)
        }
        socket.soTimeout = 0
        val peer = Peer(peerId, socket, input, output, session, outbound)
        register(peer)
        readLoop(peer)
    }

    private fun register(peer: Peer) {
        val keepOutbound = localId < peer.id
        val existing = peers[peer.id]
        if (existing != null) {
            if (existing.outbound == keepOutbound || peer.outbound != keepOutbound) {
                peer.close()
                return
            }
            peers.remove(peer.id, existing)
            existing.close()
            router.removeNeighbor(peer.id)
        }
        if (peers.size >= 16 || !router.addNeighbor(peer.id)) {
            peer.close()
            return
        }
        peers[peer.id] = peer
        executor.execute { writeLoop(peer) }
        onStatus("Mesh peer connected · ${peers.size} linked")
    }

    private fun readLoop(peer: Peer) {
        try {
            while (running.get() && !peer.socket.isClosed) {
                val size = peer.input.readInt()
                if (size !in 32..MAX_PACKET_BYTES) throw IllegalStateException("Invalid mesh frame size")
                val encrypted = ByteArray(size)
                peer.input.readFully(encrypted)
                val plain = peer.crypto.decrypt(encrypted, ENCRYPTED_MESH_PACKET)
                val packet = MeshPacket.decode(plain)
                if (packet.destinationId == "broadcast") {
                    val id = packet.packetId.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    val firstDelivery = delivered.add(id)
                    if (delivered.size > 4096) delivered.firstOrNull()?.let(delivered::remove)
                    val forward = router.shouldForward(packet, peer.id)
                    if (firstDelivery && packet.originId != localId) onMessage(packet.payload, packet.originId)
                    if (forward) {
                        val next = packet.forwarded()?.encode() ?: continue
                        val control = packet.payload.firstOrNull()?.toInt()?.and(0xff) != 1
                        peers.values.filter { it.id != peer.id }.forEach { enqueue(it, next, control) }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (peers.remove(peer.id, peer)) {
                router.removeNeighbor(peer.id)
                peer.close()
                if (running.get()) onStatus("Mesh peer disconnected · ${peers.size} linked")
            }
        }
    }

    private fun enqueue(peer: Peer, plainPacket: ByteArray, control: Boolean) {
        val frame = QueuedFrame(plainPacket, control)
        if (peer.outboundQueue.offer(frame)) return
        val oldestAudio = peer.outboundQueue.firstOrNull { !it.control }
        if (oldestAudio != null) {
            peer.outboundQueue.remove(oldestAudio)
        } else if (control) {
            peer.outboundQueue.poll()
        } else {
            return
        }
        peer.outboundQueue.offer(frame)
    }

    private fun writeLoop(peer: Peer) {
        try {
            while (running.get() && !peer.socket.isClosed) {
                val frame = peer.outboundQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                val encrypted = peer.crypto.encrypt(frame.packet, ENCRYPTED_MESH_PACKET)
                synchronized(peer.output) {
                    peer.output.writeInt(encrypted.size)
                    peer.output.write(encrypted)
                    peer.output.flush()
                }
            }
        } catch (_: Exception) {
            if (peers.remove(peer.id, peer)) {
                router.removeNeighbor(peer.id)
                peer.close()
                if (running.get()) onStatus("Mesh peer disconnected · ${peers.size} linked")
            }
        }
    }

    private fun newNodeId(): String = ByteArray(8).also(SecureRandom()::nextBytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private data class QueuedFrame(val packet: ByteArray, val control: Boolean)

    private class Peer(
        val id: String,
        val socket: Socket,
        val input: DataInputStream,
        val output: DataOutputStream,
        val crypto: RoomCrypto,
        val outbound: Boolean
    ) {
        val outboundQueue = ArrayBlockingQueue<QueuedFrame>(24)
        fun close() { try { socket.close() } catch (_: Exception) {} }
    }
}
