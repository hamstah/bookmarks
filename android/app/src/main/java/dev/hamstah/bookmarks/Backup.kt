package dev.hamstah.bookmarks

import android.content.Context
import okio.buffer
import okio.source
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val MAX_ENTRIES = 100_000
private const val MAX_EXPANDED = 2L * 1024 * 1024 * 1024
private const val MAX_ARCHIVE = MAX_EXPANDED + 128L * 1024 * 1024
private const val INVALID_ZIP = "Invalid or damaged Bookmarks ZIP. Choose a complete v1 or v2 export."
private const val TOO_LARGE = "The backup exceeds the 2 GiB or 100,000-entry limit."
private const val TOMBSTONES = "v2/tombstones.jsonl"
private val directories = setOf("v1/", "v1/items/", "v1/media/", "v1/recovery/", "v2/", "v2/items/", "v2/recovery/")

private fun JSONObject.archiveVersion(): String {
    check(!getString("version").isPicturePointer()) {
        "This copy is missing pictures. Sync with the updated app before backing up."
    }
    return if (has("noteImages")) "v2" else "v1"
}

internal class Backup(private val files: PortableLibrary, private val cacheDir: File) {
    constructor(context: Context) : this(PortableLibrary(context), context.cacheDir)

    fun exportTo(output: OutputStream) {
        // A document provider can block for minutes. Release the WAL snapshot before
        // the first write to it, and discard private staging even if the transfer fails.
        output.use {
            val temp = File.createTempFile("bookmarks-", ".zip", cacheDir)
            try {
                writeSnapshot(temp.outputStream())
                temp.inputStream().use { input -> input.copyTo(output, 32768) }
            } finally {
                temp.delete()
            }
        }
    }

    private fun writeSnapshot(output: OutputStream) {
        ZipOutputStream(output.buffered()).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            var total = 0L
            var count = 0
            fun reserve(bytes: Long) {
                total += bytes
                check(total <= MAX_EXPANDED) { TOO_LARGE }
            }
            fun write(name: String, data: ByteArray, manifest: String? = null) {
                reserve(data.size.toLong())
                check(++count <= MAX_ENTRIES) { TOO_LARGE }
                val entry = ZipEntry(name)
                if (manifest != null) entry.comment = manifest
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
            write("v1/", ByteArray(0))
            val written = HashSet<String>()
            fun images(hashes: List<String>) {
                for (hash in hashes) if (written.add(hash)) {
                    val file = files.localImage(hash)
                    reserve(file.length())
                    check(++count <= MAX_ENTRIES) { TOO_LARGE }
                    zip.setLevel(Deflater.NO_COMPRESSION)
                    zip.putNextEntry(ZipEntry(imageKey(hash)))
                    file.inputStream().use { it.verifyImage(hash, zip, file.length()) }
                    zip.closeEntry()
                    zip.setLevel(Deflater.BEST_SPEED)
                }
            }
            fun writeRecord(record: JSONObject, recovery: ByteArray? = null) {
                val version = record.archiveVersion()
                val id = record.getString("id")
                // Old importers reject unknown entries. Keep the hash-checked manifest
                // in the entry comment, which they ignore along with unreferenced media.
                var manifest: String? = null
                val data = if (record.largeSnapshot()) encodeSyncRecord(record) { _, bytes ->
                    manifest = bytes.decodeToString()
                } else recovery ?: encodeRecord(record)
                val path = if (recovery == null) "items/$id" else "recovery/$id-${sha256(data)}"
                write("$version/$path.json", data, manifest = manifest)
                images(record.mediaHashes())
            }
            var manifestOpen = false
            files.db.backupSnapshot(live = { record ->
                writeRecord(record)
            }, deleted = { record ->
                if (!manifestOpen) {
                    check(++count <= MAX_ENTRIES) { TOO_LARGE }
                    zip.putNextEntry(ZipEntry(TOMBSTONES))
                    manifestOpen = true
                }
                val bytes = encodeRecord(record)
                reserve(bytes.size + 1L)
                zip.write(bytes)
                zip.write('\n'.code)
            })
            if (manifestOpen) zip.closeEntry()
            if (files.recoveryDir.isDirectory) {
                Files.newDirectoryStream(files.recoveryDir.toPath(), "*.json").use { entries ->
                    for (path in entries) {
                        val name = "v1/recovery/${path.fileName}"
                        val match = recoveryName.matchEntire(name) ?: error(INVALID_ZIP)
                        val bytes = Files.newInputStream(path).use { it.objectBytes() }
                        check(sha256(bytes) == match.groupValues[2]) { INVALID_ZIP }
                        val record = decodeRecord(bytes, match.groupValues[1])
                        writeRecord(record, bytes)
                    }
                }
            }
        }
    }

