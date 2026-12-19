package dev.hamstah.bookmarks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LinksTest {
    @Test fun xShareAndImportReferToSamePost() {
        val id = "18446744073709551615"
        val imported = identity("https://x.com/i/web/status/$id")
        assertEquals("x:$id", imported)
        assertEquals(imported, identity("https://mobile.twitter.com/some_name/status/$id?s=19"))
        assertEquals(imported, identity("https://x.com/user/status/$id/photo/1"))
        assertNotEquals(imported, identity("https://notx.com/user/status/$id"))
    }

    @Test fun preservesMeaningfulComponents() {
        assertEquals("https://example.com/a?q=a%20b#detail", identity("https://EXAMPLE.com/a?utm_source=x&q=a%20b#detail"))
        assertNotEquals(identity("https://example.com/?page=1"), identity("https://example.com/?page=2"))
        assertThrows(IllegalArgumentException::class.java) { identity("file:///local") }
    }

    @Test fun cleanupPreservesFunctionalAndEncodedPartsAndScopesAmbiguousKeys() {
        val path = "https://example.org/café"
        assertEquals("$path?q=%2b+x&q=two&flag&empty=&s=2&t=3&si=a#例?utm_source=a",
            cleanBookmarkUrl("$path?UTM_Test=x&q=%2b+x&%75tm_a=b&q=two&flag&empty=&s=2&t=3&si=a&GCLID=1#例?utm_source=a"))
        assertEquals("$path#section", cleanBookmarkUrl("$path?utm_medium=a&fbclid=b&mc_eid=c#section"))
        assertEquals("https://x.com/u/status/123", cleanBookmarkUrl("https://x.com/u/status/123?t=abc&s=20"))
        assertEquals("https://youtu.be/123?t=32", cleanBookmarkUrl("https://youtu.be/123?si=abc&t=32"))
        assertEquals("$path#?utm_id=2", cleanBookmarkUrl("$path#?utm_id=2"))
        assertThrows(IllegalArgumentException::class.java) { cleanBookmarkUrl("https://user:pass@example.org/") }
    }

    private fun player(url: String): String? {
        val item = newBookmark("test", url)
        item.addRenderer()
        return item.optJSONObject("embed")?.getString("src")
    }

    @Test fun youtubeEmbedsUseOnlyTheVideoPlaylistAndTimestamp() {
        val video = "M7lc1UVf-VE"
        val embed = "https://www.youtube-nocookie.com/embed/$video?playsinline=1"
        for (link in listOf(
            "www.youtube.com/watch?v=$video&t=1m2s&autoplay=1",
            "m.youtube.com/shorts/$video?start=62", "youtu.be/$video?si=token&t=62s",
            "youtube.com/live/$video#t=62", "music.youtube.com/watch?v=$video&time_continue=62",
            "www.youtube-nocookie.com/embed/$video?start=62",
        )) assertEquals(link, "$embed&start=62", player("https://$link"))
        assertEquals("$embed&start=3723&list=PLabc", player("https://youtu.be/$video?t=1h2m3s&list=PLabc"))
        assertEquals("https://www.youtube-nocookie.com/embed/videoseries?list=PLabc&playsinline=1",
            player("https://www.youtube.com/playlist?list=PLabc"))
        assertEquals(embed, player("https://youtube.com/watch?v=$video&t=10%26autoplay=1&list=bad%2Fname"))
    }

    @Test fun linksOutsideSupportedRoutesNeverLaunchAFrame() {
        val video = "M7lc1UVf-VE"
        for (link in listOf(
            "notyoutube.com/watch?v=$video", "youtube.com.example.org/watch?v=$video",
            "youtube.com:8080/watch?v=$video", "youtube.com@evil.org/watch?v=$video",
            "youtube.com/channel/$video", "youtube.com/watch?v=short", "youtu.be/$video/more",
            "youtube.com/watch?v=$video%22", "youtube.com/@creator", "youtube.com/watch",
        )) assertEquals(link, null, player("https://$link"))
    }

    @Test fun singleLinkListMarkersDoNotBecomeSharedSummaries() {
        val url = "https://example.org/1-2"
        val item = newBookmark(bookmarkId(url), url)
        item.addShare("1- $url".replace(listMarker, ""))
        assertEquals("", item.getString("summary"))
        item.addShare("  1. Part 2 - Notes\n  - $url".replace(listMarker, ""))
        assertEquals("Part 2 - Notes", item.getString("sharedText"))
    }

    @Test fun linkSourcesAreAlternativesNotExtraTabs() {
        val a = "https://example.org/a"
        val b = "https://example.org/b"
        val subject = "https://example.org/preview"
        for (extra in listOf(listOf(a, b), arrayOf(a, b))) {
            val share = readShare(extra, subject) { error("Do not read attachments for a complete share") }
            assertEquals(listOf(a, b), share.links)
        }
        assertEquals(listOf(a, b), readShare(null, "Two tabs") { "$a\n$b" }.links)
        assertEquals(listOf(a), readShare(null, a) { "" }.links)
        assertEquals("$a\nPage title", readShare("Page title", null) { a }.description)
        assertEquals("$a\nPage title", readShare(a, "Page title") { "" }.description)
        val actualBadLink = readShare("1. $a\n2. $b\n3. file:///unavailable", "Two tabs") { "" }
        assertEquals(listOf("Entry 3: Only HTTP and HTTPS links are supported."), parseImport(actualBadLink.text).failures)
    }

    @Test fun picksDistinctWebLinksFromShares() {
        val first = "https://example.org/wiki/Test_(a)"
        val second = "https://x.com/a/status/101"
        assertEquals(listOf(first, second), urls("Read ($first).\n$second\n$second"))
        assertEquals(emptyList<String>(), urls("text only javascript:alert(0) https://user:pass@site.org"))
    }
}
