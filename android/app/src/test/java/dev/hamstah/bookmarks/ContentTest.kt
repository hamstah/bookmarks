package dev.hamstah.bookmarks

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ContentTest {
    private val page = "https://example.com/news/story".toHttpUrl()

    @Test fun excludesPrivateAndSpecialAddressesEvenWhenOkHttpSkipsDns() {
        for (ip in listOf("0.0.0.0", "127.0.0.1", "10.20.30.40", "100.100.100.200", "169.254.169.254",
            "172.31.0.1", "192.168.0.1", "198.19.1.1", "::1", "fe80::1", "fd00::1", "::ffff:10.1.2.3",
            "64:ff9b::a00:1", "2002:7f00:1::", "2001:db8::1")) {
            assertFalse(ip, isPublicAddress(InetAddress.getByName(ip)))
        }
        assertTrue(isPublicAddress(InetAddress.getByName("172.32.0.1")))
        assertTrue(isPublicAddress(InetAddress.getByName("2606:4700:4700::1111")))
        for (url in listOf("https://[::1]/", "https://127.0.0.1/", "https://test:secret@public.example/", "http://example.org/")) {
            assertThrows(IllegalStateException::class.java) { validateFetchUrl(url.toHttpUrl()) }
        }
    }

    @Test fun extractsMainArticleAndResolvesBoundedLinksWithoutTrustingCrossSiteCanonical() {
        val html = """<title>Fallback</title><meta property="og:title" content="News">
            <meta name="author" content="Editor"><meta name="description" content="Concise description.">
            <link rel="canonical" href="https://other.example/unrelated">
            <meta property="og:image" content="/cover.jpg">
            <nav>Menu</nav><article><p>Article body.</p><div id="comments">Spam</div>
            <script>privateCode()</script><a href="javascript:noop()">invalid</a>
            <a href="../read">Read</a> <a href="/read">Read twice</a>
            <img src="/cover.jpg" alt="The view"><img src="https://pbs.twimg.com/photo.jpg">
            <img width="1" src="track.png">${(1..10).joinToString("") { "<img src='$it.png'>" }}</article>"""
        val article = articleFrom(Jsoup.parse(html), page)
        assertEquals("News", article.title)
        assertEquals("Editor", article.author)
        assertEquals("Concise description.", article.description)
        assertEquals("Article body. invalid Read Read twice", article.text)
        assertNull(article.canonical)
        assertEquals(listOf("https://example.com/read"), article.links)
        assertEquals("The view", article.altText)
        assertEquals(listOf("/cover.jpg", "/news/1.png", "/news/2.png", "/news/3.png"),
            article.images.map { it.encodedPath })
    }

    @Test fun snapshotRecoversOffscreenPrerenderInsteadOfTheClientShell() {
        val headline = "Observing the Night Sky"
        val byline = "By Field Team · June 1, 2024"
        val body = "We set up the telescope on a hill far from the city lights. ".repeat(8).trim()
        val html = """<title>$headline</title><meta name="description" content="A short preview">
            <script type="application/ld+json">{"@type":"Article","headline":"$headline"}</script>
            <div id="ssr-pre" aria-hidden="true" style="position:absolute;left:-10000px">
            <nav><a href="/archive">Archive</a></nav>
            <article><h1>$headline</h1><p>$byline</p><p>$body</p>
            <aside>Subscribe</aside><nav>Menu</nav><div role="dialog">Accept cookies</div>
            <div class="ad">Buy now</div><span aria-hidden="true">Duplicate</span>
            <a href="/source">Source</a><img src="/photo.jpg" alt="Photo"></article></div>
            <div id="root"></div><script>render()</script>"""
        val article = snapshot(Jsoup.parse(html), page)
        assertEquals(headline, article.title)
        assertEquals("$headline $byline $body Source", article.text)
        assertEquals(listOf("https://example.com/source"), article.links)
        assertEquals("/photo.jpg", article.images.single().encodedPath)
    }

    @Test fun hiddenMenusDialogsAndAdsCannotReplaceShortVisibleText() {
        val menu = "Visit another section. ".repeat(30)
        for (hidden in listOf(
            "<div aria-hidden=true><nav>$menu</nav></div>",
            "<nav aria-hidden=true><article>$menu</article></nav>",
            "<div hidden><div role=menu><main>$menu</main></div></div>",
            "<dialog><main hidden>$menu</main></dialog>",
            "<div class=ad hidden><article>$menu</article></div>",
        )) {
            assertEquals("Short notice", snapshot(Jsoup.parse("<p>Short notice</p>$hidden"), page).text)
        }
    }

    @Test fun bestHiddenMainOnlyReplacesAThinVisibleArticle() {
        val visible = "This is the public article. ".repeat(20).trim()
        val longer = "A longer alternative. ".repeat(50).trim()
        val html = """<article hidden>$visible</article><main aria-hidden=true>$longer</main>"""
        assertEquals(longer, articleFrom(Jsoup.parse("$html<article>Loading</article>"), page).text)
        assertEquals(visible, articleFrom(Jsoup.parse("$html<article>$visible</article>"), page).text)
    }

    @Test fun jsonLdArticleBodyCanRescueThinPagesDespiteOtherBrokenOrUnrelatedMetadata() {
        val body = "A paragraph from structured data. ".repeat(10).trim()
        val html = """<script type="application/ld+json">{"broken":</script>
            <script type="application/ld+json">{"@graph":[{"@type":"Product","articleBody":"$body $body"},
            {"@type":"NewsArticle","articleBody":"$body"}]}</script><main>Loading</main>"""
        assertEquals(body, snapshot(Jsoup.parse(html), page).text)
    }

    @Test fun largeHtmlKeepsUsefulPrefixAndNeverParsesTheTail() {
        val type = "text/html".toMediaType()
        val limit = 2 * 1024 * 1024
        fun parse(prefix: String, known: Boolean): Article? {
            val source = Buffer().writeUtf8(prefix.padEnd(limit)).writeUtf8("<article>Past limit</article>")
            val response = Response.Builder().code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .request(Request.Builder().url(page).build())
                .body(source.asResponseBody(type, if (known) source.size else -1)).build()
            return response.use { parseArticle(it) }
        }
        for (known in listOf(true, false)) {
            assertEquals("Useful", parse("<article>Useful</article>", known)!!.text)
            val failure = assertThrows(IllegalStateException::class.java) { parse("<script>", known) }
            assertTrue(failure.message!!.contains("2 MiB"))
        }
    }

    @Test fun completeJsonResponsesAreNeverClipped() {
        val limit = 128 * 1024
        val exact = "a".repeat(limit).toResponseBody()
        exact.requireWithin(limit, "Text provider")
        assertEquals(limit, exact.string().length)
        val large = Buffer().write(ByteArray(limit + 1)).asResponseBody()
        val error = assertThrows(IllegalStateException::class.java) { large.requireWithin(limit, "OpenCode Go") }
        assertEquals("OpenCode Go response exceeded 128 KiB.", error.message)
    }

    @Test fun githubKeepsReadmeRatherThanFileListAndSidebar() {
        val html = """<main>files <article>Activity</article><article class="markdown-body">
            <h1>Install</h1><p>Build from source.</p><img src="/diagram.png"></article></main>"""
        val repo = snapshot(Jsoup.parse(html), "https://github.com/dev/project".toHttpUrl())
        assertEquals("dev/project", repo.title)
        assertEquals("Install Build from source.", repo.text)
        assertEquals("https://github.com/diagram.png", repo.images.single().toString())
        assertEquals("Activity", snapshot(Jsoup.parse(html), page).text)
    }

    @Test fun clipsAtUtf8BoundaryNotInsideSurrogatePair() {
        val text = "a".repeat(65_532) + "\uD840\uDC00" + "b"
        assertEquals(65_532, text.utf8Prefix(65_535).length)
        assertEquals(text.dropLast(1), text.utf8Prefix(65_536))
        assertEquals(65_536, articleFrom(Jsoup.parse("<article>$text</article>"), page).text.toByteArray().size)
    }

    @Test fun xRedirectsExcludeCloudAndLocalUsesOnlySuppliedText() {
        val item = JSONObject().put("url", "https://short.example/post").put("title", "not supplied")
            .put("resolvedUrl", "https://mobile.twitter.com./user/status/123")
            .put("text", "not supplied either").put("sharedText", "Shared words https://x.com/user/status/123")
        assertNull(modelInput(item, local = false))
        val local = modelInput(item, local = true)!!
        assertEquals("Shared words", local.text)
        assertEquals("", local.title)
        item.put("sharedText", "https://x.com/user/status/123")
        assertNull(modelInput(item, local = true))
        assertFalse("https://notx.com/".toHttpUrl().isXSite())
    }

    @Test fun promptsExcludeNotesSignedLinksAndDismissedOrUnrelatedLabels() {
        val item = JSONObject().put("url", page.toString()).put("notes", "secret note")
            .put("text", "Read the geology report https://files.example/path?sig=secret")
            .put("title", "Geology and rocks").put("dismissed", JSONArray().put("Rocks"))
        val input = modelInput(item, local = false)!!
        assertEquals(listOf("geology"), classifierChoices(item, input, listOf("GEOLOGY", "rocks", "private")))
        assertFalse(input.prompt.contains("secret"))
        assertFalse(input.prompt.contains(page.host))
    }

    @Test fun unrelatedPopularLabelsNeverBecomePromptsOrFallbackSuggestions() {
        val item = newBookmark("test", page.toString()).put("text", "Clouds over the mountains.")
        val tags = listOf("Cloud Security", "Computers", "Cooking", "AI", "Travel")
        for (local in listOf(true, false)) {
            val input = modelInput(item, local)!!
            assertEquals(setOf("title", "text"), JSONObject(input.prompt).keys().asSequence().toSet())
            assertEquals(emptyList<String>(), classifierChoices(item, input, tags))
            assertEquals(listOf("mountain"), classifierChoices(item, input, tags + listOf("Mountain", "Mountains")))
        }
        val empty = parseGeneration("""{"summary":"Clouds over the mountains.","tags":[]}""")
        val patch = modelPatch(item, tags, "local", empty, emptyList())
        assertFalse(patch.has("suggestions"))
        assertEquals(empty.summary, patch.getString("summary"))
        assertFalse(modelPatch(item, tags, "local", null, emptyList()).has("suggestions"))
    }

    @Test fun reconcilesOnlyEquivalentSpellingsAfterGeneration() {
        val item = newBookmark("test", page.toString()).put("tags", JSONArray().put("Favourites"))
            .put("dismissed", JSONArray().put("Optimisation"))
        val result = ModelResult(null, listOf("colors", "colour", "favorite", "optimization", "color theory"))
        val patch = modelPatch(item, listOf("Colour", "Colour-Theory", "Cooking"), "local", result, emptyList())
        assertEquals(listOf("Colour", "Colour-Theory"), patch.strings("suggestions"))
        assertEquals(listOf("Favourites"), item.strings("tags"))
    }

    @Test fun rejectsMalformedCompletionsRatherThanApplyingPartialResults() {
        val invalid = listOf(
            """{summary: 'News', tags: []}""",
            """{"summary":"News","tags":[]}extra""",
            """{"summary":"News","tags":[42]}""",
            """{"summary":true,"tags":[]}""",
            """{"summary":"News","summary":"Override","tags":[]}""",
            """{"summary":"News","tags":["1","2","3","4","5","6"]}""",
            """{"summary":"News","tags":["<script>"]}""",
            """{"summary":"News","tags":[],"notes":"overwrite"}""",
            """{"summary":"One. Two. Three.","tags":[]}""",
        )
        for (raw in invalid) assertThrows(IllegalStateException::class.java) { parseGeneration(raw) }
    }

    @Test fun mergesSuggestionsWithoutResurrectingDismissalsOrOverwritingManualSummary() {
        val generated = parseGeneration("""{"summary":"Source facts.","tags":["   Ai ","ai","A  B","ignored","saved"]}""")
        val item = JSONObject().put("manualSummary", true).put("dismissed", JSONArray().put("Ignored"))
            .put("tags", JSONArray().put("saved"))
        val patch = modelPatch(item, listOf("AI", "Older"), "local", generated, listOf("older", "ai"))
        assertFalse(patch.has("summary"))
        assertEquals("""["Older","AI","a b"]""", patch.getJSONArray("suggestions").toString())
    }

    @Test fun suggestionsReuseVariantsButKeepDistinctTopicsAndUserChoices() {
        val tags = listOf("Battery", "Neural Networks", "Open Source", "C++", "Design Systems")
        val item = JSONObject().put("tags", JSONArray().put("Travel Guides"))
            .put("dismissed", JSONArray().put("Watch"))
        val result = ModelResult(null, listOf("travel-guide", "watches", "batteries", "battery", "neural_network"))
        val patch = modelPatch(item, tags, "local", result, listOf("open-source", "C#", "design system"))
        assertEquals(listOf("Open Source", "C#", "Design Systems", "Battery", "Neural Networks"), patch.strings("suggestions"))
        assertFalse(patch.has("tags"))
        assertEquals(listOf("Travel Guides"), item.strings("tags"))
        assertEquals(listOf("physics", "news", "cloud", "cloud security"), suggestionsFor(
            listOf("physics", "news", "cloud", "clouds", "cloud security"), emptyList(), emptyList()))
    }

    @Test fun editorUsesUnsavedContextLocallyButNeverNotesAndRejectsBareLinks() {
        val item = newBookmark("test", "https://x.com/author/status/567").revise()
            .put("notes", "private").put("text", "restricted page text")
        assertThrows(IllegalArgumentException::class.java) { editorInput(item) }
        item.applyDraft(JSONObject().put("title", "Batteries").put("summary", "Energy storage"))
        val input = editorInput(item)
        assertEquals("Batteries", input.title)
        assertEquals("Energy storage", input.text)
        assertEquals(setOf("title", "text"), JSONObject(input.prompt).keys().asSequence().toSet())
        assertFalse(input.prompt.contains("private"))
        assertNull(modelInput(item, local = false, editing = true))
    }

    @Test fun decisionsMustAddressKnownQuestionsAndReturnNumericProbabilities() {
        val response = JSONObject("""{"answers":{"t0":{"type":"noul","noul":0.72},
            "t1":{"type":"noul","noul":0.94},"injected":{"type":"noul","noul":1}}}""")
        val choices = listOf("gold", "silver")
        assertEquals(listOf("silver"), parseDecisions(response, choices))
        for (value in listOf("0.9", 1.1, -0.5)) {
            response.getJSONObject("answers").getJSONObject("t1").put("noul", value)
            assertThrows(IllegalStateException::class.java) { parseDecisions(response, choices) }
        }
    }
}
