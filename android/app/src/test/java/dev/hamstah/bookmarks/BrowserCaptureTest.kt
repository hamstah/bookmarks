package dev.hamstah.bookmarks

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserCaptureTest {
    @get:Rule val folder = TemporaryFolder()
    private val page = "https://example.org/article"
    private fun rendered(url: String = page) = JSONObject().put("url", url).put("title", "Article")
        .put("author", "A. Writer").put("text", "Rendered article on permafrost.").put("description", "An overview.")
        .put("links", JSONArray(listOf("https://example.org/related", "javascript:void(0)", "https://user:pw@example.org")))
        .put("canonical", "https://other.example/unrelated")
        .put("images", JSONArray().put(JSONObject().put("url", "https://example.org/cover").put("alt", "Glacier")))

    private val status = "https://x.com/author/status/18446744073709551615"
    private fun post(count: Int) = rendered(status).put("images", JSONArray(
        List(count) { JSONObject().put("url", "https://pbs.twimg.com/media/$it").put("alt", "Photo $it").put("hash", sha256(sampleGif(it))) }
    ))

    @Test fun chromePostReplacesOfflineCopyWithoutChangingNotesOrFetchingThePage() {
        Library(folder.newFile()).use { db ->
            val api = WebApi(db)
            val imported = db.capture("https://twitter.com/i/web/status/18446744073709551615", "", imported = true)
            val id = imported.getString("id")
            db.edit(JSONObject().put("id", id).put("notes", "Private notes"))
            val uploads = CaptureUploads(folder.newFolder(), status, "token")
            val hashes = List(8) { uploads.add(sampleGif(it).inputStream()) }
            val snapshot = BrowserCapture(post(8), uploads)
            assertEquals(8, snapshot.article.images.size)
            assertEquals(id, snapshot.save(db, null))
            assertEquals(hashes, db.get(id)!!.strings("images"))
            val detail = api.call("get", JSONObject().put("id", id)) as JSONObject
            assertEquals(hashes, detail.strings("images"))
            assertFalse(detail.getBoolean("canCapture"))
            detail.displayImages { hash -> if (hash == hashes[2]) null else "file:///$hash" }
            assertEquals(hashes.mapIndexed { i, hash -> if (i == 2) "" else "file:///$hash" }, detail.strings("images"))
            assertEquals(listOf(id), db.list("is:offline permafrost", "").pageIds())
            val update = post(0).put("text", "Updated thread").put("description", "").put("notes", "Injected")
            assertEquals(id, api.call("rendered", update, extension = true))
            val record = db.get(id)!!
            assertEquals("Updated thread", record.getString("text"))
            assertEquals("Private notes", record.getString("notes"))
            assertFalse(record.has("altText"))
            assertTrue(record.strings("images").isEmpty())
            assertEquals("Updated thread", db.pending("enrich").single().getString("text"))
            assertTrue(db.pending("extract").isEmpty())
            assertThrows(IllegalArgumentException::class.java) { db.capturePage(id) }
            assertThrows(IllegalArgumentException::class.java) { api.call("rendered", update) }
            assertThrows(IllegalArgumentException::class.java) { snapshot.save(db, null, id) }
        }
    }

    @Test fun shortLinkToPostStaysRestrictedAfterChromeCapture() {
        Library(folder.newFile()).use { db ->
            val id = db.capture("https://short.example/post", "").getString("id")
            db.complete("extract", db.pending("extract").single(), JSONObject().put("resolvedUrl", status))
            val api = WebApi(db)
            assertEquals(id, api.call("rendered", post(0), extension = true))
            val item = db.get(id)!!
            assertEquals(status, item.getString("resolvedUrl"))
            assertFalse(item.canCapturePage())
            assertNull(modelInput(item, local = false))
            assertEquals("Rendered article on permafrost.", modelInput(item, local = true)!!.text)
        }
    }

    @Test fun onlyStatusPagesAndPicturesFromThisCaptureAreAccepted() {
        val uploads = CaptureUploads(folder.newFolder(), status, "token")
        repeat(24) { uploads.add(sampleGif(it).inputStream()) }
        assertEquals(24, BrowserCapture(post(24), uploads).article.images.size)
        assertThrows(IllegalArgumentException::class.java) { BrowserCapture(post(25), uploads) }
        assertThrows(IllegalStateException::class.java) { uploads.add(sampleGif(24).inputStream()) }
        assertThrows(IllegalArgumentException::class.java) { BrowserCapture(post(1)) }
        assertThrows(IllegalArgumentException::class.java) { BrowserCapture(post(1).put("url", page), uploads) }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserCapture(post(1).apply { getJSONArray("images").getJSONObject(0).remove("hash") }, uploads)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BrowserCapture(post(1).apply { getJSONArray("images").getJSONObject(0).put("hash", "a".repeat(64)) }, uploads)
        }
        for (url in listOf("https://x.com/home", "https://twitter.com/a/status/bad", "https://pbs.twimg.com/u/status/1")) {
            assertThrows(IllegalArgumentException::class.java) { BrowserCapture(post(0).put("url", url)) }
        }
        for (url in listOf(status, "https://pbs.twimg.com/media/example", "https://twitter.com/a/status/1")) {
            assertNull(browserUrl(url))
            assertEquals("blocked", SnapshotFetch().get(url.toHttpUrl(), { "blocked" }) { error("Fetched $url") })
        }
    }

    @Test fun onlyWebsiteForbiddenRequiresBrowserEvenWithRetryAfter() {
        fun response(code: Int) = Response.Builder().code(code).message("Failed").protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url(page).build()).header("Retry-After", "60").build()
        assertThrows(BrowserRequired::class.java) { response(403).checkWebsite() }
        assertThrows(RetryAfter::class.java) { response(403).checkSuccess("Text provider") }
        assertThrows(RetryAfter::class.java) { response(429).checkWebsite() }
    }

    @Test fun parkedRedirectSurvivesReopenAndCanOnlySaveTheDestination() {
        val short = "https://short.example/a"
        val destination = "$page?id=42&utm_source=share#story"
        val response = Response.Builder().code(403).message("Forbidden").protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url(destination).build()).build()
        val forbidden = assertThrows(BrowserRequired::class.java) { response.checkWebsite() }
        assertEquals(destination, forbidden.destination.toString())
        assertFalse(forbidden.message!!.contains("id=42"))
        val file = folder.newFile()
        val id = Library(file).use { db ->
            val id = db.capture(short, "").getString("id")
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE,
                forbidden.message!!, forbidden.destination.toString())
            id
        }
        Library(file).use { db ->
            assertEquals(destination, db.nextBrowserCapture(0)!!.getString("url"))
            assertEquals(destination, db.browserCapture(id)!!.getString("url"))
            assertEquals(short, db.get(id)!!.getString("url"))
            for (wrong in listOf(short, "$page?id=43#story", "$page?id=42#login")) {
                assertThrows(IllegalArgumentException::class.java) { BrowserCapture(rendered(wrong)).save(db, null, id) }
            }
            val capture = BrowserCapture(rendered("$page?id=42#story").put("text", "Signed-in article on permafrost."))
            assertEquals(id, capture.save(db, null, id, db.browserCapture(id)!!.getLong("_job")))
            assertNull(db.nextBrowserCapture(0))
            assertEquals(short, db.get(id)!!.getString("url"))
            assertEquals("Signed-in article on permafrost.", db.get(id)!!.getString("text"))
        }
    }

    @Test fun replacingAJobInvalidatesTheOldCaptureWhileSaving() {
        Library(folder.newFile()).use { db ->
            val short = "https://short.example/a"
            val id = db.capture(short, "").getString("id")
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", page)
            val snapshot = BrowserCapture(rendered())
            db.requireCapturePage(db.get(id)!!, page)
            db.capturePage(id)
            assertEquals(short, db.browserCapture(id)!!.getString("url"))
            assertThrows(IllegalArgumentException::class.java) {
                db.saveRendered(id, page, snapshot.article, emptyList(), explicit = true)
            }
            assertEquals(id, db.pending("extract").single().getString("id"))
        }
    }

    @Test fun extensionCaptureOfFinalPageCompletesItsShortLinkRatherThanCreatingADuplicate() {
        Library(folder.newFile()).use { db ->
            val id = db.capture("https://short.example/a", "").getString("id")
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", "$page?utm_source=a")
            assertEquals(id, WebApi(db).call("rendered", rendered()))
            assertNull(db.nextBrowserCapture(0))
            assertEquals(1, db.list("", "").getJSONArray("rows").length())
        }
    }

    @Test fun oldExtensionAliasCannotOverrideANewerParkedDestination() {
        Library(folder.newFile()).use { db ->
            val id = db.capture("https://short.example/a", "").getString("id")
            db.complete("extract", db.pending("extract").single(), JSONObject().put("resolvedUrl", page))
            assertEquals(id, db.getForDisplay(bookmarkId(page))!!.getString("id"))
            db.capturePage(id)
            val destination = "$page?id=2"
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", destination)
            assertThrows(IllegalArgumentException::class.java) { BrowserCapture(rendered()).save(db, null) }
            assertEquals(destination, db.nextBrowserCapture(0)!!.getString("url"))
        }
    }

    @Test fun parkedCaptureRequiresExactOriginAndEncodedPathOnPhoneAndDesktop() {
        val destination = "$page/?utm_medium=share"
        for (different in listOf(page, "https://www.example.org/article/", "$page//", "$page%2F",
            "https://example.org:8443/article/")) {
            Library(folder.newFile()).use { db ->
                val short = "https://short.example/a"
                val id = db.capture(short, "").getString("id")
                db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", destination)
                assertFalse(sameCapturePage(destination.toHttpUrl(), different.toHttpUrl()))
                val snapshot = BrowserCapture(rendered(different))
                assertThrows(IllegalArgumentException::class.java) { snapshot.save(db, null, id) }
                assertThrows(IllegalArgumentException::class.java) {
                    db.saveRendered(id, different, snapshot.article, emptyList())
                }
                assertEquals(bookmarkId(different), WebApi(db).call("rendered", rendered(different)))
                assertEquals(id, db.nextBrowserCapture(0)!!.getString("id"))
                assertEquals("", db.get(id)!!.getString("text"))
                assertEquals(id, WebApi(db).call("rendered", rendered("$page/")))
                assertNull(db.nextBrowserCapture(0))
            }
        }
    }

    @Test fun phoneAppliesRenderedPageToExistingDestinationAfterMergingAnnotations() {
        Library(folder.newFile()).use { db ->
            val owner = WebApi(db).call("rendered", rendered().put("text", "Old article")) as String
            db.edit(JSONObject().put("id", owner).put("title", "My title"))
            val short = db.capture("https://short.example/a", "", notes = "Keep this").getString("id")
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", page)
            val item = db.browserCapture(short)!!
            val capture = BrowserCapture(rendered(item.getString("url")).put("text", "Fresh article").put("links", JSONArray()))
            db.capturePage(owner)
            val stale = db.pending("extract").single()
            assertEquals(owner, capture.save(db, null, short, item.getLong("_job")))
            assertTrue(db.pending("extract").isEmpty())
            db.complete("extract", stale, JSONObject().put("text", "Obsolete"))
            val saved = db.get(owner)!!
            assertEquals("Fresh article", saved.getString("text"))
            assertTrue(saved.strings("links").isEmpty())
            assertEquals("My title", saved.getString("title"))
            assertEquals("Keep this", saved.getString("notes"))
            assertEquals(owner, db.getForDisplay(short)!!.getString("id"))
            assertNull(db.nextBrowserCapture(0))
            assertEquals("Fresh article", db.pending("enrich").single().getString("text"))
        }
    }

    @Test fun desktopReplacesExistingDestinationAndCompletesItsParkedShortLink() {
        Library(folder.newFile()).use { db ->
            val owner = WebApi(db).call("rendered", rendered().put("text", "Old article")) as String
            db.edit(JSONObject().put("id", owner).put("notes", "Destination annotation"))
            val short = db.capture("https://short.example/a", "").getString("id")
            db.edit(JSONObject().put("id", short).put("summary", "My summary"))
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", "$page?utm_source=a")
            assertEquals(owner, WebApi(db).call("rendered", rendered()))
            assertNull(db.nextBrowserCapture(0))
            assertEquals(owner, db.getForDisplay(short)!!.getString("id"))
            val saved = db.get(owner)!!
            assertEquals("Rendered article on permafrost.", saved.getString("text"))
            assertEquals("My summary", saved.getString("summary"))
            assertEquals("Destination annotation", saved.getString("notes"))
            assertEquals(1, db.list("", "").getJSONArray("rows").length())
        }
    }

    @Test fun conflictingParkedDestinationRollsBackMergeWithoutCompletingEitherJob() {
        Library(folder.newFile()).use { db ->
            val owner = WebApi(db).call("rendered", rendered().put("text", "Older copy")) as String
            db.capturePage(owner)
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", "$page/new")
            val short = db.capture("https://short.example/a", "", notes = "Keep this").getString("id")
            db.defer("extract", db.pending("extract").single(), BROWSER_CAPTURE, "HTTP 403", page)
            assertThrows(IllegalArgumentException::class.java) { WebApi(db).call("rendered", rendered()) }
            assertEquals("Older copy", db.get(owner)!!.getString("text"))
            assertEquals("Keep this", db.get(short)!!.getString("notes"))
            assertEquals("$page/new", db.browserCapture(owner)!!.getString("url"))
            assertEquals(page, db.browserCapture(short)!!.getString("url"))
            assertEquals(2, db.processing(0, 0).getInt("browser"))
        }
    }

    @Test fun queryAndFragmentIdentifyTheArticleButTrackingDoesNot() {
        val target = "$page?id=1#article".toHttpUrl()
        assertTrue(sameCapturePage(target, "$page?utm_source=a&id=1&fbclid=b#article".toHttpUrl()))
        for (different in listOf("?id=2#article", "?id=1#comments", "?id=1", "?id=1&id=2#article", "#article")) {
            assertFalse(different, sameCapturePage(target, "$page$different".toHttpUrl()))
        }
        Library(folder.newFile()).use { db ->
            val id = db.capture("$page?id=1", "").getString("id")
            assertThrows(IllegalArgumentException::class.java) { BrowserCapture(rendered("$page?id=2")).save(db, null, id) }
            assertEquals(id, db.pending("extract").single().getString("id"))
        }
    }

    @Test fun previous403sParkInOrderAndSurviveRetryAllReopenAndCaptureMissing() {
        val file = folder.newFile()
        Library(file).use { db ->
            repeat(3) { db.capture("$page/$it", "") }
            for ((i, job) in db.pending("extract").withIndex()) {
                db.defer("extract", job, Long.MAX_VALUE, if (i == 1) "Timed out" else "Website returned HTTP 403.")
            }
        }
        BundledSQLiteDriver().open(file.absolutePath).use { sql -> sql.downgradeJobsTo(5) }
        Library(file).use { db ->
            val state = db.processing(0, 0)
            assertEquals(2, state.getInt("browser"))
            assertEquals(1, state.getInt("retry"))
            assertEquals(0, state.getInt("queued"))
            assertEquals(0, db.captureMissing())
            db.retryDeferred()
            val auto = db.pending("extract").single()
            assertEquals("$page/1", auto.getString("url"))
            db.complete("extract", auto, JSONObject())
            assertFalse(db.hasJobs("extract"))
            val first = db.nextBrowserCapture(0)!!
            assertEquals("$page/0", first.getString("url"))
            val second = db.nextBrowserCapture(first.getLong("_job"))!!
            assertEquals("$page/2", second.getString("url"))
            assertNull(db.nextBrowserCapture(second.getLong("_job")))
            val job = state.getJSONArray("browserJobs").getJSONObject(0)
            db.resolveJob(job.getString("queue"), job.getInt("attempts"), "skip")
            assertFalse(db.get(first.getString("id"))!!.getBoolean("deleted"))
            assertEquals(second.getString("id"), db.nextBrowserCapture(0)!!.getString("id"))
        }
    }

    @Test fun chromeCaptureUpdatesBlockedRecordPreservesManualFieldsAndSupersedesOldResults() {
        Library(folder.newFile()).use { db ->
            val id = db.capture(page, "Shared text").getString("id")
            db.edit(JSONObject().put("id", id).put("title", "My title").put("summary", "My summary")
                .put("notes", "Keep this").put("tags", JSONArray(listOf("Ice"))))
            val old = db.pending("extract").single()
            val oldTags = db.pending("enrich").single()
            db.defer("extract", old, BROWSER_CAPTURE, "HTTP 403")
            val state = db.processing(0, 0)
            assertEquals(1, state.getInt("browser"))
            assertEquals(1, state.getInt("total"))
            assertEquals(1, state.getInt("queued"))
            assertEquals(id, WebApi(db).call("rendered", rendered("$page?utm_source=new")))
            assertNull(db.nextBrowserCapture(0))
            db.complete("extract", old, JSONObject().put("text", "Obsolete"))
            db.complete("enrich", oldTags, JSONObject().put("suggestions", JSONArray(listOf("Wrong"))))
            val job = db.pending("enrich").single()
            assertTrue(job.strings("suggestions").isEmpty())
            assertEquals("Rendered article on permafrost.", job.getString("text"))
            db.complete("enrich", job, JSONObject().put("suggestions", JSONArray(listOf("Geology"))))
            val item = decodeRecord(encodeRecord(db.get(id)!!), id)
            assertEquals("My title", item.getString("title"))
            assertEquals("My summary", item.getString("summary"))
            assertEquals("Keep this", item.getString("notes"))
            assertEquals(listOf("Ice"), item.strings("tags"))
            assertEquals(listOf("Geology"), item.strings("suggestions"))
            assertEquals(listOf("https://example.org/related"), item.strings("links"))
            assertFalse(item.has("canonicalUrl"))
            assertEquals(listOf(id), db.list("is:offline tag:Ice permafrost", "").pageIds())
            assertEquals(1, db.pendingSync())
            assertEquals(0, db.processing(0, 0).getInt("total"))
        }
    }

    @Test fun newChromeCaptureIsOfflineImmediatelyWithoutAnExtraFetch() {
        Library(folder.newFile()).use { db ->
            val id = WebApi(db).call("rendered", rendered().put("text", "地".repeat(30000))
                .put("manualTitle", true).put("notes", "must not import")) as String
            val item = db.get(id)!!
            assertEquals("", item.getString("notes"))
            assertFalse(item.getBoolean("manualTitle"))
            assertEquals("An overview.", item.getString("summary"))
            assertEquals("A. Writer", item.getString("author"))
            assertEquals(65535, item.getString("text").toByteArray().size)
            assertTrue(db.pending("extract").isEmpty())
            assertEquals(id, db.pending("enrich").single().getString("id"))
            assertEquals(listOf(id), db.list("is:offline Glacier", "").pageIds())
        }
    }

    @Test fun rejectsLoginPageWrongBookmarkDeletionAndUnsafeSnapshotInput() {
        Library(folder.newFile()).use { db ->
            val id = db.capture(page, "").getString("id")
            for (url in listOf("https://example.org/login", "https://other.example/article", "https://example.org:9443/article")) {
                assertThrows(IllegalArgumentException::class.java) { BrowserCapture(rendered(url)).save(db, null, id) }
            }
            assertFalse(sameCapturePage(page.toHttpUrl(), "https://www.example.org/article/?utm_source=reader".toHttpUrl()))
            assertFalse(sameCapturePage(page.toHttpUrl(), "https://www.example.org/article/?view=reader".toHttpUrl()))
            val api = WebApi(db)
            for (bad in listOf("https://127.0.0.1/", "http://example.org", "https://user:secret@example.org/")) {
                assertThrows(IllegalStateException::class.java) { api.call("rendered", rendered(bad)) }
            }
            for (bad in listOf(rendered("https://x.com/user"), rendered("https://pbs.twimg.com/photo"),
                rendered().put("text", " ").put("description", ""), rendered().put("text", "a".repeat(65537)),
                rendered().put("links", JSONArray(List(17) { page })), rendered().put("author", 123),
                rendered().apply { getJSONArray("images").getJSONObject(0).put("jpeg", "x".repeat(800001)) })) {
                assertThrows(IllegalArgumentException::class.java) { api.call("rendered", bad) }
            }
            assertEquals(1, db.pending("extract").size)
            assertTrue(db.pending("enrich").isEmpty())
            db.delete(id)
            assertThrows(IllegalStateException::class.java) { BrowserCapture(rendered()).save(db, null, id) }
            assertTrue(db.get(id)!!.getBoolean("deleted"))
        }
    }
}
