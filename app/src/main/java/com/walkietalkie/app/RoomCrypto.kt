package com.walkietalkie.app

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.LinkedHashSet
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
    private val seenNonces = LinkedHashSet<String>()

    fun newChallenge(): ByteArray = ByteArray(32).also(random::nextBytes)

    fun createProof(challenge: ByteArray): ByteArray = hmac(challenge)

    fun verifyProof(challenge: ByteArray, proof: ByteArray): Boolean =
        MessageDigest.isEqual(hmac(challenge), proof)

    fun sessionFor(challenge: ByteArray): RoomCrypto = RoomCrypto(hmac(challenge))

    @Synchronized
    fun encrypt(plain: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val encrypted = cipher.doFinal(plain)
        return nonce + encrypted
    }

    @Synchronized
    fun decrypt(packet: ByteArray): ByteArray {
        require(packet.size >= NONCE_BYTES + TAG_BYTES) { "Encrypted audio frame is too short" }
        val nonce = packet.copyOfRange(0, NONCE_BYTES)
        val nonceKey = nonce.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(!seenNonces.contains(nonceKey)) { "Repeated encrypted audio frame" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val plain = cipher.doFinal(packet, NONCE_BYTES, packet.size - NONCE_BYTES)
        seenNonces.add(nonceKey)
        if (seenNonces.size > MAX_REMEMBERED_NONCES) {
            val iterator = seenNonces.iterator()
            iterator.next()
            iterator.remove()
        }
        return plain
    }

    private fun hmac(data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    companion object {
        private const val NONCE_BYTES = 12
        private const val TAG_BYTES = 16
        private const val MAX_REMEMBERED_NONCES = 512
        private val random = SecureRandom()

        fun createHost(): Pair<RoomCrypto, String> {
            val raw = ByteArray(16).also(random::nextBytes)
            val code = raw.joinToString("") { "%02X".format(it.toInt() and 0xff) }
            return RoomCrypto(MessageDigest.getInstance("SHA-256").digest(raw)) to code
        }

        fun fromInviteCode(value: String): RoomCrypto {
            val normalized = value.replace("-", "").replace(" ", "").trim()
            require(normalized.matches(Regex("(?i)^[0-9a-f]{32}$"))) {
                "Enter the 32-character channel invite code"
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
