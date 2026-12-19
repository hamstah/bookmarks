package dev.hamstah.bookmarks

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal fun SQLiteConnection.downgradeJobsTo(version: Int) {
    statement("DROP TABLE sync_seen") { step() }
    statement("DROP INDEX missing_manifests") { step() }
    statement("ALTER TABLE sync_missing DROP COLUMN manifest") { step() }
    statement("ALTER TABLE jobs DROP COLUMN generation") { step() }
    if (version == 7) {
        statement("ALTER TABLE jobs ADD COLUMN classifier INTEGER NOT NULL DEFAULT 0") { step() }
    } else {
        statement("ALTER TABLE jobs DROP COLUMN destination") { step() }
        statement("DROP TABLE sync_missing") { step() }
        statement("DROP INDEX picture_projections") { step() }
        statement("DROP TABLE identity_policy") { step() }
    }
    if (version < 5) statement("ALTER TABLE jobs DROP COLUMN failure") { step() }
    statement("PRAGMA user_version=$version") { step() }
}

class MigrationTest {
    @get:Rule val folder = TemporaryFolder()

    private val source = """[
      {"href":"https://example.org/cafe","description":"Café","extended":"第一行\nsecond line","time":"2021-07-14T00:00:00Z","tags":"Books .private books","toread":"yes","shared":"no","hash":"original"},
      {"href":"https://example.org/cafe","description":"Café","tags":"books","toread":"yes","shared":"no"},
      {"href":"https://example.org/no-tags","description":"Untagged","shared":"yes","tags":""},
      {"href":"not a URL","description":"Bad"}
    ]"""
    private val notes = """{"notes":[{"id":"abc","title":"Météo","text":"Lundi\nneige","created_at":"2021-04-15 12:34:56","updated_at":"2024-01-02 12:34:56"}]}"""
    private fun files(db: Library) = PortableLibrary(db, folder.newFolder(), folder.newFolder())
    private fun plan(db: Library, input: String) = ImportPlan(db, parseImport(input))
    private fun Library.rows(query: String) = list(query, "").getJSONArray("rows")
    private fun Library.select(query: String) = rows(query).getJSONObject(0)
    private fun JSONObject.choices(): List<Int> = getJSONArray("items").let { items ->
        List(items.length()) { items.getJSONObject(it).getInt("index") }
    }

    @Test fun importPreviewNeverWritesAndReplaysKeepEditsAndDeletions() {
        Library(folder.newFile()).use { db ->
            val import = plan(db, source)
            val preview = import.preview()
            assertEquals(listOf(0, 2), preview.choices())
            val duplicates = preview.getJSONArray("duplicates")
            assertEquals(1, duplicates.length())
            assertEquals("Café", duplicates.getJSONObject(0).getString("title"))
            assertEquals("https://example.org/cafe", duplicates.getJSONObject(0).getString("url"))
            assertEquals(1, preview.getInt("failed"))
            assertTrue(db.records(false).none())
            assertEquals(2, import.commit(setOf(""), preview.choices(), emptyList()).getInt("saved"))
            val cafe = db.select("is:unread tag:books")
            val id = cafe.getString("id")
            assertEquals(1626220800000L, cafe.getLong("savedAt"))
            assertEquals(listOf("books", ".private"), cafe.strings("tags").map(::searchKey))
            assertEquals("第一行\nsecond line", db.get(id)!!.getString("notes"))
            assertTrue(db.pending("extract").isEmpty())
            assertTrue(db.pending("enrich").isEmpty())
            db.delete(db.select("is:untagged").getString("id"))
            db.edit(JSONObject().put("id", id).put("notes", "Keep this edit"))
            val repeat = plan(db, source)
            val replay = repeat.preview()
            assertEquals(2, replay.getInt("conflicts"))
            assertEquals(1, replay.getJSONArray("duplicates").getJSONObject(0).getInt("index"))
            assertTrue(replay.choices().isEmpty())
            assertThrows(IllegalArgumentException::class.java) { repeat.commit(setOf(""), listOf(0), listOf("extra")) }
            assertEquals(1, db.rows("").length())
            assertEquals("Keep this edit", db.get(id)!!.getString("notes"))
        }
    }

