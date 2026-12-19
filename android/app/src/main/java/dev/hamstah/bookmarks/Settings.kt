package dev.hamstah.bookmarks

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.Call
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

val libraryThread = Executors.newSingleThreadExecutor()
val transfers = Executors.newFixedThreadPool(2)
val syncLock = Any()
val xLock = Any()
private var store: Library? = null

@Synchronized fun library(context: Context): Library = store ?: Library(context.applicationContext).also { store = it }
fun mediaDir(context: Context) = File(context.filesDir, "media").apply { mkdirs() }

private const val KEY = "bookmarks.settings"
private val secret: SecretKey by lazy {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    keyStore.getKey(KEY, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        generateKey()
    }
}

private val committed = CommittedSettings()
private fun load(context: Context): String {
    val value = context.getSharedPreferences(KEY, 0).getString("data", null) ?: return "{}"
    val bytes = Base64.decode(value, Base64.NO_WRAP)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, bytes, 0, 12))
    return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
}

private fun storedSettings(context: Context): JSONObject {
    val prefs = committed.read { load(context) }
    prefs.put("dropboxKey", BuildConfig.DROPBOX_APP_KEY)
    if (!prefs.has("ai")) prefs.put("ai", "off")
    if (!prefs.has("endpoint")) prefs.put("endpoint", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions")
    if (!prefs.has("model")) prefs.put("model", "gemini-2.5-flash")
    return prefs
}

// Snapshot and revoke under the same lock as settings writes. Never hold that lock
// during inference or HTTP. A change back to the original values is a new grant.
internal class ModelRevision {
    private val active = mutableSetOf<Call>()
    @Volatile var current = true
        private set

    fun <T> withCall(call: Call, run: () -> T): T {
        synchronized(this) {
            check(current) { "AI settings changed." }
            active.add(call)
        }
        try {
            return run()
        } finally {
            synchronized(this) { active.remove(call) }
        }
    }

    @Synchronized fun revoke() {
        current = false
        for (call in active) call.cancel()
    }
}

internal class ModelSettings(val prefs: JSONObject, val revision: ModelRevision)

// Accessed under the settings lock. Calls already holding a revision don't
// need that lock, so close admission before starting the durable write.
internal class CommittedSettings {
    private var data: String? = null
    var revision = ModelRevision()
        private set

    fun read(load: () -> String) = JSONObject(data ?: load().also { data = it })

    fun save(encoded: String, modelChanged: Boolean, write: () -> Unit) {
        if (data == encoded) return
        if (modelChanged) revision.revoke()
        try {
            write()
            data = encoded
        } finally {
            // On failure the new grant belongs to the last committed settings.
            if (modelChanged) revision = ModelRevision()
        }
    }
}

private val modelKeys = setOf("ai", "endpoint", "model", "apiKey", "goKey", "useGo", "modelPath")

@Synchronized internal fun modelSettings(context: Context) = ModelSettings(settings(context), committed.revision)

@Synchronized internal fun deferGo(context: Context, revision: ModelRevision, until: Long) {
    if (revision.current) saveSettings(context, JSONObject().put("goAfter", until))
}

@Synchronized fun settings(context: Context): JSONObject {
    val prefs = storedSettings(context)
    if (prefs.optLong("syncAfter") != 0L) syncClock(context).projectRetry(prefs)
    return prefs
}

@Synchronized fun saveSettings(context: Context, patch: JSONObject) {
    // Never persist a display deadline recalculated after a wall-clock change.
    val prefs = storedSettings(context)
    var modelChanged = false
    for (name in patch.keys()) {
        if (name in modelKeys && prefs.opt(name) != patch.opt(name)) {
            modelChanged = true
            if (name == "goKey" || name == "useGo") prefs.remove("goAfter")
        }
        if (patch.isNull(name)) prefs.remove(name) else prefs.put(name, patch.get(name))
    }
    val encoded = prefs.toString()
    committed.save(encoded, modelChanged) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        val bytes = cipher.iv + cipher.doFinal(encoded.toByteArray())
        check(context.getSharedPreferences(KEY, 0).edit().putString("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()) {
            "Could not save preferences"
        }
    }
}

fun publicSettings(prefs: JSONObject): JSONObject {
    return JSONObject().apply {
        for (key in listOf("dropboxKey", "xClientId", "ai", "endpoint", "model")) put(key, prefs.optString(key))
        for (key in listOf("xAuto", "useGo")) put(key, prefs.optBoolean(key))
        put("dropboxConnected", prefs.optString("dropboxRefresh").isNotEmpty())
        put("syncLast", prefs.optLong("syncLast"))
        put("syncAfter", prefs.optLong("syncAfter"))
        put("syncUploaded", prefs.optInt("syncUploaded"))
        put("syncDownloaded", prefs.optInt("syncDownloaded"))
        put("syncError", prefs.optString("syncError"))
        put("xConnected", prefs.optString("xRefresh").isNotEmpty())
        put("hasApiKey", prefs.optString("apiKey").isNotEmpty())
        put("hasGoKey", prefs.optString("goKey").isNotEmpty())
        val model = File(prefs.optString("modelPath"))
        val installed = model.isFile
        put("hasModel", installed)
        // Older releases stored downloads and imports at the same path without a label.
        put("localName", when {
            !installed -> "Gemma"
            prefs.has("localName") -> prefs.getString("localName")
            model.length() == MODEL_BYTES -> "Gemma"
            else -> "Local model"
        })
        put("modelError", prefs.optString("gemmaError"))
        put("error", listOf("auth", "importX", "transfer").map { prefs.optString(it + "Error") }
            .filter { it.isNotBlank() }.distinct().joinToString("\n"))
    }
}

fun configureSettings(context: Context, input: JSONObject) {
    val before = settings(context)
    val patch = JSONObject()
    for (name in listOf("ai", "endpoint", "model", "apiKey", "goKey", "useGo", "xAuto", "xClientId")) {
        if (input.has(name) && before.opt(name) != input.get(name)) patch.put(name, input.get(name))
    }
    if (patch.length() == 0) return
    if (patch.has("endpoint") && !patch.has("apiKey") && before.optString("apiKey").isNotEmpty()) {
        patch.put("apiKey", "") // Never forward an existing key to a new endpoint.
    }
    if (patch.has("xClientId")) {
        require(before.optString("xRefresh").isEmpty()) { "Disconnect X before changing its client ID" }
    }
    val modelChanged = patch.keys().asSequence().any { it in modelKeys }
    saveSettings(context, patch)
    if (modelChanged) library(context).requeue("enrich")
    schedule(context)
}
