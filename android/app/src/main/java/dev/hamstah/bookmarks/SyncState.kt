package dev.hamstah.bookmarks

import androidx.sqlite.SQLiteConnection
import org.json.JSONObject

// Library owns the writer lock and transaction boundaries, including for restores.
internal class SyncState(private val db: SQLiteConnection) {
    // Include deletions. Repeated edits to a record occupy one slot, not one per edit.
    fun updateOutbox(rid: Long, version: String, id: String) {
        if (db.number("""SELECT EXISTS(SELECT 1 FROM sync_state WHERE id = ? AND version = ?)
                OR EXISTS(SELECT 1 FROM sync_missing WHERE id = ?)""", id, version, id) == 1L) {
            db.execute("DELETE FROM sync_outbox WHERE rid = ?", rid)
        } else {
            db.execute("INSERT OR IGNORE INTO sync_outbox VALUES (?)", rid)
        }
    }

    fun pending(): Int = db.number("SELECT count(*) FROM sync_outbox").toInt()

    // Refresh badges independently of the card list, including while paging or selecting.
    fun synced(ids: String): JSONObject {
        val synced = JSONObject()
        db.statement("""SELECT b.id, o.rid IS NULL AND m.id IS NULL FROM json_each(?) j
            JOIN bookmarks b ON b.id = j.value
            LEFT JOIN sync_outbox o ON o.rid = b.rid
            LEFT JOIN sync_missing m ON m.id = b.id WHERE b.deleted = 0""", ids) {
            while (step()) synced.put(getText(0), getLong(1) != 0L)
        }
        return synced
    }

    fun lastRid() = db.number("SELECT coalesce(max(rid), 0) FROM bookmarks")

    inline fun recordPage(after: Long, end: Long, dirtyOnly: Boolean, advance: (Long) -> Unit): List<String> {
        val dirty = if (dirtyOnly) "AND rid IN (SELECT rid FROM sync_outbox)" else ""
        return db.statement("SELECT rid, data FROM bookmarks b WHERE rid > ? AND rid <= ? $dirty ORDER BY rid LIMIT 32", after, end) {
            buildList {
                while (step()) {
                    advance(getLong(0))
                    add(getText(1))
                }
            }
        }
    }

    fun base(id: String): JSONObject? = db.document("SELECT data FROM sync_state WHERE id = ?", id)

    fun revision(): Pair<String, String>? =
        db.statement("SELECT id, json_extract(data, '$._rev') FROM sync_state LIMIT 1") {
            if (step() && !isNull(1)) itemKey(getText(0)) to getText(1) else null
        }

    // A missing item only blocks a previously published record. A dangling pointer
    // proves the item exists even on the first download, before we have a base.
    fun markMissing(id: String, manifest: String) {
        if (manifest.isNotEmpty()) {
            db.execute("INSERT OR REPLACE INTO sync_missing(id, manifest) VALUES (?, ?)", id, manifest)
        } else {
            db.execute("""INSERT OR REPLACE INTO sync_missing(id) SELECT ?
                WHERE EXISTS(SELECT 1 FROM sync_state WHERE id = ?) OR EXISTS(SELECT 1 FROM sync_missing WHERE id = ?)""",
                id, id, id)
        }
        db.execute("""DELETE FROM sync_outbox WHERE rid IN
            (SELECT rid FROM bookmarks JOIN sync_missing USING(id) WHERE id = ?)""", id)
    }

    fun isMissing(id: String) = db.number("SELECT EXISTS(SELECT 1 FROM sync_missing WHERE id = ?)", id) != 0L

    fun missingFile(): String? =
        db.statement("SELECT id, manifest FROM sync_missing LIMIT 1") {
            if (step()) getText(1).ifEmpty { itemKey(getText(0)) } else null
        }

    fun missingManifestId(key: String): String? =
        db.statement("SELECT id FROM sync_missing WHERE manifest != '' AND manifest = ?", key) {
            if (step()) getText(0) else null
        }

    // TEMP tables are memory-only in bundled SQLite. Clear disk scratch even after
    // process death and commit once per page, never across a network request.
    fun clearScan() = db.execute("DELETE FROM sync_seen")

    fun seen(entries: List<SyncStore.Change>) {
        db.statement("INSERT OR IGNORE INTO sync_seen VALUES (?)") {
            for (entry in entries) {
                val id = itemName.matchEntire(entry.key)?.groupValues?.get(1) ?: continue
                bindText(1, id)
                step()
                reset()
            }
        }
    }

    fun unseenIds(after: String) = ids(after, "NOT EXISTS (SELECT 1 FROM sync_seen WHERE id = s.id)")

    fun projectedIds(after: String) = ids(after, """(version GLOB '$PICTURE_POINTER*' OR version GLOB '$SNAPSHOT_POINTER*')
        AND NOT EXISTS (SELECT 1 FROM sync_missing WHERE id = s.id)""")

    fun pictureIds(after: String) = ids(after, """(json_type(data, '$.noteImages') = 'array'
        OR json_array_length(data, '$.images') > $LEGACY_IMAGE_LIMIT)""")

    private fun ids(after: String, condition: String): List<String> =
        db.statement("SELECT id FROM sync_state s WHERE id > ? AND $condition ORDER BY id LIMIT 64", after) {
            buildList { while (step()) add(getText(0)) }
        }

    fun recordBase(item: JSONObject) {
        val id = item.getString("id")
        db.execute("DELETE FROM sync_missing WHERE id = ?", id)
        db.execute("INSERT OR REPLACE INTO sync_state(id, version, data) VALUES (?,?,?)",
            id, item.getString("version"), item.toString())
        db.statement("SELECT rid, version FROM bookmarks WHERE id = ?", id) {
            if (step()) updateOutbox(getLong(0), getText(1), id)
        }
    }

    fun reset() {
        db.execute("DELETE FROM sync_state")
        db.execute("DELETE FROM sync_missing")
        db.execute("INSERT OR IGNORE INTO sync_outbox SELECT rid FROM bookmarks")
    }
}
