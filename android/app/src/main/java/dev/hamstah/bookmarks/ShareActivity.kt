package dev.hamstah.bookmarks

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsService
import java.util.concurrent.atomic.AtomicReference

val editRequest = AtomicReference<String?>()
val importRequest = AtomicReference<String?>()

class ShareActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return finish()
        @Suppress("DEPRECATION")
        val shared = readShare(intent.extras?.get(Intent.EXTRA_TEXT), intent.getStringExtra(Intent.EXTRA_SUBJECT)) {
            val clip = intent.clipData ?: return@readShare ""
            buildList {
                repeat(clip.itemCount) { i ->
                    val entry = clip.getItemAt(i)
                    val uri = entry.uri
                    if (!entry.text.isNullOrBlank()) add(entry.text.toString())
                    else if (uri != null && (uri.scheme.equals("https", true) || uri.scheme.equals("http", true))) {
                        add(uri.toString())
                    }
                }
            }.joinToString("\n")
        }
        choose(shared, "Enter a link")
    }

    private fun choose(share: SharedText, prompt: String, original: String? = null) {
        when (share.links.size) {
            0 -> input(share.text, prompt, original ?: share.description)
            1 -> {
                val url = share.links.single()
                if (original == null) input(url, "Save bookmark?", share.description)
                else capture(url, original.replace(listMarker, ""))
            }
            else -> {
                importRequest.set(share.text)
                launchBookmarks()
            }
        }
    }

    private fun input(value: String, message: String, description: String) {
        val field = EditText(this).apply { setText(value); selectAll() }
        AlertDialog.Builder(this).setTitle(message).setView(field)
            .setPositiveButton("Save") { _, _ ->
                val entered = field.text.toString().trim()
                val supplied = if (entered != value && urls(value).isNotEmpty()) entered else description
                choose(SharedText(entered), "Enter an HTTP or HTTPS link", supplied)
            }.setNegativeButton("Cancel") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }

    private fun capture(url: String, description: String) {
        val context = applicationContext
        libraryThread.execute {
            val result = try {
                library(context).capture(url, description)
            } catch (e: Exception) {
                runOnUiThread { if (!isDestroyed) input(url, "Couldn't save. Check the link and device storage.", description) }
                return@execute
            }
            changed()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val id = result.getString("id")
                if (result.optBoolean("duplicate")) edit(id) else confirmation(id)
            }
            schedule(context)
        }
    }

    private fun confirmation(id: String) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val row = LinearLayout(this).apply {
            setBackgroundColor(getColor(R.color.paper))
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(TextView(context).apply {
                text = "SAVED TO BOOKMARKS"
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(getColor(R.color.ink))
                textSize = 14f
            })
            addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                text = "Edit"
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(getColor(R.color.signal))
                setOnClickListener { edit(id) }
            })
        }
        setContentView(row)
        window.setLayout(WRAP_CONTENT, WRAP_CONTENT)
        row.postDelayed({ if (!isFinishing) finish() }, 1600)
    }

    private fun edit(id: String) {
        editRequest.set(id)
        launchBookmarks()
    }

    private fun launchBookmarks() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}

fun Activity.openPage(url: String) {
    identity(url)
    // Resolve a hostless web intent so a verified app link can't select a site-specific app.
    val generic = Intent(Intent.ACTION_VIEW, Uri.parse("https://"))
        .addCategory(Intent.CATEGORY_BROWSABLE)
    val browsers = packageManager.queryIntentActivities(generic, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        .map { it.activityInfo.packageName }.distinct()
    val preferred = generic.resolveActivity(packageManager)?.packageName?.takeIf { it in browsers }
    val target = Uri.parse(url)
    if (preferred == null) {
        val choices = browsers.map { Intent(Intent.ACTION_VIEW, target).setPackage(it) }
        check(choices.isNotEmpty()) { "Install a web browser to open links" }
        startActivity(Intent.createChooser(choices.first(), "Open in browser")
            .putExtra(Intent.EXTRA_INITIAL_INTENTS, choices.drop(1).toTypedArray()))
        return
    }
    val service = Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION).setPackage(preferred)
    if (packageManager.resolveService(service, 0) != null) {
        val tab = CustomTabsIntent.Builder().setShareState(CustomTabsIntent.SHARE_STATE_ON).build()
        tab.intent.setPackage(preferred)
        tab.launchUrl(this, target)
    } else startActivity(Intent(Intent.ACTION_VIEW, target).setPackage(preferred))
}
