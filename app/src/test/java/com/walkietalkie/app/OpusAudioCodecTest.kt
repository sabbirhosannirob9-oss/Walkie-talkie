package com.walkietalkie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusAudioCodecTest {
    @Test
    fun encodesAndDecodesOneFortyMillisecondVoiceFrame() {
        val codec = OpusAudioCodec()
        assertTrue("Opus encoder and decoder should initialize", codec.isAvailable)

        val pcm = ShortArray(OpusAudioCodec.FRAME_SAMPLES) { index ->
            (12000.0 * kotlin.math.sin(2.0 * Math.PI * 440.0 * index / OpusAudioCodec.SAMPLE_RATE)).toInt().toShort()
        }

        val packet = codec.encode(pcm)
        assertNotNull("Opus packet should be produced", packet)
        assertTrue("Compressed packet should be smaller than PCM frame", packet!!.size < pcm.size * 2)

        val decoded = codec.decode(packet)
        assertNotNull("Opus packet should decode", decoded)
        assertEquals(OpusAudioCodec.FRAME_SAMPLES, decoded!!.size)
    }

    @Test
    fun decoderOnlyModeDoesNotCreateEncoder() {
        val codec = OpusAudioCodec(encodeEnabled = false, decodeEnabled = true)
        assertTrue(codec.canDecode)
        assertTrue(!codec.canEncode)
        assertTrue(codec.encode(ShortArray(OpusAudioCodec.FRAME_SAMPLES)) == null)
    }
}
