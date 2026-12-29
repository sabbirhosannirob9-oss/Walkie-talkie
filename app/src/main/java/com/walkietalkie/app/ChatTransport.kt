package com.walkietalkie.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Best-effort LAN-only group chat. The channel host relays bounded payloads;
 * no cloud service or remote endpoint is used.
 */
class ChatTransport(
    private val onMessage: (Message) -> Unit,
    private val onStatus: (String) -> Unit
) {
    data class Message(val sender: String, val kind: Int, val fileName: String, val payload: ByteArray, val receivedAt: Long = System.currentTimeMillis(), val replyToSender: String = "", val replyToText: String = "")

    companion object {
        const val PORT = 47894
        const val TEXT = 1
        const val IMAGE = 2
        const val VOICE = 3
        const val MAX_PAYLOAD = 4 * 1024 * 1024
    }

    private val executor = Executors.newCachedThreadPool()
    private val peers = CopyOnWriteArrayList<Socket>()
    private val peerLocks = java.util.concurrent.ConcurrentHashMap<Socket, Any>()
    private val peerNames = java.util.concurrent.ConcurrentHashMap<Socket, String>()
    private val allowedMembers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val running = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var displayName = "Guest"
    @Volatile private var hosting = false

    fun updateMembers(names: Collection<String>) {
        allowedMembers.clear()
        allowedMembers.addAll(names.map { it.trim() }.filter { it.isNotEmpty() })
        if (hosting && displayName.isNotBlank()) allowedMembers.add(displayName)
        peers.toList().forEach { peer ->
            val memberName = peerNames[peer]
            if (memberName == null || memberName !in allowedMembers) {
                peers.remove(peer)
                peerLocks.remove(peer)
                peerNames.remove(peer)
                try { peer.close() } catch (_: Exception) {}
            }
        }
    }

    fun startHost(name: String) {
        displayName = name.ifBlank { "Host" }
        if (!running.compareAndSet(false, true)) return
        hosting = true
        executor.execute {
            try {
                val ss = ServerSocket(PORT)
                server = ss
                onStatus("Local chat ready")
                while (running.get()) {
                    val socket = ss.accept()
                    socket.tcpNoDelay = true
                    socket.soTimeout = 5000
                    val requestedName = DataInputStream(socket.getInputStream()).readUTF().trim().take(80)
                    val accepted = requestedName.isNotBlank() && requestedName in allowedMembers
                    val handshake = DataOutputStream(socket.getOutputStream())
                    handshake.writeBoolean(accepted)
                    handshake.flush()
                    if (!accepted) { socket.close(); continue }
                    socket.soTimeout = 0
                    peers.add(socket)
                    peerLocks[socket] = Any()
                    peerNames[socket] = requestedName
                    executor.execute { readLoop(socket, true, requestedName) }
                }
            } catch (e: Exception) {
                if (running.get()) onStatus("Chat host error: ${e.localizedMessage}")
            }
        }
    }

    fun connect(host: String, name: String) {
        displayName = name.ifBlank { "Guest" }
        if (!running.compareAndSet(false, true)) return
        hosting = false
        executor.execute {
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(java.net.InetSocketAddress(host, PORT), 5000)
                socket.soTimeout = 5000
                val out = DataOutputStream(socket.getOutputStream())
                out.writeUTF(displayName)
                out.flush()
                if (!DataInputStream(socket.getInputStream()).readBoolean()) throw IllegalStateException("Join the voice channel before opening chat")
                socket.soTimeout = 0
                client = socket
                onStatus("Chat connected · channel member verified")
                readLoop(socket, false)
            } catch (e: Exception) {
                running.set(false)
                onStatus("Chat unavailable on this channel: ${e.localizedMessage}")
            }
        }
    }

    fun send(kind: Int, fileName: String, payload: ByteArray, replyTo: Message? = null): Boolean {
        if (!running.get() || payload.size > MAX_PAYLOAD || kind !in TEXT..VOICE) return false
        val message = Message(displayName, kind, fileName.take(120), payload, replyToSender = replyTo?.sender.orEmpty(), replyToText = replyTo?.let { previewText(it) }.orEmpty())
        if (hosting) {
            onMessage(message)
            broadcast(message, null)
        } else {
            val socket = client ?: return false
            return try {
                writeMessage(DataOutputStream(socket.getOutputStream()), message)
                onMessage(message)
                true
            } catch (_: Exception) { false }
        }
        return true
    }

    private fun previewText(message: Message): String = when (message.kind) { TEXT -> String(message.payload, Charsets.UTF_8).take(180); IMAGE -> "Photo"; VOICE -> "Voice note"; else -> "Message" }

    private fun readLoop(socket: Socket, fromPeer: Boolean, authenticatedName: String = "") {
        try {
            val input = DataInputStream(socket.getInputStream())
            while (running.get() && !socket.isClosed) {
                val kind = input.readInt()
                val sender = input.readUTF().take(80)
                val name = input.readUTF().take(120)
                val replySender = input.readUTF().take(80)
                val replyText = input.readUTF().take(180)
                val size = input.readInt()
                if (kind !in TEXT..VOICE || size !in 0..MAX_PAYLOAD) break
                val bytes = ByteArray(size)
                input.readFully(bytes)
                val safeSender = if (hosting) authenticatedName else sender
                val message = Message(safeSender, kind, name, bytes, replyToSender = replySender, replyToText = replyText)
                if (hosting) {
                    if (safeSender !in allowedMembers) break
                    onMessage(message)
                    broadcast(message, socket)
                } else onMessage(message)
            }
        } catch (_: Exception) {
            // A disconnected peer simply leaves the local chat.
        } finally {
            peers.remove(socket)
            peerLocks.remove(socket)
            peerNames.remove(socket)
            try { socket.close() } catch (_: Exception) {}
            if (!hosting && client === socket) {
                client = null
                running.set(false)
                onStatus("Chat connection closed")
            }
        }
    }

    private fun broadcast(message: Message, except: Socket?) {
        peers.forEach { peer ->
            if (peer === except) return@forEach
            try { writeMessage(peer, message) }
            catch (_: Exception) { peers.remove(peer); peerLocks.remove(peer); peerNames.remove(peer); try { peer.close() } catch (_: Exception) {} }
        }
    }

    private fun writeMessage(socket: Socket, message: Message) {
        val out = DataOutputStream(socket.getOutputStream())
        val lock = if (hosting) peerLocks[socket] ?: socket else socket
        synchronized(lock) {
            out.writeInt(message.kind)
            out.writeUTF(message.sender)
            out.writeUTF(message.fileName)
            out.writeUTF(message.replyToSender.take(80))
            out.writeUTF(message.replyToText.take(180))
            out.writeInt(message.payload.size)
            out.write(message.payload)
            out.flush()
        }
    }

    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        try { client?.close() } catch (_: Exception) {}
        peers.forEach { try { it.close() } catch (_: Exception) {} }
        peers.clear()
        peerLocks.clear()
        peerNames.clear()
        allowedMembers.clear()
        server = null
        client = null
    }
}
