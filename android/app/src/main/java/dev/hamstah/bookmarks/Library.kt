package dev.hamstah.bookmarks

import android.content.Context
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun SQLiteConnection.execute(sql: String, vararg args: Any) {
    statement(sql, *args) { step() }
}

internal fun SQLiteConnection.number(sql: String, vararg args: Any) = statement(sql, *args) {
    check(step())
    getLong(0)
}

internal fun SQLiteConnection.document(sql: String, id: String) = statement(sql, id) {
    if (step()) JSONObject(getText(0)) else null
}

// Nonnegative availability is an automatic retry time. Parked captures are
// outside the scheduler's indexed time range, even after "Retry all".
internal const val BROWSER_CAPTURE = -1L

/**
 * One writer per application. The portable document is authoritative; cards, tags, aliases and
 * FTS are disposable projections, maintained in the same transaction. No network or model calls
 * run under either connection's lock.
 */
class Library internal constructor(file: File, private val media: File = File(file.parentFile, "media")) : AutoCloseable {
    constructor(context: Context) : this(context.getDatabasePath("bookmarks.db"), mediaDir(context))

    private val db: SQLiteConnection
    private val path = file.absolutePath
    private val reader = lazy { BookmarkSearch(BundledSQLiteDriver().open(path)) }
    private val statusReader = lazy {
        BundledSQLiteDriver().open(path).also { it.statement("PRAGMA query_only = ON") { step() } }
    }
    private val identities: BookmarkIdentity
    private val syncState: SyncState

    init {
        file.parentFile?.mkdirs()
        db = BundledSQLiteDriver().open(file.absolutePath)
        try {
            identities = BookmarkIdentity(db, ::get, ::store)
            syncState = SyncState(db)
            db.execute("PRAGMA busy_timeout = 5000")
            db.execute("PRAGMA journal_mode = WAL")
            db.execute("PRAGMA synchronous = FULL")
            db.execute("PRAGMA foreign_keys = ON")
            transaction {
                val version = db.number("PRAGMA user_version")
                when (version) {
                    0L -> { createSchema(); addLibraryFilters() }
                    1L -> addLibraryFilters()
                    2L -> {
                        db.execute("DROP INDEX by_shared")
                        db.execute("ALTER TABLE bookmarks DROP COLUMN shared")
                    }
                    3L, 4L, 5L, 6L, 7L, 8L -> Unit
                    else -> error("This library requires a newer version of Bookmarks.")
                }
                if (version < 4) {
                    db.execute("CREATE TABLE sync_outbox(rid INTEGER PRIMARY KEY REFERENCES bookmarks)")
                    db.execute("""INSERT INTO sync_outbox SELECT b.rid FROM bookmarks b
                        WHERE NOT EXISTS (SELECT 1 FROM sync_state s WHERE s.id = b.id AND s.version = b.version)""")
                }
                if (version < 5) {
                    db.execute("ALTER TABLE jobs ADD COLUMN failure TEXT NOT NULL DEFAULT ''")
                }
                if (version == 5L) {
                    db.execute("""UPDATE jobs SET available = ? WHERE kind = 'extract' AND available > 0
                        AND failure = 'Website returned HTTP 403.'""", BROWSER_CAPTURE)
                }
                if (version < 7) {
                    db.execute("ALTER TABLE jobs ADD COLUMN destination TEXT NOT NULL DEFAULT ''")
                    db.execute("CREATE TABLE sync_missing(id TEXT PRIMARY KEY) WITHOUT ROWID")
                    db.execute("CREATE INDEX picture_projections ON sync_state(id) WHERE version GLOB 'pictures-v2:*'")
                    db.execute("CREATE TABLE identity_policy(version TEXT NOT NULL)")
                }
                if (version < 8) {
                    // A v7 classifier bit cannot prove which input the primary stage processed.
                    if (version == 7L) db.execute("ALTER TABLE jobs DROP COLUMN classifier")
                    db.execute("ALTER TABLE jobs ADD COLUMN generation TEXT NOT NULL DEFAULT ''")
                    db.execute("ALTER TABLE sync_missing ADD COLUMN manifest TEXT NOT NULL DEFAULT ''")
                    db.execute("CREATE INDEX missing_manifests ON sync_missing(manifest) WHERE manifest != ''")
                    db.execute("CREATE TABLE sync_seen(id TEXT PRIMARY KEY) WITHOUT ROWID")
                    db.execute("PRAGMA user_version = 8")
                }
                db.execute("CREATE INDEX IF NOT EXISTS snapshot_projections ON sync_state(id) WHERE version GLOB '$SNAPSHOT_POINTER*'")
            }
        } catch (e: Exception) {
            db.close()
            throw e
        }
    }

