package dev.hamstah.bookmarks

import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile

private const val INVALID_IMAGE = "Invalid picture. Choose a JPEG, PNG, GIF, WebP, AVIF, HEIC or HEIF."
private fun valid(condition: Boolean) = require(condition) { INVALID_IMAGE }
private fun invalid(): Nothing = throw IllegalArgumentException(INVALID_IMAGE)

internal class ImageInfo(val type: String, width: Int, height: Int) {
    val edge = maxOf(width, height)
    init {
        require(width in 1..65535 && height in 1..65535 && width.toLong() * height <= 256_000_000L) {
            "Invalid picture dimensions."
        }
    }
}

private fun RandomAccessFile.type(): String {
    val signature = readInt()
    return when {
        signature ushr 8 == 0xffd8ff -> "image/jpeg"
        signature == 0x89504e47.toInt() && readInt() == 0x0d0a1a0a -> "image/png"
        signature == 0x47494638 && readUnsignedShort().let { it == 0x3761 || it == 0x3961 } -> "image/gif"
        signature == 0x52494646 && skipBytes(4) == 4 && readInt() == 0x57454250 -> "image/webp"
        signature in 16..length() && readInt() == 0x66747970 -> {
            var heif: String? = null
            while (filePointer + 4 <= minOf(signature, 4096)) {
                when (readInt()) {
                    0x61766966, 0x61766973 -> return "image/avif"
                    0x68656963, 0x68656978, 0x68657663, 0x68657678 -> heif = "image/heic"
                    0x6d696631, 0x6d736631 -> if (heif == null) heif = "image/heif"
                }
                if (filePointer == 12L) skipBytes(4)
            }
            heif ?: invalid()
        }
        else -> invalid()
    }
}

private inline fun <T> File.inspect(read: RandomAccessFile.() -> T): T {
    valid(length() in 1..IMAGE_LIMIT)
    return try { RandomAccessFile(this, "r").use(read) } catch (_: EOFException) { invalid() }
}

internal fun File.imageType() = inspect { type() }
private fun RandomAccessFile.le16() = java.lang.Short.reverseBytes(readShort()).toInt() and 0xffff
private fun RandomAccessFile.le32() = Integer.reverseBytes(readInt())
private fun RandomAccessFile.le24() = le16() or (readUnsignedByte() shl 16)

private fun RandomAccessFile.jpeg(): ImageInfo {
    seek(2)
    var info: ImageInfo? = null
    var markers = 0
    while (true) {
        valid(++markers <= 4096 && readUnsignedByte() == 0xff)
        var marker = readUnsignedByte()
        while (marker == 0xff) {
            valid(++markers <= 4096)
            marker = readUnsignedByte()
        }
        val end = filePointer + readUnsignedShort()
        valid(end >= filePointer && end < length())
        if (marker == 0xda) return info ?: invalid()
        if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
            valid(end - filePointer >= 6)
            skipBytes(1)
            val height = readUnsignedShort()
            info = ImageInfo("image/jpeg", readUnsignedShort(), height)
        }
        seek(end)
    }
}

private fun RandomAccessFile.webp(): ImageInfo {
    seek(4)
    val end = le32() + 8L
    valid(end in 20..length())
    seek(12)
    val kind = readInt()
    val size = le32()
    valid(size >= 0 && filePointer + size <= end)
    return when (kind) {
        0x56503858 -> { // VP8X
            valid(size == 10 && end > 30)
            skipBytes(4)
            ImageInfo("image/webp", le24() + 1, le24() + 1)
        }
        0x56503820 -> { // VP8
            valid(size >= 10)
            skipBytes(3)
            valid(le24() == 0x2a019d)
            ImageInfo("image/webp", le16() and 0x3fff, le16() and 0x3fff)
        }
        0x5650384c -> { // VP8L
            valid(size >= 5 && readUnsignedByte() == 0x2f)
            val bits = le32()
            ImageInfo("image/webp", (bits and 0x3fff) + 1, ((bits ushr 14) and 0x3fff) + 1)
        }
        else -> invalid()
    }
}

// Only descend into meta/iprp/ipco, skipping pixel data and opaque metadata by offset.
private inline fun RandomAccessFile.boxes(end: Long, visit: (Int, Long) -> Unit) {
    var count = 0
    while (filePointer + 8 <= end) {
        valid(++count <= 65536)
        val start = filePointer
        val size = readInt().toLong() and 0xffffffffL
        val type = readInt()
        val next = when (size) {
            0L -> end
            1L -> start + readLong()
            else -> start + size
        }
        valid(next in filePointer..end)
        visit(type, next)
        seek(next)
    }
}

private fun RandomAccessFile.isoImage(type: String): ImageInfo {
    seek(0)
    var largest: ImageInfo? = null
    boxes(length()) { kind, end ->
        if (kind == 0x6d657461) {
            skipBytes(4)
            boxes(end) { box, stop ->
                if (box == 0x69707270) boxes(stop) { property, last ->
                    if (property == 0x6970636f) boxes(last) { name, limit ->
                        if (name == 0x69737065) { // ispe
                            valid(limit - filePointer >= 12)
                            skipBytes(4)
                            val info = ImageInfo(type, readInt(), readInt())
                            if (info.edge > (largest?.edge ?: 0)) largest = info
                        }
                    }
                }
            }
        }
    }
    return largest ?: invalid()
}

internal fun File.inspectImage(): ImageInfo = inspect {
    when (val type = type()) {
        "image/jpeg" -> jpeg()
        "image/png" -> {
            valid(length() > 45 && readInt() == 13 && readInt() == 0x49484452)
            ImageInfo(type, readInt(), readInt())
        }
        "image/gif" -> { valid(length() > 13); ImageInfo(type, le16(), le16()) }
        "image/webp" -> webp()
        else -> isoImage(type)
    }
}
