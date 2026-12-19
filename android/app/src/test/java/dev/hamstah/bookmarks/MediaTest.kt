package dev.hamstah.bookmarks

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32

// Three-by-two ImageMagick samples, with orientation 6 and GPS (42°1′23″N, 23°45′50″E).
private fun decode(sample: String) = Base64.getDecoder().decode(sample)
private val jpeg = decode("/9j/4QCURXhpZgAATU0AKgAAAAgAAgESAAMAAAABAAYAAIglAAQAAAABAAAAJgAAAAAABAABAAIAAAACTgAAAAACAAUAAAADAAAAXAADAAIAAAACRQAAAAAEAAUAAAADAAAAdAAAAAAAAAAqAAAAAQAAAAEAAAABAAAAFwAAAAEAAAAXAAAAAQAAAC0AAAABAAAAMgAAAAH/4AAQSkZJRgABAQAAAQABAAD/2wBDAAMCAgICAgMCAgIDAwMDBAYEBAQEBAgGBgUGCQgKCgkICQkKDA8MCgsOCwkJDRENDg8QEBEQCgwSExIQEw8QEBD/2wBDAQMDAwQDBAgEBAgQCwkLEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBD/wAARCAACAAMDAREAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAAB//EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAVAQEBAAAAAAAAAAAAAAAAAAAICf/EABQRAQAAAAAAAAAAAAAAAAAAAAD/2gAMAwEAAhEDEQA/AHhPom3/2Q==")
private val webp = decode("UklGRuQAAABXRUJQVlA4WAoAAAAIAAAAAgAAAQAAVlA4IDIAAAAQAgCdASoDAAIAAIAOJaACdLoB+AH6AAPIAP75cr//yw/NtUd//LEP/0J+KDox/0EgAEVYSUaMAAAATU0AKgAAAAgAAgESAAMAAAABAAYAAIglAAQAAAABAAAAJgAAAAAABAABAAIAAAACTgAAAAACAAUAAAADAAAAXAADAAIAAAACRQAAAAAEAAUAAAADAAAAdAAAAAAAAAAqAAAAAQAAAAEAAAABAAAAFwAAAAEAAAAXAAAAAQAAAC0AAAABAAAAMgAAAAE=")
private val avif = decode("AAAAHGZ0eXBhdmlmAAAAAG1pZjFhdmlmbWlhZgAAASFtZXRhAAAAAAAAACFoZGxyAAAAAAAAAABwaWN0AAAAAAAAAAAAAAAAAAAAADRpbG9jAAAAAERAAAIAAQAAAAABRQABAAAAAAAAACgAAgAAAAABbQABAAAAAAAAAJYAAAA4aWluZgAAAAAAAgAAABVpbmZlAgAAAAABAABhdjAxAAAAABVpbmZlAgAAAQACAABFeGlmAAAAAA5waXRtAAAAAAABAAAAYGlwcnAAAABBaXBjbwAAAAxhdjFDgQAMAAAAABRpc3BlAAAAAAAAAAMAAAACAAAAEHBpeGkAAAAAAwgICAAAAAlpcm90AwAAABdpcG1hAAAAAAAAAAEAAQSBAgOEAAAAGmlyZWYAAAAAAAAADmNkc2MAAgABAAEAAADGbWRhdBIACggYBCtEBDQaEDIaGUeHhiGHnnnmgAAAkEDJHGCQvghPK2j6PTgAAAAGRXhpZgAATU0AKgAAAAgAAgESAAMAAAABAAYAAIglAAQAAAABAAAAJgAAAAAABAABAAIAAAACTgAAAAACAAUAAAADAAAAXAADAAIAAAACRQAAAAAEAAUAAAADAAAAdAAAAAAAAAAqAAAAAQAAAAEAAAABAAAAFwAAAAEAAAAXAAAAAQAAAC0AAAABAAAAMgAAAAE=")
private val png = decode("iVBORw0KGgoAAAANSUhEUgAAAAMAAAACAQMAAACnuvRZAAAAA1BMVEX/pQDKkkGbAAAADElEQVQI12NgYGAAAAAEAAEnNCcKAAAAAElFTkSuQmCC")
private val gif = decode("R0lGODlhAwACAPAAAP+lAAAAACH5BAAAAAAALAAAAAADAAIAAAIChF8AOw==")
private fun ByteArray.without(start: Int, end: Int) = copyOf(start) + copyOfRange(end, size)
private fun ByteArray.pngCrc() {
    ByteBuffer.wrap(this).putInt(181, CRC32().apply { update(this@pngCrc, 37, 144) }.value.toInt())
}
private val taggedPng = (png.copyOf(33) + ByteBuffer.allocate(8).putInt(140).putInt(0x65584966).array() +
    jpeg.copyOfRange(12, 152) + ByteArray(4) + png.copyOfRange(33, png.size)).apply { pngCrc() }
