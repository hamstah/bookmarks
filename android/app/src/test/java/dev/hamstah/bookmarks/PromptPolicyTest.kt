package dev.hamstah.bookmarks

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PromptPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    private fun policy(edit: JSONObject.() -> Unit = {}) =
        PromptPolicy(RuntimeAssets.embedded.policy("prompts").apply(edit))

    @Test fun changingOneProviderDoesNotReplayUnrelatedPaidRequests() {
        val file = folder.newFile()
        val tags = listOf("gold")
        fun input(edit: JSONObject.() -> Unit = {}) = ModelInput("Metals", "Gold", policy(edit))
        fun remote(input: ModelInput) = input.remoteKey("https://example.org/chat", "model")

        val original = input()
        val system = input { put("instruction", getString("instruction") + " Prefer short answers.") }
        assertNotEquals(original.localKey(file), system.localKey(file))
        assertNotEquals(remote(original), remote(system))
        assertEquals(original.goKey(tags), system.goKey(tags))

        val schema = input { getJSONObject("gemma").getJSONObject("schema").put("description", "Topics") }
        assertNotEquals(original.localKey(file), schema.localKey(file))
        assertEquals(remote(original), remote(schema))

        val wording = input { put("user", "Read this:\n" + getString("user")) }
        assertNotEquals(original.localKey(file), wording.localKey(file))
        assertNotEquals(remote(original), remote(wording))
        assertNotEquals(original.goKey(tags), wording.goKey(tags))

        val answer = JSONObject("""{"answers":{"t0":{"type":"noul","noul":0.9}}}""")
        val permissive = input { getJSONObject("go").put("threshold", 0.9) }
        val strict = input { getJSONObject("go").put("threshold", 0.95) }
        assertNotEquals(permissive.goKey(tags), strict.goKey(tags))
        assertEquals(remote(permissive), remote(strict))
        assertEquals(tags, parseDecisions(answer, tags, permissive.policy))
        assertEquals(emptyList<String>(), parseDecisions(answer, tags, strict.policy))
    }

    @Test fun templatesSeeOnlySanitizedDataWithoutRecursiveExpansion() {
        val rules = policy {
            put("user", "Read: {document}")
            getJSONObject("go").put("question", "Topic: {tag}?").put("maxChoices", 1)
        }
        val item = JSONObject().put("url", "https://example.org/private").put("notes", "secret")
            .put("title", "Metals").put("text", "Gold and silver {document} https://files.example/?sig=secret")
        val input = requireNotNull(modelInput(item, local = false, policy = rules))
        val document = JSONObject().put("title", "Metals").put("text", "Gold and silver {document}")
        assertEquals("Read: $document", input.prompt)
        assertEquals(listOf("gold"), classifierChoices(item, input, listOf("gold", "silver")))
        assertEquals("Topic: \"gold\"?", rules.goQuestion("gold"))
    }

    @Test fun updatesCannotIncreaseCloudDisclosureLimits() {
        assertThrows(IllegalArgumentException::class.java) { policy { put("cloudTextBytes", 8193) } }
        assertThrows(IllegalArgumentException::class.java) { policy { getJSONObject("go").put("maxChoices", 13) } }
    }
}
