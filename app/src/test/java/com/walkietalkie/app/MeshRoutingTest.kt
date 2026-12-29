package com.walkietalkie.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshRoutingTest {
    private fun packet(hops: Int = 4) = MeshPacket(
        packetId = ByteArray(16) { it.toByte() },
        originId = "node-a",
        destinationId = "node-z",
        hopLimit = hops,
        payload = byteArrayOf(1, 2, 3, 4)
    )

    @Test
    fun packetRoundTripsAndHopLimitDecreases() {
        val original = packet()
        val decoded = MeshPacket.decode(original.encode())
        assertArrayEquals(original.packetId, decoded.packetId)
        assertEquals(original.originId, decoded.originId)
        assertEquals(original.destinationId, decoded.destinationId)
        assertArrayEquals(original.payload, decoded.payload)
        assertEquals(3, decoded.forwarded()?.hopLimit)
        assertNull(packet(hops = 1).forwarded())
    }

    @Test
    fun duplicatePacketsAreSuppressedAndExpired() {
        val router = MeshRouter("node-b", seenTtlMs = 100)
        assertTrue(router.addNeighbor("node-a", 0))
        val frame = packet()
        assertTrue(router.shouldForward(frame, "node-a", 1))
        assertFalse(router.shouldForward(frame, "node-a", 2))
        assertTrue(router.shouldForward(frame, "node-a", 102))
    }

    @Test
    fun routingUsesKnownNeighborAndExpires() {
        val router = MeshRouter("node-b", routeTtlMs = 100)
        assertTrue(router.addNeighbor("node-a", 0))
        assertTrue(router.addNeighbor("node-c", 0))
        assertTrue(router.learnRoute("node-z", "node-c", 2, 1))
        assertEquals("node-c", router.nextHop("node-z", 2))
        assertNull(router.nextHop("node-z", 101))
        assertFalse(router.learnRoute("node-z", "unknown", 1, 102))
    }

    @Test
    fun packetsFromUnknownNeighborsAndPacketsForLocalNodeAreNotForwarded() {
        val router = MeshRouter("node-b")
        assertFalse(router.shouldForward(packet(), "unknown", 1))
        assertTrue(router.addNeighbor("node-a"))
        assertFalse(router.shouldForward(packet().copy(destinationId = "node-b"), "node-a"))
        assertFalse(router.shouldForward(packet().copy(originId = "node-b"), "node-a"))
    }

    @Test
    fun oversizedAndMalformedPacketsAreRejected() {
        try {
            MeshPacket.decode(ByteArray(10))
            throw AssertionError("Malformed packet should be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
        try {
            MeshPacket(ByteArray(16), "node-a", "node-b", 9, byteArrayOf())
            throw AssertionError("Hop limit above maximum should be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}
