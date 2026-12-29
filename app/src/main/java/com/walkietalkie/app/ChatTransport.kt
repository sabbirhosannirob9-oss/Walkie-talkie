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
    data class Message(val sender: String, val kind: Int, val fileName: String, val payload: ByteArray, val receivedAt: Long = System.currentTimeMillis())

    companion object {
        const val PORT = 47894
        const val TEXT = 1
        const val IMAGE = 2
        const val VOICE = 3
        const val MAX_PAYLOAD = 4 * 1024 * 1024
    }

    private val executor = Executors.newCachedThreadPool()
    private val peers = CopyOnWriteArrayList<Socket>()
    private val running = AtomicBoolean(false)
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var displayName = "Guest"
    @Volatile private var hosting = false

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
                    peers.add(socket)
                    executor.execute { readLoop(socket, true) }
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
                val socket = Socket(host, PORT)
                socket.tcpNoDelay = true
                client = socket
                onStatus("Chat connected")
                readLoop(socket, false)
            } catch (e: Exception) {
                running.set(false)
                onStatus("Chat unavailable on this channel: ${e.localizedMessage}")
            }
        }
    }

    fun send(kind: Int, fileName: String, payload: ByteArray): Boolean {
        if (!running.get() || payload.size > MAX_PAYLOAD || kind !in TEXT..VOICE) return false
        val message = Message(displayName, kind, fileName.take(120), payload)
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

    private fun readLoop(socket: Socket, fromPeer: Boolean) {
        try {
            val input = DataInputStream(socket.getInputStream())
            while (running.get() && !socket.isClosed) {
                val kind = input.readInt()
                val sender = input.readUTF().take(80)
                val name = input.readUTF().take(120)
                val size = input.readInt()
                if (kind !in TEXT..VOICE || size !in 0..MAX_PAYLOAD) break
                val bytes = ByteArray(size)
                input.readFully(bytes)
                val message = Message(sender, kind, name, bytes)
                if (hosting) {
                    onMessage(message)
                    broadcast(message, socket)
                } else onMessage(message)
            }
        } catch (_: Exception) {
            // A disconnected peer simply leaves the local chat.
        } finally {
            peers.remove(socket)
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
            try { writeMessage(DataOutputStream(peer.getOutputStream()), message) }
            catch (_: Exception) { peers.remove(peer); try { peer.close() } catch (_: Exception) {} }
        }
    }

    private fun writeMessage(out: DataOutputStream, message: Message) {
        synchronized(out) {
            out.writeInt(message.kind)
            out.writeUTF(message.sender)
            out.writeUTF(message.fileName)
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
        server = null
        client = null
    }
}
