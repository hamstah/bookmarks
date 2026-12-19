package dev.hamstah.bookmarks

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.sqlite.SQLiteException
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.HttpUrl
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val BLOCKED = "Only public HTTPS pages outside X can be opened here."
private const val RETURN = "Sign in if needed, then return to the bookmark or tap Retry page."

internal fun browserSnapshot(result: String?, page: String): JSONObject {
    require(result != null && result.length <= 2 * 1024 * 1024) { "Could not read the page. Retry page and try again." }
    // Page scripts can replace JSON.stringify. Use the same bounded parser as the extension upload.
    val data = JsonReader(StringReader(result)).use {
        it.strictness = Strictness.STRICT
        require(it.peek() == JsonToken.STRING) { "No article found. Finish signing in and wait for the page to load." }
        it.nextString().also { _ -> require(it.peek() == JsonToken.END_DOCUMENT) { "Invalid page data." } }
    }
    return JsonReader(StringReader(data)).use { it.payload() }.also {
        require(it.opt("url") == page) { "The page changed. Return to the bookmark and try again." }
    }
}

private fun CaptureResponse.resource() = WebResourceResponse(mime, charset, status, reason, headers, body)

class CaptureActivity : Activity() {
    private val requestedId by lazy { intent.getStringExtra("id").orEmpty() }
    private lateinit var script: String
    private lateinit var frame: FrameLayout
    private lateinit var origin: TextView
    private lateinit var status: TextView
    private lateinit var back: Button
    private lateinit var retry: Button
    private lateinit var save: Button
    private lateinit var next: Button
    private var after = 0L
    private var bookmark: String? = null
    private var job = 0L
    private var busy = false
    private var page: Page? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!intent.hasExtra("id")) return finish()
        val pad = (12 * resources.displayMetrics.density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.paper))
        }
        fun label() = TextView(this).apply {
            setTextColor(getColor(R.color.ink))
            setPadding(pad, pad / 2, pad, pad / 2)
            layout.addView(this, MATCH_PARENT, WRAP_CONTENT)
        }
        fun row() = LinearLayout(this).also { layout.addView(it, MATCH_PARENT, WRAP_CONTENT) }
        fun LinearLayout.action(title: String, onTap: () -> Unit) = Button(this@CaptureActivity, null, android.R.attr.borderlessButtonStyle).apply {
            text = title
            isAllCaps = false
            typeface = Typeface.MONOSPACE
            setTextColor(getColor(R.color.signal))
            setPadding(0, 0, 0, 0)
            filterTouchesWhenObscured = true
            setOnClickListener { onTap() }
            this@action.addView(this, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        row().apply {
            action("Close") { finish() }
            back = action("Back") { goBack() }
            retry = action("Retry page") { open(after) }
        }
        origin = label().apply { typeface = Typeface.MONOSPACE; textDirection = View.TEXT_DIRECTION_LTR }
        frame = FrameLayout(this)
        layout.addView(frame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        status = label().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val actions = row().apply {
            save = action("Save content") { page?.capture() }.apply {
                setBackgroundColor(getColor(R.color.signal))
                setTextColor(getColor(R.color.paper))
            }
            next = action("Capture next") { open(job) }
            if (requestedId.isNotEmpty()) next.visibility = View.GONE
        }
        layout.setOnApplyWindowInsetsListener { view, insets ->
            val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
            actions.visibility = if (insets.isVisible(WindowInsets.Type.ime())) View.GONE else View.VISIBLE
            status.visibility = actions.visibility
            WindowInsets.CONSUMED
        }
        setContentView(layout)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        // Worker network requests bypass WebViewClient and can outlive the activity.
        ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
            blockNetworkLoads = true
            allowContentAccess = false
            allowFileAccess = false
        }
        open(state?.getLong("after") ?: 0L, state?.getString("bookmark"), state?.getLong("job") ?: 0L)
    }

    private fun goBack() {
        val view = page?.web
        if (!busy && view != null && view.canGoBack()) view.goBack() else finish()
    }

    private fun update(message: String, canRetry: Boolean = true) {
        fun Button.enable(enabled: Boolean) {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
        }
        status.text = message
        back.enable(!busy && page?.web?.canGoBack() == true)
        save.enable(!busy && page?.canSave() == true)
        next.enable(!busy && job > after)
        retry.enable(!busy && canRetry)
    }

    private fun discard() {
        val current = page ?: return
        page = null
        frame.removeView(current.web)
        current.destroy()
        origin.text = ""
    }

    private fun open(cursor: Long, restored: String? = null, expectedJob: Long = 0L) {
        discard()
        after = cursor
        bookmark = restored
        job = if (restored == null) cursor else expectedJob
        busy = true
        update("Opening bookmark…")
        transfers.execute {
            fun failed(message: String) = runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                update(message)
            }
            val selected = restored ?: requestedId
            val item = try {
                if (!::script.isInitialized) script = Runtime.current.open("capture.js").bufferedReader().use { it.readText() }
                val db = library(applicationContext)
                if (selected.isEmpty()) db.nextBrowserCapture(cursor) else db.browserCapture(selected)
            } catch (_: SQLiteException) {
                return@execute failed("Couldn't read the library. Tap Retry page.")
            } catch (_: IOException) {
                return@execute failed("Couldn't load the capture script. Check the app installation.")
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                busy = false
                if (selected.isEmpty() && item == null) {
                    update(if (cursor == 0L) "No pages waiting for capture." else "End of this pass. Skipped pages stay queued.", false)
                    return@runOnUiThread
                }
                if (item == null || item.optBoolean("deleted") || !item.canCapturePage()) {
                    return@runOnUiThread update("This bookmark is no longer available for capture.")
                }
                if (restored != null && item.optLong("_job") != expectedJob) {
                    return@runOnUiThread update("The capture job changed. Open the page again.", requestedId.isNotEmpty())
                }
                val id = item.getString("id")
                bookmark = id
                job = item.optLong("_job")
                val target = browserUrl(item.getString("url")) ?: return@runOnUiThread update(BLOCKED)
                val current = Page(id, job, target)
                page = current
                frame.addView(current.web, MATCH_PARENT, MATCH_PARENT)
                update("Loading page…")
                current.web.loadUrl(target.toString())
            }
        }
    }

    private inner class Page(val bookmarkId: String, val queue: Long, val target: HttpUrl) : WebViewClient() {
        private val cookies = CookieManager.getInstance()
        private val proxy = CaptureProxy(cookies::getCookie, cookies::setCookie)
        private val navigation = AtomicLong()
        private val redirected = AtomicReference<CaptureResponse?>()
        @Volatile private var site = target
        @SuppressLint("SetJavaScriptEnabled")
        val web = WebView(this@CaptureActivity).apply {
            visibility = View.INVISIBLE
            settings.apply {
                allowContentAccess = false
                allowFileAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setGeolocationEnabled(false)
                safeBrowsingEnabled = true
                javaScriptEnabled = true
                domStorageEnabled = true
            }
            cookies.setAcceptThirdPartyCookies(this, false)
            webViewClient = this@Page
        }
        private var address: String? = null
        private var failure: String? = null
        private var revision = 0L
        private var reading = false

        // Closing an unread OkHttp body may drain the socket. Never do that on the UI thread.
        private fun release(response: CaptureResponse) {
            transfers.execute { response.body?.close() }
        }

        fun destroy() {
            redirected.getAndSet(null)?.let(::release)
            web.destroy()
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = browserUrl(request.url.toString())
            if (url != null && !request.isRedirect) return false
            // Chromium can follow a native form submission without intercepting the next GET.
            if (url != null && request.isForMainFrame && request.method == "GET") view.loadUrl(url.toString())
            else if (request.isForMainFrame && page === this && !busy) update(BLOCKED)
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val value = request.url.toString()
            val main = request.isForMainFrame
            val stamp = if (main) navigation.incrementAndGet() else 0L
            if (main) redirected.getAndSet(null)?.let { pending ->
                if (request.method == "GET" && pending.redirect == browserUrl(value)) return pending.resource()
                pending.body?.close()
            }
            val response = proxy.intercept(value, request.method, request.requestHeaders, main, site) ?: return null
            val destination = response.redirect ?: return response.resource()
            // WebResourceResponse rejects 3xx. Commit under the final origin, handing the
            // exact stream to the next main-frame request rather than issuing a second GET.
            runOnUiThread {
                if (page !== this || stamp != navigation.get()) release(response) else {
                    redirected.set(response)
                    web.loadUrl(destination.toString())
                }
            }
            return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), null)
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (page !== this) return
            revision++
            reading = false
            failure = null
            address = null
            web.visibility = View.INVISIBLE
            origin.text = ""
            val current = browserUrl(url)
            if (current == null) {
                discard()
                if (!busy) update(BLOCKED)
            } else {
                site = current
                if (!busy) update("Loading page…")
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String) = display(url)
        override fun onPageFinished(view: WebView, url: String) = display(url)
        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (address != null) display(url) // Same-document history changes don't start a new load.
        }

        private fun display(value: String) {
            if (page !== this || value == address || value != web.url || redirected.get() != null) return
            val url = browserUrl(value)
            if (url == null) {
                discard()
                if (!busy) update(BLOCKED)
                return
            }
            address = value
            site = url
            reading = false
            revision++
            val absolute = url.toString()
            origin.text = absolute.substring(0, absolute.indexOf('/', "https://".length))
            web.visibility = View.VISIBLE
            if (!busy) update(failure ?: if (canSave()) "Sign in if needed. Saved content follows your sync and AI settings." else RETURN)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame || page !== this) return
            discard()
            if (!busy) update("Couldn't open a secure page. Check your connection and retry.")
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!request.isForMainFrame || page !== this) return
            val message = "HTTP ${response.statusCode}. Sign in if possible, then tap Retry page."
            failure = message
            if (!busy) update(message)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (page === this) {
                discard()
                if (!busy) update("The browser stopped. Tap Retry page.")
            }
            return true
        }

        fun canSave() = !reading && failure == null && web.visibility == View.VISIBLE && address != null &&
            address == web.url && sameCapturePage(target, site)

        fun capture() {
            if (busy || !canSave()) return
            val before = address ?: return
            val stamp = revision
            reading = true
            update("Reading page…")
            web.evaluateJavascript(script) { result ->
                if (page !== this || stamp != revision || isFinishing || isDestroyed) return@evaluateJavascript
                reading = false
                if (web.url != before || !canSave()) return@evaluateJavascript update(RETURN)
                busy = true
                update("Saving content…")
                transfers.execute {
                    val error = try {
                        val capture = BrowserCapture(browserSnapshot(result, before))
                        capture.save(library(applicationContext), applicationContext, bookmarkId, queue, proxy)
                        null
                    } catch (_: JSONException) {
                        "Couldn't read this page. Retry page and try again."
                    } catch (_: com.google.gson.stream.MalformedJsonException) {
                        "Couldn't read this page. Retry page and try again."
                    } catch (e: IllegalArgumentException) {
                        e.message ?: "This page can't be saved."
                    } catch (e: IllegalStateException) {
                        e.message ?: "The bookmark changed. Retry page and try again."
                    } catch (_: IOException) {
                        "Couldn't write content. Check storage and retry."
                    } catch (_: SQLiteException) {
                        "Couldn't write to the library. Check storage and retry."
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        busy = false
                        if (error == null) {
                            discard()
                            if (requestedId.isEmpty()) update("Saved. Tap Capture next to continue.", false)
                            else {
                                Toast.makeText(this@CaptureActivity, "Content saved", Toast.LENGTH_SHORT).show()
                                finish()
                            }
                        } else update(error)
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong("after", after)
        outState.putString("bookmark", bookmark)
        outState.putLong("job", job)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        page?.web?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        page?.web?.onResume()
    }

    override fun onDestroy() {
        discard()
        super.onDestroy()
    }
}
