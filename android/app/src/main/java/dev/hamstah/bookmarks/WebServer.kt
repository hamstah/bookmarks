package dev.hamstah.bookmarks

import android.content.Context
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import okio.AsyncTimeout
import org.apache.hc.core5.http.ClassicHttpRequest
import org.apache.hc.core5.http.ContentType
import org.apache.hc.core5.http.HttpException
import org.apache.hc.core5.http.config.Http1Config
import org.apache.hc.core5.http.impl.io.DefaultBHttpServerConnectionFactory
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.http.io.entity.FileEntity
import org.apache.hc.core5.http.message.BasicClassicHttpResponse
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

internal const val WEB_PORT = 8443
private const val COOKIE = "__Host-bookmarks"
private const val COOKIE_OPTIONS = "; Secure; HttpOnly; SameSite=Strict; Path=/"
private const val EVENT_CLIENTS = 8
private fun csp(host: String?) = "default-src 'none'; script-src 'self'; style-src 'self'; font-src 'self'; " +
    "img-src 'self'; connect-src 'self'${if (host != null) " wss://$host" else ""}; " +
    "frame-src ${linkRules.frameSource}; frame-ancestors 'none'; base-uri 'none'; form-action 'none'"
private val resources = mapOf(
    "/" to ("index.html" to ContentType.TEXT_HTML),
    "/app.css" to ("app.css" to ContentType.create("text/css")),
    "/app.js" to ("app.js" to ContentType.create("text/javascript")),
    "/sans.ttf" to ("sans.ttf" to ContentType.create("font/ttf")),
    "/bold.ttf" to ("bold.ttf" to ContentType.create("font/ttf")),
    "/mono.ttf" to ("mono.ttf" to ContentType.create("font/ttf")),
    "/favicon.svg" to ("favicon.svg" to ContentType.create("image/svg+xml")),
)
private val webImage = Regex("/media/([a-f0-9]{64})(/original)?")
private val extensionOrigin = Regex("chrome-extension://[a-p]{32}")
private val clipOperations = setOf("pair", "check", "save", "begin", "image", "rendered")
private val connections = DefaultBHttpServerConnectionFactory("https", Http1Config.custom()
    .setMaxHeaderCount(64).setMaxLineLength(8192).setMaxEmptyLineCount(2).build(), null)

// Android's JSONObject(String) is recursive and accepts non-JSON syntax. Limit the
// shape as well as the bytes, and never materialize a second copy of an import.
internal fun JsonReader.payload(): JSONObject {
    strictness = Strictness.STRICT
    var remaining = 100_000
    fun value(depth: Int): Any {
        require(depth <= 8 && --remaining >= 0) { "Request is too complex." }
        return when (peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                beginObject()
                while (hasNext()) {
                    val key = nextName()
                    require(!has(key)) { "Duplicate field." }
                    put(key, value(depth + 1))
                }
                endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                beginArray()
                while (hasNext()) put(value(depth + 1))
                endArray()
            }
            JsonToken.STRING -> nextString()
            JsonToken.NUMBER -> nextString().toLong()
            JsonToken.BOOLEAN -> nextBoolean()
            JsonToken.NULL -> { nextNull(); JSONObject.NULL }
            else -> throw JSONException("Invalid request")
        }
    }
    val obj = value(0)
    require(obj is JSONObject && peek() == JsonToken.END_DOCUMENT) { "Expected a JSON object." }
    return obj
}

private fun Socket.disconnect() {
    try { close() } catch (_: IOException) { /* The Wi-Fi link may already be gone. */ }
}

// Never run TLS close_notify on Okio's shared watchdog: it can block behind a stalled writer.
internal class WebDeadline(private val raw: Socket, timeoutMs: Long = 0) : AsyncTimeout() {
    val source = raw.inetAddress
    init { timeout(timeoutMs, TimeUnit.MILLISECONDS) }

    override fun timedOut() = raw.disconnect()

    fun reader() = WebDeadline(raw)

    fun finish() {
        if (exit()) throw SocketTimeoutException()
    }

    fun restart() {
        finish()
        enter()
    }
}

