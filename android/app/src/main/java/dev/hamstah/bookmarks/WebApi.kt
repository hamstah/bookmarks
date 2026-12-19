package dev.hamstah.bookmarks

import android.content.Context
import android.os.SystemClock
import androidx.work.WorkManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

private val bookmarkKey = Regex("[0-9a-f]{64}")
private val detailFields = arrayOf("id", "version", "url", "title", "author", "summary", "text", "notes",
    "tags", "suggestions", "dismissed", "images", "noteImages", "savedAt", "altText", "links")
private const val MAX_SELECTION = 20_000

// Android's JSONObject getters coerce strings, numbers and even JSON null. Never let a
// malformed request become an edit, a different selection or an empty global selection.
internal fun text(value: Any?, name: String, limit: Int): String {
    require(value is String && value.length <= limit && value.codePoints().noneMatch { it == 0 || it in 0xd800..0xdfff }) {
        "Invalid $name (maximum $limit characters)."
    }
    return value
}

internal fun JSONObject.text(name: String, limit: Int) = text(opt(name), name, limit)
private fun JSONObject.flag(name: String) = requireNotNull(opt(name) as? Boolean) { "Invalid $name flag." }
private fun JSONObject.id() = text("id", 64).also { require(bookmarkKey.matches(it)) { "Invalid bookmark ID." } }
private fun JSONObject.version() = text("version", 128).also { require(it.isNotBlank()) { "Missing bookmark version." } }
internal fun JSONObject.array(name: String, limit: Int = MAX_SELECTION): JSONArray {
    val values = optJSONArray(name)
    require(values != null && values.length() <= limit) { "Expected up to $limit entries in $name." }
    return values
}

private fun index(value: Any?): Int {
    val number = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> -1L
    }
    require(number in 0L..Int.MAX_VALUE.toLong()) { "Invalid index." }
    return number.toInt()
}

private fun tag(value: Any?): String = text(value, "tag", 255).also {
    require(it.isNotBlank() && it.none(Char::isISOControl)) { "Enter a valid tag." }
}

private fun JSONObject.labelsForEdit(name: String): JSONArray = array(name, 256).also { labels ->
    for (i in 0 until labels.length()) tag(labels.opt(i))
}

/** Only editable fields cross into applyDraft. Both sides of the three-way merge must be
 * complete: falling back to the current value for a missing original can erase a phone edit. */
private fun JSONObject.draft(edit: Boolean): JSONObject {
    val item = requireNotNull(optJSONObject("item")) { "Missing bookmark." }
    val original = requireNotNull(item.optJSONObject("original")) { "Reopen the bookmark before editing." }
    fun fields(source: JSONObject): JSONObject {
        val result = JSONObject().put("title", source.text("title", 1024)).put("summary", source.text("summary", 4096))
            .put("tags", source.labelsForEdit("tags")).put("dismissed", source.labelsForEdit("dismissed"))
        if (edit) {
            result.put("notes", source.text("notes", 65536)).put("unread", source.flag("unread"))
                .put("suggestions", source.labelsForEdit("suggestions"))
            if (item.has("url")) result.put("url", source.text("url", 8192))
            if (item.has("noteImages")) {
                val hashes = source.array("noteImages", MAX_MERGED_IMAGES)
                hashes.noteImageIds()
                result.put("noteImages", hashes)
            }
        }
        return result
    }
    return fields(item).put("id", item.id()).put("version", item.version()).put("original", fields(original))
}

/** One per server, invoked only on authenticated request workers. Library owns all transactions. */
internal class WebApi private constructor(private val db: Library, private val context: Context?, private val now: () -> Long) {
    constructor(context: Context) : this(library(context), context.applicationContext, SystemClock::elapsedRealtimeNanos)
    constructor(db: Library, now: () -> Long = System::nanoTime) : this(db, null, now)

    private fun pictures(input: JSONObject) = if (input.has("noteImages"))
        input.array("noteImages", NOTE_IMAGE_LIMIT).noteImageIds() else emptyList()

    private data class Preview(val plan: ImportPlan, val expiresAt: Long)
    private val previews = linkedMapOf<Pair<String, String>, Preview>()

    fun reclaimPictures() {
        if (context != null) reclaimIfNeeded(context)
    }

