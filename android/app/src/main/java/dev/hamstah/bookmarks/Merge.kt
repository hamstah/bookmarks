package dev.hamstah.bookmarks

import org.json.JSONArray
import org.json.JSONObject

/** Never sync a recovery copy: a deletion must still publish only a tombstone. */
internal data class Resolution(val record: JSONObject, val recovery: JSONObject? = null)

internal fun JSONObject.strings(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return List(array.length()) { array.getString(it) }
}

private fun sameContent(a: JSONObject, b: JSONObject): Boolean {
    fun matches(first: JSONObject, second: JSONObject) = first.keys().asSequence().all { key ->
        key == "version" || key == "_rev" || (second.has(key) && first.opt(key).toString() == second.opt(key).toString())
    }
    return matches(a, b) && matches(b, a)
}

// Apply only the remote/editor delta: keep concurrent additions, and don't
// bring back a removed picture simply because it was in an older draft.
internal fun mergePictures(current: List<String>, before: List<String>, after: List<String>): List<String> {
    if (before == after) return current
    if (current == before) return after
    val pictures = current.toMutableSet()
    pictures.removeAll(before - after.toSet())
    pictures.addAll(after - before.toSet())
    return pictures.toList()
}

private val snapshotFields = listOf(
    "text", "author", "images", "links", "altText", "contentHash", "extractor", "canonicalUrl", "resolvedUrl"
)

/**
 * A null base is an independent capture or ZIP import, never evidence that a deletion was seen.
 * Inputs are immutable snapshots. Only a genuinely new combination gets a new edit version.
 */
internal fun reconcile(base: JSONObject?, local: JSONObject?, other: JSONObject): Resolution {
    if (local == null) return Resolution(other)
    val original = base?.getString("version")
    val ours = local.getString("version")
    val theirs = other.getString("version")
    if (ours == theirs) {
        check(sameContent(local, other)) { "A bookmark has inconsistent copies of the same version." }
        return Resolution(local)
    }
    if (base != null && theirs == original) {
        check(sameContent(base, other)) { "A synced bookmark changed without a new edit version." }
        return Resolution(local)
    }
    if (ours == original) return Resolution(other)
    if (local.getBoolean("deleted")) {
        return if (other.getBoolean("deleted")) Resolution(other) else Resolution(local, other)
    }
    if (other.getBoolean("deleted")) return Resolution(other, local)

    val result = JSONObject(local.toString())
    var recovery: JSONObject? = null
    var notes = local.getString("notes")
    fun review(field: String, value: String) {
        val block = "[Review other $field]\n${value.ifEmpty { "(cleared)" }}"
        if (notes.contains(block)) return
        if (notes.length + block.length + 2 <= 65536) {
            notes = if (notes.isEmpty()) block else "$notes\n\n$block"
        } else {
            recovery = other
        }
    }

    fun take(key: String) {
        if (other.has(key)) result.put(key, other.get(key)) else result.remove(key)
    }

    // Preserve user text independently of generated metadata. A blank manual value is an edit.
    val previousNotes = base?.optString("notes").orEmpty()
    val incomingNotes = other.getString("notes")
    if (incomingNotes != notes && incomingNotes != previousNotes) {
        if (notes == previousNotes) notes = incomingNotes else review("notes", incomingNotes)
    }
    for (field in listOf("title", "summary", "sharedText")) {
        val flag = when (field) {
            "title" -> "manualTitle"
            "summary" -> "manualSummary"
            else -> null
        }
        val left = local.optString(field)
        val right = other.optString(field)
        val before = base?.optString(field).orEmpty()
        val manualLeft = flag == null || local.optBoolean(flag)
        val manualRight = flag == null || other.optBoolean(flag)
        val manualBefore = flag == null || base?.optBoolean(flag) == true
        val useOther = when {
            manualLeft != manualRight -> manualRight
            left == right -> false
            left == before && manualLeft == manualBefore -> true
            right == before && manualRight == manualBefore -> false
            manualLeft -> {
                review(if (field == "sharedText") "shared text" else field, right)
                false
            }
            else -> left.isBlank() && right.isNotBlank()
        }
        if (useOther) {
            take(field)
            if (flag != null) take(flag)
            if (field == "summary") take("summaryOrigin")
        }
    }
    result.put("notes", notes)
    if (local.has("noteImages") || other.has("noteImages")) {
        val pictures = mergePictures(local.strings("noteImages"), base?.strings("noteImages").orEmpty(),
            other.strings("noteImages"))
        if (pictures.size > MAX_MERGED_IMAGES) recovery = other
        else result.setNoteImages(pictures)
    }
    if (local.optBoolean("unread") != other.optBoolean("unread")) {
        if (base == null) result.put("unread", true)
        else if (local.optBoolean("unread") == base.optBoolean("unread")) take("unread")
    }
    if (!local.has("pinboard") && other.has("pinboard")) take("pinboard")
    result.put("savedAt", minOf(local.getLong("savedAt"), other.getLong("savedAt")))

    // Snapshot fields must describe the same extraction; never mix a hash with unrelated text.
    fun changed(item: JSONObject) = snapshotFields.any { item.opt(it)?.toString() != base?.opt(it)?.toString() }
    fun richness(item: JSONObject) = item.optString("text").length + (item.optJSONArray("images")?.length() ?: 0) * 1024
    if (changed(other) && (!changed(local) || richness(other) > richness(local))) snapshotFields.forEach(::take)

    // Merge each tag's state against the base, including removals and explicit dismissals.
    val states = listOf("tags", "dismissed", "suggestions")
    fun labels(item: JSONObject?) = buildMap<String, Pair<String, String>> {
        if (item != null) for (state in states) for (label in item.strings(state)) {
            putIfAbsent(searchKey(label), state to label)
        }
    }
    val left = labels(local)
    val right = labels(other)
    val prior = labels(base)
    val merged = states.associateWith { JSONArray() }
    for (key in left.keys + right.keys) {
        val l = left[key]
        val r = right[key]
        val b = prior[key]
        val choice = when {
            l == r -> l
            l == b -> r
            r == b -> l
            l?.first == "tags" -> l
            r?.first == "tags" -> r
            l?.first == "dismissed" -> l
            r?.first == "dismissed" -> r
            else -> l
        } ?: continue
        val array = merged.getValue(choice.first)
        if (array.length() < 256) array.put(choice.second) else recovery = other
    }
    merged.forEach { (field, values) -> result.put(field, values) }
    result.normalizeLabels()
    if (other.has("aliases")) {
        val aliases = (local.strings("aliases") + other.strings("aliases")).distinct()
        if (aliases.size > 128) recovery = other
        result.put("aliases", JSONArray(aliases.take(128)))
    }
    val record = when {
        sameContent(result, other) -> other
        sameContent(result, local) -> local
        else -> result.revise()
    }
    return Resolution(record, recovery)
}