    private fun createSchema() {
        db.execute("""CREATE TABLE bookmarks(
            rid INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, version TEXT NOT NULL,
            deleted INTEGER NOT NULL, saved_at INTEGER NOT NULL, host TEXT NOT NULL,
            resolved_host TEXT NOT NULL, title_key TEXT NOT NULL, restricted INTEGER NOT NULL,
            has_text INTEGER NOT NULL, card TEXT NOT NULL, data TEXT NOT NULL)""")
        db.execute("CREATE INDEX recent ON bookmarks(saved_at DESC, rid DESC) WHERE deleted = 0")
        db.execute("CREATE INDEX site ON bookmarks(host) WHERE deleted = 0")
        db.execute("CREATE INDEX resolved_site ON bookmarks(resolved_host) WHERE deleted = 0")
        db.execute("""CREATE TABLE bookmark_tags(
            rid INTEGER REFERENCES bookmarks, key TEXT NOT NULL, label TEXT NOT NULL,
            PRIMARY KEY(rid, key)) WITHOUT ROWID""")
        db.execute("CREATE INDEX tag ON bookmark_tags(key, rid)")
        db.execute("""CREATE TABLE aliases(
            rid INTEGER REFERENCES bookmarks, key TEXT NOT NULL, PRIMARY KEY(rid, key)) WITHOUT ROWID""")
        db.execute("CREATE INDEX by_alias ON aliases(key)")
        db.execute("""CREATE VIRTUAL TABLE bookmark_fts USING fts5(
            title, tags, author, domain, url, suggested, summary, notes, body, alt,
            tokenize = 'unicode61 remove_diacritics 2', prefix = '2 3')""")
        db.execute("""CREATE TABLE jobs(
            queue INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, id TEXT REFERENCES bookmarks(id),
            version TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, available INTEGER NOT NULL DEFAULT 0,
            UNIQUE(id, kind))""")
        db.execute("CREATE INDEX ready ON jobs(kind, available, queue)")
        db.execute("CREATE TABLE sync_state(id TEXT PRIMARY KEY, version TEXT NOT NULL, data TEXT NOT NULL) WITHOUT ROWID")
    }

    private fun addLibraryFilters() {
        for (field in listOf("note", "unread", "archived", "pending")) {
            db.execute("ALTER TABLE bookmarks ADD COLUMN $field INTEGER NOT NULL DEFAULT 0")
            db.execute("CREATE INDEX by_$field ON bookmarks(saved_at DESC, rid DESC) WHERE deleted = 0 AND $field = 1")
        }
        // Only projections change. Keep portable documents, versions and sync bases byte-for-byte.
        db.execute("""UPDATE bookmarks SET
            pending = json_array_length(data, '$.suggestions') > 0,
            archived = has_text OR json_array_length(data, '$.images') > 0,
            title_key = CASE WHEN title_key = '' THEN lower(json_extract(data, '$.url')) ELSE title_key END,
            card = json_set(card, '$.suggestions', json_extract(data, '$.suggestions'),
                '$.archived', json(CASE WHEN has_text OR json_array_length(data, '$.images') > 0 THEN 'true' ELSE 'false' END))
            WHERE deleted = 0""")
        db.execute("CREATE INDEX alphabetical ON bookmarks(title_key, rid) WHERE deleted = 0")
    }

    private inline fun <T> transaction(action: () -> T): T = synchronized(db) {
        db.execute("BEGIN IMMEDIATE")
        try {
            val result = action()
            db.execute("COMMIT")
            result
        } catch (failure: Throwable) {
            identities.invalidate()
            // SQLITE_FULL and some I/O errors can roll back the transaction themselves.
            try {
                db.execute("ROLLBACK")
            } catch (rollback: SQLiteException) {
                failure.addSuppressed(rollback)
            }
            throw failure
        }
    }

    fun get(id: String): JSONObject? = synchronized(db) { db.document("SELECT data FROM bookmarks WHERE id = ?", id) }

    fun getForDisplay(id: String): JSONObject? = synchronized(db) { identities.owner(id) }

    internal fun displayVersion(id: String): String? = synchronized(db) { identities.displayVersion(id) }

    fun list(query: String, cursor: String, known: JSONObject? = null, limit: Int? = null): JSONObject =
        reader.value.list(query, cursor, known, limit)

    fun tags(): List<String> = synchronized(db) {
        db.statement("SELECT min(label) FROM bookmark_tags GROUP BY key ORDER BY count(*) DESC, key") {
            buildList { while (step()) add(getText(0)) }
        }
    }

    fun tagList(): JSONArray = synchronized(db) {
        db.statement("SELECT min(label), count(*) FROM bookmark_tags GROUP BY key ORDER BY key") {
            val rows = JSONArray()
            while (step()) rows.put(JSONObject().put("label", getText(0)).put("count", getLong(1)))
            rows
        }
    }

    // Compare one tag at a time. Two repeatedly shared companion tags are a
    // local signal even for names outside the built-in synonym vocabulary.
    internal fun mergeTargets(label: String): JSONArray {
        val key = searchKey(label)
        val related = synchronized(db) {
            db.statement("""WITH neighbors AS (
                SELECT b.key FROM bookmark_tags a JOIN bookmark_tags b USING(rid)
                WHERE a.key = ? AND b.key != a.key GROUP BY b.key HAVING count(*) >= 2
                ORDER BY count(*) DESC, b.key LIMIT 8
            ), pairs AS (
                SELECT c.key, n.key AS neighbor FROM neighbors n JOIN bookmark_tags b ON b.key = n.key
                JOIN bookmark_tags c ON c.rid = b.rid AND c.key != n.key
                GROUP BY c.key, n.key HAVING count(*) >= 2
            ) SELECT key FROM pairs GROUP BY key HAVING count(*) >= 2""", key) {
                buildSet { while (step()) add(getText(0)) }
            }
        }
        val source = suggestionKey(label)
        val tags = tagList()
        val suggested = mutableListOf<JSONObject>()
        val other = mutableListOf<JSONObject>()
        for (i in 0 until tags.length()) {
            val row = tags.getJSONObject(i)
            val name = row.getString("label")
            val target = searchKey(name)
            if (target == key) continue
            val reason = mergeReason(source, suggestionKey(name)) ?: if (target in related) "Shared topics" else null
            if (reason == null) other.add(row) else suggested.add(row.put("reason", reason))
        }
        suggested.sortWith(compareBy<JSONObject> { it.getString("reason") == "Shared topics" }
            .thenByDescending { it.getInt("count") })
        return JSONArray(suggested).also { result -> other.forEach { result.put(it) } }
    }

