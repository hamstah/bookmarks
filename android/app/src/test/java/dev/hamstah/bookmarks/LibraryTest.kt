package dev.hamstah.bookmarks

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var db: Library

    @Before fun open() { db = Library(folder.newFile("bookmarks.db")) }
    @After fun close() { if (::db.isInitialized) db.close() }

    private fun ids(query: String) = db.list(query, "").pageIds()

    @Test fun deletedPostSurvivesImportButExplicitShareRestoresIt() {
        val url = "https://mobile.twitter.com/user/status/18446744073709551615?s=20"
        val alias = "https://x.com/i/web/status/18446744073709551615"
        val first = db.capture(url, url)
        val id = first.getString("id")
        assertEquals("", first.getString("summary"))
        assertTrue(db.pending("extract").isEmpty())
        assertTrue(db.pending("enrich").isEmpty())
        assertTrue(db.capture(alias, "A supplied description\n$alias").getBoolean("duplicate"))
        assertEquals(listOf(id), ids("descr"))
        val job = db.pending("enrich").single()
        db.delete(id)
        db.complete("enrich", job, JSONObject().put("summary", "late"))
        db.capture(alias, "", imported = true)
        assertTrue(ids("").isEmpty())
        assertTrue(ids("descr").isEmpty())
        assertFalse(db.get(id)!!.has("text"))
        assertFalse(db.capture(alias, "").getBoolean("duplicate"))
        assertEquals(listOf(id), ids(""))
    }

    @Test fun staleDraftAndLateJobsCannotOverwriteUserDecisions() {
        val draft = db.capture("https://example.org/a", "A brief description")
        val extract = db.pending("extract").single()
        val stale = db.pending("enrich").single()
        db.complete("extract", extract, JSONObject().put("title", "Article").put("text", "New body").put("summary", "Fresh excerpt"))
        db.complete("enrich", stale, JSONObject().put("summary", "Obsolete inference"))
        db.edit(JSONObject(draft.toString()).put("original", draft).put("notes", "Keep this"))
        val id = draft.getString("id")
        assertEquals("Article", db.get(id)!!.getString("title"))
        assertEquals("Fresh excerpt", db.get(id)!!.getString("summary"))
        db.edit(JSONObject().put("id", id).put("summary", "").put("dismissed", JSONArray().put("SPAM")))
        db.complete("enrich", db.pending("enrich").single(), JSONObject().put("summary", "Unwanted")
            .put("suggestions", JSONArray().put("spam").put("Science").put("science")))
        val item = db.get(id)!!
        assertTrue(item.getBoolean("manualSummary"))
        assertEquals("", item.getString("summary"))
        assertEquals("Keep this", item.getString("notes"))
        assertEquals(listOf("science"), item.strings("suggestions").map { it.lowercase() })
        assertTrue(ids("spam").isEmpty())
        assertTrue(ids("tag:science").isEmpty())
        assertEquals(listOf(id), ids("scie"))
    }

    @Test fun autoSuggestionsArePendingUntilReviewedAndSurviveConcurrentEdits() {
        val earlier = db.capture("https://x.com/user/status/11", "").getString("id")
        db.edit(JSONObject().put("id", earlier).put("tags", JSONArray().put("City Guides")))
        val id = db.capture("https://x.com/user/status/12", "Guide to cycling and city travel").getString("id")
        db.edit(JSONObject().put("id", id).put("tags", JSONArray().put("Personal")))
        val job = db.pending("enrich").single()
        val patch = modelPatch(job, db.tags(), "local",
            ModelResult("Cycling routes.", listOf("city guide", "personal", "cities", "cycling")), emptyList())
        db.complete("enrich", job, patch)
        val before = db.get(id)!!
        assertEquals(listOf("Personal"), before.strings("tags"))
        assertEquals(listOf("City Guides", "cities", "cycling"), before.strings("suggestions"))
        assertEquals(listOf(earlier), ids("tag:\"City Guides\""))
        db.edit(JSONObject().put("id", id).put("tags", JSONArray(listOf("Personal", "City Guide", "New"))))
        db.edit(JSONObject().put("id", id).put("version", before.getString("version")).put("original", before)
            .put("tags", JSONArray(listOf("Personal", "City Guides", "cycling")))
            .put("dismissed", JSONArray().put("cities")).put("suggestions", JSONArray()))
        val saved = db.get(id)!!
        assertEquals(listOf("Personal", "City Guide", "New", "cycling"), saved.strings("tags"))
        assertTrue(saved.strings("suggestions").isEmpty())
        assertEquals(listOf(id), ids("tag:cycling"))
        db.requeue("enrich")
        val next = db.pending("enrich").single()
        db.complete("enrich", next, JSONObject().put("suggestions", JSONArray(listOf("city", "cycling", "city-guides", "Travel"))))
        assertEquals(saved.strings("tags"), db.get(id)!!.strings("tags"))
        assertEquals(listOf("Travel"), db.get(id)!!.strings("suggestions"))
    }

    @Test fun pageCaptureAutomaticallyQueuesSuggestionsAndKeepsUnreviewedProposals() {
        val id = db.capture("https://example.org/article", "").getString("id")
        assertTrue(db.pending("enrich").isEmpty())
        db.complete("extract", db.pending("extract").single(), JSONObject().put("text", "Illustrated gardens"))
        db.complete("enrich", db.pending("enrich").single(), JSONObject().put("suggestions", JSONArray().put("Gardens")))
        db.requeue("enrich")
        db.complete("enrich", db.pending("enrich").single(),
            JSONObject().put("suggestions", JSONArray(listOf("garden", "Art"))))
        assertEquals(listOf("Gardens", "Art"), db.get(id)!!.strings("suggestions"))
        assertTrue(db.get(id)!!.strings("tags").isEmpty())
    }

    @Test fun searchUsesLiteralPrefixesAndExactFiltersWithoutReturningSnapshot() {
        val id = db.capture("https://example.org/a", "a café astronomy notebook").getString("id")
        db.capture("https://sub.example.org/b", "astronomy café")
        db.edit(JSONObject().put("id", id).put("tags", JSONArray().put("Night   Sky").put("l'art")))
        val query = "site:EXAMPLE.org tag:\"night sky\" cAfE astr*"
        val row = db.list(query, "").getJSONArray("rows").getJSONObject(0)
        assertEquals(id, row.getString("id"))
        assertFalse(row.has("text"))
        assertTrue(row.getString("snippet").contains("astronomy"))
        assertTrue(ids("tag:night").isEmpty())
        assertEquals(listOf(id), ids("tag:l'art"))
        assertTrue(ids("\" ) OR NEVERPRESENT -- *").isEmpty())
        assertTrue(ids("tag:\"x' OR 1 = 1 --\"").isEmpty())
        assertTrue(ids("***\"(").isEmpty())
        assertEquals(listOf(id), ids("site:example.org"))
    }

    @Test fun badgesTrackIndividualVersionsIndependentlyOfOfflineCopiesAndHiddenChanges() {
        val link = db.capture("https://example.org/a", "")
        val id = link.getString("id")
        val note = db.createNote("Note", "Saved locally", false)
        val hidden = db.createNote("Hidden", "Outside this page", false)
        val ids = JSONArray(listOf(id, note)).toString()
        fun badges() = db.syncSnapshot(ids).getJSONObject("synced")

        db.acknowledge(link)
        assertTrue(badges().getBoolean(id))
        assertFalse(badges().getBoolean(note))
        assertFalse(badges().has(hidden))
        assertEquals(2, db.syncSnapshot(ids).getInt("pending"))

        db.complete("extract", db.pending("extract").single(), JSONObject().put("text", "Offline article"))
        db.acknowledge(link)
        assertFalse(badges().getBoolean(id))
        db.acknowledge(db.get(id)!!)
        db.acknowledge(db.get(note)!!)
        assertTrue(badges().getBoolean(id))
        assertTrue(badges().getBoolean(note))
        db.delete(note)
        assertFalse(badges().has(note))
        assertEquals(2, db.syncSnapshot("[]").getInt("pending"))
    }

    @Test fun staleAcknowledgmentCannotHideNewerEditsAndFailedCasLeavesBaseIntact() {
        val id = db.capture("https://example.org/a", "").getString("id")
        val uploaded = db.records(true).single()
        assertEquals(1, db.pendingSync())
        db.edit(JSONObject().put("id", id).put("notes", "Newer edit"))
        db.acknowledge(JSONObject(uploaded.toString()).put("_rev", "r1"))
        val local = db.records(true).single()
        assertEquals(1, db.pendingSync())
        assertEquals("Newer edit", local.getString("notes"))
        assertFalse(local.has("_rev"))
        val remote = JSONObject(uploaded.toString()).put("version", "remote").put("title", "Remote title")
        val ack = JSONObject(remote.toString()).put("_rev", "r2")
        assertFalse(db.applyRemote(remote, uploaded.getString("version"), ack))
        assertEquals("r1", db.base(id)!!.getString("_rev"))
        assertTrue(db.applyRemote(remote, local.getString("version"), ack))
        assertEquals(0, db.pendingSync())
        assertTrue(db.records(true).none())
        assertTrue(ids("newer").isEmpty())
        assertEquals(listOf(id), ids("remote"))
        db.resetSync()
        assertEquals(1, db.pendingSync())
        assertNull(db.base(id))
        assertEquals(id, db.records(true).single().getString("id"))
    }

    @Test fun redirectedPostKeepsBothSetsOfAnnotationsAndStopsWebExtraction() {
        val short = "https://short.example/42"
        val canonical = "https://x.com/author/status/42"
        val one = db.capture(short, "").getString("id")
        val two = db.capture(canonical, "").getString("id")
        db.edit(JSONObject().put("id", one).put("notes", "First").put("tags", JSONArray().put("source")))
        db.edit(JSONObject().put("id", two).put("notes", "Second").put("tags", JSONArray().put("target")))
        db.complete("extract", db.pending("extract").single(), JSONObject().put("resolvedUrl", canonical))
        assertEquals(listOf(two), ids("first second tag:source tag:target"))
        assertTrue(db.get(one)!!.getBoolean("deleted"))
        assertEquals(two, db.capture(short, "").getString("id"))
        db.requeue("extract")
        assertTrue(db.pending("extract").isEmpty())
    }

    @Test fun reconfiguredJobRejectsOldResponseEvenAtSameEditVersion() {
        db.capture("https://example.org/a", "")
        val old = db.pending("extract").single()
        db.defer("extract", old, Long.MAX_VALUE, "Network unavailable")
        assertTrue(db.pending("extract").isEmpty())
        db.requeue("extract")
        db.complete("extract", old, JSONObject().put("title", "Obsolete"))
        assertTrue(ids("obsolete").isEmpty())
        db.complete("extract", db.pending("extract").single(), JSONObject())
        assertTrue(db.pending("extract").isEmpty())
    }

    @Test fun captureMissingBackfillsOldImportsWithoutRefetchingSnapshots() {
        fun link(url: String) = newBookmark(bookmarkId(url), url).revise()
        val missing = link("https://example.org/old").put("notes", "Keep this")
        val removed = link("https://example.org/removed")
        db.importRows(listOf(
            missing, removed,
            link("https://example.org/text").put("text", "Offline copy"),
            link("https://example.org/image").put("images", JSONArray().put("a".repeat(64))),
            link("http://example.org/insecure"),
            link("https://x.com/user/status/123"),
            link("https://short.example/post").put("resolvedUrl", "https://twitter.com/user/status/456")
        ), capturePages = false)
        db.delete(removed.getString("id"))
        db.createNote("Note", "Not a web page", false)
        assertEquals(1, db.captureMissing())
        val job = db.pending("extract").single()
        assertEquals(missing.getString("id"), job.getString("id"))
        assertEquals(missing.getString("version"), job.getString("version"))
        db.complete("extract", job, JSONObject().put("text", "Captured article").put("summary", "Overview"))
        assertEquals(0, db.captureMissing())
        assertEquals("Keep this", db.pending("enrich").single().getString("notes"))
        assertEquals(listOf(job.getString("id")), ids("is:offline captured"))
    }

    @Test fun captureMissingPreservesInflightAndDeferredJobsAcrossBatches() {
        db.capture("https://example.org/delayed", "")
        db.defer("extract", db.pending("extract").single(), Long.MAX_VALUE, "Timeout")
        db.capture("https://example.org/running", "")
        val running = db.pending("extract").single()
        db.processingJob("extract", running.getLong("_job"))
        val links = List(12) { "https://example.org/old/$it" }
        db.importRows(links.map { newBookmark(bookmarkId(it), it).revise() }, capturePages = false)
        assertEquals(12, db.captureMissing())
        assertEquals(0, db.captureMissing())
        val status = db.processing(0, 0)
        assertEquals(1, status.getInt("active"))
        assertEquals(1, status.getInt("retry"))
        assertEquals(12, status.getInt("queued"))
        db.complete("extract", running, JSONObject().put("text", "In flight"))
        assertEquals(listOf(running.getString("id")), ids("is:offline flight"))
    }

    @Test fun processingReadsCommittedJobsWhileRestoreHoldsTheWriter() {
        val item = db.capture("https://example.org/queued", "")
        val reader = Executors.newSingleThreadExecutor()
        try {
            db.restore { write ->
                write(tombstone(item.getString("id"), 1234), item)
                val status = reader.submit<JSONObject> { db.processing(0, 0) }
                assertEquals(1, status.get(2, TimeUnit.SECONDS).getInt("queued"))
            }
            assertEquals(0, db.processing(0, 0).getInt("total"))
        } finally {
            reader.shutdownNow()
        }
    }

    @Test fun processingCountsBookmarksAcrossBatchesAndNeverCountsOneTwice() {
        fun counts() = db.processing(0, 0)
        assertEquals(0, counts().getInt("total"))
        val first = db.capture("https://example.org/shared", "A supplied description").getString("id")
        repeat(12) { db.capture("https://example.org/$it", "") }
        assertEquals(13, counts().getInt("queued"))
        assertEquals(13, counts().getInt("extract"))
        assertEquals(1, counts().getInt("enrich"))
        val capture = db.pending("extract").first()
        val enrich = db.pending("enrich").single()
        db.processingJob("extract", capture.getLong("_job"))
        db.processingJob("enrich", enrich.getLong("_job"))
        assertEquals(1, counts().getInt("active"))
        assertEquals(12, counts().getInt("queued"))
        db.processingJob("extract", null)
        db.processingJob("enrich", null)
        db.defer("extract", capture, Long.MAX_VALUE, "Website returned HTTP 404.")
        assertEquals(1, counts().getInt("failed"))
        assertEquals("Website returned HTTP 404.", counts().getJSONArray("failures").getJSONObject(0).getString("message"))
        assertEquals(0, counts().getInt("retry"))
        val limited = db.processing(0, Long.MAX_VALUE - 1)
        assertEquals(1, limited.getInt("retry"))
        assertEquals(Long.MAX_VALUE - 1, limited.getLong("nextRetry"))
        db.complete("enrich", enrich, JSONObject())
        assertEquals(1, counts().getInt("retry"))
        db.retryDeferred()
        assertEquals(13, counts().getInt("queued"))
        db.delete(first)
        assertEquals(12, counts().getInt("total"))
    }

    @Test fun failedResultRollsBackJobRemovalAndIndexChanges() {
        val id = db.capture("https://example.org/a", "Initial summary").getString("id")
        val job = db.pending("enrich").single()
        val invalid = JSONObject().put("summary", "Replacement")
            .put("suggestions", JSONArray().put("x".repeat(256)))
        try {
            db.complete("enrich", job, invalid)
            throw AssertionError("Invalid suggestion was accepted")
        } catch (_: IllegalArgumentException) {
            assertEquals("Initial summary", db.get(id)!!.getString("summary"))
        }
        assertTrue(ids("replacement").isEmpty())
        db.complete("enrich", db.pending("enrich").single(), JSONObject().put("summary", "Replacement"))
        assertEquals(listOf(id), ids("replacement"))
    }

    @Test fun remoteDirectUrlMergesIntoOneRecordWithoutAcknowledgingLocalNotes() {
        val url = "https://example.org/destination"
        val short = db.capture("https://short.example/url", "").getString("id")
        db.edit(JSONObject().put("id", short).put("notes", "Local annotation"))
        db.complete("extract", db.pending("extract").single(), JSONObject().put("resolvedUrl", url))
        val incoming = Library(folder.newFile("remote.db")).use { remote ->
            remote.capture(url, "Incoming text")
            remote.records(false).single()
        }
        val id = incoming.getString("id")
        val base = JSONObject(incoming.toString()).put("_rev", "r1")
        assertTrue(db.applyRemote(incoming, null, base))
        assertEquals(listOf(id), ids("annotation incoming"))
        assertEquals("", db.base(id)!!.getString("notes"))
        assertEquals("Local annotation", db.getForDisplay(short)!!.getString("notes"))
        assertEquals(setOf(short, id), db.records(true).map { it.getString("id") }.toSet())
        assertEquals(2, db.pendingSync())
    }

    @Test fun recentCursorDoesNotRepeatRowsWhenNewSharesArrive() {
        repeat(31) { db.capture("https://example.org/$it", "") }
        val original = db.records(false).map { it.getString("id") }.toSet()
        val first = db.list("", "")
        db.capture("https://example.org/new", "")
        val loaded = first.pageIds() + db.list("", first.getString("next")).pageIds()
        assertEquals(original.size, loaded.size)
        assertEquals(original, loaded.toSet())
    }
}
