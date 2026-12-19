package dev.hamstah.bookmarks

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import java.io.File

/** Run explicitly with an instrumentation APK signed like the target. Synthetic articles only. */
class GemmaBenchmark : Instrumentation() {
    private lateinit var mode: String

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("mode").orEmpty()
        start()
    }

    override fun onStart() {
        waitForIdleSync()
        val report = Bundle()
        require(mode == "before" || mode == "after") { "Select -e mode before or -e mode after" }
        val staged = File(targetContext.filesDir, "benchmark.litertlm")
        val model = if (staged.isFile) staged else File(settings(targetContext).optString("modelPath"))
        require(model.isFile) { "Install Gemma in Settings before running both benchmarks." }
        val inputs = listOf(
            "A mechanic fixed a flat bicycle tire by replacing the tube.",
            "The town opened a public garden with native wildflowers and walking paths.",
            "Astronomers used a new telescope to observe a distant galaxy.",
        ).mapIndexed { index, text -> ModelInput("Example ${index + 1}", text, promptPolicy) }
        report.putString("mode", mode)
        report.putLong("modelBytes", model.length())
        report.putLong("baselinePssKiB", Debug.getPss())
        val start = SystemClock.elapsedRealtime()
        val shared = if (mode == "after") Gemma() else null
        shared.use {
            for ((index, input) in inputs.withIndex()) {
                val begin = SystemClock.elapsedRealtime()
                val raw = if (shared == null) Gemma().use { it.generate(targetContext, model, input) }
                    else shared.generate(targetContext, model, input)
                parseGeneration(raw)
                report.putLong("article${index + 1}Ms", SystemClock.elapsedRealtime() - begin)
                report.putLong("article${index + 1}PssKiB", Debug.getPss())
                report.putInt("article${index + 1}Chars", raw.length)
            }
        }
        report.putLong("batchIncludingCloseMs", SystemClock.elapsedRealtime() - start)
        report.putLong("releasedPssKiB", Debug.getPss())
        finish(Activity.RESULT_OK, report)
    }
}
