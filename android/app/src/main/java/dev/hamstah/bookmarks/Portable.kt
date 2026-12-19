package dev.hamstah.bookmarks

import android.content.Context
import java.io.File
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal const val OBJECT_LIMIT = 1024 * 1024
private const val HASH = "[0-9a-f]{64}"
private val digest = Regex(HASH)
internal const val SNAPSHOT_IMAGE_LIMIT = 24
internal const val LEGACY_IMAGE_LIMIT = 4
internal const val NOTE_IMAGE_LIMIT = 12
// Concurrent additions can legitimately produce more than one editor's limit.
internal const val MAX_MERGED_IMAGES = 128

internal fun JSONArray.noteImageIds(): List<String> {
    require(length() <= MAX_MERGED_IMAGES) { "Too many pictures." }
    return List(length()) { i ->
        val hash = opt(i)
        require(hash is String && digest.matches(hash)) { "Invalid note picture." }
        hash
    }.distinct()
}

internal fun JSONObject.mediaHashes(): List<String> {
    val images = strings("images")
    if (!has("noteImages")) return images
    return (images + strings("noteImages")).distinct()
}

internal val itemName = Regex("v1/items/($HASH)\\.json")
internal val imageName = Regex("v1/media/($HASH)")
internal val recoveryName = Regex("v[12]/recovery/($HASH)-($HASH)\\.json")
internal val pictureItemName = Regex("v2/items/($HASH)\\.json")
internal fun itemKey(id: String) = "v1/items/$id.json"
internal fun imageKey(hash: String) = "v1/media/$hash"

internal fun InputStream.objectBytes(): ByteArray {
    val source = source().buffer()
    check(!source.request(OBJECT_LIMIT + 1L)) { "A bookmark is larger than 1 MiB." }
    return source.readByteArray()
}

private val tombstoneKeys = setOf("id", "version", "deleted", "savedAt")
private val lengths = mapOf(
    "url" to 8192, "title" to 1024, "author" to 512, "summary" to 4096,
    "notes" to 65536, "text" to 65536
)
private val optionalLengths = mapOf(
    "sharedText" to 65536, "altText" to 8192, "canonicalUrl" to 8192, "resolvedUrl" to 8192,
    "contentHash" to 64, "extractor" to 128, "summaryOrigin" to 32, "pinboard" to 65536
)
private val liveKeys = tombstoneKeys + lengths.keys + optionalLengths.keys + setOf(
    "tags", "dismissed", "suggestions", "images", "manualSummary", "manualTitle", "links", "aliases",
    "note", "unread", "shared", "noteImages"
)
private const val INVALID = "Invalid portable bookmark. Check the file format and bookmark ID."

private fun validUrl(value: String): Boolean {
    val url = value.toHttpUrlOrNull() ?: return false
    return url.username.isEmpty() && url.password.isEmpty()
}

