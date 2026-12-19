package dev.hamstah.bookmarks

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class RetryAfter(val seconds: Long) : IOException()
private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

fun maintenance(context: Context) {
    reclaimModels(context)
    val manager = WorkManager.getInstance(context)
    for (name in listOf("maintenance", "daily")) {
        val hours = if (name == "daily") 24L else 6L
        val request = PeriodicWorkRequestBuilder<Jobs>(hours, TimeUnit.HOURS)
            .setInputData(workDataOf("kind" to name)).setInitialDelay(hours, TimeUnit.HOURS)
            .setConstraints(connected).build()
        manager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}

fun schedule(context: Context) {
    val db = library(context)
    for (kind in listOf("extract", "enrich")) if (db.hasJobs(kind)) enqueue(context, kind)
    scheduleSync(context)
}

internal const val SYNC_BATCH = "sync-batch"
private val batchLock = Any()

// Off the UI thread. Keep the first deadline, including across process restarts. A RUNNING
// upload may already have read the edited record, so allow one waiting successor.
internal fun scheduleSync(context: Context, foreground: Boolean = false) {
    synchronized(batchLock) {
        val prefs = settings(context)
        if (prefs.optString("dropboxRefresh").isBlank()) return
        val manager = WorkManager.getInstance(context)
        val delay = syncDelay(prefs, library(context).pendingSync(), foreground, System.currentTimeMillis()) {
            val waiting = WorkQuery.Builder.fromUniqueWorkNames(listOf(SYNC_BATCH))
                .addStates(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED)).build()
            manager.getWorkInfos(waiting).get().isNotEmpty()
        } ?: return
        if (delay == 0L) {
            enqueue(context, "sync")
            return
        }
        val request = OneTimeWorkRequestBuilder<Jobs>().setConstraints(connected).addTag(SYNC_BATCH)
            .setInputData(workDataOf("kind" to "sync", "batch" to true))
            .setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
        manager.enqueueUniqueWork(SYNC_BATCH, ExistingWorkPolicy.APPEND_OR_REPLACE, request).result.get()
    }
}

internal fun syncNow(context: Context) = synchronized<Unit>(batchLock) {
    val manager = WorkManager.getInstance(context)
    val work = manager.getWorkInfos(syncQuery()).get()
    val prefs = settings(context)
    check(prefs.optString("dropboxRefresh").isNotBlank()) { "Connect Dropbox first." }
    val policy = manualSyncPolicy(work, prefs.optLong("syncWait"))
        ?: return@synchronized
    val request = OneTimeWorkRequestBuilder<Jobs>().setConstraints(connected)
        .setInputData(workDataOf("kind" to "sync")).build()
    manager.enqueueUniqueWork("sync", policy, request).result.get()
}

fun enqueue(context: Context, kind: String, delay: Long = 0) {
    val prefs = settings(context)
    val request = OneTimeWorkRequestBuilder<Jobs>().setInputData(workDataOf("kind" to kind))
    if (kind != "enrich" || prefs.optString("ai") == "remote" || prefs.optBoolean("useGo")) {
        request.setConstraints(connected)
    } else if (prefs.optString("ai") == "local") {
        request.setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
    }
    val cooldown = if (kind == "sync") prefs.optLong("syncWait") else prefs.optLong(kind + "After") - System.currentTimeMillis()
    val wait = maxOf(delay, cooldown)
    if (wait > 0) request.setInitialDelay(wait, TimeUnit.MILLISECONDS)
    val manager = WorkManager.getInstance(context)
    val policy = if (kind == "sync" && delay == 0L) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE
    manager.enqueueUniqueWork(kind, policy, request.build())
}

fun problem(context: Context, kind: String, text: String) {
    val key = kind + "Error"
    if (settings(context).optString(key) != text) {
        saveSettings(context, JSONObject().put(key, text))
        changed()
    }
}

// Neither a waiting batch nor a reconnect can slip between the transfer and
// persisting its failure or scheduling a retry.
internal fun <T> runJobAttempt(kind: String, work: () -> T, failure: (Exception) -> T): T {
    fun run(): T = try {
        work()
    } catch (e: Exception) {
        failure(e)
    }
    return if (kind == "sync") synchronized(syncLock) { run() } else run()
}

class Jobs(private val context: Context, params: WorkerParameters) : Worker(context, params) {
    private val kind = inputData.getString("kind")!!

