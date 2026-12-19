package dev.hamstah.bookmarks

import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebApiTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var db: Library
    private lateinit var web: WebApi

    @Before fun open() {
        db = Library(folder.newFile(), folder.root)
        web = WebApi(db)
    }

    @After fun close() { if (::db.isInitialized) db.close() }

    private fun save(url: String): String = web.call("save", JSONObject().put("url", url)
        .put("description", "").put("unread", false)) as String

    private fun get(id: String) = web.call("get", JSONObject().put("id", id)) as JSONObject
    private fun page(query: String, cursor: String = "", known: JSONObject? = null) =
        web.call("list", JSONObject().put("query", query).put("cursor", cursor).put("known", known)) as JSONObject
    private fun list(query: String) = page(query).getJSONArray("rows")
    private fun draft(id: String) = get(id).also { it.put("original", JSONObject(it.toString())) }
    private fun edit(item: JSONObject) = web.call("edit", JSONObject().put("item", item))

    private fun staged(seed: String): String {
        val hash = sha256(seed.toByteArray())
        File(folder.root, "drafts").mkdirs()
        File(folder.root, "drafts/$hash").writeText(seed)
        return hash
    }

    @Test fun listRefreshKeepsWindowOrderAndOnlyReturnsChangedCards() {
        val ids = (1..33).map { db.createNote("Note ${it.toString().padStart(2, '0')}", "Body", false) }
        val query = "sort:alpha is:note"
        val first = page(query)
        assertEquals(ids.take(30), first.pageIds())
        val loaded = ids.take(32)
        val known = JSONObject()
        for (id in loaded) known.put(id, get(id).getString("version"))
        db.delete(ids[0])
        db.edit(JSONObject().put("id", ids[3]).put("title", "A note"))
        known.put(ids[1], "")
        val refreshed = page(query, known = known)
        assertEquals(listOf(ids[3], ids[1], ids.last()), refreshed.pageIds())
        assertEquals(listOf(ids[3]) + ids.drop(1).filterNot { it == ids[3] }, refreshed.strings("order"))
        assertEquals("", refreshed.getString("next"))
        assertEquals(ids.drop(30), page(query, first.getString("next")).pageIds())
    }

    @Test fun remainingWindowReturnsACursorForTheFirstUnappliedCard() {
        val ids = (1..33).map { db.createNote("Note ${it.toString().padStart(2, '0')}", "Body", false) }
        val query = "sort:alpha is:note"
        val known = JSONObject()
        for (id in ids.take(32)) known.put(id, get(id).getString("version"))
        val request = JSONObject().put("query", query).put("cursor", page(query).getString("next")).put("known", known)
        val last = web.call("list", request.put("limit", 1)) as JSONObject
        assertEquals(listOf(ids[30]), last.strings("order"))
        assertTrue(last.pageIds().isEmpty())
        assertEquals(ids.drop(31), page(query, last.getString("next")).pageIds())
        for (limit in listOf(0, 5001, "1")) {
            assertThrows(IllegalArgumentException::class.java) { web.call("list", request.put("limit", limit)) }
        }
    }

    @Test fun listRejectsMalformedCursorsAndWindowVersions() {
        assertThrows(IllegalArgumentException::class.java) { page("", "not a cursor") }
        assertThrows(IllegalArgumentException::class.java) { page("", known = JSONObject().put("bad", "")) }
        assertThrows(IllegalArgumentException::class.java) { page("", known = JSONObject().put("a".repeat(64), 1)) }
    }

    @Test fun pictureOnlyNotesHaveACoverAndCanDropAttachmentsWithoutLosingConcurrentAdditions() {
        val first = staged("first")
        val second = staged("second")
        val note = JSONObject().put("title", "Trip").put("body", "").put("unread", false)
        assertThrows(IllegalArgumentException::class.java) { web.call("note", note) }
        val id = web.call("note", note.put("noteImages", JSONArray(listOf(first, first)))) as String
        assertEquals("first", File(folder.root, first).readText())
        assertEquals(listOf(first), list("is:note").getJSONObject(0).strings("images"))
        assertTrue(get(id).strings("images").isEmpty())
        val remove = draft(id).put("noteImages", JSONArray())
        edit(draft(id).put("noteImages", JSONArray(listOf(first, second))))
        edit(remove)
        assertEquals(listOf(second), get(id).strings("noteImages"))
        assertEquals(listOf(second), list("is:note").getJSONObject(0).strings("images"))
        edit(draft(id).put("notes", "Text").put("noteImages", JSONArray()))
        assertTrue(list("is:note").getJSONObject(0).strings("images").isEmpty())
        assertEquals("Text", get(id).getString("notes"))
    }

    @Test fun bookmarkPicturesAreNotSnapshotsOrSharedText() {
        val hash = staged("private")
        val link = JSONObject().put("url", "https://example.org").put("description", "").put("unread", false)
            .put("notes", "Personal").put("noteImages", JSONArray().put(hash))
        val id = web.call("save", link) as String
        assertTrue(get(id).strings("images").isEmpty())
        assertEquals(0, list("is:offline").length())
        val page = staged("page")
        db.complete("extract", db.pending("extract").single(), JSONObject().put("images", JSONArray().put(page)))
        val second = staged("map")
        assertEquals(id, web.call("save", link.put("notes", "More").put("noteImages", JSONArray().put(second))))
        assertEquals(listOf(hash, second), get(id).strings("noteImages"))
        assertEquals("Personal\n\nMore", get(id).getString("notes"))
        assertEquals("", get(id).getString("text"))
        edit(draft(id).put("noteImages", JSONArray()))
        assertEquals(listOf(page), get(id).strings("images"))
        assertTrue(get(id).strings("noteImages").isEmpty())
    }

    @Test fun invalidMissingAndExcessPicturesNeverReplaceTheSavedNote() {
        val id = save("https://example.org")
        val item = draft(id).put("notes", "Changed")
        for (invalid in listOf("../private", 1, JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { edit(item.put("noteImages", JSONArray().put(invalid))) }
        }
        assertThrows(IllegalStateException::class.java) { edit(item.put("noteImages", JSONArray().put("f".repeat(64)))) }
        val tooMany = List(13) { staged("photo $it") }
        assertThrows(IllegalArgumentException::class.java) { edit(item.put("noteImages", JSONArray(tooMany))) }
        assertTrue(File(folder.root, "drafts/${tooMany.first()}").isFile)
        assertEquals("", get(id).getString("notes"))
        assertTrue(get(id).strings("noteImages").isEmpty())
    }

    @Test fun youtubePlayerFollowsEditedUrlsWithoutPersistingOrRenderingListEntries() {
        val link = "https://youtu.be/M7lc1UVf-VE?si=share&t=1m5s"
        val id = save(link)
        val video = get(id)
        assertEquals("https://www.youtube-nocookie.com/embed/M7lc1UVf-VE?playsinline=1&start=65",
            video.getJSONObject("embed").getString("src"))
        assertEquals("https://youtu.be/M7lc1UVf-VE?t=1m5s", video.getString("url"))
        assertFalse(list("").getJSONObject(0).has("embed"))
        assertFalse(db.get(id)!!.has("embed"))
        val edited = edit(draft(id).put("url", "https://example.org/watch?v=M7lc1UVf-VE")) as String
        assertFalse(get(edited).has("embed"))
        assertFalse(get(db.createNote("YT", link, false)).has("embed"))
    }

    @Test fun sharingTheLibraryExposesCardsAndCapturesButNotPrivateMetadata() {
        val id = save("https://example.org/article")
        val hash = "a".repeat(64)
        db.complete("extract", db.pending("extract").single(), JSONObject().put("title", "Expedition")
            .put("images", JSONArray().put(hash)).put("text", "A long walk").put("extractor", "private"))
        val card = list("exped").getJSONObject(0)
        assertEquals(id, card.getString("id"))
        assertEquals(hash, card.getJSONArray("images").getString(0))
        assertFalse(card.has("text"))
        assertFalse(card.has("synced"))
        val item = get(id)
        assertEquals("A long walk", item.getString("text"))
        assertEquals(hash, item.getJSONArray("images").getString(0))
        assertTrue(item.getBoolean("canCapture"))
        assertFalse(item.has("extractor"))
        assertFalse(item.has("manualTitle"))
        assertEquals(true, web.call("capture", JSONObject().put("id", id)))
        assertEquals(id, db.pending("extract").single().getString("id"))

        val note = web.call("note", JSONObject().put("title", "Trip").put("body", "Pack a map").put("unread", true)) as String
        val post = save("https://x.com/user/status/11")
        assertEquals(note, list("is:note is:unread").getJSONObject(0).getString("id"))
        for (restricted in listOf(note, post)) {
            assertFalse(get(restricted).getBoolean("canCapture"))
            assertThrows(IllegalArgumentException::class.java) { web.call("capture", JSONObject().put("id", restricted)) }
        }
        db.delete(id)
        assertSame(JSONObject.NULL, web.call("get", JSONObject().put("id", id)))
    }

    @Test fun staleEditsMergeOnlyDraftChangesAndCannotOverwriteConcurrentNotes() {
        val id = save("https://example.org")
        val item = draft(id)
        val conflicting = draft(id)
        db.edit(JSONObject().put("id", id).put("notes", "On phone").put("tags", JSONArray().put("Travel")))
        item.put("tags", JSONArray().put("Maps")).put("title", "New title").put("unread", true)
            .put("deleted", true).put("images", JSONArray().put("../other"))
        assertEquals(id, edit(item))
        assertThrows(IllegalArgumentException::class.java) { edit(draft(id).put("url", "file:///private")) }
        val saved = db.get(id)!!
        assertEquals("On phone", saved.getString("notes"))
        assertEquals(listOf("Travel", "Maps"), saved.strings("tags"))
        assertEquals("New title", saved.getString("title"))
        assertTrue(saved.getBoolean("unread"))
        assertEquals("https://example.org", saved.getString("url"))
        assertTrue(saved.strings("images").isEmpty())
        assertThrows(IllegalStateException::class.java) { edit(conflicting.put("notes", "Different web edit")) }
        conflicting.getJSONObject("original").remove("notes")
        assertThrows(IllegalArgumentException::class.java) { edit(conflicting) }
        assertThrows(IllegalArgumentException::class.java) { edit(draft(id).put("version", JSONObject.NULL)) }
        assertThrows(IllegalArgumentException::class.java) { edit(draft(id).put("tags", JSONArray().put(7))) }
        assertEquals(saved.getString("version"), db.get(id)!!.getString("version"))
    }

    @Test fun editingTheAddressMovesTheBookmarkWithoutOverwritingAnotherRecord() {
        val old = save("https://example.org/old?fbclid=x&msclkid=y")
        val original = get(old)
        assertEquals("https://example.org/old", original.getString("url"))
        assertEquals("", original.getString("text"))
        val taken = save("https://example.org/taken")
        val input = draft(old).put("notes", "Keep").put("tags", JSONArray().put("Travel"))
        assertThrows(IllegalArgumentException::class.java) { edit(input.put("url", "https://example.org/taken?utm_id=x")) }
        assertEquals("", get(old).getString("notes"))
        assertEquals("", get(taken).getString("notes"))
        val url = "https://new.example.org/story?page=2#part"
        val id = edit(input.put("url", "https://new.example.org/story?utm_source=x&page=2#part")) as String
        assertEquals(bookmarkId(url), id)
        assertEquals(url, get(id).getString("url"))
        assertEquals(original.getLong("savedAt"), get(id).getLong("savedAt"))
        assertEquals("Keep", get(id).getString("notes"))
        assertEquals(id, list("tag:Travel site:new.example.org").getJSONObject(0).getString("id"))
        assertEquals(id, save(url))
        assertTrue(decodeRecord(encodeRecord(db.get(old)!!), old).getBoolean("deleted"))
        assertEquals(url, decodeRecord(encodeRecord(db.get(id)!!), id).getString("url"))
        assertEquals(setOf(taken, id), db.pending("extract").map { it.getString("id") }.toSet())
    }

    @Test fun staleBulkSelectionRollsBackAndGlobalTagsRequireExplicitScope() {
        val first = save("https://example.org/a")
        val last = save("https://example.org/b")
        val rows = list("")
        val bulk = JSONObject().put("selection", rows).put("action", "addTag").put("tag", "Trip")
        assertEquals(2, web.call("bulk", bulk))
        val selection = JSONArray().put(get(first)).put(get(last))
        db.edit(JSONObject().put("id", last).put("unread", true))
        assertThrows(IllegalStateException::class.java) { web.call("bulk", bulk.put("selection", selection).put("action", "delete")) }
        assertEquals(2, list("tag:Trip").length())
        val rename = JSONObject().put("action", "renameTag").put("tag", "Trip").put("replacement", "Hiking")
        assertThrows(IllegalArgumentException::class.java) { web.call("bulk", rename) }
        assertEquals(2, web.call("bulk", rename.put("selection", JSONArray())))
        val tag = (web.call("tags", JSONObject()) as JSONArray).getJSONObject(0)
        assertEquals("Hiking", tag.getString("label"))
        assertEquals(2, tag.getInt("count"))
    }

    @Test fun mergeSuggestionsAreAdvisoryAndOnlyExplicitMergesChangeConfirmedTags() {
        fun tagged(path: String, vararg labels: String): String {
            val id = save("https://example.org/$path")
            edit(draft(id).put("tags", JSONArray(labels.toList())))
            return id
        }
        val first = tagged("a", "Programming", "Tools", "Learning")
        val both = tagged("b", "Programming", "Coding", "Tools", "Learning")
        tagged("c", "Development", "Learning", "Tools")
        tagged("d", "Development", "Learning", "Tools")
        tagged("e", "Programing", "Recipe", "Music", "Machine Learning", "ML", "machine-learning")
        fun choices(label: String): Map<String, String> {
            val rows = web.call("mergeTargets", JSONObject().put("tag", label)) as JSONArray
            return (0 until rows.length()).associate {
                val row = rows.getJSONObject(it)
                row.getString("label") to row.optString("reason")
            }
        }
        val options = choices("Programming")
        assertFalse("Programming" in options)
        assertEquals("Meaning", options["Coding"])
        assertEquals("Spelling", options["Programing"])
        assertEquals("Shared topics", options["Development"])
        assertEquals("", options["Music"])
        assertEquals("Variant", choices("Machine Learning")["machine-learning"])
        assertEquals("Meaning", choices("Machine Learning")["ML"])
        assertEquals(2, list("tag:programming").length())
        val request = JSONObject().put("action", "mergeTag").put("tag", "Programming").put("selection", JSONArray())
        fun merge(into: String) = web.call("bulk", request.put("replacement", into))
        assertThrows(IllegalArgumentException::class.java) { merge("programming") }
        assertThrows(IllegalArgumentException::class.java) { merge("Removed") }
        assertEquals(2, merge("coding"))
        assertEquals(0, list("tag:programming").length())
        assertEquals(2, list("tag:coding").length())
        for (id in listOf(first, both)) assertEquals(listOf("Coding", "Learning", "Tools"), get(id).strings("tags").sorted())
        assertThrows(IllegalArgumentException::class.java) { merge("Music") }
    }

    @Test fun previewsExpireWithoutTouchingNewerTabsAndCannotCrossSessions() {
        var time = 0L
        val api = WebApi(db) { time }
        fun preview(path: String) = api.call("preview",
            JSONObject().put("text", "https://example.org/$path"), "alice") as JSONObject
        val first = preview("a")
        time += TimeUnit.MINUTES.toNanos(10)
        val second = preview("b")
        assertThrows(IllegalStateException::class.java) { api.call("folders", first, "bob") }
        api.call("cancel", first, "bob")
        assertEquals(first.getString("token"), (api.call("folders", first, "alice") as JSONObject).getString("token"))
        time += TimeUnit.MINUTES.toNanos(5)
        assertThrows(IllegalStateException::class.java) { api.call("folders", first, "alice") }
        assertEquals(second.getString("token"), (api.call("folders", second, "alice") as JSONObject).getString("token"))
        repeat(4) { preview("more-$it") }
        assertThrows(IllegalStateException::class.java) { api.call("folders", second, "alice") }
    }

    @Test fun fillingPreviewSlotsCannotEvictAnotherSessionsImport() {
        fun preview(session: String) = web.call("preview",
            JSONObject().put("text", "https://example.org/$session"), session) as JSONObject
        val first = preview("alice")
        repeat(5) { preview("bob") }
        val third = preview("carol")
        repeat(2) { preview("bob") }
        assertThrows(IllegalStateException::class.java) { preview("dave") }
        for ((owner, plan) in listOf("alice" to first, "carol" to third)) {
            assertEquals(plan.getString("token"), (web.call("folders", plan, owner) as JSONObject).getString("token"))
        }
        web.call("cancel", third, "carol")
        val next = preview("dave")
        assertEquals(next.getString("token"), (web.call("folders", next, "dave") as JSONObject).getString("token"))
    }

    @Test fun webPreviewIsIndependentOfThePhoneAndOnlyCommitsVisibleRowsOnce() {
        val phone = JSONObject(previewImport(db, "https://example.org/phone")).getString("token")
        try {
            val source = """<!DOCTYPE NETSCAPE-Bookmark-file-1><DL>
                <DT><H3>Personal</H3><DL><DT><A HREF="https://example.org/a">Private</A></DL>
                <DT><H3>Work</H3><DL><DT><A HREF="https://example.org/b">Work</A></DL></DL>"""
            fun batch(op: String, input: JSONObject) = web.call(op, input, "browser")
            val preview = batch("preview", JSONObject().put("text", source)) as JSONObject
            val token = preview.getString("token")
            val request = JSONObject().put("token", token).put("folders", JSONArray().put("Work"))
            val filtered = batch("folders", request) as JSONObject
            assertEquals(1, filtered.getJSONArray("items").getJSONObject(0).getInt("index"))
            request.put("tags", JSONArray().put("Imported"))
            for (bad in listOf(0, 1.5, "1")) {
                assertThrows(IllegalArgumentException::class.java) { batch("commit", request.put("selection", JSONArray().put(bad))) }
            }
            val outcome = batch("commit", request.put("selection", JSONArray().put(1))) as JSONObject
            assertEquals(1, outcome.getInt("saved"))
            assertThrows(IllegalStateException::class.java) { batch("commit", request) }
            assertEquals("Work", list("tag:Imported").getJSONObject(0).getString("title"))
            assertEquals(1, list("").length())
            val next = batch("preview", JSONObject().put("text", "https://example.org/c")) as JSONObject
            batch("cancel", next)
            assertThrows(IllegalStateException::class.java) { batch("folders", next) }
            assertEquals(phone, importPlan(phone).token)
        } finally {
            cancelImport(phone)
        }
    }

    @Test fun readerVersionFollowsOnlyTheOpenBookmarkEvenWhenItLeavesTheList() {
        val id = save("https://example.org/open")
        fun version() = (web.call("status", JSONObject().put("id", id)) as JSONObject).getString("readerVersion")
        val initial = get(id).getString("version")
        save("https://example.org/other")
        assertEquals(initial, version())
        db.edit(JSONObject().put("id", id).put("unread", true))
        assertTrue(initial != version())
        assertEquals(get(id).getString("version"), version())
        db.delete(id)
        assertEquals("", version())
    }

    @Test fun statusAndRetryReflectTheActualProcessingQueue() {
        val id = save("https://example.org/page")
        val job = db.pending("extract").single()
        db.defer("extract", job, Long.MAX_VALUE, "Timeout")
        val status = web.call("status", JSONObject()) as JSONObject
        assertEquals(setOf("dropboxConnected", "syncPending", "syncLast", "syncError", "syncStatus", "syncRunning", "syncAfter", "processing",
            "canSuggest", "xConnected"), status.keys().asSequence().toSet())
        assertEquals(1, status.getJSONObject("processing").getInt("retry"))
        assertEquals(0, web.call("captureMissing", JSONObject()))
        web.call("retry", JSONObject())
        assertEquals(id, db.pending("extract").single().getString("id"))
        db.complete("extract", job, JSONObject())
        assertEquals(1, web.call("captureMissing", JSONObject()))
    }

    @Test fun resolveOnlyTheDisplayedFailureAndNeverDeleteItsBookmark() {
        val id = save("https://example.org/article")
        save("https://example.org/other")
        val jobs = db.pending("extract")
        for (job in jobs) db.defer("extract", job, Long.MAX_VALUE, "Page exceeds limit")
        fun failures() = (web.call("status", JSONObject()) as JSONObject).getJSONObject("processing").getJSONArray("failures")
        val first = failures().getJSONObject(0)
        assertEquals(id, first.getString("id"))
        assertEquals("Page exceeds limit", first.getString("message"))
        assertEquals("extract", first.getString("kind"))
        assertThrows(IllegalArgumentException::class.java) { web.call("resolveJob", first.put("action", "delete")) }
        web.call("resolveJob", first.put("action", "retry"))
        assertEquals(id, db.pending("extract").single().getString("id"))
        assertEquals(1, failures().length())
        db.defer("extract", jobs.first(), Long.MAX_VALUE, "New error")
        assertThrows(IllegalStateException::class.java) { web.call("resolveJob", first.put("action", "skip")) }
        web.call("resolveJob", failures().getJSONObject(0).put("action", "skip"))
        assertEquals("https://example.org/other", failures().getJSONObject(0).getString("url"))
        assertEquals("https://example.org/article", get(id).getString("url"))
        assertTrue(db.pending("extract").isEmpty())
    }

    @Test fun liveBadgesRejectUnboundedOrMalformedRequestsAndHideDisconnectedOutbox() {
        val id = save("https://example.org/article")
        fun snapshot(ids: JSONArray) = web.call("syncSnapshot", JSONObject().put("ids", ids)) as JSONObject
        assertThrows(IllegalArgumentException::class.java) { snapshot(JSONArray().put(123)) }
        assertThrows(IllegalArgumentException::class.java) { snapshot(JSONArray(List(201) { id })) }
        assertEquals(0, snapshot(JSONArray().put(id)).getJSONObject("synced").length())
    }

    @Test fun rejectsUnsafeLinksCoercionAndPhoneOnlyActions() {
        for (url in listOf("file:///local", "javascript:https://example.org", "https://user:pw@example.org", "https://a https://b")) {
            assertThrows(IllegalArgumentException::class.java) { save(url) }
        }
        for (op in listOf("configure", "settings", "action", "restore", "open", "downloadApk")) {
            assertThrows(IllegalArgumentException::class.java) { web.call(op, JSONObject()) }
        }
        val note = JSONObject().put("title", "Title").put("body", "Body")
        assertThrows(IllegalArgumentException::class.java) { web.call("note", note.put("unread", "false")) }
        assertThrows(IllegalArgumentException::class.java) { web.call("note", note.put("unread", true).put("body", "\uD800")) }
        assertEquals(0, list("").length())
    }
}
