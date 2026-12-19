package dev.hamstah.bookmarks

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.security.MessageDigest

class DropboxStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun smallAndSessionUploadsUseDropboxBlockHashesAndCreateOnlyCommit() {
        val block = 4 * 1024 * 1024
        val zeroBlock = MessageDigest.getInstance("SHA-256").digest(ByteArray(block))
        for (size in listOf(block * 2 + 1L, block * 36 + 1L)) {
            val file = folder.newFile()
            RandomAccessFile(file, "rw").use { it.seek(size - 1); it.write(42) }
            val digest = MessageDigest.getInstance("SHA-256")
            repeat((size / block).toInt()) { digest.update(zeroBlock) }
            digest.update(MessageDigest.getInstance("SHA-256").digest(byteArrayOf(42)))
            val contentHash = digest.digest().toHexString()
            val uploaded = HashingSink.sha256(blackholeSink())
            var offset = 0L
            var finished = false
            val hash = file.imageDigest()
            val key = imageKey(hash)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val operation = request.url.encodedPath.substringAfterLast('/')
                val response = Response.Builder().request(request).protocol(Protocol.HTTP_2).code(200).message("OK")
                if (operation == "token") return@addInterceptor response.body("""{"access_token":"access"}""".toResponseBody()).build()
                val args = JSONObject(request.header("Dropbox-API-Arg")!!)
                val body = request.body!!
                if (size > 150_000_000L) {
                    assertTrue(request.url.encodedPath.contains("upload_session/"))
                    if (offset == 0L) assertEquals("start", operation) else {
                        val cursor = args.getJSONObject("cursor")
                        assertEquals("session", cursor.getString("session_id"))
                        assertEquals(offset, cursor.getLong("offset"))
                        assertEquals(if (offset + body.contentLength() == size) "finish" else "append_v2", operation)
                    }
                } else assertEquals("upload", operation)
                val sink = uploaded.buffer()
                body.writeTo(sink)
                sink.flush()
                offset += body.contentLength()
                val result = when (operation) {
                    "start" -> """{"session_id":"session"}"""
                    "append_v2" -> "null"
                    else -> {
                        val commit = args.optJSONObject("commit") ?: args
                        assertEquals("/$key", commit.getString("path"))
                        assertEquals("add", commit.getString("mode"))
                        assertTrue(commit.getBoolean("strict_conflict"))
                        finished = true
                        """{"rev":"rev","content_hash":"$contentHash"}"""
                    }
                }
                response.body(result.toResponseBody()).build()
            }.build()
            DropboxStore("app", "refresh", http).writeImage(key, file)
            assertTrue(finished)
            assertEquals(size, offset)
            assertEquals(hash, uploaded.hash.hex())
        }
    }
}
