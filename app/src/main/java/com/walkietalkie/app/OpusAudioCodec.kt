package com.walkietalkie.app

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder

/** Stateful mono Opus VOIP codec: 16 kHz, 40 ms frames. */
internal class OpusAudioCodec(encodeEnabled: Boolean = true, decodeEnabled: Boolean = true) {
    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 640
        const val MAX_PACKET_BYTES = 1500
        private const val TARGET_BITRATE = 24000
    }

    private val encoder: OpusEncoder?
    private val decoder: OpusDecoder?
    val canEncode: Boolean get() = encoder != null
    val canDecode: Boolean get() = decoder != null

    init {
        var enc: OpusEncoder? = null
        var dec: OpusDecoder? = null
        try {
            if (encodeEnabled) {
                enc = OpusEncoder(SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                    setBitrate(TARGET_BITRATE)
                    setComplexity(4)
                }
            }
            if (decodeEnabled) dec = OpusDecoder(SAMPLE_RATE, 1)
        } catch (_: Exception) {
            enc = null
            dec = null
        }
        encoder = enc
        decoder = dec
    }

    val isAvailable: Boolean get() = canEncode && canDecode

    @Synchronized
    fun encode(pcm: ShortArray): ByteArray? {
        val active = encoder ?: return null
        if (pcm.size != FRAME_SAMPLES) return null
        return try {
            val output = ByteArray(MAX_PACKET_BYTES)
            val length = active.encode(pcm, 0, FRAME_SAMPLES, output, 0, output.size)
            if (length <= 0 || length > output.size) null else output.copyOf(length)
        } catch (_: Exception) { null }
    }

    @Synchronized
    fun decode(packet: ByteArray): ShortArray? {
        val active = decoder ?: return null
        if (packet.isEmpty() || packet.size > MAX_PACKET_BYTES) return null
        return try {
            val output = ShortArray(FRAME_SAMPLES * 3)
            val samples = active.decode(packet, 0, packet.size, output, 0, output.size, false)
            if (samples <= 0 || samples > output.size) null else output.copyOf(samples)
        } catch (_: Exception) { null }
    }
}
