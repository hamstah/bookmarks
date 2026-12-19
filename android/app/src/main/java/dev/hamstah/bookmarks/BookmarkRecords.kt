package dev.hamstah.bookmarks

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.UUID

internal fun bookmarkId(url: String): String = sha256(identity(url).toByteArray())

internal fun domain(url: String): String = url.toHttpUrlOrNull()?.host?.trimEnd('.').orEmpty()

internal fun JSONObject.isXBookmark() = optString("url").toHttpUrlOrNull()?.isXSite() == true ||
    optString("resolvedUrl").toHttpUrlOrNull()?.isXSite() == true

internal fun JSONObject.canCapturePage() = !optBoolean("note") &&
    getString("url").startsWith("https://", ignoreCase = true) && !isXBookmark()

private val spaces = Regex("[\\s\\p{Z}]+")
private val webLinks = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
private val meaningful = Regex("[\\p{L}\\p{N}]")

internal fun String.containsBookmarkText() = isNotBlank() && meaningful.containsMatchIn(replace(webLinks, " "))

private fun label(value: String) = Normalizer.normalize(value.trim().replace(spaces, " "), Normalizer.Form.NFC)
internal fun searchKey(value: String) = label(value).lowercase()

private fun String.clip(size: Int): String {
    if (length <= size) return this
    return substring(0, if (this[size - 1].isHighSurrogate()) size - 1 else size)
}

internal fun JSONObject.revise(): JSONObject = put("version", UUID.randomUUID().toString())

internal fun tombstone(id: String, savedAt: Long): JSONObject = JSONObject()
    .put("id", id).put("savedAt", savedAt).put("deleted", true).revise()

internal fun newBookmark(id: String, url: String): JSONObject = JSONObject()
    .put("id", id).put("url", url).put("savedAt", System.currentTimeMillis()).put("deleted", false)
    .put("title", "").put("author", "").put("notes", "").put("summary", "").put("text", "")
    .put("manualTitle", false).put("manualSummary", false).put("summaryOrigin", "")
    .put("tags", JSONArray()).put("suggestions", JSONArray()).put("dismissed", JSONArray())
    .put("images", JSONArray())

/** Retain user-supplied text independently of a later page snapshot. A bare URL isn't an excerpt. */
internal fun JSONObject.addShare(text: String): Boolean {
    if (text.isBlank() || optString("sharedText").isNotBlank()) return false
    val input = text.utf8Prefix(65536)
    val own = identity(getString("url"))
    val aliases = strings("aliases")
    val other = mutableListOf<String>()
    var supplied = input
    for (url in urls(input)) {
        val link = if (url.length <= 8192) cleanBookmarkUrl(url) else url
        if (identity(link) == own || aliases.isNotEmpty() && bookmarkId(link) in aliases) {
            supplied = supplied.replace(url, "")
        } else if (url.length <= 8192 && other.size < 16) {
            other.add(url)
        }
    }
    supplied = supplied.trim()
    if (supplied.isEmpty()) return false
    put("sharedText", supplied)
    if (other.isNotEmpty() && !has("links")) put("links", JSONArray(other.distinct()))
    if (optString("text").isBlank()) {
        put("text", supplied)
        put("contentHash", sha256(supplied.toByteArray()))
    }
    val excerpt = label(supplied.replace(webLinks, " "))
    if (!optBoolean("manualSummary") && optString("summary").isBlank() && meaningful.containsMatchIn(excerpt)) {
        put("summary", excerpt.clip(280)).put("summaryOrigin", "shared")
    }
    return true
}

private fun JSONObject.labels(key: String) = strings(key).map(::label).filter(String::isNotEmpty)
    .associateByTo(linkedMapOf(), ::searchKey)

// Accepted and dismissed labels are user decisions. Neither can be reintroduced as a suggestion.
internal fun JSONObject.normalizeLabels() {
    val tags = labels("tags")
    val dismissed = labels("dismissed").apply { keys.removeAll(tags.keys) }
    val suggestions = suggestionsFor(strings("suggestions").map(::label), emptyList(),
        tags.values + dismissed.values).associateBy(::searchKey)
    for ((field, values) in listOf("tags" to tags, "dismissed" to dismissed, "suggestions" to suggestions)) {
        require(values.size <= 256 && values.values.all { it.length <= 255 && it.none(Char::isISOControl) }) {
            "Use up to 256 tags of 255 characters each."
        }
        put(field, JSONArray(values.values))
    }
}

