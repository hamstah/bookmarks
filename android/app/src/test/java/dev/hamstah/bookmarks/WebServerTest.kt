package dev.hamstah.bookmarks

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.BufferedSink
import okio.BufferedSource
import okio.buffer
import okio.sink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory

class WebServerTest {
    @get:Rule val folder = TemporaryFolder()
    private val password = "a unique test password"
    private val address = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val other = InetAddress.getByName("127.0.0.2")
    private val link = WifiLink(1L, "wlan0", address, 24)
    private val consent = WifiConsent(link) {}

    @Test fun labelIsNotAnArbitraryUrlOrAddress() {
        assertEquals("my-phone", webHostname(" My-Phone.local "))
        for (invalid in listOf("-name", "name-", "book.mark", "https://server", "127.0.0.1", "", "x".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { webHostname(invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { webVerifier("short") }
        assertThrows(IllegalArgumentException::class.java) { webVerifier(" ".repeat(12)) }
    }

    @Test fun sessionsExpireAndCannotSurviveServerRestart() {
        var now = 0L
        val verifier = webVerifier(password)
        val access = WebAccess(verifier) { now }
        repeat(5) { assertNull(access.login(address, "")) }
        assertThrows(WebAccess.Throttled::class.java) { access.login(address, password) }
        assertNotNull(access.login(other, password))
        assertThrows(WebAccess.Throttled::class.java) { access.login(address, password) }
        now += TimeUnit.MINUTES.toNanos(1)
        val token = access.login(address, password)!!
        assertTrue(access.accepts(token))
        assertFalse(WebAccess(verifier) { now }.accepts(token))
        assertEquals(access.authorization, WebAccess(verifier) { now }.authorization)
        assertNotEquals(access.authorization, WebAccess(webVerifier(password)) { now }.authorization)
        now += TimeUnit.HOURS.toNanos(8)
        assertFalse(access.accepts(token))
    }

    @Test fun derivingPasswordsDoesNotBlockSessionsOrConsumeEveryWorker() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val access = WebAccess({ supplied ->
            if (supplied != password) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            supplied == password
        }) { 0L }
        val token = access.login(address, password)!!
        val workers = Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf(address, other).map { source ->
                workers.submit<String?> { access.login(source, "incorrect password") }
            }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertTrue(access.accepts(token))
                assertThrows(WebAccess.Throttled::class.java) {
                    access.login(InetAddress.getByName("127.0.0.3"), password)
                }
                assertNotNull(access.login(InetAddress.getByName("127.0.0.3"), password, access.reserveLogin()))
                access.logout(token)
                assertFalse(access.accepts(token))
            } finally {
                release.countDown()
            }
            for (attempt in attempts) assertNull(attempt.get(2, TimeUnit.SECONDS))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun phoneReservationAllowsOnePasswordCheckEvenWhenOtherClientsExhaustTheBudget() {
        var time = 0L
        val access = WebAccess({ it == password }) { time }
        repeat(20) { assertNull(access.login(InetAddress.getByName("192.168.1.${it + 1}"), "incorrect password")) }
        assertThrows(WebAccess.Throttled::class.java) { access.login(address, password) }
        val code = access.reserveLogin()
        assertThrows(WebAccess.Throttled::class.java) { access.login(other, password, "invalid") }
        val session = access.login(address, password, code)!!
        assertTrue(access.accepts(session))
        assertThrows(WebAccess.Throttled::class.java) { access.login(other, password, code) }
        val wrongPassword = access.reserveLogin()
        assertNull(access.login(address, "incorrect password", wrongPassword))
        assertThrows(WebAccess.Throttled::class.java) { access.login(address, password, wrongPassword) }
        val expired = access.reserveLogin()
        time += TimeUnit.MINUTES.toNanos(1)
        assertNotNull(access.login(address, password))
        time += TimeUnit.MINUTES.toNanos(4)
        assertThrows(WebAccess.Throttled::class.java) { access.login(address, password, expired) }
    }

    private var digest: String? = null
    @Volatile private var clock = 0L
    private fun pairing() = ChromePairing({ digest.orEmpty() }, { digest = it }, { clock })
    private val clipper = pairing()
    private val chrome = "chrome-extension://" + "a".repeat(32)

    @Test fun pairingHasALimitedWindowAndOnlyTheVerifierSurvivesRestart() {
        val host = "phone.local:8443"
        fun exchange(code: String) = clipper.exchange(host, chrome, code)
        assertNull(exchange(""))
        clipper.generate()
        val expired = clipper.code()
        assertTrue(expired.matches(Regex("[0-9]{8}")))
        clock += TimeUnit.MINUTES.toNanos(5)
        assertNull(exchange(expired))
        assertEquals("", clipper.code())
        clipper.generate()
        val locked = clipper.code()
        repeat(5) { assertNull(exchange(if (locked == "00000000") "11111111" else "00000000")) }
        assertNull(exchange(locked))
        clipper.generate()
        val token = exchange(clipper.code())!!
        assertNotEquals(token, digest)
        assertTrue(clipper.accepts(host, chrome, token))
        clipper.generate()
        val pending = clipper.code()
        clipper.cancel()
        assertFalse(clipper.accepts(host, chrome, token))
        assertNull(exchange(pending))
        val next = pairing()
        assertNull(next.exchange(host, chrome, pending))
        assertTrue(next.accepts(host, chrome, token))
        next.revoke()
        assertFalse(pairing().accepts(host, chrome, token))
    }

    private fun withSite(ioTimeoutMs: Long = 12_000, test: Site.() -> Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("web", cert.keyPair.private, password.toCharArray(), arrayOf(cert.certificate))
        }
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val tls = trust.sslSocketFactory()
        val client = OkHttpClient.Builder().sslSocketFactory(tls, trust.trustManager).build()
        Library(folder.newFile("library.sqlite"), folder.root).use { db ->
            val access = WebAccess(webVerifier(password)) { clock }
            WebServer(consent.phase!!, "phone", access, WebIdentity(store, "web", password.toCharArray()),
                WebApi(db) { clock }, folder.root, clipper, 0, ioTimeoutMs, jvmDisplays).use { server ->
                server.start()
                Site(server, db, client, tls).test()
            }
        }
    }

    private inner class Site(val server: WebServer, val db: Library, val client: OkHttpClient, val tls: SSLSocketFactory) {
        val authority = "127.0.0.1:${server.boundPort}"
        val origin = "https://$authority"
        val login = JSONObject().put("password", password).toString()
        var cookie = ""

        fun request(path: String, body: String? = null, from: String = origin, host: String? = null, bearer: String? = null,
                    batch: String? = null, binary: File? = null) =
            client.newCall(Request.Builder().url(origin + path).apply {
                if (host != null) header("Host", host)
                if (bearer != null) header("Authorization", "Bearer $bearer")
                if (cookie.isNotEmpty()) header("Cookie", cookie)
                if (batch != null) header("X-Capture", batch)
                if (body != null || binary != null) header("Origin", from).header("X-Bookmarks", "1")
                if (binary != null) post(binary.asRequestBody("application/octet-stream".toMediaType()))
                else if (body != null) post(body.toRequestBody("application/json".toMediaType()))
            }.build()).execute()

        fun signIn() {
            request("/api/login", login).use {
                assertEquals(200, it.code)
                val set = it.header("Set-Cookie")!!
                assertTrue(set.contains("Secure; HttpOnly; SameSite=Strict; Path=/"))
                cookie = set.substringBefore(';')
            }
        }

        // Raw TLS lets the tests check actual control frames and rejected upgrades, not just text callbacks.
        fun events(code: Int = 101, host: String = authority, from: String? = origin,
                   key: String = "dGhlIHNhbXBsZSBub25jZQ==", use: (BufferedSource, BufferedSink) -> Unit = { _, _ -> }) {
            tls.createSocket("127.0.0.1", server.boundPort).use { socket ->
                socket.soTimeout = 5_000
                val output = socket.sink().buffer()
                val input = socket.source().buffer()
                output.writeUtf8("GET /events HTTP/1.1\r\nHost: $host\r\n")
                if (from != null) output.writeUtf8("Origin: $from\r\n")
                if (cookie.isNotEmpty()) output.writeUtf8("Cookie: $cookie\r\n")
                output.writeUtf8("Connection: keep-alive, Upgrade\r\nUpgrade: websocket\r\n" +
                    "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: $key\r\n\r\n").flush()
                assertEquals("HTTP/1.1 $code", input.readUtf8LineStrict().take(12))
                if (code != 101) return
                val headers = generateSequence { input.readUtf8LineStrict().ifEmpty { null } }
                    .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                assertEquals("websocket", headers["upgrade"])
                assertEquals("Upgrade", headers["connection"])
                assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", headers["sec-websocket-accept"])
                use(input, output)
            }
        }
    }

    private fun expectDisconnect(socket: Socket) {
        socket.soTimeout = 5_000
        try {
            assertEquals(-1, socket.getInputStream().read())
        } catch (_: SocketException) {
            // Aborting TCP can reset instead of returning EOF.
        } catch (_: SSLException) {
            // The watchdog closes the transport without sending TLS close_notify.
        }
    }

    @Test fun handshakeHeadersAndBodyHaveDeadlinesWhileOtherClientsCanConnect() = withSite(ioTimeoutMs = 1_000) {
        Socket(address, server.boundPort).use { handshake ->
            tls.createSocket(address, server.boundPort).use { headers ->
                headers.sink().buffer().writeUtf8("GET / HTTP/1.1\r\nHost: ").flush()
                tls.createSocket(address, server.boundPort).use { body ->
                    val output = body.sink().buffer()
                    output.writeUtf8("POST /api/login HTTP/1.1\r\nHost: $authority\r\nOrigin: $origin\r\n" +
                        "X-Bookmarks: 1\r\nContent-Type: application/json\r\nContent-Length: 1024\r\n\r\n{").flush()
                    // Keep the body busy enough that an idle read timeout alone would never fire.
                    val sender = Executors.newSingleThreadScheduledExecutor()
                    try {
                        sender.scheduleAtFixedRate({ output.writeByte(32).flush() }, 0, 100, TimeUnit.MILLISECONDS)
                        request("/").use { assertEquals(200, it.code) }
                        expectDisconnect(handshake)
                        expectDisconnect(headers)
                        expectDisconnect(body)
                    } finally {
                        sender.shutdownNow()
                    }
                }
            }
        }
    }

    @Test fun aClientThatStopsReadingCannotHoldAResponseWriter() = withSite(ioTimeoutMs = 1_000) {
        signIn()
        val image = folder.newFile("a".repeat(64))
        val size = 16L * 1024 * 1024
        RandomAccessFile(image, "rw").use { it.write(sampleGif(0)); it.setLength(size) }
        Socket().use { raw ->
            raw.receiveBufferSize = 4096
            raw.connect(InetSocketAddress(address, server.boundPort))
            tls.createSocket(raw, "127.0.0.1", server.boundPort, true).use { socket ->
                socket.soTimeout = 5_000
                socket.sink().buffer().writeUtf8("GET /media/${image.name}/original HTTP/1.1\r\nHost: $authority\r\nCookie: $cookie\r\n\r\n").flush()
                val input = socket.source().buffer()
                assertTrue(input.readUtf8LineStrict().startsWith("HTTP/1.1 200"))
                while (input.readUtf8LineStrict().isNotEmpty()) { /* consume headers only */ }
                // A later handshake deadline lets the writer's budget elapse without sleeps.
                Socket(address, server.boundPort).use { expectDisconnect(it) }
                val failure = assertThrows(IOException::class.java) { input.skip(size) }
                assertFalse(failure is SocketTimeoutException)
            }
        }
    }

    @Test fun stalledWebSocketWriterCannotDelayAnUnrelatedHttpsDeadline() = withSite(ioTimeoutMs = 500) {
        val access = WebAccess({ it == password }) { clock }
        val token = access.login(address, password)!!
        val writing = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, address).use { listener ->
            Socket().use { client ->
                client.receiveBufferSize = 1024
                client.connect(listener.localSocketAddress)
                listener.accept().use { raw ->
                    raw.sendBufferSize = 1024
                    // Model Conscrypt: close_notify needs the same writer lock as a
                    // record blocked on the unread TCP connection.
                    val transport = object : Socket() {
                        private val output = object : OutputStream() {
                            @Synchronized override fun write(b: Int) {
                                writing.countDown()
                                val bytes = ByteArray(8192) { b.toByte() }
                                val stream = raw.getOutputStream()
                                while (true) stream.write(bytes)
                            }
                        }
                        override fun getInputStream() = raw.getInputStream()
                        override fun getOutputStream(): OutputStream = output
                        override fun close() = synchronized(output) { raw.close() }
                    }
                    val result = worker.submit {
                        assertThrows(IOException::class.java) {
                            WebEvents.serve(transport, WebDeadline(raw, 200), access, token) { WebEvents.publish(true) }
                        }
                    }
                    try {
                        assertTrue(writing.await(2, TimeUnit.SECONDS))
                        Socket(address, server.boundPort).use { handshake ->
                            handshake.soTimeout = 2_000
                            try { assertEquals(-1, handshake.getInputStream().read()) } catch (_: SocketException) { }
                        }
                        assertTrue(raw.isClosed)
                        result.get(2, TimeUnit.SECONDS)
                    } finally {
                        raw.close()
                        worker.shutdownNow()
                    }
                }
            }
        }
    }

    @Test fun phoneCodeRecoversALockedOutBrowserButStillRequiresThePassword() = withSite {
        repeat(5) { request("/api/login", """{"password":"short"}""").use { assertEquals(401, it.code) } }
        request("/api/login", login).use { assertEquals(429, it.code) }
        val code = server.reserveLogin()
        request("/api/login", JSONObject(login).put("code", code).toString()).use {
            assertEquals(200, it.code)
            cookie = it.header("Set-Cookie")!!.substringBefore(';')
        }
        request("/api/status", "{}").use {
            assertEquals(200, it.code)
            assertTrue(JSONObject(it.body!!.string()).getString("authorization").isNotEmpty())
        }
    }

    @Test fun aNewNetworkWithTheSameAddressCannotUseTheOldListenerOrItsOpenRequests() = withSite {
        signIn()
        tls.createSocket(address, server.boundPort).use { socket ->
            socket.soTimeout = 5_000
            val output = socket.sink().buffer()
            output.writeUtf8("POST /api/status HTTP/1.1\r\nHost: $authority\r\nCookie: $cookie\r\nOrigin: $origin\r\n" +
                "X-Bookmarks: 1\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{").flush()
            val replacement = link.copy(network = 2L)
            consent.recheck(replacement)
            output.writeUtf8("}").flush()
            assertTrue(socket.source().buffer().readUtf8LineStrict().startsWith("HTTP/1.1 403"))
            request("/api/status", "{}").use { assertEquals(403, it.code) }
            request("/api/login", login).use { assertEquals(403, it.code) }
            assertTrue(consent.confirm(consent.phase!!.token!!, replacement))
            events(403)
            request("/").use { assertEquals(403, it.code) }
        }
    }

    @Test fun suspendedTimeExpiresBothHttpAndAlreadyOpenEventSessions() = withSite {
        signIn()
        events { input, output ->
            output.writeShort(0x8980).writeInt(0).flush()
            assertEquals(0x8a00, input.readShort().toInt() and 65535)
            clock += TimeUnit.HOURS.toNanos(8)
            WebEvents.publish(library = true)
            assertEquals(0x8802, input.readShort().toInt() and 65535)
            assertEquals(1008, input.readShort().toInt())
        }
        request("/api/status", "{}").use { assertEquals(401, it.code) }
    }

    @Test fun twoTabsCanCommitTheirOwnPreviewsButAnotherSessionCannot() = withSite {
        signIn()
        val original = cookie
        fun preview(path: String) = request("/api/preview", """{"text":"https://example.org/$path"}""").use {
            assertEquals(200, it.code)
            JSONObject(it.body!!.string()).put("selection", JSONArray().put(0)).put("tags", JSONArray()).toString()
        }
        val tabs = Executors.newFixedThreadPool(2)
        val plans = try {
            listOf("first", "second").map { path -> tabs.submit<String> { preview(path) } }
                .map { it.get(5, TimeUnit.SECONDS) }
        } finally {
            tabs.shutdownNow()
        }
        cookie = ""
        signIn()
        request("/api/commit", plans.first()).use { assertEquals(409, it.code) }
        cookie = original
        for (plan in plans) {
            request("/api/commit", plan).use {
                assertEquals(200, it.code)
                assertEquals(1, JSONObject(it.body!!.string()).getInt("saved"))
            }
            request("/api/commit", plan).use { assertEquals(409, it.code) }
        }
    }

    @Test fun pairedChromeCanOnlyClipAndCannotReuseOrTransferAuthority() = withSite {
        fun pair(): String {
            clipper.generate()
            val body = JSONObject().put("code", clipper.code()).toString()
            request("/clip/pair", body, origin).use { assertEquals(403, it.code) }
            val token = request("/clip/pair", body, chrome).use {
                assertEquals(200, it.code)
                assertNull(it.header("Set-Cookie"))
                JSONObject(it.body!!.string()).getString("token")
            }
            request("/clip/pair", body, chrome).use { assertEquals(401, it.code) }
            return token
        }
        val token = pair()
        fun post(path: String, status: Int, key: String? = token, from: String = chrome, host: String? = null) {
            request(path, "{}", from, host, key).use { assertEquals(path, status, it.code) }
        }
        post("/clip/check", 200)
        post("/clip/check", 401, key = null)
        post("/clip/check", 401, key = "x".repeat(43))
        post("/clip/check", 401, from = chrome.replace('a', 'b'))
        post("/clip/check", 401, host = "phone.local:${server.boundPort}")
        post("/clip/check", 403, from = "https://example.org")
        post("/api/list", 403)
        post("/api/list", 401, from = origin)
        for (op in listOf("list", "get", "status", "edit", "bulk", "note", "noteImage", "login", "logout", "sync")) post("/clip/$op", 403)
        val hash = sha256("attachment".toByteArray())
        File(folder.root, "drafts").mkdirs()
        File(folder.root, "drafts/$hash").writeText("attachment")
        val link = """{"url":"https://example.org/post","description":"","unread":false,"notes":"Keep","noteImages":["$hash"]}"""
        val id = request("/clip/save", link, chrome, bearer = token).use {
            assertEquals(200, it.code)
            it.body!!.string().trim('"')
        }
        val article = """{"url":"https://example.org/post","text":"Saved without a tab","title":"Article",
            "author":"","description":"","links":[],"images":[]}"""
        request("/clip/rendered", article, chrome, bearer = token).use { assertEquals(200, it.code) }
        assertEquals("Saved without a tab", db.get(id)!!.getString("text"))
        assertEquals("Keep", db.get(id)!!.getString("notes"))
        assertEquals(listOf(hash), db.get(id)!!.strings("noteImages"))
        val status = "https://x.com/author/status/123"
        val batch = request("/clip/begin", """{"url":"$status"}""", chrome, bearer = token).use {
            assertEquals(200, it.code)
            it.body!!.string().trim('"')
        }
        val picture = folder.newFile().largePng()
        val image = picture.imageDigest()
        val small = folder.newFile().apply { writeBytes(sampleGif(4)) }
        request("/clip/image", from = chrome, bearer = token, batch = "wrong", binary = small).use { assertEquals(409, it.code) }
        request("/clip/image", from = chrome, bearer = token, batch = batch, binary = picture).use {
            assertEquals(200, it.code)
            assertEquals(image, it.body!!.string().trim('"'))
        }
        assertFalse(File(folder.root, image).exists())
        val payload = JSONObject(article).put("url", status).put("images", JSONArray().put(
            JSONObject().put("url", "https://pbs.twimg.com/media/1").put("alt", "").put("hash", image)
        )).toString()
        request("/clip/rendered", payload, chrome, bearer = token, batch = batch).use { assertEquals(200, it.code) }
        request("/clip/rendered", payload, chrome, bearer = token, batch = batch).use { assertEquals(409, it.code) }
        assertEquals(listOf(image), db.get(bookmarkId(status))!!.strings("images"))
        assertEquals(image, File(folder.root, image).imageDigest())
        assertEquals("Saved without a tab", db.get(bookmarkId(status))!!.getString("text"))
        val replacement = pair()
        post("/clip/check", 401)
        post("/clip/check", 200, replacement)
        signIn()
        post("/clip/save", 401, key = null)
        clipper.generate()
        val pending = clipper.code()
        clipper.revoke()
        post("/clip/save", 401, replacement)
        post("/clip/rendered", 401, replacement)
        request("/clip/pair", """{"code":"$pending"}""", chrome).use { assertEquals(401, it.code) }
        post("/api/status", 200, from = origin)
    }

    @Test fun libraryAndImagesRequireSecureSameOriginSession() = withSite {
        val image = folder.newFile("a".repeat(64)).apply { writeBytes(sampleGif(1)) }
        request("/", host = "phone.local:${server.boundPort}").use {
            assertEquals(200, it.code)
            assertTrue(it.header("Content-Security-Policy")!!.contains("connect-src 'self' wss://phone.local:${server.boundPort};"))
            val policy = it.header("Content-Security-Policy")!!.split("; ").associateBy { rule -> rule.substringBefore(' ') }
            assertEquals("frame-src https://www.youtube-nocookie.com", policy["frame-src"])
            assertEquals("frame-ancestors 'none'", policy["frame-ancestors"])
            assertEquals("no-referrer", it.header("Referrer-Policy"))
        }
        request("/", host = "unknown.local:${server.boundPort}").use { assertEquals(403, it.code) }
        request("/api/login", login, "https://other.example").use { assertEquals(403, it.code) }
        request("/api/login", """{"password":"one","password":"two"}""").use { assertEquals(400, it.code) }
        request("/api/login", "[".repeat(200) + "]".repeat(200)).use { assertEquals(400, it.code) }
        request("/api/login", "{\"password\":\"wrong password\"}").use { assertEquals(401, it.code) }
        request("/api/list", "{}").use { assertEquals(401, it.code) }
        request("/media/${image.name}").use { assertEquals(401, it.code) }
        request("/media/${image.name}/original").use { assertEquals(401, it.code) }
        val staged = File(folder.newFolder("drafts"), "b".repeat(64)).apply { writeBytes(image.readBytes()) }
        request("/media/${staged.name}").use { assertEquals(401, it.code) }
        request("/api/noteImage", binary = image).use { assertEquals(401, it.code) }
        signIn()
        request("/api/noteImage", """{"jpeg":"!not_base64"}""").use { assertEquals(403, it.code) }
        for ((type, bytes) in originals) {
            val file = folder.newFile().apply { writeBytes(bytes) }
            val hash = request("/api/noteImage", binary = file).use {
                assertEquals(200, it.code)
                it.body!!.string().trim('"')
            }
            request("/media/$hash").use {
                assertEquals(type, it.header("Content-Type"))
                assertArrayEquals(bytes, it.body!!.bytes())
            }
        }
        for ((bytes, type) in listOf(heic to "image/heic", heif to "image/heif")) {
            val hash = sha256(bytes)
            val file = folder.newFile().apply { writeBytes(bytes) }
            request("/api/noteImage", binary = file).use { assertEquals(hash, it.body!!.string().trim('"')) }
            request("/media/$hash/original").use {
                assertEquals(type, it.header("Content-Type"))
                assertTrue(it.header("Content-Disposition")!!.startsWith("attachment;"))
                assertArrayEquals(bytes, it.body!!.bytes())
            }
        }
        val large = folder.newFile().largePng()
        val hash = large.imageDigest()
        request("/api/noteImage", binary = large).use { assertEquals(hash, it.body!!.string().trim('"')) }
        val preview = displayFile(folder.root, hash)
        assertTrue(preview.delete())
        request("/media/$hash").use {
            assertEquals("image/jpeg", it.header("Content-Type"))
            assertEquals(preview.imageDigest(), it.body!!.byteStream().imageDigest())
        }
        request("/media/$hash/original").use {
            assertEquals("image/png", it.header("Content-Type"))
            assertNull(it.header("Content-Disposition"))
            assertEquals(hash, it.body!!.byteStream().imageDigest())
        }
        request("/media/${staged.name}").use { assertArrayEquals(image.readBytes(), it.body!!.bytes()) }
        request("/api/status", "{}", "null").use { assertEquals(403, it.code) }
        request("/api/note", """{"title":"Local note","body":"Offline","unread":true}""").use {
            assertEquals(200, it.code)
            val id = it.body!!.string().trim('"')
            assertEquals("Local note", db.get(id)!!.getString("title"))
        }
        request("/media/${image.name}").use { assertArrayEquals(image.readBytes(), it.body!!.bytes()) }
        request("/media/library.sqlite").use { assertEquals(404, it.code) }
        request("/api/logout", "{}").use { assertEquals(200, it.code) }
        request("/api/list", "{}").use { assertEquals(401, it.code) }
    }

    @Test fun notificationDistinguishesZeroOneAndMultipleConnections() {
        assertEquals("0 connections", connectionText(0))
        assertEquals("1 connection", connectionText(1))
        assertEquals("2 connections", connectionText(2))
    }

    @Test fun failedUpgradeNeverAnnouncesAConnection() {
        val access = WebAccess(webVerifier(password)) { clock }
        val token = access.login(address, password)!!
        val counts = mutableListOf<Int>()
        WebEvents.observeConnections { counts.add(it) }
        try {
            Socket().use { socket ->
                val failure = IOException("Could not flush the upgrade response")
                assertSame(failure, assertThrows(IOException::class.java) {
                    WebEvents.serve(socket, WebDeadline(socket), access, token) { throw failure }
                })
            }
            assertEquals(listOf(0), counts)
        } finally {
            WebEvents.observeConnections(null)
        }
    }

    @Test fun countsFollowAuthenticatedSocketsAcrossDisconnectLogoutAndShutdown() = withSite {
        val counts = LinkedBlockingQueue<Int>()
        fun expect(count: Int) = assertEquals(count, counts.poll(5, TimeUnit.SECONDS))
        WebEvents.observeConnections { counts.add(it) }
        try {
            assertEquals(0, counts.poll())
            events(401)
            signIn()
            events(400, key = "invalid")
            events { _, _ ->
                expect(1)
                events { _, _ -> expect(2) } // Another tab using the same cookie.
                expect(1)

                WebEvents.observeConnections(null)
                cookie = "" // A separate browser; signing in with the first cookie revokes it.
                signIn()
                events { input, output ->
                    // A pong confirms the server finished the upgrade while nobody was observing.
                    output.writeShort(0x8980).writeInt(0).flush()
                    assertEquals(0x8a00, input.readShort().toInt() and 65535)
                    assertTrue(counts.isEmpty())
                    WebEvents.observeConnections { counts.add(it) }
                    assertEquals(2, counts.poll())
                    request("/api/logout", "{}").use { assertEquals(200, it.code) }
                    expect(1) // Only the second session was revoked.
                }

                server.close()
                expect(0)
            }
        } finally {
            WebEvents.observeConnections(null)
        }
    }

    @Test fun liveChangesRequireThePageOriginAndEndOnLogout() = withSite {
        events(401)
        signIn()
        events(403, from = null)
        events(403, from = "https://phone.local:${server.boundPort}")
        events(403, host = "unknown.local:8443", from = "https://unknown.local:8443")
        events(400, key = "aW52YWxpZA==")
        events { first, _ ->
            events { second, _ ->
                WebEvents.publish(library = false)
                for (input in listOf(first, second)) {
                    assertEquals(0x8106, input.readShort().toInt() and 65535)
                    assertEquals("status", input.readUtf8(6))
                }
                WebEvents.publish(library = true)
                for (input in listOf(first, second)) {
                    assertEquals(0x8107, input.readShort().toInt() and 65535)
                    assertEquals("library", input.readUtf8(7))
                }
                request("/api/logout", "{}").use { assertEquals(200, it.code) }
                for (input in listOf(first, second)) {
                    assertEquals(0x8802, input.readShort().toInt() and 65535)
                    assertEquals(1008, input.readShort().toInt())
                }
            }
        }
        events(401)
    }

    @Test fun controlsAreMaskedAndBoundedAndShutdownDisconnectsIdleClients() = withSite {
        signIn()
        events { input, output ->
            output.writeShort(0x8982).writeInt(0x01020304).writeByte(65 xor 1).writeByte(66 xor 2).flush()
            assertEquals(0x8a02, input.readShort().toInt() and 65535)
            assertEquals("AB", input.readUtf8(2))
            output.writeShort(0x8880).writeInt(0x01020304).flush()
            assertEquals(0x8800, input.readShort().toInt() and 65535)
        }
        for (invalid in listOf(0x8900, 0x89fe, 0x0980)) {
            events { input, output ->
                output.writeShort(invalid).flush()
                assertEquals(0x8802, input.readShort().toInt() and 65535)
                assertEquals(1002, input.readShort().toInt())
            }
        }
        events { input, _ ->
            server.close()
            try { assertTrue(input.exhausted()) }
            catch (_: SocketException) { /* TCP reset also disconnects the reader. A timeout is a failure. */ }
        }
    }
}
