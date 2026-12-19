package dev.hamstah.bookmarks

import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit

internal fun HttpUrl.isXSite(): Boolean {
    val name = host.trimEnd('.')
    return name == "x.com" || name.endsWith(".x.com") ||
        name == "twitter.com" || name.endsWith(".twitter.com") ||
        name == "twimg.com" || name.endsWith(".twimg.com")
}

internal fun isPublicAddress(address: InetAddress): Boolean {
    val bytes = address.address
    val a = bytes[0].toInt() and 255
    val b = bytes[1].toInt() and 255
    val c = bytes[2].toInt() and 255
    if (bytes.size == 16) {
        // Global unicast only; exclude special-purpose, documentation and 6to4 ranges.
        return a in 0x20..0x3f && !(a == 0x20 && b == 1 &&
            (c <= 1 || (c == 0x0d && (bytes[3].toInt() and 255) == 0xb8))) &&
            !(a == 0x20 && b == 2) && !(a == 0x3f && b == 0xff && c < 0x10)
    }
    return when (a) {
        0, 10, 127, in 224..255 -> false
        100 -> b !in 64..127
        169 -> b != 254
        172 -> b !in 16..31
        192 -> b != 168 && !(b == 0 && (c == 0 || c == 2)) && !(b == 88 && c == 99)
        198 -> b !in 18..19 && !(b == 51 && c == 100)
        203 -> b != 0 || c != 113
        else -> true
    }
}

private const val PUBLIC_ONLY = "Only public HTTPS addresses can be fetched."

internal fun validateFetchUrl(url: HttpUrl) {
    val host = url.host.trimEnd('.')
    check(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.toString().length <= 8192) { PUBLIC_ONLY }
    // OkHttp bypasses its Dns callback for IP literals, even for an HTTP redirect.
    if (':' in host || host.all { it == '.' || it in '0'..'9' }) {
        check(host.isNotEmpty() && host == url.host && isPublicAddress(InetAddress.getByName(host))) { PUBLIC_ONLY }
    } else {
        check('.' in host && !host.endsWith(".localhost") && !host.endsWith(".local") &&
            !host.endsWith(".internal") && !host.endsWith(".home.arpa")) { PUBLIC_ONLY }
    }
}

// Validate the exact addresses used by the socket, not an earlier, rebindable DNS lookup.
internal class PublicDns(private val resolver: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> = resolver.lookup(hostname).also {
        check(it.isNotEmpty() && it.all(::isPublicAddress)) { PUBLIC_ONLY }
    }
}

private val publicClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .dns(PublicDns())
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(7, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .build()

private fun retryDelay(value: String?): Long {
    if (value == null) return 60L
    value.toLongOrNull()?.let { return it.coerceIn(1L, 604800L) }
    return try {
        val retry = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
        (retry.toEpochSecond() - System.currentTimeMillis() / 1000).coerceIn(1L, 604800L)
    } catch (_: DateTimeParseException) {
        60L
    }
}

internal class BrowserRequired(val destination: HttpUrl) : IllegalStateException("Website returned HTTP 403.")

internal fun Response.checkWebsite() {
    if (code == 403) throw BrowserRequired(request.url)
    checkSuccess("Website")
}

internal fun Response.checkSuccess(provider: String) {
    if (isSuccessful) return
    if (code == 429 || header("Retry-After") != null) throw RetryAfter(retryDelay(header("Retry-After")))
    if (code == 408 || code in 500..599) throw IOException("$provider is temporarily unavailable.")
    error("$provider returned HTTP $code.")
}

internal fun ResponseBody.requireWithin(maximum: Int, provider: String) {
    // JSON must be complete, including after decompression. Leave the bytes buffered for parsing.
    check(contentLength() <= maximum && !source().request(maximum + 1L)) {
        "$provider response exceeded ${maximum / 1024} KiB."
    }
}

internal fun contentCall(request: Request, timeoutMillis: Long): Call {
    if (timeoutMillis <= 0) throw IOException("Download timed out.")
    validateFetchUrl(request.url)
    return publicClient.newCall(request).also { it.timeout().timeout(timeoutMillis, TimeUnit.MILLISECONDS) }
}

internal inline fun <T> contentRequest(request: Request, timeoutMillis: Long, read: (Response) -> T): T {
    try {
        return contentCall(request, timeoutMillis).execute().use(read)
    } catch (e: RetryAfter) {
        throw e
    } catch (_: IOException) {
        // Platform errors can include the complete request URL, including signed parameters.
        throw IOException("Could not finish the network request.")
    }
}

internal fun Response.snapshotRedirect(): HttpUrl {
    val next = header("Location")?.let(request.url::resolve) ?: error("Invalid page redirect.")
    // Reject unsafe Location values before dispatch, including image redirects.
    // The connection's DNS policy still checks the exact resolved addresses.
    validateFetchUrl(next)
    return next
}

/** A deadline shared by each fetch batch, including redirects. */
internal class SnapshotFetch(timeoutSeconds: Long = 50) {
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)

    fun <T> get(start: HttpUrl, onX: (HttpUrl) -> T, requestLimitMs: Long = 15_000L, read: (Response) -> T): T {
        var url = start
        repeat(6) {
            if (url.isXSite()) {
                validateFetchUrl(url)
                return onX(url)
            }
            val request = Request.Builder().url(url).header("User-Agent", "Bookmarks/1.0 (Android)").build()
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            val next = contentRequest(request, minOf(remaining, requestLimitMs)) { response ->
                if (!response.isRedirect || response.header("Retry-After") != null) {
                    response.checkWebsite()
                    return read(response)
                }
                response.snapshotRedirect()
            }
            url = next
        }
        error("Too many page redirects.")
    }
}
