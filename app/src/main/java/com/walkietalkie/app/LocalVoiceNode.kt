package com.walkietalkie.app

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.AudioManager
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * First LAN voice transport. Devices join the same Wi-Fi/hotspot; one device hosts
 * a TCP room and relays framed PCM audio to every connected peer.
 * This is intentionally a LAN transport, not a claim of long-range mesh routing.
 */
class LocalVoiceNode(
    private val onStatus: (String) -> Unit,
    private val onVoice: (ShortArray) -> Unit
) {
    companion object {
        private const val PORT = 47890
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 640 // 40 ms
        private const val MAX_FRAME_BYTES = FRAME_SAMPLES * 2
    }

    private val executor = Executors.newCachedThreadPool()
    private val peers = CopyOnWriteArrayList<Peer>()
    private val running = AtomicBoolean(false)
    private val talking = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Peer? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null

    fun startHost(channel: String) {
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                server = ServerSocket(PORT)
                onStatus("Hosting $channel · port $PORT · waiting for peers")
                while (running.get()) {
                    val socket = server!!.accept()
                    socket.tcpNoDelay = true
                    val peer = Peer(socket)
                    peers.add(peer)
                    executor.execute { readPeer(peer, true) }
                    onStatus("Channel active · ${peers.size} connected")
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Host error: ${e.localizedMessage}")
            }
        }
    }

    fun joinHost(hostIp: String) {
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                val socket = Socket(hostIp, PORT)
                socket.tcpNoDelay = true
                val peer = Peer(socket)
                client = peer
                onStatus("Connected to $hostIp · channel ready")
                readPeer(peer, false)
            } catch (e: Exception) {
                running.set(false)
                onStatus("Connection failed: ${e.localizedMessage}")
            }
        }
    }

    fun startTalking() {
        if (!running.get() || !talking.compareAndSet(false, true)) return
        executor.execute {
            try {
                val min = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val input = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min, MAX_FRAME_BYTES * 4)
                )
                recorder = input
                input.startRecording()
                val buffer = ShortArray(FRAME_SAMPLES)
                while (running.get() && talking.get()) {
                    val count = input.read(buffer, 0, buffer.size)
                    if (count > 0) {
                        val bytes = ByteArray(count * 2)
                        for (i in 0 until count) {
                            bytes[i * 2] = (buffer[i].toInt() and 0xff).toByte()
                            bytes[i * 2 + 1] = (buffer[i].toInt() shr 8).toByte()
                        }
                        sendFrame(bytes)
                    }
                }
                input.stop()
                input.release()
                recorder = null
            } catch (e: Exception) {
                talking.set(false)
                onStatus("Microphone error: ${e.localizedMessage}")
            }
        }
    }

    fun stopTalking() { talking.set(false) }

    private fun sendFrame(bytes: ByteArray) {
        try {
            val targets = if (server != null) peers.toList() else listOfNotNull(client)
            targets.forEach { peer ->
                synchronized(peer.output) {
                    peer.output.writeInt(bytes.size)
                    peer.output.write(bytes)
                    peer.output.flush()
                }
            }
        } catch (e: Exception) {
            onStatus("Audio link interrupted")
        }
    }

    private fun readPeer(peer: Peer, relay: Boolean) {
        try {
            while (running.get() && !peer.socket.isClosed) {
                val size = peer.input.readInt()
                if (size !in 2..MAX_FRAME_BYTES) throw IllegalStateException("Invalid audio frame")
                val bytes = ByteArray(size)
                peer.input.readFully(bytes)
                val samples = ShortArray(size / 2) { i ->
                    (((bytes[i * 2 + 1].toInt() shl 8) or (bytes[i * 2].toInt() and 0xff))).toShort()
                }
                play(samples)
                onVoice(samples)
                if (relay) {
                    peers.filter { it !== peer }.forEach { target ->
                        synchronized(target.output) {
                            target.output.writeInt(size)
                            target.output.write(bytes)
                            target.output.flush()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            peers.remove(peer)
            if (client === peer) client = null
            try { peer.socket.close() } catch (_: Exception) {}
            if (running.get()) onStatus("Peer disconnected")
        }
    }

    private fun play(samples: ShortArray) {
        try {
            var track = player
            if (track == null) {
                val min = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                track = AudioTrack(
                    AudioManager.STREAM_VOICE_CALL, SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min, MAX_FRAME_BYTES * 4), AudioTrack.MODE_STREAM
                )
                player = track
                track.play()
            }
            track.write(samples, 0, samples.size)
        } catch (_: Exception) { }
    }

    fun stop() {
        running.set(false)
        talking.set(false)
        try { server?.close() } catch (_: Exception) {}
        peers.forEach { try { it.socket.close() } catch (_: Exception) {} }
        try { client?.socket?.close() } catch (_: Exception) {}
        try { recorder?.stop(); recorder?.release() } catch (_: Exception) {}
        try { player?.stop(); player?.release() } catch (_: Exception) {}
        recorder = null
        player = null
        server = null
        client = null
        peers.clear()
    }

    private class Peer(val socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
    }
}
