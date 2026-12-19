package dev.hamstah.bookmarks

import android.content.Context
import android.os.BatteryManager
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.gson.JsonParseException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal val promptPolicy get() = Runtime.current.prompts

internal class PromptPolicy(json: JSONObject) {
    val instruction = json.policyText("instruction")
    private val user = json.policyText("user")
    val titleBytes = json.get("titleBytes").policyInt()
    val cloudTextBytes = json.get("cloudTextBytes").policyInt()

    private val gemma = json.getJSONObject("gemma")
    val localTextBytes = gemma.get("textBytes").policyInt()
    val contextTokens = gemma.get("contextTokens").policyInt()
    val outputTokens = gemma.get("outputTokens").policyInt()
    val topK = gemma.get("topK").policyInt()
    val topP = gemma.policyNumber("topP")
    val temperature = gemma.policyNumber("temperature")
    val enableThinking = requireNotNull(gemma.get("enableThinking") as? Boolean)
    val schema = gemma.getJSONObject("schema").toString()

    private val go = json.getJSONObject("go")
    val goModel = go.policyText("model")
    private val question = go.policyText("question")
    val maxChoices = go.get("maxChoices").policyInt()
    val threshold = go.policyNumber("threshold")

    init {
        require("{document}" in user)
        require("{tag}" in question && threshold in 0.0..1.0)
        // Policy can reduce data exposure and memory use, never lift the native ceilings.
        require(titleBytes in 1..256 && cloudTextBytes in 1..8192 && maxChoices in 1..12)
        require(localTextBytes in 1..3000 && contextTokens in 1..6144 && outputTokens in 1 until contextTokens)
        require(topK > 0 && topP in 0.0..1.0 && temperature >= 0)
    }

    fun userPrompt(document: String) = if (user == "{document}") document else user.replace("{document}", document)
    fun goQuestion(tag: String) = question.replace("{tag}", JSONObject.quote(tag))

    // Hash only the policy each provider uses. The rendered user prompt is part of every cache key.
    val remoteId = sha256(instruction.toByteArray())
    val localId = sha256("$instruction\n$gemma".toByteArray())
    val goId = sha256(go.toString().toByteArray())
}

private val engineTimer by lazy {
    Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "Gemma idle").apply { isDaemon = true } }
}

/** Only one native engine may be resident. An editor or import can take over
 * between articles without waiting for a worker's cloud requests to finish. */
internal class EngineSlot<T : AutoCloseable>(
    private val whenIdle: (Runnable) -> Unit = { engineTimer.schedule(it, 5, TimeUnit.SECONDS) }
) {
    private var lease = 0L
    private var owner: Any? = null
    private var model: File? = null
    private var policyId: String? = null
    private var engine: T? = null

    @Synchronized fun <R> run(batch: Any, file: File, policy: String, load: () -> T, infer: (T) -> R): R {
        if (owner !== batch || model != file || policyId != policy) {
            release()
            engine = load()
            owner = batch
            model = file
            policyId = policy
        }
        var success = false
        try {
            val result = infer(checkNotNull(engine))
            // A timer waiting on the inference lock must not expire a renewed lease.
            val ticket = ++lease
            whenIdle(Runnable { synchronized(this) { if (lease == ticket) release() } })
            success = true
            return result
        } finally {
            if (!success) release()
        }
    }

    @Synchronized fun close(batch: Any) {
        if (owner === batch) release()
    }

    private fun release() {
        val old = engine
        engine = null
        owner = null
        old?.close()
    }
}

/** One owner per bounded worker batch or one-off editor/import request. */
internal class Gemma : AutoCloseable {
    private companion object {
        val engines = EngineSlot<Engine>()
    }

    override fun close() = engines.close(this)

