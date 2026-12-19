package dev.hamstah.bookmarks

import androidx.sqlite.SQLiteConnection
import org.json.JSONArray
import org.json.JSONObject

// Library holds the writer lock; reconciliation also runs inside its store transaction.
internal class BookmarkIdentity(
    private val db: SQLiteConnection,
    private val get: (String) -> JSONObject?,
    private val store: (JSONObject) -> Unit,
) {
    private var indexedRules: LinkRules? = null

    fun invalidate() {
        indexedRules = null
    }

    fun clear(rid: Long) {
        db.execute("DELETE FROM aliases WHERE rid = ?", rid)
    }

    fun index(rid: Long, id: String, item: JSONObject) {
        indexUrls(rid, id, item.getString("url"), item.optString("resolvedUrl"))
        for (key in item.strings("aliases")) {
            db.execute("INSERT OR IGNORE INTO aliases VALUES (?, ?)", rid, key)
        }
    }

    // Keep v1 IDs immutable. Only the local alias index depends on the active tracking rules.
    private fun indexUrls(rid: Long, id: String, url: String, resolved: String) {
        fun project(key: String) {
            if (key != id) db.execute("INSERT OR IGNORE INTO aliases VALUES (?, ?)", rid, key)
        }
        if ('?' in url) project(cleanKey(url))
        if (resolved.isNotEmpty()) {
            project(bookmarkId(resolved))
            if ('?' in resolved) project(cleanKey(resolved))
        }
    }

    // The first lookup after a policy change rebuilds the full alias index under the writer lock.
    fun ensureCurrent() {
        val rules = linkRules
        if (indexedRules === rules) return
        if (db.number("SELECT count(*) FROM identity_policy WHERE version = ?", rules.identityVersion) == 0L) {
            // SAVEPOINT works both for lookup-only callers and inside a write transaction.
            db.execute("SAVEPOINT rebuild_aliases")
            try {
                db.execute("DELETE FROM aliases")
                db.execute("""INSERT OR IGNORE INTO aliases SELECT b.rid, a.value
                    FROM bookmarks b, json_each(b.data, '$.aliases') a WHERE b.deleted = 0""")
                db.statement("""SELECT rid, id, json_extract(data, '$.url'), coalesce(json_extract(data, '$.resolvedUrl'), '')
                    FROM bookmarks WHERE deleted = 0 AND (instr(card, '?') OR resolved_host != '')""") {
                    while (step()) indexUrls(getLong(0), getText(1), getText(2), getText(3))
                }
                db.execute("DELETE FROM identity_policy")
                db.execute("INSERT INTO identity_policy VALUES (?)", rules.identityVersion)
            } catch (e: Exception) {
                db.execute("ROLLBACK TO rebuild_aliases")
                throw e
            } finally {
                db.execute("RELEASE rebuild_aliases")
            }
        }
        indexedRules = rules
    }

    // Imports check the policy once per batch and treat even tombstones as taken.
    fun contains(id: String) = db.number(
        "SELECT EXISTS(SELECT 1 FROM bookmarks WHERE id = ? UNION ALL SELECT 1 FROM aliases WHERE key = ?)", id, id,
    ) != 0L

    fun alias(id: String, exclude: String = ""): JSONObject? {
        ensureCurrent()
        return db.statement("""SELECT b.data FROM aliases a JOIN bookmarks b ON a.rid = b.rid
            WHERE a.key = ? AND b.id != ? ORDER BY b.id LIMIT 1""", id, exclude) {
            if (step()) JSONObject(getText(0)) else null
        }
    }

    fun owner(id: String, exclude: String = ""): JSONObject? =
        get(id)?.takeUnless { it.getBoolean("deleted") || id == exclude } ?: alias(id, exclude)

    fun displayVersion(id: String): String? {
        ensureCurrent()
        return db.statement("""SELECT version FROM bookmarks WHERE id = ? AND deleted = 0
            UNION ALL SELECT version FROM (SELECT b.version FROM aliases a JOIN bookmarks b ON a.rid = b.rid
            WHERE a.key = ? ORDER BY b.id LIMIT 1) LIMIT 1""", id, id) { if (step()) getText(0) else null }
    }

    // Prefer the clean, direct URL, then a legacy direct URL, then redirects. Immutable IDs
    // break ties so replicas cannot tombstone each other's winner. Never mutate a remote base.
    private fun mergeInto(existing: JSONObject, item: JSONObject, destination: String?): JSONObject {
        val existingKey = cleanKey(existing.getString("url"))
        val itemKey = cleanKey(item.getString("url"))
        val existingId = existing.getString("id")
        val itemId = item.getString("id")
        // Reciprocal redirects are a tie, not evidence that the first arrival wins.
        val existingDirect = existingKey == destination
        val itemDirect = existing.optString("resolvedUrl").takeIf { it.isNotEmpty() }?.let(::cleanKey) == itemKey
        val keepExisting = when {
            existingKey != itemKey && existingDirect != itemDirect -> existingDirect
            (existingId == existingKey) != (itemId == itemKey) -> existingId == existingKey
            else -> existingId < itemId
        }
        val target = if (keepExisting) existing else JSONObject(item.toString())
        val source = if (keepExisting) item else existing
        target.absorb(source)
        store(tombstone(source.getString("id"), source.getLong("savedAt")))
        return target
    }

    fun reconcile(item: JSONObject, destination: String = cleanKey(item.getString("resolvedUrl"))): JSONObject {
        val id = item.getString("id")
        if (destination == id) return item
        val target = owner(destination, id)
        if (target != null) return mergeInto(target, item, destination)
        val aliases = item.strings("aliases")
        if (destination !in aliases) {
            require(aliases.size < 128) { "Too many redirects for this bookmark." }
            item.put("aliases", JSONArray(aliases + destination))
        }
        return item
    }

    // A restore may deliver the short and direct URLs in either order. Only merge if the actual
    // resolved URL corroborates the alias. Never mutate the caller's document (it can be the base).
    fun remoteRecord(item: JSONObject): JSONObject {
        if (item.getBoolean("deleted")) return item
        val id = item.getString("id")
        val destination = item.optString("resolvedUrl").takeIf { it.isNotEmpty() }?.let(::cleanKey)
        if (destination != null) {
            val target = owner(destination, id)
            if (target != null) return mergeInto(target, item, destination).revise()
        }
        val key = cleanKey(item.getString("url"))
        val other = owner(key, id) ?: return item
        val url = other.optString("resolvedUrl")
        if (cleanKey(other.getString("url")) != key && (url.isEmpty() || cleanKey(url) != key)) return item
        return mergeInto(other, item, destination).revise()
    }
}