    fun importFrom(input: InputStream) {
        // SAF streams need not be seekable. Spool to private cache, not RAM, so we can inspect
        // the central directory and validate the entire backup before modifying any bookmarks.
        val temp = File.createTempFile("bookmarks-", ".zip", cacheDir)
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(32768)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= MAX_ARCHIVE) { TOO_LARGE }
                    out.write(buffer, 0, count)
                }
            }
            ZipFile(temp).use { archive ->
                val legacyDeletions = mutableSetOf<String>()
                val images = inspectArchive(archive, legacyDeletions)
                for (hash in images) {
                    files.hydrate(hash) { archive.getInputStream(archive.getEntry(imageKey(hash)) ?: error(INVALID_ZIP)) }
                }
                restore(archive, legacyDeletions)
            }
        } catch (_: ZipException) {
            error(INVALID_ZIP)
        } catch (_: EOFException) {
            error(INVALID_ZIP)
        } finally {
            temp.delete()
        }
    }

    private fun restore(archive: ZipFile, legacyDeletions: Set<String>) {
        // Immutable verified media can be reused even on failure. Roll back only recovery copies
        // added by this attempt; existing conflicts belong to the user.
        val created = mutableListOf<File>()
        fun recover(id: String, bytes: ByteArray) {
            files.recover(id, bytes)?.let(created::add)
        }
        try {
            files.db.restore { store ->
                val displaced = mutableMapOf<String, String>()
                fun apply(record: JSONObject) {
                    val id = record.getString("id")
                    val local = files.db.get(id)
                    if (record.getBoolean("deleted") && local?.getBoolean("deleted") == false) {
                        for (alias in local.strings("aliases")) {
                            if (archive.getEntry(itemKey(alias)) != null || archive.getEntry("v2/items/$alias.json") != null) {
                                displaced[alias] = id
                            }
                        }
                    }
                    // Older replicas could already have merged the same pair backwards.
                    // Only reciprocal alias claims distinguish that loser from a user deletion.
                    val owner = displaced[id]
                    val reversed = owner != null && local?.getBoolean("deleted") == true && owner in record.strings("aliases")
                    val decision = reconcile(null, if (reversed) null else local, record)
                    decision.recovery?.let { recover(id, encodeRecord(it)) }
                    if (decision.record !== local) store(decision.record, local)
                }
                // Remove stale owners before resolving aliases. An explicit survivor
                // and tombstone take precedence over the tie-break for two live URLs.
                archive.getEntry(TOMBSTONES)?.let { archive.tombstones(it, ::apply) }
                for (name in legacyDeletions) apply(decodeRecord(archive.bytes(archive.getEntry(name))))
                for (entry in archive.entries()) {
                    val name = entry.name
                    if (name == TOMBSTONES || name in legacyDeletions) continue
                    val key = itemName.matchEntire(name) ?: pictureItemName.matchEntire(name)
                    if (key != null) {
                        apply(entry.record(archive.bytes(entry), key.groupValues[1]))
                    } else {
                        val recovery = recoveryName.matchEntire(name) ?: continue
                        val id = recovery.groupValues[1]
                        val data = archive.bytes(entry)
                        recover(id, if (entry.comment == null) data else encodeRecord(entry.record(data, id)))
                    }
                }
            }
        } catch (failure: Throwable) {
            for (file in created) file.delete()
            throw failure
        }
    }
}

