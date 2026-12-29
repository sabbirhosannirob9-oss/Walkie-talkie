package com.walkietalkie.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomCryptoTest {
    @Test
    fun hostAndJoinerAuthenticateAndExchangeEncryptedAudio() {
        val (host, code) = RoomCrypto.createHost()
        val joiner = RoomCrypto.fromInviteCode(RoomCrypto.formatInviteCode(code))
        val challenge = host.newChallenge()
        val proof = joiner.createProof(challenge)

        assertTrue(host.verifyProof(challenge, proof))
        val hostSession = host.sessionFor(challenge)
        val joinSession = joiner.sessionFor(challenge)
        val voiceFrame = ByteArray(1280) { (it * 31).toByte() }
        assertArrayEquals(voiceFrame, joinSession.decrypt(hostSession.encrypt(voiceFrame, 18), 18))
        val control = "PRIVATE_CALL_ACCEPT".toByteArray(Charsets.UTF_8)
        assertArrayEquals(control, joinSession.decrypt(hostSession.encrypt(control, 22), 22))
    }

    @Test
    fun wrongInviteCodeCannotAuthenticate() {
        val (host, _) = RoomCrypto.createHost()
        val (_, otherCode) = RoomCrypto.createHost()
        val wrongJoiner = RoomCrypto.fromInviteCode(otherCode)
        val challenge = host.newChallenge()
        assertFalse(host.verifyProof(challenge, wrongJoiner.createProof(challenge)))
    }

    @Test
    fun modifiedOrReplayedAudioFrameIsRejected() {
        val (sender, code) = RoomCrypto.createHost()
        val receiver = RoomCrypto.fromInviteCode(code)
        val session = sender.sessionFor(sender.newChallenge())
        val receiverSession = receiver.sessionFor(ByteArray(32))
        val packet = session.encrypt(byteArrayOf(1, 2, 3), 18)
        try {
            receiverSession.decrypt(packet, 18)
            throw AssertionError("Wrong session key should reject the packet")
        } catch (_: javax.crypto.AEADBadTagException) {
            // Expected: authenticated encryption rejects a packet from another session.
        }

        val sharedSession = sender.sessionFor(ByteArray(32) { 7 })
        val sharedReceiver = receiver.sessionFor(ByteArray(32) { 7 })
        val valid = sharedSession.encrypt(byteArrayOf(4, 5, 6), 17)
        assertArrayEquals(byteArrayOf(4, 5, 6), sharedReceiver.decrypt(valid, 17))

        val tamperSender = sender.sessionFor(ByteArray(32) { 9 })
        val tamperReceiver = receiver.sessionFor(ByteArray(32) { 9 })
        val tampered = tamperSender.encrypt(byteArrayOf(7, 8, 9), 17).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        try {
            tamperReceiver.decrypt(tampered, 17)
            throw AssertionError("Modified ciphertext should be rejected")
        } catch (_: javax.crypto.AEADBadTagException) {
            // Expected authenticated-encryption failure.
        }

        val typeSender = sender.sessionFor(ByteArray(32) { 11 })
        val typeReceiver = receiver.sessionFor(ByteArray(32) { 11 })
        val typed = typeSender.encrypt(byteArrayOf(1), 17)
        try {
            typeReceiver.decrypt(typed, 18)
            throw AssertionError("Changing the packet type should invalidate authentication")
        } catch (_: javax.crypto.AEADBadTagException) {
            // Expected AAD mismatch.
        }

        try {
            sharedReceiver.decrypt(valid, 17)
            throw AssertionError("Replayed nonce should be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected replay rejection.
        }
    }
}