    fun createNote(title: String, body: String, unread: Boolean, noteImages: List<String> = emptyList()): String {
        require(title.isNotBlank() && (body.isNotBlank() || noteImages.isNotEmpty())) {
            "Enter a title and add text or a picture."
        }
        val url = "https://notes.invalid/${java.util.UUID.randomUUID()}"
        val id = bookmarkId(url)
        val note = newBookmark(id, url).put("note", true)
        val draft = JSONObject().put("title", title.trim()).put("notes", body).put("unread", unread)
        if (noteImages.isNotEmpty()) draft.put("noteImages", JSONArray(noteImages))
        note.applyDraft(draft)
        transaction { storeDraft(note) }
        return id
    }

    fun capture(
        url: String, text: String, imported: Boolean = false, unread: Boolean = false,
        notes: String = "", noteImages: List<String> = emptyList(),
    ): JSONObject {
        val clean = cleanBookmarkUrl(url)
        val id = bookmarkId(clean)
        return transaction {
            val direct = get(id)
            if (imported && direct?.getBoolean("deleted") == true) return@transaction direct.put("duplicate", true)
            val existing = direct?.takeUnless { it.getBoolean("deleted") } ?: identities.alias(id)
            val item = existing ?: newBookmark(id, clean).put("unread", unread)
            if (existing?.optBoolean("note") == true) {
                require(notes.isBlank() && noteImages.isEmpty()) { "That URL belongs to a standalone note." }
                return@transaction existing.put("duplicate", true)
            }
            val added = !imported && item.addShare(text)
            val annotated = if (notes.isNotBlank() || noteImages.isNotEmpty()) {
                val draft = JSONObject()
                if (notes.isNotBlank()) {
                    val previous = item.getString("notes")
                    draft.put("notes", if (previous.isBlank() || previous == notes) notes else "$previous\n\n$notes")
                }
                if (noteImages.isNotEmpty()) draft.put("noteImages", JSONArray(item.strings("noteImages") + noteImages))
                item.applyDraft(draft)
            } else false
            if (existing == null || added || annotated) {
                storeDraft(item)
                if (existing == null && item.canCapturePage()) queue("extract", item)
                if (added && item.optString("text").containsBookmarkText()) queue("enrich", item)
            }
            item.put("duplicate", existing != null)
        }
    }

    fun edit(input: JSONObject): String = transaction {
        val id = input.getString("id")
        val item = get(id)
        check(item != null && !item.getBoolean("deleted")) { "This bookmark was removed. Reopen the library." }
        val changed = item.applyDraft(input)
        val current = item.getString("url")
        val original = input.optJSONObject("original")?.optString("url", current) ?: current
        val requested = if (input.has("url")) input.getString("url").trim() else original
        if (requested == original) {
            if (changed) storeDraft(item)
            return@transaction id
        }
        require(!item.optBoolean("note")) { "Notes do not have an editable URL." }
        val url = cleanBookmarkUrl(requested)
        check(current == original || current == url) { "The URL changed elsewhere. Reopen the bookmark before editing." }
        val next = bookmarkId(url)
        if (next != id) {
            val owner = getForDisplay(next)
            require(owner == null || owner.getString("id") == id) { "That URL is already bookmarked." }
            // IDs are derived from URLs. Move the document and retire its old
            // sync key atomically; results from jobs under the old ID are stale.
            store(tombstone(id, item.getLong("savedAt")))
            item.clearSnapshot()
            item.put("id", next).put("suggestions", JSONArray())
            item.remove("aliases")
            item.remove("resolvedUrl")
            item.remove("sharedText")
            storeDraft(item.put("url", url))
            if (item.canCapturePage()) queue("extract", item)
        } else if (changed || url != current) storeDraft(item.put("url", url))
        next
    }

    fun capturePage(id: String) = transaction {
        val item = get(id)
        require(item != null && !item.getBoolean("deleted") && item.canCapturePage()) {
            "Only HTTPS web pages outside X can be captured."
        }
        queue("extract", item)
    }

    // Redirect destinations can contain signed parameters. Keep them on the
    // local job, never in the sync document or the diagnostic message.
    private data class ParkedDestination(val job: Long, val url: String)

    private fun parkedDestination(id: String): ParkedDestination? = db.statement(
        "SELECT queue, destination FROM jobs WHERE id = ? AND kind = 'extract' AND available = ?",
        id, BROWSER_CAPTURE,
    ) { if (step()) ParkedDestination(getLong(0), getText(1)) else null }

