package dev.hamstah.bookmarks

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.NodeFilter.FilterResult
import org.jsoup.select.Selector

private const val PAGE_LIMIT = 2 * 1024 * 1024
private const val TEXT_LIMIT = 64 * 1024
private const val MAX_IMAGES = 4
private const val MAX_LINKS = 16
private const val EXTRACTOR_LIMIT = 128 // Portable bookmark field, in UTF-16 code units.
private val spaces = Regex("\\s+")

/** Bound UTF-8 bytes without splitting a code point or encoding an entire article to keep its prefix. */
internal fun String.utf8Prefix(limit: Int): String {
    var remaining = limit
    var i = 0
    while (i < length) {
        val code = codePointAt(i)
        remaining -= when {
            code < 0x80 -> 1
            code < 0x800 -> 2
            code < 0x10000 -> 3
            else -> 4
        }
        if (remaining < 0) break
        i += Character.charCount(code)
    }
    return substring(0, i)
}

private fun String.compact(limit: Int): String = trim().utf8Prefix(limit).replace(spaces, " ")

private fun excerpt(text: String): String {
    if (text.length <= 360) return text
    val end = text.lastIndexOfAny(charArrayOf('.', '!', '?', '。', '！', '？'), 359)
    if (end >= 80) return text.substring(0, end + 1)
    val space = text.lastIndexOf(' ', 356)
    val cut = if (space > 80) space else if (text[356].isLowSurrogate()) 355 else 356
    return text.substring(0, cut).trimEnd() + "…"
}

internal data class Article(
    val title: String,
    val author: String,
    val text: String,
    val description: String,
    val canonical: HttpUrl?,
    val links: List<String>,
    val images: List<HttpUrl>,
    val altText: String,
    val extractor: String,
) {
    fun patch(item: JSONObject, imageHashes: List<String>): JSONObject = JSONObject().apply {
        put("extractor", extractor)
        if (canonical != null) put("canonicalUrl", canonical.toString())
        if (title.isNotBlank()) put("title", title)
        if (author.isNotBlank()) put("author", author)
        if (text.isNotBlank()) {
            put("text", text)
            put("contentHash", sha256(text.toByteArray()))
            if (!item.optBoolean("manualSummary")) {
                put("summary", excerpt(description.ifBlank { text }))
                put("summaryOrigin", "excerpt")
            }
        }
        if (links.isNotEmpty()) put("links", JSONArray(links))
        if (imageHashes.isNotEmpty()) put("images", JSONArray(imageHashes))
        if (altText.isNotBlank()) put("altText", altText)
    }
}

private fun HttpUrl.resolveLink(value: String): HttpUrl? {
    if (value.isBlank() || value.startsWith('#') || value.length > 8192) return null
    return resolve(value)?.takeIf { it.username.isEmpty() && it.password.isEmpty() && it.toString().length <= 8192 }
}

private typealias FieldReader = (Document, HttpUrl) -> String

private fun fieldReader(source: JSONObject): FieldReader {
    require(listOf("documentTitle", "pathSegments", "selector").count(source::has) == 1)
    if (source.has("documentTitle")) {
        require(source.get("documentTitle") == true)
        return { document, _ -> document.title() }
    }
    if (source.has("pathSegments")) {
        val count = source.get("pathSegments").policyInt()
        return { _, page -> page.pathSegments.take(count).joinToString("/") }
    }
    val selector = Selector.evaluatorOf(source.policyText("selector"))
    val attribute = if (source.has("attribute")) source.policyText("attribute") else ""
    return { document, _ ->
        val element = document.selectFirst(selector)
        when {
            element == null -> ""
            attribute.isEmpty() -> element.text()
            else -> element.attr(attribute)
        }
    }
}

private class Field(sources: JSONArray) {
    private val readers = List(sources.length()) { fieldReader(sources.getJSONObject(it)) }

    fun read(document: Document, page: HttpUrl): String {
        for (reader in readers) {
            val value = reader(document, page)
            if (value.isNotBlank()) return value
        }
        return ""
    }
}

private class SiteRule(json: JSONObject) {
    val host = json.policyText("host").policyHost()
    val pathDepth = if (json.has("pathDepth")) json.get("pathDepth").policyInt() else -1
    val root = Selector.evaluatorOf(json.policyText("root"))
    val remove = if (json.has("remove")) Selector.evaluatorOf(json.policyText("remove")) else null
    val extractor = json.policyText("extractor", EXTRACTOR_LIMIT)
    val title = if (json.has("title")) Field(json.getJSONArray("title")) else null
    val author = if (json.has("author")) Field(json.getJSONArray("author")) else null
    val description = if (json.has("description")) Field(json.getJSONArray("description")) else null
}