internal class WebServer(
    private val phase: WifiConsent.Phase, hostname: String, private val access: WebAccess, identity: WebIdentity,
    private val api: WebApi, private val media: File,
    private val clipper: ChromePairing, private val port: Int = WEB_PORT, private val ioTimeoutMs: Long = 12_000,
    private val cache: DisplayImages = displays,
) : AutoCloseable {
    constructor(context: Context, phase: WifiConsent.Phase, hostname: String, verifier: String, clipper: ChromePairing) : this(
        phase, hostname, WebAccess(verifier), webIdentity(), WebApi(context), mediaDir(context), clipper)

    val fingerprint = identity.fingerprint
    fun reserveLogin() = access.reserveLogin()
    val boundPort get() = listener.localPort
    private val address = checkNotNull(phase.link).address
    private val hosts by lazy { setOf("$hostname.local:$boundPort", "${address.hostAddress}:$boundPort") }
    private val tls = identity.sockets
    private val listener = ServerSocket()
    private val active get() = phase.active && !listener.isClosed
    // Upgrades are long-lived. Even with every event slot occupied, leave eight workers for HTTPS.
    private val eventSlots = Semaphore(EVENT_CLIENTS)
    private val workers = ThreadPoolExecutor(0, 8 + EVENT_CLIENTS, 20, TimeUnit.SECONDS, SynchronousQueue())
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val importing = Semaphore(2)
    private val capturing = Semaphore(1)
    private var uploads: CaptureUploads? = null

    fun start(onFailure: () -> Unit = {}) {
        check(phase.active)
        listener.reuseAddress = true
        listener.bind(InetSocketAddress(address, port), 12)
        thread(name = "bookmarks-https", isDaemon = true) {
            while (!listener.isClosed) {
                val socket = try { listener.accept() } catch (_: IOException) {
                    if (!listener.isClosed) onFailure()
                    break
                }
                val peer = socket.inetAddress
                if (!peer.isSiteLocalAddress && !(address.isLoopbackAddress && peer.isLoopbackAddress)) {
                    socket.disconnect()
                    continue
                }
                sockets.add(socket)
                try {
                    workers.execute {
                        try { socket.use { serve(it) } }
                        catch (_: IOException) { /* Handshake failure, client disconnect or read timeout. */ }
                        catch (_: HttpException) { /* Malformed HTTP: close without reusing the connection. */ }
                        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                        finally { sockets.remove(socket) }
                    }
                } catch (_: RejectedExecutionException) {
                    sockets.remove(socket)
                    socket.disconnect()
                }
            }
        }
    }

    override fun close() {
        clipper.cancel()
        if (capturing.tryAcquire()) {
            try { uploads?.discard() } finally { capturing.release() }
        }
        try { listener.close() } finally {
            workers.shutdownNow()
            for (socket in sockets) socket.disconnect()
        }
    }

    // Media responses renew the writer deadline only after a full block is sent.
    private fun serve(raw: Socket) {
        val deadline = WebDeadline(raw, ioTimeoutMs)
        deadline.enter()
        try {
            val socket = tls.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
            socket.use {
                socket.useClientMode = false
                socket.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
                socket.soTimeout = 12_000
                socket.startHandshake()
                deadline.restart()
                exchange(socket, deadline)
            }
        } finally {
            deadline.exit()
        }
    }

    private fun exchange(socket: SSLSocket, deadline: WebDeadline) {
        connections.createConnection(socket).use { connection ->
            val request = connection.receiveRequestHeader() ?: return
            if (request.containsHeader("Transfer-Encoding")) return
            connection.receiveRequestEntity(request)
            val host = request.getHeader("Host")?.value?.lowercase()?.takeIf { it in hosts }
            val token = request.getHeader("Cookie")?.value.orEmpty().split(';').firstNotNullOfOrNull {
                it.trim().takeIf { cookie -> cookie.startsWith("$COOKIE=") }?.substringAfter('=')
            }.orEmpty()
            var response = try {
                if (host == null) failure(403, "Unknown host.") else route(request, host, token, deadline)
            }
            catch (_: WebAccess.Throttled) { failure(429, "Too many attempts. Try again in a minute.") }
            catch (_: JSONException) { failure(400, "Invalid request.") }
            catch (_: MalformedJsonException) { failure(400, "Invalid request.") }
            catch (_: NumberFormatException) { failure(400, "Expected a whole number.") }
            catch (_: ExecutionException) { failure(503, "Background work is unavailable.") }
            catch (e: IllegalArgumentException) { failure(400, e.message ?: "Invalid input.") }
            catch (e: IllegalStateException) { failure(409, e.message ?: "Reload and try again.") }
            catch (_: IOException) { failure(503, "Could not read or save data.") }
            deadline.restart()
            if (response.code == 101) {
                response.use { upgrade ->
                    if (eventSlots.tryAcquire()) {
                        try {
                            WebEvents.serve(socket, deadline, access, token) {
                                connection.sendResponseHeader(upgrade)
                                connection.flush()
                                deadline.finish() // WebEvents owns all subsequent deadlines.
                            }
                        } finally {
                            eventSlots.release()
                        }
                        return
                    }
                }
                response = failure(503, "Too many live connections.")
            }
            response.use {
                it.setHeader("Content-Length", it.entity.contentLength)
                it.setHeader("Content-Type", it.entity.contentType)
                it.setHeader("Connection", "close")
                it.setHeader("Cache-Control", "no-store")
                it.setHeader("X-Content-Type-Options", "nosniff")
                it.setHeader("Content-Security-Policy", csp(host))
                it.setHeader("Referrer-Policy", "no-referrer")
                it.setHeader("Cross-Origin-Resource-Policy", "same-origin")
                connection.sendResponseHeader(it)
                connection.sendResponseEntity(it)
                connection.flush()
            }
        }
    }

    private fun route(request: ClassicHttpRequest, host: String, token: String, deadline: WebDeadline): BasicClassicHttpResponse {
        if (!active) return failure(403, "Wi-Fi sharing has paused.")
        val path = request.path
        if (request.method == "GET") {
            deadline.finish()
            if (path == "/events") {
                if (request.getHeader("Origin")?.value != "https://$host") return failure(403, "Use the local Bookmarks page.")
                if (!access.accepts(token)) return failure(401, "Sign in.")
                return WebEvents.upgrade(request) ?: failure(400, "Invalid WebSocket handshake.").apply {
                    setHeader("Sec-WebSocket-Version", "13")
                }
            }
            resources[path]?.let { (name, type) ->
                val bytes = Runtime.current.open("web/$name").use { it.readBytes() }
                return BasicClassicHttpResponse(200).apply { entity = ByteArrayEntity(bytes, type) }
            }
            val match = webImage.matchEntire(path) ?: return failure(404, "Not found.")
            if (!access.accepts(token)) return failure(401, "Sign in.")
            val hash = match.groupValues[1]
            val original = notePreview(media, hash)
            if (!original.isFile) return failure(404, "Image not found.")
            val file = if (match.groups[2] == null) cache.resolve(media, original) else original
            val type = file.imageType()
            return BasicClassicHttpResponse(200).apply {
                if (type.needsJpeg()) setHeader("Content-Disposition", "attachment; filename=\"$hash.${type.substringAfter('/')}\"")
                entity = object : FileEntity(file, ContentType.create(type)) {
                    override fun writeTo(out: OutputStream) {
                        file.inputStream().use { input ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                deadline.restart()
                            }
                        }
                    }
                }
            }
        }
        val clip = path.startsWith("/clip/")
        if (request.method != "POST" || (!clip && !path.startsWith("/api/"))) return failure(405, "Method not allowed.")
        val origin = request.getHeader("Origin")?.value.orEmpty()
        val op = path.removePrefix(if (clip) "/clip/" else "/api/")
        val binary = if (clip) op == "image" else op == "noteImage"
        val expected = if (binary) "application/octet-stream" else "application/json"
        if (request.getHeader("X-Bookmarks")?.value != "1" ||
            request.getHeader("Content-Type")?.value?.substringBefore(';')?.trim() != expected) {
            return failure(403, "Invalid request headers.")
        }
        // Never allow an extension bearer to authorize general Web UI operations,
        // or a signed-in browser cookie to stand in for the phone's pairing code.
        val bearer = if (clip) {
            if (op !in clipOperations || !extensionOrigin.matches(origin)) return failure(403, "Not a clipper request.")
            request.getHeader("Authorization")?.value?.takeIf { it.startsWith("Bearer ") }?.drop(7).orEmpty()
        } else {
            if (origin != "https://$host") return failure(403, "Use the local Bookmarks page.")
            ""
        }
        fun authorized() = if (clip) op == "pair" || clipper.accepts(host, origin, bearer)
            else op == "login" || access.accepts(token)
        fun unauthorized() = failure(401, if (clip) "Pair Chrome again." else "Sign in.")
        if (!authorized()) return unauthorized()
        if (op == "logout") {
            access.logout(token)
            return json(true).apply { setHeader("Set-Cookie", "$COOKIE=; Max-Age=0$COOKIE_OPTIONS") }
        }
        val limit = when (op) {
            "login", "pair", "check" -> 1024
            "preview" -> 20 * 1024 * 1024
            "image", "noteImage" -> if (binary) IMAGE_LIMIT.toInt() else return failure(403, "Invalid upload.")
            else -> 2 * 1024 * 1024
        }
        val body = request.entity ?: return failure(400, "Missing body.")
        if (body.contentLength !in 1L..limit.toLong()) return failure(413, "Request too large.")
        if (op == "preview" && !importing.tryAcquire()) return failure(409, "An import is already loading.")
        val capture = binary || op == "rendered" || op == "begin"
        if (capture && !capturing.tryAcquire()) return failure(409, "Another capture is in progress. Try again.")
        var finishing = false
        try {
            val key = request.getHeader("X-Capture")?.value
            val batch = if (clip && (op == "image" || op == "rendered" && key != null)) {
                uploads?.takeIf { it.accepts(bearer, key) } ?: return failure(409, "Start a new capture.")
            } else null
            finishing = batch != null && op == "rendered"
            if (binary) {
                deadline.finish()
                deadline.timeout(10, TimeUnit.MINUTES)
                deadline.enter()
                val hash = if (clip) batch!!.add(body.content) else {
                    api.reclaimPictures()
                    stageNoteImage(media, body.content, cache).name
                }
                deadline.finish()
                if (!authorized()) return unauthorized()
                if (!active) return failure(403, "Wi-Fi sharing has paused.")
                return json(hash)
            }
            val input = JsonReader(java.io.InputStreamReader(body.content, Charsets.UTF_8.newDecoder())).payload()
            deadline.finish()
            if (!authorized()) return unauthorized()
            if (!active) return failure(403, "Wi-Fi sharing has paused.")
            if (clip && op == "pair") {
                val paired = clipper.exchange(host, origin, input.opt("code") as? String ?: "")
                    ?: return failure(401, "Invalid or expired pairing code.")
                return json(JSONObject().put("token", paired))
            }
            if (clip && op == "check") return json(true)
            if (clip && op == "begin") {
                val page = input.text("url", 8192)
                uploads?.discard()
                api.reclaimPictures()
                val next = CaptureUploads(media, page, bearer, cache)
                uploads = next
                return json(next.id)
            }
            if (op == "login") {
                val session = access.login(deadline.source, input.opt("password") as? String ?: "", input.optString("code"))
                    ?: return failure(401, "Incorrect password.")
                access.logout(token)
                return json(true).apply { setHeader("Set-Cookie", "$COOKIE=$session$COOKIE_OPTIONS") }
            }
            val result = api.call(op, input, token, extension = clip, uploads = batch)
            if (op == "status") (result as JSONObject).put("authorization", access.authorization)
            return json(result)
        } finally {
            if (op == "preview") importing.release()
            if (capture) {
                if (finishing || !active) {
                    uploads?.discard()
                    uploads = null
                }
                capturing.release()
            }
        }
    }

    private fun failure(code: Int, message: String) = json(JSONObject().put("error", message), code)

    private fun json(value: Any, status: Int = 200) = BasicClassicHttpResponse(status).apply {
        val text = if (value is String) JSONObject.quote(value) else value.toString()
        entity = ByteArrayEntity(text.toByteArray(), ContentType.APPLICATION_JSON)
    }
}