    fun call(op: String, input: JSONObject, session: String? = null, extension: Boolean = false,
             uploads: CaptureUploads? = null): Any = when (op) {
        "list" -> list(input)
        "get" -> detail(input.id()) ?: JSONObject.NULL
        "tags" -> db.tagList()
        "mergeTargets" -> db.mergeTargets(tag(input.opt("tag")))
        "rendered" -> {
            val capture = BrowserCapture(input, uploads)
            require(extension || !capture.page.isXSite()) { "Capture X posts from the Chrome extension." }
            capture.save(db, context)
        }
        "save" -> {
            val url = input.text("url", 8192).trim()
            val description = input.text("description", 4096)
            val item = db.capture(url, if (description.isBlank()) url else "$description\n$url", unread = input.flag("unread"),
                notes = if (input.has("notes")) input.text("notes", 65536) else "", noteImages = pictures(input))
            publish(::schedule)
            item.getString("id")
        }
        "note" -> {
            val id = db.createNote(input.text("title", 1024), input.text("body", 65536), input.flag("unread"), pictures(input))
            publish { scheduleSync(it) }
            id
        }
        "edit" -> {
            val id = db.edit(input.draft(edit = true))
            publish(::schedule)
            id
        }
        "bulk" -> bulk(input)
        "suggest" -> suggestTags(checkNotNull(context) { "No local model available." }, input.draft(edit = false))
        "capture" -> {
            db.capturePage(input.id())
            publish { enqueue(it, "extract") }
            true
        }
        "captureMissing" -> db.captureMissing().also { count ->
            if (count > 0) publish { enqueue(it, "extract") }
        }
        "status" -> status().also {
            if (input.has("id")) it.put("readerVersion", db.displayVersion(input.id()).orEmpty())
        }
        "syncSnapshot" -> {
            val ids = input.array("ids", 200)
            for (i in 0 until ids.length()) require(bookmarkKey.matches(text(ids.opt(i), "id", 64))) { "Invalid bookmark ID." }
            if (connected()) db.syncSnapshot(ids.toString()) else JSONObject().put("pending", 0).put("synced", JSONObject())
        }
        "resolveJob" -> {
            val action = input.text("action", 5)
            db.resolveJob(input.text("queue", 19), index(input.opt("attempts")), action)
            transfersChanged()
            if (context != null && action == "retry") schedule(context)
            true
        }
        "retry" -> {
            db.retryDeferred()
            publish(::schedule)
            true
        }
        "sync", "importX" -> {
            val key = if (op == "sync") "dropboxRefresh" else "xRefresh"
            check(context != null && settings(context).optString(key).isNotBlank()) { "Connect the account on your phone first." }
            if (op == "sync") syncNow(context) else enqueue(context, op)
            true
        }
        "preview", "folders", "commit", "cancel" -> batch(op, input, checkNotNull(session))
        else -> throw IllegalArgumentException("Unknown operation.")
    }

    private inline fun publish(scheduleWork: (Context) -> Unit) {
        changed()
        if (context != null) scheduleWork(context)
    }

    private fun connected() = context != null && settings(context).optString("dropboxRefresh").isNotBlank()

