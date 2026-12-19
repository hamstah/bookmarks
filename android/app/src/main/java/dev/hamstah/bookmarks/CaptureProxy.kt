package dev.hamstah.bookmarks

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

private val authority = Regex("""(?i)^https://[^/@\\?#\s]+(?=[/?#]|$)""")
private val numericLabel = Regex("""[0-9]+|0x[0-9a-f]*""")

internal fun browserUrl(value: String): HttpUrl? {
    if (value.length > 8192 || !authority.containsMatchIn(value) || value.any(Char::isISOControl)) return null
    val url = value.toHttpUrlOrNull() ?: return null
    if (url.isXSite()) return null
    // Chromium interprets short, hexadecimal and octal IP forms differently from Java.
    val host = url.host.trimEnd('.')
    if (':' !in host && numericLabel.matches(host.substringAfterLast('.'))) {
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.toUByteOrNull()?.toString() != it }) return null
    }
    return try { url.also(::validateFetchUrl) } catch (_: IllegalStateException) { null }
}

private const val MAX_BYTES = 16L * 1024 * 1024
private val hopHeaders = setOf("connection", "proxy-connection", "keep-alive", "proxy-authenticate",
    "proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade")
private val managedHeaders = hopHeaders + setOf("host", "cookie", "content-length", "accept-encoding",
    "if-modified-since", "if-none-match")
private val redirectHeaders = setOf("accept", "accept-language", "user-agent")
private val removedHeaders = hopHeaders + setOf("set-cookie", "set-cookie2")

private fun String?.nominates(name: String): Boolean = this != null && split(',').any { it.trim().equals(name, true) }
private fun HttpUrl.site() = topPrivateDomain() ?: host

// Chunked and transparently decompressed responses have no trustworthy Content-Length.
private fun ResponseBody.stream(limit: Long): InputStream {
    if (contentLength() >= 0) return byteStream()
    return object : ForwardingSource(source()) {
        private var remaining = limit
        override fun read(sink: Buffer, byteCount: Long): Long {
            val count = super.read(sink, minOf(byteCount, remaining + 1))
            if (count > remaining) throw IOException("Page resource too large.")
            if (count > 0) remaining -= count
            return count
        }
    }.buffer().inputStream()
}

internal class CaptureResponse(
    val status: Int,
    val reason: String,
    val headers: Map<String, String> = emptyMap(),
    val mime: String? = null,
    val charset: String? = null,
    val body: InputStream? = null,
    val redirect: HttpUrl? = null,
)

private val blocked = CaptureResponse(403, "Blocked")

internal class CaptureProxy(
    private val getCookie: (String) -> String?,
    private val setCookie: (String, String) -> Unit,
    private val dns: PublicDns = PublicDns(),
    private val fetch: (Request, Long) -> Response = { request, timeout -> contentCall(request, timeout).execute() },
) {
    // Only a validated non-GET can fall through to Chromium. WebResourceRequest omits the
    // body, so form submissions still have a rebinding window before Chromium's own lookup.
    fun intercept(address: String, method: String, headers: Map<String, String>, main: Boolean, page: HttpUrl): CaptureResponse? {
        val url = browserUrl(address) ?: return blocked
        return try {
            if (method == "GET") get(url, headers, main, page) else {
                dns.lookup(url.host)
                null
            }
        } catch (_: IllegalStateException) {
            blocked
        } catch (_: IllegalArgumentException) {
            blocked
        } catch (_: IOException) {
            CaptureResponse(502, "Network error")
        }
    }

    fun image(url: HttpUrl, page: HttpUrl, dir: File): String? {
        val start = browserUrl(url.toString()) ?: return null
        val result = get(start, emptyMap(), false, page, IMAGE_LIMIT)
        return result.body?.use { if (result.status == 200) saveOriginal(dir, it) else null }
    }

    private fun get(start: HttpUrl, headers: Map<String, String>, main: Boolean, page: HttpUrl,
                    limit: Long = MAX_BYTES): CaptureResponse {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (limit == IMAGE_LIMIT) 300 else 30)
        val connection = headers.entries.firstOrNull { it.key.equals("Connection", true) }?.value
        var url = start
        var crossedOrigin = false
        repeat(6) {
            val request = Request.Builder().url(url)
            for ((name, value) in headers) {
                val key = name.lowercase()
                if (key in managedHeaders || connection.nominates(key) || (crossedOrigin && key !in redirectHeaders)) continue
                request.header(name, value)
            }
            // CookieManager's URL API doesn't know the top-level site. Don't bypass
            // WebView's third-party policy or carry credentials across a resource redirect.
            val cookies = main || (!crossedOrigin && (url.host == page.host || url.site() == page.site()))
            val address = url.toString()
            if (cookies) getCookie(address)?.let { request.header("Cookie", it) }
            val response = fetch(request.build(), TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))
            var streaming = false
            try {
                if (cookies) for (value in response.headers("Set-Cookie")) setCookie(address, value)
                if (response.isRedirect) {
                    val next = browserUrl(response.snapshotRedirect().toString()) ?: return blocked
                    if (url.host != next.host || url.port != next.port) crossedOrigin = true
                    url = next
                } else {
                    // WebResourceResponse forbids 3xx and requires a nonempty ASCII reason.
                    if (response.code !in 200..599 || response.code in 300..399) return blocked
                    val body = response.body ?: return blocked
                    if (body.contentLength() > limit) return CaptureResponse(413, "Page resource too large")
                    val type = body.contentType()
                    val reason = response.message.takeIf { it.isNotBlank() && it.all { c -> c in ' '..'~' } }
                        ?: "HTTP ${response.code}"
                    val fields = buildMap {
                        val hop = response.header("Connection")
                        for (name in response.headers.names()) {
                            if (name.lowercase() !in removedHeaders && !hop.nominates(name)) {
                                put(name, response.headers(name).joinToString(", "))
                            }
                        }
                    }
                    val result = CaptureResponse(response.code, reason, fields, type?.let { "${it.type}/${it.subtype}" },
                        type?.charset()?.name(), body.stream(limit), url.takeIf { main && it != start })
                    streaming = true // WebView owns the stream from here.
                    return result
                }
            } finally {
                if (!streaming) response.body?.close()
            }
        }
        return blocked
    }
}
