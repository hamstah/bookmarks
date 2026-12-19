package dev.hamstah.bookmarks

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.jsoup.parser.Parser
import org.jsoup.parser.StreamParser
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

private val collections = setOf("posts", "bookmarks", "notes")

internal fun ImportBatch.json(source: String) {
    JsonReader(StringReader(source)).use { reader ->
        reader.strictness = Strictness.STRICT
        reader.nestingLimit = 16
        when (reader.peek()) {
            JsonToken.BEGIN_ARRAY -> entries(reader, null)
            JsonToken.BEGIN_OBJECT -> entry(reader, null, root = true)
            else -> throw InvalidImport("Expected a Pinboard JSON object or list.")
        }
        if (reader.peek() != JsonToken.END_DOCUMENT) throw InvalidImport("Unexpected data after JSON.")
    }
}

private fun ImportBatch.entries(reader: JsonReader, collection: String?) {
    reader.beginArray()
    while (reader.hasNext()) {
        if (reader.peek() == JsonToken.BEGIN_OBJECT) entry(reader, collection)
        else {
            reader.skipValue()
            fail("Expected a bookmark or note object.")
        }
    }
    reader.endArray()
}

// Stream arrays, including combined {posts:[...],notes:[...]} exports. Limit allocations
// inside *one* entry too: a tiny JSON value repeated millions of times must not build a tree.
private fun ImportBatch.entry(reader: JsonReader, collection: String?, root: Boolean = false) {
    var values = 0
    fun value(): JsonElement {
        if (++values > 2048) throw InvalidImport("Too many fields in a single JSON entry.")
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JsonObject().apply {
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (has(name)) throw InvalidImport("Duplicate JSON field.")
                    add(name, value())
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JsonArray().apply {
                reader.beginArray()
                while (reader.hasNext()) add(value())
                reader.endArray()
            }
            JsonToken.STRING -> JsonPrimitive(reader.nextString())
            else -> JsonParser.parseReader(reader)
        }
    }
    val fields = JsonObject()
    val wrappers = if (root) mutableSetOf<String>() else null
    reader.beginObject()
    while (reader.hasNext()) {
        val name = reader.nextName()
        if (fields.has(name) || wrappers?.contains(name) == true) throw InvalidImport("Duplicate JSON field.")
        if (wrappers != null && name in collections && reader.peek() == JsonToken.BEGIN_ARRAY) {
            wrappers.add(name)
            entries(reader, name)
        } else fields.add(name, value())
    }
    reader.endObject()
    when {
        !wrappers.isNullOrEmpty() -> if (fields.size() > 0) warn("Export-level fields are not imported.")
        collection == "notes" -> add(fields, note = true)
        collection != null -> add(fields, note = false)
        else -> add(fields)
    }
}

private val xmlRoot = Regex("""(?i)<(?:posts?|notes?)\b""")
private val htmlDoctype = Regex("""(?i)<!doctype\s+(?:netscape|html)\b""")

// Expat can continue processing a native chunk after a Java startDTD exception.
// Walk only the prolog, before handing it any bytes. Inside the root a doctype
// cannot be declared, and the same characters in CDATA are just note content.
private fun pinboardXml(source: String): Boolean {
    var pos = 0
    val declared = source.startsWith("<?xml")
    while (true) {
        while (pos < source.length && source[pos].isWhitespace()) pos++
        val end = when {
            source.startsWith("<!--", pos) -> "-->"
            source.startsWith("<?", pos) -> "?>"
            source.startsWith("<!DOCTYPE", pos, ignoreCase = true) -> {
                if (!declared && htmlDoctype.matchesAt(source, pos)) return false
                throw SAXException()
            }
            else -> return declared || xmlRoot.matchesAt(source, pos)
        }
        val close = source.indexOf(end, pos + 2)
        if (close < 0) throw SAXException()
        pos = close + end.length
    }
}

internal fun ImportBatch.markup(source: String) {
    if (pinboardXml(source)) {
        val handler = PinboardXml(this)
        val parser = SAXParserFactory.newInstance().newSAXParser()
        val reader = parser.xmlReader
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        parser.parse(InputSource(StringReader(source)), handler)
    } else html(source)
}

