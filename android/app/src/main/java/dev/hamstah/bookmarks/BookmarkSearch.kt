package dev.hamstah.bookmarks

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID

internal inline fun <T> SQLiteConnection.statement(
    sql: String,
    vararg args: Any,
    read: SQLiteStatement.() -> T,
): T = prepare(sql).use { stmt ->
    args.forEachIndexed { index, value ->
        when (value) {
            is String -> stmt.bindText(index + 1, value)
            is Long -> stmt.bindLong(index + 1, value)
            is Double -> stmt.bindDouble(index + 1, value)
            is Int -> stmt.bindLong(index + 1, value.toLong())
            else -> error("Unsupported SQLite parameter")
        }
    }
    stmt.read()
}

private const val PAGE_SIZE = 30
internal const val MAX_CURSOR = 65536
private const val INVALID_CURSOR = "Invalid search cursor."
// title, accepted, author, domain, url, suggested, summary, notes, body, alt text
private const val RELEVANCE = "-bm25(bookmark_fts, 24, 20, 6, 3, 1, 4, 10, 8, 1, 2)"
private val filter = Regex("""(?i)(?<!\S)(tag|site|is|sort):("(?:\\.|[^"\\])*"|[^\s"]+)""")
private val states = mapOf(
    "pending" to "b.pending = 1",
    "unread" to "b.unread = 1",
    "untagged" to "NOT EXISTS (SELECT 1 FROM bookmark_tags t WHERE t.rid = b.rid)",
    "note" to "b.note = 1",
    "offline" to "b.archived = 1",
)
private val escaped = Regex("""\\(["\\])""")
private val token = Regex("""[\p{L}\p{N}][\p{L}\p{N}\p{M}]*""")

// The only FTS syntax is emitted here. Quotes, operators and wildcard characters in input are data.
private class Search(private val query: String) {
    val conditions = mutableListOf("b.deleted = 0")
    val parameters = mutableListOf<Any>()
    val exact: String
    private val match: String
    val fullText get() = match.isNotEmpty()
    val ranked get() = fullText && !alphabetical
    val sortKey get() = if (alphabetical) "b.title_key" else "b.saved_at"
    var alphabetical = false
        private set

    init {
        require(query.length <= 2048) { "Shorten the search to 2048 characters." }
        var filters = 0
        val text = filter.replace(query) { match ->
            val raw = match.groupValues[2].removeSurrounding("\"").replace(escaped) { it.groupValues[1] }
            when (match.groupValues[1].lowercase()) {
                "tag" -> {
                    conditions += "b.rid IN (SELECT rid FROM bookmark_tags WHERE key = ?)"
                    parameters += searchKey(raw)
                }
                "site" -> {
                    val host = domain("https://$raw")
                    conditions += "b.note = 0 AND (b.host = ? OR b.resolved_host = ?)"
                    parameters += host
                    parameters += host
                    if (host.isEmpty()) conditions += "0"
                }
                "is" -> conditions += states[raw.lowercase()] ?: return@replace match.value
                "sort" -> if (raw.equals("alpha", ignoreCase = true)) alphabetical = true else return@replace match.value
            }
            require(++filters <= 16) { "Use at most 16 search filters." }
            " "
        }
        exact = searchKey(text)
        val terms = token.findAll(text).map { "\"${it.value}\"*" }.distinct().take(33).toList()
        require(terms.size <= 32) { "Use at most 32 search terms." }
        match = terms.joinToString(" AND ")
        if (fullText) {
            conditions += "bookmark_fts MATCH ?"
            parameters += match
        } else if (text.isNotBlank()) {
            conditions += "0"
        }
    }

    // Point at the first unseen row, not a row the user may be about to delete.
    // The title comes last so even a title containing a separator round-trips.
    fun cursor(row: SQLiteStatement, generation: String): String {
        val rank = if (ranked) "$generation\n${row.getLong(4)}\n${row.getDouble(5)}\n" else ""
        val key = if (alphabetical) row.getText(1) else row.getLong(1).toString()
        val value = "${sha256(query.toByteArray())}\n${row.getLong(2)}\n$rank$key"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
    }

