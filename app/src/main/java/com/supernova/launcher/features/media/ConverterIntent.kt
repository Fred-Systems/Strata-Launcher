package com.supernova.launcher.features.media

// What an attached file is being asked to become, read from the words of
// the message it rides along with ("turn this into audio", "compress to
// 480p", "trim the first 10 seconds", "convert to WebP"). Pure text
// parsing: the chat checks it before anything reaches the model, and the
// conversion itself runs on the device (MediaConverter) — no server, no
// API key.
@Suppress("MagicNumber", "ReturnCount")
object ConverterIntent {

    enum class Op { EXTRACT_AUDIO, CHANGE_QUALITY, TRIM, CONVERT_IMAGE, TO_PDF }

    data class Parsed(
        val op: Op,
        val targetHeight: Int = 0,
        val targetFormat: String = "",
        val startMs: Long = -1,
        val endMs: Long = -1,
        val tailSeconds: Int = 0,
        val removeVideo: Boolean = false,
        val quality: Int = DEFAULT_QUALITY
    )

    const val DEFAULT_QUALITY = 85
    const val DEFAULT_COMPRESS_HEIGHT = 480

    private val VIDEO_EXTS = setOf("mp4", "webm", "mov", "mkv", "3gp", "m4v", "avi")
    private val AUDIO_EXTS = setOf("mp3", "m4a", "aac", "ogg", "wav", "opus", "flac")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic")

    private val HEIGHT_P = Regex("(\\d{3,4})p\\b")
    private val PERCENT = Regex("(\\d{1,3})\\s*%")
    private val STAMP = Regex("(\\d+):(\\d{2})(?::(\\d{2}))?")
    private val SECONDS_RANGE = Regex(
        "(\\d+)\\s*(?:seconds?|secs?|s)\\s*(?:to|-|–)\\s*(\\d+)\\s*(?:seconds?|secs?|s)"
    )
    private val FIRST_LAST = Regex(
        "\\b(first|last)\\s+(\\d+)\\s*(seconds?|secs?|minutes?|mins?)\\b"
    )
    private val TRIM_AMOUNT = Regex(
        "\\b(\\d+)\\s*(seconds?|secs?|minutes?|mins?)\\b"
    )

    private val EXTRACT_PHRASES = listOf(
        "extract audio", "extract the audio", "audio only", "into audio", "to audio", "as audio",
        "audio from this", "audio from the", "strip the video",
        "remove the video", "only the audio", "just the audio"
    )
    private val TRIM_WORDS = listOf("trim", "cut", "clip", "shorten")
    private val COMPRESS_WORDS = listOf("compress", "smaller", "lower quality", "reduce")

    // The conversion the message asks for, or null when it is not a
    // conversion ask at all (then the attachment rides to the model as
    // before).
    @Suppress("CyclomaticComplexMethod")
    fun parse(text: String, mime: String, name: String = ""): Parsed? {
        val t = text.lowercase()
        if (t.isBlank()) return null
        val ext = name.substringAfterLast('.', "").lowercase()
        val isVideo = mime.startsWith("video/") || ext in VIDEO_EXTS
        val isAudio = mime.startsWith("audio/") || ext in AUDIO_EXTS
        val isImage = mime.startsWith("image/") || ext in IMAGE_EXTS
        if (!isVideo && !isAudio && !isImage) return null

        val height = HEIGHT_P.find(t)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val quality = PERCENT.find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.coerceIn(1, 100) ?: DEFAULT_QUALITY
        val wantsExtract = EXTRACT_PHRASES.any { it in t } ||
            (isVideo && Regex("\\b(mp3|m4a|aac)\\b").containsMatchIn(t) &&
                listOf("convert", "extract", "make", "turn").any { it in t })
        val trim = trimSpec(t)

        if (isImage) {
            if ("pdf" in t) return Parsed(Op.TO_PDF, quality = quality)
            val format = imageFormat(t) ?: return null
            return Parsed(Op.CONVERT_IMAGE, targetFormat = format, quality = quality)
        }
        if (!isVideo && !isAudio) return null
        if (trim != null) {
            return Parsed(
                op = Op.TRIM,
                startMs = trim.first,
                endMs = trim.second,
                tailSeconds = trim.third,
                removeVideo = wantsExtract && isVideo
            )
        }
        if (isVideo && wantsExtract) {
            return Parsed(
                Op.EXTRACT_AUDIO,
                targetFormat = if ("mp3" in t) "mp3" else "m4a"
            )
        }
        if (isVideo && (height > 0 || COMPRESS_WORDS.any { it in t })) {
            return Parsed(
                Op.CHANGE_QUALITY,
                targetHeight = if (height > 0) height else DEFAULT_COMPRESS_HEIGHT
            )
        }
        return null
    }

    private fun imageFormat(t: String): String? = when {
        "webp" in t -> "webp"
        "png" in t -> "png"
        "jpg" in t || "jpeg" in t -> "jpg"
        else -> null
    }

    // (startMs, endMs, tailSeconds): -1 ms means "from the start" / "to
    // the end"; tailSeconds asks for the last stretch, resolved against
    // the file's real duration by the converter. Only counts when the
    // message actually talks about trimming/cutting/converting, so
    // "what happens in the first 10 seconds" stays a question.
    @Suppress("CyclomaticComplexMethod")
    private fun trimSpec(t: String): Triple<Long, Long, Int>? {
        val convertish = TRIM_WORDS.any { it in t } || "convert" in t || "extract" in t
        if (!convertish) return null
        val stamps = STAMP.findAll(t).map { stampMs(it) }.toList()
        if (stamps.size >= 2) return Triple(stamps[0], stamps[1], 0)
        SECONDS_RANGE.find(t)?.let { m ->
            val a = m.groupValues[1].toLong() * 1000L
            val b = m.groupValues[2].toLong() * 1000L
            if (b > a) return Triple(a, b, 0)
        }
        FIRST_LAST.find(t)?.let { m ->
            val amount = amountMs(m.groupValues[2].toLong(), m.groupValues[3])
            // "cut the first 10 seconds OFF" (and "cut OFF the first 10
            // seconds") keeps everything after them; "trim the first 10
            // seconds" keeps just those.
            val afterOff = t.substring(m.range.last + 1).trimStart().startsWith("off")
            val before = t.substring(0, m.range.first).trimEnd()
            val beforeOff = before.endsWith("off") || before.endsWith("off the")
            val dropsFirst = m.groupValues[1] == "first" && (afterOff || beforeOff)
            return when {
                m.groupValues[1] == "last" -> Triple(-1L, -1L, (amount / 1000L).toInt())
                dropsFirst -> Triple(amount, -1L, 0)
                else -> Triple(0L, amount, 0)
            }
        }
        if (TRIM_WORDS.any { it in t }) {
            TRIM_AMOUNT.find(t)?.let { m ->
                return Triple(0L, amountMs(m.groupValues[1].toLong(), m.groupValues[2]), 0)
            }
        }
        return null
    }

    private fun amountMs(amount: Long, unit: String): Long =
        if (unit.startsWith("min")) amount * 60_000L else amount * 1000L

    // "1:30" is 90 seconds; "1:02:03" an hour, two minutes, three seconds.
    private fun stampMs(match: MatchResult): Long {
        val a = match.groupValues[1].toLong()
        val b = match.groupValues[2].toLong()
        val c = match.groupValues.getOrNull(3)?.toLongOrNull()
        return if (c != null) ((a * 60 + b) * 60 + c) * 1000L else (a * 60 + b) * 1000L
    }
}