internal fun JSONObject.setNoteImages(hashes: List<String>) {
    if (hashes.isEmpty()) remove("noteImages") else put("noteImages", JSONArray(hashes))
}

/** Only apply the edits made since the draft opened. Never write the draft's stale snapshot back. */
internal fun JSONObject.applyDraft(input: JSONObject): Boolean {
    var changed = false
    val original = input.optJSONObject("original")
    val stale = input.has("version") && input.getString("version") != getString("version")
    check(!stale || original != null) { "This bookmark changed. Reopen it before editing." }
    for ((field, limit) in listOf("title" to 1024, "summary" to 4096, "notes" to 65536)) {
        if (!input.has(field)) continue
        val value = input.getString(field)
        val current = optString(field)
        val before = original?.optString(field, current) ?: current
        if (value == before) continue
        val manual = when (field) {
            "title" -> optBoolean("manualTitle")
            "summary" -> optBoolean("manualSummary")
            else -> true
        }
        check(!manual || current == before || current == value) { "The $field changed elsewhere. Reopen the bookmark before editing." }
        require(value.length <= limit) { "The $field is too long (maximum $limit characters)." }
        changed = true
        put(field, value)
        if (field == "title") put("manualTitle", true)
        if (field == "summary") put("manualSummary", true).put("summaryOrigin", "manual")
    }
    if (input.has("unread")) {
        val value = input.getBoolean("unread")
        if (value != optBoolean("unread") && (original == null || value != original.optBoolean("unread"))) {
            put("unread", value)
            changed = true
        }
    }
    if (input.has("noteImages")) {
        val current = strings("noteImages")
        val before = (original ?: this).strings("noteImages")
        val after = input.getJSONArray("noteImages").noteImageIds()
        require(after.size <= NOTE_IMAGE_LIMIT || before.containsAll(after)) { "Attach up to $NOTE_IMAGE_LIMIT pictures." }
        val pictures = mergePictures(current, before, after)
        if (pictures != current) {
            require(pictures.size <= MAX_MERGED_IMAGES) { "Remove some pictures before adding more." }
            setNoteImages(pictures)
            changed = true
        }
    }
    if (optBoolean("note") && changed && (input.has("title") || input.has("notes") || input.has("noteImages"))) {
        require(getString("title").isNotBlank() || getString("notes").isNotBlank() || has("noteImages")) {
            "Enter a title, write a note or attach a picture."
        }
    }
    for (field in listOf("tags", "dismissed", "suggestions")) {
        if (!input.has(field)) continue
        val before = (original ?: this).labels(field)
        val after = input.labels(field)
        if (before == after) continue
        val current = labels(field)
        for (key in before.keys) if (key !in after) current.remove(key)
        // Another editor may have confirmed a variant while this draft was open.
        val existing = if (field == "tags" && stale) current.values.mapTo(HashSet(), ::suggestionKey) else null
        for ((key, value) in after) {
            if (before[key] == value) continue
            if (key !in current && existing != null && !existing.add(suggestionKey(value))) continue
            current[key] = value
        }
        put(field, JSONArray(current.values))
        changed = true
    }
    if (changed) normalizeLabels()
    return changed
}

internal fun JSONObject.applyBatch(action: String, tag: String, replacement: String): Boolean {
    val patch = JSONObject()
    val tags = labels("tags")
    val dismissed = labels("dismissed")
    val key = searchKey(tag)
    when (action) {
        "read", "unread" -> return applyDraft(patch.put("unread", action == "unread"))
        "approve", "dismiss" -> {
            val proposed = suggestionsFor(strings("suggestions"), emptyList(), tags.values + dismissed.values)
            for (value in proposed) (if (action == "approve") tags else dismissed)[searchKey(value)] = value
            patch.put("suggestions", JSONArray())
        }
        "addTag" -> {
            require(key.isNotEmpty()) { "Enter a tag." }
            tags.putIfAbsent(key, label(tag))
        }
        "removeTag", "deleteTag", "renameTag" -> {
            val old = tags.remove(key) ?: return false
            if (action == "renameTag") {
                val next = searchKey(replacement)
                require(next.isNotEmpty()) { "Enter a new tag." }
                tags.putIfAbsent(next, label(replacement))
            }
            if (key !in tags) dismissed[key] = old
        }
        else -> error("Unknown bulk action.")
    }
    return applyDraft(patch.put("tags", JSONArray(tags.values)).put("dismissed", JSONArray(dismissed.values)))
}

