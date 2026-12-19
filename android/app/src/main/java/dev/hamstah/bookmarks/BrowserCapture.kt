package dev.hamstah.bookmarks

import android.content.Context
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal const val X_CAPTURE = "x-browser-v1"

internal fun sameCapturePage(original: HttpUrl, page: HttpUrl): Boolean {
    if (!original.isHttps || !page.isHttps || original.port != page.port ||
        original.host != page.host || original.encodedPath != page.encodedPath ||
        original.encodedFragment != page.encodedFragment) return false
    if (original.encodedQuery == page.encodedQuery) return true
    // Keep repeated keys, ordering, flags and encoded bytes. Strip only the
    // tracking keys used when adding bookmarks, never an entire query.
    return try {
        cleanBookmarkUrl(original.toString()).toHttpUrl().encodedQuery ==
            cleanBookmarkUrl(page.toString()).toHttpUrl().encodedQuery
    } catch (_: IllegalArgumentException) {
        false
    }
}

// Only the server's current upload batch can authorize a content reference.
internal class BrowserCapture(input: JSONObject, private val uploads: CaptureUploads? = null) {
    val page: HttpUrl
    val article: Article
    private val uploaded = mutableMapOf<HttpUrl, String>()

    init {
        val address = input.text("url", 8192)
        require(uploads == null || uploads.page == address) { "Capture page changed." }
        page = requireNotNull(address.toHttpUrlOrNull()) { "Invalid page address." }
        validateFetchUrl(page)
        val post = page.isXPost()
        require(post || !page.isXSite()) { "Open an X post to capture it." }
        val links = input.array("links", 16)
        val urls = buildList {
            for (i in 0 until links.length()) {
                val url = text(links.opt(i), "link", 8192).toHttpUrlOrNull() ?: continue
                if (url.username.isEmpty() && url.password.isEmpty() && url != page && url.toString().length <= 8192) add(url.toString())
            }
        }
        val images = input.array("images", if (post) SNAPSHOT_IMAGE_LIMIT else 4)
        val candidates = linkedMapOf<HttpUrl, String>()
        for (i in 0 until images.length()) {
            val image = requireNotNull(images.optJSONObject(i)) { "Invalid image." }
            val url = image.text("url", 8192).toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.username.isEmpty() && it.password.isEmpty()
            }
            if (post) require(url != null && url.host.endsWith(".twimg.com")) { "Invalid X media address." }
            else if (url == null || url.isXSite()) continue
            require(!image.has("jpeg")) { "Update the Chrome extension to upload original pictures." }
            if (post || image.has("hash")) {
                val hash = image.text("hash", 64)
                require(uploads?.has(hash) == true) { "Upload this picture before saving." }
                uploaded[url] = hash
            }
            candidates[url] = image.text("alt", 1024).trim()
        }
        val canonical = if (input.has("canonical")) input.text("canonical", 8192).toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.host == page.host && it.username.isEmpty() && it.password.isEmpty() && it.toString().length <= 8192
        } else null
        val description = input.text("description", 4096).trim()
        article = Article(input.text("title", 1024).trim(), input.text("author", 512).trim(),
            input.text("text", 65536).trim().ifBlank { description }.utf8Prefix(65536), description,
            canonical, urls.distinct(), candidates.keys.toList(), candidates.values.joinToString("\n").utf8Prefix(8192).trimEnd(),
            if (post) X_CAPTURE else "browser-v1")
    }

    fun save(db: Library, context: Context?, target: String? = null, job: Long? = null,
             proxy: CaptureProxy? = null): String = withCaptureMedia {
        val url = cleanBookmarkUrl(page.toString())
        val post = article.extractor == X_CAPTURE
        require(!post || target == null) { "Capture X posts from the Chrome extension." }
        val requested = if (post) null else target ?: db.parkedCaptureId(page)
        val key = requested ?: bookmarkId(url)
        val existing = if (requested == null) db.getForDisplay(key) else
            checkNotNull(db.get(requested)) { "Bookmark no longer available." }
        // Only a previously reconciled alias can legitimately have another URL.
        val explicit = requested != null || existing?.getString("id") == key
        val queue = if (existing == null) 0L else {
            db.requireCapturePage(existing, url, explicit, job, post)
        }
        // Never hold the database lock while reading images. A deleted bookmark must
        // not be recreated if the user removes it during capture.
        uploads?.publish(uploaded.values)
        val dir = if (!post && context != null && article.images.size > uploaded.size) mediaDir(context) else null
        val fetch = if (dir != null && proxy == null) SnapshotFetch(timeoutSeconds = 300) else null
        val hashes = captureImages(article.images) { image ->
            uploaded[image] ?: when {
                dir == null -> null
                proxy != null -> proxy.image(image, page, dir)
                else -> fetch!!.image(dir, image)
            }
        }
        require(article.text.isNotBlank() || hashes.isNotEmpty()) { "No article text or images found. Finish loading the page and try again." }
        val id = db.saveRendered(existing?.getString("id"), url, article, hashes, explicit, queue)
        changed()
        if (context != null) {
            if (db.hasJobs("enrich")) enqueue(context, "enrich")
            scheduleSync(context)
        }
        id
    }
}
