package dev.hamstah.bookmarks

import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.net.Uri
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.facebook.react.bridge.Arguments
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.UIManagerHelper
import com.facebook.react.uimanager.annotations.ReactProp
import com.facebook.react.uimanager.events.Event
import com.facebook.react.viewmanagers.BookmarkPictureManagerDelegate
import com.facebook.react.viewmanagers.BookmarkPictureManagerInterface
import java.io.File
import java.io.IOException
import java.util.concurrent.Future
import kotlin.math.ceil
import kotlin.math.sqrt

// Media filenames are hashes, so FileProvider cannot infer the type from an extension.
class PictureProvider : FileProvider() {
    override fun getType(uri: Uri): String? {
        val hash = uri.lastPathSegment?.takeIf(mediaHash::matches) ?: return null
        val file = File(mediaDir(requireNotNull(context)), hash)
        return if (file.isFile) file.imageType() else null
    }
}

internal class BookmarkPictureManager : SimpleViewManager<BookmarkPicture>(), BookmarkPictureManagerInterface<BookmarkPicture> {
    private val viewDelegate = BookmarkPictureManagerDelegate(this)
    override fun getDelegate() = viewDelegate
    override fun getName() = "BookmarkPicture"
    override fun createViewInstance(context: ThemedReactContext) = BookmarkPicture(context)
    override fun getExportedCustomDirectEventTypeConstants() = mapOf("topPictureSize" to mapOf("registrationName" to "onPictureSize"))

    @ReactProp(name = "src")
    override fun setSrc(view: BookmarkPicture, value: String?) = view.show(value)

    override fun onDropViewInstance(view: BookmarkPicture) {
        view.show(null)
        super.onDropViewInstance(view)
    }
}

private class PictureSize(surface: Int, id: Int, val ratio: Double) : Event<PictureSize>(surface, id) {
    override fun getEventName() = "topPictureSize"
    override fun getEventData() = Arguments.createMap().apply { putDouble("ratio", ratio) }
}

// Decode directly from the file descriptor, not a byte array or a Fresco encoded-image cache.
internal class BookmarkPicture(private val react: ThemedReactContext) : AppCompatImageView(react) {
    private var source: String? = null
    private var pending: Future<*>? = null

    fun show(value: String?) {
        if (source == value) return
        source = value
        clear()
        load()
    }

    private fun clear() {
        pending?.cancel(false)
        pending = null
        (drawable as? Animatable)?.stop()
        setImageDrawable(null)
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        load()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) { clear(); load() }
    }

    private fun load() {
        val uri = source ?: return
        val target = width
        if (!isAttachedToWindow || target <= 0 || pending != null) return
        val hash = uri.toUri().lastPathSegment?.takeIf(mediaHash::matches) ?: return
        pending = transfers.submit {
            var ratio = 0.0
            val image = try {
                val dir = mediaDir(react)
                val file = displays.resolve(dir, notePreview(dir, hash))
                ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    val w = info.size.width
                    val h = info.size.height
                    ratio = w.toDouble() / h
                    // Bound display memory, never the stored image.
                    val sample = maxOf(1, w / target, ceil(sqrt(w.toDouble() * h / 2_000_000)).toInt())
                    if (sample > 1) decoder.setTargetSampleSize(sample)
                }
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            react.runOnUiQueueThread {
                if (source != uri || width != target || !isAttachedToWindow) return@runOnUiQueueThread
                setImageDrawable(image)
                (image as? Animatable)?.start()
                UIManagerHelper.getEventDispatcherForReactTag(react, id)?.dispatchEvent(
                    PictureSize(react.surfaceId, id, if (image == null) 0.0 else ratio))
            }
        }
    }
}
