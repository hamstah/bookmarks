package dev.hamstah.bookmarks

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val MODEL_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/ee5aff3ceb300961612fa38b314dd4ff8dfabea0/gemma-4-E2B-it.litertlm"
internal const val MODEL_BYTES = 2_481_831_936L
private const val MODEL_SHA256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
private const val BUFFER_SIZE = 256 * 1024
private val downloadLock = Any()
private fun partial(context: Context) = File(context.filesDir, "gemma-e2b.part")

private const val INVALID_MODEL = "Choose a complete, compatible .litertlm model."

private val installLock = Any()
private val imports = mutableSetOf<File>()
private val managedModel = Regex("""(?:model|model-\d+|import\d+)\.litertlm""")

// Register the staging path before releasing the install lock. Don't hold it
// over a potentially slow stream from a document provider.
internal fun withModelImport(dir: File, use: (File) -> Unit) {
    val temp = synchronized(installLock) {
        File.createTempFile("import", ".litertlm", dir).also { imports.add(it) }
    }
    try {
        use(temp)
    } finally {
        synchronized(installLock) {
            imports.remove(temp)
            temp.delete()
        }
    }
}

internal fun reclaimModels(context: Context) = reclaimModels(context.filesDir) { settings(context).optString("modelPath") }

// A crash on either side of preference publication can leave a complete
// model behind. Resolve the selection under the same lock as rename + commit.
// The resumable gemma-e2b.part file belongs exclusively to the downloader.
internal fun reclaimModels(dir: File, selected: () -> String) = synchronized(installLock) {
    val keep = selected()
    for (file in dir.listFiles().orEmpty()) {
        if (file.absolutePath != keep && file !in imports && managedModel.matches(file.name) && file.isFile) file.delete()
    }
}

internal fun copyPickedModel(input: InputStream, file: File) {
    // LiteRT-LM v1: 32-byte prefix, little-endian header end, metadata in the first 16 KiB block.
    val prefix = ByteArray(32)
    try {
        DataInputStream(input).readFully(prefix)
    } catch (_: EOFException) {
        throw IllegalArgumentException(INVALID_MODEL)
    }
    val header = ByteBuffer.wrap(prefix).order(ByteOrder.LITTLE_ENDIAN)
    val end = header.getLong(24)
    require(String(prefix, 0, 8, Charsets.US_ASCII) == "LITERTLM" &&
        header.getInt(8) == 1 && end in 33L..16384L) { INVALID_MODEL }
    file.outputStream().use { output ->
        output.write(prefix)
        input.copyTo(output, BUFFER_SIZE)
    }
    require(file.length() > end) { INVALID_MODEL }
}

// Publish a unique path only after validation. A failed preference commit leaves
// the previous file intact, even if a new model has the same size and timestamp.
internal fun promoteModel(source: File, previous: File?, publish: (File) -> Unit) {
    val dest = File.createTempFile("model-", ".litertlm", source.parentFile)
    var installed = false
    try {
        check(source.renameTo(dest)) { "Couldn't store the selected model" }
        publish(dest)
        installed = true
    } finally {
        if (!installed) dest.delete()
    }
    previous?.delete()
}

internal fun installModel(context: Context, source: File) = synchronized(installLock) {
    val downloaded = source == partial(context)
    if (!downloaded) {
        // Unlike the pinned download, a picked container may target an incompatible
        // engine, tokenizer or response format. Exercise the real path with synthetic text.
        val sample = ModelInput("Bicycle repair", "A mechanic fixed a flat bicycle tire by replacing the tube.", promptPolicy)
        Gemma().use { parseGeneration(it.generate(context, source, sample)) }
    }
    val previous = settings(context).optString("modelPath").takeIf { it.isNotEmpty() }?.let(::File)
    promoteModel(source, previous) { dest ->
        saveSettings(context, JSONObject().put("modelPath", dest.absolutePath).put("gemmaError", "")
            .put("localName", if (downloaded) "Gemma" else "Local model"))
    }
    if (settings(context).optString("ai") == "local") library(context).requeue("enrich")
}

