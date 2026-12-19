package dev.hamstah.bookmarks

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import org.json.JSONObject
import java.util.UUID
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class TransfersTest {
    @get:Rule val folder = TemporaryFolder()

    private fun response(bytes: String, range: String? = null) = Response.Builder()
        .request(Request.Builder().url("https://example.org/model").build())
        .protocol(Protocol.HTTP_1_1).message("OK").body(bytes.toResponseBody())
        .code(if (range == null) 200 else 206).apply { if (range != null) header("Content-Range", range) }.build()

    @Test fun resumeVerifiesTheEntireFileIncludingPreviousBytes() {
        val file = folder.newFile().apply { writeText("abc") }
        val progress = mutableListOf<Long>()
        response("def", "bytes 3-5/6").use { receiveModel(it, file, 6, progress::add) }
        assertEquals(listOf(3L, 6L), progress)
        assertEquals("abcdef", file.readText())
        val digest = sha256("abcdef".toByteArray())
        verifyModel(file, 6, digest) {}
        file.writeText("xxxdef")
        assertThrows(IllegalStateException::class.java) { verifyModel(file, 6, digest) {} }
    }

    @Test fun refusesMismatchedRangeAndRestartsWhenTheServerIgnoresRange() {
        val file = folder.newFile().apply { writeText("abc") }
        assertThrows(IllegalStateException::class.java) {
            response("def", "bytes 0-2/6").use { receiveModel(it, file, 6) {} }
        }
        assertEquals("abc", file.readText())
        response("123456").use { receiveModel(it, file, 6) {} }
        assertEquals("123456", file.readText())
    }

    @Test fun incompleteAndCancelledTransfersCannotPassVerification() {
        val file = folder.newFile()
        assertThrows(IllegalStateException::class.java) { response("short").use { receiveModel(it, file, 99) {} } }
        assertEquals(0L, file.length())
        val payload = "a".repeat(524288)
        assertThrows(InterruptedIOException::class.java) {
            response(payload).use { receiveModel(it, file, payload.length.toLong()) { n -> if (n > 0) throw InterruptedIOException() } }
        }
        val hash = sha256(payload.toByteArray())
        assertThrows(IllegalStateException::class.java) { verifyModel(file, payload.length.toLong(), hash) {} }
        file.writeText(payload)
        assertThrows(InterruptedIOException::class.java) { verifyModel(file, file.length(), hash) { throw InterruptedIOException() } }
    }

    @Test fun retryPreemptsBackoffButNotActiveWorkOrServerLimits() {
        val delayed = WorkInfo(UUID.randomUUID(), WorkInfo.State.ENQUEUED, emptySet(), runAttemptCount = 2)
        val batch = WorkInfo(UUID.randomUUID(), WorkInfo.State.ENQUEUED, setOf(SYNC_BATCH), runAttemptCount = 1)
        val running = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(SYNC_BATCH))
        val failed = JSONObject().put("syncError", "Network or file unavailable.")
        val state = failed.withSyncWork(listOf(delayed))
        assertEquals(false, state.getBoolean("syncRunning"))
        assertEquals("Retry scheduled", state.getString("syncStatus"))
        assertEquals(ExistingWorkPolicy.REPLACE, manualSyncPolicy(listOf(delayed), 0))
        assertEquals(ExistingWorkPolicy.KEEP, manualSyncPolicy(listOf(batch), 0))
        assertEquals(null, manualSyncPolicy(listOf(delayed), 1))
        assertEquals(null, manualSyncPolicy(listOf(delayed, running), 0))
        val active = failed.withSyncWork(listOf(delayed, running))
        assertEquals(true, active.getBoolean("syncRunning"))
        assertEquals("", active.getString("syncError"))
        assertEquals("", JSONObject().withSyncWork(listOf(batch)).getString("syncStatus"))
    }

    @Test fun accountResetCannotInheritAnInflightWorkersFailureOrCooldown() {
        Library(folder.newFile()).use { db ->
            val prefs = JSONObject().put("dropboxKey", "app").put("dropboxAccountKey", "app")
                .put("dropboxAccountId", "old").put("dropboxRefresh", "original")
            fun save(patch: JSONObject) {
                assertTrue(Thread.holdsLock(syncLock))
                for (key in patch.keys()) prefs.put(key, patch.get(key))
            }

            val started = CountDownLatch(1)
            val reset = FutureTask {
                started.countDown()
                updateDropboxAccount({
                    assertTrue(Thread.holdsLock(syncLock))
                    dropboxConnection(prefs, "fresh", "new", db::resetSync) { error("Not a legacy account") }
                }) { patch ->
                    assertEquals("Rate limited", prefs.getString("syncError"))
                    assertTrue(prefs.getLong("syncAfter") > 0)
                    save(patch)
                }
            }
            val reconnect = Thread(reset)
            try {
                runJobAttempt("sync", {
                    assertTrue(Thread.holdsLock(syncLock))
                    reconnect.start()
                    assertTrue(started.await(2, TimeUnit.SECONDS))
                    throw RetryAfter(120)
                }) { failure ->
                    val retry = SyncClock(1_000, 500, 1).retry((failure as RetryAfter).seconds * 1000)
                    save(retry.put("syncError", "Rate limited"))
                }
                reset.get(2, TimeUnit.SECONDS)
                assertEquals("new", prefs.getString("dropboxAccountId"))
                assertEquals("", prefs.getString("syncError"))
                assertEquals(0L, prefs.getLong("syncAfter"))
            } finally {
                reconnect.join(2_000)
            }
        }
    }

    @Test fun syncErrorsExplainFailuresWithoutLeakingPathsOrUrls() {
        assertEquals(true, syncFailure(java.net.SocketTimeoutException()).contains("timed out"))
        assertEquals(true, syncFailure(java.net.UnknownHostException()).contains("DNS"))
        val file = syncFailure(java.io.FileNotFoundException("/private/path"))
        assertEquals(true, file.contains("local"))
        assertEquals(false, file.contains("/private/path"))
    }

    @Test fun syncCountsSuccessfulTransfersNotConflictsOrScannedEntries() {
        val phases = mutableListOf<String>()
        val store = ReportingStore(object : SyncStore {
            override fun changes(cursor: String?) = SyncStore.Page(listOf(SyncStore.Change("ignored", "r1")), "next", false)
            override fun read(key: String) = if (key == "missing") null else SyncStore.Download("r2", "body".byteInputStream())
            override fun writeImage(key: String, file: java.io.File) = throw SyncStore.Conflict()
            override fun write(key: String, bytes: ByteArray, expectedVersion: String?): String {
                if (expectedVersion == null) throw SyncStore.Conflict()
                return "r3"
            }
        }, TransferProgress(phases::add))
        store.changes(null)
        store.read("missing")
        store.read("record")!!.close()
        assertThrows(SyncStore.Conflict::class.java) { store.write("record", byteArrayOf(1), null) }
        store.write("record", byteArrayOf(1), "r2")
        assertEquals(1, store.uploaded)
        assertEquals(1, store.downloaded)
        assertEquals(listOf("Checking Dropbox", "Downloading", "Uploading"), phases.map { it.substringBefore(" ·") }.distinct())
    }
}
