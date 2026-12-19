package dev.hamstah.bookmarks

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.blackholeSink
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class ApkUpdatesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun manifest() = JSONObject()
        .put("versionCode", 2).put("versionName", "0.2").put("size", 3)
        .put("sha256", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    @Test fun cleartextIpLiteralsCannotBypassLanDns() {
        for (url in listOf("http://8.8.8.8", "http://[2606:4700:4700::1111]", "https://user:pass@updates.local/",
            "http://bookmarks.local:8088/elsewhere", "https://example.org/?other")) {
            assertThrows(url, IllegalArgumentException::class.java) { apkOrigin(url) }
        }
        assertEquals("192.168.0.5", apkOrigin("http://192.168.0.5:8088").host)
        assertEquals("fd00::1", apkOrigin("http://[fd00::1]:8088").host)
        assertEquals("8.8.8.8", apkOrigin("https://8.8.8.8").host)
    }

    @Test fun rejectsPathInjectionAndCoercedOrOutOfRangeMetadata() {
        for ((key, value) in listOf("sha256" to "../other.apk", "url" to "http://other.local",
            "versionCode" to 2.5, "versionCode" to "2", "versionCode" to 2147483648L,
            "versionName" to " ", "size" to 0, "size" to 1073741825L)) {
            assertThrows("$key=$value", IllegalArgumentException::class.java) { ApkManifest(manifest().put(key, value)) }
        }
    }

    @Test fun verifiesTheExactOfferBytesWithTheInstalledAndroidKey() {
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val release = generator.generateKeyPair()
        val json = manifest().toString()
        val proof = Signature.getInstance("SHA256withRSA").run {
            initSign(release.private)
            update("Bookmarks APK metadata v1\u0000$json".toByteArray())
            Base64.getEncoder().encodeToString(sign())
        }
        fun read(text: String, signature: String?, signer: java.security.PublicKey = release.public) =
            Buffer().writeUtf8(text).asResponseBody().use { verifiedMetadata(it, signature, signer) }

        assertEquals(json, read(json, proof))
        assertThrows(IllegalArgumentException::class.java) { read(json, null) }
        assertThrows(IllegalArgumentException::class.java) { read(json, "!") }
        assertThrows(IllegalStateException::class.java) { read("$json ", proof) }
        assertThrows(IllegalStateException::class.java) { read(json, proof, generator.generateKeyPair().public) }
        assertThrows(IllegalStateException::class.java) { read(" ".repeat(16385), proof) }
    }

    @Test fun boundsDecodedExpoManifestsAndErrorsButNotAssetStreams() {
        val limit = 1024 * 1024
        fun fetch(path: String, code: Int, size: Int): Long {
            val client = OkHttpClient.Builder().addInterceptor(boundExpoManifest).addInterceptor { chain ->
                // The inner interceptor returns the decoded stream without a length.
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(code).message("test").body(Buffer().write(ByteArray(size)).asResponseBody()).build()
            }.build()
            val request = Request.Builder().url("https://bookmarks.test/$path")
                .header("Expo-Protocol-Version", "1").build()
            return client.newCall(request).execute().use { checkNotNull(it.body).source().readAll(blackholeSink()) }
        }
        assertEquals(limit.toLong(), fetch("manifest", 200, limit))
        assertThrows(IOException::class.java) { fetch("manifest", 200, limit + 1) }
        assertThrows(IOException::class.java) { fetch("manifest", 500, limit + 1) }
        assertThrows(IOException::class.java) { fetch("assets/bundle", 404, limit + 1) }
        assertEquals(limit + 1L, fetch("assets/bundle", 200, limit + 1))
    }

    @Test fun boundsExpoManifestsAfterTransparentGzipDecoding() {
        val json = manifest().toString()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = OkHttpClient.Builder().addInterceptor(boundExpoManifest)
                .callTimeout(3, TimeUnit.SECONDS).build()
            val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/manifest")
                .header("Expo-Protocol-Version", "1").build()
            val responses = FutureTask {
                for (large in listOf(false, true)) server.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream().bufferedReader()
                    while (checkNotNull(input.readLine()).isNotEmpty()) continue
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nConnection: close\r\n\r\n".toByteArray())
                    GZIPOutputStream(output).use { gzip ->
                        gzip.write(json.toByteArray())
                        if (large) {
                            val spaces = ByteArray(8192) { 32 }
                            repeat(128) { gzip.write(spaces) }
                        }
                    }
                }
            }
            Thread(responses).start()
            client.newCall(request).execute().use { assertEquals(json, checkNotNull(it.body).string()) }
            val failure = assertThrows(IOException::class.java) { client.newCall(request).execute().close() }
            assertTrue(failure.cause is IllegalStateException)
            responses.get(2, TimeUnit.SECONDS)
        }
    }

    @Test fun rejectsOverlappingApkTasksRatherThanQueueingAnotherDownload() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val completed = CountDownLatch(1)
        try {
            assertTrue(submitApkTask({
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }) { completed.countDown() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(submitApkTask({ throw AssertionError("Overlapping download ran") }) {})
        } finally {
            finish.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS))
        }
    }

    @Test fun downloadCanStartImmediatelyWhenCheckCompletes() {
        val completed = CountDownLatch(1)
        var downloaded = ""
        assertTrue(submitApkTask({ "checked" }) { check ->
            if (!submitApkTask({ check.getOrThrow() + " then downloaded" }) { download ->
                downloaded = download.getOrThrow()
                completed.countDown()
            }) completed.countDown()
        })
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        assertEquals("checked then downloaded", downloaded)
    }

    @Test fun verifiesExactLengthAndDigestEvenWithoutContentLength() {
        val update = ApkManifest(manifest())
        val file = folder.newFile()
        fun download(bytes: String) = Buffer().writeUtf8(bytes).asResponseBody().use { update.download(it, file) }
        assertThrows(EOFException::class.java) { download("ab") }
        assertThrows(IllegalStateException::class.java) { download("abd") }
        assertThrows(IllegalStateException::class.java) { download("abc-extra") }
        assertEquals(3L, file.length())
        download("abc")
        assertEquals("abc", file.readText())
    }
}
