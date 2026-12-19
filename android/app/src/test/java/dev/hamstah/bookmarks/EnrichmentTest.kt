package dev.hamstah.bookmarks

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EnrichmentTest {
    @get:Rule val folder = TemporaryFolder()

    private fun settings(mode: String, go: Boolean = true) =
        ModelSettings(JSONObject().put("ai", mode).put("useGo", go), ModelRevision())

    private fun article() = JSONObject().put("url", "https://example.org/article").put("text", "A bicycle repair guide")

    @Test fun skippedJobsDoNotReadVocabularyOrCallProviders() {
        fun skip(item: JSONObject, config: ModelSettings) {
            val result = enrich(item, config, { error("vocabulary") }, { error("write") },
                { error("generate") }) { _, _ -> error("classify") }
            assertEquals(0, result!!.length())
        }
        skip(article(), settings("off", go = false))
        skip(article().put("note", true), settings("local"))
        skip(article().put("text", "https://example.org"), settings("remote"))
        skip(article().put("url", "https://x.com/test/status/42"), settings("off"))
        val patch = enrich(article(), settings("local", go = false), { error("vocabulary") },
            { error("write") }, { ModelResult("Only a summary.", emptyList()) }) { _, _ -> error("classify") }
        assertEquals("Only a summary.", patch!!.getString("summary"))
    }

    @Test fun capturedPostIsAvailableToGemmaButNeitherCloudStage() {
        val post = article().put("url", "https://x.com/author/status/42").put("extractor", X_CAPTURE)
            .put("sharedText", "Old caption").put("notes", "Private notes")
        for (mode in listOf("off", "remote")) {
            val result = enrich(post, settings(mode), { error("vocabulary") }, { error("checkpoint") },
                { error("cloud generation") }) { _, _ -> error("cloud classification") }
            assertEquals(0, result!!.length())
        }
        val result = enrich(post, settings("local"), { listOf("bicycle") }, { error("checkpoint") }, {
            assertEquals("A bicycle repair guide", it.text)
            ModelResult("Fix your bicycle.", listOf("bicycle"))
        }) { _, _ -> error("cloud classification") }!!
        assertEquals("Fix your bicycle.", result.getString("summary"))
        assertEquals(listOf("bicycle"), result.strings("suggestions"))
    }

    @Test fun failedGoRetriesOnlyClassificationEvenAfterReopeningTheLibrary() {
        for (mode in listOf("local", "remote")) {
            val file = folder.newFile("$mode.db")
            val config = settings(mode)
            val db = Library(file)
            val id = db.use {
                val id = db.capture("https://example.org/article", "A bicycle repair guide").getString("id")
                val job = db.pending("enrich").single()
                val problem = assertThrows(GoFailure::class.java) {
                    enrich(job, config, { listOf("Bicycle") }, { db.checkpointGeneration(job, it) },
                        { ModelResult("How to fix a bicycle.", listOf("maintenance")) }) { _, _ ->
                        assertEquals("How to fix a bicycle.", db.get(id)!!.getString("summary"))
                        throw RetryAfter(120)
                    }
                }
                assertEquals(120L, (problem.reason as RetryAfter).seconds)
                db.defer("enrich", job, Long.MAX_VALUE, "OpenCode Go: rate limited")
                assertTrue(db.pending("enrich").isEmpty())
                val saved = db.get(id)!!
                assertEquals(mode, saved.getString("summaryOrigin"))
                assertEquals(listOf("maintenance"), saved.strings("suggestions"))
                assertFalse(saved.has("_generation"))
                id
            }
            Library(file).use { reopened ->
                reopened.retryDeferred()
                val retry = reopened.pending("enrich").single()
                val result = enrich(retry, config, { listOf("Bicycle") }, { error("duplicate checkpoint") },
                    { error("duplicate generation") }) { _, choices -> choices }
                reopened.complete("enrich", retry, result!!)
                val item = reopened.get(id)!!
                assertEquals("How to fix a bicycle.", item.getString("summary"))
                assertEquals(listOf("maintenance", "Bicycle"), item.strings("suggestions"))
                assertTrue(reopened.pending("enrich").isEmpty())
                reopened.requeue("enrich")
                assertFalse(reopened.pending("enrich").single().has("_generation"))
            }
        }
    }

    @Test fun titleEditAfterCheckpointRegeneratesButUnrelatedEditsKeepTheClassifierRetry() {
        for (mode in listOf("local", "remote")) Library(folder.newFile()).use { db ->
            val config = settings(mode)
            val id = db.capture("https://example.org/article", "A bicycle repair guide").getString("id")
            val titles = mutableListOf<String>()
            fun run(job: JSONObject) = enrich(job, config, { listOf("Bicycle") }, { db.checkpointGeneration(job, it) }, {
                titles.add(it.title)
                ModelResult("Summary ${titles.size}.", emptyList())
            }) { _, _ -> throw IOException() }

            val first = db.pending("enrich").single()
            assertThrows(GoFailure::class.java) { run(first) }
            db.edit(JSONObject().put("id", id).put("notes", "Private notes"))
            val retry = db.pending("enrich").single()
            assertThrows(GoFailure::class.java) { run(retry) }
            assertEquals(1, titles.size)

            db.defer("enrich", retry, Long.MAX_VALUE, "Go unavailable")
            db.edit(JSONObject().put("id", id).put("title", "Fix a chain"))
            val changed = db.pending("enrich").single()
            assertFalse(changed.has("_generation"))
            assertThrows(GoFailure::class.java) { run(changed) }
            assertEquals(2, titles.size)
            assertEquals("Fix a chain", titles.last())
            assertEquals("Summary 2.", db.get(id)!!.getString("summary"))
        }
    }

    @Test fun emptyGenerationPatchStillCheckpointsWithoutOverwritingManualSummary() {
        Library(folder.newFile()).use { db ->
            val id = db.capture("https://example.org/article", "A bicycle repair guide").getString("id")
            db.edit(JSONObject().put("id", id).put("summary", "My own summary."))
            val job = db.pending("enrich").single()
            val original = job.getString("version")
            assertThrows(GoFailure::class.java) {
                enrich(job, settings("local"), { listOf("Bicycle") }, { db.checkpointGeneration(job, it) },
                    { ModelResult("Generated summary.", emptyList()) }) { _, _ -> error("Invalid Go decision.") }
            }
            assertTrue(db.pending("enrich").single().has("_generation"))
            assertEquals(original, db.get(id)!!.getString("version"))
            assertEquals("My own summary.", db.get(id)!!.getString("summary"))
        }
    }

    @Test fun supersededGenerationCannotSendTheArticleToGo() {
        Library(folder.newFile()).use { db ->
            val id = db.capture("https://example.org/article", "A bicycle repair guide").getString("id")
            val job = db.pending("enrich").single()
            val result = enrich(job, settings("remote"), { listOf("bicycle") }, { db.checkpointGeneration(job, it) }, {
                db.requeue("enrich")
                ModelResult("Outdated.", listOf("maintenance"))
            }) { _, _ -> error("stale classifier request") }
            assertNull(result)
            assertFalse(db.get(id)!!.getString("summary") == "Outdated.")
            assertFalse(db.pending("enrich").single().has("_generation"))
        }
    }

    @Test fun revokingDuringGenerationOrCheckpointPreventsGoDispatch() {
        for (duringGeneration in listOf(true, false)) {
            val config = settings("local")
            val result = enrich(article(), config, { listOf("bicycle") }, {
                config.revision.revoke()
                true
            }, {
                if (duringGeneration) config.revision.revoke()
                ModelResult("A guide.", emptyList())
            }) { _, _ -> error("revoked Go request") }
            assertNull(result)
        }
    }

    @Test fun settingsWriteClosesAdmissionBeforeCommitAndRenewsTheLastGrantOnFailure() {
        val store = CommittedSettings()
        val client = OkHttpClient()
        fun call() = client.newCall(Request.Builder().url("https://example.org/").build())
        store.read { """{"useGo":true}""" }
        val original = store.revision
        val active = call()
        original.withCall(active) {
            assertThrows(IOException::class.java) {
                store.save("""{"useGo":false}""", modelChanged = true) {
                    assertTrue(active.isCanceled())
                    assertThrows(IllegalStateException::class.java) { original.withCall(call()) { throw AssertionError() } }
                    throw IOException("Storage full")
                }
            }
        }
        assertFalse(original.current)
        val renewed = store.revision
        renewed.withCall(call()) { assertTrue(store.read { error("reload") }.getBoolean("useGo")) }
        store.save("""{"useGo":false}""", modelChanged = true) {
            assertThrows(IllegalStateException::class.java) { renewed.withCall(call()) { throw AssertionError() } }
        }
        assertFalse(store.read { error("reload") }.getBoolean("useGo"))
    }

    @Test fun revisionCancelsActiveCallsAndRejectsLateDispatchWithoutBlockingNewConsent() {
        val client = OkHttpClient()
        fun call() = client.newCall(Request.Builder().url("https://example.org/").build())
        val first = ModelRevision()
        val active = call()
        val completed = call()
        first.withCall(completed) { assertFalse(completed.isCanceled()) }
        first.withCall(active) {
            first.revoke()
            assertTrue(active.isCanceled())
            assertFalse(completed.isCanceled())
        }
        var attempts = 0
        assertThrows(IllegalStateException::class.java) { first.withCall(call()) { attempts++ } }
        ModelRevision().withCall(call()) { attempts++ }
        assertEquals(1, attempts)
    }

    @Test fun engineIsExclusiveReusedOnlyWithinItsBatchAndReleasedOnFailure() {
        val slot = EngineSlot<AutoCloseable>()
        val worker = Any()
        val editor = Any()
        var loaded = 0
        var closed = 0
        fun load(): AutoCloseable {
            assertEquals(loaded, closed)
            loaded++
            return AutoCloseable { closed++ }
        }
        fun infer(owner: Any, file: String = "model", policy: String = "v1") =
            slot.run(owner, File(file), policy, ::load) { loaded }
        assertEquals(1, infer(worker))
        assertEquals(1, infer(worker))
        assertEquals(2, infer(worker, policy = "v2"))
        assertEquals(3, infer(worker, "other", "v2"))
        assertEquals(4, infer(editor))
        slot.close(worker)
        assertEquals(3, closed)
        slot.close(editor)
        assertEquals(4, closed)
        assertThrows(IOException::class.java) {
            slot.run(worker, File("model"), "v1", ::load) { throw IOException() }
        }
        assertEquals(5, closed)
        assertEquals(6, infer(worker))
        slot.close(worker)
        assertEquals(6, closed)
    }

    @Test fun lastLocalInferenceReleasesTheEngineBeforeGoAndIdleLeasesExpireBetweenItems() {
        val expirations = mutableListOf<Runnable>()
        val slot = EngineSlot<AutoCloseable> { expirations.add(it) }
        val owner = Any()
        val release = AutoCloseable { slot.close(owner) }
        var loads = 0
        var closes = 0
        fun infer() = slot.run(owner, File("model"), "policy", {
            loads++
            AutoCloseable { closes++ }
        }) { ModelResult("A guide.", emptyList()) }

        infer()
        infer()
        expirations.first().run()
        assertEquals(1, loads)
        assertEquals(0, closes)
        expirations.last().run()
        assertEquals(1, closes)

        val result = enrich(article(), settings("local"), { listOf("Bicycle") }, { true }, { infer() }, release) { _, tags ->
            assertEquals(2, loads)
            assertEquals(loads, closes)
            tags
        }
        assertEquals(listOf("Bicycle"), result!!.strings("suggestions"))
    }

    @Test fun maintenanceReclaimsAbandonedCandidatesButProtectsSelectionAndOngoingTransfers() {
        val selected = File.createTempFile("model-", ".litertlm", folder.root)
        val candidate = File.createTempFile("model-", ".litertlm", folder.root)
        val predecessor = folder.newFile("model.litertlm")
        val abandoned = File.createTempFile("import", ".litertlm", folder.root)
        val partial = folder.newFile("gemma-e2b.part")
        val unrelated = folder.newFile("benchmark.litertlm")
        withModelImport(folder.root) { active ->
            reclaimModels(folder.root) { selected.absolutePath }
            for (file in listOf(candidate, predecessor, abandoned)) assertFalse(file.exists())
            for (file in listOf(selected, active, partial, unrelated)) assertTrue(file.isFile)
        }
    }

    @Test fun pickedModelRejectsTruncationWrongFormatAndInvalidHeaderBounds() {
        val file = folder.newFile()
        fun container(major: Int = 1, end: Long = 48) = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            .put("LITERTLM".toByteArray()).putInt(major).putLong(24, end).array()
        for (bad in listOf(ByteArray(0), "LITERTLM".toByteArray(), ByteArray(64), container(2),
            container(end = 32), container(end = 64), container(end = Long.MAX_VALUE))) {
            assertThrows(IllegalArgumentException::class.java) { copyPickedModel(bad.inputStream(), file) }
        }
        val bytes = container()
        copyPickedModel(bytes.inputStream(), file)
        assertTrue(bytes.contentEquals(file.readBytes()))
    }

    @Test fun failedModelPublicationPreservesWorkingFileAndCleansUpCandidate() {
        val previous = folder.newFile().apply { writeText("working") }
        val candidate = folder.newFile().apply { writeText("replacement") }
        assertThrows(IllegalStateException::class.java) {
            promoteModel(candidate, previous) { error("preferences full") }
        }
        assertEquals("working", previous.readText())
        assertEquals(listOf(previous), folder.root.listFiles()!!.toList())
        candidate.writeText("verified")
        var selected: File? = null
        promoteModel(candidate, previous) {
            assertTrue(previous.exists())
            selected = it
        }
        assertEquals("verified", selected!!.readText())
        assertFalse(previous.exists())
    }
}
