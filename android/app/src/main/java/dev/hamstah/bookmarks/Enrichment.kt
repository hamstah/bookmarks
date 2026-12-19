package dev.hamstah.bookmarks

import android.content.Context
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.text.Normalizer

internal const val MAX_TAGS = 5
private const val INVALID = "The model returned an invalid summary or tag list."
private val whitespace = Regex("\\s+")
private val links = Regex("""(?i)(?:https?:|https?%3a|www\.|//)\S+|(?<!\S)[^\s?]*\?\S*=\S+""")
private val tagPattern = Regex("""[\p{L}\p{N}][\p{L}\p{M}\p{N} ._+#&/-]{0,47}""")
private val words = Regex("""[\p{L}\p{N}]+[+#]*""")
private val sentenceEnd = Regex("""[.!?]+(?=\s|$)|[。！？]+""")

private fun String.cleanTag(): String = Normalizer.normalize(trim(), Normalizer.Form.NFKC)
    .replace(whitespace, " ").lowercase()

private fun String.validTag(): Boolean = tagPattern.matches(this) && !links.containsMatchIn(this)

private fun String.forModel(limit: Int): String = links.replace(this, " ").replace(whitespace, " ")
    .trim().utf8Prefix(limit)

/** Keep one policy snapshot through cache lookup, inference and classification, even across an update. */
internal class ModelInput(val title: String, val text: String, val policy: PromptPolicy) {
    val prompt = policy.userPrompt(JSONObject().put("title", title).put("text", text).toString())

    private fun cacheKey(provider: String) = sha256("$provider\n$prompt".toByteArray())
    fun localKey(model: File) = cacheKey("local:${policy.localId}:${model.path}:${model.length()}:${model.lastModified()}")
    fun remoteKey(endpoint: String, model: String) = cacheKey("remote:${policy.remoteId}:$endpoint:$model")
    fun goKey(choices: List<String>) = cacheKey("go:${policy.goId}:${JSONArray(choices)}")

    // Provider changes replace the queue. Edits and policy updates need only
    // invalidate a checkpoint when they affect the rendered primary request.
    fun generationKey(mode: String): String {
        val policyId = if (mode == "local") policy.localId else policy.remoteId
        return "$mode:${cacheKey(policyId)}"
    }
}

/** Never serialize an item directly: it can include a signed URL, private notes and local edit metadata. */
internal fun modelInput(item: JSONObject, local: Boolean, editing: Boolean = false,
                        policy: PromptPolicy = promptPolicy): ModelInput? {
    val original = item.optString("url").toHttpUrlOrNull() ?: return null
    val resolved = item.optString("resolvedUrl").toHttpUrlOrNull() ?: original
    val capturedPost = item.optString("extractor") == X_CAPTURE
    val restricted = capturedPost || original.isXSite() || resolved.isXSite() || resolved.host.trimEnd('.') == "t.co"
    if (item.optBoolean("note") || (restricted && !local)) return null
    val shareOnly = restricted && !capturedPost
    val source = if (shareOnly) item.optString("sharedText") else item.optString("text")
    val useDraft = local && editing
    val title = if (shareOnly && !(useDraft && item.optBoolean("manualTitle"))) ""
        else item.optString("title").forModel(policy.titleBytes)
    val context = if (useDraft && item.optBoolean("manualSummary")) item.optString("summary") + " " + source else source
    val text = context.forModel(if (local) policy.localTextBytes else policy.cloudTextBytes)
    if (text.none(Char::isLetterOrDigit) && !(useDraft && title.any(Char::isLetterOrDigit))) return null
    return ModelInput(title, text, policy)
}

// Only the optional yes/no classifier needs labels. Require every word in
// a candidate, so e.g. "cloud security" isn't sent for a weather report.
internal fun classifierChoices(item: JSONObject, input: ModelInput, tags: List<String>): List<String> {
    if (tags.isEmpty()) return emptyList()
    val terms = words.findAll("${input.title} ${input.text}".lowercase()).map { topicWord(it.value) }.toHashSet()
    val blocked = (item.strings("tags") + item.strings("dismissed")).mapTo(HashSet(), ::suggestionKey)
    val relevant = mutableListOf<Pair<String, Int>>()
    for (label in tags) {
        val tag = label.cleanTag()
        if (!tag.validTag()) continue
        var score = 0
        for (word in words.findAll(tag)) {
            if (topicWord(word.value) !in terms) {
                score = 0
                break
            }
            score++
        }
        if (score > 0 && blocked.add(suggestionKey(tag))) relevant.add(tag to score)
    }
    return relevant.sortedByDescending { it.second }.take(input.policy.maxChoices).map { it.first }
}