/** Validate both directions. No settings, job state, local paths or adapter metadata on the wire. */
private fun validate(item: JSONObject, id: String) {
    check(id.matches(digest) && item.opt("id") == id) { INVALID }
    val version = item.opt("version") as? String
    val savedAt = item.opt("savedAt")
    check(!version.isNullOrBlank() && version.length <= 128 && item.opt("deleted") is Boolean &&
        (savedAt is Long || savedAt is Int) && item.getLong("savedAt") >= 0) { INVALID }
    val deleted = item.getBoolean("deleted")
    val allowed = if (deleted) tombstoneKeys else liveKeys
    check(item.keys().asSequence().all { it in allowed }) { INVALID }
    if (deleted) return
    fun text(field: String, limit: Int) {
        val value = item.opt(field)
        check(value is String && value.length <= limit) { INVALID }
    }
    for ((field, limit) in lengths) text(field, limit)
    for ((field, limit) in optionalLengths) if (item.has(field)) text(field, limit)
    check(item.opt("manualSummary") is Boolean && (!item.has("manualTitle") || item.opt("manualTitle") is Boolean)) { INVALID }
    val url = item.getString("url")
    check(validUrl(url) && bookmarkId(url) == id) { INVALID }
    for (field in listOf("note", "unread", "shared")) check(!item.has(field) || item.opt(field) is Boolean) { INVALID }
    if (item.optBoolean("note")) {
        check(url.startsWith("https://notes.invalid/") && !item.has("resolvedUrl") && !item.has("aliases")) { INVALID }
    }
    for (field in listOf("canonicalUrl", "resolvedUrl")) {
        val value = item.optString(field)
        check(value.isEmpty() || validUrl(value)) { INVALID }
    }
    val contentHash = item.optString("contentHash")
    check(contentHash.isEmpty() || sha256(item.getString("text").toByteArray()) == contentHash) { INVALID }
    fun array(field: String, limit: Int, valid: (String) -> Boolean) {
        val values = item.optJSONArray(field) ?: error(INVALID)
        check(values.length() <= limit) { INVALID }
        for (i in 0 until values.length()) {
            val value = values.opt(i)
            check(value is String && valid(value)) { INVALID }
        }
    }
    val labels = HashSet<String>()
    for (field in listOf("tags", "dismissed", "suggestions")) array(field, 256) {
        it.isNotBlank() && it.length <= 255 && it.none(Char::isISOControl) && labels.add(searchKey(it))
    }
    array("images", SNAPSHOT_IMAGE_LIMIT, digest::matches)
    if (item.has("noteImages")) {
        val seen = HashSet<String>()
        array("noteImages", MAX_MERGED_IMAGES) { digest.matches(it) && seen.add(it) }
    }
    if (item.has("aliases")) array("aliases", 128, digest::matches)
    if (item.has("links")) array("links", 16) { it.length <= 8192 && validUrl(it) }
}

internal fun encodeRecord(item: JSONObject): ByteArray {
    validate(item, item.optString("id"))
    val bytes = item.toString().toByteArray()
    check(bytes.size <= OBJECT_LIMIT) { "A bookmark is larger than 1 MiB." }
    return bytes
}

internal fun decodeRecord(bytes: ByteArray, id: String? = null): JSONObject = decodeObject(bytes).also {
    validate(it, id ?: it.optString("id"))
}

private fun decodeObject(bytes: ByteArray): JSONObject {
    check(bytes.size <= OBJECT_LIMIT) { INVALID }
    try {
        val json = JSONTokener(bytes.decodeToString(throwOnInvalidSequence = true))
        val record = json.nextValue() as? JSONObject ?: error(INVALID)
        check(json.nextClean() == '\u0000') { INVALID }
        return record
    } catch (_: JSONException) {
        error(INVALID)
    } catch (_: CharacterCodingException) {
        error(INVALID)
    }
}

// A v1 reader treats the version as opaque. The pointer and all other fields are replaced
// together by one conditional write, after the immutable manifest and media are durable.
internal const val PICTURE_POINTER = "pictures-v2:"
internal const val SNAPSHOT_POINTER = "snapshot-v3:"
internal fun String.isPicturePointer() = startsWith(PICTURE_POINTER) || startsWith(SNAPSHOT_POINTER)
internal fun JSONObject.largeSnapshot() = (optJSONArray("images")?.length() ?: 0) > LEGACY_IMAGE_LIMIT
internal fun pictureManifestKey(hash: String) = "v2/attachments/$hash.json"
internal val pictureManifestName = Regex("v2/attachments/$HASH\\.json")

internal fun JSONObject.pictureManifest(): ByteArray {
    val field = if (largeSnapshot()) "images" else "noteImages"
    return JSONObject().put("id", getString("id")).put("version", getString("version"))
        .put(field, getJSONArray(field)).toString().toByteArray()
}

internal fun encodeSyncRecord(item: JSONObject, publish: (String, ByteArray) -> Unit): ByteArray {
    check(!item.optString("version").isPicturePointer()) { INVALID }
    val snapshot = item.largeSnapshot()
    if (!snapshot && !item.has("noteImages")) return encodeRecord(item)
    validate(item, item.optString("id"))
    val manifest = item.pictureManifest()
    val hash = sha256(manifest)
    val projection = JSONObject()
    for (field in item.keys()) if (snapshot || field != "noteImages") projection.put(field, item.get(field))
    if (snapshot) {
        // A v2 reader accepts inline note pictures but only four snapshot images.
        val images = item.getJSONArray("images")
        projection.put("images", JSONArray(List(LEGACY_IMAGE_LIMIT) { images.getString(it) }))
        projection.put("version", SNAPSHOT_POINTER + hash)
    } else projection.put("version", PICTURE_POINTER + hash)
    val bytes = encodeRecord(projection)
    publish(pictureManifestKey(hash), manifest)
    return bytes
}

