package dev.hamstah.bookmarks

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import com.facebook.react.bridge.LifecycleEventListener
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.annotations.ReactProp
import com.facebook.react.viewmanagers.BookmarkEmbedManagerDelegate
import com.facebook.react.viewmanagers.BookmarkEmbedManagerInterface

internal class BookmarkEmbedManager : SimpleViewManager<BookmarkEmbed>(), BookmarkEmbedManagerInterface<BookmarkEmbed> {
    private val viewDelegate = BookmarkEmbedManagerDelegate(this)
    override fun getDelegate() = viewDelegate
    override fun getName() = "BookmarkEmbed"
    override fun createViewInstance(context: ThemedReactContext) = BookmarkEmbed(context)

    @ReactProp(name = "src")
    override fun setSrc(view: BookmarkEmbed, value: String?) = view.show(value)

    override fun onDropViewInstance(view: BookmarkEmbed) {
        view.release()
        super.onDropViewInstance(view)
    }
}

/** A player surface, not a general browser. No bridge or local content access. */
internal class BookmarkEmbed(private val react: ThemedReactContext) : FrameLayout(react), LifecycleEventListener {
    private var page: WebView? = null
    private var fullscreen: Dialog? = null
    private var source: String? = null

    init {
        setBackgroundColor(Color.BLACK)
        react.addLifecycleEventListener(this)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun show(src: String?) {
        if (src == source) return
        reset()
        if (src == null || linkRules.origins.none { src.startsWith("$it/") }) return
        source = src
        val web = WebView(react)
        page = web
        web.settings.apply {
            allowContentAccess = false
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(false)
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                if (request.hasGesture() && request.url.scheme == "https" && request.url.userInfo == null) {
                    try { react.currentActivity?.openPage(request.url.toString()) }
                    catch (_: ActivityNotFoundException) { /* The browser was removed. */ }
                    catch (_: IllegalStateException) { /* No browser is installed. */ }
                }
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) post { unavailable(view) }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                unavailable(view)
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                val activity = react.currentActivity
                if (activity == null || activity.isFinishing || fullscreen != null || page !== web) {
                    callback.onCustomViewHidden()
                    return
                }
                fullscreen = Dialog(activity, android.R.style.Theme_Material_NoActionBar_Fullscreen).apply {
                    setContentView(view, LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    setOnDismissListener {
                        fullscreen = null
                        callback.onCustomViewHidden()
                    }
                    show()
                }
            }
            override fun onHideCustomView() { fullscreen?.dismiss() }
        }
        addView(web, MATCH_PARENT, MATCH_PARENT)
        // A direct WebView load has no parent document to supply the required client identity.
        web.loadUrl(src, mapOf("Referer" to "https://${context.packageName}/"))
    }

    private fun unavailable(view: WebView) {
        if (view !== page) return
        val retry = source
        reset()
        addView(Button(react).apply {
            text = "Retry player"
            setOnClickListener { show(retry) }
        }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }

    private fun reset() {
        fullscreen?.dismiss()
        removeAllViews()
        page?.destroy()
        page = null
        source = null
    }

    override fun onHostResume() { page?.onResume() }
    override fun onHostPause() { page?.onPause() }
    override fun onHostDestroy() = release()
    fun release() {
        react.removeLifecycleEventListener(this)
        reset()
    }
}
