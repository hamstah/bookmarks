package dev.hamstah.bookmarks

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress

class CaptureActivityTest {
    @get:Rule val folder = TemporaryFolder()
    private val page = "https://example.com/news/1".toHttpUrl()

    private fun Request.response(code: Int = 200) = Response.Builder().request(this).code(code).message("")
        .protocol(Protocol.HTTP_2).body("Content".toResponseBody("text/html; charset=utf-8".toMediaType()))

    @Test fun refusesAmbiguousBrowserHostnamesAndLocalNavigations() {
        for (url in listOf("https://127.1/", "https://2130706433/", "https://0177.0.0.1/", "https://0x7f.0x1/",
            "https://127.0.0.1/", "https://[::1]/", "https://[::ffff:192.168.1.1]/", "https://phone.local/",
            "https://host.localhost/", "https://example.com\\@other.example/", "https://@example.com/",
            "https://user:pw@example.com/", "https://mobile.twitter.com./", "https://pbs.twimg.com/",
            "http://example.com/", "javascript:alert(1)", "file:///android_asset/capture.js", "content://bookmarks/")) {
            assertNull(url, browserUrl(url))
        }
        assertEquals("example.com", browserUrl("https://example.com:8443/@someone?username=x@y")?.host)
        assertEquals("8.8.8.8", browserUrl("https://8.8.8.8/")?.host)
    }

    @Test fun mainAndResourceRedirectsNeverDispatchAPrivateHop() {
        for (main in listOf(false, true)) for (unsafe in listOf("https://192.168.1.50/admin", "//127.0.0.1/image",
            "https://[::1]/image", "https://169.254.169.254/", "https://router.local/image", "http://example.com/insecure")) {
            val requests = mutableListOf<String>()
            val proxy = CaptureProxy({ null }, { _, _ -> }) { request, _ ->
                requests.add(request.url.toString())
                request.response(302).header("Location", if (request.url == page) "/next" else unsafe).build()
            }
            assertEquals(403, proxy.intercept(page.toString(), "GET", emptyMap(), main, page)!!.status)
            assertEquals(listOf(page.toString(), "https://example.com/next"), requests)
        }
    }

    @Test fun originalPicturesUseTheProxySessionAndRejectPrivateOrXRedirects() {
        val dir = folder.newFolder()
        val requests = mutableListOf<Request>()
        val bytes = originals.getValue("image/avif")
        val proxy = CaptureProxy({ "session=abc" }, { _, _ -> }) { request, _ ->
            requests.add(request)
            when (request.url.encodedPath) {
                "/photo" -> request.response(302).header("Location", "https://cdn.example.org/public").build()
                "/public" -> request.response().body(bytes.toResponseBody()).build()
                "/private" -> request.response(302).header("Location", "https://127.0.0.1/admin").build()
                else -> error("Blocked address reached the network")
            }
        }
        val urls = listOf(page.resolve("/private")!!, "https://pbs.twimg.com/photo".toHttpUrl(), page.resolve("/photo")!!)
        assertEquals(listOf(sha256(bytes)), captureImages(urls) { proxy.image(it, page, dir) })
        assertEquals("session=abc", requests[1].header("Cookie"))
        assertNull(requests[2].header("Cookie"))
        assertArrayEquals(bytes, dir.listFiles()!!.single().readBytes())
    }

    @Test fun loginCookiesReachRedirectAndLaterRequestsButNotThirdParties() {
        val cookies = mutableListOf<String>()
        val requests = mutableListOf<Request>()
        val proxy = CaptureProxy({ cookies.joinToString("; ").ifEmpty { null } }, { _, cookie ->
            cookies.add(cookie.substringBefore(';'))
        }) { request, _ ->
            requests.add(request)
            if (request.url.encodedPath == "/login") request.response(302).header("Location", page.toString())
                .addHeader("Set-Cookie", "session=abc; HttpOnly; Secure").addHeader("Set-Cookie", "user=me; Secure").build()
            else request.response().header("Content-Security-Policy", "default-src 'self'")
                .header("Connection", "X-Hop").header("X-Hop", "private").header("Transfer-Encoding", "chunked")
                .apply { if (request.url.host != page.host) header("Set-Cookie", "tracker=yes") }.build()
        }
        val headers = mapOf("Cookie" to "stale=true", "Accept-Encoding" to "br", "User-Agent" to "Browser")
        val result = proxy.intercept("https://example.com/login", "GET", headers, true, page)!!
        assertEquals(page, result.redirect)
        assertEquals(200, result.status)
        assertTrue(result.reason.isNotBlank())
        assertEquals("text/html", result.mime)
        assertEquals("UTF-8", result.charset)
        assertEquals(mapOf("Content-Security-Policy" to "default-src 'self'"), result.headers)
        assertEquals("Content", result.body!!.bufferedReader().use { it.readText() })
        proxy.intercept("https://example.com/article.js", "GET", headers, false, page)!!.body!!.close()
        proxy.intercept("https://tracker.org/track", "GET", headers, false, page)!!.body!!.close()
        assertEquals(listOf(null, "session=abc; user=me", "session=abc; user=me", null), requests.map { it.header("Cookie") })
        assertEquals(listOf("session=abc", "user=me"), cookies)
        assertTrue(requests.all { it.header("Accept-Encoding") == null && it.header("User-Agent") == "Browser" })
    }