internal data class ModelResult(val summary: String?, val tags: List<String>)

/** Android's JSONObject accepts comments, unquoted keys, duplicate fields and trailing data. */
internal fun parseGeneration(raw: String): ModelResult {
    check(raw.length <= 4096) { INVALID }
    try {
        JsonReader(StringReader(raw)).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.beginObject()
            var summary: String? = null
            var tags: List<String>? = null
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "summary" -> {
                        check(summary == null && reader.peek() == JsonToken.STRING)
                        val value = reader.nextString().trim().replace(whitespace, " ")
                        check(value.length in 1..500 && value.any(Char::isLetterOrDigit))
                        check(value.none(Char::isISOControl) && !links.containsMatchIn(value))
                        check(sentenceEnd.findAll(value).count() <= 2)
                        summary = value
                    }
                    "tags" -> {
                        check(tags == null)
                        val labels = mutableListOf<String>()
                        reader.beginArray()
                        while (reader.hasNext()) {
                            check(labels.size < MAX_TAGS && reader.peek() == JsonToken.STRING)
                            val tag = reader.nextString().cleanTag()
                            check(tag.validTag())
                            labels.add(tag)
                        }
                        reader.endArray()
                        tags = labels.distinct()
                    }
                    else -> error(INVALID)
                }
            }
            reader.endObject()
            check(reader.peek() == JsonToken.END_DOCUMENT)
            return ModelResult(checkNotNull(summary), checkNotNull(tags))
        }
    } catch (_: IOException) {
        error(INVALID)
    } catch (_: IllegalStateException) {
        error(INVALID)
    }
}

internal fun modelPatch(item: JSONObject, tags: List<String>, origin: String, generated: ModelResult?,
                        classified: List<String>): JSONObject = JSONObject().apply {
    if (generated?.summary != null && !item.optBoolean("manualSummary")) {
        put("summary", generated.summary)
        put("summaryOrigin", origin)
    }
    val labels = suggestionsFor(classified + generated?.tags.orEmpty(), tags,
        item.strings("tags") + item.strings("dismissed")).take(MAX_TAGS)
    if (labels.isNotEmpty()) put("suggestions", JSONArray(labels))
}

/** Private, disposable result cache. Neither credentials nor full prompts are persisted. */
private fun cached(context: Context, key: String, run: () -> ModelResult): ModelResult {
    val dir = File(context.cacheDir, "enrichment")
    val file = File(dir, key)
    if (file.isFile) {
        try {
            val json = JSONObject(file.readText())
            return ModelResult(json.opt("summary") as? String, json.strings("tags"))
        } catch (_: IOException) {
            // Android can reclaim cache entries between the stat and open.
        }
    }
    val result = run()
    if (dir.isDirectory || dir.mkdirs()) {
        try {
            val temp = File.createTempFile("answer-", ".tmp", dir)
            try {
                temp.writeText(JSONObject().put("summary", result.summary).put("tags", JSONArray(result.tags)).toString())
                temp.renameTo(file)
            } finally {
                temp.delete()
            }
        } catch (_: IOException) {
            // Lack of cache space must not lose a successful (possibly paid) completion.
        }
    }
    return result
}

private fun Gemma.generateResult(context: Context, config: JSONObject, input: ModelInput): ModelResult {
    val model = File(config.optString("modelPath"))
    check(model.isFile) { "Install Gemma in Settings → Summaries & tags first." }
    return cached(context, input.localKey(model)) {
        parseGeneration(generate(context, model, input))
    }
}

// One-off editor requests use only the local model. Use user-provided context even
// for a link without a snapshot, but never send notes or derive topics from a URL.
internal fun editorInput(item: JSONObject): ModelInput {
    return requireNotNull(modelInput(item, local = true, editing = true)) {
        "Add a title or summary, or wait for page capture. A link alone isn’t enough to suggest tags."
    }
}