/** A changed or ignored Range must never append a second copy of the file. */
internal fun receiveModel(response: Response, file: File, total: Long, progress: (Long) -> Unit) {
    val offset = when (response.code) {
        200 -> 0L
        206 -> file.length().also { start ->
            check(response.header("Content-Range") == "bytes $start-${total - 1}/$total") { "Invalid model download range." }
        }
        408, 429, in 500..599 -> throw IOException("Temporarily unavailable")
        else -> error("Gemma download failed (HTTP ${response.code}). Try again or import the file.")
    }
    val body = checkNotNull(response.body)
    check(body.contentLength() == -1L || body.contentLength() == total - offset) { "Unexpected Gemma file size." }
    val buffer = ByteArray(BUFFER_SIZE)
    var done = offset
    val input = body.byteStream()
    progress(done)
    FileOutputStream(file, offset > 0).use { output ->
        while (done < total) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), total - done).toInt())
            if (count < 0) throw IOException("Interrupted transfer")
            output.write(buffer, 0, count)
            done += count
            progress(done)
        }
        check(input.read() == -1) { "Oversized Gemma download." }
    }
}

internal fun verifyModel(file: File, total: Long, expected: String, checkActive: () -> Unit) {
    check(file.length() == total) { "Incomplete model download." }
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(BUFFER_SIZE)
    file.inputStream().use { input ->
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    check(digest.digest().toHexString() == expected) { "Gemma verification failed. Download again." }
}

class GemmaDownload(private val context: Context, params: WorkerParameters) : Worker(context, params) {
    companion object {
        fun start(context: Context) {
            val request = OneTimeWorkRequestBuilder<GemmaDownload>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()).build()
            problem(context, "gemma", "")
            WorkManager.getInstance(context).enqueueUniqueWork("gemma", ExistingWorkPolicy.KEEP, request).result.get()
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork("gemma").result.get()
            synchronized(downloadLock) { partial(context).delete() }
            problem(context, "gemma", "")
        }
    }

    @Volatile private var call: Call? = null

    override fun onStopped() { call?.cancel() }

    private fun checkActive() {
        if (isStopped) throw InterruptedIOException()
    }

    override fun doWork(): Result = synchronized(downloadLock) {
        val file = partial(context)
        val progress = progressReporter()
        try {
            checkActive()
            reclaimModels(context)
            val offset = file.length()
            check(context.filesDir.usableSpace >= MODEL_BYTES - offset + 128L * 1024 * 1024) {
                "Not enough space. Free up 2.7 GB and try again."
            }
            if (offset < MODEL_BYTES) {
                val request = Request.Builder().url(MODEL_URL).header("Accept-Encoding", "identity")
                if (offset > 0) request.header("Range", "bytes=$offset-")
                val client = OkHttpClient.Builder().followSslRedirects(false).readTimeout(45, TimeUnit.SECONDS).build()
                val transfer = client.newCall(request.build())
                call = transfer
                checkActive()
                transfer.execute().use { response ->
                    var lastMB = -1L
                    receiveModel(response, file, MODEL_BYTES) { bytes ->
                        checkActive()
                        val mb = bytes / 1_000_000
                        if (mb != lastMB) {
                            lastMB = mb
                            progress.update("Gemma", " · ${bytes * 100 / MODEL_BYTES}% · $mb MB")
                        }
                    }
                }
            }
            progress.update("Verifying Gemma…")
            verifyModel(file, MODEL_BYTES, MODEL_SHA256, ::checkActive)
            checkActive()
            installModel(context, file)
            if (settings(context).optString("ai") == "local") enqueue(context, "enrich")
            changed()
            Result.success()
        } catch (e: IOException) {
            // WorkManager may stop work at any point, including when Wi-Fi drops.
            if (isStopped || runAttemptCount < 4) return Result.retry()
            problem(context, "gemma", "Gemma download interrupted. Check Wi-Fi and storage, then retry to resume.")
            Result.failure()
        } catch (e: IllegalStateException) {
            file.delete()
            problem(context, "gemma", e.message ?: "Unable to install Gemma.")
            Result.failure()
        }
    }
}
