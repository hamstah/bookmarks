package dev.hamstah.bookmarks

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun JSONObject.pageIds(): List<String> {
    val hits = getJSONArray("rows")
    return List(hits.length()) { hits.getJSONObject(it).getString("id") }
}

class BookmarkSearchTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var db: Library

    @Before fun open() { db = Library(folder.newFile("bookmarks.db")) }
    @After fun close() { if (::db.isInitialized) db.close() }

    private fun ids(query: String) = db.list(query, "").pageIds()

    private fun add(number: Int, title: String, fields: JSONObject.() -> Unit = {}): String {
        val url = "https://example.org/$number"
        val id = bookmarkId(url)
        val record = newBookmark(id, url).put("savedAt", number.toLong()).put("title", title).apply(fields).revise()
        assertTrue(db.applyRemote(record, null))
        return id
    }

    @Test fun pendingTagsAreNotConfirmedAndFlagsCombineWithExactSearch() {
        val pending = add(1, "Astronomy") { put("suggestions", JSONArray().put("Night Sky")) }
        val quoted = "Night \"Sky\" \\ is:note sort:alpha"
        val unread = add(2, "Astronomy") {
            put("unread", true).put("tags", JSONArray().put(quoted))
        }
        val note = db.createNote("Observing log", "Astronomy", unread = false)
        assertEquals(listOf(pending), ids("is:pending is:untagged sky"))
        assertTrue(ids("tag:\"Night Sky\"").isEmpty())
        assertEquals(listOf(unread), ids("IS:UNREAD site:EXAMPLE.org tag:${JSONObject.quote(quoted)} astro"))
        assertEquals(listOf(note), ids("is:note astro"))
        assertTrue(ids("is:note site:example.org").isEmpty())
        assertTrue(ids("site:notes.invalid").isEmpty())
        db.edit(JSONObject().put("id", pending).put("tags", JSONArray().put("Night Sky")))
        assertTrue(ids("is:pending").isEmpty())
        assertEquals(listOf(note), ids("is:untagged"))
        db.delete(unread)
        assertTrue(ids("is:unread").isEmpty())
    }

    @Test fun offlineFindsTheCapturedPageRatherThanJustTheLink() {
        val id = db.capture("https://example.org/snapshot", "").getString("id")
        assertTrue(ids("is:offline").isEmpty())
        db.complete("extract", db.pending("extract").single(),
            JSONObject().put("text", "Captured article").put("extractor", "article"))
        assertEquals(listOf(id), ids("is:offline capt"))
        db.delete(id)
        assertTrue(ids("is:offline").isEmpty())
    }

    @Test fun alphabeticalUsesNormalizedTitlesAndFallsBackToTheUrl() {
        val last = add(1, "Zebra")
        val untitled = add(2, "")
        val first = add(3, "  apple")
        assertEquals(listOf(first, untitled, last), ids("sort:alpha"))
    }

    @Test fun clientsKeepIndependentPositionsAcrossDeletesAndEqualSortKeys() {
        val original = (1..61).map { n -> add(n, "Cycle atlas") { put("savedAt", 7L) } }
        val alpha = "sort:alpha cycle"
        val first = db.list(alpha, "")
        val recent = db.list("", "")
        assertEquals(original.take(30), first.pageIds())
        assertEquals(original.takeLast(30).reversed(), recent.pageIds())
        db.delete(original.first())
        db.delete(original.last())
        val second = db.list(alpha, first.getString("next"))
        assertEquals(original.subList(30, 60), second.pageIds())
        assertEquals("", second.getString("next"))
        val older = db.list("", recent.getString("next"))
        assertEquals(original.subList(1, 31).reversed(), older.pageIds())
        assertEquals("", older.getString("next"))
        assertThrows(IllegalArgumentException::class.java) { db.list("cycle", first.getString("next")) }
    }

    @Test fun rankedCursorRestartsInExactAndBm25OrderAsCorpusChanges() {
        val ordinary = (1..34).map { add(it, "Cycle atlas") }
        val exact = (35..65).map { add(it, "Cycle") }
        val ranked = "cycle site:example.org"
        val first = db.list(ranked, "")
        assertEquals(exact.reversed().take(30), first.pageIds())
        db.delete(exact.last())
        add(66, "Unrelated " + "words ".repeat(100))
        val restart = db.list(ranked, first.getString("next"))
        assertTrue(restart.getBoolean("restart"))
        val second = db.list(ranked, restart.getString("next"))
        val third = db.list(ranked, second.getString("next"))
        assertEquals(exact.dropLast(1).reversed() + ordinary.reversed(), restart.pageIds() + second.pageIds() + third.pageIds())
        assertEquals("", third.getString("next"))
    }

    @Test fun editingTheFirstUnseenRankedHitCannotSkipOtherUnseenHits() {
        val ordered = (1..61).map { add(it, "Cycle atlas") }.reversed()
        val first = db.list("cycle", "")
        assertEquals(ordered.take(30), first.pageIds())
        val boundary = ordered[30]
        db.edit(JSONObject().put("id", boundary).put("title", "Cycle atlas " + "map ".repeat(100)))
        val restart = db.list("cycle", first.getString("next"))
        assertTrue(restart.getBoolean("restart"))
        val second = db.list("cycle", restart.getString("next"))
        val third = db.list("cycle", second.getString("next"))
        assertEquals(ordered - boundary + boundary, restart.pageIds() + second.pageIds() + third.pageIds())
        assertEquals("", third.getString("next"))
    }

    @Test fun explicitSingleCharacterSearchStillRanksPrefixes() {
        val prefix = add(1, "Quartz")
        val exact = add(2, "Q")
        add(3, "Rock")
        assertEquals(listOf(exact, prefix), ids("q"))
    }
}