    @Test fun resourceRedirectCannotForwardCredentialsOrReadAnotherSitesCookies() {
        val headers = mapOf("Authorization" to "Bearer private", "X-Token" to "secret", "Referer" to page.toString())
        val proxy = CaptureProxy({ "session=abc" }, { _, _ -> fail("Cross-origin cookie") }) { request, _ ->
            if (request.url == page) {
                assertEquals("session=abc", request.header("Cookie"))
                assertEquals("Bearer private", request.header("Authorization"))
                request.response(302).header("Location", "https://cdn.example.com/photo").build()
            } else {
                assertEquals("cdn.example.com", request.url.host)
                assertNull(request.header("Cookie"))
                for (key in headers.keys) assertNull(request.header(key))
                request.response().header("Set-Cookie", "session=other").build()
            }
        }
        val result = proxy.intercept(page.toString(), "GET", headers, false, page)!!
        assertNull(result.redirect)
        assertFalse(result.headers.containsKey("Set-Cookie"))
        assertEquals("Content", result.body!!.bufferedReader().use { it.readText() })
    }

    @Test fun oversizedResponseIsRejectedBeforeItIsStreamed() {
        val proxy = CaptureProxy({ null }, { _, _ -> }) { request, _ ->
            request.response().body(Buffer().asResponseBody(contentLength = Long.MAX_VALUE)).build()
        }
        val result = proxy.intercept(page.toString(), "GET", emptyMap(), false, page)!!
        assertEquals(413, result.status)
        assertNull(result.body)
    }

    @Test fun nativeFormsRequireExclusivelyPublicAddresses() {
        val dns = PublicDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = buildList {
                add(InetAddress.getByName("8.8.8.8"))
                if (hostname == "mixed.example") add(InetAddress.getByName("10.0.0.1"))
            }
        })
        val proxy = CaptureProxy({ null }, { _, _ -> }, dns) { _, _ -> error("Unexpected GET") }
        assertNull(proxy.intercept(page.toString(), "POST", emptyMap(), true, page))
        for (url in listOf("https://mixed.example/", "http://example.com/", "https://[::1]/")) {
            assertEquals(403, proxy.intercept(url, "POST", emptyMap(), true, page)!!.status)
        }
    }

    @Test fun readsOnlyAQuotedSnapshotOfTheExactDisplayedUrl() {
        val address = "https://example.com/news?story=1#article"
        val text = "A \"quote\"\nwith a backslash: \\"
        val payload = JSONObject().put("url", address).put("text", text).toString()
        val result = JSONObject.quote(payload)
        assertEquals(text, browserSnapshot(result, address).getString("text"))
        assertThrows(IllegalArgumentException::class.java) { browserSnapshot(result, address.replace("1", "2")) }
        assertThrows(IllegalArgumentException::class.java) { browserSnapshot(payload, address) }
        assertThrows(IllegalArgumentException::class.java) { browserSnapshot("null", address) }
        assertThrows(IllegalArgumentException::class.java) {
            browserSnapshot(JSONObject.quote("[".repeat(5000) + "]".repeat(5000)), address)
        }
    }

    @Test fun webViewSnapshotReplacesThinTextOnlyForTheOriginalBookmarkAndJob() {
        val address = page.toString()
        val payload = JSONObject().put("url", address).put("title", "Article").put("author", "A. Writer")
            .put("description", "An overview.").put("text", "Rendered article text. ".repeat(20).trim())
            .put("links", JSONArray()).put("images", JSONArray())
        val snapshot = BrowserCapture(browserSnapshot(JSONObject.quote(payload.toString()), address))
        val file = folder.newFile()
        val (id, queue) = Library(file).use { db ->
            val id = db.capture(address, "").getString("id")
            db.complete("extract", db.pending("extract").single(), JSONObject().put("text", "Thin text"))
            db.capturePage(id)
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", address)
            id to db.nextBrowserCapture(0)!!.getLong("_job")
        }
        Library(file).use { db ->
            val restored = db.browserCapture(id)!!
            assertEquals(queue, restored.getLong("_job"))
            db.capturePage(id)
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", address)
            val replacement = db.browserCapture(id)!!.getLong("_job")
            assertThrows(IllegalArgumentException::class.java) { snapshot.save(db, null, id, queue) }
            assertEquals("Thin text", db.get(id)!!.getString("text"))
            assertEquals(id, snapshot.save(db, null, id, replacement))
            assertEquals(payload.getString("text"), db.get(id)!!.getString("text"))
            assertNull(db.nextBrowserCapture(0))
        }
    }
}
