package dev.hamstah.bookmarks

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.facebook.react.BaseReactPackage
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.module.model.ReactModuleInfo
import com.facebook.react.module.model.ReactModuleInfoProvider
import com.facebook.react.uimanager.ViewManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference

private const val NAME = "Bookmarks"
internal val mediaHash = Regex("[0-9a-f]{64}")
private var bridge = WeakReference<ReactApplicationContext>(null)

fun changed() {
    WebEvents.publish(library = true)
    bridge.get()?.let { if (it.hasActiveReactInstance()) it.emitDeviceEvent("libraryChanged", null) }
}

internal fun webChanged() = transfersChanged("web")

internal fun transfersChanged(kind: String? = null) {
    if (kind == null) WebEvents.publish(library = false)
    bridge.get()?.let { if (it.hasActiveReactInstance()) it.emitDeviceEvent("transfersChanged", kind) }
}

class BookmarksPackage : BaseReactPackage() {
    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> =
        listOf(BookmarkEmbedManager(), BookmarkPictureManager())
    override fun getModule(name: String, reactContext: ReactApplicationContext) =
        if (name == NAME) BookmarksModule(reactContext) else null
    override fun getReactModuleInfoProvider() = ReactModuleInfoProvider {
        mapOf(NAME to ReactModuleInfo(NAME, BookmarksModule::class.java.name, false, false, false, true))
    }
}

fun Promise.complete(block: () -> Any?) {
    try {
        resolve(block())
    } catch (e: Exception) {
        val message = when (e) {
            is IOException -> "Couldn't read or write data. Check storage and file access."
            is IllegalArgumentException, is IllegalStateException -> e.message
            else -> "Couldn't complete this action. Check the input and try again."
        }
        reject("BOOKMARKS", message)
    }
}

internal inline fun JSONObject.displayImages(uri: (String) -> String?) {
    val images = optJSONArray("images") ?: return
    // Keep unavailable pictures in place so the following descriptions still line up.
    for (i in 0 until images.length()) images.put(i, uri(images.getString(i)).orEmpty())
}

class BookmarksModule(private val context: ReactApplicationContext) : NativeBookmarksSpec(context) {
    private val status = TransferStatus(context, ::transfersChanged)

    init {
        bridge = WeakReference(context)
        context.runOnUiQueueThread { status.start() }
    }

    override fun invalidate() {
        context.runOnUiQueueThread { status.stop() }
        super.invalidate()
    }
    override fun getName() = NAME
    private val db get() = library(context)
    private fun background(promise: Promise, block: () -> Any?) = libraryThread.execute { promise.complete(block) }
    private fun activity(promise: Promise, block: MainActivity.() -> Unit) {
        context.runOnUiQueueThread {
            promise.complete { checkNotNull(context.currentActivity as? MainActivity).block(); null }
        }
    }

    private fun imageUri(dir: File, hash: String): String? {
        if (!mediaHash.matches(hash)) return null
        val file = File(dir, hash)
        return if (file.isFile) Uri.fromFile(file).toString() else null
    }

    private val media by lazy { mediaDir(context) }

    override fun list(query: String, cursor: String, promise: Promise) = background(promise) {
        val page = db.list(query, cursor)
        val rows = page.getJSONArray("rows")
        for (i in 0 until rows.length()) rows.getJSONObject(i).displayImages { imageUri(media, it) }
        page.toString()
    }

    override fun get(id: String, promise: Promise) = background(promise) {
        db.getForDisplay(id)?.let { item ->
            // Older backups may contain spelling variants of a confirmed or dismissed tag.
            if (item.getJSONArray("suggestions").length() > 0) item.normalizeLabels()
            item.put("canCapture", item.canCapturePage())
            item.addRenderer()
            item.optJSONArray("noteImages")?.let { hashes ->
                val previews = JSONObject()
                for (i in 0 until hashes.length()) {
                    val hash = hashes.getString(i)
                    imageUri(media, hash)?.let { previews.put(hash, it) }
                }
                item.put("noteImageUris", previews)
            }
            item.displayImages { imageUri(media, it) }
            item.toString()
        } ?: "null"
    }

    override fun tagKey(label: String) = suggestionKey(label)

    override fun suggestTags(draft: String, promise: Promise) = transfers.execute {
        promise.complete { suggestTags(context, JSONObject(draft)).toString() }
    }

    override fun tagList(promise: Promise) = background(promise) { db.tagList().toString() }

    override fun mergeTargets(tag: String, promise: Promise) = background(promise) { db.mergeTargets(tag).toString() }

