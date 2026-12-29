package com.walkietalkie.app

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.AudioManager
import android.media.MediaRecorder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host-and-spoke LAN voice room.
 * The host is the authority for room membership and push-to-talk floor ownership.
 * This is not mesh routing and the 50-device setting is a configured cap, not a
 * measured guarantee of voice quality at that scale.
 */
class LocalVoiceNode(
    private val onStatus: (String) -> Unit,
    private val onVoice: (ShortArray) -> Unit,
    private val onRoomUpdate: (List<String>, String) -> Unit
) {
    companion object {
        private const val PORT = 47890
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 640
        private const val MAX_FRAME_BYTES = FRAME_SAMPLES * 2
        private const val JOIN = 10
        private const val AUDIO = 1
        private const val FLOOR_REQUEST = 2
        private const val FLOOR_GRANTED = 3
        private const val FLOOR_RELEASE = 4
        private const val ROSTER = 5
        private const val SPEAKER = 6
        private const val ROOM_INFO = 7
        private const val REJECT = 8
        const val MAX_ROOM_MEMBERS = 50
    }

    private val executor = Executors.newCachedThreadPool()
    private val peers = CopyOnWriteArrayList<Peer>()
    private val running = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val talking = AtomicBoolean(false)
    private val playerLock = Any()
    private val floorLock = Any()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Peer? = null
    @Volatile private var hosting = false
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null
    @Volatile private var roomName = "OPEN CHANNEL"
    @Volatile private var displayName = "Guest"
    @Volatile private var currentSpeaker = ""
    @Volatile private var clientHasFloor = false
    @Volatile private var hostHasFloor = false

    fun isReady(): Boolean = ready.get()
    fun currentRoomName(): String = roomName

    fun startHost(channel: String) {
        if (!running.compareAndSet(false, true)) return
        hosting = true
        roomName = channel.trim().ifBlank { "OPEN CHANNEL" }
        displayName = "Host"
        executor.execute {
            try {
                val socketServer = ServerSocket(PORT)
                server = socketServer
                ready.set(true)
                publishRoom()
                onStatus("Hosting $roomName · port $PORT")
                while (running.get()) {
                    val socket = socketServer.accept()
                    socket.tcpNoDelay = true
                    if (peers.size >= MAX_ROOM_MEMBERS - 1) {
                        try {
                            val out = DataOutputStream(socket.getOutputStream())
                            out.writeInt(REJECT)
                            out.writeUTF("Room is full")
                            out.flush()
                        } catch (_: Exception) {}
                        socket.close()
                        continue
                    }
                    val peer = Peer(socket)
                    executor.execute { readPeer(peer, true) }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Host error: ${e.localizedMessage}")
            } finally {
                ready.set(false)
            }
        }
    }

    fun joinHost(hostIp: String, port: Int = PORT, name: String = "Guest") {
        if (!running.compareAndSet(false, true)) return
        hosting = false
        displayName = name.trim().ifBlank { "Guest" }.take(24)
        executor.execute {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(java.net.InetSocketAddress(hostIp, port), 8000)
                val peer = Peer(socket)
                client = peer
                synchronized(peer.output) {
                    peer.output.writeInt(JOIN)
                    peer.output.writeUTF(displayName)
                    peer.output.flush()
                }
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
                if (!requestFloor()) {
                    talking.set(false)
                    onStatus("Channel busy · wait for the speaker to finish")
                    return@execute
                }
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
                        sendAudio(bytes)
                    } else if (count < 0) {
                        throw IllegalStateException("Microphone read failed ($count)")
                    }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Microphone error: ${e.localizedMessage}")
            } finally {
                talking.set(false)
                releaseFloor()
                try { input?.stop() } catch (_: Exception) {}
                try { input?.release() } catch (_: Exception) {}
                if (recorder === input) recorder = null
            }
        }
    }

    fun stopTalking() {
        talking.set(false)
    }

    private fun requestFloor(): Boolean {
        if (hosting) {
            synchronized(floorLock) {
                if (currentSpeaker.isNotEmpty() && currentSpeaker != "Host") return false
                currentSpeaker = "Host"
                hostHasFloor = true
            }
            broadcastSpeaker()
            return true
        }
        val peer = client ?: return false
        clientHasFloor = false
        sendControl(peer, FLOOR_REQUEST)
        val until = System.currentTimeMillis() + 4500
        while (running.get() && talking.get() && !clientHasFloor &&
            System.currentTimeMillis() < until) Thread.sleep(40)
        return clientHasFloor
    }

    private fun releaseFloor() {
        if (hosting) {
            synchronized(floorLock) {
                if (currentSpeaker == "Host") {
                    currentSpeaker = ""
                    hostHasFloor = false
                }
            }
            broadcastSpeaker()
        } else {
            clientHasFloor = false
            client?.let { sendControl(it, FLOOR_RELEASE) }
        }
    }

    private fun sendAudio(bytes: ByteArray) {
        if (hosting) {
            if (!hostHasFloor) return
            val samples = ShortArray(bytes.size / 2) { i ->
                (((bytes[i * 2 + 1].toInt() shl 8) or
                    (bytes[i * 2].toInt() and 0xff))).toShort()
            }
            play(samples)
            onVoice(samples)
            relayAudio(null, bytes)
        } else {
            val peer = client ?: return
            if (!clientHasFloor) return
            try {
                synchronized(peer.output) {
                    peer.output.writeInt(AUDIO)
                    peer.output.writeInt(bytes.size)
                    peer.output.write(bytes)
                    peer.output.flush()
                }
            } catch (_: Exception) {
                removePeer(peer)
            }
        }
    }

    private fun readPeer(peer: Peer, isHost: Boolean) {
        try {
            while (running.get() && !peer.socket.isClosed) {
                when (val type = peer.input.readInt()) {
                    JOIN -> {
                        if (!isHost || peer.joined) throw IllegalStateException("Unexpected join packet")
                        peer.name = peer.input.readUTF().take(24).ifBlank { "Guest" }
                        peer.joined = true
                        peers.add(peer)
                        synchronized(floorLock) {
                            sendRoomInfo(peer)
                            sendRoster(peer)
                            sendSpeaker(peer)
                        }
                        publishRoom()
                        onStatus("${peer.name} joined · ${peers.size + 1}/$MAX_ROOM_MEMBERS")
                    }
                    AUDIO -> {
                        val size = peer.input.readInt()
                        if (size !in 2..MAX_FRAME_BYTES || size % 2 != 0) {
                            throw IllegalStateException("Invalid audio frame")
                        }
                        val bytes = ByteArray(size)
                        peer.input.readFully(bytes)
                        if (isHost) {
                            if (peer.floorGranted && currentSpeaker == peer.name) relayAudio(peer, bytes)
                        } else {
                            val samples = ShortArray(size / 2) { i ->
                                (((bytes[i * 2 + 1].toInt() shl 8) or
                                    (bytes[i * 2].toInt() and 0xff))).toShort()
                            }
                            play(samples)
                            onVoice(samples)
                        }
                    }
                    FLOOR_REQUEST -> {
                        if (!isHost || !peer.joined) continue
                        var granted = false
                        synchronized(floorLock) {
                            if (currentSpeaker.isEmpty()) {
                                currentSpeaker = peer.name
                                peer.floorGranted = true
                                granted = true
                            }
                        }
                        if (granted) {
                            sendControl(peer, FLOOR_GRANTED)
                            broadcastSpeaker()
                        }
                    }
                    FLOOR_GRANTED -> {
                        if (isHost) continue
                        clientHasFloor = true
                        onStatus("You have the floor · speak now")
                    }
                    FLOOR_RELEASE -> {
                        if (!isHost || !peer.joined) continue
                        synchronized(floorLock) {
                            if (peer.floorGranted && currentSpeaker == peer.name) {
                                peer.floorGranted = false
                                currentSpeaker = ""
                            }
                        }
                        broadcastSpeaker()
                    }
                    ROSTER -> {
                        if (isHost) continue
                        val count = peer.input.readInt().coerceIn(1, MAX_ROOM_MEMBERS)
                        val names = (0 until count).map { peer.input.readUTF() }
                        val speaker = peer.input.readUTF()
                        onRoomUpdate(names, speaker)
                    }
                    SPEAKER -> {
                        if (isHost) continue
                        val speaker = peer.input.readUTF()
                        onRoomUpdate(emptyList(), speaker)
                    }
                    ROOM_INFO -> {
                        if (isHost) continue
                        roomName = peer.input.readUTF()
                        ready.set(true)
                        onStatus("Joined $roomName")
                    }
                    REJECT -> {
                        val reason = peer.input.readUTF()
                        throw IllegalStateException(reason)
                    }
                    else -> throw IllegalStateException("Unknown packet type $type")
                }
            }
        } catch (e: Exception) {
            if (running.get() && e.message != null && e.message != "Socket closed") {
                onStatus(e.localizedMessage ?: "Connection ended")
            }
            removePeer(peer)
        }
    }

    private fun relayAudio(sender: Peer?, bytes: ByteArray) {
        peers.filter { it !== sender && it.joined }.forEach { target ->
            try {
                synchronized(target.output) {
                    target.output.writeInt(AUDIO)
                    target.output.writeInt(bytes.size)
                    target.output.write(bytes)
                    target.output.flush()
                }
            } catch (_: Exception) { removePeer(target) }
        }
    }

    private fun sendControl(peer: Peer, type: Int) {
        try {
            synchronized(peer.output) {
                peer.output.writeInt(type)
                peer.output.flush()
            }
        } catch (_: Exception) { removePeer(peer) }
    }

    private fun sendRoomInfo(peer: Peer) {
        synchronized(peer.output) {
            peer.output.writeInt(ROOM_INFO)
            peer.output.writeUTF(roomName)
            peer.output.flush()
        }
    }

    private fun sendRoster(peer: Peer) {
        val names = listOf("Host") + peers.filter { it.joined }.map { it.name }
        synchronized(peer.output) {
            peer.output.writeInt(ROSTER)
            peer.output.writeInt(names.size)
            names.forEach { peer.output.writeUTF(it) }
            peer.output.writeUTF(currentSpeaker)
            peer.output.flush()
        }
    }

    private fun sendSpeaker(peer: Peer) {
        synchronized(peer.output) {
            peer.output.writeInt(SPEAKER)
            peer.output.writeUTF(currentSpeaker)
            peer.output.flush()
        }
    }

    private fun broadcastSpeaker() {
        peers.filter { it.joined }.forEach { sendSpeaker(it) }
        publishRoom()
    }

    private fun publishRoom() {
        val names = listOf("Host") + peers.filter { it.joined }.map { it.name }
        onRoomUpdate(names, currentSpeaker)
        peers.filter { it.joined }.forEach { sendRoster(it) }
    }

    private fun removePeer(peer: Peer) {
        val removed = peers.remove(peer)
        if (client === peer) client = null
        if (removed) {
            synchronized(floorLock) {
                if (peer.floorGranted && currentSpeaker == peer.name) currentSpeaker = ""
                peer.floorGranted = false
            }
        }
        try { peer.socket.close() } catch (_: Exception) {}
        if (removed && running.get()) {
            publishRoom()
            onStatus("${peer.name} left · ${peers.size + 1}/$MAX_ROOM_MEMBERS")
        } else if (running.get() && !hosting && client == null) {
            ready.set(false)
            running.set(false)
            clientHasFloor = false
            onRoomUpdate(emptyList(), "")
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
            } catch (_: Exception) {}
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
        currentSpeaker = ""
        hostHasFloor = false
        clientHasFloor = false
        peers.clear()
        onRoomUpdate(emptyList(), "")
    }

    private class Peer(val socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        @Volatile var name: String = "Guest"
        @Volatile var joined: Boolean = false
        @Volatile var floorGranted: Boolean = false
    }
}
