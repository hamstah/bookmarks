package dev.hamstah.bookmarks

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.util.Base64
import com.dropbox.core.DbxRequestConfig
import com.dropbox.core.android.Auth
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

private const val CALLBACK = "dev.hamstah.bookmarks://oauth/x"
private val xHttp = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).followRedirects(false).build()
private fun encoded(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
private fun randomId() = encoded(ByteArray(32).also { SecureRandom().nextBytes(it) })

fun Activity.startDropbox() {
    val key = BuildConfig.DROPBOX_APP_KEY
    check(key.isNotBlank()) { "Build with a Dropbox app key before connecting" }
    Auth.startOAuth2PKCE(this, key, DbxRequestConfig.newBuilder("Bookmarks/0.1").build(),
        listOf("files.metadata.read", "files.content.read", "files.content.write"))
}

// Save the old destination before the first sync, disconnect or token replacement.
// The SDK returns a v1 UID, not the v2 account ID; compare like IDs on first reauth.
internal fun legacyDropboxPatch(prefs: JSONObject, identify: () -> String?): JSONObject? {
    if (prefs.optString("dropboxRefresh").isBlank() || prefs.optString("dropboxAccountId").isNotBlank() ||
        prefs.optBoolean("dropboxLegacy")) return null
    val identity = try {
        identify()
    } catch (_: IOException) {
        null
    } catch (_: IllegalStateException) {
        null // The old grant may already be revoked.
    }
    return JSONObject().put("dropboxLegacy", true).put("dropboxAccountId", identity.orEmpty())
        .put("dropboxAccountKey", prefs.getString("dropboxKey"))
}

internal fun backfillDropbox(context: Context, prefs: JSONObject, store: DropboxStore) {
    val patch = legacyDropboxPatch(prefs) { store.legacyIdentity() } ?: return
    saveSettings(context, patch)
}

// Disconnect revokes local access, not our knowledge of the last destination. A new
// token for the same App Folder must retain deletion bases, even after offline edits.
internal fun dropboxConnection(
    prefs: JSONObject, refresh: String, accountId: String?, reset: () -> Unit, matchesLegacy: (String) -> Boolean,
): JSONObject {
    val patch = JSONObject().put("dropboxRefresh", refresh).put("syncError", "")
    if (refresh.isEmpty()) return patch
    if (accountId.isNullOrBlank()) {
        return JSONObject().put("authError", "Dropbox did not identify this account. Reconnect and try again.")
    }
    patch.put("authError", "")
    val key = prefs.getString("dropboxKey")
    val previous = prefs.optString("dropboxAccountId")
    val same = prefs.optString("dropboxAccountKey") == key &&
        (if (prefs.optBoolean("dropboxLegacy")) matchesLegacy(previous) else previous == accountId)
    patch.put("dropboxAccountId", accountId).put("dropboxAccountKey", key).put("dropboxLegacy", false)
    if (!same) {
        reset()
        patch.put("syncCursor", "")
            .put("syncAfter", 0).put("syncLast", 0).put("syncAttempt", 0)
            .put("syncDownloaded", 0).put("syncUploaded", 0)
    }
    return patch
}

internal inline fun updateDropboxAccount(prepare: () -> JSONObject, commit: (JSONObject) -> Unit) =
    synchronized(syncLock) { commit(prepare()) }

fun connectDropbox(context: Context, refresh: String, accountId: String? = null) = updateDropboxAccount({
    val prefs = settings(context)
    val key = prefs.getString("dropboxKey")
    backfillDropbox(context, prefs, DropboxStore(key, prefs.optString("dropboxRefresh")))
    dropboxConnection(settings(context), refresh, accountId, { library(context).resetSync() }) { previous ->
        val fresh = DropboxStore(key, refresh)
        if (previous.isNotBlank()) {
            fresh.legacyIdentity(folder = previous.startsWith("id:")) == previous
        } else {
            // A revoked grant can't identify itself. Only reuse its history if the
            // new grant can read an exact Dropbox revision from that App Folder.
            val (path, revision) = library(context).syncRevision() ?: return@dropboxConnection false
            fresh.read(path)?.use { it.revision == revision } == true
        }
    }
}) { patch ->
    saveSettings(context, patch)
    if (patch.optString("dropboxRefresh").isNotEmpty()) enqueue(context, "sync")
    changed()
}

fun xLogin(context: Context): String = synchronized(xLock) {
    val client = settings(context).optString("xClientId")
    check(client.isNotBlank()) { "Enter the X native app client ID" }
    val verifier = randomId()
    val state = randomId()
    val challenge = encoded(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    saveSettings(context, JSONObject().put("xState", state).put("xVerifier", verifier)
        .put("xStarted", System.currentTimeMillis()).put("authError", ""))
    Uri.parse("https://x.com/i/oauth2/authorize").buildUpon()
        .appendQueryParameter("response_type", "code").appendQueryParameter("client_id", client)
        .appendQueryParameter("redirect_uri", CALLBACK)
        .appendQueryParameter("scope", "bookmark.read tweet.read users.read offline.access")
        .appendQueryParameter("state", state).appendQueryParameter("code_challenge", challenge)
        .appendQueryParameter("code_challenge_method", "S256").build().toString()
}

private fun request(req: Request): JSONObject = xHttp.newCall(req).execute().use { response ->
    when (response.code) {
        429 -> throw RetryAfter(response.header("Retry-After")?.toLongOrNull() ?: 900)
        402 -> error("X API credits exhausted. Check the developer console.")
        400, 401, 403 -> error("X denied access. Check the client ID, redirect URI and permissions, then reconnect.")
        in 500..599 -> throw IOException("X unavailable")
    }
    check(response.isSuccessful) { "X returned HTTP " + response.code }
    JSONObject(response.body!!.string())
}

private fun tokens(client: String, grant: FormBody.Builder): JSONObject {
    val body = grant.add("client_id", client).build()
    return request(Request.Builder().url("https://api.x.com/2/oauth2/token").post(body).build())
}

private fun xGet(path: String, access: String) = request(Request.Builder().url("https://api.x.com/2/" + path)
    .header("Authorization", "Bearer " + access).build())

fun finishX(context: Context, uri: Uri) = synchronized(xLock) {
    val prefs = settings(context)
    val state = prefs.optString("xState")
    if (state.isEmpty() || uri.getQueryParameter("state") != state ||
        System.currentTimeMillis() - prefs.optLong("xStarted") !in 0..600_000L) return@synchronized
    saveSettings(context, JSONObject().put("xState", "").put("xVerifier", ""))
    val code = uri.getQueryParameter("code") ?: error("X authorization cancelled")
    val token = tokens(prefs.getString("xClientId"), FormBody.Builder().add("grant_type", "authorization_code")
        .add("code", code).add("redirect_uri", CALLBACK).add("code_verifier", prefs.getString("xVerifier")))
    val user = xGet("users/me", token.getString("access_token")).getJSONObject("data").getString("id")
    saveSettings(context, JSONObject().put("xRefresh", token.getString("refresh_token")).put("xUserId", user)
        .put("authError", "").put("importXError", "").put("importXAfter", 0))
}

fun disconnectX(context: Context) = synchronized(xLock) {
    saveSettings(context, JSONObject().put("xRefresh", "").put("xUserId", "").put("xAuto", false)
        .put("xVerifier", "").put("xState", "").put("importXError", "").put("authError", ""))
}

interface ImportSource {
    fun pull(budget: Int)
}

class XBookmarks(private val context: Context) : ImportSource {
    override fun pull(budget: Int) = synchronized(xLock) {
        val prefs = settings(context)
        val refresh = prefs.optString("xRefresh")
        if (refresh.isBlank() || (budget == 20 && !prefs.optBoolean("xAuto"))) return@synchronized
        val token = tokens(prefs.getString("xClientId"), FormBody.Builder().add("grant_type", "refresh_token")
            .add("refresh_token", refresh))
        if (token.has("refresh_token")) saveSettings(context, JSONObject().put("xRefresh", token.getString("refresh_token")))
        val access = token.getString("access_token")
        val db = library(context)
        var cursor = ""
        var remaining = budget
        // Only ask for references. Never persist API post bodies or send them to AI.
        while (remaining > 0) {
            val page = minOf(remaining, 20)
            val path = "users/" + prefs.getString("xUserId") + "/bookmarks?max_results=" + page +
                if (cursor.isEmpty()) "" else "&pagination_token=" + Uri.encode(cursor)
            val response = xGet(path, access)
            val data = response.optJSONArray("data") ?: break
            if (data.length() == 0) break
            for (i in 0 until data.length()) {
                val id = data.getJSONObject(i).getString("id")
                require(id.isNotEmpty() && id.all { it.isDigit() })
                db.capture("https://x.com/i/web/status/" + id, "", imported = true)
            }
            remaining -= data.length()
            cursor = response.optJSONObject("meta")?.optString("next_token").orEmpty()
            if (cursor.isEmpty()) break
        }
        changed()
        schedule(context)
    }
}
