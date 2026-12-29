package com.supernova.launcher.features

import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

// A web page the AI wrote, full screen: JavaScript on, and a normal
// activity, so Back returns to the chat and Home leaves it in recents to
// come back to. Opened from a code block's Preview button (raw HTML) or
// from the artifacts list / a home-screen shortcut (by artifact id).
// The top bar saves it as an artifact and pins it to the home screen.
class HtmlPreviewActivity : AppCompatActivity() {

    private var artifactId: String? = null
    private var html: String = ""
    private lateinit var saveButton: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        artifactId = intent.getStringExtra(EXTRA_ARTIFACT_ID)
        html = artifactId?.let { Artifacts.html(this, it) }
            ?: intent.getStringExtra(EXTRA_HTML).orEmpty()
        val title = artifactId?.let { id ->
            Artifacts.list(this).firstOrNull { it.id == id }?.title
        } ?: Artifacts.titleOf(html).ifBlank { "Preview" }

        val root = NovaUi.root(this)
        val bar = NovaUi.row(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(
                NovaUi.dp(this@HtmlPreviewActivity, BAR_PADDING_X_DP),
                NovaUi.dp(this@HtmlPreviewActivity, BAR_PADDING_Y_DP),
                NovaUi.dp(this@HtmlPreviewActivity, BAR_PADDING_X_DP),
                NovaUi.dp(this@HtmlPreviewActivity, BAR_PADDING_Y_DP)
            )
        }
        bar.addView(NovaUi.title(this, title, TITLE_TEXT_SP), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        saveButton = NovaUi.smallButton(this,
            if (artifactId != null) "Saved" else "Save as artifact") { saveArtifact() }
        if (artifactId != null) saveButton.isEnabled = false
        bar.addView(saveButton)
        bar.addView(NovaUi.smallButton(this, "Home screen") { addToHome() })
        root.addView(bar)

        if (html.isBlank()) {
            root.addView(NovaUi.body(this, "This page is gone — it may have been deleted from Artifacts."))
        } else {
            val webView = WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }
            root.addView(webView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }
        setContentView(root)
    }

    @Suppress("ReturnCount")
    private fun saveArtifact(): Artifacts.Artifact? {
        artifactId?.let { id ->
            return Artifacts.list(this).firstOrNull { it.id == id }
        }
        if (html.isBlank()) return null
        val saved = Artifacts.save(this, html)
        artifactId = saved.id
        saveButton.text = "Saved"
        saveButton.isEnabled = false
        toast("Saved in Artifacts — find it in the AI area's menu.")
        return saved
    }

    private fun addToHome() {
        val artifact = saveArtifact() ?: return
        if (Artifacts.pinToHome(this, artifact)) {
            toast("Confirm the shortcut to add it to your home screen.")
        } else {
            toast("Pinning shortcuts is not supported by this launcher.")
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_HTML = "nova_html"
        const val EXTRA_ARTIFACT_ID = "nova_artifact_id"
        private const val BAR_PADDING_X_DP = 12
        private const val BAR_PADDING_Y_DP = 8
        private const val TITLE_TEXT_SP = 18f
    }
}