private fun ZipEntry.record(bytes: ByteArray, id: String): JSONObject {
    if (comment == null) return decodeRecord(bytes, id)
    return decodeSyncRecord(bytes, id) { comment.toByteArray() }
}

/** No entry name is ever resolved against the filesystem, even after validation. */
internal fun inspectArchive(archive: ZipFile): Set<String> = inspectArchive(archive, null)

private fun inspectArchive(archive: ZipFile, legacyDeletions: MutableSet<String>?): Set<String> {
    check(archive.size() > 0) { INVALID_ZIP }
    check(archive.size() <= MAX_ENTRIES) { TOO_LARGE }
    val names = HashSet<String>()
    val required = HashSet<String>()
    var expanded = 0L
    for (entry in archive.entries()) {
        val name = entry.name
        check(names.add(name)) { INVALID_ZIP }
        if (name in directories && entry.size == 0L) continue
        check(entry.size > 0) { INVALID_ZIP }
        check(entry.size <= MAX_EXPANDED - expanded) { TOO_LARGE }
        expanded += entry.size
        if (name == TOMBSTONES) continue
        val media = imageName.matchEntire(name)
        if (media != null) {
            check(entry.size <= IMAGE_LIMIT) { INVALID_ZIP }
            CheckedInputStream(archive.getInputStream(entry), CRC32()).use {
                it.verifyImage(media.groupValues[1], expectedBytes = entry.size)
                check(it.checksum.value == entry.crc) { INVALID_ZIP }
            }
            continue
        }
        check(entry.size <= OBJECT_LIMIT) { INVALID_ZIP }
        val record = itemName.matchEntire(name) ?: pictureItemName.matchEntire(name)
            ?: recoveryName.matchEntire(name) ?: error(INVALID_ZIP)
        val bytes = archive.bytes(entry)
        val id = record.groupValues[1]
        if (record.groupValues.size == 3) check(sha256(bytes) == record.groupValues[2]) { INVALID_ZIP }
        else check(itemKey(id) !in names || "v2/items/$id.json" !in names) { INVALID_ZIP }
        val item = entry.record(bytes, id)
        if (record.groupValues.size == 2 && item.getBoolean("deleted")) legacyDeletions?.add(name)
        // Pre-versioning exports can include inline pictures under v1, but not the reverse.
        check(item.archiveVersion() == "v2" || name.startsWith("v1/")) { INVALID_ZIP }
        required.addAll(item.mediaHashes())
    }
    archive.getEntry(TOMBSTONES)?.let { manifest ->
        archive.tombstones(manifest) { record ->
            val id = record.getString("id")
            check(itemKey(id) !in names && "v2/items/$id.json" !in names) { INVALID_ZIP }
        }
    }
    check(required.all { imageKey(it) in names }) { "The backup is missing one or more referenced images." }
    return required
}

// The manifest can exceed the per-object limit. Bound each line independently (even 128
// JSON-escaped version characters fit), and never trust the declared size without checking it.
private fun ZipFile.tombstones(entry: ZipEntry, consume: (JSONObject) -> Unit) {
    val crc = CRC32()
    CheckedInputStream(getInputStream(entry), crc).source().buffer().use { input ->
        var remaining = entry.size
        var previous = ""
        while (remaining > 0) {
            val size = input.indexOf('\n'.code.toByte(), 0L, minOf(remaining, 1024L))
            check(size > 0) { INVALID_ZIP }
            val record = decodeRecord(input.readByteArray(size))
            input.skip(1)
            remaining -= size + 1
            val id = record.getString("id")
            check(record.getBoolean("deleted") && id > previous) { INVALID_ZIP }
            previous = id
            consume(record)
        }
        check(input.exhausted() && crc.value == entry.crc) { INVALID_ZIP }
    }
}

private fun ZipFile.bytes(entry: ZipEntry): ByteArray = CheckedInputStream(getInputStream(entry), CRC32()).use {
    val bytes = it.objectBytes()
    check(bytes.size.toLong() == entry.size && it.checksum.value == entry.crc) { INVALID_ZIP }
    bytes
}