    internal fun browserCapture(id: String): JSONObject? = synchronized(db) {
        get(id)?.also { item ->
            parkedDestination(id)?.let {
                item.put("_job", it.job)
                if (it.url.isNotEmpty()) item.put("url", it.url)
            }
        }
    }

    internal fun nextBrowserCapture(after: Long): JSONObject? = synchronized(db) {
        db.statement("""SELECT b.data, j.queue, j.destination FROM jobs j JOIN bookmarks b ON b.id = j.id
            WHERE j.kind = 'extract' AND j.available = ? AND j.queue > ? ORDER BY j.queue LIMIT 1""",
            BROWSER_CAPTURE, after) {
            if (!step()) return@statement null
            val item = JSONObject(getText(0)).put("_job", getLong(1))
            val destination = getText(2)
            if (destination.isNotEmpty()) item.put("url", destination)
            item
        }
    }

    // Route a Chrome upload through the parked job even when the destination
    // already has an owner. Reconciliation will merge the two under the lock.
    internal fun parkedCaptureId(page: okhttp3.HttpUrl): String? = synchronized(db) {
        db.statement("""SELECT id, destination FROM jobs
            WHERE kind = 'extract' AND available = ? AND destination <> ''""", BROWSER_CAPTURE) {
            var id: String? = null
            while (step()) {
                val destination = browserUrl(getText(1)) ?: continue
                if (!sameCapturePage(destination, page)) continue
                require(id == null) { "Several bookmarks lead here. Choose one on the phone." }
                id = getText(0)
            }
            id
        }
    }

    internal fun requireCapturePage(item: JSONObject, url: String, explicit: Boolean = true,
                                    job: Long? = null, post: Boolean = false): Long = synchronized(db) {
        check(!item.getBoolean("deleted") && !item.optBoolean("note") && (post || item.canCapturePage())) {
            "Bookmark no longer available for capture."
        }
        val id = item.getString("id")
        if (post) {
            val key = bookmarkId(url)
            require(key == id || item.optString("resolvedUrl").takeIf { it.isNotEmpty() }?.let(::bookmarkId) == key) {
                "The bookmarked post changed. Open it again."
            }
            return@synchronized 0L
        }
        val parked = parkedDestination(id)
        val queue = parked?.job ?: 0L
        require(job == null || job == queue) { "The capture job changed. Open the page again." }
        // Extension uploads can refer to an alias, but it must still be owned
        // by this bookmark and cannot override a newer parked destination.
        if (!explicit) {
            require(identities.owner(cleanKey(url))?.getString("id") == id) { "The bookmark changed. Try again." }
            if (parked == null) return@synchronized queue
        }
        val target = browserUrl(parked?.url.orEmpty().ifEmpty { item.getString("url") })
        val page = browserUrl(url)
        require(target != null && page != null && sameCapturePage(target, page)) {
            "Return to the bookmarked page before saving."
        }
        queue
    }

    internal fun saveRendered(target: String?, url: String, article: Article, hashes: List<String>,
                              explicit: Boolean = true, job: Long? = null): String = transaction {
        val key = cleanKey(url)
        val existing = if (target == null) identities.owner(key) else checkNotNull(get(target)) { "Bookmark removed." }
        val item = existing ?: newBookmark(key, cleanBookmarkUrl(url))
        val post = article.extractor == X_CAPTURE
        if (existing != null) requireCapturePage(item, url, explicit, job, post)
        // Merge annotations before replacing the snapshot. Only the lookup key
        // belongs in aliases, not the browser's potentially signed destination.
        val result = if (url == item.getString("url")) item else identities.reconcile(item, key)
        if (result !== item) {
            requireCapturePage(result, url, explicit = false, post = post)
        }
        // Reconciliation retired the loser's jobs. Supersede the survivor's
        // pending fetch and enrichment, including results already in flight.
        db.execute("DELETE FROM jobs WHERE id = ?", result.getString("id"))
        val patch = article.patch(result, hashes)
        if (post && result.getString("id") != key) patch.put("resolvedUrl", url)
        result.applyResult("extract", patch)
        store(result.revise())
        if (result.getString("text").containsBookmarkText()) queue("enrich", result)
        result.getString("id")
    }

    // Recheck identity under the writer lock. Imports never resurrect tombstones or
    // replace a local edit, including one made since preview.
    internal fun importRows(rows: List<JSONObject>, capturePages: Boolean): Int = transaction {
        identities.ensureCurrent()
        var saved = 0
        for (item in rows) {
            val id = item.getString("id")
            if (!identities.contains(id)) {
                store(item)
                if (capturePages && item.canCapturePage()) queue("extract", item)
                saved++
            }
        }
        saved
    }

    internal fun importConflict(id: String): JSONObject? = synchronized(db) { get(id) ?: identities.alias(id) }

