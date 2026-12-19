package dev.hamstah.bookmarks

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

private fun String.safeId() = all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
private val routePattern = Regex("""/(?!/)[^?#\s]*[^/?#\s]""")
private val embedPattern = Regex("""/[^{}\s]*\{id\}[^{}\s]*""")
private val timeParts = Regex("(?:(\\d{1,5})h)?(?:(\\d{1,6})m)?(?:(\\d{1,8})s)?")

private fun startSeconds(value: String): Int? {
    value.toIntOrNull()?.let { return it }
    val (hours, minutes, seconds) = timeParts.matchEntire(value)?.destructured ?: return null
    return (hours.toIntOrNull() ?: 0) * 3600 + (minutes.toIntOrNull() ?: 0) * 60 + (seconds.toIntOrNull() ?: 0)
}

private class Route(origin: String, json: JSONObject) {
    val query = if (json.has("query")) json.policyText("query") else ""
    val path = json.policyText("path").also {
        require(routePattern.matches(it) && if (query.isEmpty()) it.endsWith("/:id") else ":id" !in it)
    }.removePrefix("/")
    private val length = json.getJSONArray("idLength").let {
        require(it.length() == 2)
        val min = it.get(0).policyInt()
        val max = it.get(1).policyInt()
        require(min in 1..max)
        min..max
    }
    private val template = json.policyText("embed").also { require(embedPattern.matches(it)) }
    private val prefix = origin + template.substringBefore("{id}")
    private val suffix = template.substringAfter("{id}")
    private val start = if (json.has("start")) json.policyStrings("start") else emptyList()
    private val playlist = if (json.has("playlist")) json.policyText("playlist") else ""

    fun render(url: HttpUrl, id: String): String? {
        if (id.length !in length || !id.safeId()) return null
        if (start.isEmpty() && playlist.isEmpty()) return prefix + id + suffix
        val time = start.firstNotNullOfOrNull(url::queryParameter)
            ?: url.fragment?.takeIf { it.startsWith("t=") }?.substringAfter("t=")?.substringBefore('&')
        val seconds = time?.let(::startSeconds)
        val list = if (playlist.isEmpty()) null else url.queryParameter(playlist)
        return buildString(prefix.length + id.length + suffix.length + 16) {
            append(prefix).append(id).append(suffix)
            if (start.isNotEmpty() && seconds != null && seconds > 0) append("&start=$seconds")
            if (list != null && list.length in 2..128 && list.safeId()) append("&list=$list")
        }
    }
}

private class Renderer(json: JSONObject, commonKeys: Set<String>) {
    val title = json.policyText("title")
    val origin = json.policyText("origin").also {
        require(it.startsWith("https://"))
        it.removePrefix("https://").policyHost()
    }
    val strip = commonKeys + json.policyStrings("strip")
    private val exact = mutableMapOf<String, Route>()
    private val prefixes = mutableMapOf<String, Route>()
    init {
        val routes = json.getJSONArray("routes")
        require(routes.length() > 0)
        for (i in 0 until routes.length()) {
            val route = Route(origin, routes.getJSONObject(i))
            val previous = if (route.query.isEmpty()) prefixes.put(route.path.removeSuffix(":id").removeSuffix("/"), route)
                else exact.put(route.path, route)
            require(previous == null)
        }
    }

    fun embed(url: HttpUrl): JSONObject? {
        val parts = url.pathSegments
        var size = parts.size
        while (size > 0 && parts[size - 1].isEmpty()) size--
        val route = when (size) {
            1 -> exact[parts[0]] ?: prefixes[""]
            0 -> null
            else -> {
                if (parts[0].isEmpty()) return null
                val prefix = if (size == 2) parts[0] else parts.subList(0, size - 1).joinToString("/")
                prefixes[prefix] ?: if (exact.isNotEmpty()) exact["$prefix/${parts[size - 1]}"] else null
            }
        } ?: return null
        val id = if (route.query.isEmpty()) parts[size - 1] else url.queryParameter(route.query) ?: return null
        val target = route.render(url, id) ?: return null
        return JSONObject().put("src", target).put("title", title)
    }
}

internal class LinkRules(json: JSONObject) {
    private val strip = json.policyStrings("strip").toSet()
    private val hosts = buildMap {
        val sites = json.getJSONArray("renderers")
        for (i in 0 until sites.length()) {
            val site = sites.getJSONObject(i)
            val renderer = Renderer(site, strip)
            val names = site.policyStrings("hosts")
            require(names.isNotEmpty())
            for (host in names) require(put(host.policyHost(), renderer) == null)
        }
    }
    // Renderer-only edits and reordering rules don't change URL aliases.
    val identityVersion: String by lazy {
        val rules = JSONArray().put(JSONArray(strip.sorted()))
        for ((host, site) in hosts.toSortedMap()) {
            if (site.strip != strip) rules.put(host).put(JSONArray(site.strip.sorted()))
        }
        sha256(rules.toString().toByteArray())
    }
    val origins = hosts.values.map { it.origin }.distinct()
    val frameSource = origins.joinToString(" ").ifEmpty { "'none'" }
    fun stripFor(host: String) = hosts[host]?.strip ?: strip
    fun embed(url: HttpUrl) = hosts[url.host.trimEnd('.')]?.embed(url)
}

internal val linkRules get() = Runtime.current.links

/** Detail-only projection shared by React Native and the phone's web UI. */
internal fun JSONObject.addRenderer() {
    if (optBoolean("note")) return
    val url = optString("url").toHttpUrlOrNull() ?: return
    if (url.port != HttpUrl.defaultPort(url.scheme) || url.username.isNotEmpty() || url.password.isNotEmpty()) return
    linkRules.embed(url)?.let { put("embed", it) }
}
