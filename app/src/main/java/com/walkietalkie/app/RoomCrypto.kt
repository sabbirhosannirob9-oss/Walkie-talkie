package com.walkietalkie.app

import java.security.MessageDigest
import java.security.SecureRandom
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Shared-secret room pairing and authenticated audio-payload encryption.
 * The 128-bit invite secret is shared out-of-band by the host.
 */
internal class RoomCrypto private constructor(private val key: ByteArray) {
    private val random = SecureRandom()
    private val localPrefix = ByteArray(PREFIX_BYTES).also(random::nextBytes)
    private var sendCounter = 0L
    private var remotePrefix: ByteArray? = null
    private var lastReceivedCounter = 0L

    fun newChallenge(): ByteArray = ByteArray(32).also(random::nextBytes)

    fun createProof(challenge: ByteArray): ByteArray =
        hmac("WALKIE-PAIRING-PROOF-v1".toByteArray(Charsets.UTF_8) + challenge)

    fun verifyProof(challenge: ByteArray, proof: ByteArray): Boolean =
        MessageDigest.isEqual(createProof(challenge), proof)

    fun sessionFor(challenge: ByteArray): RoomCrypto =
        RoomCrypto(hmac("WALKIE-AUDIO-SESSION-v1".toByteArray(Charsets.UTF_8) + challenge))

    @Synchronized
    fun encrypt(plain: ByteArray, packetType: Int): ByteArray {
        check(sendCounter < MAX_COUNTER) { "Audio session nonce limit reached" }
        sendCounter += 1L
        val nonce = localPrefix + ByteBuffer.allocate(COUNTER_BYTES).putInt(sendCounter.toInt()).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(ByteBuffer.allocate(4).putInt(packetType).array())
        val encrypted = cipher.doFinal(plain)
        return nonce + encrypted
    }

    @Synchronized
    fun decrypt(packet: ByteArray, packetType: Int): ByteArray {
        require(packet.size >= NONCE_BYTES + TAG_BYTES) { "Encrypted audio frame is too short" }
        val nonce = packet.copyOfRange(0, NONCE_BYTES)
        val prefix = nonce.copyOfRange(0, PREFIX_BYTES)
        val counter = ByteBuffer.wrap(nonce).getInt(PREFIX_BYTES).toLong() and 0xffff_ffffL
        require(counter > lastReceivedCounter) { "Repeated or out-of-order encrypted audio frame" }
        val expectedPrefix = remotePrefix
        require(expectedPrefix == null || MessageDigest.isEqual(expectedPrefix, prefix)) { "Unexpected audio session nonce prefix" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(ByteBuffer.allocate(4).putInt(packetType).array())
        val plain = cipher.doFinal(packet, NONCE_BYTES, packet.size - NONCE_BYTES)
        if (remotePrefix == null) remotePrefix = prefix
        lastReceivedCounter = counter
        return plain
    }

    private fun hmac(data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    companion object {
        private const val PREFIX_BYTES = 8
        private const val COUNTER_BYTES = 4
        private const val MAX_COUNTER = 0xffff_ffffL
        private const val NONCE_BYTES = PREFIX_BYTES + COUNTER_BYTES
        private const val TAG_BYTES = 16
        private val random = SecureRandom()

        // Public open-channel key: pairing is intentionally not secret or invite-code gated.
        const val OPEN_CHANNEL_CODE = "57414C4B49454F50454E4348414E4E45"

        fun openChannel(): RoomCrypto {
            val raw = OPEN_CHANNEL_CODE.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            return RoomCrypto(MessageDigest.getInstance("SHA-256").digest(raw))
        }

        fun createHost(): Pair<RoomCrypto, String> {\n            val raw = ByteArray(16).also(random::nextBytes)\n            val code = raw.joinToString("") { "%02X".format(it.toInt() and 0xff) }\n            return RoomCrypto(MessageDigest.getInstance("SHA-256").digest(raw)) to code\n        }

        fun fromInviteCode(value: String): RoomCrypto {
            val normalized = value.replace("-", "").replace(" ", "").trim()
            require(normalized.matches(Regex("(?i)^[0-9a-f]{32}$"))) {
                "Enter a 32-character hexadecimal code"
            }
            val raw = ByteArray(16) { index ->
                normalized.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
            return RoomCrypto(MessageDigest.getInstance("SHA-256").digest(raw))
        }

        fun formatInviteCode(code: String): String =
            code.chunked(4).joinToString("-")
    }
}
