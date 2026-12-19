package dev.hamstah.bookmarks

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import com.dropbox.core.android.Auth
import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.bridge.Promise
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint.fabricEnabled
import com.facebook.react.defaults.DefaultReactActivityDelegate
import expo.modules.ReactActivityDelegateWrapper
import org.json.JSONObject

internal fun stageNotePictures(context: Context, clip: ClipData?, single: Uri? = null): String {
    val count = clip?.itemCount ?: 1
    require(count <= NOTE_IMAGE_LIMIT) { "Choose up to $NOTE_IMAGE_LIMIT pictures." }
    val previews = JSONObject()
    for (i in 0 until count) {
        val uri = clip?.getItemAt(i)?.uri ?: single ?: continue
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Choose a picture from Files or Photos." }
        val file = requireNotNull(context.contentResolver.openInputStream(uri)) { "Couldn't open the picture." }
            .use { stageNoteImage(context, it) }
        previews.put(file.name, Uri.fromFile(file).toString())
    }
    require(previews.length() > 0) { "No picture found." }
    return previews.toString()
}

class MainActivity : ReactActivity() {
    override fun getMainComponentName() = "main"
    override fun createReactActivityDelegate(): ReactActivityDelegate = ReactActivityDelegateWrapper(
        this, BuildConfig.IS_NEW_ARCHITECTURE_ENABLED,
        DefaultReactActivityDelegate(this, mainComponentName, fabricEnabled)
    )
    private var waitingForDropbox = false
    private var transfer: Pair<String, Promise>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val (operation, promise) = transfer ?: return@registerForActivityResult
        transfer = null
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            promise.reject("CANCELLED", "Cancelled")
        } else transfers.execute {
            promise.complete {
                if (operation == "pickNoteImages") return@complete stageNotePictures(applicationContext, data.clipData, data.data)
                val uri = requireNotNull(data.data) { "No document selected." }
                when (operation) {
                    "import" -> return@complete requireNotNull(contentResolver.openInputStream(uri)).use {
                        previewImport(applicationContext, it)
                    }
                    "export" -> synchronized(syncLock) {
                        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Choose a destination in Files." }
                        requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { Backup(this).exportTo(it) }
                    }
                    "restore" -> synchronized(syncLock) {
                        requireNotNull(contentResolver.openInputStream(uri)).use { Backup(this).importFrom(it) }
                    }
                    "pickModel" -> copyModel(uri)
                }
                schedule(applicationContext)
                changed()
                null
            }
        }
    }

    private fun copyModel(uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Choose a model from Files." }
        withModelImport(filesDir) { temp ->
            requireNotNull(contentResolver.openInputStream(uri)).use { copyPickedModel(it, temp) }
            installModel(this, temp)
        }
    }

    fun select(name: String, promise: Promise) {
        check(transfer == null) { "Another transfer is in progress" }
        val export = name == "export"
        val request = Intent(if (export) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType(if (export) "application/zip" else "*/*")
        if (export) request.putExtra(Intent.EXTRA_TITLE, "bookmarks.zip")
        if (name == "pickNoteImages") request.setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        picker.launch(request)
        transfer = name to promise
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        waitingForDropbox = savedInstanceState?.getBoolean("dropbox") == true
        handle(intent)
        transfers.execute { schedule(applicationContext) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("dropbox", waitingForDropbox)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
        changed()
    }

    private fun handle(intent: Intent) {
        val uri = intent.data ?: return
        if (uri.scheme != "dev.hamstah.bookmarks" || uri.host != "oauth" || uri.path != "/x") return
        intent.data = null
        transfers.execute {
            try {
                finishX(applicationContext, uri)
                changed()
            } catch (e: Exception) {
                problem(applicationContext, "auth", "Couldn't connect X. Check permissions, credit and network, then retry.")
            }
        }
    }

    fun authorizeDropbox() {
        startDropbox()
        waitingForDropbox = true
    }

    override fun onResume() {
        super.onResume()
        if (waitingForDropbox) {
            waitingForDropbox = false
            val refresh = Auth.getDbxCredential()?.refreshToken
            val accountId = Auth.getUid()
            if (!refresh.isNullOrEmpty()) transfers.execute {
                try {
                    connectDropbox(applicationContext, refresh, accountId)
                } catch (e: java.io.IOException) {
                    problem(applicationContext, "auth", syncFailure(e))
                } catch (_: IllegalStateException) {
                    problem(applicationContext, "auth", "Couldn't verify the Dropbox account. Reconnect and try again.")
                }
            }
        } else transfers.execute { scheduleSync(applicationContext, foreground = true) }
    }
}
