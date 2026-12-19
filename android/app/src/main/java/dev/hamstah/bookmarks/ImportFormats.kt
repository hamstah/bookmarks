package dev.hamstah.bookmarks

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.json.JSONArray
import org.json.JSONObject
import org.xml.sax.SAXException
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

internal data class ImportRow(val item: JSONObject, val folder: String = "")
internal data class ImportData(
    val rows: List<ImportRow>, val failures: List<String>, val warnings: List<String>, val capturePages: Boolean = false
)

private const val MAX_ENTRIES = 20_000
private val webLink = Regex("""(?i)https?://[^\s<>"“”]*""")
private val address = Regex("""(?i)https?://[^/\\?#\s<>"“”][^\s<>"“”]*""")
private val savedDates = listOf("time", "created_at", "created", "add_date")
private val unsupportedLink = Regex("""(?i)^(?:[a-z][a-z0-9+.-]*://|javascript:|data:|file:|mailto:|about:)""")
private val tagSeparator = Regex("""[,\s\p{Z}]+""")
private val dateTime = DateTimeFormatter.ISO_DATE_TIME.withZone(ZoneOffset.UTC)
private val secretField = Regex("(?i)token|password|passwd|secret|credential|cookie|session|api[_-]?key|^auth(?:orization)?$|^post_data$")
private val secretValue = Regex("""(?i)(?:auth_token|access_token|api_key)=|feeds\.pinboard\.in/\w+/secret:|\bbearer\s+\S+|https?://[^/?#\s]+@""")
private val fieldName = Regex("[a-zA-Z][a-zA-Z0-9_-]{0,40}")

internal class InvalidImport(message: String) : Exception(message)

/** A syntactically corrupt or excessive document is never offered as a partial import. */
internal fun parseImport(text: String): ImportData {
    fun failed(message: String) = ImportData(emptyList(), listOf(message), emptyList())
    if (text.length > 16 * 1024 * 1024) return failed("Split the import into files of 16 MiB or less.")
    val source = text.trimStart { it.isWhitespace() || it == '\uFEFF' }
    val batch = ImportBatch()
    return try {
        when {
            source.startsWith('{') || source.startsWith('[') && !listMarker.matchesAt(source, 0) -> batch.json(source)
            source.startsWith('<') && !webLink.matchesAt(source, 1) -> batch.markup(source)
            else -> batch.links(source)
        }
        batch.result()
    } catch (e: InvalidImport) {
        failed(e.message!!)
    } catch (_: IOException) {
        failed("Invalid JSON. Check the export for incomplete or deeply nested data.")
    } catch (_: SAXException) {
        failed("Invalid Pinboard XML. Use an export without document type or entity declarations.")
    }
}

internal class ImportBatch {
    var capturePages = false
    private val rows = mutableListOf<ImportRow>()
    private val failures = mutableListOf<String>()
    private val warnings = linkedSetOf<String>()
    private val index get() = rows.size + failures.size + 1

    fun result(): ImportData {
        if (index == 1) fail("No bookmarks or full notes found.")
        return ImportData(rows, failures, warnings.toList(), capturePages)
    }

    fun warn(message: String) {
        if (warnings.size < 32) warnings.add(message) else if (message !in warnings) warnings.add("More unsupported fields found.")
    }

    private fun checkSize() {
        if (index > MAX_ENTRIES) throw InvalidImport("Split the import into batches of up to 20,000 entries.")
    }

    fun fail(reason: String) {
        checkSize()
        failures.add("Entry $index: $reason")
    }

    fun add(fields: JsonObject, folder: String = "", note: Boolean = !fields.has("href") && !fields.has("url") && fields.has("id")) {
        checkSize()
        try {
            rows.add(ImportRow(convert(fields, note), folder))
        } catch (e: IllegalArgumentException) {
            fail(e.message ?: "Invalid entry.")
        }
    }

    // Pinboard v1 calls the title 'description' and the annotation 'extended'. Consume
    // only fields mapped to the record; keep the rest separate from portable app state.
    private fun convert(fields: JsonObject, note: Boolean): JSONObject {
        val url: String
        val title: String
        val body: String
        if (note) {
            val id = fields.get("id")?.takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString.orEmpty()
            require(id.isNotBlank() && id.length <= 255 && id.validUnicode() && !secretValue.containsMatchIn(id)) {
                "A full note needs a stable Pinboard ID."
            }
            url = "https://notes.invalid/" + sha256(id.toByteArray())
            title = fields.text("title").orEmpty()
            body = fields.text("text") ?: fields.text("body") ?: fields.text("note")
                ?: throw IllegalArgumentException("Missing note body. Import notes/ID, not the notes/list index.")
        } else {
            val raw = (fields.text("href") ?: fields.text("url")).orEmpty().trim()
            require(raw.length <= 8192 && address.matches(raw) &&
                raw.none(Char::isISOControl) && raw.validUnicode() && !secretValue.containsMatchIn(raw)) {
                "Use a valid HTTP or HTTPS link without credentials (up to 8,192 characters)."
            }
            url = cleanBookmarkUrl(raw)
            title = fields.text("title") ?: fields.text("description").orEmpty()
            body = fields.text("extended") ?: fields.text("desc") ?: fields.text("description").orEmpty()
        }
        require(title.length <= 1024 && title.validUnicode()) { "Invalid title or longer than 1,024 characters." }
        require(body.length <= 65536 && body.validUnicode()) { "Invalid note or longer than 65,536 characters." }
        val item = newBookmark(bookmarkId(url), url).revise()
            .put("title", title).put("manualTitle", title.isNotBlank()).put("notes", body)
        if (note) item.put("note", true)
        item.put("unread", fields.flag("toread") ?: fields.flag("unread") ?: false)
        val tags = fields.remove("tags") ?: fields.remove("tag")
        if (tags != null && !tags.isJsonNull) {
            val values = when {
                tags.isJsonArray -> tags.asJsonArray.asSequence().map { it.string() }
                else -> tagSeparator.splitToSequence(tags.string())
            }
            val labels = JSONArray()
            for (value in values) if (value.isNotBlank()) {
                require(labels.length() < 256 && value.length <= 255 && value.validUnicode()) {
                    "Use up to 256 tags of 255 characters each."
                }
                labels.put(value)
            }
            item.put("tags", labels)
            item.normalizeLabels()
        }
        val date = savedDates.firstOrNull(fields::has)
        if (date != null) {
            val raw = fields.get(date)
            val millis = if (raw.isJsonPrimitive) timestamp(raw.asString) else null
            if (millis != null && millis >= 0) {
                item.put("savedAt", millis)
                fields.remove(date)
            } else warn("Invalid or pre-1970 dates kept as metadata. Using import time instead.")
        }
        if (fields.size() > 0) {
            stripSecrets(fields, 65536)
            for (name in fields.keySet()) if (name !in knownMetadata) {
                warn(if (name.matches(fieldName)) "Kept extra field as metadata: $name." else "Kept extra fields as metadata.")
            }
            if (fields.size() > 0) {
                val extra = fields.toString()
                require(extra.length <= 65536 && extra.validUnicode()) { "Invalid metadata or longer than 65,536 characters." }
                item.put("pinboard", extra)
            }
        }
        return item
    }