    fun bulk(action: String, selection: JSONArray, tag: String, replacement: String): Int = transaction {
        val merge = action == "mergeTag"
        val global = merge || action == "renameTag" || action == "deleteTag"
        val destination = if (merge) {
            val key = searchKey(replacement)
            require(key != searchKey(tag)) { "Choose a different tag." }
            db.statement("SELECT min(label) FROM bookmark_tags WHERE key = ?", key) {
                require(step() && !isNull(0)) { "The destination tag no longer exists." }
                getText(0)
            }
        } else replacement
        val targets = if (global) {
            require(selection.length() == 0 && tag.isNotBlank()) { "Choose one library tag." }
            db.statement("SELECT id, version FROM bookmarks JOIN bookmark_tags USING(rid) WHERE key = ?", searchKey(tag)) {
                buildList { while (step()) add(getText(0) to getText(1)) }
            }
        } else {
            require(selection.length() > 0) { "Select at least one item." }
            List(selection.length()) {
                val row = selection.getJSONObject(it)
                row.getString("id") to row.getString("version")
            }
        }
        if (merge) require(targets.isNotEmpty()) { "The source tag no longer exists." }
        var count = 0
        for ((id, version) in targets) {
            val item = get(id)
            check(item != null && !item.getBoolean("deleted") && version == item.getString("version")) {
                "An item changed. Refresh your selection and try again."
            }
            if (action == "delete") store(tombstone(id, item.getLong("savedAt")))
            else if (item.applyBatch(if (merge) "renameTag" else action, tag, destination)) store(item.revise())
            else continue
            count++
        }
        count
    }

    fun delete(id: String) {
        transaction {
            val item = get(id) ?: return@transaction
            if (!item.getBoolean("deleted")) store(tombstone(id, item.getLong("savedAt")))
        }
    }

    // Lock order: sync/backup, record writer, media. The recovery directory is
    // authoritative too: if it can't be read, abort before deleting any file.
    internal fun reclaimMedia(recovery: File): Long = synchronized(syncLock) {
        synchronized(db) {
            reclaimImages(media) {
                val keep = HashSet<String>()
                if (recovery.exists()) {
                    java.nio.file.Files.newDirectoryStream(recovery.toPath(), "*.json").use { files ->
                        for (file in files) {
                            val bytes = file.toFile().inputStream().use { it.objectBytes() }
                            keep.addAll(decodeRecord(bytes, file.fileName.toString().substringBefore('-')).mediaHashes())
                        }
                    }
                }
                db.statement("""SELECT json_extract(data, '$.images'), json_extract(data, '$.noteImages')
                    FROM bookmarks WHERE deleted = 0""") {
                    while (step()) for (column in 0..1) {
                        if (isNull(column)) continue
                        val hashes = JSONArray(getText(column))
                        for (i in 0 until hashes.length()) keep.add(hashes.getString(i))
                    }
                }
                keep
            }
        }
    }

    // Promote only after URL, conflicts and draft limits have been checked.
    // The bytes are already normalized; only local renames happen here.
    private fun storeDraft(item: JSONObject) {
        if (item.has("noteImages")) prepareNoteImages(media, item.strings("noteImages"))
        store(item.revise())
    }

    private fun store(item: JSONObject) {
        val deleted = item.getBoolean("deleted")
        val id = item.getString("id")
        val version = item.getString("version")
        val host = domain(item.optString("url"))
        val resolved = domain(item.optString("resolvedUrl"))
        val note = item.optBoolean("note")
        val restricted = note || item.isXBookmark()
        val hasText = !note && item.optString("text").containsBookmarkText()
        val archived = !note && (hasText || (item.optJSONArray("images")?.length() ?: 0) > 0)
        val pending = (item.optJSONArray("suggestions")?.length() ?: 0) > 0
        val card = JSONObject()
        if (!deleted) {
            for (field in listOf("id", "url", "title", "summary", "tags", "savedAt", "author", "version")) {
                card.put(field, item.get(field))
            }
            val images = item.getJSONArray("images")
            card.put("images", if (images.length() > 1) JSONArray().put(images.get(0)) else images)
            card.put("suggestions", item.getJSONArray("suggestions")).put("archived", archived)
            for (key in listOf("note", "unread")) card.put(key, item.optBoolean(key))
            if (note) {
                if (item.optString("title").isBlank()) card.put("title", "Untitled note")
                card.put("summary", item.optString("notes").utf8Prefix(480))
                item.optJSONArray("noteImages")?.optString(0)?.let { card.put("images", JSONArray().put(it)) }
            }
        }
        db.execute("""INSERT INTO bookmarks(id, version, deleted, saved_at, host, resolved_host, title_key,
                restricted, has_text, card, data, note, unread, archived, pending) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET version=excluded.version, deleted=excluded.deleted,
                saved_at=excluded.saved_at, host=excluded.host, resolved_host=excluded.resolved_host,
                title_key=excluded.title_key, restricted=excluded.restricted, has_text=excluded.has_text,
                card=excluded.card, data=excluded.data, note=excluded.note, unread=excluded.unread,
                archived=excluded.archived, pending=excluded.pending""",
            id, version, if (deleted) 1 else 0, item.getLong("savedAt"), host, resolved,
            searchKey(item.optString("title").ifBlank { item.optString("url") }), if (restricted) 1 else 0,
            if (hasText) 1 else 0, card.toString(), item.toString(),
            if (note) 1 else 0, if (item.optBoolean("unread")) 1 else 0,
            if (archived) 1 else 0, if (pending) 1 else 0,
        )
        val rid = db.number("SELECT rid FROM bookmarks WHERE id = ?", id)
        syncState.updateOutbox(rid, version, id)
        db.execute("DELETE FROM bookmark_fts WHERE rowid = ?", rid)
        db.execute("DELETE FROM bookmark_tags WHERE rid = ?", rid)
        identities.clear(rid)
        if (deleted) {
            db.execute("DELETE FROM jobs WHERE id = ?", id)
            return
        }
        // Jobs already in flight no longer match; the updated input remains queued for the next drain.
        if (restricted) db.execute("DELETE FROM jobs WHERE id = ? AND kind = 'extract'", id)
        if (!hasText) db.execute("DELETE FROM jobs WHERE id = ? AND kind = 'enrich'", id)
        var regenerate = false
        db.statement("UPDATE jobs SET version = ? WHERE id = ? RETURNING generation", version, id) {
            while (step()) {
                val key = getText(0)
                if (key.isEmpty()) continue
                val mode = key.substringBefore(':')
                regenerate = modelInput(item, local = mode == "local")?.generationKey(mode) != key
            }
        }
        // A new prompt must not inherit a classifier-only retry or its backoff.
        if (regenerate) queue("enrich", item)
        val tags = item.strings("tags")
        if (tags.isNotEmpty()) db.statement("INSERT OR IGNORE INTO bookmark_tags VALUES (?, ?, ?)", rid) {
            for (tag in tags) {
                bindText(2, searchKey(tag))
                bindText(3, tag)
                step()
                reset()
            }
        }
        identities.index(rid, id, item)
        val text = item.getString("text")
        val shared = item.optString("sharedText")
        val links = if (note) emptyList() else listOf(item.getString("url"), item.optString("resolvedUrl"), item.optString("canonicalUrl")) + item.strings("links")
        db.execute("""INSERT INTO bookmark_fts(rowid, title, tags, author, domain, url, suggested, summary, notes, body, alt)
            VALUES (?,?,?,?,?,?,?,?,?,?,?)""", rid, item.getString("title"), tags.joinToString(" "),
            item.getString("author"), if (note) "" else "$host $resolved", links.joinToString(" "), item.strings("suggestions").joinToString(" "),
            item.getString("summary"), item.getString("notes"),
            if (shared.isEmpty() || shared == text) text else "$text\n$shared", item.optString("altText"),
        )
    }