// Snapshot fields belong to the page, not to the user's annotations.
internal fun JSONObject.clearSnapshot() {
    for (field in listOf("links", "altText", "canonicalUrl", "extractor", "contentHash")) remove(field)
    put("images", JSONArray()).put("text", "").put("author", "")
    if (!optBoolean("manualTitle")) put("title", "")
    if (!optBoolean("manualSummary")) put("summary", "").put("summaryOrigin", "")
}

internal fun JSONObject.applyResult(kind: String, patch: JSONObject) {
    if (kind == "extract") {
        if (patch.has("extractor")) {
            clearSnapshot()
            remove("resolvedUrl")
        }
        if (patch.has("resolvedUrl")) put("resolvedUrl", patch.getString("resolvedUrl"))
        if (isXBookmark() && patch.optString("extractor") != X_CAPTURE) {
            // A short URL can reveal a restricted destination. Keep only the original share.
            for (field in listOf("author", "images", "links", "altText", "canonicalUrl", "extractor")) remove(field)
            if (!optBoolean("manualTitle")) put("title", "")
            val supplied = optString("sharedText")
            put("text", supplied).put("images", JSONArray()).put("author", "")
            put("contentHash", sha256(supplied.toByteArray()))
            if (!optBoolean("manualSummary") && optString("summaryOrigin") != "shared") {
                put("summary", "").put("summaryOrigin", "")
            }
            put("suggestions", JSONArray())
            put("links", JSONArray(urls(supplied).filter { it.length <= 8192 && it != optString("resolvedUrl") }.take(16)))
            return
        }
        if (!optBoolean("manualTitle") && patch.optString("title").isNotBlank()) put("title", patch.getString("title"))
        for (key in listOf("author", "text", "images", "links", "altText", "canonicalUrl", "contentHash", "extractor")) {
            if (patch.has(key)) put(key, patch.get(key))
        }
    }
    if (!optBoolean("manualSummary") && patch.optString("summary").isNotBlank()) {
        put("summary", patch.getString("summary")).put("summaryOrigin", patch.optString("summaryOrigin", "excerpt"))
    }
    if (patch.has("suggestions")) {
        val pending = strings("suggestions") + patch.strings("suggestions")
        put("suggestions", JSONArray(pending.distinctBy(::suggestionKey).take(256)))
        normalizeLabels()
    }
}

/** Coalesce a resolved short URL into its existing target without dropping user annotations. */
internal fun JSONObject.absorb(source: JSONObject) {
    val notes = mutableListOf(optString("notes"), source.optString("notes"))
    for ((field, flag) in listOf("title" to "manualTitle", "summary" to "manualSummary")) {
        if (!source.optBoolean(flag)) continue
        val value = source.getString(field)
        if (!optBoolean(flag)) {
            put(field, value).put(flag, true)
            if (field == "summary") put("summaryOrigin", "manual")
        } else if (optString(field) != value && value.isNotBlank()) {
            notes.add("Shared $field: $value")
        }
    }
    val combined = notes.filter(String::isNotBlank).distinct().joinToString("\n\n")
    require(combined.length <= 65536) { "Shorten the notes before merging these bookmarks." }
    put("notes", combined)
    if (source.has("noteImages")) {
        val pictures = (strings("noteImages") + source.strings("noteImages")).distinct()
        require(pictures.size <= MAX_MERGED_IMAGES) { "Remove some pictures before merging these bookmarks." }
        setNoteImages(pictures)
    }
    for (field in listOf("tags", "suggestions", "dismissed")) {
        put(field, JSONArray(source.strings(field) + strings(field)))
    }
    if (source.optBoolean("unread")) put("unread", true)
    if (!has("pinboard") && source.has("pinboard")) put("pinboard", source.getString("pinboard"))
    normalizeLabels()
    if (optString("text").isBlank() && source.optString("text").isNotBlank()) {
        for (field in listOf("text", "contentHash", "images", "links", "altText", "extractor", "author")) {
            if (source.has(field)) put(field, source.get(field))
        }
    }
    if (optString("sharedText").isBlank()) put("sharedText", source.optString("sharedText"))
    if (optString("title").isBlank() && !optBoolean("manualTitle")) put("title", source.optString("title"))
    if (optString("summary").isBlank() && !optBoolean("manualSummary")) {
        put("summary", source.optString("summary")).put("summaryOrigin", source.optString("summaryOrigin"))
    }
    val aliases = (strings("aliases") + source.strings("aliases") + source.getString("id")).distinct() - getString("id")
    require(aliases.size <= 128) { "Too many redirects for this bookmark." }
    put("aliases", JSONArray(aliases))
}
