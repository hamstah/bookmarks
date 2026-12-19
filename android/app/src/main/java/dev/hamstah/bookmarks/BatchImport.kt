package dev.hamstah.bookmarks

import android.content.Context
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

private const val FILE_LIMIT = 16 * 1024 * 1024
private const val MAX_MESSAGES = 50

// Only one preview can be open at a time. Neither payloads nor note bodies cross the
// JS bridge for file imports. Stale screens cannot commit another preview's rows.
private val pendingImport = AtomicReference<ImportPlan?>()

internal fun previewImport(context: Context, input: InputStream): String {
    val bytes = input.readNBytes(FILE_LIMIT + 1)
    require(bytes.size <= FILE_LIMIT) { "Split this export into UTF-8 files of at most 16 MiB." }
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        error("Choose a UTF-8 bookmark export, not a ZIP or binary file.")
    }
    return previewImport(library(context), text)
}

internal fun previewImport(db: Library, text: String): String {
    val plan = ImportPlan(db, parseImport(text.removePrefix("\uFEFF")))
    val result = plan.preview().toString()
    pendingImport.set(plan)
    return result
}

internal fun importPlan(token: String): ImportPlan = pendingImport.get()?.takeIf { it.token == token }
    ?: error("Import preview expired. Choose the file or paste the list again.")

internal fun cancelImport(token: String) {
    val plan = pendingImport.get() ?: return
    if (plan.token == token) pendingImport.compareAndSet(plan, null)
}

internal class ImportPlan(private val db: Library, private val data: ImportData) {
    val token = UUID.randomUUID().toString()
    val capturePages get() = data.capturePages
    private val folders = data.rows.mapTo(sortedSetOf()) { it.folder }
    private var selected: Set<String>? = null
    private val ready = BitSet(data.rows.size)
    private var skipped = 0

    private fun previewRow(index: Int, item: JSONObject): JSONObject {
        val row = JSONObject().put("index", index).put("title", item.optString("title").utf8Prefix(320))
        if (!item.optBoolean("note")) row.put("url", item.getString("url"))
        return row
    }

    @Synchronized fun preview(paths: Set<String> = folders): JSONObject {
        require((paths.isNotEmpty() || folders.isEmpty()) && folders.containsAll(paths)) { "Choose available folders." }
        selected = null
        ready.clear()
        val seen = HashMap<String, JSONObject>()
        var conflicts = 0
        val duplicates = JSONArray()
        var notes = 0
        var unread = 0
        val choices = JSONArray()
        for ((index, row) in data.rows.withIndex()) {
            val (item, path) = row
            if (path !in paths) continue
            val id = item.getString("id")
            val existing = seen.putIfAbsent(id, item) ?: db.importConflict(id)
            if (existing != null) {
                val changed = existing.optBoolean("deleted") ||
                    existing.optBoolean("unread") != item.optBoolean("unread") ||
                    listOf("title", "notes").any { item.optString(it).isNotBlank() && existing.optString(it) != item.optString(it) } ||
                    !existing.strings("tags").containsAll(item.strings("tags"))
                if (changed) conflicts++ else duplicates.put(previewRow(index, item))
                continue
            }
            // Use the source row, not the filtered list position. Changing folders can
            // change which copy of a duplicated URL is eligible, including its tags.
            ready.set(index)
            if (item.optBoolean("note")) notes++
            if (item.optBoolean("unread")) unread++
            choices.put(previewRow(index, item))
        }
        skipped = duplicates.length() + conflicts
        selected = paths
        return JSONObject().put("token", token).put("folders", JSONArray(folders))
            .put("items", choices)
            .put("duplicates", duplicates).put("conflicts", conflicts).put("failed", data.failures.size)
            .put("warnings", JSONArray(data.warnings.take(MAX_MESSAGES))).put("failures", JSONArray(data.failures.take(MAX_MESSAGES)))
            .put("notes", notes).put("unread", unread)
    }

    @Synchronized fun commit(paths: Set<String>, indices: List<Int>, commonTags: List<String>): JSONObject {
        check(paths == selected) { "Preview these folders before importing." }
        // The UI sends source order. Reject duplicates, stale and unchecked rows before writing.
        require(indices.isNotEmpty() && indices.indices.all { i ->
            val index = indices[i]
            index in data.rows.indices && ready[index] && (i == 0 || index > indices[i - 1])
        }) {
            "Select one or more items from this preview."
        }
        val tags = commonTags.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy(::searchKey)
        require(tags.size <= 256 && tags.all { it.length <= 255 && it.none(Char::isISOControl) }) {
            "Use up to 256 tags of 255 characters each."
        }
        val failures = data.failures.take(MAX_MESSAGES).toMutableList()
        var failed = data.failures.size
        var saved = 0
        // Bound each writer lock. After interruption the same file can safely be resumed.
        for (start in indices.indices step 100) {
            val batch = mutableListOf<JSONObject>()
            for (position in start until minOf(start + 100, indices.size)) {
                val index = indices[position]
                val item = data.rows[index].item
                if (tags.isNotEmpty()) {
                    val combined = (item.strings("tags") + tags).distinctBy(::searchKey)
                    if (combined.size > 256) {
                        failed++
                        if (failures.size < MAX_MESSAGES) failures.add("Import item ${index + 1}: more than 256 tags.")
                        continue
                    }
                    item.put("tags", JSONArray(combined))
                    item.normalizeLabels()
                }
                batch.add(item)
            }
            saved += db.importRows(batch, capturePages)
        }
        selected = null
        return JSONObject().put("saved", saved).put("skipped", skipped + indices.size - saved - (failed - data.failures.size))
            .put("failed", failed).put("failures", JSONArray(failures))
    }
}
