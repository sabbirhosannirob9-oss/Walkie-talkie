package com.walkietalkie.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MeshOverlayTransportTest {
    @Test
    fun encryptedVoiceMessageTraversesAnIntermediatePeer() {
        val invite = RoomCrypto.createHost().second
        val received = CountDownLatch(1)
        val actual = AtomicReference<ByteArray?>()
        val reservations = List(3) { ServerSocket(0) }
        val ports = reservations.map { it.localPort }
        reservations.forEach { it.close() }
        val aPort = ports[0]
        val bPort = ports[1]
        val cPort = ports[2]
        val a = MeshOverlayTransport({ _, _ -> }, {}, aPort)
        val b = MeshOverlayTransport({ _, _ -> }, {}, bPort)
        val c = MeshOverlayTransport({ payload, _ -> actual.set(payload); received.countDown() }, {}, cPort)

        try {
            a.start(invite)
            b.start(invite)
            c.start(invite)
            assertTrue(waitUntil { a.listenPort() > 0 && b.listenPort() > 0 && c.listenPort() > 0 })

            b.connect("127.0.0.1", aPort)
            assertTrue(waitUntil { a.peerCount() == 1 && b.peerCount() == 1 })
            c.connect("127.0.0.1", bPort)
            assertTrue(waitUntil { b.peerCount() == 2 && c.peerCount() == 1 })

            val voice = byteArrayOf(1, 2, 3, 4, 5)
            a.broadcast(voice)
            assertTrue("Packet did not cross the relay node", received.await(5, TimeUnit.SECONDS))
            assertArrayEquals(voice, actual.get())
        } finally {
            a.stop()
            b.stop()
            c.stop()
        }
    }

    private fun waitUntil(timeoutMs: Long = 5000, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(25)
        }
        return condition()
    }
}
