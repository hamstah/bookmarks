package dev.hamstah.bookmarks

import okio.BufferedSource
import okio.buffer
import okio.sink
import okio.source
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.HttpVersion
import org.apache.hc.core5.http.message.BasicClassicHttpResponse
import java.io.IOException
import java.net.Socket
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal fun connectionText(count: Int): String = if (count == 1) "1 connection" else "$count connections"

/** Same-origin invalidations only. Bookmarks and credentials never travel in a frame. */
internal object WebEvents {
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    // A canonical, padded Base64 encoding of exactly sixteen bytes (RFC 6455 §4.2).
    private val nonce = Regex("[A-Za-z0-9+/]{21}[AQgw]==")
    private val peers = CopyOnWriteArrayList<Peer>()
    private var connectionObserver: ((Int) -> Unit)? = null
    private val status = byteArrayOf(0x81.toByte(), 6) + "status".toByteArray()
    private val libraryChanged = byteArrayOf(0x81.toByte(), 7) + "library".toByteArray()
    private val ping = byteArrayOf(0x89.toByte(), 0)
    private val pingInterval = TimeUnit.SECONDS.toNanos(30)
    private val disconnected = ByteArray(0)
    private fun closeFrame(code: Int) = byteArrayOf(0x88.toByte(), 2, (code shr 8).toByte(), code.toByte())
    private val expired = closeFrame(1008)
    private val protocolError = closeFrame(1002)

    // Serialize the initial snapshot and subsequent updates so the service posts them in order.
    @Synchronized fun observeConnections(listener: ((Int) -> Unit)?) {
        connectionObserver = listener
        notifyConnections()
    }

    private fun notifyConnections() {
        connectionObserver?.invoke(peers.count { it.connected })
    }

    @Synchronized private fun connected(peer: Peer) {
        if (peer !in peers) return // Logout raced the upgrade.
        peer.connected = true
        notifyConnections()
    }

    @Synchronized private fun remove(peer: Peer) {
        if (peers.remove(peer) && peer.connected) notifyConnections()
    }

    fun publish(library: Boolean) {
        if (peers.isEmpty()) return
        for (peer in peers) peer.offer(if (library) libraryChanged else status)
    }

    fun revoke(access: WebAccess, token: String) {
        for (peer in peers) if (peer.access === access && peer.token == token) {
            remove(peer)
            peer.finish(expired)
        }
    }

    fun upgrade(request: ClassicHttpRequest): BasicClassicHttpResponse? {
        if (request.version != HttpVersion.HTTP_1_1 || (request.entity?.contentLength ?: 0L) != 0L ||
            !request.getHeader("Upgrade")?.value.equals("websocket", ignoreCase = true) ||
            request.getHeader("Connection")?.value?.split(',')?.any { it.trim().equals("upgrade", true) } != true ||
            request.getHeader("Sec-WebSocket-Version")?.value != "13") return null
        val key = request.getHeader("Sec-WebSocket-Key")?.value ?: return null
        if (!nonce.matches(key)) return null
        val digest = MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray())
        return BasicClassicHttpResponse(101).apply {
            setHeader("Upgrade", "websocket")
            setHeader("Connection", "Upgrade")
            setHeader("Sec-WebSocket-Accept", Base64.getEncoder().encodeToString(digest))
        }
    }

    fun serve(socket: Socket, transport: WebDeadline, access: WebAccess, token: String, handshake: () -> Unit) {
        // Subscribe before flushing 101 so no change can fall between onopen's fetch and subscription.
        val peer = Peer(access, token)
        peers.add(peer)
        try {
            handshake()
            val deadline = access.expiresAt(token)
            if (deadline != null) connected(peer)
            peer.run(socket, transport, deadline ?: access.now())
        } finally {
            remove(peer)
        }
    }

    // One writer per admitted socket. Never hold the mailbox lock during network I/O or authentication.
    private class Peer(val access: WebAccess, val token: String) {
        var connected = false // Guarded by WebEvents; subscribed peers may still be handshaking.
        private val mailbox = Object()
        private var change: ByteArray? = null
        private var pong: ByteArray? = null
        private var closing: ByteArray? = null
        private var pingAt = access.now() + pingInterval

        fun offer(frame: ByteArray) = synchronized(mailbox) {
            // A library refresh includes status. RFC 6455 also permits replying to just the latest ping.
            if (frame[0] == 0x8a.toByte()) pong = frame
            else if (change !== libraryChanged) change = frame
            mailbox.notify()
        }

        fun finish(frame: ByteArray) = synchronized(mailbox) {
            if (closing == null) closing = frame
            mailbox.notify()
        }

        private fun next(deadline: Long): ByteArray {
            synchronized(mailbox) {
                while (true) {
                    closing?.let { return it }
                    val now = access.now()
                    if (deadline - now <= 0) return expired
                    if (pingAt - now <= 0) {
                        pingAt = now + pingInterval
                        return ping
                    }
                    change?.let { change = null; return it }
                    pong?.let { pong = null; return it }
                    TimeUnit.NANOSECONDS.timedWait(mailbox, minOf(deadline - now, pingAt - now))
                }
            }
        }

        fun run(socket: Socket, transport: WebDeadline, deadline: Long) {
            socket.soTimeout = 75_000 // Allow a missed heartbeat, but reclaim a silent peer.
            // Socket.sink/source install their own watchdogs that close the TLS socket.
            val output = transport.sink(socket.getOutputStream().sink()).buffer()
            thread(name = "bookmarks-wss-reader", isDaemon = true) {
                val reply = try { controls(transport.reader().source(socket.getInputStream().source()).buffer()) }
                catch (_: IOException) { disconnected }
                finish(reply)
            }
            while (true) {
                val frame = next(deadline)
                if (frame === disconnected) return
                output.write(frame).flush()
                if (frame[0] == 0x88.toByte()) return
            }
        }

        // The client has no application messages. Never buffer a data frame or an extended length.
        private fun controls(input: BufferedSource): ByteArray {
            while (true) {
                val opcode = input.readByte().toInt() and 255
                input.timeout().deadline(12, TimeUnit.SECONDS)
                val size = (input.readByte().toInt() and 255) - 128 // All client frames must be masked.
                if (size < 0) return protocolError
                if (opcode == 0x81 || opcode == 0x82) return closeFrame(1003)
                if (opcode !in 0x88..0x8a || size > 125) return protocolError
                if (opcode == 0x8a) {
                    input.skip(4L + size)
                } else {
                    val mask = input.readInt()
                    val reply = ByteArray(2 + size)
                    reply[1] = size.toByte()
                    for (i in 0 until size) {
                        val key = mask ushr (24 - 8 * (i % 4))
                        reply[i + 2] = (input.readByte().toInt() xor key).toByte()
                    }
                    if (opcode == 0x88) return closeReply(reply)
                    reply[0] = 0x8a.toByte()
                    offer(reply)
                }
                input.timeout().clearDeadline()
            }
        }

        private fun closeReply(frame: ByteArray): ByteArray {
            if (frame.size == 3) return protocolError
            if (frame.size >= 4) {
                val code = (frame[2].toInt() and 255) * 256 + (frame[3].toInt() and 255)
                if (code !in 1000..1003 && code !in 1007..1014 && code !in 3000..4999) return protocolError
                try { frame.decodeToString(4, throwOnInvalidSequence = true) }
                catch (_: CharacterCodingException) { return closeFrame(1007) }
            }
            frame[0] = 0x88.toByte()
            return frame
        }
    }
}