    private fun queue(kind: String, item: JSONObject) {
        db.execute("INSERT OR REPLACE INTO jobs(kind, id, version) VALUES (?,?,?)", kind, item.getString("id"), item.getString("version"))
    }

    internal fun captureMissing(): Int = transaction {
        // Leave active jobs and their retry deadlines intact, even on repeated taps.
        db.execute("""INSERT INTO jobs(kind, id, version)
            SELECT 'extract', b.id, b.version FROM bookmarks b
            WHERE b.deleted = 0 AND b.restricted = 0 AND b.archived = 0
              AND NOT EXISTS (SELECT 1 FROM jobs j WHERE j.id = b.id AND j.kind = 'extract')
              AND json_extract(b.data, '$.url') LIKE 'https://%'""")
        db.number("SELECT changes()").toInt()
    }

    fun requeue(kind: String) {
        val predicate = when (kind) {
            "extract" -> "restricted = 0"
            "enrich" -> "has_text = 1"
            else -> error("Unknown job type.")
        }
        transaction {
            db.execute("DELETE FROM jobs WHERE kind = ?", kind)
            db.execute("INSERT INTO jobs(kind, id, version) SELECT ?, id, version FROM bookmarks WHERE deleted = 0 AND $predicate", kind)
        }
    }

    // WorkManager serializes each kind. Only the item being processed is active, not its batch.
    private val activeJobs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun processingJob(kind: String, queue: Long?) {
        if (queue == null) activeJobs.remove(kind) else activeJobs[kind] = queue
    }