private class LeadImage(json: JSONObject) {
    val url = Field(json.getJSONArray("url"))
    val alt = Field(json.getJSONArray("alt"))
}

private class ArticleFallback(json: JSONObject) {
    val hidden = Selector.evaluatorOf(json.policyText("hidden"))
    val exclude = Selector.evaluatorOf(json.policyText("exclude"))
    val thinChars = json.get("thinChars").policyInt().also { require(it in 1..TEXT_LIMIT) }
    val minGain = json.get("minGain").policyInt().also { require(it in 1..TEXT_LIMIT) }
}

private fun Element.isJsonLd() = normalName() == "script" && attr("type").equals("application/ld+json", true)

private fun jsonLdBody(script: Element): String {
    val data = try {
        JsonParser.parseString(script.data())
    } catch (_: JsonParseException) {
        return ""
    }
    fun body(node: JsonElement): String {
        if (!node.isJsonObject) return ""
        val article = node.asJsonObject
        val type = article.get("@type")?.takeIf { it.isJsonPrimitive }?.asString ?: return ""
        if (!type.endsWith("Article") && type != "BlogPosting") return ""
        val text = article.get("articleBody") ?: return ""
        return if (text.isJsonPrimitive && text.asJsonPrimitive.isString) text.asString.compact(TEXT_LIMIT) else ""
    }
    val entries = when {
        data.isJsonArray -> data.asJsonArray
        data.isJsonObject -> data.asJsonObject.get("@graph")?.takeIf { it.isJsonArray }?.asJsonArray
        else -> null
    }
    return entries?.asSequence()?.map(::body)?.maxByOrNull { it.length } ?: body(data)
}

/** Only the bounded document and public page URL reach these selectors. Fetch policy and caps stay native. */
internal class ExtractorRules(json: JSONObject) {
    private val sites = json.getJSONArray("sites").run { List(length()) { SiteRule(getJSONObject(it)) } }
    private val extractor = json.policyText("extractor", EXTRACTOR_LIMIT)
    private val titleField = Field(json.getJSONArray("title"))
    private val authorField = Field(json.getJSONArray("author"))
    private val descriptionField = Field(json.getJSONArray("description"))
    private val baseField = Field(json.getJSONArray("base"))
    private val canonicalField = Field(json.getJSONArray("canonical"))
    private val remove = Selector.evaluatorOf(json.policyText("remove"))
    private val fallback = ArticleFallback(json.getJSONObject("fallback"))
    private val roots = json.policyStrings("roots").map(Selector::evaluatorOf)
    private val linkSelector = Selector.evaluatorOf(json.policyText("links"))
    private val leadImages = json.getJSONArray("leadImages").run { List(length()) { LeadImage(getJSONObject(it)) } }
    private val imageSelector = Selector.evaluatorOf(json.policyText("images"))
    private val imageSources = json.policyStrings("imageSources")
    private val minImagePixels = json.get("minImagePixels").policyInt()

    fun extract(document: Document, page: HttpUrl, useSites: Boolean = true): Article {
        if (useSites) for (site in sites) {
            if (site.host != page.host) continue
            if (site.pathDepth >= 0 && site.pathDepth != page.pathSegments.count(String::isNotBlank)) continue
            val root = document.body().selectFirst(site.root) ?: continue
            return article(document, page, site, root)
        }
        return article(document, page)
    }

