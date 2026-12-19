package dev.hamstah.bookmarks

import android.content.Context
import okhttp3.HttpUrl
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal const val MEDIA_LIMIT = 1024L * 1024 * 1024
internal const val IMAGE_LIMIT = 260L * 1024 * 1024
private const val RESERVE = 8L * 1024 * 1024

// Capture publishes files before its bookmark transaction. A sweep must not
// mistake those files for detached images, even if a capture takes a long time.
private object MediaBudget {
    var captures = 0
    private var directory: File? = null
    private var used = 0L

    @Synchronized
    fun fits(dir: File, bytes: Long): Boolean {
        if (directory != dir) {
            val files = dir.listFiles() ?: throw IOException("Could not inspect media storage.")
            val stale = System.currentTimeMillis() - 86_400_000
            used = 0L
            for (file in files) {
                if (file.name.length == 64) used += file.length()
                else if (file.name.endsWith(".tmp") && file.lastModified() < stale) file.delete()
            }
            directory = dir
        }
        // The temporary files are already on this volume; publication only renames them.
        return used + bytes <= MEDIA_LIMIT && dir.usableSpace > RESERVE
    }

    @Synchronized
    fun reclaim(dir: File, retained: () -> Set<String>): Long {
        if (captures != 0) return 0L
        val files = dir.listFiles() ?: return 0L
        val keep = retained()
        var released = 0L
        for (file in files) {
            if (file.name.length != 64 || file.name in keep || !file.isFile || !mediaHash.matches(file.name)) continue
            val bytes = file.length()
            if (file.delete()) {
                released += bytes
                if (!File(dir, "drafts/${file.name}").exists()) displayFile(dir, file.name).delete()
            }
        }
        if (directory == dir) used -= released
        return released
    }

    @Synchronized
    fun publish(dir: File, temp: File, hash: String) {
        val target = File(dir, hash)
        val delta = temp.length() - target.length()
        check(fits(dir, delta) || delta <= 0) { "Media storage is full." }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        used += delta
    }
}

internal fun <T> withCaptureMedia(block: () -> T): T {
    synchronized(MediaBudget) { MediaBudget.captures++ }
    return try { block() } finally { synchronized(MediaBudget) { MediaBudget.captures-- } }
}

internal fun reclaimImages(dir: File, retained: () -> Set<String>): Long = MediaBudget.reclaim(dir, retained)

internal fun reclaimIfNeeded(context: Context) {
    if (!MediaBudget.fits(mediaDir(context), IMAGE_LIMIT)) {
        library(context).reclaimMedia(File(context.noBackupFilesDir, "recovery"))
    }
}

internal fun InputStream.imageDigest(output: OutputStream? = null, expectedBytes: Long? = null): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        total += n
        require(total <= IMAGE_LIMIT) { "Choose a picture no larger than 260 MiB." }
        check(expectedBytes == null || total <= expectedBytes) { "Invalid image size." }
        output?.write(buffer, 0, n)
        digest.update(buffer, 0, n)
    }
    require(total != 0L) { "Empty picture." }
    check(expectedBytes == null || total == expectedBytes) { "Incomplete image." }
    return digest.digest().toHexString()
}

internal fun File.imageDigest() = inputStream().use { it.imageDigest() }

private data class Original(val hash: String, val info: ImageInfo)

private fun File.receiveImage(input: InputStream): Original {
    val hash = outputStream().use { out -> input.imageDigest(out).also { out.fd.sync() } }
    return Original(hash, inspectImage())
}

internal fun installImage(directory: File, temp: File, hash: String, cache: DisplayImages) {
    check(mediaHash.matches(hash)) { "Invalid image ID." }
    val info = temp.inspectImage()
    MediaBudget.publish(directory, temp, hash)
    cache.prepare(directory, File(directory, hash), info)
}

internal fun stageNoteImage(context: Context, input: InputStream): File {
    reclaimIfNeeded(context)
    return stageNoteImage(mediaDir(context), input)
}

