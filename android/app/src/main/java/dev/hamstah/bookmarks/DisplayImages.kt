package dev.hamstah.bookmarks

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

private const val EDGE = 2048
private const val DISPLAY_LIMIT = 1024L * 1024
internal fun String.needsJpeg() = this == "image/heic" || this == "image/heif"
internal fun ImageInfo.needsDisplay(bytes: Long) = edge > EDGE || bytes > DISPLAY_LIMIT || type.needsJpeg()
internal fun displayFile(dir: File, hash: String) = File(dir, "display/$hash")

internal fun displaySize(width: Int, height: Int): Pair<Int, Int> {
    val scale = minOf(1.0, EDGE.toDouble() / maxOf(width, height))
    return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
}

// ImageDecoder honors EXIF orientation. Sample before allocating the final white canvas.
private fun encodeDisplay(source: File, output: File) {
    var width = 0
    var height = 0
    val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longEdge = maxOf(info.size.width, info.size.height)
        decoder.setTargetSampleSize(maxOf(1, longEdge / EDGE))
        val size = displaySize(info.size.width, info.size.height)
        width = size.first
        height = size.second
    }
    val bitmap = if (decoded.width == width && decoded.height == height && !decoded.hasAlpha()) decoded else try {
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.WHITE)
                drawBitmap(decoded, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
            }
        }
    } finally { decoded.recycle() }
    try {
        for (quality in 84 downTo 4 step 8) {
            output.outputStream().use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) throw IOException("Could not encode picture preview.")
            }
            if (output.length() <= DISPLAY_LIMIT) return
        }
        throw IOException("Could not fit picture preview in 1 MiB.")
    } finally { bitmap.recycle() }
}

// Serialize decodes, not database work. A cache miss or eviction never changes a media hash.
internal class DisplayImages(private val encode: (File, File) -> Unit = ::encodeDisplay) {
    fun prepare(dir: File, file: File, info: ImageInfo) {
        try {
            resolve(dir, file, info)
        } catch (_: IOException) {
            // Preserve the original even if cache storage is unavailable. The reader retries lazily.
        }
    }

    fun resolve(dir: File, original: File, info: ImageInfo? = null): File {
        val cached = displayFile(dir, original.name)
        if (cached.isFile) return cached
        val image = info ?: original.inspectImage()
        if (!image.needsDisplay(original.length())) return original
        synchronized(this) {
            if (cached.isFile) return cached
            val directory = cached.parentFile!!
            directory.mkdirs()
            val temp = File.createTempFile("preview-", ".tmp", directory)
            try {
                encode(original, temp)
                Files.move(temp.toPath(), cached.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                if (!notePreview(dir, original.name).isFile) cached.delete()
                return cached
            } finally { temp.delete() }
        }
    }
}

internal val displays = DisplayImages()
