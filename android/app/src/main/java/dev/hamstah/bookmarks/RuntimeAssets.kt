package dev.hamstah.bookmarks

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.select.Selector
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Only Expo's launched, signature-verified bundle selects assets. A downloaded
 * but unlaunched update must not affect the web server or background jobs. */
internal class RuntimeAssets private constructor(val generation: File?) {
    fun open(name: String): InputStream = if (generation == null) {
        javaClass.getResourceAsStream("/bookmarks/$name") ?: throw FileNotFoundException(name)
    } else {
        require(name in required)
        File(generation, name).inputStream()
    }

    fun policy(name: String): JSONObject {
        val input = InputStreamReader(open("$name.json"), Charsets.UTF_8.newDecoder()).use { it.readText() }
        val tokens = JSONTokener(input)
        return JSONObject(tokens).also { require(tokens.nextClean() == '\u0000') }
    }

    // Compile once per generation. Embedded policies are checked at build time
    // and stay lazy; downloaded policies must all succeed before publication.
    val links by lazy { LinkRules(policy("links")) }
    val extraction by lazy { ExtractorRules(policy("extraction")) }
    val prompts by lazy { PromptPolicy(policy("prompts")) }

    companion object {
        val embedded = RuntimeAssets(null)
        val required by lazy { embedded.open("required.txt").bufferedReader().use { it.readLines() } }

        fun validated(generation: File): RuntimeAssets? {
            if (!required.all { File(generation, it).run { isFile && canRead() } }) return null
            return try {
                RuntimeAssets(generation).also {
                    it.links
                    it.extraction
                    it.prompts
                }
            } catch (_: JSONException) {
                null
            } catch (_: Selector.SelectorParseException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IOException) {
                null
            }
        }
    }
}

internal class RuntimeStore(private val expo: File, private val snapshots: File, private val version: Int) {
    private val pointer = File(snapshots, "current")
    @Volatile private var active: RuntimeAssets? = null

    // A worker or share target can start before React Native. Only prune at
    // process start: in-flight requests can still hold an older snapshot.
    private fun restore(): RuntimeAssets {
        val name = try {
            if (pointer.isFile) pointer.readText() else ""
        } catch (_: IOException) {
            return RuntimeAssets.embedded
        }
        var restored: RuntimeAssets? = null
        for (dir in snapshots.listFiles().orEmpty()) {
            if (!dir.isDirectory) continue
            if (dir.name == name && name.startsWith("$version-")) restored = RuntimeAssets.validated(dir)
            else dir.deleteRecursively()
        }
        return restored ?: RuntimeAssets.embedded
    }

    val current: RuntimeAssets get() = active ?: synchronized(this) {
        active ?: restore().also { active = it }
    }

    private fun sources(paths: String): Map<String, File>? {
        if (paths.isEmpty()) return null
        return try {
            val json = JSONObject(paths)
            val root = expo.canonicalFile
            RuntimeAssets.required.associateWith { name ->
                val file = File(URI.create(json.getString(name))).canonicalFile
                // A bridge URI must never turn the web endpoint into a local file reader.
                if (file.parentFile != root || !file.isFile || !file.canRead()) return null
                file
            }
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    @Synchronized fun activate(paths: String) {
        val previous = current
        try {
            // Embedded and incomplete launches reset the whole selection.
            val files = sources(paths)
            if (files == null) {
                Files.deleteIfExists(pointer.toPath())
                active = RuntimeAssets.embedded
                return
            }
            // Expo paths identify immutable assets. On repeat launches the
            // validated private copy already exists, even if Expo reaps it later.
            val prefix = "$version-${sha256(paths.toByteArray())}-"
            if (previous.generation?.name?.startsWith(prefix) == true) return
            val root = Files.createDirectories(snapshots.toPath())
            val dir = Files.createTempDirectory(root, prefix).toFile()
            try {
                for ((name, file) in files) file.copyTo(File(dir, name))
                val next = RuntimeAssets.validated(dir) ?: return
                // Validate the copies, not the reaper-owned source files. A
                // crash can leave an orphan directory but never a partial map.
                val staged = File(dir, "current")
                staged.writeText(dir.name)
                Files.move(staged.toPath(), pointer.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                active = next
            } finally {
                if (active?.generation != dir) dir.deleteRecursively()
            }
        } catch (_: IOException) {
            // A failed copy or promotion must leave the last good snapshot live.
        }
    }
}

internal object Runtime {
    @Volatile private var store: RuntimeStore? = null

    fun initialize(context: Context) {
        store = RuntimeStore(File(context.filesDir, ".expo-internal"),
            File(context.noBackupFilesDir, "runtime-assets"), BuildConfig.VERSION_CODE)
    }

    val current: RuntimeAssets get() = store?.current ?: RuntimeAssets.embedded
    fun activate(paths: String) = checkNotNull(store).activate(paths)
}
