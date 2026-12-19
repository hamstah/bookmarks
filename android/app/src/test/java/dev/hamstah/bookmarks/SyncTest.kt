package dev.hamstah.bookmarks

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncTest {
    @get:Rule val folder = TemporaryFolder()
    private val url = "https://example.org/post?utm_source=shares"
    private val id = bookmarkId(url)
    private val base = newBookmark(id, url).put("savedAt", 1234L).put("version", "initial")
    private fun edit(version: String) = JSONObject(base.toString()).put("version", version)

    @Test fun editsShareTheFirstDeadlineAndRespectServerBackoff() {
        val prefs = JSONObject()
        val now = 5_000_000L
        assertEquals(60_000L, syncDelay(prefs, 1, false, now) { false })
        assertNull(syncDelay(prefs, 10, true, now + 59_000) { true })
        // A running batch may have passed the latest edit; it needs one successor.
        assertEquals(60_000L, syncDelay(prefs, 1, false, now + 61_000) { false })
        val clock = SyncClock(now, 30_000, 1)
        val throttled = clock.retry(180_000).also(clock::projectRetry)
        assertEquals(180_000L, syncDelay(throttled, 1, false, now) { false })
        assertNull(syncDelay(throttled, 0, true, now) { false })
    }

    @Test fun noIdlePollsAndResumingIsThrottledAfterSuccessOrFailure() {
        val now = 5_000_000L
        val prefs = JSONObject()
        fun resume() = syncDelay(prefs, 0, true, now) { error("No upload needed") }
        assertNull(syncDelay(prefs, 0, false, now) { error("No upload needed") })
        assertEquals(0L, resume())
        prefs.put("syncLast", now - 10_000)
        assertNull(resume())
        prefs.put("syncLast", now - 900_000)
        assertEquals(0L, resume())
        prefs.put("syncAttempt", now - 1_000)
        assertNull(resume())
        prefs.put("syncAttempt", now + 60_000)
        assertEquals(0L, resume())
    }

    @Test fun serverBackoffSurvivesClockCorrectionsAndHasABoundedRebootFallback() {
        val start = SyncClock(20_000_000, 3_000_000, 10)
        val saved = start.retry(120_000).toString()
        fun at(clock: SyncClock) = JSONObject(saved).also(clock::projectRetry)
        for (wall in listOf(1_000_000L, 40_000_000L)) {
            val active = at(start.copy(wall = wall, elapsed = start.elapsed + 30_000))
            assertEquals(90_000L, syncDelay(active, 1, true, wall) { false })
            assertEquals(wall + 90_000, active.getLong("syncAfter"))
            val expired = at(start.copy(wall = wall, elapsed = start.elapsed + 120_000))
            assertEquals(0L, syncDelay(expired, 0, true, wall) { false })
            assertEquals(0L, expired.getLong("syncAfter"))
        }
        val reboot = SyncClock(start.wall + 70_000, 10_000, 11)
        assertEquals(50_000L, at(reboot).getLong("syncWait"))
        assertEquals(110_000L, at(reboot.copy(wall = 100_000)).getLong("syncWait"))
        assertEquals(0L, at(reboot.copy(wall = 100_000, elapsed = 120_000)).getLong("syncWait"))
        val longWait = start.retry(86_400_000)
        reboot.copy(elapsed = 900_000).projectRetry(longWait)
        assertEquals(0L, longWait.getLong("syncAfter"))
    }

    private fun files(db: Library) = PortableLibrary(db, folder.newFolder(), folder.newFolder())

    @Test fun reauthPreservesAnOfflineRestoreButChangingDestinationResetsSync() {
        val store = FolderStore(folder.newFolder())
        val deleted = tombstone(id, 1234)
        store.write(itemKey(id), encodeRecord(deleted), null)
        Library(folder.newFile()).use { db ->
            val prefs = JSONObject().put("dropboxKey", "app")
            fun connect(refresh: String, account: String?) {
                val patch = dropboxConnection(prefs, refresh, account, db::resetSync) { error("Not a legacy account") }
                for (key in patch.keys()) prefs.put(key, patch.get(key))
            }
            val engine = SyncEngine(files(db), store, { prefs.optString("syncCursor").ifBlank { null } },
                { prefs.put("syncCursor", it) })
            connect("original", "alice")
            engine.sync()
            val cursor = prefs.getString("syncCursor")
            connect("", null)
            db.capture(url, "", notes = "Restored offline")
            connect("unidentified", null)
            assertEquals("", prefs.getString("dropboxRefresh"))
            assertTrue(prefs.getString("authError").isNotBlank())
            connect("fresh", "alice")
            assertEquals("", prefs.getString("authError"))
            assertEquals(cursor, prefs.getString("syncCursor"))
            assertTrue(db.base(id)!!.getBoolean("deleted"))
            engine.sync()
            val restored = decodeRecord(File(store.root, itemKey(id)).readBytes(), id)
            assertEquals("Restored offline", restored.getString("notes"))
            assertEquals(0, db.pendingSync())

            connect("next", "bob")
            assertEquals("", prefs.getString("syncCursor"))
            assertNull(db.base(id))
            assertEquals(1, db.pendingSync())
            db.acknowledge(db.get(id)!!)
            prefs.put("dropboxKey", "other-app")
            connect("other", "bob")
            assertNull(db.base(id))
        }
    }

    @Test fun firstReauthBackfillsLegacyDestinationWithoutLosingAnOfflineRestore() {
        for (identity in listOf("dbid:alice", "id:private-folder")) {
            val store = FolderStore(folder.newFolder())
            store.write(itemKey(id), encodeRecord(tombstone(id, 1234)), null)
            Library(folder.newFile()).use { db ->
                val prefs = JSONObject().put("dropboxKey", "app").put("dropboxRefresh", "old")
                fun apply(patch: JSONObject) {
                    for (key in patch.keys()) prefs.put(key, patch.get(key))
                }
                val engine = SyncEngine(files(db), store, { prefs.optString("syncCursor").ifBlank { null } },
                    { prefs.put("syncCursor", it) })
                engine.sync()
                val cursor = prefs.getString("syncCursor")
                db.capture(url, "", notes = "Restored offline")
                apply(legacyDropboxPatch(prefs) { identity }!!)
                assertNull(legacyDropboxPatch(prefs) { error("Backfill must run once") })
                apply(dropboxConnection(prefs, "fresh", "123", db::resetSync) { it == identity })
                assertEquals("123", prefs.getString("dropboxAccountId"))
                assertEquals(cursor, prefs.getString("syncCursor"))
                assertTrue(db.base(id)!!.getBoolean("deleted"))
                engine.sync()
                assertEquals("Restored offline", decodeRecord(File(store.root, itemKey(id)).readBytes()).getString("notes"))
                assertEquals(0, db.pendingSync())
            }
        }
    }

    @Test fun failedLegacyLookupRunsOnceAndCannotAssumeTheNewAccountOwnsTheCursor() {
        val prefs = JSONObject().put("dropboxKey", "app").put("dropboxRefresh", "old").put("syncCursor", "old")
        val patch = legacyDropboxPatch(prefs) { throw java.io.IOException("Unavailable") }!!
        for (key in patch.keys()) prefs.put(key, patch.get(key))
        assertNull(legacyDropboxPatch(prefs) { error("Already attempted") })
        var reset = false
        val replacement = dropboxConnection(prefs, "new", "456", { reset = true }) { false }
        assertTrue(reset)
        assertEquals("", replacement.getString("syncCursor"))
    }

    @Test fun missingFileParksOnlyItsOwnEditsAndRestoringItResumesSync() {
        val store = FolderStore(folder.newFolder())
        val original = encodeRecord(base)
        val revision = store.write(itemKey(id), original, null)
        val database = folder.newFile()
        var cursor: String? = null
        fun sync(db: Library, source: SyncStore) = SyncEngine(files(db), source, { cursor }, { cursor = it }).sync()
        Library(database).use { db ->
            sync(db, store)
            db.edit(JSONObject().put("id", id).put("notes", "Local change"))
            val localId = db.createNote("Send", "Outgoing", false)
            assertTrue(File(store.root, itemKey(id)).delete())
            val incoming = "https://example.org/incoming"
            val otherId = bookmarkId(incoming)
            store.write(itemKey(otherId), encodeRecord(newBookmark(otherId, incoming).revise()), null)
            sync(db, object : SyncStore by store {
                override fun changes(cursor: String?) = SyncStore.Page(listOf(
                    SyncStore.Change(itemKey(id), null),
                    SyncStore.Change(itemKey(otherId), "new"),
                ), "after-removal", false)
            })
            assertEquals("after-removal", cursor)
            assertEquals(incoming, db.get(otherId)!!.getString("url"))
            assertEquals("Outgoing", decodeRecord(File(store.root, itemKey(localId)).readBytes(), localId).getString("notes"))
            assertEquals(0, db.pendingSync())
            assertFalse(db.syncSnapshot(JSONArray().put(id).toString()).getJSONObject("synced").getBoolean(id))
        }
        Library(database).use { db ->
            assertEquals(itemKey(id), db.missingSyncFile())
            assertEquals(revision, db.base(id)!!.getString("_rev"))
            assertEquals("Local change", db.get(id)!!.getString("notes"))
            db.edit(JSONObject().put("id", id).put("notes", "More edits"))
            sync(db, store)
            assertEquals(itemKey(id), db.missingSyncFile())
            assertFalse(File(store.root, itemKey(id)).exists())
            store.write(itemKey(id), original, null) // Even the same revision must unpark the file.
            sync(db, store)
            assertNull(db.missingSyncFile())
            assertEquals("More edits", decodeRecord(File(store.root, itemKey(id)).readBytes(), id).getString("notes"))
            assertEquals(0, db.pendingSync())
        }
    }

    @Test fun removalBetweenListingAndUploadDoesNotBlockLaterUploads() {
        val store = FolderStore(folder.newFolder())
        store.write(itemKey(id), encodeRecord(base), null)
        Library(folder.newFile()).use { db ->
            val files = files(db)
            SyncEngine(files, store, { null }, {}).sync()
            db.edit(JSONObject().put("id", id).put("notes", "Pending"))
            val next = db.createNote("Other", "Queued", false)
            val racing = object : SyncStore by store {
                override fun changes(cursor: String?): SyncStore.Page {
                    val page = store.changes(cursor)
                    assertTrue(File(store.root, itemKey(id)).delete())
                    return page
                }
            }
            SyncEngine(files, racing, { null }, {}).sync()
            assertEquals(itemKey(id), db.missingSyncFile())
            assertEquals("Pending", db.get(id)!!.getString("notes"))
            assertEquals("Queued", decodeRecord(File(store.root, itemKey(next)).readBytes(), next).getString("notes"))
        }
    }

    @Test fun interruptedResetDiscardsSeenIdsAndRechecksOnlyUnlistedBasesAcrossPages() {
        Library(folder.newFile()).use { db ->
            val keys = (0..66).map { bookmarkId("https://example.org/$it") }
            for (key in keys) {
                val deleted = tombstone(key, 1234)
                assertTrue(db.applyRemote(deleted, null, JSONObject(deleted.toString()).put("_rev", "r")))
            }
            val reads = mutableListOf<String>()
            var interrupted = true
            val store = object : SyncStore by FolderStore(folder.newFolder()) {
                override fun changes(cursor: String?): SyncStore.Page {
                    fun entry(i: Int) = SyncStore.Change(itemKey(keys[i]), "r")
                    return when (cursor) {
                        "expired" -> throw SyncStore.CursorReset()
                        null -> SyncStore.Page(listOf(entry(if (interrupted) 2 else 0)), "next", true)
                        "next" -> if (interrupted) throw SyncStore.CursorReset()
                            else SyncStore.Page(listOf(entry(0), entry(1)), "done", false)
                        else -> error("Unexpected cursor")
                    }
                }
                override fun read(key: String): SyncStore.Download? {
                    reads.add(key)
                    return null
                }
            }
            var cursor = "expired"
            val engine = SyncEngine(files(db), store, { cursor }, { cursor = it })
            assertThrows(SyncStore.CursorReset::class.java) { engine.sync() }
            assertEquals("expired", cursor)
            assertTrue(reads.isEmpty())
            interrupted = false
            engine.sync()
            assertEquals("done", cursor)
            assertEquals(keys.drop(2).sorted().map(::itemKey), reads)
            assertTrue(db.isSyncMissing(keys[2]))
            assertFalse(db.isSyncMissing(keys[0]))
            db.resetSync()
            assertNull(db.missingSyncFile())
        }
    }

    @Test fun replicasWithOppositeLocalOwnersAgreeOnTheSameCleanOrLegacySurvivor() {
        val clean = "https://example.org/article"
        val first = "$clean?msclkid=one"
        val second = "$clean?msclkid=two"
        val a = bookmarkId(clean)
        val b = bookmarkId(first)
        val c = bookmarkId(second)
        fun record(url: String) = newBookmark(bookmarkId(url), url).put("notes", url).revise()
        for ((left, right, expected) in listOf(
            Triple(record(clean), record(first), a),
            Triple(record(first), record(second), minOf(b, c)),
            Triple(record(first), record("https://short.example/link").put("resolvedUrl", second), b),
            Triple(record(clean).put("resolvedUrl", first.replace("article", "other")),
                record("https://example.org/other").put("resolvedUrl", clean),
                minOf(a, bookmarkId("https://example.org/other"))),
        )) {
            for ((local, remote) in listOf(left to right, right to left)) {
                Library(folder.newFile()).use { db ->
                    val replica = files(db)
                    db.applyRemote(local, null)
                    replica.apply(remote, "revision")
                    val winner = db.records(false).single { !it.getBoolean("deleted") }
                    assertEquals(expected, winner.getString("id"))
                    for (record in listOf(local, remote)) {
                        val key = record.getString("id")
                        assertEquals(key != expected, db.get(key)!!.getBoolean("deleted"))
                        assertTrue(winner.getString("notes").contains(record.getString("notes")))
                    }
                    assertEquals(remote.getString("version"), db.base(remote.getString("id"))!!.getString("version"))
                }
            }
        }
    }

    @Test fun deletedManifestIsRebuiltFromTheExactLocalRecordOrAcknowledgedBase() {
        val store = FolderStore(folder.newFolder())
        val media = folder.newFolder()
        val data = "snapshot".toByteArray()
        val hash = sha256(data)
        File(media, hash).writeBytes(data)
        val item = edit("photo").put("noteImages", JSONArray().put(hash))
        val manifest = item.pictureManifest()
        val key = pictureManifestKey(sha256(manifest))
        val wire = encodeSyncRecord(item) { _, _ -> }
        store.write(itemKey(id), wire, null)
        Library(folder.newFile(), media).use { db ->
            val files = PortableLibrary(db, folder.newFolder(), media)
            db.applyRemote(item, null)
            SyncEngine(files, store, { null }, {}).sync()
            assertArrayEquals(manifest, File(store.root, key).readBytes())
            assertEquals("photo", db.base(id)!!.getString("version"))

            db.edit(JSONObject().put("id", id).put("notes", "Local edit"))
            assertTrue(File(store.root, key).delete())
            val deletion = object : SyncStore by store {
                override fun changes(cursor: String?) =
                    SyncStore.Page(listOf(SyncStore.Change(key, null)), "removed", false)
            }
            SyncEngine(files, deletion, { null }, {}).sync()
            assertArrayEquals(manifest, File(store.root, key).readBytes())
            assertEquals("Local edit", db.base(id)!!.getString("notes"))
            assertNull(db.missingSyncFile())
        }
    }

    @Test fun missingManifestParksOnlyItsItemUntilAManifestOnlyChangeAfterRestart() {
        val media = folder.newFolder()
        val hash = sha256("snapshot".toByteArray())
        File(media, hash).writeText("snapshot")
        val item = edit("photo").put("noteImages", JSONArray().put(hash))
        val bytes = item.pictureManifest()
        val key = pictureManifestKey(sha256(bytes))
        val wire = encodeSyncRecord(item) { _, _ -> }
        for (upgraded in listOf(false, true)) {
            val store = FolderStore(folder.newFolder())
            val database = folder.newFile()
            val rev = store.write(itemKey(id), wire, null)
            val another = "https://example.org/another"
            val otherId = bookmarkId(another)
            val otherRev = store.write(itemKey(otherId), encodeRecord(newBookmark(otherId, another).revise()), null)
            var cursor: String? = null
            var page = SyncStore.Page(listOf(SyncStore.Change(itemKey(id), rev), SyncStore.Change(key, null),
                SyncStore.Change(itemKey(otherId), otherRev)), "missing", false)
            val source = object : SyncStore by store {
                override fun changes(cursor: String?) = page
            }
            fun sync(files: PortableLibrary) = SyncEngine(files, source, { cursor }, { cursor = it }).sync()
            Library(database, media).use { db ->
                val files = PortableLibrary(db, folder.newFolder(), media)
                if (upgraded) files.apply(decodeRecord(wire, id), rev)
                else db.applyRemote(edit("different").put("noteImages", JSONArray().put(hash)), null)
                val outbound = db.createNote("Send", "Outgoing", false)
                sync(files)
                assertEquals("missing", cursor)
                assertEquals(another, db.get(otherId)!!.getString("url"))
                assertTrue(File(store.root, itemKey(outbound)).exists())
                assertFalse(File(store.root, key).exists())
                assertArrayEquals(wire, File(store.root, itemKey(id)).readBytes())
                if (upgraded) assertEquals(PICTURE_POINTER + sha256(bytes), db.base(id)!!.getString("version"))
                else assertNull(db.base(id))
                assertEquals(0, db.pendingSync())
            }
            Library(database, media).use { db ->
                assertEquals(key, db.missingSyncFile())
                assertTrue(db.isSyncMissing(id))
                val revision = store.write(key, bytes, null)
                page = SyncStore.Page(listOf(SyncStore.Change(key, revision)), "repaired", false)
                sync(PortableLibrary(db, folder.newFolder(), media))
                assertEquals("repaired", cursor)
                assertNull(db.missingSyncFile())
                assertEquals(listOf(hash), db.get(id)!!.strings("noteImages"))
                assertEquals("photo", db.base(id)!!.getString("version"))
            }
        }
    }

    @Test fun resetPagesUseDiskAndAnAbandonedScanCannotHideAMissingFile() {
        val dbFile = folder.newFile()
        Library(dbFile).use { db ->
            db.applyRemote(base, null, JSONObject(base.toString()).put("_rev", "ack"))
            db.syncSeen(listOf(SyncStore.Change(itemKey(id), "ack")))
            androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(dbFile.absolutePath).use { disk ->
                disk.statement("SELECT id FROM sync_seen") {
                    assertTrue(step())
                    assertEquals(id, getText(0))
                }
            }
        }
        Library(dbFile).use { db ->
            val reset = object : SyncStore by FolderStore(folder.newFolder()) {
                override fun changes(cursor: String?): SyncStore.Page {
                    if (cursor != null) throw SyncStore.CursorReset()
                    return SyncStore.Page(emptyList(), "done", false)
                }
            }
            SyncEngine(files(db), reset, { "expired" }, {}).sync()
            assertEquals(itemKey(id), db.missingSyncFile())
        }
    }

    @Test fun nonOverlappingEditsKeepBothChangesAndRespectTagRemovals() {
        base.put("tags", JSONArray(listOf("Read"))).put("suggestions", JSONArray(listOf("Kotlin")))
        val mine = edit("mine").put("notes", "My note").put("tags", JSONArray())
            .put("dismissed", JSONArray(listOf("kotlin"))).put("suggestions", JSONArray())
        val remote = edit("other").put("title", "Manual").put("manualTitle", true)
            .put("tags", JSONArray(listOf("Read", "Mobile")))
        val merged = reconcile(base, mine, remote).record
        assertEquals("My note", merged.getString("notes"))
        assertEquals("Manual", merged.getString("title"))
        assertEquals(listOf("Mobile"), merged.strings("tags"))
        assertEquals(listOf("kotlin"), merged.strings("dismissed"))
        assertTrue(merged.strings("suggestions").isEmpty())
        assertNotEquals("mine", merged.getString("version"))
        assertNotEquals("other", merged.getString("version"))
    }

    @Test fun concurrentInferenceDoesNotDuplicateApprovedOrDismissedVariants() {
        val mine = edit("mine").put("tags", JSONArray().put("Libraries")).put("dismissed", JSONArray().put("User Guide"))
        val other = edit("other").put("suggestions", JSONArray(listOf("library", "user-guides", "Kotlin")))
        for (result in listOf(reconcile(base, mine, other), reconcile(base, other, mine))) {
            assertEquals(listOf("Libraries"), result.record.strings("tags"))
            assertEquals(listOf("Kotlin"), result.record.strings("suggestions"))
        }
    }

    @Test fun manualClearSurvivesAConcurrentGeneratedSummaryInEitherDirection() {
        base.put("summary", "Before")
        val cleared = edit("cleared").put("summary", "").put("manualSummary", true).put("summaryOrigin", "manual")
        val generated = edit("generated").put("summary", "Generated").put("summaryOrigin", "remote").put("text", "Article")
        for (result in listOf(reconcile(base, generated, cleared), reconcile(base, cleared, generated))) {
            assertEquals("", result.record.getString("summary"))
            assertEquals("manual", result.record.getString("summaryOrigin"))
            assertTrue(result.record.getBoolean("manualSummary"))
            assertEquals("Article", result.record.getString("text"))
        }
    }

    @Test fun importRetainsBothManualTextsWithoutDuplicatingReviewOnReplay() {
        val mine = edit("mine").put("notes", "Local notes").put("title", "Local title").put("manualTitle", true)
        val other = edit("other").put("notes", "Their notes").put("title", "Their title").put("manualTitle", true)
        val merged = reconcile(null, mine, other).record
        val notes = merged.getString("notes")
        assertEquals("Local title", merged.getString("title"))
        for (value in listOf("Local notes", "Their notes", "Their title")) assertTrue(notes.contains(value))
        val replay = reconcile(null, merged, other).record
        assertEquals(notes, replay.getString("notes"))
        assertEquals(merged.getString("version"), replay.getString("version"))
    }

    @Test fun mergingNotePicturesKeepsAdditionsAndRespectsRemovalWithoutChangingOfflineImages() {
        val removed = "a".repeat(64)
        val mine = "b".repeat(64)
        val theirs = "c".repeat(64)
        base.put("noteImages", JSONArray().put(removed))
        val left = edit("left").put("noteImages", JSONArray().put(mine))
        val right = edit("right").put("noteImages", JSONArray(listOf(removed, theirs))).put("images", JSONArray().put(removed))
        val merged = reconcile(base, left, right).record
        assertEquals(listOf(mine, theirs), merged.strings("noteImages"))
        assertEquals(listOf(removed), merged.strings("images"))
        assertEquals(merged.getString("version"), reconcile(base, merged, right).record.getString("version"))
        left.absorb(right)
        assertEquals(listOf(mine, removed, theirs), left.strings("noteImages"))
    }

    @Test fun conflictingLargeNotesAreRecoverableRatherThanTruncated() {
        val mine = edit("mine").put("notes", "a".repeat(65536))
        val other = edit("other").put("notes", "b".repeat(65536))
        val result = reconcile(base, mine, other)
        assertEquals(mine.getString("notes"), result.record.getString("notes"))
        assertEquals(other.getString("notes"), result.recovery?.getString("notes"))
    }

    @Test fun deletionWinsOverStaleEditButNotAnExplicitRestore() {
        val deleted = tombstone(id, 1234L)
        val stale = edit("offline").put("notes", "Need this later")
        for (result in listOf(reconcile(base, stale, deleted), reconcile(base, deleted, stale), reconcile(null, deleted, stale))) {
            assertTrue(result.record.getBoolean("deleted"))
            assertFalse(result.record.has("notes"))
            assertEquals("Need this later", result.recovery?.getString("notes"))
        }
        val restored = reconcile(deleted, deleted, edit("restored"))
        assertFalse(restored.record.getBoolean("deleted"))
        assertNull(restored.recovery)
        assertNull(reconcile(base, base, deleted).recovery)
    }

    @Test fun privateFieldsIdentityMismatchAndForgedSnapshotAreRejected() {
        val bytes = encodeRecord(base)
        assertThrows(IllegalStateException::class.java) { decodeRecord(bytes, "a".repeat(64)) }
        val changedUrl = edit("new").put("url", "https://other.example.org/")
        assertThrows(IllegalStateException::class.java) { decodeRecord(changedUrl.toString().toByteArray(), id) }
        assertThrows(IllegalStateException::class.java) { encodeRecord(edit("new").put("_rev", "local")) }
        val forged = edit("new").put("text", "Different text").put("contentHash", sha256("Before".toByteArray()))
        assertThrows(IllegalStateException::class.java) { decodeRecord(forged.toString().toByteArray(), id) }
    }

    private fun inspect(vararg entries: Pair<String, ByteArray>): Set<String> {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return ZipFile(file).use(::inspectArchive)
    }

    @Test fun archiveRequiresAllImagesAndVerifiesHashesRegardlessOfEntryOrder() {
        val content = "image bytes".toByteArray()
        val hash = sha256(content)
        val record = itemKey(id) to encodeRecord(edit("image").put("images", JSONArray(listOf(hash))))
        assertEquals(setOf(hash), inspect(imageKey(hash) to content, record))
        assertThrows(IllegalStateException::class.java) { inspect(record) }
        assertThrows(IllegalStateException::class.java) { inspect(record, imageKey(hash) to "corrupted".toByteArray()) }
    }

    @Test fun backupsMustSupplyEveryNotePictureAndCannotReferencePaths() {
        val data = "note picture".toByteArray()
        val hash = sha256(data)
        val record = edit("photo").put("noteImages", JSONArray().put(hash))
        val entry = itemKey(id) to encodeRecord(record)
        assertThrows(IllegalStateException::class.java) { inspect(entry) }
        assertEquals(setOf(hash), inspect(entry, imageKey(hash) to data))
        assertThrows(IllegalStateException::class.java) { encodeRecord(record.put("noteImages", JSONArray().put("../image"))) }
    }

    @Test fun largeSnapshotsSyncThroughAFourImageProjectionAndRecoverAfterUpgrade() {
        val store = FolderStore(folder.newFolder())
        val media = folder.newFolder()
        val large = folder.newFile().largePng()
        val hashes = (originals.values + tagged.take(3)).map { saveOriginal(media, it.inputStream()) } +
            large.inputStream().use { saveOriginal(media, it, jvmDisplays) }
        val preview = displayFile(media, hashes.last()).imageDigest()
        val record = edit("thread").put("text", "Long thread").put("images", JSONArray(hashes.take(8)))
            .put("noteImages", JSONArray().put(hashes.last()))
        Library(folder.newFile(), media).use { db ->
            db.applyRemote(record, null)
            SyncEngine(PortableLibrary(db, folder.newFolder(), media), store, { null }, {}).sync()
            for (hash in hashes) assertEquals(hash, File(store.root, imageKey(hash)).imageDigest())
            assertFalse(File(store.root, imageKey(preview)).exists())
            assertEquals(hashes.toSet(), File(store.root, "v1/media").list()!!.toSet())
        }
        val restored = folder.newFolder()
        Library(folder.newFile(), restored).use { db ->
            SyncEngine(PortableLibrary(db, folder.newFolder(), restored, jvmDisplays), store, { null }, {}).sync()
            for (hash in hashes) assertEquals(hash, File(restored, hash).imageDigest())
            assertEquals(preview, displayFile(restored, hashes.last()).imageDigest())
        }
        val wire = File(store.root, itemKey(id)).readBytes()
        val projection = decodeRecord(wire, id)
        assertEquals(hashes.take(4), projection.strings("images"))
        assertEquals(listOf(hashes.last()), projection.strings("noteImages"))
        assertEquals("Long thread", projection.getString("text"))
        assertFalse(projection.getString("version").startsWith(PICTURE_POINTER))
        assertEquals(record.keys().asSequence().toSet(), projection.keys().asSequence().toSet())
        val key = pictureManifestKey(sha256(record.pictureManifest()))
        val manifest = File(store.root, key)
        assertArrayEquals(record.pictureManifest(), manifest.readBytes())
        assertThrows(IllegalStateException::class.java) { decodeSyncRecord(wire, id) { "{}".toByteArray() } }
        projection.getJSONArray("images").put(0, hashes.last())
        assertThrows(IllegalStateException::class.java) {
            decodeSyncRecord(encodeRecord(projection), id) { manifest.readBytes() }
        }
        Library(folder.newFile(), media).use { db ->
            val files = PortableLibrary(db, folder.newFolder(), media)
            files.apply(decodeRecord(wire, id), sha256(wire))
            var changes = emptyList<SyncStore.Change>()
            val replica = object : SyncStore by store {
                override fun changes(cursor: String?) = SyncStore.Page(changes, "current", false)
            }
            val engine = SyncEngine(files, replica, { "current" }, {})
            engine.sync()
            assertEquals("thread", db.get(id)!!.getString("version"))
            assertEquals(hashes.take(8), db.get(id)!!.strings("images"))
            assertEquals(listOf(hashes.last()), db.get(id)!!.strings("noteImages"))
            assertTrue(manifest.delete())
            changes = listOf(SyncStore.Change(key, null))
            engine.sync()
            assertArrayEquals(record.pictureManifest(), manifest.readBytes())
        }
        assertThrows(IllegalStateException::class.java) {
            encodeRecord(edit("too many").put("images", JSONArray(List(25) { hashes.first() })))
        }
    }

    @Test fun strictV1ReaderSeesTextButOnlyV2CanDereferenceThePictureManifest() {
        val record = edit("photo").put("notes", "Meeting").put("noteImages", JSONArray().put("a".repeat(64)))
        val objects = mutableMapOf<String, ByteArray>()
        val wire = encodeSyncRecord(record) { key, bytes -> objects[key] = bytes }
        val text = decodeRecord(wire, id)
        // The pre-picture v1 reader rejects any extra property; the version is opaque.
        assertEquals(base.keys().asSequence().toSet(), text.keys().asSequence().toSet())
        assertEquals("Meeting", text.getString("notes"))
        val key = objects.keys.single()
        assertFalse(itemName.matches(key))
        assertTrue(key.startsWith("v2/attachments/"))
        val decoded = decodeSyncRecord(wire, id) { objects.getValue(it) }
        assertEquals("photo", decoded.getString("version"))
        assertEquals(record.strings("noteImages"), decoded.strings("noteImages"))
        assertThrows(IllegalStateException::class.java) {
            decodeSyncRecord(wire, id) { "{}".toByteArray() }
        }
        // Transitional v1 builds already published inline pictures. Reading these must not
        // request a manifest, either in Dropbox or in a self-contained v1 ZIP.
        val inline = encodeRecord(record)
        assertEquals(record.strings("noteImages"), decodeSyncRecord(inline, id) { error("unexpected") }.strings("noteImages"))
        assertThrows(IllegalStateException::class.java) { inspect(itemKey(id) to wire) }
    }

    @Test fun deletionManifestRejectsDuplicatesLiveRowsAndAmbiguousLegacyItems() {
        val name = "v2/tombstones.jsonl"
        val deleted = tombstone(id, 1)
        val line = "$deleted\n"
        assertThrows(IllegalStateException::class.java) { inspect(name to line.repeat(2).toByteArray()) }
        assertThrows(IllegalStateException::class.java) { inspect(name to "$base\n".toByteArray()) }
        assertThrows(IllegalStateException::class.java) { inspect(name to encodeRecord(deleted)) }
        assertThrows(IllegalStateException::class.java) {
            inspect(name to line.toByteArray(), itemKey(id) to encodeRecord(base))
        }
        assertTrue(inspect(itemKey(id) to encodeRecord(deleted)).isEmpty())
    }

    @Test fun archiveCannotSmuggleOutsidePathsOrOversizedMembers() {
        assertThrows(IllegalStateException::class.java) { inspect("v1/items/../../private.json" to encodeRecord(base)) }
        assertThrows(IllegalStateException::class.java) { inspect(itemKey(id) to ByteArray(OBJECT_LIMIT + 1)) }
    }
}