    // Reject oversized metadata before serializing it. Escaping may further increase the size.
    private fun stripSecrets(value: JsonElement, remaining: Int): Int {
        var left = remaining
        if (value.isJsonObject) {
            val entries = value.asJsonObject.entrySet().iterator()
            while (entries.hasNext()) {
                val (name, child) = entries.next()
                if (secretField.containsMatchIn(name) || secretValue.containsMatchIn(name) || child.secret()) {
                    entries.remove()
                    warn("Credential fields omitted.")
                } else left = stripSecrets(child, left - name.length)
            }
        } else if (value.isJsonArray) {
            val entries = value.asJsonArray.iterator()
            while (entries.hasNext()) {
                val child = entries.next()
                if (child.secret()) {
                    entries.remove()
                    warn("Credential fields omitted.")
                } else left = stripSecrets(child, left)
            }
        } else if (value.isJsonPrimitive) left -= value.asString.length
        require(left >= 0) { "Metadata longer than 65,536 characters." }
        return left
    }

    private fun JsonElement.secret() = isJsonPrimitive && secretValue.containsMatchIn(asString)
}

private val knownMetadata = setOf("id", "hash", "meta", "others", "length", "updated_at", "updated", "last_modified", "last_visit", "shared", "private")

private fun JsonElement.string(): String {
    require(isJsonPrimitive && asJsonPrimitive.isString) { "Expected text, not another type." }
    return asString
}

private fun JsonObject.text(name: String) = remove(name)?.takeUnless { it.isJsonNull }?.string()

private fun JsonObject.flag(name: String): Boolean? {
    val value = remove(name)?.takeUnless { it.isJsonNull } ?: return null
    return when (value.takeIf { it.isJsonPrimitive }?.asString?.lowercase()) {
        "yes", "1", "true" -> true
        "no", "0", "false" -> false
        else -> throw IllegalArgumentException("Invalid $name flag.")
    }
}

// v1 note dates omit a zone. Pinboard timestamps are UTC; Netscape ADD_DATE is epoch seconds.
private fun timestamp(value: String): Long? {
    val epoch = value.toLongOrNull()
    if (epoch != null) return when (epoch) {
        in 0..9_999_999_999L -> epoch * 1000
        in 10_000_000_000L..253402300799999L -> epoch
        else -> null
    }
    if (value.length !in 16..40) return null
    return try {
        Instant.from(dateTime.parse(value.replace(' ', 'T'))).toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    } catch (_: ArithmeticException) {
        null
    }
}

// Gson accepts unpaired surrogate escapes, which would otherwise be replaced on UTF-8 export.
private fun String.validUnicode(): Boolean {
    var i = 0
    while (i < length) {
        val point = codePointAt(i)
        if (point in 0xd800..0xdfff) return false
        i += Character.charCount(point)
    }
    return true
}

private fun ImportBatch.links(source: String) {
    capturePages = true
    var pending = ""
    fun orphan() {
        if (pending.isNotEmpty()) fail("Text without a link.")
        pending = ""
    }
    for (raw in source.lineSequence()) {
        val line = raw.trim().replaceFirst(listMarker, "")
        if (line.isBlank()) continue
        val first = webLink.find(line)
        if (first?.range?.first != 0 && unsupportedLink.containsMatchIn(line)) {
            pending = ""
            fail("Only HTTP and HTTPS links are supported.")
            continue
        }
        if (first == null) {
            orphan()
            pending = line
            continue
        }
        val second = first.next()
        val inline = if (second == null && first.value != line) {
            val before = line.substring(0, first.range.first).trimEnd { it.isWhitespace() || it in "–—-|:(<" }
            val after = line.substring(first.range.last + 1).trimStart { it.isWhitespace() || it in "–—-|:)>" }
            "$before $after".trim()
        } else ""
        if (inline.isNotBlank() || second != null) orphan()
        val title = inline.ifBlank { pending }
        pending = ""
        var match: MatchResult? = first
        while (match != null) {
            val link = match.value
            val url = if (link.length <= 8192 && link != line) urls(link).firstOrNull() ?: link else link
            add(JsonObject().apply {
                addProperty("href", url)
                if (title.isNotBlank()) addProperty("title", title)
            })
            match = if (match === first) second else match.next()
        }
    }
    orphan()
}