    private fun list(input: JSONObject): JSONObject {
        val known = if (input.has("known")) {
            val versions = input.optJSONObject("known")
            require(versions != null && versions.length() <= 5000) { "Invalid list window." }
            for (id in versions.keys()) {
                require(bookmarkKey.matches(id)) { "Invalid bookmark ID." }
                text(versions.opt(id), "version", 128)
            }
            versions
        } else null
        val limit = if (input.has("limit")) index(input.opt("limit")).also {
            require(known != null && it in 1..5000) { "Invalid list window." }
        } else null
        val page = db.list(input.text("query", 2048), input.text("cursor", MAX_CURSOR), known, limit)
        val rows = page.getJSONArray("rows")
        if (rows.length() > 0 && connected()) {
            val ids = JSONArray()
            for (i in 0 until rows.length()) ids.put(rows.getJSONObject(i).getString("id"))
            val synced = db.syncSnapshot(ids.toString()).getJSONObject("synced")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                row.put("synced", synced.optBoolean(row.getString("id")))
            }
        }
        return page
    }

    private fun detail(id: String): JSONObject? {
        val item = db.getForDisplay(id) ?: return null
        if (item.getJSONArray("suggestions").length() > 0) item.normalizeLabels()
        val result = JSONObject().put("canCapture", item.canCapturePage())
            .put("note", item.optBoolean("note")).put("unread", item.optBoolean("unread"))
        for (field in detailFields) result.put(field, item.opt(field))
        if (!result.has("noteImages")) result.put("noteImages", JSONArray())
        result.addRenderer()
        if (connected()) {
            val key = item.getString("id") // The requested ID may be an alias.
            val synced = db.syncSnapshot(JSONArray().put(key).toString()).getJSONObject("synced")
            result.put("synced", synced.optBoolean(key))
        }
        return result
    }

    private fun bulk(input: JSONObject): Int {
        val action = input.text("action", 16)
        val label = when (action) {
            "renameTag", "mergeTag", "deleteTag", "addTag", "removeTag" -> tag(input.opt("tag"))
            "approve", "dismiss", "unread", "read", "delete" -> ""
            else -> throw IllegalArgumentException("Unknown bulk action.")
        }
        val replacement = if (action == "renameTag" || action == "mergeTag") tag(input.opt("replacement")) else ""
        val rows = input.array("selection")
        for (i in 0 until rows.length()) {
            val row = requireNotNull(rows.optJSONObject(i)) { "Invalid selection." }
            row.id()
            row.version()
        }
        val count = db.bulk(action, rows, label, replacement)
        if (count > 0) publish(::schedule)
        return count
    }

    // Tabs can share a cookie. Serialize filtering, cancellation and consumption of
    // each preview, and bound retained imports across the entire server.
    @Synchronized private fun batch(op: String, input: JSONObject, session: String): Any {
        val time = now()
        previews.values.removeAll { time - it.expiresAt >= 0 }
        if (op == "preview") {
            // Allow two tabs per session. At capacity replace only this session's oldest plan.
            val oldest = previews.keys.firstOrNull { it.first == session }
            val full = previews.size >= 4
            check(!full || oldest != null) { "Import previews are full. Close another preview or try again later." }
            val replace = oldest != null && (full || previews.keys.count { it.first == session } >= 2)
            val plan = ImportPlan(db, parseImport(input.text("text", 16 * 1024 * 1024)))
            return plan.preview().also {
                if (replace) previews.remove(oldest)
                previews[session to plan.token] = Preview(plan, now() + TimeUnit.MINUTES.toNanos(15))
            }
        }
        val key = session to input.text("token", 36)
        if (op == "cancel") {
            previews.remove(key)
            return true
        }
        val plan = checkNotNull(previews[key]?.plan) { "Import preview expired. Preview the list again." }
        val folders = input.array("folders")
        val paths = buildSet {
            for (i in 0 until folders.length()) add(requireNotNull(folders.opt(i) as? String) { "Invalid folder." })
        }
        if (op == "folders") return plan.preview(paths)
        val rows = input.array("selection")
        val tags = input.array("tags", 256)
        val outcome = plan.commit(paths, List(rows.length()) { index(rows.opt(it)) }, List(tags.length()) { tag(tags.opt(it)) })
        previews.remove(key)
        if (outcome.getInt("saved") > 0) publish {
            if (plan.capturePages) enqueue(it, "extract")
            scheduleSync(it)
        }
        return outcome
    }

    private fun status(): JSONObject {
        val prefs = context?.let(::settings) ?: JSONObject()
        val connected = prefs.optString("dropboxRefresh").isNotBlank()
        return JSONObject().put("dropboxConnected", connected).put("syncPending", if (connected) db.pendingSync() else 0)
            .put("syncLast", prefs.optLong("syncLast")).put("syncError", prefs.optString("syncError"))
            .put("syncAfter", prefs.optLong("syncAfter"))
            .withSyncWork(if (connected && context != null) WorkManager.getInstance(context).getWorkInfos(syncQuery()).get() else emptyList())
            .put("processing", db.processing(prefs.optLong("extractAfter"), prefs.optLong("enrichAfter")))
            .put("canSuggest", File(prefs.optString("modelPath")).isFile)
            .put("xConnected", prefs.optString("xRefresh").isNotBlank())
    }
}