    override fun bulk(action: String, selection: String, tag: String, replacement: String, promise: Promise) = background(promise) {
        val count = db.bulk(action, JSONArray(selection), tag, replacement)
        if (count > 0) {
            WebEvents.publish(library = true)
            schedule(context)
        }
        count
    }

    override fun takeImport(promise: Promise) = promise.resolve(importRequest.getAndSet(null))

    private fun select(name: String, promise: Promise) {
        context.runOnUiQueueThread {
            try {
                checkNotNull(context.currentActivity as? MainActivity).select(name, promise)
            } catch (e: Exception) { promise.reject("PICKER", "Couldn't open the document picker") }
        }
    }

    override fun pickImport(promise: Promise) = select("import", promise)
    override fun pickNoteImages(promise: Promise) = select("pickNoteImages", promise)

    override fun pasteNoteImages(promise: Promise) {
        context.runOnUiQueueThread {
            val clip = try {
                context.currentActivity?.takeIf { it.hasWindowFocus() }
                    ?.getSystemService(ClipboardManager::class.java)?.primaryClip
            } catch (_: SecurityException) {
                promise.reject("CLIPBOARD", "Couldn't read the clipboard.")
                return@runOnUiQueueThread
            }
            if (clip == null) promise.reject("CLIPBOARD", "No picture on the clipboard.")
            else transfers.execute { promise.complete { stageNotePictures(context, clip) } }
        }
    }

    override fun previewImport(text: String, promise: Promise) = transfers.execute {
        promise.complete { previewImport(db, text) }
    }

    private fun paths(json: String): Set<String> {
        val array = JSONArray(json)
        return buildSet { for (i in 0 until array.length()) add(array.getString(i)) }
    }

    override fun importFolders(token: String, folders: String, promise: Promise) = transfers.execute {
        promise.complete { importPlan(token).preview(paths(folders)).toString() }
    }

    override fun commitImport(token: String, folders: String, selection: String, tags: String, promise: Promise) = transfers.execute {
        promise.complete {
            val rows = JSONArray(selection)
            val values = JSONArray(tags)
            val plan = importPlan(token)
            val result = plan.commit(paths(folders), List(rows.length()) { rows.getInt(it) },
                List(values.length()) { values.getString(it) })
            cancelImport(token)
            if (result.getInt("saved") > 0) {
                changed()
                if (plan.capturePages) enqueue(context, "extract")
                scheduleSync(context)
            }
            result.toString()
        }
    }

    override fun cancelImport(token: String, promise: Promise) {
        cancelImport(token)
        promise.resolve(null)
    }

    override fun capturePage(id: String, promise: Promise) = background(promise) {
        db.capturePage(id)
        transfersChanged()
        enqueue(context, "extract")
        null
    }

    override fun captureMissing(promise: Promise) = background(promise) {
        val count = db.captureMissing()
        if (count > 0) {
            transfersChanged()
            enqueue(context, "extract")
        }
        count
    }

    override fun createNote(title: String, body: String, unread: Boolean, noteImages: String, promise: Promise) = background(promise) {
        val id = db.createNote(title, body, unread, JSONArray(noteImages).noteImageIds())
        WebEvents.publish(library = true)
        scheduleSync(context)
        id
    }

    override fun save(url: String, description: String, unread: Boolean, notes: String, noteImages: String, promise: Promise) = background(promise) {
        val item = db.capture(url.trim(), if (description.isBlank()) url else "$description\n$url", unread = unread,
            notes = notes, noteImages = JSONArray(noteImages).noteImageIds())
        WebEvents.publish(library = true)
        schedule(context)
        item.getString("id")
    }

    override fun edit(item: String, promise: Promise) = background(promise) {
        val id = db.edit(JSONObject(item))
        WebEvents.publish(library = true)
        schedule(context)
        id
    }

    override fun remove(id: String, promise: Promise) = background(promise) {
        db.delete(id)
        WebEvents.publish(library = true)
        schedule(context)
        null
    }

    override fun takeEdit(promise: Promise) = promise.resolve(editRequest.getAndSet(null))

    override fun activateRuntime(paths: String) = Runtime.activate(paths)
    override fun installedVersion() = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    private fun apkTask(promise: Promise, block: () -> Any?) {
        if (!submitApkTask(block) { result -> promise.complete { result.getOrThrow() } }) {
            promise.reject("BOOKMARKS", "An app update is already in progress.")
        }
    }
    override fun checkApk(promise: Promise) = apkTask(promise) { checkApk(context) }
    override fun downloadApk(manifest: String, promise: Promise) = apkTask(promise) {
        downloadApk(context, manifest)
        null
    }
    override fun installApk(promise: Promise) {
        context.runOnUiQueueThread {
            promise.complete { checkNotNull(context.currentActivity).installApk() }
        }
    }
    override fun syncSnapshot(ids: String, promise: Promise) = background(promise) {
        if (settings(context).optString("dropboxRefresh").isBlank()) null else db.syncSnapshot(ids).toString()
    }