internal fun stageNoteImage(dir: File, input: InputStream, cache: DisplayImages = displays): File {
    val temp = File.createTempFile("note-", ".tmp", dir)
    try {
        val (hash, info) = temp.receiveImage(input)
        val file = synchronized(MediaBudget) {
            val drafts = File(dir, "drafts").apply { mkdirs() }
            val staged = File(drafts, hash)
            val now = System.currentTimeMillis()
            var used = 0L
            for (file in checkNotNull(drafts.listFiles()) { "Can't open picture storage." }) {
                if (now - file.lastModified() > 86_400_000 && file.delete()) {
                    if (!File(dir, file.name).exists()) displayFile(dir, file.name).delete()
                    continue
                }
                used += file.length()
            }
            check(used - staged.length() + temp.length() <= MEDIA_LIMIT) {
                "Too many unsaved pictures. Save the current note first."
            }
            Files.move(temp.toPath(), staged.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            staged
        }
        cache.prepare(dir, file, info)
        return file
    } finally { temp.delete() }
}

internal fun prepareNoteImages(dir: File, hashes: List<String>) = synchronized(MediaBudget) {
    val staged = hashes.mapNotNull { hash ->
        if (File(dir, hash).isFile) return@mapNotNull null
        File(dir, "drafts/$hash").also {
            check(it.isFile) { "A picture is no longer available. Attach it again." }
        }
    }
    if (staged.isNotEmpty()) {
        check(MediaBudget.fits(dir, staged.sumOf { it.length() })) { "Media storage is full." }
        for (file in staged) MediaBudget.publish(dir, file, file.name)
    }
}

internal fun notePreview(dir: File, hash: String): File =
    File(dir, hash).takeIf { it.isFile } ?: File(dir, "drafts/$hash")

// Only the paired client which began this capture can supply these hashes. The
// server serializes begin, image and rendered; no unfinished upload is public.
internal class CaptureUploads(private val dir: File, val page: String, private val bearer: String,
                              private val cache: DisplayImages = displays) {
    val id = sha256(UUID.randomUUID().toString().toByteArray())
    private val staged = linkedMapOf<String, Pair<File, ImageInfo>>()
    private var size = 0L
    private var stagedBytes = 0L
    private var last = System.nanoTime()

    fun accepts(token: String, key: String?) = key == id && bearer == token && System.nanoTime() - last < 900_000_000_000L

    fun add(input: InputStream): String {
        check(staged.size < SNAPSHOT_IMAGE_LIMIT) { "Too many pictures." }
        val file = File.createTempFile("browser-", ".tmp", dir)
        try {
            val (hash, info) = file.receiveImage(input)
            last = System.nanoTime()
            if (hash in staged) return hash
            val added = (file.length() - File(dir, hash).length()).coerceAtLeast(0L)
            check(stagedBytes + file.length() <= MEDIA_LIMIT && MediaBudget.fits(dir, size + added)) { "Media storage is full." }
            stagedBytes += file.length()
            size += added
            staged[hash] = file to info
            return hash
        } finally { if (staged.values.none { it.first == file }) file.delete() }
    }

    fun has(hash: String) = hash in staged

    fun publish(hashes: Collection<String>) {
        for (hash in hashes.distinct()) {
            val (file, info) = staged.getValue(hash)
            MediaBudget.publish(dir, file, hash)
            cache.prepare(dir, File(dir, hash), info)
        }
    }

    fun discard() {
        for ((file, _) in staged.values) file.delete()
        staged.clear()
    }
}

internal fun saveOriginal(dir: File, input: InputStream, cache: DisplayImages = displays): String {
    val temp = File.createTempFile("capture-", ".tmp", dir)
    try {
        val (hash, info) = temp.receiveImage(input)
        MediaBudget.publish(dir, temp, hash)
        cache.prepare(dir, File(dir, hash), info)
        return hash
    } finally { temp.delete() }
}

internal fun SnapshotFetch.image(dir: File, url: HttpUrl): String? = get(url, { null }, 300_000L) { response ->
    val body = response.body ?: return@get null
    if (body.contentLength() > IMAGE_LIMIT) return@get null
    saveOriginal(dir, body.byteStream())
}

internal fun captureImages(urls: List<HttpUrl>, load: (HttpUrl) -> String?): List<String> {
    val hashes = linkedSetOf<String>()
    for (url in urls) {
        try {
            load(url)?.let(hashes::add)
        } catch (_: IOException) {
            // One broken image must not discard the article or trigger a page retry.
        } catch (_: IllegalArgumentException) {
            // Invalid or oversized image.
        } catch (_: IllegalStateException) {
            // Blocked address or exhausted media budget.
        }
    }
    return hashes.toList()
}