    @Test fun braveShareWithOneExistingTabCountsOnlyItsTwoNumberedLinks() {
        Library(folder.newFile()).use { db ->
            val saved = "https://example.org/already-saved"
            val fresh = "https://example.org/new"
            db.capture(saved, "")
            val text = "1. $saved\n2. $fresh"
            val share = readShare(text, "brave://tabs") { "$text\ncontent://browser/preview" }
            assertEquals(listOf(saved, fresh), share.links)
            val batch = plan(db, share.text)
            val preview = batch.preview()
            val duplicates = preview.getJSONArray("duplicates")
            assertEquals(1, duplicates.length())
            assertEquals(saved, duplicates.getJSONObject(0).getString("url"))
            assertThrows(IllegalArgumentException::class.java) {
                batch.commit(setOf(""), listOf(duplicates.getJSONObject(0).getInt("index")), emptyList())
            }
            assertEquals(0, preview.getInt("conflicts"))
            assertEquals(0, preview.getInt("failed"))
            assertEquals(listOf(1), preview.choices())
            val row = preview.getJSONArray("items").getJSONObject(0)
            assertEquals(fresh, row.getString("url"))
            assertEquals("", row.getString("title"))
            assertEquals(1, batch.commit(setOf(""), preview.choices(), emptyList()).getInt("saved"))
            assertFalse(db.get(bookmarkId(fresh))!!.has("shared"))
        }
    }

    @Test fun braveTabsQueueOnlyEligibleSelectionsThenEnrichCapturedText() {
        val file = folder.newFile()
        val page = "https://example.org/article"
        Library(file).use { db ->
            val batch = plan(db, """1. $page
                |2. https://x.com/user/status/123
                |3. http://example.org/plain
                |4. https://example.org/unchecked
                |5. $page""".trimMargin())
            batch.preview()
            assertTrue(db.pending("extract").isEmpty())
            batch.commit(setOf(""), listOf(0, 1, 2), listOf("Trip"))
        }
        Library(file).use { db ->
            val job = db.pending("extract").single()
            assertEquals(page, job.getString("url"))
            db.complete("extract", job, JSONObject().put("title", "Hiking").put("text", "Mountain trails")
                .put("summary", "A guide to mountain trails"))
            val enrich = db.pending("enrich").single()
            assertEquals("A guide to mountain trails", enrich.getString("summary"))
            db.complete("enrich", enrich, JSONObject().put("suggestions", JSONArray().put("Outdoors")))
            assertEquals("Hiking", db.select("mountain tag:trip is:pending").getString("title"))
            assertTrue(db.pending("extract").isEmpty())
        }
    }

    @Test fun browserHtmlQueuesCaptureWhilePinboardHtmlStaysOffline() {
        Library(folder.newFile()).use { db ->
            for ((path, attributes) in listOf("browser" to "", "pinboard" to "PRIVATE='1'")) {
                val batch = plan(db, """<!DOCTYPE NETSCAPE-Bookmark-file-1><DL>
                    <DT><A HREF="https://example.org/$path" $attributes>Original</A></DL>""")
                batch.commit(setOf(""), batch.preview().choices(), emptyList())
            }
            val job = db.pending("extract").single()
            assertEquals("https://example.org/browser", job.getString("url"))
            db.complete("extract", job, JSONObject().put("title", "New page title").put("text", "Trail notes"))
            assertEquals("Original", db.select("trail").getString("title"))
        }
    }

    @Test fun duplicateOnlyPreviewsListEverySkippedRowInSourceOrder() {
        Library(folder.newFile()).use { db ->
            val a = "https://example.org/a"
            val b = "https://example.org/b"
            db.capture(a, "")
            db.capture(b, "")
            val batch = plan(db, "1. $b\n2. $a\n3. $b")
            val preview = batch.preview()
            assertTrue(preview.choices().isEmpty())
            val rows = preview.getJSONArray("duplicates")
            assertEquals(listOf(b, a, b), List(rows.length()) { rows.getJSONObject(it).getString("url") })
            assertThrows(IllegalArgumentException::class.java) { batch.commit(setOf(""), listOf(0), emptyList()) }
        }
    }

