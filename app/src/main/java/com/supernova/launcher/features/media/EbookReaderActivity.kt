package com.supernova.launcher.features.media

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.supernova.launcher.features.NovaUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

// The built-in book reader: a downloaded EPUB opens here as chapters of
// warm, serif text on a dark page — the spine order from the book's own
// manifest, chapter by chapter, with the place remembered per book.
//
// The EPUB is fetched once into the cache (with a browser-like request and
// redirects followed by hand), unzipped under a guard that refuses any
// entry escaping the book's folder, and each spine document's text is
// lifted out of its HTML. A book whose package document cannot be read
// falls back to every XHTML document in spine-less order, so a quirky
// EPUB still opens instead of greeting the reader with an error.
@Suppress("MagicNumber", "TooManyFunctions")
class EbookReaderActivity : AppCompatActivity() {

    private data class Chapter(val title: String, val text: String)

    private lateinit var titleView: TextView
    private lateinit var chapterLabel: TextView
    private lateinit var bodyView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var statusView: TextView
    private lateinit var prevButton: TextView
    private lateinit var nextButton: TextView

    private var chapters: List<Chapter> = emptyList()
    private var current: Int = 0
    private var textSizeSp: Float = 18f
    private var bookKey: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val bookTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val author = intent.getStringExtra(EXTRA_AUTHOR).orEmpty()
        bookKey = url.ifBlank { bookTitle }
        textSizeSp = getSharedPreferences(PREFS, MODE_PRIVATE)
            .getFloat(KEY_TEXT_SIZE, DEFAULT_TEXT_SP)
        buildUi(bookTitle, author)
        if (url.isBlank()) {
            showStatus("No book to open.")
            return
        }
        showStatus("Opening the book…")
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { loadBook(url) }
            withContext(Dispatchers.Main) {
                if (loaded.isNullOrEmpty()) {
                    showStatus("This book couldn't be opened. Try Download instead and open it in your reader app.")
                    return@withContext
                }
                chapters = loaded
                statusView.visibility = View.GONE
                bodyView.visibility = View.VISIBLE
                val saved = getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getInt("chapter_$bookKey", 0)
                current = saved.coerceIn(0, chapters.lastIndex)
                showChapter(current)
            }
        }
    }

    @Suppress("LongMethod")
    private fun buildUi(bookTitle: String, author: String) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PAGE_COLOR)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                NovaUi.dp(this@EbookReaderActivity, 20), NovaUi.dp(this@EbookReaderActivity, 14),
                NovaUi.dp(this@EbookReaderActivity, 20), NovaUi.dp(this@EbookReaderActivity, 10)
            )
        }
        titleView = TextView(this).apply {
            text = bookTitle.ifBlank { "Book" }
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        header.addView(titleView)
        if (author.isNotBlank()) {
            header.addView(TextView(this).apply {
                text = author
                setTextColor(0xFFC9BBA7.toInt())
                textSize = 13.5f
                typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            })
        }
        chapterLabel = TextView(this).apply {
            setTextColor(0xFFA89880.toInt())
            textSize = 12f
            setPadding(0, NovaUi.dp(this@EbookReaderActivity, 4), 0, 0)
        }
        header.addView(chapterLabel)
        root.addView(header)

        scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                NovaUi.dp(this@EbookReaderActivity, 22), NovaUi.dp(this@EbookReaderActivity, 8),
                NovaUi.dp(this@EbookReaderActivity, 22), NovaUi.dp(this@EbookReaderActivity, 28)
            )
        }
        statusView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        }
        page.addView(statusView)
        bodyView = TextView(this).apply {
            visibility = View.GONE
            setTextColor(0xFFF3EAD9.toInt())
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            textSize = textSizeSp
            setLineSpacing(0f, LINE_SPACING)
        }
        page.addView(bodyView)
        scrollView.addView(page)
        root.addView(scrollView)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                NovaUi.dp(this@EbookReaderActivity, 12), NovaUi.dp(this@EbookReaderActivity, 10),
                NovaUi.dp(this@EbookReaderActivity, 12), NovaUi.dp(this@EbookReaderActivity, 14)
            )
            setBackgroundColor(0xFF241D15.toInt())
        }
        prevButton = readerButton("‹ Earlier") { showChapter(current - 1) }
        bar.addView(prevButton)
        val smaller = readerButton("A−") {
            textSizeSp = (textSizeSp - 1f).coerceAtLeast(MIN_TEXT_SP)
            bodyView.textSize = textSizeSp
            saveTextSize()
        }
        bar.addView(smaller)
        val bigger = readerButton("A+") {
            textSizeSp = (textSizeSp + 1f).coerceAtMost(MAX_TEXT_SP)
            bodyView.textSize = textSizeSp
            saveTextSize()
        }
        bar.addView(bigger)
        nextButton = readerButton("Later ›") { showChapter(current + 1) }
        bar.addView(nextButton)
        root.addView(bar)
        setContentView(root)
    }

    private fun readerButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = getDrawable(com.supernova.launcher.R.drawable.bg_nova_chip)
            setPadding(
                NovaUi.dp(this@EbookReaderActivity, 14),
                NovaUi.dp(this@EbookReaderActivity, 9),
                NovaUi.dp(this@EbookReaderActivity, 14),
                NovaUi.dp(this@EbookReaderActivity, 9)
            )
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                marginStart = NovaUi.dp(this@EbookReaderActivity, 4)
                marginEnd = NovaUi.dp(this@EbookReaderActivity, 4)
            }
            setOnClickListener { onClick() }
        }

    private fun showStatus(message: String) {
        statusView.text = message
        statusView.visibility = View.VISIBLE
        bodyView.visibility = View.GONE
    }

    private fun showChapter(index: Int) {
        if (chapters.isEmpty()) return
        current = index.coerceIn(0, chapters.lastIndex)
        val chapter = chapters[current]
        bodyView.text = chapter.text
        bodyView.textSize = textSizeSp
        bodyView.visibility = View.VISIBLE
        statusView.visibility = View.GONE
        chapterLabel.text = "${chapter.title} · ${current + 1} of ${chapters.size}"
        prevButton.isEnabled = current > 0
        prevButton.alpha = if (current > 0) 1f else 0.35f
        nextButton.isEnabled = current < chapters.lastIndex
        nextButton.alpha = if (current < chapters.lastIndex) 1f else 0.35f
        scrollView.scrollTo(0, 0)
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putInt("chapter_$bookKey", current).apply()
    }

    private fun saveTextSize() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putFloat(KEY_TEXT_SIZE, textSizeSp).apply()
    }

    // -- Loading -----------------------------------------------------------------

    private fun loadBook(url: String): List<Chapter>? = runCatching {
        val file = epubFile(url)
        if (!file.exists() || file.length() == 0L) {
            downloadEpub(url, file) ?: return@runCatching null
        }
        val dir = File(file.parentFile, "book_${file.nameWithoutExtension}")
        unzipGuarded(file, dir)
        readChapters(dir)
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    private fun epubFile(url: String): File {
        val dir = File(cacheDir, "ebooks").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.epub")
    }

    @Suppress("ReturnCount", "NestedBlockDepth")
    private fun downloadEpub(url: String, target: File): File? {
        var current = url
        var hops = 0
        while (hops < MAX_REDIRECTS) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", BROWSER_UA)
                    setRequestProperty("Accept", "application/epub+zip,*/*")
                }
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: return null
                    current = URL(URL(current), location).toString()
                    hops++
                    continue
                }
                if (code !in 200..299) return null
                FileOutputStream(target).use { out ->
                    connection.inputStream.use { it.copyTo(out) }
                }
                return if (target.length() > 0) target else null
            } catch (e: java.io.IOException) {
                com.supernova.launcher.Diagnostics.caught("ebook download", e)
                return null
            } finally {
                connection?.disconnect()
            }
        }
        return null
    }

    // Unzip with a path guard: entries are resolved inside the book's own
    // folder and anything escaping it (a hostile zip-slip) is skipped.
    @Suppress("NestedBlockDepth")
    private fun unzipGuarded(zipFile: File, destDir: File) {
        destDir.mkdirs()
        val root = destDir.canonicalPath
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (outFile.canonicalPath.startsWith(root + File.separator)) {
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out -> zip.copyTo(out) }
                    }
                }
                entry = zip.nextEntry
            }
        }
    }

    // The spine order from the package document, as chapters of plain text.
    private fun readChapters(root: File): List<Chapter>? {
        val opfFile = locateOpf(root) ?: return fallbackChapters(root)
        val opf = opfFile.readText(Charsets.UTF_8)
        val manifest = manifestHrefs(opf)
        val spineIds = Regex("<itemref[^>]*idref=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .findAll(opf).map { it.groupValues[1] }.toList()
        val opfDir = opfFile.parentFile ?: root
        val chapters = spineIds.mapNotNull { id ->
            val href = manifest[id] ?: return@mapNotNull null
            val chapterFile = File(opfDir, href.substringBefore('#'))
            if (!chapterFile.exists()) return@mapNotNull null
            val text = htmlToText(chapterFile.readText(Charsets.UTF_8))
            if (text.isBlank()) null else Chapter(chapterTitle(text, id), text)
        }
        return chapters.ifEmpty { fallbackChapters(root) }
    }

    private fun locateOpf(root: File): File? {
        val container = File(root, "META-INF/container.xml")
        if (container.exists()) {
            val xml = runCatching { container.readText(Charsets.UTF_8) }.getOrNull()
            val fullPath = Regex("full-path=[\"']([^\"']+)[\"']")
                .find(xml.orEmpty())?.groupValues?.getOrNull(1)
            if (!fullPath.isNullOrBlank()) {
                val opf = File(root, fullPath)
                if (opf.exists()) return opf
            }
        }
        return root.walkTopDown().firstOrNull { it.extension.equals("opf", true) }
    }

    private fun manifestHrefs(opf: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        Regex("<item[^>]*>", RegexOption.IGNORE_CASE).findAll(opf).forEach { tag ->
            val body = tag.value
            val id = Regex("id=[\"']([^\"']+)[\"']").find(body)?.groupValues?.getOrNull(1)
            val href = Regex("href=[\"']([^\"']+)[\"']").find(body)?.groupValues?.getOrNull(1)
            if (!id.isNullOrBlank() && !href.isNullOrBlank()) map[id] = href
        }
        return map
    }

    private fun fallbackChapters(root: File): List<Chapter> =
        root.walkTopDown()
            .filter { it.isFile && (it.extension.equals("xhtml", true) || it.extension.equals("html", true)) }
            .sortedBy { it.name }
            .mapNotNull { file ->
                val text = htmlToText(runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: "")
                if (text.isBlank()) null else Chapter(chapterTitle(text, file.nameWithoutExtension), text)
            }
            .toList()

    private fun chapterTitle(text: String, fallback: String): String {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        return if (first.length in 3..80) first else fallback
    }

    // A spine document's words: block tags become breaks, everything else
    // is stripped, entities unescaped, and whitespace settled into
    // readable paragraphs.
    private fun htmlToText(html: String): String {
        val withoutNoise = html
            .replace(Regex("(?is)<(script|style|head|nav)[^>]*>.*?</\\1>"), " ")
            .replace(
                Regex("(?i)</(p|div|h[1-6]|li|tr|section|article|blockquote)>"), "\n\n"
            )
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
        return unescapeHtml(withoutNoise)
            .lines()
            .map { it.replace(Regex("[ \\t\\u00A0]+"), " ").trim() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
            .trim()
    }

    private fun unescapeHtml(text: String): String = text
        .replace("&nbsp;", " ").replace("&amp;", "&")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'")
        .replace(Regex("&#x([0-9a-fA-F]+);")) { match ->
            match.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: match.value
        }
        .replace(Regex("&#(\\d+);")) { match ->
            match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
        }

    companion object {
        const val EXTRA_URL = "ebook_url"
        const val EXTRA_TITLE = "ebook_title"
        const val EXTRA_AUTHOR = "ebook_author"

        private const val PREFS = "ebook_reader"
        private const val KEY_TEXT_SIZE = "reader_text_size"
        private const val PAGE_COLOR = 0xFF17130E.toInt()
        private const val LINE_SPACING = 1.35f
        private const val DEFAULT_TEXT_SP = 18f
        private const val MIN_TEXT_SP = 14f
        private const val MAX_TEXT_SP = 26f
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val MAX_REDIRECTS = 6
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
    }
}
