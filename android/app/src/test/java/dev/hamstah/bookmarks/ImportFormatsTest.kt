package dev.hamstah.bookmarks

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ImportFormatsTest {
    private fun roundTrip(row: ImportRow) = decodeRecord(encodeRecord(row.item), row.item.getString("id"))

    @Test fun pinboardJsonPreservesAnnotationsVisibilityAndOnlyNonsecretMetadata() {
        val data = parseImport("\uFEFF" + """[
            {"href":"https://example.org/café?utm_source=original#例","description":"Été 雨",
             "extended":"  One\nTwo \uD83C\uDF10\n","time":"2024-02-29T04:05:06.789+02:00",
             "tags":"Kotlin   kotlin .privé\t東京","shared":"no","toread":"yes",
             "meta":"edit","hash":"source","extra":{"saved":true,"apiToken":"hidden"},
             "auth_token":"hidden","nested":[{"password":"hidden","count":3}]},
            {"href":"https://example.org/2","tags":"","shared":"yes","toread":"no"}
        ]""")
        assertEquals(emptyList<String>(), data.failures)
        val item = roundTrip(data.rows[0])
        assertEquals("https://example.org/café#例", item.getString("url"))
        assertEquals("Été 雨", item.getString("title"))
        assertTrue(item.getBoolean("manualTitle"))
        assertEquals("  One\nTwo \uD83C\uDF10\n", item.getString("notes"))
        assertEquals(Instant.parse("2024-02-29T02:05:06.789Z").toEpochMilli(), item.getLong("savedAt"))
        assertEquals(listOf("kotlin", ".privé", "東京"), item.strings("tags").map(::searchKey))
        assertFalse(item.has("shared"))
        assertTrue(item.getBoolean("unread"))
        val meta = JSONObject(item.getString("pinboard"))
        assertEquals("no", meta.getString("shared"))
        assertEquals("edit", meta.getString("meta"))
        assertTrue(meta.getJSONObject("extra").getBoolean("saved"))
        assertEquals(3, meta.getJSONArray("nested").getJSONObject(0).getInt("count"))
        assertFalse(item.toString().contains("hidden"))
        assertTrue(data.warnings.any { "extra" in it })
        val second = roundTrip(data.rows[1])
        assertEquals("yes", JSONObject(second.getString("pinboard")).getString("shared"))
        assertFalse(second.getBoolean("unread"))
        assertFalse(second.getBoolean("manualTitle"))
        assertEquals(emptyList<String>(), second.strings("tags"))
    }

    @Test fun noteIdentityUsesPinboardIdNotMutableContentOrTitleAndListEntriesAreNotNotes() {
        val data = parseImport("""{"notes":[
          {"id":"ab1","title":"Changed","created_at":"2011-10-28 13:37:23","updated_at":"2012-01-01 01:02:03","text":"# A\n\n线"},
          {"id":"ab1","title":"Original","text":"Old body"},
          {"id":"ab2","title":"Changed","text":"# A\n\n线"},
          {"id":"ab3","title":"Index only","hash":"abc","length":44}
        ]}""")
        assertEquals(3, data.rows.size)
        assertTrue(data.failures.single().contains("notes/ID"))
        val first = roundTrip(data.rows.first())
        val url = "https://notes.invalid/" + sha256("ab1".toByteArray())
        assertEquals(url, first.getString("url"))
        assertEquals(bookmarkId(url), first.getString("id"))
        assertTrue(first.getBoolean("note"))
        assertFalse(first.has("shared"))
        assertEquals("Changed", first.getString("title"))
        assertEquals("# A\n\n线", first.getString("notes"))
        assertEquals(Instant.parse("2011-10-28T13:37:23Z").toEpochMilli(), first.getLong("savedAt"))
        assertEquals("2012-01-01 01:02:03", JSONObject(first.getString("pinboard")).getString("updated_at"))
        assertEquals("ab1", JSONObject(first.getString("pinboard")).getString("id"))
        assertEquals(first.getString("id"), data.rows[1].item.getString("id"))
        assertFalse(first.getString("id") == data.rows[2].item.getString("id"))
    }

    @Test fun standaloneNoteWithExplicitEmptyBodyIsNotAnIndexEntry() {
        val note = roundTrip(parseImport("""{"id":"empty","text":""}""").rows.single())
        assertTrue(note.getBoolean("note"))
        assertEquals("", note.getString("notes"))
        assertFalse(note.getBoolean("manualTitle"))
    }

    @Test fun xmlDecodesPostAttributesAndMixedNoteTextWithoutFetchingEntities() {
        val posts = parseImport("""<?xml version="1.0"?><posts user="someone">
            <post href="https://example.org/?a=1&amp;b=2" description="R&amp;D" extended="First&#10;Second"
                  time="2005-11-28T05:26:09Z" tag="dom .personal" shared="no" toread="yes" others="55"/>
            <post description="missing address"/>
            <post href="https://example.org/b" shared="yes"/>
        </posts>""")
        assertEquals(2, posts.rows.size)
        assertEquals(1, posts.failures.size)
        val post = roundTrip(posts.rows.first())
        assertEquals("https://example.org/?a=1&b=2", post.getString("url"))
        assertEquals("R&D", post.getString("title"))
        assertEquals("First\nSecond", post.getString("notes"))
        assertEquals(listOf("dom", ".personal"), post.strings("tags"))
        assertTrue(post.getBoolean("unread"))
        assertEquals("no", JSONObject(post.getString("pinboard")).getString("shared"))
        val notes = parseImport("""<note id="cf73bfc02e00edaa1e2b"><hash>abc</hash>
            A &amp; B <text><![CDATA[<em>literal</em>
second]]></text></note>""")
        val note = roundTrip(notes.rows.single())
        assertEquals("A & B", note.getString("title"))
        assertEquals("<em>literal</em>\nsecond", note.getString("notes"))
        val index = parseImport("""<notes><note id="abc"><title>Metadata only</title><length>60</length></note></notes>""")
        assertTrue(index.rows.isEmpty())
        assertTrue(index.failures.single().contains("notes/list"))
    }

    @Test fun xmlKeepsQuotedDoctypesButRejectsDeclarationsEvenWithoutEntityReferences() {
        val literal = "<!DOCTYPE html>\n<html><body>R&D</body></html>"
        val notes = """<notes><!-- <!DOCTYPE notes> -->
            <note id="example"><text><![CDATA[$literal]]></text></note></notes>"""
        assertEquals(literal, roundTrip(parseImport(notes).rows.single()).getString("notes"))
        for (declaration in listOf(
            "<!DOCTYPE notes>",
            """<!DOCTYPE notes [<!ENTITY x "unused">]>""",
            """<!DOCTYPE notes SYSTEM "file:///private.example/notes.dtd">"""
        )) {
            val result = parseImport(declaration + notes)
            assertTrue(result.rows.isEmpty())
            assertTrue(result.failures.single().contains("Invalid Pinboard XML"))
        }
    }

    @Test fun xmlPrologSkipsQuotedMarkupButRejectsAnInternalEntityBeforeParsing() {
        val prolog = """<!-- <!DOCTYPE html> <a href="not a link"> -->
            <?example <!DOCTYPE notes> ?>"""
        val note = """<note id="n"><text>&lt;!DOCTYPE notes&gt;</text></note>"""
        assertEquals("<!DOCTYPE notes>", parseImport(prolog + note).rows.single().item.getString("notes"))
        val result = parseImport("""$prolog
            <!DOCTYPE note [<!ENTITY label "expanded">]>
            <note id="n"><text>&label;</text></note>""")
        assertTrue(result.rows.isEmpty())
        assertTrue(result.failures.single().contains("Invalid Pinboard XML"))
    }

    @Test fun braveFoldersDescriptionsAndPinboardHtmlAreKeptInSourceOrder() {
        val data = parseImport("""<!DOCTYPE NETSCAPE-Bookmark-file-1>
            <TITLE>Bookmarks</TITLE><H1>Bookmarks</H1>
            <DL><p>
              <DT><H3 PERSONAL_TOOLBAR_FOLDER="true">Bar &amp; Work</H3>
              <DL><p>
                <DT><H3>Reading</H3><DL><p>
                  <DT><A HREF="https://example.org/?a=1&amp;b=2" ADD_DATE="1700000000" PRIVATE="1" TOREAD="1" TAGS="one,東京" ICON="data:image/png;base64,abc">Résumé &lt;1&gt;</A>
                  <DD>Line one<br>Line two &amp; <a href="https://embedded.invalid/">more</a>
                </DL><p>
                <DT><A HREF="https://example.org/b" PRIVATE="0">Other</A>
              </DL><p>
              <DT><A HREF="brave://settings">Not a web bookmark</A>
              <DT><A HREF="https://example.org/c">Root</A>
            </DL><p>""")
        assertEquals(listOf("Bar & Work / Reading", "Bar & Work", ""), data.rows.map { it.folder })
        assertEquals(1, data.failures.size)
        val item = roundTrip(data.rows[0])
        assertEquals("https://example.org/?a=1&b=2", item.getString("url"))
        assertEquals("Résumé <1>", item.getString("title"))
        assertEquals("Line one\nLine two & more", item.getString("notes"))
        assertEquals(listOf("one", "東京"), item.strings("tags"))
        assertEquals(1700000000000L, item.getLong("savedAt"))
        assertTrue(item.getBoolean("unread"))
        assertEquals("1", JSONObject(item.getString("pinboard")).getString("private"))
        assertFalse(item.toString().contains("base64"))
        assertEquals("0", JSONObject(data.rows[1].item.getString("pinboard")).getString("private"))
        assertEquals("", data.rows[1].item.getString("notes"))
    }

    @Test fun sharedListsKeepTitlesAndDuplicatesAndReportUnsupportedLinks() {
        val data = parseImport("""1. Tab title
            https://one.example/wiki/Test_(a)
            2) Next — https://two.example/b
            [3] https://three.example/c
            https://four.example/    Fourth tab
            https://dup.example/ https://dup.example/
            brave://flags
            https://user:password@host.example
            trailing title
        """.trimIndent())
        assertEquals(listOf("Tab title", "Next", "", "Fourth tab", "", ""), data.rows.map { it.item.getString("title") })
        assertEquals("https://one.example/wiki/Test_(a)", data.rows.first().item.getString("url"))
        assertEquals(data.rows[4].item.getString("id"), data.rows[5].item.getString("id"))
        assertEquals(3, data.failures.size)
        assertFalse(data.failures.any { "password" in it })
    }

    @Test fun listMarkersAreNeitherTitlesNorFailedEntries() {
        val input = listOf(
            "[1] https://example.org/1",
            "    - Title 2", "https://example.org/2",
            "3. https://example.org/3",
            "4- Fourth — https://example.org/4",
            "5 -", "https://example.org/5",
            "6-https://example.org/6",
            "7.\tSeventh", "https://example.org/7",
            "8\u00a0–\u00a0https://example.org/8",
            "• https://example.org/9", "(10) https://example.org/10",
            "11 — https://example.org/11", "* https://example.org/12"
        ).joinToString("\r\n")
        val data = parseImport(input)
        assertEquals(emptyList<String>(), data.failures)
        assertEquals((1..12).map { "https://example.org/$it" }, data.rows.map { it.item.getString("url") })
        assertEquals(listOf("", "Title 2", "", "Fourth", "", "", "Seventh", "", "", "", "", ""),
            data.rows.map { it.item.getString("title") })
    }

    @Test fun numbersWithinTitlesAndUrlsRemainIntact() {
        val titles = listOf("3.14 is pi", "2026-04-15", "7-day forecast", "12:30 update", "Part 2- Next", "1984", "100+ links")
        val links = titles.indices.map { "https://example.org/1-2/$it?q=3.14" }
        val data = parseImport(titles.indices.joinToString("\n") { "${titles[it]} ${links[it]}" })
        assertEquals(titles, data.rows.map { it.item.getString("title") })
        assertEquals(links, data.rows.map { it.item.getString("url") })
    }

    @Test fun malformedEntriesCannotInjectPortableStateOrCauseSilentTruncation() {
        val data = parseImport("""[
            null, {"href":"javascript:alert(0)"}, {"href":"https://example.org/","toread":"maybe"},
            {"href":"https://example.org/","title":"\ud800"},
            {"href":"https://example.org/","extended":"${"x".repeat(65537)}"},
            {"href":"https://example.org/","tags":"${"x".repeat(256)}"},
            {"href":"https://example.org/ok","time":"2025-02-29T00:00:00Z","deleted":true,"tags":["${"x".repeat(255)}"]}
        ]""")
        assertEquals(6, data.failures.size)
        val item = roundTrip(data.rows.single())
        assertFalse(item.getBoolean("deleted"))
        assertEquals(255, item.strings("tags").single().length)
        assertEquals("2025-02-29T00:00:00Z", JSONObject(item.getString("pinboard")).getString("time"))
        assertTrue(data.warnings.any { "dates" in it })
    }

    @Test fun malformedDocumentsAreRejectedAsAWholeWithoutEchoingContents() {
        val post = """{"href":"https://private.example/"}"""
        for (input in listOf(
            "[$post,", "[$post] trailing", "[$post,${"[".repeat(20)}0${"]".repeat(20)}]",
            """[$post,{"href":"https://private.example/","title":"\q"}]""",
            """[$post,{"shared":"no","shared":"yes"}]""",
            """<posts><post href="https://private.example/"/>""",
            """<!DOCTYPE posts [<!ENTITY x SYSTEM "file:///private.example/">]><posts><post href="https://private.example/" description="&x;"/></posts>"""
        )) {
            val result = parseImport(input)
            assertTrue(result.rows.isEmpty())
            assertFalse(result.failures.single().contains("private.example"))
        }
    }
}
