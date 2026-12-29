package com.walkietalkie.app

import org.concentus.OpusApplication
import org.concentus.OpusDecoder
import org.concentus.OpusEncoder

/** Stateful mono Opus VOIP codec: 16 kHz, 40 ms frames. */
internal class OpusAudioCodec {
    companion object {
        const val SAMPLE_RATE = 16000
        const val FRAME_SAMPLES = 640
        const val MAX_PACKET_BYTES = 1500
        private const val TARGET_BITRATE = 24000
    }

    private val encoder: OpusEncoder?
    private val decoder: OpusDecoder?

    init {
        var enc: OpusEncoder? = null
        var dec: OpusDecoder? = null
        try {
            enc = OpusEncoder(SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                setBitrate(TARGET_BITRATE)
                setComplexity(4)
            }
            dec = OpusDecoder(SAMPLE_RATE, 1)
        } catch (_: Exception) {
            enc = null
            dec = null
        }
        encoder = enc
        decoder = dec
    }

    val isAvailable: Boolean get() = encoder != null && decoder != null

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