    @Test fun selectNonAdjacentSharedTabsWithoutSavingUncheckedOrDuplicateLinks() {
        Library(folder.newFile()).use { db ->
            val batch = plan(db, """1. Atlas https://example.org/a
                |2. Bikes https://example.org/b
                |3. Atlas https://example.org/a
                |4. Cities https://example.org/c
                |5. Deer https://example.org/d""".trimMargin())
            val preview = batch.preview()
            assertEquals(listOf(0, 1, 3, 4), preview.choices())
            assertEquals("Cities", preview.getJSONArray("items").getJSONObject(2).getString("title"))
            assertEquals("https://example.org/c", preview.getJSONArray("items").getJSONObject(2).getString("url"))
            for (bad in listOf(emptyList(), listOf(0, 0), listOf(0, 2), listOf(1, 9))) {
                assertThrows(IllegalArgumentException::class.java) { batch.commit(setOf(""), bad, emptyList()) }
                assertTrue(db.records(false).none())
            }
            val result = batch.commit(setOf(""), listOf(0, 3), listOf("Weekend"))
            assertEquals(2, result.getInt("saved"))
            assertEquals(1, result.getInt("skipped"))
            assertEquals(2, db.rows("tag:Weekend").length())
            assertNotNull(db.get(bookmarkId("https://example.org/a")))
            assertNotNull(db.get(bookmarkId("https://example.org/c")))
            assertNull(db.get(bookmarkId("https://example.org/b")))
            assertNull(db.get(bookmarkId("https://example.org/d")))
        }
    }

    @Test fun folderChangesPreserveSourceIdentityAndRejectHiddenRows() {
        Library(folder.newFile()).use { db ->
            val batch = plan(db, """<!DOCTYPE NETSCAPE-Bookmark-file-1><DL>
                <DT><H3>Personal</H3><DL><DT><A HREF="https://example.org/a">Private title</A></DL>
                <DT><H3>Work</H3><DL><DT><A HREF="https://example.org/a">Work title</A></DL>
                <DT><H3>Study</H3><DL><DT><A HREF="https://example.org/b">Study</A></DL></DL>""")
            assertEquals(listOf(0, 2), batch.preview().choices())
            val scope = setOf("Work", "Study")
            assertEquals(listOf(1, 2), batch.preview(scope).choices())
            assertThrows(IllegalArgumentException::class.java) { batch.commit(scope, listOf(0), emptyList()) }
            assertEquals(1, batch.commit(scope, listOf(1), emptyList()).getInt("saved"))
            assertEquals("Work title", db.select("").getString("title"))
            assertNull(db.get(bookmarkId("https://example.org/b")))
        }
    }

    @Test fun folderSelectionIsScopedAndCommitRechecksConcurrentChanges() {
        val html = """<!DOCTYPE NETSCAPE-Bookmark-file-1><DL><p>
            <DT><H3>Work</H3><DL><p><DT><A HREF="https://example.org/a">A</A>
            <DT><H3>Team</H3><DL><p><DT><A HREF="https://example.org/b">B</A></DL><p></DL><p>
            <DT><H3>Workshop</H3><DL><p><DT><A HREF="https://example.org/c">C</A></DL></DL>"""
        Library(folder.newFile()).use { db ->
            val batch = plan(db, html)
            val scope = setOf("Work", "Work / Team")
            assertEquals(listOf(0, 1, 2), batch.preview().choices())
            val rows = batch.preview(scope).choices()
            assertEquals(listOf(0, 1), rows)
            assertThrows(IllegalStateException::class.java) { batch.commit(setOf("Workshop"), rows, emptyList()) }
            db.capture("https://example.org/a", "Existing")
            val result = batch.commit(scope, rows, listOf("Imported", "imported"))
            assertEquals(1, result.getInt("saved"))
            assertEquals(1, result.getInt("skipped"))
            assertEquals(listOf("Imported"), db.select("tag:imported").strings("tags"))
            assertEquals("B", db.select("tag:imported").getString("title"))
            assertEquals(2, db.rows("").length())
            assertNull(db.get(bookmarkId("https://example.org/c")))
        }
    }