internal fun suggestTags(context: Context, draft: JSONObject): JSONArray {
    val db = library(context)
    val item = db.getForDisplay(draft.getString("id")) ?: error("This bookmark was removed.")
    item.applyDraft(draft)
    val result = Gemma().use { it.generateResult(context, settings(context), editorInput(item)) }
    if (result.tags.isEmpty()) return JSONArray()
    return modelPatch(item, db.tags(), "local", result, emptyList()).optJSONArray("suggestions") ?: JSONArray()
}

internal class GoFailure(val reason: Exception) : Exception(reason)
internal class Generation(val patch: JSONObject, val key: String)

internal class EnrichmentBatch(private val context: Context) : AutoCloseable {
    private val settings = modelSettings(context)
    private val config = settings.prefs
    private val gemma = if (config.optString("ai") == "local") Gemma() else null
    private var goAfter = config.optLong("goAfter")
    val current get() = settings.revision.current

    override fun close() { gemma?.close() }

    fun process(item: JSONObject, last: Boolean, tags: () -> List<String>, checkpoint: (Generation) -> Boolean) =
        enrich(item, settings, tags, checkpoint, ::generate, if (last) gemma else null, ::decide)

    private fun generate(input: ModelInput): ModelResult {
        if (gemma != null) return gemma.generateResult(context, config, input)
        val key = input.remoteKey(config.optString("endpoint"), config.optString("model"))
        return cached(context, key) { parseGeneration(openAI(settings, input)) }
    }

    private fun decide(input: ModelInput, choices: List<String>): List<String> =
        cached(context, input.goKey(choices)) {
            val remaining = goAfter - System.currentTimeMillis()
            if (remaining > 0) throw RetryAfter((remaining + 999) / 1000)
            try {
                ModelResult(null, classify(settings, input, choices))
            } catch (e: RetryAfter) {
                // A Go rate limit must not stall generation for other bookmarks.
                goAfter = System.currentTimeMillis() + e.seconds.coerceIn(30, 86400) * 1000
                deferGo(context, settings.revision, goAfter)
                throw e
            }
        }.tags
}

// A null return means a superseded job. Otherwise complete with the returned
// patch; any earlier checkpoint already saved generation and advanced the job.
internal fun enrich(item: JSONObject, settings: ModelSettings, tags: () -> List<String>,
                    checkpoint: (Generation) -> Boolean, generate: (ModelInput) -> ModelResult,
                    releaseAfterGeneration: AutoCloseable? = null,
                    decide: (ModelInput, List<String>) -> List<String>): JSONObject? {
    if (!settings.revision.current) return null
    val mode = settings.prefs.optString("ai")
    val local = mode == "local"
    val primary = local || mode == "remote"
    val useGo = settings.prefs.optBoolean("useGo")
    if (!primary && !useGo) return JSONObject()
    val input = modelInput(item, local) ?: return JSONObject()
    val previous = item.optString("_generation")
    val resume = previous.isNotEmpty() && previous == input.generationKey(mode)
    val generated = if (primary && !resume) generate(input) else null
    releaseAfterGeneration?.close()
    if (!settings.revision.current) return null

    // Reapply the cloud boundary even alongside local generation.
    val cloud = when {
        !useGo -> null
        local -> modelInput(item, local = false, policy = input.policy)
        else -> input
    }
    val vocabulary = if (cloud != null || !generated?.tags.isNullOrEmpty()) tags() else emptyList()
    val choices = if (cloud == null) emptyList() else classifierChoices(item, cloud, vocabulary)
    val patch = if (generated == null) JSONObject() else modelPatch(item, vocabulary, mode, generated, emptyList())
    if (cloud == null || choices.isEmpty()) return patch
    if (generated != null && !checkpoint(Generation(patch, input.generationKey(mode)))) return null
    if (!settings.revision.current) return null
    val classified = try {
        decide(cloud, choices)
    } catch (e: IOException) {
        throw GoFailure(e)
    } catch (e: IllegalStateException) {
        throw GoFailure(e)
    }
    return modelPatch(item, vocabulary, mode, null, classified)
}
