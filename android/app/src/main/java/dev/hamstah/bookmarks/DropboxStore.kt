package dev.hamstah.bookmarks

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONException
import org.json.JSONObject

// Only surface our own provider messages. Raw I/O exceptions can contain paths and URLs.
private class DropboxFailure(message: String) : IOException(message)

internal fun syncFailure(error: IOException): String = when (error) {
    is DropboxFailure -> error.message!!
    is SyncStore.Conflict -> "Dropbox changed during upload. Retry to merge the latest changes."
    is SyncStore.CursorReset -> "Dropbox interrupted the folder scan. Retry sync."
    is java.net.UnknownHostException -> "Couldn’t resolve Dropbox. Check your internet connection or DNS."
    is java.net.SocketException -> "Lost the connection to Dropbox. Check your internet connection."
    is java.io.InterruptedIOException -> "Dropbox timed out. Retry sync."
    is javax.net.ssl.SSLException -> "Couldn’t establish a secure connection to Dropbox."
    is java.io.FileNotFoundException -> "Couldn’t open a local sync file. Check device storage."
    else -> "Dropbox transfer interrupted. Check your connection and device storage."
}

/** App Folder access via the public-client refresh grant. No client secret or browser cookies. */
class DropboxStore internal constructor(private val appKey: String, private val refresh: String,
                                        private val http: OkHttpClient = client) : SyncStore {
    private var access: String? = null
    private var accountInfo = false

    private fun refreshAccess(): String {
        val form = FormBody.Builder()
            .add("client_id", appKey)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refresh)
            .build()
        val request = Request.Builder().url("https://api.dropboxapi.com/oauth2/token").post(form).build()
        return http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) response.fail()
            parse {
                val grant = response.json()
                accountInfo = "account_info.read" in grant.optString("scope").split(' ')
                grant.getString("access_token")
            }.also { access = it }
        }
    }

    /** At most one replay, and only on an explicit authentication failure. */
    private fun execute(request: Request.Builder): Response {
        fun send(token: String) = http.newCall(request.header("Authorization", "Bearer $token").build()).execute()
        val result = send(access ?: refreshAccess())
        if (result.code != 401) return result
        result.close()
        return send(refreshAccess())
    }

    // Older grants requested only file scopes. The immutable ID of this user's
    // private App Folder items directory also identifies the sync destination.
    internal fun legacyIdentity(folder: Boolean? = null): String? {
        if (access == null) refreshAccess()
        val byFolder = folder ?: !accountInfo
        val endpoint = if (byFolder) "files/get_metadata" else "users/get_current_account"
        val body = if (byFolder) JSONObject().put("path", "/v1/items").toString() else "null"
        val request = Request.Builder().url("https://api.dropboxapi.com/2/$endpoint")
            .post(body.toRequestBody(jsonType))
        return execute(request).use { response ->
            if (byFolder && response.code == 409 && response.reason().startsWith("path/not_found")) return null
            if (!response.isSuccessful) response.fail()
            parse { response.json().getString(if (byFolder) "id" else "account_id") }
        }
    }

    override fun changes(cursor: String?): SyncStore.Page {
        val endpoint = if (cursor == null) "list_folder" else "list_folder/continue"
        val args = if (cursor == null) {
            JSONObject().put("path", "").put("recursive", true).put("include_deleted", true).put("limit", 64)
        } else JSONObject().put("cursor", cursor)
        val request = Request.Builder().url("https://api.dropboxapi.com/2/files/$endpoint")
            .post(args.toString().toRequestBody(jsonType))
        return execute(request).use { response ->
            if (response.code == 409 && response.reason().startsWith("reset")) throw SyncStore.CursorReset()
            if (!response.isSuccessful) response.fail()
            parse {
                val result = response.json()
                val entries = result.getJSONArray("entries")
                val changes = buildList {
                    for (i in 0 until entries.length()) {
                        val entry = entries.getJSONObject(i)
                        val key = entry.getString("path_lower").removePrefix("/")
                        when (entry.getString(".tag")) {
                            "file" -> add(SyncStore.Change(key, entry.getString("rev")))
                            "deleted" -> add(SyncStore.Change(key, null))
                        }
                    }
                }
                SyncStore.Page(changes, result.getString("cursor"), result.getBoolean("has_more"))
            }
        }
    }

    override fun read(key: String): SyncStore.Download? {
        val args = JSONObject().put("path", "/$key")
        val response = execute(contentRequest("download", args).get())
        // The stream owns the response on success. Close it here on all other paths.
        try {
            if (response.code == 409 && response.reason().startsWith("path/not_found")) {
                response.close()
                return null
            }
            if (!response.isSuccessful) response.fail()
            val metadata = response.header("Dropbox-API-Result") ?: throw DropboxFailure("Missing Dropbox metadata")
            val revision = parse { JSONObject(metadata).getString("rev") }
            return SyncStore.Download(revision, response.bodyOrThrow().byteStream())
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    private fun commit(key: String, expectedVersion: String?): JSONObject {
        val mode = if (expectedVersion == null) "add" else JSONObject().put(".tag", "update").put("update", expectedVersion)
        return JSONObject().put("path", "/$key").put("mode", mode).put("autorename", false)
            .put("strict_conflict", true).put("mute", true)
    }

    override fun write(key: String, bytes: ByteArray, expectedVersion: String?): String {
        val result = upload("upload", commit(key, expectedVersion), bytes.toRequestBody(binaryType))
        return confirmed(result) { sha256(MessageDigest.getInstance("SHA-256").digest(bytes)) }
    }

    override fun writeImage(key: String, file: File) {
        val length = file.length()
        require(length in 1..IMAGE_LIMIT)
        val args = commit(key, null)
        // Each request starts on a Dropbox hash-block boundary. Replaying a request
        // after authentication replaces its block digests instead of appending them.
        val hashes = arrayOfNulls<ByteArray>(((length + BLOCK - 1) / BLOCK).toInt())
        fun part(start: Long, size: Long) = object : RequestBody() {
            override fun contentType() = binaryType
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(65536)
                file.inputStream().use { input ->
                    input.channel.position(start)
                    var left = size
                    var index = (start / BLOCK).toInt()
                    while (left > 0) {
                        var block = minOf(left, BLOCK)
                        left -= block
                        while (block > 0) {
                            val count = input.read(buffer, 0, minOf(block, buffer.size.toLong()).toInt())
                            if (count < 0) throw IOException("Picture changed during upload.")
                            digest.update(buffer, 0, count)
                            sink.write(buffer, 0, count)
                            block -= count
                        }
                        hashes[index++] = digest.digest()
                    }
                }
            }
        }
        val result = if (length <= 150_000_000L) upload("upload", args, part(0, length)) else {
            val start = upload("upload_session/start", JSONObject(), part(0, CHUNK))
            val cursor = JSONObject().put("session_id", parse { start.getString("session_id") })
            var offset = CHUNK
            val progress = JSONObject().put("cursor", cursor)
            while (length - offset > CHUNK) {
                cursor.put("offset", offset)
                upload("upload_session/append_v2", progress, part(offset, CHUNK))
                offset += CHUNK
            }
            cursor.put("offset", offset)
            upload("upload_session/finish", progress.put("commit", args), part(offset, length - offset))
        }
        confirmed(result) {
            val digest = MessageDigest.getInstance("SHA-256")
            for (hash in hashes) digest.update(checkNotNull(hash))
            digest.digest().toHexString()
        }
    }

    private fun upload(operation: String, args: JSONObject, body: RequestBody): JSONObject {
        return execute(contentRequest(operation, args).post(body)).use { response ->
            if (response.code == 409) {
                val reason = response.reason()
                if (reason.startsWith("path/conflict") || reason.startsWith("path/not_found")) throw SyncStore.Conflict()
                if ("too_many_write_operations" in reason) throw RetryAfter(30)
            }
            if (!response.isSuccessful) response.fail()
            if (operation == "upload_session/append_v2") return args
            parse { response.json() }
        }
    }

    private fun confirmed(result: JSONObject, contentHash: () -> String): String = parse {
        if (result.has("content_hash") && result.getString("content_hash") != contentHash()) {
            throw DropboxFailure("Dropbox did not confirm the uploaded data")
        }
        result.getString("rev")
    }

    private fun contentRequest(operation: String, args: JSONObject) = Request.Builder()
        .url("https://content.dropboxapi.com/2/files/$operation")
        .header("Dropbox-API-Arg", args.toString())

    private fun Response.bodyOrThrow() = body ?: throw DropboxFailure("Missing Dropbox response")

    private fun Response.json(): JSONObject {
        val source = bodyOrThrow().source()
        if (source.request(8L * 1024 * 1024 + 1)) throw DropboxFailure("Oversized Dropbox response")
        return JSONObject(source.readUtf8())
    }

    private fun Response.reason() = parse { json().optString("error_summary") }

    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (_: JSONException) {
        throw DropboxFailure("Invalid Dropbox response")
    }

    private fun Response.fail(): Nothing {
        val retry = header("Retry-After")
        if (code == 429 || (code >= 500 && retry != null)) {
            val seconds = retry?.toLongOrNull() ?: try {
                retry?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() - System.currentTimeMillis() / 1000 }
            } catch (_: DateTimeParseException) {
                null
            }
            throw RetryAfter((seconds ?: 60).coerceAtLeast(1))
        }
        when (code) {
            507 -> error("Dropbox is out of space.")
            408, in 500..599 -> throw DropboxFailure("Dropbox temporarily unavailable ($code)")
            400, 401, 403 -> error("Dropbox access failed. Check the app key and permissions, then reconnect.")
            else -> error("Dropbox rejected the operation ($code). Check storage and app permissions.")
        }
    }

    private companion object {
        val jsonType = "application/json".toMediaType()
        val binaryType = "application/octet-stream".toMediaType()
        const val BLOCK = 4L * 1024 * 1024
        const val CHUNK = 4 * BLOCK
        val client = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .callTimeout(10, TimeUnit.MINUTES).build()
    }
}
