package dev.hamstah.bookmarks

import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureIntegrityTest {
    @get:Rule val folder = TemporaryFolder()
    private val page = "https://example.org/article"

    @Test fun changingAnXLinkNeverSendsItsShareToTheNewProvider() {
        Library(folder.newFile()).use { db ->
            val id = db.capture("https://x.com/author/status/42", "Restricted text https://elsewhere.org/").getString("id")
            val stale = db.pending("enrich").single()
            val next = db.edit(JSONObject().put("id", id).put("url", page).put("notes", "Keep this")
                .put("tags", JSONArray().put("Starred")).put("title", "Manual").put("summary", "My summary"))
            db.complete("enrich", stale, JSONObject().put("suggestions", JSONArray().put("Restricted")))
            val moved = db.get(next)!!
            assertFalse(moved.has("sharedText"))
            assertFalse(moved.has("links"))
            assertFalse(moved.has("contentHash"))
            assertNull(modelInput(moved, local = false))
            assertTrue(db.pending("enrich").isEmpty())
            db.complete("extract", db.pending("extract").single(), JSONObject().put("text", "public article"))
            val fresh = db.pending("enrich").single()
            assertEquals("public article", modelInput(fresh, local = false)!!.text)
            assertEquals("Manual", fresh.getString("title"))
            assertEquals("My summary", fresh.getString("summary"))
            assertEquals("Keep this", fresh.getString("notes"))
            assertEquals(listOf("Starred"), fresh.strings("tags"))
        }
    }

    private val article = "https://journal.example/observing-the-night-sky/"

    @Test fun extensionReplacesThinAutomaticSnapshotAtSameUrl() = replaceThinSnapshot(article, article)

    @Test fun extensionReplacesThinAutomaticSnapshotAtResolvedAlias() =
        replaceThinSnapshot("https://short.example/story", article)

    @Test fun extensionReplacesThinAutomaticSnapshotFromTrackedPage() =
        replaceThinSnapshot(article, "${article}?utm_source=x")

    private fun replaceThinSnapshot(original: String, displayed: String) {
        val description = "A guide to observing faint stars after sunset."
        val title = "Observing the Night Sky — Field Journal"
        val text = "$title\n$description\nBy Field Team\n" + "Look to the east. ".repeat(926).trim()
        val payload = JSONObject().put("url", displayed).put("canonical", article).put("title", title)
            .put("author", "Field Team").put("description", description).put("text", text)
            .put("links", JSONArray(listOf("https://journal.example/author/field-team/")))
            .put("images", JSONArray().put(JSONObject().put("url", "https://journal.example/api/img/cover.png")
                .put("alt", "Observing the Night Sky")))
        val file = folder.newFile()
        val id = Library(file).use { db ->
            val id = db.capture(original, "").getString("id")
            val patch = JSONObject().put("text", description).put("title", title)
            if (original != article) patch.put("resolvedUrl", article)
            db.complete("extract", db.pending("extract").single(), patch)
            assertEquals(description, db.get(id)!!.getString("text"))
            assertEquals(id, WebApi(db).call("rendered", payload))
            id
        }
        Library(file).use { db ->
            assertEquals(text, db.get(id)!!.getString("text"))
            assertEquals(id, db.getForDisplay(bookmarkId(article))!!.getString("id"))
            assertEquals(listOf(id), db.list("", "").pageIds())
            assertEquals(text, db.pending("enrich").single().getString("text"))
        }
    }

    @Test fun renderedReplacementClearsMissingFieldsAndLeavesManualAnnotations() {
        Library(folder.newFile()).use { db ->
            val old = Article("Title", "Author", "Old text", "Old blurb", page.toHttpUrl(), listOf("$page/related"),
                emptyList(), "old alt", "browser-v1")
            val id = db.saveRendered(null, page, old, listOf("a".repeat(64)))
            db.edit(JSONObject().put("id", id).put("title", "My title").put("summary", "My summary"))
            val fresh = Article("", "", "Fresh text", "", null, emptyList(), emptyList(), "", "browser-v1")
            db.saveRendered(id, page, fresh, emptyList())
            val item = db.get(id)!!
            assertEquals("My title", item.getString("title"))
            assertEquals("My summary", item.getString("summary"))
            assertEquals("", item.getString("author"))
            assertEquals("Fresh text", item.getString("text"))
            assertTrue(item.strings("images").isEmpty())
            assertTrue(item.strings("links").isEmpty())
            assertFalse(item.has("canonicalUrl"))
            assertFalse(item.has("altText"))
            assertEquals(0, db.list("related", "").getJSONArray("rows").length())
        }
    }

    @Test fun trackedRedirectMergesWithDirectSaveAndRemainsAnAliasAfterRestart() {
        val file = folder.newFile()
        val short = "https://short.example/123"
        val target = Library(file).use { db ->
            val id = db.capture(page, "").getString("id")
            db.capture(short, "", notes = "Annotation")
            val job = db.pending("extract").single { it.getString("url") == short }
            db.complete("extract", job, JSONObject().put("resolvedUrl", "$page?msclkid=ad"))
            assertEquals("Annotation", db.get(id)!!.getString("notes"))
            assertEquals(1, db.list("", "").getJSONArray("rows").length())
            id
        }
        Library(file).use { db ->
            assertEquals(target, db.capture(short, "").getString("id"))
            assertEquals(db.get(target)!!.getString("version"), db.displayVersion(bookmarkId(short)))
        }
    }

    @Test fun legacyTrackedRecordsKeepTheirIdAndMatchNewSavesAndImports() {
        val oldUrl = "$page?msclkid=first"
        val legacy = bookmarkId(oldUrl)
        Library(folder.newFile()).use { db ->
            val old = newBookmark(legacy, oldUrl).revise()
            assertTrue(db.applyRemote(old, null))
            assertEquals(legacy, db.capture("$page?msclkid=second", "").getString("id"))
            assertEquals(legacy, db.importConflict(bookmarkId(page))!!.getString("id"))
            assertEquals(0, db.importRows(listOf(newBookmark(bookmarkId(page), page).revise()), false))
            assertEquals(oldUrl, db.get(legacy)!!.getString("url"))
            val remote = "https://short.example/other"
            val incoming = newBookmark(bookmarkId(remote), remote).put("resolvedUrl", "$page?msclkid=third")
                .put("notes", "From another device").revise()
            assertTrue(db.applyRemote(incoming, null))
            assertEquals("From another device", db.get(legacy)!!.getString("notes"))
            assertEquals(1, db.list("", "").getJSONArray("rows").length())
        }
    }

    @Test fun importedStandaloneNoteRetainsSnapshotImagesThroughSweepAndExport() {
        val dir = folder.newFolder()
        val data = "imported snapshot".toByteArray()
        val hash = sha256(data)
        File(dir, hash).writeBytes(data)
        val url = "https://notes.invalid/imported"
        val note = newBookmark(bookmarkId(url), url).put("note", true).put("notes", "Text")
            .put("images", JSONArray().put(hash)).revise()
        Library(folder.newFile(), dir).use { db ->
            val files = PortableLibrary(db, folder.newFolder(), dir)
            files.apply(decodeRecord(encodeRecord(note)), "remote")
            assertEquals(0L, db.reclaimMedia(files.recoveryDir))
            assertArrayEquals(data, files.localImage(hash).readBytes())
            val archive = folder.newFile()
            archive.outputStream().use { Backup(files, folder.root).exportTo(it) }
            java.util.zip.ZipFile(archive).use { assertEquals(setOf(hash), inspectArchive(it)) }
        }
    }

    @Test fun savingAnAlreadyPublishedPicturePreservesAnotherEditorsDraft() {
        val dir = folder.newFolder()
        val data = "shared picture".toByteArray()
        val hash = sha256(data)
        File(dir, hash).writeBytes(data)
        val preview = File(dir, "drafts/$hash").apply { parentFile!!.mkdir(); writeBytes(data) }
        Library(folder.newFile(), dir).use { db ->
            val first = db.createNote("First", "", false, listOf(hash))
            assertArrayEquals(data, preview.readBytes())
            db.delete(first)
            db.reclaimMedia(folder.newFolder())
            val second = db.createNote("Second", "", false, listOf(hash))
            assertEquals(listOf(hash), db.get(second)!!.strings("noteImages"))
            assertArrayEquals(data, File(dir, hash).readBytes())
        }
    }

    @Test fun quotaSweepProtectsLiveSnapshotRecoveryDraftAndInFlightImages() {
        val dir = folder.newFolder()
        val recovery = folder.newFolder()
        fun image(name: String) = File(dir, sha256(name.toByteArray())).apply { writeText(name) }
        val detached = image("detached")
        val shared = image("shared")
        val backup = image("recovery")
        val preview = File(dir, "drafts").apply { mkdir() }.resolve(detached.name)
        Library(folder.newFile(), dir).use { db ->
            val note = db.createNote("Note", "Body", false, listOf(detached.name, backup.name, shared.name))
            val files = PortableLibrary(db, recovery, dir)
            val before = db.get(note)!!.put("noteImages", JSONArray().put(backup.name))
            files.recover(note, encodeRecord(before))
            db.edit(JSONObject().put("id", note).put("noteImages", JSONArray()))
            val id = db.capture(page, "").getString("id")
            db.complete("extract", db.pending("extract").single(), JSONObject().put("images", JSONArray().put(shared.name)))
            preview.writeText("draft")
            withCaptureMedia { assertEquals(0L, db.reclaimMedia(recovery)) }
            assertTrue(detached.exists())
            assertEquals(detached.length(), db.reclaimMedia(recovery))
            assertFalse(detached.exists())
            assertTrue(shared.exists())
            assertTrue(backup.exists())
            assertTrue(preview.exists())
            db.delete(id)
            assertEquals(shared.length(), db.reclaimMedia(recovery))
            assertFalse(shared.exists())
            assertTrue(backup.exists())
        }
    }
}