    fun resume(cursor: String, generation: String): Boolean {
        require(cursor.length <= MAX_CURSOR) { INVALID_CURSOR }
        val count = if (ranked) 6 else 3
        val parts = Base64.getUrlDecoder().decode(cursor).decodeToString().split('\n', limit = count)
        require(parts.size == count && parts[0] == sha256(query.toByteArray())) { INVALID_CURSOR }
        val rid = parts[1].toLongOrNull()
        require(rid != null && rid > 0) { INVALID_CURSOR }
        val key = if (alphabetical) parts.last() else requireNotNull(parts.last().toLongOrNull()) { INVALID_CURSOR }
        if (ranked) {
            val hit = parts[3].toIntOrNull()
            val score = parts[4].toDoubleOrNull()
            require(hit != null && hit in 0..1 && score != null && score.isFinite()) { INVALID_CURSOR }
            // Even unchanged documents can move past the boundary when the corpus changes.
            if (parts[2] != generation) return false
            conditions += "(exact_match, relevance, b.saved_at, b.rid) <= (?, ?, ?, ?)"
            parameters += hit
            parameters += score
        } else {
            val after = if (alphabetical) ">=" else "<="
            conditions += "($sortKey, b.rid) $after (?, ?)"
        }
        parameters += key
        parameters += rid
        return true
    }
}

/** A dedicated WAL reader keeps ranking work off the capture connection. */
internal class BookmarkSearch(private val db: SQLiteConnection) : AutoCloseable {
    private val readerId = UUID.randomUUID()

    fun list(query: String, cursor: String, known: JSONObject?, limit: Int?): JSONObject = synchronized(db) {
        val search = Search(query)
        val size = limit ?: maxOf(PAGE_SIZE, known?.length() ?: 0)
        if (!search.ranked) return page(search, cursor, known, size, "")

        // data_version is local to this reader. Pin its WAL snapshot through the ranked SELECT.
        db.statement("BEGIN") { step() }
        try {
            val version = db.statement("PRAGMA data_version") { check(step()); getLong(0) }
            page(search, cursor, known, size, "$readerId:$version")
        } finally {
            db.statement("END") { step() }
        }
    }

    private fun page(search: Search, cursor: String, known: JSONObject?, limit: Int, generation: String): JSONObject {
        val restart = cursor.isNotEmpty() && !search.resume(cursor, generation)
        val args = search.parameters
        val sql = buildString {
            append("SELECT b.card, ${search.sortKey}, b.rid")
            if (search.fullText) append(", snippet(bookmark_fts, -1, '', '', ' … ', 24)")
            if (search.ranked) {
                append(", (b.title_key = ? OR b.rid IN (SELECT rid FROM bookmark_tags WHERE key = ?)) AS exact_match")
                append(", $RELEVANCE AS relevance")
                args.add(0, search.exact)
                args.add(0, search.exact)
            }
            if (known != null) append(", b.id, b.version")
            append(" FROM bookmarks b")
            if (search.fullText) append(" JOIN bookmark_fts ON bookmark_fts.rowid = b.rid")
            append(" WHERE ").append(search.conditions.joinToString(" AND "))
            append(" ORDER BY ")
            if (search.ranked) append("exact_match DESC, relevance DESC, ")
            append(if (search.alphabetical) "b.title_key, b.rid" else "b.saved_at DESC, b.rid DESC")
            append(" LIMIT ${limit + 1}")
        }
        return db.statement(sql, *args.toTypedArray()) {
            val rows = JSONArray()
            val order = if (known != null) JSONArray() else null
            var next = ""
            while (step()) {
                if (rows.length() == PAGE_SIZE || order?.length() == limit) {
                    next = search.cursor(this, generation)
                    break
                }
                // During web refresh return the ordered window but only materialize
                // new or changed cards, with the same payload bound as regular pages.
                if (known != null) {
                    val id = getText(getColumnCount() - 2)
                    order!!.put(id)
                    if (known.opt(id) == getText(getColumnCount() - 1)) continue
                }
                val card = JSONObject(getText(0))
                card.put("snippet", if (search.fullText) getText(3) else "")
                rows.put(card)
            }
            JSONObject().put("rows", rows).put("next", next).apply {
                if (order != null) put("order", order)
                if (restart) put("restart", true)
            }
        }
    }

    override fun close() = synchronized(db) { db.close() }
}