    override fun doWork(): Result {
        if (kind != "sync" && settings(context).optLong(kind + "After") > System.currentTimeMillis()) return Result.success()
        return runJobAttempt(kind, {
            when (kind) {
                "maintenance" -> {
                    schedule(context)
                    reclaimModels(context)
                    reclaimIfNeeded(context)
                }
                "daily" -> if (settings(context).optBoolean("xAuto")) XBookmarks(context).pull(20)
                "importX" -> XBookmarks(context).pull(100)
                "sync" -> {
                    val prefs = settings(context)
                    val refresh = prefs.optString("dropboxRefresh")
                    if (refresh.isBlank() || prefs.optLong("syncWait") > 0) return@runJobAttempt Result.success()
                    // A manual sync or an earlier batch may already have cleared these changes.
                    if (inputData.getBoolean("batch", false) && library(context).pendingSync() == 0) return@runJobAttempt Result.success()
                    saveSettings(context, JSONObject().put("syncAttempt", System.currentTimeMillis()))
                    val dropbox = DropboxStore(prefs.getString("dropboxKey"), refresh)
                    backfillDropbox(context, prefs, dropbox)
                    val store = ReportingStore(dropbox, progressReporter())
                    SyncEngine(context, store).sync()
                    val issue = library(context).missingSyncFile()?.let {
                        "Local data was kept. Restore the missing file $it in Dropbox, then sync again."
                    }
                    saveSettings(context, JSONObject().put("syncLast", System.currentTimeMillis())
                        .put("syncDownloaded", store.downloaded).put("syncUploaded", store.uploaded)
                        .put("syncError", issue.orEmpty()).put("syncAfter", 0))
                    changed()
                    scheduleSync(context)
                    return@runJobAttempt Result.success()
                }
                "extract", "enrich" -> return@runJobAttempt process()
            }
            problem(context, if (kind == "daily") "importX" else kind, "")
            Result.success()
        }) { e ->
            val key = if (kind == "daily") "importX" else kind
            if (e is RetryAfter) {
                val delay = e.seconds.coerceIn(30, 86400) * 1000
                val retry = if (kind == "sync") syncClock(context).retry(delay)
                    else JSONObject().put(key + "After", System.currentTimeMillis() + delay)
                saveSettings(context, retry.put(key + "Error", message(e)))
                changed()
                if (kind != "daily") enqueue(context, kind, delay)
            } else {
                problem(context, key, message(e))
                if (e is IOException && runAttemptCount < 4) return@runJobAttempt Result.retry()
            }
            Result.success()
        }
    }

    private fun message(e: Exception): String = when (e) {
        is IllegalStateException, is IllegalArgumentException -> e.message ?: "Check your settings"
        is RetryAfter -> "Rate limited. Retrying later."
        is IOException -> if (kind == "sync") syncFailure(e) else "Network or file unavailable. Check your connection and storage."
        else -> "Could not finish " + kind + ". Check settings and retry."
    }

    private fun process(): Result {
        val db = library(context)
        val (applied, retry) = (if (kind == "enrich") EnrichmentBatch(context) else null).use { enrichment ->
            val batch = db.pending(kind)
            if (batch.isEmpty()) return Result.success()
            drain(db, batch, enrichment)
        }
        if (applied) {
            changed()
            if (kind == "extract") enqueue(context, "enrich")
            scheduleSync(context)
        }
        if (db.pending(kind).isNotEmpty()) enqueue(context, kind)
        if (retry != Long.MAX_VALUE) {
            // Delayed work must not hold subsequent captures behind a failed URL.
            val wake = OneTimeWorkRequestBuilder<Jobs>().setInputData(workDataOf("kind" to "maintenance"))
                .setInitialDelay(retry, TimeUnit.MILLISECONDS).build()
            WorkManager.getInstance(context).enqueue(wake)
        }
        return Result.success()
    }

    private fun drain(db: Library, batch: List<JSONObject>, enrichment: EnrichmentBatch?): Pair<Boolean, Long> {
        var retry = Long.MAX_VALUE
        var applied = false
        for ((index, item) in batch.withIndex()) {
            if (isStopped || enrichment?.current == false) break
            db.processingJob(kind, item.getLong("_job"))
            try {
                transfersChanged()
                val patch = if (enrichment == null) withCaptureMedia {
                    extract(context, item).also { db.complete(kind, item, it) }
                } else {
                    val result = enrichment.process(item, index == batch.lastIndex, db::tags) { primary ->
                        val saved = db.checkpointGeneration(item, primary)
                        if (saved && primary.patch.length() > 0) {
                            applied = true
                            WebEvents.publish(library = true)
                        }
                        saved
                    } ?: continue
                    if (!enrichment.current) break
                    db.complete(kind, item, result)
                    result
                }
                if (patch.length() > 0) WebEvents.publish(library = true)
                applied = true
            } catch (e: Exception) {
                if (e is BrowserRequired && kind == "extract") {
                    db.defer(kind, item, BROWSER_CAPTURE, message(e), e.destination.toString())
                    continue
                }
                if (enrichment?.current == false) break
                val failure = if (e is GoFailure) e.reason else e
                val seconds = when (failure) {
                    is RetryAfter -> failure.seconds.coerceIn(30, 86400)
                    is IOException -> 900L
                    else -> 86400L
                }
                val delay = seconds * 1000
                val detail = if (e is GoFailure) "OpenCode Go: ${message(failure)}" else message(failure)
                db.defer(kind, item, System.currentTimeMillis() + delay, detail)
                retry = minOf(retry, delay)
                if (e is RetryAfter) {
                    saveSettings(context, JSONObject().put(kind + "After", System.currentTimeMillis() + delay))
                    break
                }
            } finally {
                db.processingJob(kind, null)
                transfersChanged()
            }
        }
        return applied to retry
    }
}