    fun processing(extractAfter: Long, enrichAfter: Long): JSONObject = synchronized(statusReader) {
        val db = statusReader.value
        // A bookmark can have two jobs. Count it once, preferring active over ready over deferred.
        val now = System.currentTimeMillis()
        val status = db.statement("""WITH work AS (
                SELECT id, kind, queue, available, max(available, CASE kind WHEN 'extract' THEN ? ELSE ? END) AS due
                FROM jobs
            ), items AS (
                SELECT id, max(CASE WHEN available = $BROWSER_CAPTURE THEN -1
                    WHEN queue IN (?, ?) THEN 2 WHEN due <= ? THEN 1 ELSE 0 END) AS state,
                    min(due) FILTER (WHERE available >= 0) AS earliest,
                    max(kind = 'extract' AND available >= 0) AS capture, max(kind = 'enrich') AS enrichment,
                    sum(available > ?) AS failed, max(available = $BROWSER_CAPTURE) AS browser
                FROM work GROUP BY id
            )
            SELECT count(*), count(*) FILTER (WHERE state = 2), count(*) FILTER (WHERE state = 0),
                coalesce(min(earliest) FILTER (WHERE state = 0), 0),
                coalesce(sum(capture), 0), coalesce(sum(enrichment), 0), coalesce(sum(failed), 0),
                coalesce(sum(browser), 0), count(*) FILTER (WHERE state = 1) FROM items""",
            extractAfter, enrichAfter, activeJobs["extract"] ?: 0L, activeJobs["enrich"] ?: 0L, now, now) {
            check(step())
            JSONObject().put("total", getLong(0)).put("active", getLong(1)).put("retry", getLong(2))
                .put("queued", getLong(8)).put("nextRetry", getLong(3)).put("browser", getLong(7))
                .put("extract", getLong(4)).put("enrich", getLong(5)).put("failed", getLong(6))
        }
        fun problems(browser: Boolean): JSONArray {
            val failures = JSONArray()
            if (status.getLong(if (browser) "browser" else "failed") == 0L) return failures
            val condition = if (browser) "=" else ">"
            db.statement("""SELECT j.queue, j.kind, j.id, j.attempts, j.failure,
                max(j.available, CASE j.kind WHEN 'extract' THEN ? ELSE ? END),
                json_extract(b.card, '$.title'), coalesce(nullif(j.destination, ''), json_extract(b.card, '$.url'))
                FROM jobs j JOIN bookmarks b ON b.id = j.id
                WHERE j.available $condition ? ORDER BY j.queue LIMIT 5""", extractAfter, enrichAfter, if (browser) BROWSER_CAPTURE else now) {
                while (step()) failures.put(JSONObject()
                    .put("queue", getLong(0).toString()).put("kind", getText(1)).put("id", getText(2))
                    .put("attempts", getLong(3)).put("message", getText(4).ifBlank {
                        "The previous app version didn’t record the cause. Retry for details."
                    }).put("retryAt", if (browser) 0L else getLong(5)).put("title", getText(6)).put("url", getText(7)))
            }
            return failures
        }
        status.put("failures", problems(false)).put("browserJobs", problems(true))
    }

    // Only the exact failed attempt shown to the user can be skipped. An automatic
    // retry may already be running, or a fresh capture may have replaced this job.
    internal fun resolveJob(queue: String, attempts: Int, action: String) = synchronized(db) {
        val mutation = when (action) {
            "retry" -> "UPDATE jobs SET available = 0, failure = '', destination = ''"
            "skip" -> "DELETE FROM jobs"
            else -> throw IllegalArgumentException("Invalid processing action.")
        }
        val key = requireNotNull(queue.toLongOrNull()) { "Invalid job." }
        db.execute("$mutation WHERE queue = ? AND attempts = ? AND (available > ? OR available = ?)",
            key, attempts, System.currentTimeMillis(), BROWSER_CAPTURE)
        check(db.number("SELECT changes()") == 1L) { "This job has already changed. Refresh processing status." }
    }

    fun retryDeferred() = synchronized(db) {
        db.execute("UPDATE jobs SET available = 0, failure = '' WHERE available > 0")
    }

    internal fun hasJobs(kind: String): Boolean = synchronized(db) {
        db.number("SELECT EXISTS(SELECT 1 FROM jobs WHERE kind = ? AND available >= 0)", kind) == 1L
    }

    fun pending(kind: String): List<JSONObject> = synchronized(db) {
        db.statement("""SELECT b.data, j.queue, j.generation FROM jobs j JOIN bookmarks b ON b.id = j.id AND b.version = j.version
            WHERE j.kind = ? AND j.available BETWEEN 0 AND ? ORDER BY j.available, j.queue LIMIT 10""", kind, System.currentTimeMillis()) {
            buildList {
                while (step()) {
                    val item = JSONObject(getText(0)).put("_job", getLong(1))
                    val key = getText(2)
                    if (key.isNotEmpty()) item.put("_generation", key)
                    add(item)
                }
            }
        }
    }

    fun defer(kind: String, item: JSONObject, until: Long, failure: String, destination: String = "") {
        synchronized(db) {
            db.execute("""UPDATE jobs SET available = ?, attempts = attempts + 1, failure = ?, destination = ?
                WHERE kind = ? AND id = ? AND version = ? AND queue = ?""",
                until, failure.utf8Prefix(512), destination, kind, item.getString("id"), item.getString("version"), item.getLong("_job"))
        }
    }

    // Persist the primary result before starting the optional classifier. Updating
    // the same queue row makes a retry resume at the classifier after process death.
    internal fun checkpointGeneration(item: JSONObject, generation: Generation): Boolean = transaction {
        val id = item.getString("id")
        val current = get(id) ?: return@transaction false
        if (current.getBoolean("deleted") || current.getString("version") != item.getString("version") ||
            current.optString("contentHash") != item.optString("contentHash")) return@transaction false
        db.execute("""UPDATE jobs SET generation = ? WHERE kind = 'enrich' AND id = ? AND version = ?
            AND queue = ? AND generation = ?""", generation.key, id, item.getString("version"),
            item.getLong("_job"), item.optString("_generation"))
        if (db.number("SELECT changes()") == 0L) return@transaction false
        if (generation.patch.length() != 0) {
            current.applyResult("enrich", generation.patch)
            store(current.revise())
            item.put("version", current.getString("version"))
        }
        true
    }