    @Test fun bulkReviewIsAtomicAndTagRenameMergesWithoutLosingDecisions() {
        Library(folder.newFile()).use { db ->
            val ids = (1..2).map { n ->
                val id = db.capture("https://example.org/$n", "").getString("id")
                db.edit(JSONObject().put("id", id).put("tags", JSONArray(listOf("Hiking", "Trips")))
                    .put("suggestions", JSONArray(listOf("Travel", "Ocean"))))
                id
            }
            val stale = db.rows("is:pending")
            db.edit(JSONObject().put("id", stale.getJSONObject(1).getString("id")).put("notes", "new"))
            assertThrows(IllegalStateException::class.java) { db.bulk("approve", stale, "", "") }
            assertEquals(2, db.rows("is:pending").length())
            val selection = db.rows("is:pending")
            db.bulk("approve", JSONArray().put(selection.get(0)), "", "")
            db.bulk("dismiss", db.rows("is:pending"), "", "")
            assertEquals(0, db.rows("is:pending").length())
            assertEquals(1, db.rows("tag:travel").length())
            assertEquals(2, db.bulk("renameTag", JSONArray(), "trips", "hiking"))
            assertEquals(0, db.rows("tag:trips").length())
            assertEquals(2, db.rows("tag:hiking").length())
            for (id in ids) assertEquals(1, db.get(id)!!.strings("tags").count { it.equals("Hiking", true) })
            db.bulk("addTag", db.rows(""), "Group", "")
            assertEquals(2, db.tagList().getJSONObject(0).getInt("count"))
            db.bulk("removeTag", db.rows(""), "Group", "")
            db.bulk("deleteTag", JSONArray(), "Hiking", "")
            db.bulk("unread", db.rows(""), "", "")
            assertEquals(2, db.rows("is:unread").length())
            db.bulk("read", db.rows(""), "", "")
            assertEquals(0, db.rows("is:unread").length())
            db.bulk("delete", db.rows("is:untagged"), "", "")
            assertEquals(1, db.rows("").length())
        }
    }