/** v1 posts are attributes; notes have child fields and CDATA text. Some note responses
 * put the title directly in the note, between the metadata and the text element. */
private class PinboardXml(private val batch: ImportBatch) : DefaultHandler2() {
    private var depth = 0
    private var root = ""
    private var entryDepth = 0
    private var fields = JsonObject()
    private val direct = StringBuilder()
    private val content = StringBuilder()

    override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource =
        throw SAXException()

    override fun startElement(uri: String, localName: String, name: String, attributes: Attributes) {
        if (++depth > 16 || attributes.length > 256) throw SAXException()
        if (depth == 1) {
            root = name
            if (name == "posts" || name == "notes") {
                if (attributes.length > 0) batch.warn("Export-level fields are not imported.")
                return
            }
        }
        if (entryDepth == 0) {
            if (depth > 2 || name != "post" && name != "note" || depth == 2 && root != name + "s") throw SAXException()
            entryDepth = depth
            fields = JsonObject()
            direct.clear()
            for (i in 0 until attributes.length) fields.addProperty(attributes.getQName(i), attributes.getValue(i))
        } else if (depth == entryDepth + 1) {
            if (fields.size() >= 256 || fields.has(name)) throw SAXException()
            if (attributes.length > 0) batch.warn("Attributes on nested XML fields are not imported.")
            content.clear()
        } else throw SAXException()
    }

    override fun characters(chars: CharArray, start: Int, length: Int) {
        if (entryDepth != 0) (if (depth == entryDepth) direct else content).append(chars, start, length)
    }

    override fun endElement(uri: String, localName: String, name: String) {
        if (entryDepth > 0) {
            if (depth == entryDepth) {
                if (direct.isNotBlank()) {
                    if (name == "note" && !fields.has("title")) fields.addProperty("title", direct.trim().toString())
                    else batch.warn("Extra XML text outside fields is not imported.")
                }
                batch.add(fields, note = name == "note")
                entryDepth = 0
            } else fields.addProperty(name, content.toString())
        }
        depth--
    }
}

// Netscape files omit </DT> and </DD>. HTML parsing supplies those boundaries; retain a
// link only until its optional following DD. No URL resolution, web view or network loads.
private fun ImportBatch.html(source: String) {
    if (source.count { it == '<' } > 250_000) throw InvalidImport("Too many HTML tags. Split the file.")
    // Browser exports and Pinboard both use Netscape HTML. A Pinboard export
    // carries per-link attributes; keep the entire archive offline in that case.
    capturePages = source.startsWith("<!DOCTYPE NETSCAPE", ignoreCase = true)
    val folders = mutableListOf("")
    var pending: JsonObject? = null
    fun flush() {
        pending?.let { add(it, folders.last(), note = false) }
        pending = null
    }
    StreamParser(Parser.htmlParser()).use { parser ->
        for (element in parser.parse(source, "").iterator()) {
            when (element.normalName()) {
                "h3" -> {
                    flush()
                    val name = element.text().trim()
                    val path = if (folders.last().isEmpty()) name else folders.last() + " / " + name
                    if (folders.size > 64 || path.length > 1024) throw InvalidImport("Folder path too long or deeply nested.")
                    folders.add(path)
                }
                "dl" -> {
                    flush()
                    if (folders.size > 1) folders.removeAt(folders.lastIndex)
                    element.remove()
                }
                "a" -> {
                    if (element.parent()?.normalName() != "dt" && element.closest("dd") != null) continue
                    flush()
                    val fields = JsonObject()
                    for (attribute in element.attributes()) {
                        when (attribute.key) {
                            "icon", "icon_uri" -> warn("Bookmark icons are not imported.")
                            "title" -> warn("Link tooltips are not imported.")
                            else -> fields.addProperty(attribute.key, attribute.value)
                        }
                    }
                    if (fields.has("private") || fields.has("shared") || fields.has("toread") || fields.has("tags")) {
                        capturePages = false
                    }
                    fields.addProperty("title", element.wholeText().trim())
                    pending = fields
                }
                "dd" -> {
                    pending?.addProperty("extended", element.wholeText().trim())
                    flush()
                    element.remove()
                }
                "dt" -> element.remove()
            }
        }
    }
    flush()
}
