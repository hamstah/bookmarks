package dev.hamstah.bookmarks

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.select.Selector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

private val customRules by lazy {
    val policy = RuntimeAssets.embedded.policy("extraction")
    policy.getJSONArray("sites").put(JSONObject("""{
        "host":"journal.example", "root":".story", "remove":".subscribe", "extractor":"journal-v1",
        "title":[{"selector":"header h1"}], "author":[{"selector":"header", "attribute":"data-author"}]
    }"""))
    policy.put("roots", JSONArray().put(".report"))
    policy.put("images", "img[data-original]").put("imageSources", JSONArray().put("data-original"))
    ExtractorRules(policy)
}

class ExtractionPolicyTest {
    @Test fun hiddenArticleFallbackValidatesSelectorsAndThresholds() {
        fun rules(field: String, value: Any) = ExtractorRules(RuntimeAssets.embedded.policy("extraction").apply {
            getJSONObject("fallback").put(field, value)
        })
        for (field in listOf("hidden", "exclude")) {
            assertThrows(Selector.SelectorParseException::class.java) { rules(field, "[") }
        }
        for (field in listOf("thinChars", "minGain")) {
            for (value in listOf("100", 1.5, 0, 65537)) {
                assertThrows(IllegalArgumentException::class.java) { rules(field, value) }
            }
        }
    }

    @Test fun fallbackUsesPolicyRootsAndRequiresEnoughAdditionalText() {
        val policy = RuntimeAssets.embedded.policy("extraction").apply {
            put("roots", JSONArray().put(".story"))
            getJSONObject("fallback").put("thinChars", 5).put("minGain", 10)
        }
        val rules = ExtractorRules(policy)
        fun capture(visible: String, hidden: String) = rules.extract(
            Jsoup.parse("""<div hidden><article>Not the story to select</article>
                <div class=story>$hidden</div></div><div class=story>$visible</div>"""),
            "https://journal.example/news".toHttpUrl()).text
        assertEquals("Read", capture("Read", "Short preview"))
        assertEquals("Full narrative", capture("Read", "Full narrative"))
        assertEquals("Ready", capture("Ready", "A much longer narrative"))
    }

    @Test fun siteMetadataCanLiveOutsideTheArticleWithoutCapturingOtherContent() {
        val document = Jsoup.parse("""<title>Home</title><meta name="description" content="Brief">
            <header data-author="Pat"><h1>Headline</h1></header><article>Unrelated</article>
            <div class="story">Intro <article>Story</article><nav>Menu</nav><div class="subscribe">Pay</div>
            <img data-original="/photo.jpg" alt="Photo"></div><img data-original="/footer.jpg">""")
        val article = customRules.extract(document, "https://journal.example/news/my/story".toHttpUrl())
        assertEquals("journal-v1", article.extractor)
        assertEquals("Headline", article.title)
        assertEquals("Pat", article.author)
        assertEquals("Brief", article.description)
        assertEquals("Intro Story", article.text)
        assertEquals("https://journal.example/photo.jpg", article.images.single().toString())
    }

    @Test fun missingSiteRootUsesGenericPolicyWithoutRelaxingNativeUrlChecks() {
        val document = Jsoup.parse("""<link rel="canonical" href="https://other.example/">
            <article>Unrelated</article><div class="report">Report
            <img data-original="https://user:password@journal.example/secret.jpg">
            <img data-original="https://pbs.twimg.com/photo.jpg"><img data-original="http://journal.example/photo.jpg">
            <img data-original="/public.jpg"></div>""")
        val article = customRules.extract(document, "https://journal.example/news".toHttpUrl())
        assertEquals("Report", article.text)
        assertNull(article.canonical)
        assertEquals("https://journal.example/public.jpg", article.images.single().toString())
    }

    @Test fun repositoryRuleAcceptsTrailingSlashButNotSubpages() {
        val html = "<article>Activity</article><div id=readme><article>Guide</article></div>"
        fun read(path: String) = snapshot(Jsoup.parse(html), "https://github.com/dev/project/$path".toHttpUrl())
        val repo = read("")
        assertEquals("dev", repo.author)
        assertEquals("Guide", repo.text)
        assertEquals("Activity", read("issues/1").text)
    }
}