private val cleanWebp = webp.copyOf(88).apply { this[20] = 0; this[4] = 80 }
internal val tagged = listOf(jpeg, taggedPng, webp, avif)
internal val heic = decode("AAAAGGZ0eXBoZWl4AAAAAG1pZjFoZWl4AAABZ21ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAHBpY3QAAAAAAAAAAAAAAAAAAAAAImlsb2MAAAAAREAAAQABAAAAAAGHAAEAAAAAAAAAMAAAACNpaW5mAAAAAAABAAAAFWluZmUCAAAAAAEAAGh2YzEAAAAADnBpdG0AAAAAAAEAAADnaXBycAAAAMhpcGNvAAAAdGh2Y0MBBAgAAACZuAAAAAAe8AD8/fz8AAAPA2AAAQAXQAEMAf//BAgAAAMAmbgAAAMAAB66AkBhAAEAKUIBAQQIAAADAJm4AAADAAAeoCCBBFKW6q6a5uAhoMCAAAAMgAAAAwCEYgABAAZEAcFzwYkAAAAUaXNwZQAAAAAAAABAAAAAQAAAAChjbGFwAAAAAwAAAAEAAAACAAAAAf///8MAAAAC////wgAAAAIAAAAQcGl4aQAAAAADDAwMAAAAF2lwbWEAAAAAAAAAAQABBIECBIMAAAA4bWRhdAAAACwoAa8TIWZSQPUnbc2f7lIp//VwDn/nT2WFncrovduMKgkolMEix+KJQlw/sA==")
internal val heif = heic.clone().apply {
    for (offset in listOf(8, 20)) "mif1".toByteArray().copyInto(this, offset)
}

// Android's compile classpath omits java.desktop. Exercise the cache with the JVM's JPEG codec.
internal val jvmDisplays = DisplayImages { input, output ->
    val codec = Class.forName("javax.imageio.ImageIO")
    val image = codec.getMethod("read", File::class.java).invoke(null, input)
        ?: throw java.io.IOException("No host decoder")
    val write = codec.getMethod("write", Class.forName("java.awt.image.RenderedImage"), String::class.java, File::class.java)
    check(write.invoke(null, image, "jpeg", output) == true)
}
internal val originals = mapOf("image/jpeg" to jpeg.without(2, 152), "image/webp" to cleanWebp,
    "image/png" to png, "image/gif" to gif,
    "image/avif" to decode("AAAAHGZ0eXBhdmlmAAAAAG1pZjFhdmlmbWlhZgAAANZtZXRhAAAAAAAAACFoZGxyAAAAAAAAAABwaWN0AAAAAAAAAAAAAAAAAAAAACJpbG9jAAAAAERAAAEAAQAAAAAA+gABAAAAAAAAACgAAAAjaWluZgAAAAAAAQAAABVpbmZlAgAAAAABAABhdjAxAAAAAA5waXRtAAAAAAABAAAAVmlwcnAAAAA4aXBjbwAAAAxhdjFDgUBsAAAAABRpc3BlAAAAAAAAAAMAAAACAAAAEHBpeGkAAAAAAwwMDAAAABZpcG1hAAAAAAAAAAEAAQOBAgMAAAAwbWRhdBIACghYBCtaAhoNwjIaGUeHhiGJpppmgAAAkD+bDGCQvghPK025PRg="))
internal fun sampleGif(index: Int) = gif.clone().apply { this[13] = index.toByte() }

