package dev.hamstah.bookmarks

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.json.JSONObject

internal fun syncClock(context: Context) = SyncClock(
    System.currentTimeMillis(), SystemClock.elapsedRealtime(),
    Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT),
)

internal data class SyncClock(val wall: Long, val elapsed: Long, val boot: Int) {
    fun retry(delay: Long): JSONObject = JSONObject()
        .put("syncAfter", wall + delay).put("syncRetryBoot", boot)
        .put("syncRetryElapsed", elapsed + delay).put("syncRetryDuration", delay)

    // Workers use the remaining interval. Only the UI needs a wall-clock timestamp.
    fun projectRetry(prefs: JSONObject) {
        val fallback = 15 * 60_000L
        val wallLeft = prefs.optLong("syncAfter") - wall
        val wait = when {
            !prefs.has("syncRetryBoot") -> if (wallLeft in 1..fallback) wallLeft else 0L
            prefs.getInt("syncRetryBoot") == boot -> prefs.getLong("syncRetryElapsed") - elapsed
            // A reboot breaks the elapsed-time reference. Never wait beyond the original
            // interval or 15 minutes of the new boot, even if the date was set back.
            else -> minOf(wallLeft, minOf(fallback, prefs.getLong("syncRetryDuration")) - elapsed)
        }.coerceAtLeast(0L)
        prefs.put("syncWait", wait).put("syncAfter", if (wait == 0L) 0L else wall + wait)
    }
}

// Null keeps existing work untouched; zero requests a foreground pull.
internal fun syncDelay(prefs: JSONObject, pending: Int, foreground: Boolean, now: Long, waiting: () -> Boolean): Long? {
    if (pending > 0) {
        if (waiting()) return null
        return maxOf(60_000L, prefs.optLong("syncWait"))
    }
    if (!foreground || prefs.optLong("syncWait") > 0) return null
    val last = maxOf(prefs.optLong("syncLast"), prefs.optLong("syncAttempt"))
    return if (last == 0L || now < last || now - last >= 15 * 60_000L) 0L else null
}

/** Keys are portable relative paths. Revisions and change cursors are opaque to the engine. */
interface SyncStore {
    data class Change(val key: String, val revision: String?) // null = file removed, not a tombstone
    data class Page(val entries: List<Change>, val cursor: String, val hasMore: Boolean)
    class Download(val revision: String, val body: InputStream) : Closeable {
        override fun close() = body.close()
    }
    class CursorReset : IOException()
    class Conflict : IOException()

    fun changes(cursor: String?): Page
    fun read(key: String): Download? // null only for a confirmed missing object

    /** Null is create-only. Otherwise replace exactly this revision or throw Conflict. */
    fun write(key: String, bytes: ByteArray, expectedVersion: String?): String
    fun writeImage(key: String, file: File)
}

/** Count finished files, not list entries (which include ignored files and our own writes). */
internal class ReportingStore(private val store: SyncStore, private val progress: TransferProgress) : SyncStore {
    private var pages = 0
    var downloaded = 0
        private set
    var uploaded = 0
        private set

    override fun changes(cursor: String?): SyncStore.Page {
        progress.update("Checking Dropbox", " · page ${++pages}")
        return store.changes(cursor)
    }

    override fun read(key: String): SyncStore.Download? {
        progress.update("Downloading", " · file ${downloaded + 1}")
        return store.read(key)?.also { downloaded++ }
    }

    override fun write(key: String, bytes: ByteArray, expectedVersion: String?): String {
        progress.update("Uploading", " · file ${uploaded + 1}")
        return store.write(key, bytes, expectedVersion).also { uploaded++ }
    }

    override fun writeImage(key: String, file: File) {
        progress.update("Uploading", " · file ${uploaded + 1}")
        store.writeImage(key, file)
        uploaded++
    }
}

