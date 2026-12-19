package dev.hamstah.bookmarks

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

private val linkPattern = Regex("""(?i)https?://[^\s<>"“”]+""")
// Horizontal spacing only: a marker on its own line must not consume the next title.
// Require a boundary after dashes so dates and titles like "7-day forecast" survive.
private const val SPACE = """[\t\p{Zs}]"""
private const val NUMBER = """\[\d+]|\(\d+\)|\d+$SPACE*[.):](?!\d)"""
private const val BULLET = """(?:\d+$SPACE*[-–—]|[-–—•*+])(?=$SPACE|$|https?://)"""
internal val listMarker = Regex("""(?im)^$SPACE*(?:$NUMBER|$BULLET)$SPACE*""")
private val statusPath = Regex("""^/(?:i/web|[\w]+)/(?:status|statuses)/(\d+)(?:/.*)?$""")
private val xHosts = setOf("x.com", "twitter.com", "www.twitter.com", "www.x.com", "mobile.twitter.com", "mobile.x.com", "m.twitter.com")

internal fun HttpUrl.isXPost() = host in xHosts && statusPath.matches(encodedPath)

fun urls(text: String): List<String> = linkPattern.findAll(text).mapNotNull { match ->
    var url = match.value.trimEnd('.', ',', ';', '!', '…', '’', '\'')
    if (url.endsWith(')') && url.count { it == ')' } > url.count { it == '(' }) url = url.dropLast(1)
    url.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.let { url }
}.distinct().toList()

internal class SharedText(val text: String, private val caption: String? = null) {
    val links = urls(text)
    val description: String
        get() = if (caption.isNullOrBlank() || caption == text) text else "$text\n$caption"
}

// Android can mirror EXTRA_TEXT in ClipData alongside a content:// preview.
// Choose one link source; a subject can describe a single link, never another tab.
internal fun readShare(extra: Any?, subject: String?, readClip: () -> String): SharedText {
    val body = when (extra) {
        is CharSequence -> extra.toString()
        is List<*> -> extra.filterIsInstance<CharSequence>().joinToString("\n")
        is Array<*> -> extra.filterIsInstance<CharSequence>().joinToString("\n")
        else -> ""
    }.trim()
    val primary = SharedText(body, subject)
    if (primary.links.isNotEmpty()) return primary
    val clip = readClip().trim()
    if (clip.isNotEmpty() && clip != body) {
        val fallback = SharedText(clip, body.ifEmpty { subject })
        if (fallback.links.isNotEmpty()) return fallback
    }
    val caption = body.ifEmpty { clip }
    if (!subject.isNullOrBlank() && (caption.isEmpty() || linkPattern.containsMatchIn(subject))) {
        return SharedText(subject, caption)
    }
    return if (body.isEmpty()) SharedText(clip, subject) else primary
}

private val webAddress = Regex("""(?i)https?://[^/\\?#\s<>"][^\\\s<>"]*""")

// Parse names, but retain the exact bytes of unrelated parameters, paths and
// fragments. Re-encoding a query can change repeated keys, plus signs or signatures.
internal fun cleanBookmarkUrl(url: String): String {
    val parsed = url.toHttpUrlOrNull()
    require(url.length <= 8192 && parsed != null && parsed.username.isEmpty() && parsed.password.isEmpty() &&
        webAddress.matches(url) && url.none { it.isISOControl() || it.isWhitespace() }) {
        "Enter one HTTP or HTTPS link without credentials."
    }
    if (parsed.querySize == 0) return url
    val post = parsed.isXPost()
    val trackingKeys = linkRules.stripFor(parsed.host)
    val query = url.indexOf('?')
    val end = url.indexOf('#', query).let { if (it < 0) url.length else it }
    var start = query + 1
    var kept = 0
    var clean: StringBuilder? = null
    for (i in 0 until parsed.querySize) {
        val key = parsed.queryParameterName(i).lowercase()
        val stop = if (i == parsed.querySize - 1) end else url.indexOf('&', start)
        if (key.startsWith("utm_") || key in trackingKeys || post && (key == "s" || key == "t")) {
            if (clean == null) clean = StringBuilder(url.length).append(url, 0, start - 1)
        } else {
            clean?.append(if (kept == 0) '?' else '&')?.append(url, start, stop)
            kept++
        }
        start = stop + 1
    }
    return clean?.append(url, end, url.length)?.toString() ?: url
}

// Legacy portable documents can contain non-canonical URLs the input form now rejects.
internal fun cleanKey(url: String): String {
    val clean = try { cleanBookmarkUrl(url) } catch (_: IllegalArgumentException) { url }
    return bookmarkId(clean)
}

// This is the v1 backup/sync key. Clean new input before computing it; never
// reinterpret IDs of already stored documents as tracking rules evolve.
fun identity(url: String): String {
    val parsed = requireNotNull(url.toHttpUrlOrNull()) { "Enter an HTTP or HTTPS link" }
    require(parsed.username.isEmpty() && parsed.password.isEmpty()) { "Links with credentials are not supported" }
    if (parsed.host in xHosts) {
        statusPath.matchEntire(parsed.encodedPath)?.let { return "x:" + it.groupValues[1] }
    }
    val builder = parsed.newBuilder()
    for (name in parsed.queryParameterNames) {
        if (name.startsWith("utm_", true) || name in setOf("fbclid", "gclid")) builder.removeAllQueryParameters(name)
    }
    return builder.build().toString()
}

fun sha256(bytes: ByteArray): String {
    val hex = "0123456789abcdef"
    return buildString(64) {
        for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            append(hex[(byte.toInt() ushr 4) and 15])
            append(hex[byte.toInt() and 15])
        }
    }
}