    override fun settings(promise: Promise) = background(promise) {
        val prefs = settings(context)
        val web = WifiHost.status()
            .put("hostname", prefs.optString("webHostname", "bookmarks-phone"))
            .put("hasPassword", prefs.optString("webVerifier").isNotEmpty())
            .put("chromePaired", prefs.optString("chromeDigest").isNotEmpty())
        publicSettings(prefs).withSyncWork(status.syncWork).put("modelStatus", status.modelStatus)
            .put("web", web)
            .put("syncPending", if (prefs.optString("dropboxRefresh").isBlank()) 0 else db.pendingSync())
            .put("processing", db.processing(prefs.optLong("extractAfter"), prefs.optLong("enrichAfter"))).toString()
    }
    override fun reserveWebLogin(promise: Promise) = background(promise) { WifiHost.reserveLogin() }

    override fun startWeb(hostname: String, password: String, promise: Promise) {
        // Bind the tap to this network, before the transfer queue and password derivation.
        val link = WifiHost.currentWifi(context)
        transfers.execute {
            promise.complete {
                val host = webHostname(hostname)
                val verifier = if (password.isEmpty()) settings(context).optString("webVerifier") else webVerifier(password)
                require(verifier.isNotEmpty()) { "Set a password before starting web access." }
                WifiHost.start(context, link, host, verifier, password.isNotEmpty())
                null
            }
        }
    }

    override fun configure(patch: String, promise: Promise) = background(promise) {
        configureSettings(context, JSONObject(patch))
        transfersChanged()
        null
    }
    override fun open(url: String, promise: Promise) = activity(promise) { openPage(url) }
    override fun openPicture(uri: String, promise: Promise) = transfers.execute {
        promise.complete {
            val hash = requireNotNull(uri.toUri().lastPathSegment?.takeIf(mediaHash::matches))
            val original = File(media, hash)
            check(original.isFile) { "Picture no longer available." }
            val type = original.imageType()
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: type.substringAfter('/')
            val content = FileProvider.getUriForFile(context, "${context.packageName}.pictures", original, "$hash.$extension")
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(content, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            checkNotNull(context.currentActivity).startActivity(Intent.createChooser(view, null))
            null
        }
    }
    override fun captureInBrowser(id: String, promise: Promise) = activity(promise) {
        startActivity(Intent(this, CaptureActivity::class.java).putExtra("id", id))
    }
    override fun share(url: String, promise: Promise) = activity(promise) {
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        startActivity(Intent.createChooser(share, null))
    }

    override fun resolveJob(queue: String, attempts: Double, action: String, promise: Promise) = background(promise) {
        db.resolveJob(queue, attempts.toInt(), action)
        transfersChanged()
        if (action == "retry") schedule(context)
        null
    }

    override fun action(name: String, promise: Promise) {
        when (name) {
            "export", "restore", "pickModel" -> select(name, promise)
            "connectDropbox" -> activity(promise) { authorizeDropbox() }
            "connectX" -> transfers.execute {
                val url = try { xLogin(context) } catch (e: Exception) {
                    promise.reject("AUTH", "Check your X client ID and try again")
                    return@execute
                }
                activity(promise) { openPage(url) }
            }
            else -> transfers.execute {
                promise.complete {
                    if (name.startsWith("confirmWeb:")) WifiHost.confirm(name.substringAfter(':'))
                    else when (name) {
                        "downloadGemma" -> GemmaDownload.start(context)
                        "cancelGemma" -> GemmaDownload.cancel(context)
                        "stopWeb" -> WifiHost.stop()
                        "pairChrome" -> checkNotNull(WifiHost.runningClipper()) { "Start web access to pair Chrome." }.generate()
                        "revokeChrome" -> (WifiHost.runningClipper() ?: phoneClipper(context)).revoke()
                        "forgetWebPassword" -> {
                            check(WifiHost.status().getString("state") in setOf("off", "error")) { "Stop web access first." }
                            saveSettings(context, JSONObject().put("webVerifier", JSONObject.NULL).put("chromeDigest", JSONObject.NULL))
                        }
                        "disconnectDropbox" -> connectDropbox(context, "")
                        "disconnectX" -> disconnectX(context)
                        "sync" -> syncNow(context)
                        "importX" -> enqueue(context, name)
                        "retry" -> {
                            db.retryDeferred()
                            transfersChanged()
                            schedule(context)
                        }
                        else -> error("Unknown action")
                    }
                    null
                }
            }
        }
    }
}