    private fun article(document: Document, page: HttpUrl, site: SiteRule? = null, siteRoot: Element? = null): Article {
        val siteTitle = site?.title?.read(document, page).orEmpty()
        val siteAuthor = site?.author?.read(document, page).orEmpty()
        val siteDescription = site?.description?.read(document, page).orEmpty()
        if (siteRoot != null && siteRoot !== document.body()) {
            siteRoot.remove()
            document.body().empty().appendChild(siteRoot)
        }
        val title = siteTitle.ifBlank { titleField.read(document, page) }.compact(1024)
        val author = siteAuthor.ifBlank { authorField.read(document, page) }.compact(512)
        val description = siteDescription.ifBlank { descriptionField.read(document, page) }.compact(4096)
        val base = page.resolveLink(baseField.read(document, page)) ?: page
        val canonical = base.resolveLink(canonicalField.read(document, page))?.takeIf { it.host == page.host }

        val candidates = mutableListOf<Element>()
        for (element in document.select(remove)) {
            // Document order: an excluded ancestor is already detached. Still
            // detach excluded descendants so a rescued article stays clean.
            if (site == null && (fallback.hidden.matches(document, element) || element.isJsonLd()) &&
                element.root() === document && !fallback.exclude.matches(document, element)) candidates.add(element)
            element.remove()
        }
        site?.remove?.let { document.select(it).remove() }
        var root = if (site == null) roots.firstNotNullOfOrNull { document.selectFirst(it) } ?: document.body()
            else document.body()
        var text = root.text().ifBlank { description }.utf8Prefix(TEXT_LIMIT).trim()
        if (text.length < fallback.thinChars && candidates.isNotEmpty()) {
            val minimum = text.length + fallback.minGain
            for (container in candidates) {
                if (container.isJsonLd()) continue
                container.filter { node, _ ->
                    if (node !is Element || roots.none { it.matches(container, node) }) return@filter FilterResult.CONTINUE
                    val body = node.text().utf8Prefix(TEXT_LIMIT).trim()
                    if (body.length >= minimum && body.length > text.length) {
                        root = node
                        text = body
                    }
                    // Nested roots cannot contribute more text than this one.
                    FilterResult.SKIP_CHILDREN
                }
            }
            if (text.length < minimum) for (script in candidates) {
                if (!script.isJsonLd()) continue
                val body = jsonLdBody(script)
                if (body.length >= minimum && body.length > text.length) text = body
            }
        }
        val links = linkedSetOf<String>()
        for (anchor in root.selectStream(linkSelector).iterator()) {
            if (anchor.text().isBlank()) continue
            val link = base.resolveLink(anchor.attr("href")) ?: continue
            if (link != page && link != canonical) links.add(link.toString())
            if (links.size == MAX_LINKS) break
        }
        val images = linkedMapOf<HttpUrl, String>()
        fun addImage(src: String, alt: String) {
            val link = base.resolveLink(src) ?: return
            if (!link.isHttps || link.isXSite()) return
            if (link !in images && images.size == MAX_IMAGES) return
            if (images[link].isNullOrBlank()) images[link] = alt.compact(1024)
        }
        for (image in leadImages) addImage(image.url.read(document, page), image.alt.read(document, page))
        for (image in root.selectStream(imageSelector).iterator()) {
            if (image.attr("width").toIntOrNull()?.let { it < minImagePixels } == true ||
                image.attr("height").toIntOrNull()?.let { it < minImagePixels } == true) continue
            val src = imageSources.firstNotNullOfOrNull { image.attr(it).takeIf(String::isNotBlank) } ?: continue
            addImage(src, image.attr("alt"))
            if (images.size == MAX_IMAGES) break
        }
        return Article(title, author, text, description, canonical, links.toList(), images.keys.toList(),
            images.values.filter { it.isNotBlank() }.distinct().joinToString("\n"), site?.extractor ?: extractor)
    }
}

private val rules get() = Runtime.current.extraction

internal fun articleFrom(document: Document, page: HttpUrl): Article = rules.extract(document, page, useSites = false)

internal fun snapshot(document: Document, page: HttpUrl): Article = rules.extract(document, page)

internal fun parseArticle(response: Response): Article? {
    val body = response.body ?: return null
    val type = body.contentType() ?: return null
    val mime = "${type.type}/${type.subtype}"
    if (mime != "text/html" && mime != "application/xhtml+xml") return null
    // Large pages often put megabytes of scripts after the article. Move only the
    // bounded, decompressed prefix into the parser; never read the tail to EOF.
    val source = body.source()
    val truncated = source.request(PAGE_LIMIT + 1L)
    val input = if (truncated) Buffer().apply { write(source.buffer, PAGE_LIMIT.toLong()) }.inputStream()
        else body.byteStream()
    val page = response.request.url
    val article = snapshot(Jsoup.parse(input, type.charset()?.name(), page.toString()), page)
    check(!truncated || article.text.isNotBlank() || article.images.isNotEmpty()) {
        "No text or images in the first 2 MiB of this page. Skip this job to keep just the link."
    }
    return article
}

private data class Capture(val resolved: HttpUrl, val article: Article?)

/** Never fetch X, including when a short URL redirects into it. */
fun extract(context: Context, item: JSONObject): JSONObject {
    val url = item.optString("url").toHttpUrlOrNull() ?: error("Invalid page URL.")
    if (!url.isHttps || url.isXSite()) return JSONObject()
    val fetch = SnapshotFetch()
    val capture = fetch.get(url, { Capture(it, null) }) { response ->
        Capture(response.request.url, parseArticle(response))
    }
    val patch = capture.article?.let { article ->
        if (article.images.isEmpty()) return@let article.patch(item, emptyList())
        val images = SnapshotFetch(timeoutSeconds = 300)
        val dir = mediaDir(context)
        article.patch(item, captureImages(article.images) { images.image(dir, it) })
    } ?: JSONObject()
    if (capture.resolved != url) patch.put("resolvedUrl", capture.resolved.toString())
    return patch
}
