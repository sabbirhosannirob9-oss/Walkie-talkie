package com.walkietalkie.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.LinkedHashMap

/**
 * Bounded mesh-routing primitives. This is not wired to the current LAN host/spoke
 * transport yet; each future radio/Wi-Fi Direct link must supply a neighbor link.
 */
internal data class MeshPacket(
    val packetId: ByteArray,
    val originId: String,
    val destinationId: String,
    val hopLimit: Int,
    val payload: ByteArray
) {
    init {
        require(packetId.size == PACKET_ID_BYTES)
        require(originId.matches(NODE_ID_PATTERN))
        require(destinationId.matches(NODE_ID_PATTERN))
        require(hopLimit in 0..MAX_HOPS)
        require(payload.size <= MAX_PAYLOAD_BYTES)
    }

    fun forwarded(): MeshPacket? =
        if (hopLimit <= 1) null else copy(hopLimit = hopLimit - 1)

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.write(packetId)
            out.writeUTF(originId)
            out.writeUTF(destinationId)
            out.writeByte(hopLimit)
            out.writeInt(payload.size)
            out.write(payload)
        }
        return bytes.toByteArray()
    }

    companion object {
        const val PACKET_ID_BYTES = 16
        const val MAX_HOPS = 8
        const val MAX_PAYLOAD_BYTES = 4096
        const val MAX_NODE_ID_LENGTH = 64
        private const val VERSION = 1
        private val NODE_ID_PATTERN = Regex("^[A-Za-z0-9._:-]{1,$MAX_NODE_ID_LENGTH}$")
        private const val MAX_ENCODED_BYTES = PACKET_ID_BYTES + 2 * (MAX_NODE_ID_LENGTH + 2) + 6 + MAX_PAYLOAD_BYTES

        fun decode(bytes: ByteArray): MeshPacket {
            require(bytes.size in (PACKET_ID_BYTES + 10)..MAX_ENCODED_BYTES) { "Invalid mesh packet size" }
            val input = DataInputStream(ByteArrayInputStream(bytes))
            require(input.readUnsignedByte() == VERSION) { "Unsupported mesh packet version" }
            val id = ByteArray(PACKET_ID_BYTES).also(input::readFully)
            val origin = input.readUTF()
            val destination = input.readUTF()
            val hops = input.readUnsignedByte()
            val length = input.readInt()
            require(length in 0..MAX_PAYLOAD_BYTES && length == input.available()) { "Invalid mesh payload length" }
            val payload = ByteArray(length).also(input::readFully)
            require(input.available() == 0) { "Trailing mesh packet data" }
            return MeshPacket(id, origin, destination, hops, payload)
        }
    }
}

internal class MeshRouter(
    private val localNodeId: String,
    private val maxNeighbors: Int = 16,
    private val maxRoutes: Int = 256,
    private val maxSeenPackets: Int = 2048,
    private val routeTtlMs: Long = 60_000L,
    private val seenTtlMs: Long = 30_000L
) {
    data class Route(val nextHop: String, val hopCount: Int, val expiresAt: Long)

    private val neighbors = LinkedHashMap<String, Long>()
    private val routes = LinkedHashMap<String, Route>()
    private val seen = LinkedHashMap<String, Long>()

    @Synchronized
    fun addNeighbor(nodeId: String, now: Long = System.currentTimeMillis()): Boolean {
        if (nodeId.isBlank() || nodeId == localNodeId) return false
        if (!neighbors.containsKey(nodeId) && neighbors.size >= maxNeighbors) return false
        neighbors[nodeId] = now
        learnRoute(nodeId, nodeId, 1, now)
        return true
    }

    @Synchronized
    fun clear() {
        neighbors.clear()
        routes.clear()
        seen.clear()
    }

    @Synchronized
    fun removeNeighbor(nodeId: String) {
        neighbors.remove(nodeId)
        routes.entries.removeAll { it.value.nextHop == nodeId }
    }

    @Synchronized
    fun learnRoute(destination: String, viaNeighbor: String, hopCount: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (destination.isBlank() || destination == localNodeId ||
            viaNeighbor !in neighbors || hopCount !in 1..MeshPacket.MAX_HOPS) return false
        val current = routes[destination]
        if (current != null && current.expiresAt > now && current.hopCount <= hopCount &&
            current.nextHop != viaNeighbor) return false
        if (current == null && routes.size >= maxRoutes) {
            val oldest = routes.minByOrNull { it.value.expiresAt }?.key ?: return false
            routes.remove(oldest)
        }
        routes[destination] = Route(viaNeighbor, hopCount, now + routeTtlMs)
        return true
    }

    @Synchronized
    fun nextHop(destination: String, now: Long = System.currentTimeMillis()): String? {
        val route = routes[destination] ?: return null
        if (route.expiresAt <= now || route.nextHop !in neighbors) {
            routes.remove(destination)
            return null
        }
        return route.nextHop
    }

    /** True once per packet ID; packets for this node are consumed, not forwarded. */
    @Synchronized
    fun shouldForward(packet: MeshPacket, fromNeighbor: String, now: Long = System.currentTimeMillis()): Boolean {
        expireSeen(now)
        if (fromNeighbor !in neighbors || packet.originId == localNodeId ||
            packet.destinationId == localNodeId || packet.hopLimit <= 1) return false
        val key = packet.packetId.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (seen.containsKey(key)) return false
        if (seen.size >= maxSeenPackets) {
            val oldest = seen.entries.firstOrNull()?.key ?: return false
            seen.remove(oldest)
        }
        seen[key] = now + seenTtlMs
        return true
    }

    private fun expireSeen(now: Long) {
        seen.entries.removeAll { it.value <= now }
    }
}