    fun generate(context: Context, model: File, input: ModelInput): String {
        val battery = context.getSystemService(BatteryManager::class.java)
        if (battery != null && !battery.isCharging &&
            battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) in 0..15) {
            throw IOException("On-device summarization is waiting for the battery to charge.")
        }
        val policy = input.policy
        val conversation = ConversationConfig(
            systemInstruction = Contents.of(policy.instruction),
            samplerConfig = SamplerConfig(topK = policy.topK, topP = policy.topP, temperature = policy.temperature),
            extraContext = mapOf("enable_thinking" to policy.enableThinking),
            maxOutputToken = policy.outputTokens, automaticToolCalling = false, enableResponseFormat = true,
        )
        var stage = "loading the model"
        try {
            return engines.run(this, model, policy.localId, load = {
                Engine(EngineConfig(
                    modelPath = model.path, backend = Backend.CPU(), maxNumTokens = policy.contextTokens,
                    cacheDir = context.cacheDir.path,
                )).also { it.initialize() }
            }) {
                stage = "starting the conversation"
                it.createConversation(conversation).use { chat ->
                    stage = "generating suggestions"
                    chat.sendMessage(Message.user(input.prompt), responseFormat = ResponseFormat.json(policy.schema)).toString()
                }
            }
        } catch (e: LiteRtLmJniException) {
            // Native errors may quote model input. Surface the status and location, never prompt text.
            val native = e.message.orEmpty()
            val status = Regex("""\b[A-Z_]{3,32}(?=:)""").find(native)?.value
            val location = Regex("""\b[a-z_]+\.(?:h|cc):\d+""").findAll(native).lastOrNull()?.value
            val detail = listOfNotNull(status, location).joinToString(" · ")
            error("LiteRT failed while $stage." + if (detail.isEmpty()) "" else " $detail")
        } catch (_: LinkageError) {
            error("LiteRT-LM is unavailable for this device architecture.")
        } catch (_: IllegalStateException) {
            error("LiteRT-LM did not produce an answer.")
        } catch (_: JsonParseException) {
            error("LiteRT-LM returned malformed data.")
        }
    }
}

private fun post(revision: ModelRevision, provider: String, endpoint: String, key: String, payload: JSONObject): JSONObject {
    val url = endpoint.toHttpUrlOrNull()
    check(url != null && url.isHttps && url.fragment == null) { "Enter a complete HTTPS endpoint." }
    check(key.isNotBlank() && key.all { it.code in 33..126 }) { "Set a valid $provider key." }
    val request = Request.Builder().url(url)
        .header("User-Agent", "Bookmarks/1.0 (Android)")
        .header("Authorization", "Bearer $key")
        .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()
    val call = contentCall(request, 45_000L)
    return revision.withCall(call) {
        try {
            call.execute().use { response ->
                response.checkSuccess(provider)
                val body = response.body ?: error("Empty $provider response.")
                body.requireWithin(128 * 1024, provider)
                JSONObject(body.source().readUtf8())
            }
        } catch (e: RetryAfter) {
            throw e
        } catch (_: IOException) {
            throw IOException("Could not finish the network request.")
        } catch (_: JSONException) {
            error("Invalid $provider response.")
        }
    }
}

internal fun openAI(settings: ModelSettings, input: ModelInput): String {
    val endpoint = settings.prefs.optString("endpoint")
    val model = settings.prefs.optString("model")
    check(model.isNotBlank()) { "Enter a text model ID." }
    val url = endpoint.toHttpUrlOrNull()
    check(url?.host != "opencode.ai" || "go" !in url.pathSegments) { "Go is for tag decisions only." }
    val messages = JSONArray()
        .put(JSONObject().put("role", "system").put("content", input.policy.instruction))
        .put(JSONObject().put("role", "user").put("content", input.prompt))
    val payload = JSONObject().put("model", model).put("messages", messages)
        .put("response_format", JSONObject().put("type", "json_object"))
    val result = post(settings.revision, "Text provider", endpoint, settings.prefs.optString("apiKey"), payload)
    val choice = result.optJSONArray("choices")?.optJSONObject(0)
    check(choice != null && choice.optString("finish_reason", "stop") == "stop") {
        "The text provider did not complete the summary."
    }
    return choice.optJSONObject("message")?.opt("content") as? String
        ?: error("The text provider returned no summary.")
}

private const val GO_ENDPOINT = "https://opencode.ai/inference/go/systemone/v1/systemone"

internal fun classify(settings: ModelSettings, input: ModelInput, choices: List<String>): List<String> {
    val questions = JSONObject()
    choices.forEachIndexed { index, tag ->
        questions.put("t$index", JSONObject().put("type", "noul").put("instructions", input.policy.goQuestion(tag)))
    }
    val payload = JSONObject().put("model", input.policy.goModel).put("state", input.prompt)
        .put("questions", questions)
    val result = post(settings.revision, "OpenCode Go", GO_ENDPOINT, settings.prefs.optString("goKey"), payload)
    return parseDecisions(result, choices, input.policy)
}

internal fun parseDecisions(response: JSONObject, choices: List<String>, policy: PromptPolicy = promptPolicy): List<String> {
    val answers = response.optJSONObject("answers") ?: error("Missing OpenCode Go decisions.")
    return choices.mapIndexed { index, tag ->
        val answer = answers.optJSONObject("t$index")
        val probability = (answer?.opt("noul") as? Number)?.toDouble()
        check(answer?.optString("type") == "noul" && probability != null && probability in 0.0..1.0) {
            "Invalid OpenCode Go decision."
        }
        tag to probability
    }.filter { it.second >= policy.threshold }.sortedByDescending { it.second }.take(MAX_TAGS).map { it.first }
}
