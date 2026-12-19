package dev.hamstah.bookmarks

import android.content.Context
import androidx.lifecycle.Observer
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.workDataOf
import org.json.JSONObject

internal fun syncQuery() = WorkQuery.Builder.fromUniqueWorkNames(listOf("sync", SYNC_BATCH))
    .addStates(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)).build()

// KEEP would ignore a tap during backoff. Only replace delayed primary
// work, not an active transfer or the separate edit batch.
internal fun manualSyncPolicy(work: List<WorkInfo>, waitMillis: Long): ExistingWorkPolicy? {
    if (waitMillis > 0 || work.any { it.state == WorkInfo.State.RUNNING }) return null
    return if (work.any { SYNC_BATCH !in it.tags && (it.runAttemptCount > 0 || it.initialDelayMillis > 0) })
        ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
}

// A retry in backoff is not an active transfer. The batch queue can outlive a
// successful manual sync, so don't report its old retry after the error clears.
internal fun JSONObject.withSyncWork(work: List<WorkInfo>): JSONObject {
    val running = work.firstOrNull { it.state == WorkInfo.State.RUNNING }
    val status = when {
        running != null -> running.progress.getString("status") ?: "Checking Dropbox…"
        work.any { SYNC_BATCH !in it.tags && it.runAttemptCount == 0 } -> "Sync queued · needs network"
        work.any { it.runAttemptCount > 0 && (SYNC_BATCH !in it.tags || optString("syncError").isNotEmpty()) } -> "Retry scheduled"
        else -> ""
    }
    if (running != null) put("syncError", "")
    return put("syncStatus", status).put("syncRunning", running != null)
}

/** Observe only unfinished work. Completed chains can have many historical rows. */
internal class TransferStatus(context: Context, notify: (String) -> Unit) {
    private val manager = WorkManager.getInstance(context)
    private val sync = manager.getWorkInfosLiveData(syncQuery())
    private val gemma = manager.getWorkInfosLiveData(
        WorkQuery.Builder.fromUniqueWorkNames(listOf("gemma")).addStates(listOf(
            WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED,
        )).build()
    )
    private val syncObserver = Observer<List<WorkInfo>> { notify("sync") }
    private val gemmaObserver = Observer<List<WorkInfo>> { notify("gemma") }

    fun start() {
        sync.observeForever(syncObserver)
        gemma.observeForever(gemmaObserver)
    }

    fun stop() {
        sync.removeObserver(syncObserver)
        gemma.removeObserver(gemmaObserver)
    }

    private fun status(work: List<WorkInfo>?, initial: String, waiting: String): String {
        if (work.isNullOrEmpty()) return ""
        val running = work.firstOrNull { it.state == WorkInfo.State.RUNNING }
        if (running != null) return running.progress.getString("status") ?: initial
        if (work.any { it.runAttemptCount > 0 }) return "Retry scheduled"
        return waiting
    }

    val syncWork get() = sync.value.orEmpty()
    val modelStatus get() = status(gemma.value, "Connecting…", "Queued · needs unmetered Wi-Fi")
}

/** Throttle writes to WorkManager's database during fast transfers. */
internal class TransferProgress(private val report: (String) -> Unit) {
    private var last = 0L
    private var stage = ""

    fun update(phase: String, count: String = "") {
        val now = System.nanoTime()
        if (phase == stage && now - last < 350_000_000L) return
        stage = phase
        last = now
        report(phase + count)
    }
}

internal fun androidx.work.Worker.progressReporter() = TransferProgress {
    setProgressAsync(workDataOf("status" to it))
}
