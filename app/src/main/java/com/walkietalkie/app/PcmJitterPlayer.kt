package com.walkietalkie.app

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Small bounded PCM playback queue. Network receive threads only enqueue frames;
 * a dedicated worker performs AudioTrack writes so slow audio output cannot block
 * socket reads. Oldest queued frames are discarded under sustained overload.
 */
internal class PcmJitterPlayer {
    companion object {
        private const val SAMPLE_RATE = 16000
        private const val QUEUE_CAPACITY = 12 // approximately 480 ms at 40 ms/frame
    }

    private val queue = ArrayBlockingQueue<ShortArray>(QUEUE_CAPACITY)
    private val running = AtomicBoolean(true)
    private val worker = Thread({ playbackLoop() }, "Walkie-Audio-Playback").apply {
        isDaemon = true
        start()
    }

    fun offer(samples: ShortArray) {
        if (!running.get() || samples.isEmpty()) return
        val frame = samples.copyOf()
        if (!queue.offer(frame)) {
            queue.poll()
            queue.offer(frame)
        }
    }

    private fun playbackLoop() {
        var track: AudioTrack? = null
        try {
            val minBuffer = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) return
            val audio = AudioTrack(
                AudioManager.STREAM_VOICE_CALL,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, 4096),
                AudioTrack.MODE_STREAM
            )
            if (audio.state != AudioTrack.STATE_INITIALIZED) {
                audio.release()
                return
            }
            track = audio
            audio.play()
            while (running.get() || queue.isNotEmpty()) {
                val frame = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                var offset = 0
                while (running.get() && offset < frame.size) {
                    val written = audio.write(frame, offset, frame.size - offset)
                    if (written <= 0) break
                    offset += written
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // Audio output can be unavailable on some devices; the network session remains alive.
        } finally {
            try { track?.pause() } catch (_: Exception) {}
            try { track?.flush() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
        }
    }

    fun close() {
        if (!running.compareAndSet(true, false)) return
        queue.clear()
        worker.interrupt()
    }
}