internal inline fun decodeSyncRecord(bytes: ByteArray, id: String, read: (String) -> ByteArray): JSONObject {
    val item = decodeRecord(bytes, id)
    val version = item.getString("version")
    if (!version.isPicturePointer()) return item // Also accepts pre-versioning inline pictures.
    val snapshot = version.startsWith(SNAPSHOT_POINTER)
    val hash = version.substringAfter(':')
    check((snapshot || !item.has("noteImages")) && digest.matches(hash)) { INVALID }
    val data = read(pictureManifestKey(hash))
    check(sha256(data) == hash) { "A picture manifest failed its integrity check." }
    val manifest = decodeObject(data)
    val field = if (snapshot) "images" else "noteImages"
    val pictures = manifest.optJSONArray(field)
    check(manifest.length() == 3 && manifest.opt("id") == id && manifest.opt("version") is String &&
        !manifest.getString("version").isPicturePointer() && pictures != null) { INVALID }
    if (snapshot) {
        val preview = item.optJSONArray("images")
        check(preview?.length() == LEGACY_IMAGE_LIMIT && pictures.length() > LEGACY_IMAGE_LIMIT &&
            (0 until LEGACY_IMAGE_LIMIT).all { preview.opt(it) == pictures.opt(it) }) { INVALID }
    }
    item.put("version", manifest.getString("version")).put(field, pictures)
    validate(item, id)
    return item
}

internal fun InputStream.verifyImage(hash: String, output: java.io.OutputStream? = null, expectedBytes: Long? = null) {
    check(imageDigest(output, expectedBytes) == hash) { "An image failed its integrity check." }
}

/** Common durable-apply path for sync and restore. The caller serializes syncs/backups, not edits. */
internal class PortableLibrary(val db: Library, val recoveryDir: File, private val media: File,
                               private val cache: DisplayImages = displays) {
    constructor(context: Context) : this(library(context), File(context.noBackupFilesDir, "recovery"), mediaDir(context))

    fun localImage(hash: String): File {
        val file = File(media, hash)
        check(file.isFile) { "A saved image is missing. Restore it from a backup or sync before trying again." }
        check(file.length() in 1..IMAGE_LIMIT) { "Invalid image size." }
        return file
    }

    fun hydrate(hash: String, download: () -> InputStream) {
        val existing = File(media, hash)
        if (existing.isFile && existing.length() in 1..IMAGE_LIMIT && existing.imageDigest() == hash) return
        val temp = File.createTempFile("restore-", ".tmp", media)
        try {
            temp.outputStream().use { out ->
                download().use { it.verifyImage(hash, out) }
                out.fd.sync()
            }
            installImage(media, temp, hash, cache)
        } finally {
            temp.delete()
        }
    }

    fun recover(id: String, bytes: ByteArray): File? {
        val target = File(recoveryDir, "$id-${sha256(bytes)}.json")
        if (target.exists()) return null
        Files.createDirectories(recoveryDir.toPath())
        val temp = File.createTempFile("recovery-", ".tmp", recoveryDir)
        try {
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return target
        } finally {
            temp.delete()
        }
    }

    fun apply(incoming: JSONObject, revision: String) {
        val id = incoming.getString("id")
        val base = db.base(id)
        val acknowledged = JSONObject(incoming.toString()).put("_rev", revision)
        while (true) {
            val local = db.get(id)
            val decision = reconcile(base, local, incoming)
            decision.recovery?.let { recover(id, encodeRecord(it)) }
            if (decision.record === local) {
                // A concurrent edit still differs from this acknowledged version and stays dirty.
                db.acknowledge(acknowledged)
                return
            }
            if (db.applyRemote(decision.record, local?.getString("version"), acknowledged)) return
            // The user edited this record while we were merging. Rebase against their latest edit.
        }
    }
}
