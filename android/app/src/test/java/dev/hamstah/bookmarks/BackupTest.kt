package dev.hamstah.bookmarks

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupTest {
    @get:Rule val folder = TemporaryFolder()

    private fun files(db: Library) = PortableLibrary(db, folder.newFolder(), folder.newFolder())

    @Test fun urlMoveCommittedDuringExportCannotFallBetweenTheLiveAndDeletionScans() {
        val oldUrl = "https://example.org/before"
        val newUrl = "https://example.org/after"
        val old = bookmarkId(oldUrl)
        val archive = Library(folder.newFile()).use { db ->
            // Force a write through ZipOutputStream's buffer while streaming the first row.
            val random = Random(23)
            db.createNote("Large", buildString { repeat(32768) { append(random.nextInt(32, 127).toChar()) } }, false)
            repeat(31) { db.createNote("Filler $it", "Text", false) }
            db.capture(oldUrl, "", notes = "Keep this")
            var moved = false
            val output = object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, off: Int, len: Int) {
                    if (!moved) {
                        db.edit(JSONObject().put("id", old).put("url", newUrl))
                        moved = true
                    }
                    super.write(bytes, off, len)
                }
            }
            Backup(files(db), folder.root).exportTo(output)
            assertTrue(moved)
            assertTrue(db.get(old)!!.getBoolean("deleted"))
            assertEquals("Keep this", db.get(bookmarkId(newUrl))!!.getString("notes"))
            output.toByteArray()
        }
        Library(folder.newFile()).use { restored ->
            Backup(files(restored), folder.root).importFrom(archive.inputStream())
            assertEquals("Keep this", restored.get(old)!!.getString("notes"))
            assertNull(restored.get(bookmarkId(newUrl)))
        }
    }

    @Test fun largeSnapshotsKeepTheLegacyZipLayoutAndRestoreAllPicturesIncludingRecovery() {
        val media = folder.newFolder()
        val archive = folder.newFile()
        val large = folder.newFile().largePng()
        val hashes = (originals.values + tagged.take(2)).map { saveOriginal(media, it.inputStream()) } +
            large.inputStream().use { saveOriginal(media, it, jvmDisplays) }
        val preview = displayFile(media, hashes.last()).imageDigest()
        val url = "https://x.com/author/status/42"
        val id = bookmarkId(url)
        val record = newBookmark(id, url).put("version", "post").put("images", JSONArray(hashes)).put("text", "Thread")
        Library(folder.newFile(), media).use { db ->
            val replica = PortableLibrary(db, folder.newFolder(), media)
            db.applyRemote(record, null)
            replica.recover(id, encodeRecord(JSONObject(record.toString()).put("version", "copy")
                .put("noteImages", JSONArray().put(hashes.last()))))
            Backup(replica, folder.root).exportTo(archive.outputStream())
        }
        ZipFile(archive).use { zip ->
            assertEquals(hashes.toSet(), inspectArchive(zip))
            for (entry in zip.entries()) {
                if (entry.name == "v1/" || imageName.matches(entry.name)) continue
                assertTrue(entry.name == itemKey(id) || entry.name.startsWith("v2/recovery/$id-"))
                val projection = decodeRecord(zip.getInputStream(entry).use { it.readBytes() }, id)
                assertEquals(hashes.take(4), projection.strings("images"))
                assertEquals("Thread", projection.getString("text"))
                assertFalse(projection.getString("version").startsWith(PICTURE_POINTER))
            }
            val damaged = folder.newFile()
            ZipOutputStream(damaged.outputStream()).use { out ->
                for (entry in zip.entries()) {
                    val copy = ZipEntry(entry.name)
                    copy.comment = if (entry.name == itemKey(id)) "{}" else entry.comment
                    out.putNextEntry(copy)
                    zip.getInputStream(entry).use { it.copyTo(out) }
                }
            }
            assertThrows(IllegalStateException::class.java) { ZipFile(damaged).use(::inspectArchive) }
        }
        val restored = folder.newFolder()
        Library(folder.newFile(), restored).use { db ->
            val replica = PortableLibrary(db, folder.newFolder(), restored, jvmDisplays)
            archive.inputStream().use { Backup(replica, folder.root).importFrom(it) }
            for (hash in hashes) assertEquals(hash, File(restored, hash).imageDigest())
            assertEquals(preview, displayFile(restored, hashes.last()).imageDigest())
            assertEquals("post", db.get(id)!!.getString("version"))
            assertEquals(hashes, db.get(id)!!.strings("images"))
            val copy = decodeRecord(replica.recoveryDir.listFiles()!!.single().readBytes(), id)
            assertEquals("copy", copy.getString("version"))
            assertEquals(hashes, copy.strings("images"))
            assertEquals(listOf(hashes.last()), copy.strings("noteImages"))
        }
    }

    @Test fun snapshotKeepsTheSameViewWhenAUrlMovesBetweenItsScans() {
        Library(folder.newFile()).use { db ->
            val old = db.capture("https://example.org/old", "", notes = "Keep this").getString("id")
            val live = mutableListOf<String>()
            val deleted = mutableListOf<String>()
            db.backupSnapshot(live = {
                live.add(it.getString("id"))
                db.edit(JSONObject().put("id", old).put("url", "https://example.org/new"))
            }, deleted = { deleted.add(it.getString("id")) })
            assertEquals(listOf(old), live)
            assertTrue(deleted.isEmpty())
            assertTrue(db.get(old)!!.getBoolean("deleted"))
        }
    }

    @Test fun destinationCanCheckpointConcurrentWritesAndFailedTransfersLeaveNoStagingFile() {
        val dbFile = folder.newFile()
        val cache = folder.newFolder()
        Library(dbFile).use { db ->
            val random = Random(23)
            db.createNote("Large", buildString { repeat(32768) { append(random.nextInt(32, 127).toChar()) } }, false)
            val output = object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, off: Int, len: Int) {
                    db.createNote("Concurrent", "Write", false)
                    BundledSQLiteDriver().open(dbFile.absolutePath).use { sql ->
                        sql.statement("PRAGMA wal_checkpoint(PASSIVE)") {
                            assertTrue(step())
                            assertTrue(getLong(1) > 0)
                            assertEquals(getLong(1), getLong(2))
                        }
                    }
                    throw IOException("Provider disconnected")
                }
            }
            assertThrows(IOException::class.java) { Backup(files(db), cache).exportTo(output) }
            assertTrue(cache.listFiles()!!.isEmpty())
        }
    }

    @Test fun explicitSurvivorAndAliasTombstoneOverrideStaleOwnershipAndTheLiveTieBreak() {
        val clean = "https://example.org/article"
        val legacy = "$clean?msclkid=old"
        for ((live, stale) in listOf(clean to legacy, legacy to clean)) {
            val id = bookmarkId(live)
            val other = bookmarkId(stale)
            val survivor = newBookmark(id, live).put("aliases", JSONArray().put(other)).revise()
            val deleted = tombstone(other, 1234)
            for (packed in listOf(true, false)) {
                val archive = ByteArrayOutputStream()
                ZipOutputStream(archive).use { zip ->
                    zip.putNextEntry(ZipEntry(itemKey(id)))
                    zip.write(encodeRecord(survivor))
                    zip.putNextEntry(ZipEntry(if (packed) "v2/tombstones.jsonl" else itemKey(other)))
                    zip.write(if (packed) "$deleted\n".toByteArray() else encodeRecord(deleted))
                }
                Library(folder.newFile()).use { db ->
                    db.applyRemote(newBookmark(other, stale).put("notes", "Offline").revise(), null)
                    val replica = files(db)
                    Backup(replica, folder.root).importFrom(archive.toByteArray().inputStream())
                    assertEquals(listOf(id), db.list("", "").pageIds())
                    assertEquals(survivor.getString("version"), db.get(id)!!.getString("version"))
                    assertEquals(deleted.getString("version"), db.get(other)!!.getString("version"))
                    assertEquals(id, db.getForDisplay(other)!!.getString("id"))
                    assertEquals("Offline", decodeRecord(replica.recoveryDir.listFiles()!!.single().readBytes()).getString("notes"))
                }
            }
        }
    }

    @Test fun oppositeHistoricalAliasMergesDoNotDeleteBothSurvivorsOnRestore() {
        val clean = "https://example.org/article"
        val legacy = "$clean?msclkid=old"
        val a = bookmarkId(clean)
        val b = bookmarkId(legacy)
        val archive = ByteArrayOutputStream()
        Library(folder.newFile()).use { db ->
            db.applyRemote(newBookmark(a, clean).put("aliases", JSONArray().put(b)).revise(), null)
            db.applyRemote(tombstone(b, 1234), null)
            Backup(files(db), folder.root).exportTo(archive)
        }
        Library(folder.newFile()).use { db ->
            db.applyRemote(newBookmark(b, legacy).put("aliases", JSONArray().put(a)).revise(), null)
            db.applyRemote(tombstone(a, 1234), null)
            Backup(files(db), folder.root).importFrom(archive.toByteArray().inputStream())
            assertEquals(listOf(a), db.list("", "").pageIds())
            assertEquals(a, db.getForDisplay(b)!!.getString("id"))
            assertTrue(db.get(b)!!.getBoolean("deleted"))
        }
    }

    @Test fun lateMergeFailureRollsBackBookmarksSearchOutboxAndNewRecoveryCopies() {
        Library(folder.newFile()).use { db ->
            val files = files(db)
            val id = db.createNote("Local", "Keep", false)
            db.records(true).forEach(db::acknowledge)
            val addedUrl = "https://example.org/added"
            val added = newBookmark(bookmarkId(addedUrl), addedUrl).put("title", "Uniquephrase").revise()
            val copy = encodeRecord(added)
            val before = db.get(id)!!
            // Individually valid, but attempts to change an existing version without revising it.
            val inconsistent = JSONObject(before.toString()).put("notes", "Conflicting")
            val archive = ByteArrayOutputStream()
            ZipOutputStream(archive).use { zip ->
                zip.putNextEntry(ZipEntry(itemKey(added.getString("id"))))
                zip.write(copy)
                zip.putNextEntry(ZipEntry("v1/recovery/${added.getString("id")}-${sha256(copy)}.json"))
                zip.write(copy)
                zip.putNextEntry(ZipEntry(itemKey(id)))
                zip.write(encodeRecord(inconsistent))
            }
            val failure = assertThrows(IllegalStateException::class.java) {
                Backup(files, folder.root).importFrom(archive.toByteArray().inputStream())
            }
            assertTrue(failure.message.orEmpty().contains("same version"))
            assertEquals("Keep", db.get(id)!!.getString("notes"))
            assertNull(db.get(added.getString("id")))
            assertTrue(db.list("Uniquephrase", "").pageIds().isEmpty())
            assertEquals(0, db.pendingSync())
            assertTrue(files.recoveryDir.listFiles()!!.isEmpty())
        }
    }

    @Test fun packedTombstonesPreserveEveryVersionAndBlockStaleImports() {
        val archive = folder.newFile()
        val versions = Library(folder.newFile()).use { db ->
            val versions = (0 until 40).associate { n ->
                val id = db.capture("https://example.org/$n", "").getString("id")
                db.delete(id)
                id to db.get(id)!!.getString("version")
            }
            Backup(files(db), folder.root).exportTo(archive.outputStream())
            versions
        }
        ZipFile(archive).use { zip ->
            assertEquals(listOf("v2/tombstones.jsonl"), zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toList())
        }
        Library(folder.newFile()).use { db ->
            archive.inputStream().use { Backup(files(db), folder.root).importFrom(it) }
            assertEquals(versions, db.records(true).associate { it.getString("id") to it.getString("version") })
            assertTrue(db.capture("https://example.org/0", "", imported = true).getBoolean("deleted"))
            assertTrue(db.list("", "").pageIds().isEmpty())
        }
    }
}