internal class SyncEngine(
    private val files: PortableLibrary,
    private val store: SyncStore,
    private val loadCursor: () -> String?,
    private val saveCursor: (String) -> Unit,
) {
    constructor(context: Context, store: SyncStore) : this(PortableLibrary(context), store,
        { settings(context).optString("syncCursor").ifBlank { null } },
        { saveSettings(context, JSONObject().put("syncCursor", it)) })
    private val db = files.db

    fun sync() {
        // An older phone may already have checkpointed the text-only projection. On upgrade
        // fetch the actual head even if Dropbox has no changes since that checkpoint.
        for (id in db.projectedSyncIds()) pull(id)
        pullChanges()
        for (item in db.records(dirtyOnly = true)) {
            try {
                publish(item)
            } catch (_: SyncStore.Conflict) {
                // Lost the race after listing. Download the actual head, not the revision we listed.
                val id = item.getString("id")
                pull(id)
                if (db.isSyncMissing(id)) continue
                // A second race backs off through the scheduler rather than spinning on a hot item.
                db.get(id)?.let(::publish)
            }
        }
    }

    private fun pullChanges(rescan: Boolean = false) {
        var cursor = if (rescan) null else loadCursor()
        while (true) {
            val page = try {
                store.changes(cursor)
            } catch (reset: SyncStore.CursorReset) {
                if (cursor == null || rescan) throw reset
                // Keep the old checkpoint until the entire scan (including missing files) finishes.
                db.clearSyncScan()
                try {
                    pullChanges(rescan = true)
                } finally {
                    db.clearSyncScan()
                }
                return
            }
            if (rescan) db.syncSeen(page.entries)
            val removedImages = mutableSetOf<String>()
            val removedManifests = mutableSetOf<String>()
            for (change in page.entries) {
                val id = itemName.matchEntire(change.key)?.groupValues?.get(1)
                if (id != null) {
                    val base = db.base(id)
                    if (change.revision == null && base == null && db.get(id) == null && !db.isSyncMissing(id)) continue
                    if (change.revision != null && change.revision == base?.optString("_rev") && !db.isSyncMissing(id)) continue
                    pull(id)
                } else if (pictureManifestName.matches(change.key)) {
                    if (change.revision == null) removedManifests.add(change.key)
                    else db.missingManifestId(change.key)?.let(::pull)
                } else if (change.revision == null) {
                    imageName.matchEntire(change.key)?.let { removedImages.add(it.groupValues[1]) }
                }
            }
            if (removedManifests.isNotEmpty()) {
                // A deletion notification can arrive without a change to the item.
                // Its last acknowledged version still describes the published manifest
                // even if local edits have replaced or removed all pictures.
                for (id in db.pictureSyncIds()) {
                    val bytes = db.base(id)!!.pictureManifest()
                    val key = pictureManifestKey(sha256(bytes))
                    if (removedManifests.remove(key)) publishManifest(key, bytes)
                    if (removedManifests.isEmpty()) break
                }
            }
            if (removedImages.isNotEmpty()) {
                // Only repair referenced, hash-verified immutable content. Never infer item deletion.
                for (record in db.records(false)) {
                    for (hash in record.mediaHashes()) if (removedImages.remove(hash)) publishImage(hash)
                    if (removedImages.isEmpty()) break
                }
            }
            if (rescan && !page.hasMore) {
                for (id in db.unseenSyncIds()) pull(id)
            }
            // Records and their acknowledgments are durable before the checkpoint. A crash before
            // this write simply replays the page; no database lock spans a network request.
            if (!rescan || !page.hasMore) saveCursor(page.cursor)
            if (!page.hasMore) return
            cursor = page.cursor
        }
    }

    private fun pull(id: String) {
        val file = store.read(itemKey(id)) ?: return db.markSyncMissing(id)
        val incoming = decodeSyncRecord(file.use { it.body.objectBytes() }, id) { key ->
            readManifest(key) ?: repairManifest(id, key) ?: return db.markSyncMissing(id, key)
        }
        for (hash in incoming.mediaHashes()) {
            files.hydrate(hash) { readImage(hash) }
        }
        files.apply(incoming, file.revision)
    }

    private fun readManifest(key: String) = store.read(key)?.use { it.body.objectBytes() }

    private fun repairManifest(id: String, key: String): ByteArray? {
        fun matching(record: JSONObject?): ByteArray? {
            if (record == null || !record.has("noteImages") && !record.largeSnapshot()) return null
            return record.pictureManifest().takeIf { pictureManifestKey(sha256(it)) == key }
        }
        val bytes = matching(db.base(id)) ?: matching(db.get(id)) ?: return null
        publishManifest(key, bytes)
        return bytes
    }

    private fun publishManifest(key: String, data: ByteArray) {
        try {
            store.write(key, data, null)
        } catch (_: SyncStore.Conflict) {
            check(data.contentEquals(readManifest(key))) { "A picture manifest failed its integrity check." }
        }
    }

    private fun readImage(hash: String): InputStream = store.read(imageKey(hash))?.body
        ?: error("An image is missing from sync storage. Restore it before retrying.")

    private fun publishImage(hash: String) {
        val file = files.localImage(hash)
        file.inputStream().use { it.verifyImage(hash) }
        try {
            store.writeImage(imageKey(hash), file)
        } catch (_: SyncStore.Conflict) {
            // A previous attempt or another phone may have created the object. Never overwrite it.
            readImage(hash).use { it.verifyImage(hash) }
        }
    }

    private fun publish(item: JSONObject) {
        val id = item.getString("id")
        val base = db.base(id)
        if (base?.getString("version") == item.getString("version")) return
        val bytes = encodeSyncRecord(item, ::publishManifest)
        val published = base?.mediaHashes().orEmpty()
        for (hash in item.mediaHashes()) if (hash !in published) publishImage(hash)
        val revision = store.write(itemKey(id), bytes, base?.getString("_rev"))
        // acknowledge compares by version. Never clear a newer edit made during the upload.
        db.acknowledge(JSONObject(item.toString()).put("_rev", revision))
    }
}
