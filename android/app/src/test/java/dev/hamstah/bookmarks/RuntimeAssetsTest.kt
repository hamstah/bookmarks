package dev.hamstah.bookmarks

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI

class RuntimeAssetsTest {
    @get:Rule val folder = TemporaryFolder()
    private val directory by lazy { folder.newFolder() }
    private val snapshots by lazy { folder.newFolder() }
    private fun store(version: Int = 1) = RuntimeStore(directory, snapshots, version)

    private fun generation(reader: String): JSONObject = JSONObject().apply {
        for (name in RuntimeAssets.required) {
            val file = File.createTempFile("asset", null, directory)
            when (name) {
                "web/index.html" -> file.writeText(reader)
                "links.json" -> file.writeText("""{"strip":[],"renderers":[{"hosts":["music.example"],"strip":[],
                    "origin":"https://player.example","title":"Track",
                    "routes":[{"path":"/song/:id","idLength":[1,12],"embed":"/track/{id}"}]}]}""")
                "prompts.json", "extraction.json" -> RuntimeAssets.embedded.open(name).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                else -> file.writeText(name)
            }
            put(name, file.toURI().toASCIIString())
        }
    }

    private fun JSONObject.file(name: String) = File(URI(getString(name)))
    private fun RuntimeAssets.reader() = open("web/index.html").bufferedReader().use { it.readText() }

    @Test fun restoredAssetsUpdateNativeRendererAndWebReaderTogether() {
        val paths = generation("updated reader")
        paths.file("capture.js").writeText("JSON.stringify({title: 'New capture'})")
        store().activate(paths.toString())
        val loaded = store().current
        assertEquals("updated reader", loaded.reader())
        assertEquals("JSON.stringify({title: 'New capture'})", loaded.open("capture.js").bufferedReader().use { it.readText() })
        val track = "https://music.example/song/42?token=secret".toHttpUrl()
        assertEquals("https://player.example/track/42", loaded.links.embed(track)?.getString("src"))
        assertEquals("https://player.example", loaded.links.frameSource)
        assertNull(loaded.links.embed("https://music.example/song/42%2Fmore".toHttpUrl()))
        assertNull(linkRules.embed(track))
        // If a private non-policy file disappears before a headless launch, fall back as one unit.
        assertTrue(File(loaded.generation, "web/mono.ttf").delete())
        assertSame(RuntimeAssets.embedded, store().current)
    }

    @Test fun reapingExpoAssetsAfterRejectedGenerationsCannotLoseTheLastGoodSnapshot() {
        val runtime = store()
        val first = generation("first")
        runtime.activate(first.toString())
        repeat(2) {
            val rejected = generation("bad $it")
            rejected.file("prompts.json").writeText("{}")
            runtime.activate(rejected.toString())
        }
        assertTrue(directory.deleteRecursively())
        for (snapshot in listOf(runtime.current, store().current)) {
            assertEquals("first", snapshot.reader())
            assertEquals("https://player.example", snapshot.links.frameSource)
            assertEquals("web/mono.ttf", snapshot.open("web/mono.ttf").bufferedReader().use { it.readText() })
        }
        assertSame(RuntimeAssets.embedded, store(version = 2).current)
    }

    @Test fun policyStringsRejectBlankSeparatorsAndEnforcePortableExtractorLengths() {
        for (blank in listOf("\u001c", "\u001d", "\u001e", "\u001f", " \u00a0\ufeff")) {
            assertThrows(IllegalArgumentException::class.java) {
                PromptPolicy(RuntimeAssets.embedded.policy("prompts").put("instruction", blank))
            }
            assertThrows(IllegalArgumentException::class.java) {
                LinkRules(RuntimeAssets.embedded.policy("links").apply { getJSONArray("strip").put(blank) })
            }
        }
        val policy = RuntimeAssets.embedded.policy("extraction")
        for (rule in listOf(policy, policy.getJSONArray("sites").getJSONObject(0))) {
            val limit = "\ud801\udc00".repeat(64)
            rule.put("extractor", limit)
            ExtractorRules(policy)
            rule.put("extractor", limit + "x")
            assertThrows(IllegalArgumentException::class.java) { ExtractorRules(policy) }
            rule.put("extractor", "valid")
        }
    }

    @Test fun partialOrInaccessibleMapsResetTheEntireWorkerSnapshot() {
        val runtime = store()
        val complete = generation("first").toString()
        val paths = generation("partial")
        paths.remove("web/app.css")
        val outside = folder.newFile().apply { writeText("secret") }
        for (candidate in listOf("", paths.toString(), paths.put("web/app.css", outside.toURI().toString()).toString(),
            paths.put("web/app.css", "not a file URI").toString())) {
            runtime.activate(complete)
            assertEquals("first", runtime.current.reader())
            runtime.activate(candidate)
            assertSame(RuntimeAssets.embedded, runtime.current)
            assertSame(RuntimeAssets.embedded, store().current)
        }
    }

    @Test fun invalidPoliciesCannotReplaceLiveOrRestoredReaderAndCsp() {
        val first = generation("first").toString()
        val runtime = store()
        runtime.activate(first)
        val good = runtime.current
        val paths = generation("rejected")
        fun reject(name: String, edit: JSONObject.() -> Unit) {
            val file = paths.file(name)
            val original = file.readText()
            file.writeText(JSONObject(original).apply(edit).toString())
            runtime.activate(paths.toString())
            assertSame(good, runtime.current)
            assertEquals(good.generation, store().current.generation)
            // A cold JS launch can attempt activation before a worker ever reads the saved map.
            val cold = store()
            cold.activate(paths.toString())
            assertEquals("first", cold.current.reader())
            assertEquals("https://player.example", cold.current.links.frameSource)
            file.writeText(original)
        }
        reject("links.json") { getJSONArray("renderers").getJSONObject(0).put("origin", "https://player.example:443") }
        reject("links.json") {
            getJSONArray("renderers").getJSONObject(0).getJSONArray("routes").getJSONObject(0).put("embed", "/no-id")
        }
        reject("prompts.json") { put("cloudTextBytes", 8193) }
        reject("prompts.json") { getJSONObject("gemma").put("outputTokens", 1.5) }
        reject("extraction.json") { getJSONArray("sites").getJSONObject(0).put("remove", "[") }
        reject("extraction.json") { getJSONArray("title").put(JSONObject().put("pathSegments", -1)) }
        for (invalid in listOf("{".toByteArray(), byteArrayOf(0xff.toByte()))) {
            paths.file("prompts.json").writeBytes(invalid)
            runtime.activate(paths.toString())
            assertSame(good, runtime.current)
            assertEquals(good.generation, store().current.generation)
        }
        runtime.activate(generation("next").toString())
        assertEquals("next", store().current.reader())
    }

    @Test fun cleanupVersionTracksUrlSemanticsNotRendererPresentation() {
        val rules = RuntimeAssets.embedded.policy("links")
        val version = LinkRules(rules).identityVersion
        val site = rules.getJSONArray("renderers").getJSONObject(0)
        site.put("title", "Changed")
        assertEquals(version, LinkRules(rules).identityVersion)
        site.getJSONArray("strip").put("site-tracking")
        val local = LinkRules(rules).identityVersion
        assertNotEquals(version, local)
        rules.getJSONArray("strip").put("site-tracking")
        assertNotEquals(local, LinkRules(rules).identityVersion)
    }
}
