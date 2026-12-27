package com.supernova.launcher.features

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

// Reads assistant answers aloud through the system's text-to-speech engine.
// Started lazily on first use; if the phone has no voice engine, speak()
// reports failure and callers say so instead of staying silent. Markdown is
// stripped first (links read as their text, image syntax and code fences
// dropped) so what is heard is the answer, not the markup.
object Speaker {

    private var tts: TextToSpeech? = null
    private var ready: Boolean = false
    private var pending: String? = null
    private var appContext: Context? = null

    fun available(): Boolean = ready

    // Speaks [text]; false when no voice engine is ready (callers toast).
    // Long answers are queued sentence by sentence so nothing is cut off.
    fun speak(context: Context, text: String): Boolean {
        val clean = cleanForSpeech(text)
        val engine = if (clean.isBlank()) null else ensure(context)
        val spoken = if (engine == null || clean.isBlank()) {
            false
        } else if (!ready) {
            pending = clean
            true
        } else {
            speakNow(engine, clean)
            true
        }
        return spoken
    }

    fun stop() {
        runCatching { tts?.stop() }
        pending = null
    }

    private fun ensure(context: Context): TextToSpeech? {
        appContext = context.applicationContext
        tts?.let { return it }
        var created: TextToSpeech? = null
        created = TextToSpeech(context.applicationContext) { status ->
            val engine = created
            if (status == TextToSpeech.SUCCESS && engine != null) {
                val lang = engine.setLanguage(Locale.getDefault())
                ready = lang != TextToSpeech.LANG_NOT_SUPPORTED &&
                    lang != TextToSpeech.LANG_MISSING_DATA
                pending?.let { speakNow(engine, it) }
                pending = null
            }
        }
        tts = created
        return created
    }

    private fun speakNow(engine: TextToSpeech, text: String) {
        engine.stop()
        val chunks = text.chunked(MAX_CHUNK)
        chunks.forEachIndexed { index, chunk ->
            engine.speak(
                chunk,
                if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                null,
                "strata-$index"
            )
        }
    }

    // Plain speech: markdown images/links reduced to their words, code and
    // tables flattened, machinery lines (AVATAR_JSON/CHART_JSON) dropped.
    fun cleanForSpeech(text: String): String {
        val noCode = text
            .replace(Regex("```[a-zA-Z]*\\n?"), "\n")
            .replace("```", "\n")
        val noMachinery = noCode.lineSequence()
            .filter { !it.contains("AVATAR_JSON:") && !it.startsWith("CHART_JSON:") }
            .joinToString("\n")
        val noImages = Regex("!\\[[^\\]]*]\\([^)]*\\)").replace(noMachinery, " ")
        val linksOnly = Regex("\\[([^\\]]+)]\\([^)]*\\)").replace(noImages, "$1")
        val stripped = linksOnly
            .replace(Regex("(?m)^#{1,6}\\s*"), "")
            .replace("**", "").replace("__", "")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("[|]"), ", ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return stripped.take(MAX_CHARS)
    }

    private const val MAX_CHUNK = 900
    private const val MAX_CHARS = 6000
}
