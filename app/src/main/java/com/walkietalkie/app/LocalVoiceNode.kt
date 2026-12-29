package com.walkietalkie.app

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local voice room with host-authoritative PTT and an optional encrypted multi-hop overlay.
 * The host remains the floor authority; mesh-only members request turns through relayed control.
 * The 50-device setting is a configured cap, not a measured voice-quality guarantee.
 */
class LocalVoiceNode(
    onStatus: (String) -> Unit = {},
    onVoice: (ShortArray) -> Unit = {},
    onRoomUpdate: (List<String>, String) -> Unit = { _, _ -> },
    onPrivateCallEvent: (String, String) -> Unit = { _, _ -> }
) {
    companion object {
        private const val PORT = 47890
        private const val PROTOCOL_VERSION = 5
        private const val AUTH_CHALLENGE = 20
        private const val AUTH_OK = 21
        private const val ENCRYPTED_CONTROL = 22
        private const val MAX_CONTROL_PACKET_BYTES = 8192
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
        private const val PRIVATE_REQUEST = 11
        private const val PRIVATE_INCOMING = 12
        private const val PRIVATE_ACCEPT = 13
        private const val PRIVATE_REJECT = 14
        private const val PRIVATE_STARTED = 15
        private const val PRIVATE_END = 16
        private const val PRIVATE_AUDIO = 17
        private const val AUDIO_OPUS = 18
        private const val PRIVATE_AUDIO_OPUS = 19
        private const val MESH_AUDIO = 1
        private const val MESH_FLOOR_REQUEST = 2
        private const val MESH_FLOOR_GRANTED = 3
        private const val MESH_FLOOR_RELEASE = 4
        private const val MESH_SPEAKER = 5
        private const val MESH_JOIN = 6
        private const val MESH_ROSTER = 7
        private const val MESH_HEARTBEAT_INTERVAL_MS = 5_000L
        private const val MESH_MEMBER_TIMEOUT_MS = 20_000L
        const val MAX_ROOM_MEMBERS = 50
    }

    @Volatile private var statusListener: (String) -> Unit = onStatus
    @Volatile private var voiceListener: (ShortArray) -> Unit = onVoice
    @Volatile private var roomListener: (List<String>, String) -> Unit = onRoomUpdate
    @Volatile private var privateCallListener: (String, String) -> Unit = onPrivateCallEvent

    fun updateCallbacks(
        onStatus: (String) -> Unit,
        onVoice: (ShortArray) -> Unit,
        onRoomUpdate: (List<String>, String) -> Unit,
        onPrivateCallEvent: (String, String) -> Unit
    ) {
        statusListener = onStatus
        voiceListener = onVoice
        roomListener = onRoomUpdate
        privateCallListener = onPrivateCallEvent
        if (ready.get()) {
            statusListener("Connected · $roomName")
            roomListener(if (hosting || meshOnly) meshRoster else emptyList(), currentSpeaker)
        }
    }

    private val executor = Executors.newCachedThreadPool()
    private val peers = CopyOnWriteArrayList<Peer>()
    private val running = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val talking = AtomicBoolean(false)
    private val privateAudioRunning = AtomicBoolean(false)
    private val reconnecting = AtomicBoolean(false)
    @Volatile private var lastHostIp: String = ""
    @Volatile private var lastHostPort: Int = PORT
    @Volatile private var playback: PcmJitterPlayer? = null
    private val opusCodec = OpusAudioCodec()
    private val meshAudioEnabled = AtomicBoolean(false)
    private val meshTransport = MeshOverlayTransport(
        onMessage = ::onMeshMessage,
        onStatus = { message ->
            statusListener(message)
            if (message.startsWith("Mesh peer connected") && !hosting) sendMeshJoin()
        }
    )
    @Volatile private var roomCrypto: RoomCrypto? = null
    @Volatile private var pairingCrypto: RoomCrypto? = null
    @Volatile private var inviteCode: String = ""
    private val floorLock = Any()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Peer? = null
    @Volatile private var hosting = false
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var privateRecorder: AudioRecord? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var roomName = "OPEN CHANNEL"
    @Volatile private var displayName = "Guest"
    @Volatile private var currentSpeaker = ""
    @Volatile private var clientHasFloor = false
    @Volatile private var hostHasFloor = false
    @Volatile private var privateCallActive = false
    @Volatile private var privateCaller = ""
    @Volatile private var privateTarget = ""
    @Volatile private var pendingCaller = ""
    @Volatile private var meshOnly = false
    @Volatile private var meshRoster: List<String> = emptyList()
    @Volatile private var meshFloorLeaseUntil = 0L
    private val meshMembers = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val meshMemberLastSeen = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val meshMaintenance = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "Walkie-Mesh-Maintenance").apply { isDaemon = true }
    }.also { scheduler ->
        scheduler.scheduleAtFixedRate({
            try {
                if (!running.get() || !ready.get() || !meshAudioEnabled.get()) return@scheduleAtFixedRate
                if (hosting) {
                    val now = System.currentTimeMillis()
                    var changed = false
                    meshMemberLastSeen.entries.toList().forEach { entry ->
                        val directPeerStillJoined = peers.any { it.joined && it.meshNodeId == entry.key }
                        if (!directPeerStillJoined && now - entry.value > MESH_MEMBER_TIMEOUT_MS) {
                            meshMemberLastSeen.remove(entry.key, entry.value)
                            val removedName = meshMembers.remove(entry.key)
                            if (removedName != null) {
                                if (currentSpeaker == removedName) {
                                    currentSpeaker = ""
                                    meshFloorLeaseUntil = 0L
                                }
                                changed = true
                            }
                        }
                    }
                    if (changed) {
                        broadcastSpeaker()
                        broadcastMeshRoster()
                        statusListener("Inactive mesh members removed · ${meshMembers.size + peers.count { it.joined } + 1}/$MAX_ROOM_MEMBERS")
                    }
                } else {
                    sendMeshJoin()
                }
            } catch (_: Exception) {
                // Maintenance must never interrupt audio or room networking.
            }
        }, MESH_HEARTBEAT_INTERVAL_MS, MESH_HEARTBEAT_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun isReady(): Boolean = ready.get()
    fun isHostingRoom(): Boolean = hosting
    fun currentRoomName(): String = roomName
    fun currentInviteCode(): String = RoomCrypto.formatInviteCode(inviteCode)
    fun connectMeshPeer(ip: String) = meshTransport.connect(ip)
    fun meshNodeId(): String = meshTransport.nodeId()
    fun meshPeerCount(): Int = meshTransport.peerCount()
    fun setMeshAudioEnabled(enabled: Boolean) {
        val active = enabled || meshOnly
        meshAudioEnabled.set(active)
        if (active && !hosting) sendMeshJoin()
        statusListener(if (active) "Mesh audio enabled · all members must join the same mesh" else "Direct host audio enabled")
    }
    fun isMeshAudioEnabled(): Boolean = meshAudioEnabled.get()
    fun isMeshOnly(): Boolean = meshOnly

    fun joinMeshRoom(name: String, code: String) {
        val clientCrypto = RoomCrypto.fromInviteCode(code)
        if (!running.compareAndSet(false, true)) return
        pairingCrypto = clientCrypto
        inviteCode = code.replace("-", "").replace(" ", "").uppercase()
        hosting = false
        meshOnly = true
        displayName = name.trim().ifBlank { "Guest" }.take(24)
        roomName = "MESH CHANNEL"
        currentSpeaker = ""
        meshRoster = emptyList()
        meshAudioEnabled.set(true)
        playback = PcmJitterPlayer()
        meshTransport.start(inviteCode)
        ready.set(true)
        statusListener("Joined mesh channel · connect to a nearby mesh peer")
    }

    /** Start a host-routed one-to-one private voice session with a room member. */
    fun requestPrivateCall(memberName: String) {
        if (!ready.get() || memberName.isBlank() || privateCallActive ||
            privateCaller.isNotEmpty() || privateTarget.isNotEmpty()) return
        if (hosting) {
            val target = peers.firstOrNull { it.joined && it.name == memberName }
            if (target == null) {
                privateCallListener("error", "Member is no longer connected")
                return
            }
            privateCaller = "Host"
            privateTarget = target.name
            sendControlWithName(target, PRIVATE_INCOMING, "Host")
            privateCallListener("outgoing", target.name)
        } else {
            val peer = client ?: return
            writeEncryptedControl(peer, PRIVATE_REQUEST) { it.writeUTF(memberName) }
            privateCallListener("outgoing", memberName)
        }
    }

    fun respondToPrivateCall(accept: Boolean) {
        if (hosting) return
        val peer = client ?: return
        sendControl(peer, if (accept) PRIVATE_ACCEPT else PRIVATE_REJECT)
        if (!accept) privateCallListener("ended", "")
    }

    fun endPrivateCall() {
        stopPrivateAudio()
        if (hosting) {
            val otherName = if (privateCaller == "Host") privateTarget else privateCaller
            peers.firstOrNull { it.joined && it.name == otherName }?.let {
                sendControl(it, PRIVATE_END)
            }
            privateCallActive = false
            privateCaller = ""
            privateTarget = ""
            pendingCaller = ""
        } else {
            client?.let { sendControl(it, PRIVATE_END) }
            privateCallActive = false
            privateCaller = ""
            privateTarget = ""
        }
        privateCallListener("ended", "")
    }

    fun startHost(channel: String) {
        if (!running.compareAndSet(false, true)) return
        playback = PcmJitterPlayer()
        hosting = true
        meshOnly = false
        roomName = channel.trim().ifBlank { "OPEN CHANNEL" }
        displayName = "Host"
        val createdRoomCrypto = RoomCrypto.createHost()
        roomCrypto = createdRoomCrypto.first
        pairingCrypto = createdRoomCrypto.first
        inviteCode = createdRoomCrypto.second
        meshTransport.start(inviteCode)
        executor.execute {
            try {
                val socketServer = ServerSocket(PORT)
                server = socketServer
                ready.set(true)
                publishRoom()
                statusListener("Hosting $roomName · port $PORT · invite ${RoomCrypto.formatInviteCode(inviteCode)}")
                while (running.get()) {
                    val socket = socketServer.accept()
                    socket.tcpNoDelay = true
                    socket.soTimeout = 10_000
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
                if (running.get()) statusListener("Host error: ${e.localizedMessage}")
            } finally {
                ready.set(false)
            }
        }
    }

    fun joinHost(hostIp: String, port: Int = PORT, name: String = "Guest", code: String) {
        val clientCrypto = RoomCrypto.fromInviteCode(code)
        if (!running.compareAndSet(false, true)) return
        pairingCrypto = clientCrypto
        roomCrypto = null
        inviteCode = code.replace("-", "").replace(" ", "").uppercase()
        meshTransport.start(inviteCode)
        playback = PcmJitterPlayer()
        hosting = false
        meshOnly = false
        lastHostIp = hostIp
        lastHostPort = port
        displayName = name.trim().ifBlank { "Guest" }.take(24)
        executor.execute {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(java.net.InetSocketAddress(hostIp, port), 8000)
                socket.soTimeout = 10_000
                val peer = Peer(socket)
                client = peer
                synchronized(peer.output) {
                    peer.output.writeInt(JOIN)
                    peer.output.writeInt(PROTOCOL_VERSION)
                    peer.output.writeUTF(displayName)
                    peer.output.writeBoolean(opusCodec.isAvailable)
                    peer.output.writeUTF(meshTransport.nodeId())
                    peer.output.flush()
                }
                val sessionCrypto = authenticateClient(peer, clientCrypto)
                socket.soTimeout = 0
                peer.crypto = sessionCrypto
                roomCrypto = sessionCrypto
                readPeer(peer, false)
            } catch (e: Exception) {
                ready.set(false)
                running.set(false)
                client?.let { failedPeer ->
                    try { failedPeer.socket.close() } catch (_: Exception) {}
                    if (client === failedPeer) client = null
                }
                statusListener("Connection failed: ${e.localizedMessage}")
            }
        }
    }

    fun startTalking() {
        if (privateCallActive || !ready.get() || !running.get() || !talking.compareAndSet(false, true)) return
        executor.execute {
            var input: AudioRecord? = null
            try {
                if (!requestFloor()) {
                    talking.set(false)
                    statusListener("Channel busy · wait for the speaker to finish")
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
                    if (!readPcmFrame(input, buffer) { running.get() && talking.get() }) break
                    sendAudio(samplesToBytes(buffer))
                }
            } catch (e: Exception) {
                if (running.get()) statusListener("Microphone error: ${e.localizedMessage}")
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

    /** Full-duplex private voice: microphone capture continues until the call ends. */
    private fun startPrivateAudio() {
        if (hosting && privateCaller != "Host") return
        if (!privateAudioRunning.compareAndSet(false, true)) return
        executor.execute {
            var input: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                if (min <= 0) throw IllegalStateException("Private-call microphone format unavailable")
                input = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min, MAX_FRAME_BYTES * 4)
                )
                if (input.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("Private-call microphone could not start")
                }
                privateRecorder = input
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(input.audioSessionId)?.apply { enabled = true }
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(input.audioSessionId)?.apply { enabled = true }
                }
                input.startRecording()
                val buffer = ShortArray(FRAME_SAMPLES)
                while (running.get() && privateAudioRunning.get() && privateCallActive) {
                    if (!readPcmFrame(input, buffer) { running.get() && privateAudioRunning.get() && privateCallActive }) break
                    sendAudio(samplesToBytes(buffer))
                }
            } catch (e: Exception) {
                if (running.get() && privateCallActive) statusListener("Private call audio: ${e.localizedMessage}")
            } finally {
                privateAudioRunning.set(false)
                try { input?.stop() } catch (_: Exception) {}
                try { input?.release() } catch (_: Exception) {}
                if (privateRecorder === input) privateRecorder = null
                try { echoCanceler?.release() } catch (_: Exception) {}
                try { noiseSuppressor?.release() } catch (_: Exception) {}
                echoCanceler = null
                noiseSuppressor = null
            }
        }
    }

    private fun stopPrivateAudio() {
        privateAudioRunning.set(false)
        try { privateRecorder?.stop() } catch (_: Exception) {}
        try { privateRecorder?.release() } catch (_: Exception) {}
        privateRecorder = null
        try { echoCanceler?.release() } catch (_: Exception) {}
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        echoCanceler = null
        noiseSuppressor = null
    }

    private fun requestFloor(): Boolean {
        if (privateCallActive) return true
        if (hosting) {
            synchronized(floorLock) {
                if (currentSpeaker.isNotEmpty() && currentSpeaker != "Host") return false
                currentSpeaker = "Host"
                hostHasFloor = true
                meshFloorLeaseUntil = System.currentTimeMillis() + 8_000L
            }
            broadcastSpeaker()
            return true
        }
        if (meshAudioEnabled.get()) {
            clientHasFloor = false
            sendMeshControl(MESH_FLOOR_REQUEST) { it.writeUTF(displayName) }
        } else {
            val peer = client ?: return false
            clientHasFloor = false
            sendControl(peer, FLOOR_REQUEST)
        }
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
                    meshFloorLeaseUntil = 0L
                }
            }
            broadcastSpeaker()
        } else if (meshAudioEnabled.get()) {
            clientHasFloor = false
            sendMeshControl(MESH_FLOOR_RELEASE) { it.writeUTF(displayName) }
        } else {
            clientHasFloor = false
            client?.let { sendControl(it, FLOOR_RELEASE) }
        }
    }

    private fun readPcmFrame(input: AudioRecord, frame: ShortArray, keepReading: () -> Boolean): Boolean {
        var offset = 0
        while (offset < frame.size && keepReading()) {
            val count = input.read(frame, offset, frame.size - offset)
            if (count < 0) throw IllegalStateException("Microphone read failed ($count)")
            if (count > 0) offset += count
        }
        return offset == frame.size
    }

    private fun onMeshMessage(payload: ByteArray, originId: String) {
        try {
            val input = DataInputStream(ByteArrayInputStream(payload))
            when (input.readUnsignedByte()) {
                MESH_AUDIO -> {
                    val speaker = input.readUTF()
                    val size = input.readInt()
                    if (size != MAX_FRAME_BYTES || size > input.available()) return
                    val bytes = ByteArray(size)
                    input.readFully(bytes)
                    if (input.available() != 0 || speaker != currentSpeaker || !meshAudioEnabled.get()) return
                    if (hosting) meshFloorLeaseUntil = System.currentTimeMillis() + 8_000L
                    val samples = bytesToSamples(bytes)
                    playback?.offer(samples)
                    voiceListener(samples)
                }
                MESH_JOIN -> {
                    if (!hosting) return
                    if (meshMembers.size >= MAX_ROOM_MEMBERS - 1 && !meshMembers.containsKey(originId)) return
                    val requested = input.readUTF().take(24).ifBlank { "Guest" }
                    val tcpMember = peers.firstOrNull { it.joined && it.meshNodeId == originId }
                    val assigned = tcpMember?.name ?: run {
                        val used = meshMembers.filterKeys { it != originId }.values.toSet() +
                            peers.filter { it.joined }.map { it.name }.toSet() + "Host"
                        var candidate = requested
                        var suffix = 2
                        while (candidate in used) {
                            val ending = " ($suffix)"
                            candidate = requested.take(24 - ending.length) + ending
                            suffix++
                        }
                        candidate
                    }
                    val previous = meshMembers.put(originId, assigned)
                    meshMemberLastSeen[originId] = System.currentTimeMillis()
                    if (previous != assigned) broadcastMeshRoster()
                }
                MESH_FLOOR_REQUEST -> {
                    if (!hosting || !meshAudioEnabled.get()) return
                    input.readUTF()
                    val member = meshMembers[originId] ?: return
                    if (currentSpeaker.isNotEmpty() && meshFloorLeaseUntil <= System.currentTimeMillis()) currentSpeaker = ""
                    if (currentSpeaker.isEmpty()) {
                        currentSpeaker = member
                        meshFloorLeaseUntil = System.currentTimeMillis() + 8_000L
                        sendMeshControl(MESH_FLOOR_GRANTED) { it.writeUTF(originId); it.writeUTF(member) }
                        broadcastSpeaker()
                    }
                }
                MESH_FLOOR_GRANTED -> {
                    if (hosting) return
                    val targetId = input.readUTF()
                    val member = input.readUTF()
                    if (targetId == meshTransport.nodeId()) {
                        displayName = member
                        clientHasFloor = true
                        statusListener("You have the mesh floor · speak now")
                    }
                }
                MESH_FLOOR_RELEASE -> {
                    if (!hosting) return
                    input.readUTF()
                    val member = meshMembers[originId] ?: return
                    if (currentSpeaker == member) {
                        currentSpeaker = ""
                        meshFloorLeaseUntil = 0L
                        broadcastSpeaker()
                    }
                }
                MESH_SPEAKER -> {
                    if (hosting) return
                    currentSpeaker = input.readUTF()
                    roomListener(meshRoster, currentSpeaker)
                }
                MESH_ROSTER -> {
                    if (hosting) return
                    val count = input.readInt().coerceIn(1, MAX_ROOM_MEMBERS)
                    val names = ArrayList<String>(count)
                    repeat(count) {
                        val id = input.readUTF()
                        val name = input.readUTF()
                        names.add(name)
                        if (id == meshTransport.nodeId()) displayName = name
                    }
                    currentSpeaker = input.readUTF()
                    roomName = input.readUTF()
                    meshRoster = names
                    roomListener(names, currentSpeaker)
                }
            }
        } catch (_: Exception) {
            statusListener("Dropped invalid mesh voice packet")
        }
    }

    private fun sendMeshControl(type: Int, writePayload: (DataOutputStream) -> Unit = {}) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out -> out.writeByte(type); writePayload(out) }
        meshTransport.broadcast(bytes.toByteArray())
    }

    private fun sendMeshJoin() {
        if (running.get() && ready.get() && !hosting) sendMeshControl(MESH_JOIN) { it.writeUTF(displayName) }
    }

    private fun broadcastMeshRoster() {
        if (!hosting) return
        val entries = LinkedHashMap<String, String>()
        entries["host"] = "Host"
        meshMembers.forEach { (id, name) -> entries[id] = name }
        val names = entries.values.distinct().take(MAX_ROOM_MEMBERS)
        meshRoster = names
        sendMeshControl(MESH_ROSTER) {
            it.writeInt(entries.size.coerceAtMost(MAX_ROOM_MEMBERS))
            entries.entries.take(MAX_ROOM_MEMBERS).forEach { entry ->
                it.writeUTF(entry.key)
                it.writeUTF(entry.value)
            }
            it.writeUTF(currentSpeaker)
            it.writeUTF(roomName)
        }
        roomListener(names, currentSpeaker)
    }

    private fun sendAudio(bytes: ByteArray) {
        if (!privateCallActive && meshAudioEnabled.get()) {
            if (hosting && !hostHasFloor || !hosting && !clientHasFloor) return
            if (meshTransport.peerCount() == 0) {
                statusListener("Mesh audio has no connected relay peers")
                return
            }
            if (hosting && hostHasFloor) {
                meshFloorLeaseUntil = System.currentTimeMillis() + 8_000L
                playback?.offer(bytesToSamples(bytes))
                voiceListener(bytesToSamples(bytes))
            }
            val packet = ByteArrayOutputStream()
            DataOutputStream(packet).use { out ->
                out.writeByte(MESH_AUDIO)
                out.writeUTF(if (hosting) "Host" else displayName)
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            meshTransport.broadcast(packet.toByteArray())
            return
        }
        if (privateCallActive) {
            if (hosting) {
                if (privateCaller != "Host") return
                val target = peers.firstOrNull { it.joined && it.name == privateTarget } ?: return
                val samples = bytesToSamples(bytes)
                sendPrivateAudio(target, bytes, opusCodec.encode(samples))
                playback?.offer(samples)
            } else {
                val peer = client ?: return
                try {
                    val encoded = if (peer.useOpus) opusCodec.encode(bytesToSamples(bytes)) else null
                    writeAudioPacket(peer, bytes, encoded, private = true)
                } catch (_: Exception) { removePeer(peer) }
            }
            return
        }
        if (hosting) {
            if (!hostHasFloor) return
            val samples = bytesToSamples(bytes)
            playback?.offer(samples)
            voiceListener(samples)
            relayAudio(null, bytes, opusCodec.encode(samples))
        } else {
            val peer = client ?: return
            if (!clientHasFloor) return
            try {
                val encoded = if (peer.useOpus) opusCodec.encode(bytesToSamples(bytes)) else null
                writeAudioPacket(peer, bytes, encoded, private = false)
            } catch (_: Exception) {
                removePeer(peer)
            }
        }
    }

    private fun authenticateClient(peer: Peer, crypto: RoomCrypto): RoomCrypto {
        when (val type = peer.input.readInt()) {
            REJECT -> throw IllegalStateException(peer.input.readUTF())
            AUTH_CHALLENGE -> Unit
            else -> throw IllegalStateException("Unexpected pairing response: $type")
        }
        val challenge = ByteArray(32)
        peer.input.readFully(challenge)
        val proof = crypto.createProof(challenge)
        synchronized(peer.output) {
            peer.output.write(proof)
            peer.output.flush()
        }
        when (val result = peer.input.readInt()) {
            AUTH_OK -> Unit
            REJECT -> throw IllegalStateException(peer.input.readUTF())
            else -> throw IllegalStateException("Pairing failed ($result)")
        }
        return crypto.sessionFor(challenge)
    }

    private fun readPeer(peer: Peer, isHost: Boolean) {
        try {
            while (running.get() && !peer.socket.isClosed) {
                val wireType = peer.input.readInt()
                val packetInput: DataInputStream
                val type: Int
                if (wireType == ENCRYPTED_CONTROL) {
                    val size = peer.input.readInt()
                    if (size !in 32..(MAX_CONTROL_PACKET_BYTES + 28)) throw IllegalStateException("Invalid encrypted control packet")
                    val encrypted = ByteArray(size)
                    peer.input.readFully(encrypted)
                    val decoded = (if (isHost) peer.crypto else roomCrypto)?.decrypt(encrypted, ENCRYPTED_CONTROL)
                        ?: throw IllegalStateException("Control encryption is not initialized")
                    packetInput = DataInputStream(ByteArrayInputStream(decoded))
                    type = packetInput.readInt()
                } else {
                    when (wireType) {
                        PRIVATE_REQUEST, PRIVATE_INCOMING, PRIVATE_ACCEPT, PRIVATE_REJECT,
                        PRIVATE_STARTED, PRIVATE_END, FLOOR_REQUEST, FLOOR_GRANTED, FLOOR_RELEASE,
                        ROSTER, SPEAKER, ROOM_INFO ->
                            throw IllegalStateException("Unencrypted control packet rejected")
                    }
                    packetInput = peer.input
                    type = wireType
                }
                when (type) {
                    PRIVATE_REQUEST -> {
                        if (!isHost || !peer.joined) continue
                        val targetName = packetInput.readUTF().take(24)
                        val target = peers.firstOrNull { it.joined && it.name == targetName }
                        if (target == null || privateCaller.isNotEmpty() || privateCallActive) {
                            sendControl(peer, PRIVATE_REJECT)
                        } else {
                            privateCaller = peer.name
                            privateTarget = target.name
                            sendControlWithName(target, PRIVATE_INCOMING, peer.name)
                            privateCallListener("outgoing", target.name)
                        }
                    }
                    PRIVATE_INCOMING -> {
                        if (isHost) continue
                        pendingCaller = packetInput.readUTF().take(24)
                        privateCallListener("incoming", pendingCaller)
                    }
                    PRIVATE_ACCEPT -> {
                        if (!isHost || peer.name != privateTarget || privateCaller.isBlank()) continue
                        privateCallActive = true
                        if (privateCaller == "Host") startPrivateAudio()
                        val callerPeer = peers.firstOrNull { it.joined && it.name == privateCaller }
                        callerPeer?.let { sendControl(it, PRIVATE_STARTED) }
                        sendControl(peer, PRIVATE_STARTED)
                        privateCallListener("active", if (privateCaller == "Host") peer.name else privateTarget)
                    }
                    PRIVATE_REJECT -> {
                        if (!isHost) {
                            privateCallListener("rejected", "")
                        } else {
                            val callerPeer = peers.firstOrNull { it.joined && it.name == privateCaller }
                            callerPeer?.let { sendControl(it, PRIVATE_REJECT) }
                            if (privateCaller == "Host") privateCallListener("rejected", peer.name)
                            privateCaller = ""; privateTarget = ""; privateCallActive = false
                        }
                    }
                    PRIVATE_STARTED -> {
                        if (isHost) continue
                        privateCallActive = true
                        startPrivateAudio()
                        privateCallListener("active", pendingCaller)
                    }
                    PRIVATE_END -> {
                        if (isHost) {
                            val otherName = if (peer.name == privateCaller) privateTarget else privateCaller
                            peers.firstOrNull { it.joined && it.name == otherName }?.let { sendControl(it, PRIVATE_END) }
                            if (otherName == "Host") { stopPrivateAudio(); privateCallListener("ended", peer.name) }
                            privateCaller = ""; privateTarget = ""; privateCallActive = false
                        } else {
                            privateCallActive = false; pendingCaller = ""
                            stopPrivateAudio()
                            privateCallListener("ended", "")
                        }
                    }
                    PRIVATE_AUDIO, PRIVATE_AUDIO_OPUS -> {
                        val isOpus = type == PRIVATE_AUDIO_OPUS
                        val size = packetInput.readInt()
                        val validSize = if (isOpus) size in 29..(OpusAudioCodec.MAX_PACKET_BYTES + 28)
                            else size in 30..(MAX_FRAME_BYTES + 28)
                        if (!validSize) throw IllegalStateException("Invalid encrypted private audio frame")
                        val encryptedPayload = ByteArray(size)
                        packetInput.readFully(encryptedPayload)
                        val payload = (if (isHost) peer.crypto else roomCrypto)?.decrypt(encryptedPayload, type)
                            ?: throw IllegalStateException("Room encryption is not initialized")
                        val samples = if (isOpus) {
                            if (isHost) peer.opusDecoder?.decode(payload) else opusCodec.decode(payload)
                        } else bytesToSamples(payload)
                        if (samples == null) continue
                        if (isHost) {
                            if (!privateCallActive) continue
                            val otherName = if (peer.name == privateCaller) privateTarget else privateCaller
                            if (otherName == "Host") playback?.offer(samples)
                            else peers.firstOrNull { it.joined && it.name == otherName }?.let {
                                val pcm = samplesToBytes(samples)
                                val encoded = if (isOpus) payload else opusCodec.encode(samples)
                                sendPrivateAudio(it, pcm, encoded)
                            }
                        } else {
                            playback?.offer(samples)
                            voiceListener(samples)
                        }
                    }
                    JOIN -> {
                        if (!isHost || peer.joined) throw IllegalStateException("Unexpected join packet")
                        val protocolVersion = packetInput.readInt()
                        if (protocolVersion != PROTOCOL_VERSION) {
                            synchronized(peer.output) {
                                peer.output.writeInt(REJECT)
                                peer.output.writeUTF("App version mismatch · update both devices")
                                peer.output.flush()
                            }
                            throw IllegalStateException("App version mismatch · update both devices")
                        }
                        val requestedName = packetInput.readUTF().trim().take(24).ifBlank { "Guest" }
                        val clientSupportsOpus = packetInput.readBoolean()
                        val meshNodeId = packetInput.readUTF()
                        require(meshNodeId.matches(Regex("^[0-9a-f]{16}$"))) { "Invalid mesh node identity" }
                        if (meshMembers.size >= MAX_ROOM_MEMBERS - 1 && !meshMembers.containsKey(meshNodeId)) {
                            synchronized(peer.output) { peer.output.writeInt(REJECT); peer.output.writeUTF("Room is full"); peer.output.flush() }
                            throw IllegalStateException("Room is full")
                        }
                        peer.meshNodeId = meshNodeId
                        val hostCrypto = roomCrypto ?: throw IllegalStateException("Room key unavailable")
                        val challenge = hostCrypto.newChallenge()
                        synchronized(peer.output) {
                            peer.output.writeInt(AUTH_CHALLENGE)
                            peer.output.write(challenge)
                            peer.output.flush()
                        }
                        val proof = ByteArray(32)
                        packetInput.readFully(proof)
                        if (!hostCrypto.verifyProof(challenge, proof)) {
                            synchronized(peer.output) {
                                peer.output.writeInt(REJECT)
                                peer.output.writeUTF("Invalid invite code")
                                peer.output.flush()
                            }
                            throw IllegalStateException("Invalid invite code")
                        }
                        peer.crypto = hostCrypto.sessionFor(challenge)
                        peer.socket.soTimeout = 0
                        synchronized(peer.output) {
                            peer.output.writeInt(AUTH_OK)
                            peer.output.flush()
                        }
                        peer.useOpus = opusCodec.canEncode && clientSupportsOpus
                        peer.opusDecoder = if (peer.useOpus) OpusAudioCodec(encodeEnabled = false, decodeEnabled = true) else null
                        val usedNames = peers.filter { it.joined }.map { it.name }.toSet() +
                            meshMembers.filterKeys { it != meshNodeId }.values.toSet() + "Host"
                        var candidate = requestedName
                        var suffix = 2
                        while (candidate in usedNames) {
                            val ending = " ($suffix)"
                            candidate = requestedName.take(24 - ending.length) + ending
                            suffix++
                        }
                        peer.name = candidate
                        meshMembers[meshNodeId] = candidate
                        meshMemberLastSeen.remove(meshNodeId)
                        peer.joined = true
                        peers.add(peer)
                        synchronized(floorLock) {
                            sendRoomInfo(peer)
                            sendRoster(peer)
                            sendSpeaker(peer)
                        }
                        publishRoom()
                        statusListener("${peer.name} joined · ${peers.size + 1}/$MAX_ROOM_MEMBERS")
                    }
                    AUDIO, AUDIO_OPUS -> {
                        val isOpus = type == AUDIO_OPUS
                        val size = packetInput.readInt()
                        val validSize = if (isOpus) size in 29..(OpusAudioCodec.MAX_PACKET_BYTES + 28)
                            else size in 30..(MAX_FRAME_BYTES + 28)
                        if (!validSize) throw IllegalStateException("Invalid encrypted audio frame")
                        val encryptedPayload = ByteArray(size)
                        packetInput.readFully(encryptedPayload)
                        val payload = (if (isHost) peer.crypto else roomCrypto)?.decrypt(encryptedPayload, type)
                            ?: throw IllegalStateException("Room encryption is not initialized")
                        if (meshAudioEnabled.get()) continue
                        if (isHost) {
                            if (peer.floorGranted && currentSpeaker == peer.name) {
                                if (isOpus) {
                                    val samples = peer.opusDecoder?.decode(payload)
                                    if (samples != null) relayAudio(peer, samplesToBytes(samples), payload)
                                } else relayAudio(peer, payload)
                            }
                        } else {
                            val samples = if (isOpus) opusCodec.decode(payload) else bytesToSamples(payload)
                            if (samples != null) {
                                playback?.offer(samples)
                                voiceListener(samples)
                            }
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
                        statusListener("You have the floor · speak now")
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
                        val count = packetInput.readInt().coerceIn(1, MAX_ROOM_MEMBERS)
                        val names = (0 until count).map { packetInput.readUTF() }
                        val speaker = packetInput.readUTF()
                        currentSpeaker = speaker
                        roomListener(names, speaker)
                    }
                    SPEAKER -> {
                        if (isHost) continue
                        val speaker = packetInput.readUTF()
                        currentSpeaker = speaker
                        roomListener(emptyList(), speaker)
                    }
                    ROOM_INFO -> {
                        if (isHost) continue
                        roomName = packetInput.readUTF()
                        peer.useOpus = packetInput.readBoolean()
                        displayName = packetInput.readUTF()
                        ready.set(true)
                        statusListener("Joined $roomName")
                        if (meshAudioEnabled.get()) sendMeshJoin()
                    }
                    REJECT -> {
                        val reason = packetInput.readUTF()
                        throw IllegalStateException(reason)
                    }
                    else -> throw IllegalStateException("Unknown packet type $type")
                }
            }
        } catch (e: Exception) {
            if (running.get() && e.message != null && e.message != "Socket closed") {
                statusListener(e.localizedMessage ?: "Connection ended")
            }
            removePeer(peer)
        }
    }

    private fun writeEncryptedControl(
        peer: Peer,
        type: Int,
        writePayload: (DataOutputStream) -> Unit = {}
    ) {
        val plainBuffer = ByteArrayOutputStream()
        val packet = DataOutputStream(plainBuffer)
        packet.writeInt(type)
        writePayload(packet)
        packet.flush()
        val plain = plainBuffer.toByteArray()
        require(plain.size <= MAX_CONTROL_PACKET_BYTES)
        synchronized(peer.output) {
            val encrypted = (peer.crypto ?: throw IllegalStateException("Peer encryption is not initialized"))
                .encrypt(plain, ENCRYPTED_CONTROL)
            peer.output.writeInt(ENCRYPTED_CONTROL)
            peer.output.writeInt(encrypted.size)
            peer.output.write(encrypted)
            peer.output.flush()
        }
    }

    private fun sendControlWithName(peer: Peer, type: Int, name: String) {
        try { writeEncryptedControl(peer, type) { it.writeUTF(name) } }
        catch (_: Exception) { removePeer(peer) }
    }

    private fun sendPrivateAudio(peer: Peer, pcm: ByteArray, encoded: ByteArray? = null) {
        try { writeAudioPacket(peer, pcm, encoded, private = true) }
        catch (_: Exception) { removePeer(peer) }
    }

    private fun writeAudioPacket(peer: Peer, pcm: ByteArray, encoded: ByteArray?, private: Boolean) {
        val useOpus = peer.useOpus && encoded != null
        val plainPayload = if (useOpus) encoded!! else pcm
        val packetType = when {
            private && useOpus -> PRIVATE_AUDIO_OPUS
            private -> PRIVATE_AUDIO
            useOpus -> AUDIO_OPUS
            else -> AUDIO
        }
        synchronized(peer.output) {
            val payload = (peer.crypto ?: throw IllegalStateException("Peer encryption is not initialized"))
                .encrypt(plainPayload, packetType)
            peer.output.writeInt(packetType)
            peer.output.writeInt(payload.size)
            peer.output.write(payload)
            peer.output.flush()
        }
    }

    private fun bytesToSamples(bytes: ByteArray): ShortArray =
        ShortArray(bytes.size / 2) { i ->
            (((bytes[i * 2 + 1].toInt() shl 8) or (bytes[i * 2].toInt() and 0xff))).toShort()
        }

    private fun samplesToBytes(samples: ShortArray): ByteArray = ByteArray(samples.size * 2).also { bytes ->
        for (i in samples.indices) {
            bytes[i * 2] = (samples[i].toInt() and 0xff).toByte()
            bytes[i * 2 + 1] = (samples[i].toInt() shr 8).toByte()
        }
    }

    private fun relayAudio(sender: Peer?, pcm: ByteArray, encoded: ByteArray? = null) {
        val compressed = encoded ?: if (peers.any { it !== sender && it.joined && it.useOpus })
            opusCodec.encode(bytesToSamples(pcm)) else null
        peers.filter { it !== sender && it.joined }.forEach { target ->
            try { writeAudioPacket(target, pcm, compressed, private = false) }
            catch (_: Exception) { removePeer(target) }
        }
    }

    private fun sendControl(peer: Peer, type: Int) {
        try { writeEncryptedControl(peer, type) }
        catch (_: Exception) { removePeer(peer) }
    }

    private fun sendRoomInfo(peer: Peer) {
        try {
            writeEncryptedControl(peer, ROOM_INFO) {
                it.writeUTF(roomName)
                it.writeBoolean(peer.useOpus)
                it.writeUTF(peer.name)
            }
        } catch (_: Exception) { removePeer(peer) }
    }

    private fun sendRoster(peer: Peer) {
        val names = (listOf("Host") + peers.filter { it.joined }.map { it.name } + meshMembers.values).distinct()
        try {
            writeEncryptedControl(peer, ROSTER) {
                it.writeInt(names.size)
                names.forEach { name -> it.writeUTF(name) }
                it.writeUTF(currentSpeaker)
            }
        } catch (_: Exception) { removePeer(peer) }
    }

    private fun sendSpeaker(peer: Peer) {
        try { writeEncryptedControl(peer, SPEAKER) { it.writeUTF(currentSpeaker) } }
        catch (_: Exception) { removePeer(peer) }
    }

    private fun broadcastSpeaker() {
        peers.filter { it.joined }.forEach { sendSpeaker(it) }
        sendMeshControl(MESH_SPEAKER) { it.writeUTF(currentSpeaker) }
        publishRoom()
    }

    private fun publishRoom() {
        val names = (listOf("Host") + peers.filter { it.joined }.map { it.name } + meshMembers.values).distinct()
        meshRoster = names
        roomListener(names, currentSpeaker)
        peers.filter { it.joined }.forEach { sendRoster(it) }
        broadcastMeshRoster()
    }

    private fun removePeer(peer: Peer) {
        val removed = peers.remove(peer)
        if (client === peer) client = null
        if (removed) {
            synchronized(floorLock) {
                if (peer.floorGranted && currentSpeaker == peer.name) currentSpeaker = ""
                peer.floorGranted = false
            }
            if (hosting && peer.meshNodeId.isNotBlank() &&
                peers.none { it.joined && it.meshNodeId == peer.meshNodeId }) {
                meshMembers.remove(peer.meshNodeId)
                meshMemberLastSeen.remove(peer.meshNodeId)
            }
            if (hosting && (peer.name == privateCaller || peer.name == privateTarget)) {
                val otherName = if (peer.name == privateCaller) privateTarget else privateCaller
                peers.firstOrNull { it.joined && it.name == otherName }?.let { sendControl(it, PRIVATE_END) }
                privateCallActive = false
                privateCaller = ""
                privateTarget = ""
                pendingCaller = ""
                stopPrivateAudio()
                privateCallListener("ended", peer.name)
            }
        }
        try { peer.socket.close() } catch (_: Exception) {}
        if (removed && running.get()) {
            publishRoom()
            statusListener("${peer.name} left · ${peers.size + 1}/$MAX_ROOM_MEMBERS")
        } else if (running.get() && !hosting && client == null) {
            if (meshAudioEnabled.get() && meshTransport.peerCount() > 0) {
                meshOnly = true
                ready.set(true)
                clientHasFloor = false
                statusListener("Host link lost · continuing through mesh relay")
                roomListener(meshRoster, currentSpeaker)
            } else {
                ready.set(false)
                clientHasFloor = false
                privateCallActive = false
                privateCaller = ""
                privateTarget = ""
                pendingCaller = ""
                stopPrivateAudio()
                privateCallListener("ended", "")
                roomListener(emptyList(), "")
                if (lastHostIp.isNotBlank() && reconnecting.compareAndSet(false, true)) {
                    statusListener("Connection lost · trying to reconnect")
                    executor.execute { reconnectClient() }
                } else if (lastHostIp.isBlank()) {
                    running.set(false)
                    statusListener("Disconnected from host")
                }
            }
        }
    }

    /** Bounded reconnect while the original host remains reachable on the same local network. */
    private fun reconnectClient() {
        val delays = longArrayOf(700, 1400, 2800, 5000, 8000, 12000, 15000, 15000)
        try {
            for ((index, delay) in delays.withIndex()) {
                if (!running.get()) return
                Thread.sleep(delay)
                if (!running.get()) return
                statusListener("Reconnecting · attempt ${index + 1}/${delays.size}")
                var connected = false
                try {
                    val socket = Socket()
                    socket.tcpNoDelay = true
                    socket.connect(java.net.InetSocketAddress(lastHostIp, lastHostPort), 5000)
                    socket.soTimeout = 10_000
                    val peer = Peer(socket)
                    client = peer
                    synchronized(peer.output) {
                        peer.output.writeInt(JOIN)
                        peer.output.writeInt(PROTOCOL_VERSION)
                        peer.output.writeUTF(displayName)
                        peer.output.writeBoolean(opusCodec.isAvailable)
                        peer.output.writeUTF(meshTransport.nodeId())
                        peer.output.flush()
                    }
                    val sessionCrypto = authenticateClient(peer, pairingCrypto ?: throw IllegalStateException("Room key unavailable"))
                    socket.soTimeout = 0
                    peer.crypto = sessionCrypto
                    roomCrypto = sessionCrypto
                    connected = true
                    readPeer(peer, false)
                } catch (_: Exception) {
                    client?.let { failedPeer ->
                        try { failedPeer.socket.close() } catch (_: Exception) {}
                        if (client === failedPeer) client = null
                    }
                    ready.set(false)
                    if (running.get()) statusListener("Reconnect attempt ${index + 1} failed")
                }
                if (!running.get()) return
                if (connected && ready.get()) return
            }
            if (running.get() && client == null) {
                running.set(false)
                ready.set(false)
                statusListener("Could not reconnect · check the host and Wi-Fi, then join again")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            reconnecting.set(false)
        }
    }


    fun stop() {
        running.set(false)
        reconnecting.set(false)
        meshTransport.stop()
        meshAudioEnabled.set(false)
        meshOnly = false
        meshMembers.clear()
        meshMemberLastSeen.clear()
        meshRoster = emptyList()
        meshFloorLeaseUntil = 0L
        roomCrypto = null
        pairingCrypto = null
        inviteCode = ""
        ready.set(false)
        talking.set(false)
        stopPrivateAudio()
        try { server?.close() } catch (_: Exception) {}
        peers.forEach { try { it.socket.close() } catch (_: Exception) {} }
        try { client?.socket?.close() } catch (_: Exception) {}
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        playback?.close()
        playback = null
        recorder = null
        server = null
        client = null
        hosting = false
        currentSpeaker = ""
        hostHasFloor = false
        privateCallActive = false
        privateCaller = ""
        privateTarget = ""
        pendingCaller = ""
        clientHasFloor = false
        peers.clear()
        roomListener(emptyList(), "")
    }

    private class Peer(val socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        @Volatile var crypto: RoomCrypto? = null
        @Volatile var useOpus: Boolean = false
        @Volatile var opusDecoder: OpusAudioCodec? = null
        @Volatile var name: String = "Guest"
        @Volatile var meshNodeId: String = ""
        @Volatile var joined: Boolean = false
        @Volatile var floorGranted: Boolean = false
    }
}