internal fun File.largePng() = apply {
    outputStream().use { out ->
        out.write(png, 0, 33)
        val block = ByteArray(65536)
        out.write(ByteBuffer.allocate(4).putInt(64 * block.size).array())
        val crc = CRC32()
        val kind = "raNd".toByteArray()
        out.write(kind)
        crc.update(kind)
        repeat(64) { out.write(block); crc.update(block) }
        out.write(ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
        out.write(png, 33, png.size - 33)
    }
}

class MediaTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun stageAndCapturePreserveOriginalBytesIncludingLegacyJpegs() {
        val dir = folder.newFolder()
        for ((type, bytes) in originals) {
            val draft = stageNoteImage(dir, bytes.inputStream())
            assertEquals(type, draft.imageType())
            assertArrayEquals(bytes, draft.readBytes())
            assertEquals(sha256(bytes), draft.name)
            val hash = saveOriginal(dir, bytes.inputStream())
            assertEquals(draft.name, hash)
            assertArrayEquals(bytes, File(dir, hash).readBytes())
        }
    }

    @Test fun originalsIncludeGpsOrientationAndAllOtherMetadataEvenWithMalformedIfds() {
        val dir = folder.newFolder()
        val looping = jpeg.clone().apply { ByteBuffer.wrap(this).putInt(12 + 34, 8) }
        for (bytes in tagged + listOf(looping)) {
            val draft = stageNoteImage(dir, bytes.inputStream())
            assertArrayEquals(bytes, draft.readBytes())
            assertEquals(sha256(bytes), draft.name)
            val hash = saveOriginal(dir, bytes.inputStream())
            assertEquals(draft.name, hash)
            assertArrayEquals(bytes, File(dir, hash).readBytes())
        }
    }

    @Test fun cacheOnlyForOversizedOrNonWebPicturesRegeneratesAndFollowsTheOriginal() {
        val dir = folder.newFolder()
        for ((bytes, type) in listOf(heic to "image/heic", heif to "image/heif")) {
            val file = stageNoteImage(dir, bytes.inputStream(), jvmDisplays)
            assertEquals(sha256(bytes), file.name)
            assertArrayEquals(bytes, file.readBytes())
            val info = file.inspectImage()
            assertEquals(type, info.type)
            assertTrue(info.needsDisplay(file.length()))
            assertEquals(sha256(bytes), file.imageDigest())
        }
        val samples = listOf(
            "iVBORw0KGgoAAAANSUhEUgAACAAAAAAKCAIAAACvsSlmAAAAcUlEQVR42u3ZQQkAIADAQLV/DXNqCUEYdwn23zx7AAAAAAAAMet3AAAAAAAA8J4BAAAAAAAAQQYAAAAAAAAEGQAAAAAAABBkAAAAAAAAQJABAAAAAAAAQQYAAAAAAAAEGQAAAAAAABBkAAAAAAAAQNAFNjkBuK6ZBWsAAAAASUVORK5CYII=",
            "iVBORw0KGgoAAAANSUhEUgAACAEAAAAKCAIAAABAc0JYAAAAcUlEQVR42u3ZQQkAIADAQLV/DXNqChHGXYL9N88eAAAAAABAz/odAAAAAAAAPOEBAAAAAABAkwcAAAAAAABNHgAAAAAAADR5AAAAAAAA0OQBAAAAAABAkwcAAAAAAABNHgAAAAAAADR5AAAAAAAA0HQBaLsBuKi06qEAAAAASUVORK5CYII=")
        for ((index, sample) in samples.withIndex()) {
            val width = 2048 + index
            val input = folder.newFile().apply { writeBytes(decode(sample)) }
            val hash = input.inputStream().use { saveOriginal(dir, it, jvmDisplays) }
            val original = File(dir, hash)
            val preview = displayFile(dir, hash)
            assertEquals(width > 2048, preview.isFile)
            if (width == 2048) {
                val info = original.inspectImage()
                assertFalse(info.needsDisplay(1024 * 1024L))
                assertTrue(info.needsDisplay(1024 * 1024L + 1))
                assertEquals(original, jvmDisplays.resolve(dir, original))
            } else {
                assertTrue(preview.delete())
                assertEquals(preview, jvmDisplays.resolve(dir, original))
                assertEquals("image/jpeg", preview.imageType())
                assertEquals(2048 to 10, displaySize(width, 10))
            }
            assertEquals(input.imageDigest(), original.imageDigest())
            assertEquals(input.length(), reclaimImages(dir) { emptySet() })
            assertFalse(preview.exists())
        }
    }

    @Test fun invalidDimensionsSizesAndUnknownFormatsNeverPublish() {
        val dir = folder.newFolder()
        for (invalid in listOf(gif.clone().apply { fill(-1, 6, 10) }, png.copyOf(30), "<svg/>".toByteArray())) {
            assertThrows(IllegalArgumentException::class.java) { saveOriginal(dir, invalid.inputStream()) }
        }
        assertTrue(dir.list()!!.isEmpty())
        val file = folder.newFile().apply { writeBytes(gif) }
        RandomAccessFile(file, "rw").use {
            it.setLength(260L * 1024 * 1024)
            assertEquals("image/gif", file.inspectImage().type)
            it.setLength(file.length() + 1)
            assertThrows(IllegalArgumentException::class.java) { file.inspectImage() }
        }
    }

    @Test fun stagedAndPublishedPicturesShareTheOneGiBBoundary() {
        val dir = folder.newFolder()
        val drafts = File(dir, "drafts").apply { mkdirs() }
        for (root in listOf(dir, drafts)) RandomAccessFile(File(root, "a".repeat(64)), "rw").use {
            it.setLength(1024L * 1024 * 1024 - png.size)
        }
        val draft = stageNoteImage(dir, png.inputStream())
        assertThrows(IllegalStateException::class.java) { stageNoteImage(dir, gif.inputStream()) }
        prepareNoteImages(dir, listOf(draft.name))
        assertThrows(IllegalStateException::class.java) { saveOriginal(dir, gif.inputStream()) }
        assertArrayEquals(png, File(dir, draft.name).readBytes())
    }
}