    @Test fun migratesVersionOneCardsWithoutChangingSyncVersion() {
        val file = folder.newFile()
        val doc = newBookmark(bookmarkId("https://example.org/"), "https://example.org/").revise()
            .put("suggestions", JSONArray().put("Maps")).put("text", "Offline")
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.statement("CREATE TABLE bookmarks(rid INTEGER PRIMARY KEY, id TEXT, version TEXT, title_key TEXT, has_text INTEGER, saved_at INTEGER, deleted INTEGER, data TEXT, card TEXT)") { step() }
            sql.statement("CREATE TABLE sync_state(id TEXT PRIMARY KEY, version TEXT, data TEXT)") { step() }
            sql.statement("INSERT INTO bookmarks VALUES(1, ?, ?, '', 1, 0, 0, ?, ?)", doc.getString("id"), doc.getString("version"), doc.toString(), JSONObject().put("id", doc.get("id")).toString()) { step() }
            sql.statement("CREATE TABLE jobs(queue INTEGER PRIMARY KEY, attempts INTEGER, available INTEGER)") { step() }
            sql.statement("PRAGMA user_version=1") { step() }
        }
        Library(file).use { db ->
            assertEquals(listOf("Maps"), db.select("is:pending is:offline").strings("suggestions"))
            assertEquals(doc.getString("version"), db.get(doc.getString("id"))!!.getString("version"))
        }
    }

    @Test fun versionTwoUpgradeKeepsOldBookmarksAndTheirSyncVersions() {
        val file = folder.newFile()
        val url = "https://example.org/old"
        val id = bookmarkId(url)
        val legacy = newBookmark(id, url).put("shared", true).put("unread", true).revise()
        Library(file).use { db -> assertTrue(db.applyRemote(legacy, null)) }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.statement("DROP TABLE sync_outbox") { step() }
            sql.statement("ALTER TABLE bookmarks ADD COLUMN shared INTEGER NOT NULL DEFAULT 0") { step() }
            sql.statement("CREATE INDEX by_shared ON bookmarks(saved_at DESC, rid DESC) WHERE deleted = 0 AND shared = 1") { step() }
            sql.downgradeJobsTo(2)
        }
        Library(file).use { db ->
            assertEquals(legacy.getString("version"), db.select("is:unread").getString("version"))
            val record = decodeRecord(encodeRecord(db.get(id)!!), id)
            assertEquals(url, record.getString("url"))
            val preview = plan(db, url).preview()
            assertEquals(1, preview.getInt("conflicts")) // Read-later still differs.
            db.edit(JSONObject().put("id", id).put("unread", false))
            assertEquals(1, plan(db, url).preview().getJSONArray("duplicates").length())
        }
    }

    @Test fun versionFourUpgradeKeepsFailedUrlsAndAllowsTargetedRetry() {
        val file = folder.newFile()
        val url = "https://example.org/old"
        Library(file).use { db ->
            db.capture(url, "")
            db.defer("extract", db.pending("extract").single(), Long.MAX_VALUE, "Old failure")
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.downgradeJobsTo(4)
        }
        Library(file).use { db ->
            val failure = db.processing(0, 0).getJSONArray("failures").getJSONObject(0)
            assertEquals(url, failure.getString("url"))
            assertTrue(failure.getString("message").contains("previous app version"))
            db.resolveJob(failure.getString("queue"), failure.getInt("attempts"), "retry")
            assertEquals(url, db.pending("extract").single().getString("url"))
        }
    }

    @Test fun versionFiveParksOnlyDeferredWebsite403sAndKeepsAttemptsAndSyncVersion() {
        val file = folder.newFile()
        val blocked = "https://example.org/blocked"
        val ready = "https://example.org/ready"
        val original = Library(file).use { db ->
            db.capture(ready, "")
            db.capture(blocked, "Shared text")
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.downgradeJobsTo(5)
            // Even an elapsed, positive retry time needs browser capture. A reset
            // extraction and a provider failure with the very same message do not.
            sql.statement("""UPDATE jobs SET attempts = 3, failure = 'Website returned HTTP 403.',
                available = CASE WHEN kind = 'enrich' THEN ? WHEN id = ? THEN 1 ELSE 0 END""",
                Long.MAX_VALUE, original.getString("id")) { step() }
        }
        Library(file).use { db ->
            val state = db.processing(0, 0)
            assertEquals(1, state.getInt("browser"))
            val parked = state.getJSONArray("browserJobs").getJSONObject(0)
            assertEquals(blocked, parked.getString("url"))
            assertEquals(3, parked.getInt("attempts"))
            assertEquals(original.getString("version"), db.nextBrowserCapture(0)!!.getString("version"))
            assertEquals(ready, db.pending("extract").single().getString("url"))
            val deferred = state.getJSONArray("failures").getJSONObject(0)
            assertEquals("enrich", deferred.getString("kind"))
            assertEquals(Long.MAX_VALUE, deferred.getLong("retryAt"))
        }
    }

    @Test fun versionSixWithoutAnyNewProjectionsKeepsDataJobsBasesAndOutbox() {
        val file = folder.newFile()
        val url = "https://example.org/article?msclkid=old"
        val id = bookmarkId(url)
        val legacy = newBookmark(id, url).put("notes", "Before").revise()
        val dirty = Library(file).use { db ->
            db.applyRemote(legacy, null, JSONObject(legacy.toString()).put("_rev", "ack"))
            db.capture("https://example.org/new", "").getString("id")
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.downgradeJobsTo(6)
            // v6 indexed explicit redirects but not cleaned projections.
            sql.statement("DELETE FROM aliases") { step() }
            sql.statement("""SELECT name FROM sqlite_schema WHERE name IN
                ('sync_missing','picture_projections','identity_policy','sync_seen','missing_manifests')""") {
                assertFalse(step())
            }
            sql.statement("SELECT name FROM pragma_table_info('jobs')") {
                assertEquals(listOf("queue", "kind", "id", "version", "attempts", "available", "failure"),
                    buildList { while (step()) add(getText(0)) })
            }
        }
        Library(file).use { db ->
            assertEquals(legacy.toString(), db.get(id).toString())
            assertEquals("ack", db.base(id)!!.getString("_rev"))
            assertEquals(id, db.capture("https://example.org/article", "").getString("id"))
            assertEquals(dirty, db.pending("extract").single().getString("id"))
            assertEquals(dirty, db.records(true).single().getString("id"))
            assertNull(db.missingSyncFile())
            assertTrue(db.projectedSyncIds().none())
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.statement("""SELECT name FROM sqlite_schema WHERE name IN
                ('sync_missing','picture_projections','identity_policy','sync_seen')""") {
                assertEquals(setOf("sync_missing", "picture_projections", "identity_policy", "sync_seen"),
                    buildSet { while (step()) add(getText(0)) })
            }
        }
    }

    @Test fun versionSevenPreservesMissingItemsAndResetsUnverifiableClassifierCheckpoints() {
        val file = folder.newFile()
        val id = Library(file).use { db ->
            db.capture("https://example.org/old", "Shared").getString("id")
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.downgradeJobsTo(7)
            sql.statement("UPDATE jobs SET classifier = 1 WHERE kind = 'enrich'") { step() }
            sql.statement("INSERT INTO sync_missing VALUES (?)", id) { step() }
            sql.statement("DELETE FROM sync_outbox") { step() }
        }
        Library(file).use { db ->
            assertEquals(itemKey(id), db.missingSyncFile())
            assertEquals(0, db.pendingSync())
            assertEquals(id, db.pending("enrich").single().getString("id"))
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.statement("SELECT generation FROM jobs WHERE kind = 'enrich'") {
                assertTrue(step())
                assertEquals("", getText(0))
            }
        }
    }

    @Test fun versionThreeUpgradeQueuesOnlyUnacknowledgedVersionsAndDeletions() {
        val file = folder.newFile()
        val dirty = Library(file).use { db ->
            val ids = List(3) { db.createNote("Note $it", "Local copy", false) }
            db.records(true).forEach(db::acknowledge)
            db.edit(JSONObject().put("id", ids[1]).put("notes", "Change"))
            db.delete(ids[2])
            ids.drop(1)
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql ->
            sql.statement("DROP TABLE sync_outbox") { step() }
            sql.downgradeJobsTo(3)
        }
        Library(file).use { db ->
            assertEquals(2, db.pendingSync())
            assertEquals(dirty, db.records(true).map { it.getString("id") }.toList())
            db.records(true).forEach(db::acknowledge)
        }
        Library(file).use { db -> assertEquals(0, db.pendingSync()) }
    }

    @Test fun picturesRoundTripThroughTheSyncStoreAndBackupForBothKindsOfNote() {
        val storage = FolderStore(folder.newFolder())
        val archive = folder.newFile()
        val data = "local image".toByteArray()
        val hash = sha256(data)
        fun sync(files: PortableLibrary) = SyncEngine(files, storage, { null }, {}).sync()
        fun withMedia(db: Library): PortableLibrary {
            // The desktop test runtime has no Android codecs. Reuse an already verified local rendition.
            val media = folder.newFolder()
            File(media, hash).writeBytes(data)
            return PortableLibrary(db, folder.newFolder(), media)
        }
        val media = folder.newFolder()
        File(media, hash).writeBytes(data)
        val ids = Library(folder.newFile(), media).use { db ->
            val note = db.createNote("Map", "", false, listOf(hash))
            val bookmark = db.capture("https://example.org/plan", "", noteImages = listOf(hash))
            sync(PortableLibrary(db, folder.newFolder(), media))
            assertArrayEquals(data, File(storage.root, imageKey(hash)).readBytes())
            listOf(note, bookmark.getString("id"))
        }
        Library(folder.newFile()).use { db ->
            val files = withMedia(db)
            // An upgraded phone already has the text-only v1 projection and the exact head
            // revision. A second (fresh) item must hydrate from the ordinary listing as well.
            val old = ids.first()
            storage.read(itemKey(old))!!.use { file ->
                val projection = decodeRecord(file.body.objectBytes(), old)
                assertFalse(projection.has("noteImages"))
                assertEquals("Map", projection.getString("title"))
                files.apply(projection, file.revision)
            }
            sync(files)
            assertEquals(0, db.pendingSync())
            for (id in ids) assertEquals(listOf(hash), db.get(id)!!.strings("noteImages"))
            Backup(files, folder.root).exportTo(archive.outputStream())
        }
        java.util.zip.ZipFile(archive).use { zip ->
            assertEquals(setOf(hash), inspectArchive(zip))
            for (id in ids) {
                assertNull(zip.getEntry(itemKey(id)))
                assertNotNull(zip.getEntry("v2/items/$id.json"))
            }
        }
        Library(folder.newFile()).use { db ->
            Backup(withMedia(db), folder.root).importFrom(archive.inputStream())
            for (id in ids) assertEquals(listOf(hash), db.get(id)!!.strings("noteImages"))
        }
    }

    @Test fun offlineImportSyncExportAndRestoreKeepNotesFlagsAndRecoveryCopies() {
        val archive = folder.newFile()
        val origin = folder.newFile()
        val storage = FolderStore(folder.newFolder())
        fun sync(files: PortableLibrary) {
            var checkpoint: String? = null
            SyncEngine(files, storage, { checkpoint }, { checkpoint = it }).sync()
            assertNotNull(checkpoint)
        }
        Library(origin).use { db ->
            for (input in listOf(source, notes)) {
                val batch = plan(db, input)
                val preview = batch.preview()
                batch.commit(setOf(""), preview.choices(), emptyList())
            }
            val local = db.createNote("Offline", "Système solaire", true)
            db.edit(JSONObject().put("id", local).put("notes", "Astronomie"))
            db.requeue("extract")
            assertTrue(db.pending("extract").none { it.optBoolean("note") })
            assertThrows(IllegalArgumentException::class.java) { db.capturePage(local) }
            sync(files(db))
            assertTrue(db.records(true).none())
        }
        Library(folder.newFile()).use { db ->
            val replica = files(db)
            sync(replica)
            assertEquals(4, db.rows("").length())
            assertEquals("Offline", db.select("is:note is:unread astronomie").getString("title"))
            val note = db.select("is:note neige").getString("id")
            val before = db.get(note)!!
            assertTrue(before.getString("pinboard").contains("2024-01-02"))
            Backup(replica, folder.root).exportTo(archive.outputStream())
            db.delete(note)
            archive.inputStream().use { Backup(replica, folder.root).importFrom(it) }
            assertTrue(db.get(note)!!.getBoolean("deleted"))
            Backup(replica, folder.root).exportTo(archive.outputStream())
        }
        Library(folder.newFile()).use { db ->
            val restored = files(db)
            Backup(restored, folder.root).importFrom(archive.inputStream())
            assertEquals("Café", db.select("is:unread second").getString("title"))
            assertEquals("Offline", db.select("is:note astronomie").getString("title"))
            val copy = restored.recoveryDir.listFiles()!!.single()
            assertEquals("Lundi\nneige", decodeRecord(copy.readBytes(), copy.name.substringBefore('-')).getString("notes"))
        }
    }

}

// Exercise the same conditional writes and portable bytes as a remote store without credentials.
internal class FolderStore(val root: File) : SyncStore {
    override fun changes(cursor: String?): SyncStore.Page {
        val changes = root.walk().filter { it.isFile }.map {
            SyncStore.Change(it.relativeTo(root).path, it.imageDigest())
        }.toList()
        return SyncStore.Page(changes, changes.size.toString(), false)
    }
    override fun read(key: String): SyncStore.Download? {
        val file = File(root, key)
        if (!file.exists()) return null
        return SyncStore.Download(file.imageDigest(), file.inputStream())
    }
    override fun write(key: String, bytes: ByteArray, expectedVersion: String?): String {
        val file = File(root, key)
        val version = if (file.exists()) file.imageDigest() else null
        if (version != expectedVersion) throw SyncStore.Conflict()
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
        return sha256(bytes)
    }
    override fun writeImage(key: String, file: File) {
        val target = File(root, key)
        if (target.exists()) throw SyncStore.Conflict()
        file.copyTo(target)
    }
}
