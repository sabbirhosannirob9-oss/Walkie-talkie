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
 * LAN voice room transport.
 * One host relays PCM frames to room peers. This is a local star network,
 * not a multi-hop mesh implementation.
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
        const val MAX_ROOM_MEMBERS = 50 // includes the host; subject to device/network testing
    }

    private val executor = Executors.newCachedThreadPool()
    private val peers = CopyOnWriteArrayList<Peer>()
    private val running = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val talking = AtomicBoolean(false)
    private val playerLock = Any()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Peer? = null
    @Volatile private var hosting = false
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null

    fun isReady(): Boolean = ready.get()

    fun startHost(channel: String) {
        if (!running.compareAndSet(false, true)) return
        hosting = true
        executor.execute {
            try {
                val socketServer = ServerSocket(PORT)
                server = socketServer
                ready.set(true)
                onStatus("Hosting $channel · port $PORT · 1/$MAX_ROOM_MEMBERS members")
                while (running.get()) {
                    val socket = socketServer.accept()
                    socket.tcpNoDelay = true
                    if (peers.size >= MAX_ROOM_MEMBERS - 1) {
                        socket.close()
                        onStatus("Room full · maximum $MAX_ROOM_MEMBERS members")
                        continue
                    }
                    val peer = Peer(socket)
                    peers.add(peer)
                    onStatus("Channel active · ${peers.size + 1}/$MAX_ROOM_MEMBERS members")
                    executor.execute { readPeer(peer, true) }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Host error: ${e.localizedMessage}")
            } finally {
                ready.set(false)
            }
        }
    }

    fun joinHost(hostIp: String, port: Int = PORT) {
        if (!running.compareAndSet(false, true)) return
        hosting = false
        executor.execute {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(java.net.InetSocketAddress(hostIp, port), 8000)
                val peer = Peer(socket)
                client = peer
                ready.set(true)
                onStatus("Connected to $hostIp · channel ready")
                readPeer(peer, false)
            } catch (e: Exception) {
                ready.set(false)
                running.set(false)
                onStatus("Connection failed: ${e.localizedMessage}")
            }
        }
    }

    fun startTalking() {
        if (!ready.get() || !running.get() || !talking.compareAndSet(false, true)) return
        executor.execute {
            var input: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                if (min <= 0) throw IllegalStateException("Microphone format is unavailable")
                input = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min, MAX_FRAME_BYTES * 4)
                )
                if (input.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("Microphone could not be initialized")
                }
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
                    } else if (count < 0) {
                        throw IllegalStateException("Microphone read failed ($count)")
                    }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Microphone error: ${e.localizedMessage}")
            } finally {
                talking.set(false)
                try { input?.stop() } catch (_: Exception) {}
                try { input?.release() } catch (_: Exception) {}
                if (recorder === input) recorder = null
            }
        }
    }

    fun stopTalking() {
        talking.set(false)
    }

    private fun sendFrame(bytes: ByteArray) {
        val targets = if (hosting) peers.toList() else listOfNotNull(client)
        targets.forEach { peer ->
            try {
                synchronized(peer.output) {
                    peer.output.writeInt(bytes.size)
                    peer.output.write(bytes)
                    peer.output.flush()
                }
            } catch (_: Exception) {
                removePeer(peer)
            }
        }
    }

    private fun readPeer(peer: Peer, relay: Boolean) {
        try {
            while (running.get() && !peer.socket.isClosed) {
                val size = peer.input.readInt()
                if (size !in 2..MAX_FRAME_BYTES || size % 2 != 0) {
                    throw IllegalStateException("Invalid audio frame")
                }
                val bytes = ByteArray(size)
                peer.input.readFully(bytes)
                val samples = ShortArray(size / 2) { i ->
                    (((bytes[i * 2 + 1].toInt() shl 8) or
                        (bytes[i * 2].toInt() and 0xff))).toShort()
                }
                play(samples)
                onVoice(samples)
                if (relay) {
                    peers.filter { it !== peer }.forEach { target ->
                        try {
                            synchronized(target.output) {
                                target.output.writeInt(size)
                                target.output.write(bytes)
                                target.output.flush()
                            }
                        } catch (_: Exception) {
                            removePeer(target)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            removePeer(peer)
        }
    }

    private fun removePeer(peer: Peer) {
        val removed = peers.remove(peer)
        if (client === peer) client = null
        try { peer.socket.close() } catch (_: Exception) {}
        if (removed && running.get()) {
            onStatus("Peer disconnected · ${peers.size + 1}/$MAX_ROOM_MEMBERS members")
        } else if (running.get() && !hosting && client == null) {
            ready.set(false)
            running.set(false)
            onStatus("Disconnected from host")
        }
    }

    private fun play(samples: ShortArray) {
        synchronized(playerLock) {
            try {
                var track = player
                if (track == null) {
                    val min = AudioTrack.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (min <= 0) return
                    track = AudioTrack(
                        AudioManager.STREAM_VOICE_CALL, SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(min, MAX_FRAME_BYTES * 8), AudioTrack.MODE_STREAM
                    )
                    if (track.state != AudioTrack.STATE_INITIALIZED) {
                        track.release()
                        return
                    }
                    player = track
                    track.play()
                }
                track.write(samples, 0, samples.size)
            } catch (_: Exception) { }
        }
    }

    fun stop() {
        running.set(false)
        ready.set(false)
        talking.set(false)
        try { server?.close() } catch (_: Exception) {}
        peers.forEach { try { it.socket.close() } catch (_: Exception) {} }
        try { client?.socket?.close() } catch (_: Exception) {}
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        synchronized(playerLock) {
            try { player?.pause() } catch (_: Exception) {}
            try { player?.flush() } catch (_: Exception) {}
            try { player?.release() } catch (_: Exception) {}
            player = null
        }
        recorder = null
        server = null
        client = null
        hosting = false
        peers.clear()
    }

    private class Peer(val socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
    }
}