    fun complete(kind: String, item: JSONObject, patch: JSONObject) {
        transaction {
            val id = item.getString("id")
            val current = get(id) ?: return@transaction
            if (current.getBoolean("deleted") || current.getString("version") != item.getString("version") ||
                current.optString("contentHash") != item.optString("contentHash")) return@transaction
            // Queue identity also rejects results for superseded provider settings, even at the same edit version.
            db.execute("DELETE FROM jobs WHERE kind = ? AND id = ? AND version = ? AND queue = ?",
                kind, id, item.getString("version"), item.getLong("_job"))
            if (db.number("SELECT changes()") == 0L || patch.length() == 0) return@transaction
            current.applyResult(kind, patch)
            val result = if (kind == "extract" && patch.has("resolvedUrl")) identities.reconcile(current) else current
            store(result.revise())
            if (kind == "extract" && result.getString("text").containsBookmarkText()) queue("enrich", result)
        }
    }

    internal fun pendingSync(): Int = synchronized(db) { syncState.pending() }

    internal fun syncSnapshot(ids: String): JSONObject = synchronized(db) {
        val synced = syncState.synced(ids)
        JSONObject().put("pending", pendingSync()).put("synced", synced)
    }

    // Keep a single WAL end mark across both scans without monopolizing the writer or search
    // connection. Closing this dedicated connection also ends the read transaction on failure.
    internal fun backupSnapshot(live: (JSONObject) -> Unit, deleted: (JSONObject) -> Unit) {
        BundledSQLiteDriver().open(path).use { snapshot ->
            snapshot.statement("BEGIN") { step() }
            snapshot.statement("SELECT data FROM bookmarks WHERE deleted = 0 ORDER BY rid") {
                while (step()) live(JSONObject(getText(0)))
            }
            // Strict ID order lets restore reject duplicate tombstones in constant space.
            snapshot.statement("SELECT data FROM bookmarks WHERE deleted = 1 ORDER BY id") {
                while (step()) deleted(JSONObject(getText(0)))
            }
            snapshot.statement("COMMIT") { step() }
        }
    }

    /** Each page is a bounded snapshot. Never retain a SQLite lock or cursor across a caller's I/O. */
    fun records(dirtyOnly: Boolean): Sequence<JSONObject> = sequence {
        val end = synchronized(db) { syncState.lastRid() }
        var after = 0L
        while (after < end) {
            val page = synchronized(db) { syncState.recordPage(after, end, dirtyOnly) { after = it } }
            if (page.isEmpty()) break
            for (json in page) yield(JSONObject(json))
        }
    }

    fun base(id: String): JSONObject? = synchronized(db) { syncState.base(id) }

    internal fun syncRevision(): Pair<String, String>? = synchronized(db) { syncState.revision() }

    internal fun markSyncMissing(id: String, manifest: String = "") = transaction { syncState.markMissing(id, manifest) }

    internal fun isSyncMissing(id: String) = synchronized(db) { syncState.isMissing(id) }

    internal fun missingSyncFile(): String? = synchronized(db) { syncState.missingFile() }

    internal fun missingManifestId(key: String): String? = synchronized(db) { syncState.missingManifestId(key) }

    internal fun clearSyncScan() = synchronized(db) { syncState.clearScan() }

    internal fun syncSeen(entries: List<SyncStore.Change>) = transaction { syncState.seen(entries) }

    internal fun unseenSyncIds() = syncIds(SyncState::unseenIds)

    internal fun projectedSyncIds() = syncIds(SyncState::projectedIds)

    internal fun pictureSyncIds() = syncIds(SyncState::pictureIds)

    private fun syncIds(readPage: SyncState.(String) -> List<String>): Sequence<String> = sequence {
        var after = ""
        while (true) {
            val page = synchronized(db) { syncState.readPage(after) }
            if (page.isEmpty()) break
            yieldAll(page)
            after = page.last()
        }
    }

    // Remember exactly the uploaded version, not the current edit. A concurrent local edit remains dirty.
    fun acknowledge(item: JSONObject) = transaction { syncState.recordBase(item) }

    fun applyRemote(item: JSONObject, expectedVersion: String?, acknowledged: JSONObject? = null): Boolean = transaction {
        val local = get(item.getString("id"))
        if (local?.getString("version") != expectedVersion) return@transaction false
        applyRemoteInTransaction(item, local, acknowledged)
        true
    }

    // ZIP merges read the current row and update all projections and the outbox under one lock.
    internal fun restore(load: ((JSONObject, JSONObject?) -> Unit) -> Unit) = transaction {
        load { item, local -> applyRemoteInTransaction(item, local, null) }
    }

    private fun applyRemoteInTransaction(item: JSONObject, local: JSONObject?, acknowledged: JSONObject?) {
        val id = item.getString("id")
        require(!item.has("_rev") && !item.has("_job") && !item.has("duplicate")) { "Invalid portable bookmark." }
        if (local != null && local.optString("contentHash") != item.optString("contentHash")) {
            db.execute("DELETE FROM jobs WHERE id = ?", id)
        }
        store(identities.remoteRecord(item))
        if (acknowledged != null) {
            require(acknowledged.getString("id") == id)
            syncState.recordBase(acknowledged)
        }
    }

    fun resetSync() = transaction { syncState.reset() }

    override fun close() {
        synchronized(db) {
            if (reader.isInitialized()) reader.value.close()
            synchronized(statusReader) { if (statusReader.isInitialized()) statusReader.value.close() }
            db.close()
        }
    }
}
