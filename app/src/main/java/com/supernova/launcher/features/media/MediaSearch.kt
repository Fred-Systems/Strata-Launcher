package com.supernova.launcher.features.media

import android.content.Context
import org.json.JSONObject

// The media system's front door: does this ask belong to it, and if so,
// which fetcher resolves it and what card comes back. The chat calls
// looksMedia() before the model (the same way LiveLookup does for prices
// and news), then resolve() runs the fetchers and hands back one concise
// line plus the card(s) to render under it — no model call, no invented
// URLs, nothing that needs a key or an account.
//
// The categories mirror the tool set the assistant's prompt carries
// (search_media, search_apk, search_wallpaper, system_action,
// search_local_device, run_utility); each one lands on the fetchers below
// or the on-device providers in MediaLocal.
@Suppress(
    "TooManyFunctions", "MagicNumber", "ReturnCount", "LongMethod",
    "CyclomaticComplexMethod", "ComplexCondition", "LargeClass"
)
object MediaSearch {

    data class MediaSearchResult(val answer: String, val cards: List<MediaCard>)

    // -- Does this ask belong to the media system? --------------------------------

    fun looksMedia(text: String): Boolean {
        val t = text.lowercase()
        return mediaQueryFromToolJson(text) != null ||
            MEDIA_PHRASES.any { it in t } ||
            MathProbe.isMath(t) ||
            CURRENCY_VISIBLE.containsMatchIn(t) ||
            pictureAsk(text) != null ||
            APP_DOWNLOAD_INTENT.containsMatchIn(t) ||
            playIntent(t)
    }

    // "Play <anything>" is a media ask: the model used to answer it with
    // a fake tool-call blob ({"type": "media", "query": ...}) or bare
    // words and no card, because the routing only knew "play music / a
    // song". Games stay out (play chess is a chat ask, not a search);
    // a failed music search falls through to a normal chat answer.
    private fun playIntent(t: String): Boolean =
        PLAY_INTENT.containsMatchIn(t) && PLAY_EXCLUDED.none { it in t }

    private val PLAY_INTENT = Regex("\\b(?:play|stream|put on)\\s+\\S+")
    private val PLAY_EXCLUDED = listOf(
        "chess", "tic-tac", "tic tac", "sudoku", "crossword", "video game",
        "board game", "game of ", "hide and seek", "poker", "solitaire"
    )

    // "Download/get/install/find ... app/apk": an open-source app ask,
    // even when the word "apk" never appears ("get me a chess app").
    private val APP_DOWNLOAD_INTENT =
        Regex("\\b(?:download|install|get|find|search for)\\b.{0,40}?\\b(?:apk|apps?|application)\\b")

    // A picture ask: "show me 3 photos of X", "picture of X", "what does
    // X look like". Returns the search words and how many pictures were
    // asked for (1 for a singular ask, 3 for a bare plural, capped at 6).
    @Suppress("MagicNumber")
    internal fun pictureAsk(text: String): Pair<String, Int>? {
        val trimmed = text.trim().trimEnd('?').trim()
        val lookLike = Regex("(?i)^what does (.+?) look like$").matchEntire(trimmed)
        if (lookLike != null) {
            val query = cleanMediaQuery(lookLike.groupValues[1])
            return if (query.isBlank()) null else query to 1
        }
        val noun = Regex("(?i)\\b(pictures?|photos?|images?)\\s+of\\s+").find(trimmed)
            ?: return null
        val rest = trimmed.substring(noun.range.last + 1)
        val query = cleanMediaQuery(rest)
        if (query.isBlank()) return null
        val before = trimmed.substring(0, noun.range.first).trim()
        val numberWord = Regex("(?i)(\\d+|one|two|three|four|five|six|a few|several|some)\\s*$")
            .find(before)?.groupValues?.get(1)?.lowercase()
        val parsed = when (numberWord) {
            "one" -> 1
            "two" -> 2
            "three" -> 3
            "four" -> 4
            "five" -> 5
            "six" -> 6
            "a few" -> 3
            "several" -> 4
            "some" -> 3
            else -> numberWord?.toIntOrNull()
        }
        val plural = noun.groupValues[1].lowercase().endsWith("s")
        val count = (parsed ?: if (plural) 3 else 1).coerceIn(1, 6)
        return query to count
    }

    // A tool-call the chat model was told about but cannot actually make
    // comes back as a raw JSON blob ("{\"query\": \"Frank Sinatra New
    // York New York\"}") with nothing rendered. Recognize that shape
    // (a {"query": ...} object, optionally wrapped in a code fence) and
    // hand the query to the media system, so the ask still gets its
    // player instead of showing as raw text.
    fun mediaQueryFromToolJson(text: String): String? {
        var t = text.trim()
        if (t.startsWith("```")) {
            t = Regex("^```[a-zA-Z]*").replace(t, "").trim()
        }
        if (t.endsWith("```")) t = t.removeSuffix("```").trim()
        if (!t.startsWith("{")) return null
        val match = TOOL_QUERY_PATTERN.find(t) ?: return null
        val query = match.groupValues[1]
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .trim()
        return query.ifBlank { null }
    }

    // A raw tool-call blob's query: {"query": "..."} (or "Query").
    private val TOOL_QUERY_PATTERN =
        Regex("(?:\"query\"|\"Query\")\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")


    // -- Fake cards in model replies ---------------------------------------------
    // The model sometimes answers with marker lines it invented —
    // APP_CARD_JSON: {"packageName": "org.lichess.mobileapp", ...} with a
    // made-up package — or a raw tool-call blob ({"type": "media",
    // "query": ...}). Neither renders as a card. Strata strips both and
    // resolves the real thing itself (the F-Droid/GitHub lookup, the
    // media search), appending genuine MEDIA_CARD_JSON cards — the same
    // stored shape the chat already parses. Real stored cards (lines
    // carrying MEDIA_CARD_JSON:) are never touched.

    private const val REAL_CARD_MARKER = "MEDIA_CARD_JSON:"

    private val APP_CARD_PATTERN = Regex("APP_CARD_JSON:\\s*(\\{[^}\\n]*\\})")
    private val MEDIA_BLOB_PATTERN =
        Regex("\\{\\s*\"(?:type\"\\s*:\\s*\"media\"|query\"\\s*:)[^}\\n]*\\}")

    // Does this assistant text carry a fake marker Strata must replace?
    fun hasFakeReplyMarkers(text: String): Boolean {
        if ("APP_CARD_JSON" in text) return true
        return text.lineSequence().any { line ->
            REAL_CARD_MARKER !in line && MEDIA_BLOB_PATTERN.containsMatchIn(line)
        }
    }

    // The search words of every fake APP_CARD_JSON, in order: an explicit
    // query/title/name when the model gave one, else the package name
    // humanised ("org.lichess.mobileapp" searches as "lichess").
    internal fun fakeAppQueries(text: String): List<String> =
        APP_CARD_PATTERN.findAll(text).mapNotNull { match ->
            val obj = match.groupValues[1]
            jsonStringField(obj, "query")
                ?: jsonStringField(obj, "title")
                ?: jsonStringField(obj, "name")
                ?: jsonStringField(obj, "packageName")?.let { appQueryFromFakePackage(it) }
        }.filter { it.isNotBlank() }.toList()

    // The queries of every raw media tool blob outside real card lines.
    internal fun fakeMediaQueries(text: String): List<String> =
        text.lineSequence()
            .filter { REAL_CARD_MARKER !in it }
            .flatMap { line ->
                MEDIA_BLOB_PATTERN.findAll(line).mapNotNull { match ->
                    TOOL_QUERY_PATTERN.find(match.value)?.groupValues?.get(1)
                        ?.replace("\\\"", "\"")?.replace("\\\\", "\\")?.trim()
                        ?.ifBlank { null }
                }
            }
            .filter { it.isNotBlank() }
            .toList()

    private fun jsonStringField(obj: String, field: String): String? =
        Regex("\"" + Regex.escape(field) + "\"\\s*:\\s*\"([^\"]*)\"")
            .find(obj)?.groupValues?.get(1)?.trim()?.ifBlank { null }

    internal fun appQueryFromFakePackage(pkg: String): String {
        val generic = setOf(
            "com", "org", "net", "io", "app", "android", "mobileapp", "mobile",
            "free", "fdroid", "opensource"
        )
        val parts = pkg.lowercase().split('.')
            .filter { it.isNotBlank() && it !in generic }
        return parts.joinToString(" ").ifBlank { pkg.substringAfterLast('.') }
    }

    // The reply with every fake marker (and any code fence left empty by
    // removing one) taken out. Real MEDIA_CARD_JSON lines pass through.
    internal fun stripFakeReplyMarkers(text: String): String {
        val withoutFakes = text.lineSequence().map { line ->
            if (REAL_CARD_MARKER in line) {
                line
            } else {
                MEDIA_BLOB_PATTERN.replace(APP_CARD_PATTERN.replace(line, ""), "")
            }
        }.toList()
        return dropEmptyFences(withoutFakes)
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    // Lines with code fences removed when the fence held nothing but
    // (now-removed) fake markers; an unclosed fence is kept as written.
    private fun dropEmptyFences(lines: List<String>): List<String> {
        fun isFence(line: String): Boolean = line.trimStart().startsWith("```")
        fun fenceEnd(from: Int): Int {
            var j = from + 1
            while (j < lines.size && !isFence(lines[j])) j++
            return j
        }
        val kept = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            if (!isFence(lines[i])) {
                kept += lines[i]
                i++
            } else {
                val end = fenceEnd(i)
                val hasContent = (i + 1 until end).any { lines[it].isNotBlank() }
                if (end >= lines.size || hasContent) {
                    kept += lines.subList(i, minOf(end + 1, lines.size))
                }
                i = end + 1
            }
        }
        return kept
    }

    // A model reply made honest: fakes stripped, real cards resolved and
    // appended in the stored MEDIA_CARD_JSON shape. Fast path (no fakes)
    // returns the text untouched. Call off the main thread.
    suspend fun sanitizeAssistantReply(context: Context, text: String): String {
        if (!hasFakeReplyMarkers(text)) return text
        val appCards = fakeAppQueries(text).distinct().mapNotNull { query ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                MediaFetchers.searchApk(query)
            }
        }.distinctBy { it.packageName }.map { apkCard(it) }
        val mediaCards = fakeMediaQueries(text).distinct().flatMap { query ->
            resolve(context, "play $query song")?.cards.orEmpty()
        }
        val cards = appCards + mediaCards
        val capped = cards.take(MediaCard.maxCards())
        val visible = stripFakeReplyMarkers(text).ifBlank {
            capped.firstOrNull()?.let { "Here you go — ${it.title}." }
                ?: "I couldn't pull that up just now."
        }
        val stored = capped.joinToString("") {
            "\n" + REAL_CARD_MARKER + " " + it.toJson().toString()
        }
        return visible + stored
    }

    // The apk card for a fetched hit (the chat ask and the reply
    // sanitizer build the same card from the same fetch).
    internal fun apkCard(hit: MediaFetchers.ApkHit): MediaCard {
        val payload = JSONObject()
            .put("source", hit.source)
            .put("versionName", hit.versionName)
        val versionPart = if (hit.versionName.isBlank()) "" else " · v${hit.versionName}"
        return MediaCard(
            mediaType = MediaCard.TYPE_APK,
            title = hit.title,
            subtitle = "${hit.source}$versionPart · open source",
            artworkUrl = hit.iconUrl,
            streamOrDownloadUrl = hit.downloadUrl,
            fileExtension = "apk",
            versionName = hit.versionName,
            packageName = hit.packageName,
            payloadJson = payload
        )
    }

    private val MEDIA_PHRASES = listOf(
        "podcast", "audiobook", "audiobook ", "radio station", "live radio",
        "play music", "play a song", "play song", "some music", "music by",
        "song called", "song name", "stream ", "watch ", "video of", "video about",
        "movie ", "trailer for", "clip of", "epub", "e-book", "free book",
        "download book", "read book", "book by", "novel by", ".apk", "apk ", "fdroid", "f-droid",
        "open source app", "open-source app", "wallpaper", "background picture",
        "set as background", " qr ", "qr code", "wifi qr",
        "recipe for", "recipe of", "how to make ", "how do i make ", "ingredients for",
        "weather in", "forecast for", "forecast in", "temperature in",
        "flashlight", "torch", "do not disturb", "dnd ", "quiet mode",
        "brightness", "volume", "louder", "softer", "quieter", "mute", "unmute",
        "quick toggles", "phone controls", "system settings",
        "turn on the ", "turn off the ", "wifi settings", "wi-fi settings",
        "bluetooth settings", "battery saver", "set a timer", "set timer",
        "timer for", "set an alarm", "set alarm", "alarm for", "alarm at",
        "wake me", "navigate to", "directions to", "open the app", "launch the app",
        "my files", "find file", "find pdf", "search my phone", "my documents",
        "downloaded files", "my contacts", "call ", "phone number of", "number of",
        "message ", "text ", "what is the weather", "weather today", "weather now"
    )

    private val CURRENCY_VISIBLE = Regex(
        "(?:convert\\s+)?[0-9][0-9.,]*\\s*[a-z]{3}\\s+(?:to|in|into)\\s+[a-z]{3}"
    )

    // Strip the politeness and the ask's own words down to what to search.
    private fun stripLeads(text: String, vararg leads: String): String {
        var out = text.trim()
        for (lead in leads) {
            val idx = out.lowercase().indexOf(lead)
            if (idx >= 0) out = out.substring(idx + lead.length)
        }
        return out.trim().trim('?').trim().trim(',').trim()
            .removeSuffix(".").trim()
    }

    // The search words of a media ask: the leading request ("play", "find
    // me a", "can you get") and the category word at either end ("podcast",
    // "song", "episode") come off, the name in between stays. Word-order
    // proof, where a fixed list of phrase leads is not.
    private val ASK_LEAD = Regex(
        "(?i)^(please\\s+)?(can you\\s+)?(could you\\s+)?(i want (?:to )?)?" +
            "(play|find|get|put on|stream|search for|look up|give me|show me|download|fetch)?\\s*" +
            "(me\\s+)?(a|an|the|some)?\\s*"
    )
    private val TRAILING_FILLER = Regex(
        "(?i)\\s+(please|now|for me|on spotify|on youtube)\\s*$"
    )

    private fun cleanMediaQuery(text: String, vararg categoryWords: String): String {
        var out = TRAILING_FILLER.replace(text.trim(), "").trim()
        out = ASK_LEAD.replace(out, "").trim()
        val words = categoryWords.joinToString("|") { Regex.escape(it) }
        if (words.isNotEmpty()) {
            val cat = Regex("(?i)\\b($words)\\b")
            out = cat.replace(out, " ").replace(Regex("\\s+"), " ").trim()
        }
        // Loose connectives left at the ends ("trailer for Dune", "a song by
        // X"): they only pad a search, so they come off the edges.
        val edge = Regex("(?i)^(by|for|of|the|a|an|with|in|on|about|called|named|titled)\\s+")
        var prev = out
        while (edge.containsMatchIn(prev)) prev = edge.replace(prev, "").trim()
        out = prev
        val edgeEnd = Regex("(?i)\\s+(by|for|of|with|in|on)$")
        prev = out
        while (edgeEnd.containsMatchIn(prev)) prev = edgeEnd.replace(prev, "").trim()
        return prev.trim('?', ',', '.', ' ', '\'').trim()
    }

    // -- Resolve ---------------------------------------------------------------------

    suspend fun resolve(context: Context, text: String): MediaSearchResult? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { resolveNow(context, text) }.getOrNull()
        }

    private fun resolveNow(context: Context, text: String): MediaSearchResult? {
        // A raw tool-call blob reaches here as the ask itself: its
        // query is searched in Strata's own words ("play <query>") so
        // the music/video routing below catches it.
        mediaQueryFromToolJson(text)?.let { query ->
            return resolveNow(context, "play $query song")
        }
        val t = text.lowercase()
        // Order matters: the specific categories first, the broad ones last.
        qrResult(text, t)?.let { return it }
        weatherResult(text, t)?.let { return it }
        currencyMathResult(text)?.let { return it }
        recipeResult(text, t)?.let { return it }
        systemResult(context, text, t)?.let { return it }
        localResult(context, text, t)?.let { return it }
        podcastResult(text, t)?.let { return it }
        audiobookResult(text, t)?.let { return it }
        ebookResult(text, t)?.let { return it }
        apkResult(text, t)?.let { return it }
        wallpaperResult(text, t)?.let { return it }
        pictureResult(context, text)?.let { return it }
        radioResult(text, t)?.let { return it }
        musicResult(text, t)?.let { return it }
        videoResult(text, t)?.let { return it }
        return null
    }

    // -- QR codes -----------------------------------------------------------------------

    private fun qrResult(text: String, t: String): MediaSearchResult? {
        if (!("qr" in t)) return null
        val content = stripLeads(text, "make a qr code for ", "make a qr for ", "qr code for ",
            "generate a qr code for ", "generate qr for ", "qr for ", "qr code ", "qr ")
        if (content.isBlank()) {
            return MediaSearchResult(
                "What should the QR code hold? Give me a link, text or a Wi-Fi string.",
                emptyList()
            )
        }
        val payload = JSONObject().put("utility", MediaCard.UTIL_QR).put("text", content)
        return MediaSearchResult(
            "Here's the QR code for that — share it or save it.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_UTILITY,
                    title = "QR code",
                    subtitle = content.take(80),
                    payloadJson = payload
                )
            )
        )
    }

    // -- Weather (a card, with the place the ask names) ------------------------------------

    private fun weatherResult(text: String, t: String): MediaSearchResult? {
        if (!("weather" in t || "forecast" in t || "temperature in" in t)) return null
        val place = stripLeads(
            text, "what is the weather in ", "what's the weather in ", "weather in ",
            "weather for ", "forecast in ", "forecast for ", "temperature in ", "the weather in "
        )
        // No place named: leave it to the device-location lookup (LiveLookup).
        if (place.isBlank()) return null
        val reading = MediaFetchers.weather(place) ?: return null
        val payload = JSONObject()
            .put("utility", MediaCard.UTIL_WEATHER)
            .put("place", reading.place)
            .put("tempC", reading.tempC)
            .put("highC", reading.highC)
            .put("lowC", reading.lowC)
            .put("precipProb", reading.precipProb)
            .put("code", reading.code)
            .put("windKmh", reading.windKmh)
        return MediaSearchResult(
            "Here's the weather for ${reading.place}.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_UTILITY,
                    title = "Weather · ${reading.place}",
                    subtitle = "Today",
                    payloadJson = payload
                )
            )
        )
    }

    // -- Currency and math ------------------------------------------------------------------

    private fun currencyMathResult(text: String): MediaSearchResult? {
        val currency = MediaFetchers.currency(text)
        if (currency != null) {
            val payload = JSONObject()
                .put("utility", MediaCard.UTIL_CURRENCY_MATH)
                .put("kind", "currency")
                .put("expression", "${MediaMath.format(currency.amount)} ${currency.from} to ${currency.to}")
                .put("result", MediaMath.format(currency.converted))
                .put("unit", currency.to)
                .put("rate", MediaMath.format(currency.rate))
            return MediaSearchResult(
                "${MediaMath.format(currency.amount)} ${currency.from} is " +
                    "${MediaMath.format(currency.converted)} ${currency.to}.",
                listOf(
                    MediaCard(
                        mediaType = MediaCard.TYPE_UTILITY,
                        title = "Currency",
                        subtitle = "${currency.from} → ${currency.to}",
                        payloadJson = payload
                    )
                )
            )
        }
        val solved = MediaMath.solve(text) ?: return null
        val payload = JSONObject()
            .put("utility", MediaCard.UTIL_CURRENCY_MATH)
            .put("kind", "math")
            .put("expression", solved.expression)
            .put("result", solved.display)
            .put("unit", "")
        return MediaSearchResult(
            "${solved.expression} = ${solved.display}.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_UTILITY,
                    title = "Math",
                    subtitle = solved.expression,
                    payloadJson = payload
                )
            )
        )
    }

    // -- Recipes ------------------------------------------------------------------------------

    private fun recipeResult(text: String, t: String): MediaSearchResult? {
        if (!("recipe" in t || "ingredients for" in t || "how to make" in t || "how do i make" in t)) {
            return null
        }
        val dish = cleanMediaQuery(
            text.replace(Regex("(?i)^how (do i |can i |would i )?(make|cook|bake)\\s+"), "")
                .replace(Regex("(?i)^ingredients for\\s+"), ""),
            "recipe", "recipes", "ingredients", "for", "of"
        ).trim()
        if (dish.isBlank()) return null
        val hit = MediaFetchers.searchRecipe(dish) ?: return null
        val ingredients = org.json.JSONArray()
        hit.ingredients.forEach { (name, measure) ->
            ingredients.put(JSONObject().put("name", name).put("measure", measure))
        }
        val payload = JSONObject()
            .put("utility", MediaCard.UTIL_RECIPE)
            .put("name", hit.name)
            .put("thumbnail", hit.thumbnail)
            .put("instructions", hit.instructions)
            .put("ingredients", ingredients)
            .put("youtubeUrl", hit.youtubeUrl)
            .put("sourceUrl", hit.sourceUrl)
        return MediaSearchResult(
            "Here's how to make ${hit.name}.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_UTILITY,
                    title = hit.name,
                    subtitle = "Recipe · ${hit.ingredients.size} ingredients",
                    artworkUrl = hit.thumbnail,
                    payloadJson = payload
                )
            )
        )
    }

    // -- System controls ------------------------------------------------------------------------

    private fun systemResult(context: Context, text: String, t: String): MediaSearchResult? {
        // Explicit toggles run at once; the panel is for "show me the controls".
        val torchOn = Regex("\\b(turn on|switch on|enable|light)\\b.*\\b(flashlight|torch)|" +
            "\\b(flashlight|torch)\\b.*\\bon\\b").containsMatchIn(t)
        val torchOff = Regex("\\b(turn off|disable|put away)\\b.*\\b(flashlight|torch)|" +
            "\\b(flashlight|torch)\\b.*\\boff\\b").containsMatchIn(t)
        if (torchOn || torchOff) {
            if (!MediaLocal.torchAvailable(context)) {
                return MediaSearchResult("This phone has no flashlight I can reach.", emptyList())
            }
            val ok = MediaLocal.setTorch(context, torchOn)
            return MediaSearchResult(
                if (ok)(if (torchOn) "Flashlight is on." else "Flashlight is off.")
                else "The flashlight is busy in another app right now.",
                emptyList()
            )
        }
        val dndOn = Regex("\\b(enable|turn on|start|activate)\\b.*\\b(do not disturb|dnd|quiet)|" +
            "\\b(do not disturb|dnd|quiet mode)\\b.*\\bon\\b").containsMatchIn(t)
        val dndOff = Regex("\\b(disable|turn off|stop|end)\\b.*\\b(do not disturb|dnd|quiet)|" +
            "\\b(do not disturb|dnd|quiet mode)\\b.*\\boff\\b").containsMatchIn(t)
        if (dndOn || dndOff) {
            if (!MediaLocal.canChangeDnd(context)) {
                return MediaSearchResult(
                    "I need the Do-not-disturb access for Strata to change that — open it from the controls card.",
                    listOf(MediaLocal.togglesCard(context))
                )
            }
            val ok = MediaLocal.setDnd(context, dndOn)
            return MediaSearchResult(
                if (ok) (if (dndOn) "Do not disturb is on." else "Do not disturb is off.")
                else "I couldn't change the sound policy.",
                emptyList()
            )
        }
        // Volume: "lower the volume", "volume up", "set volume to 50%",
        // "mute it". Direct asks run at once (the system panel shows);
        // anything vaguer gets the controls card with a volume slider.
        volumeResult(context, t)?.let { return it }
        // The clock's timer and alarm: parse the time, open the system screen.
        parseTimerSeconds(t)?.let { seconds ->
            val ok = MediaLocal.openTimer(context, seconds)
            return MediaSearchResult(
                if (ok) "Opening the timer — confirm it in the clock app."
                else "I couldn't open the timer.",
                emptyList()
            )
        }
        parseAlarmTime(t)?.let { (hour, minute) ->
            val ok = MediaLocal.openAlarm(context, hour, minute)
            return MediaSearchResult(
                if (ok) "Opening the alarm — confirm it in the clock app."
                else "I couldn't open the alarm.",
                emptyList()
            )
        }
        // Settings deep links.
        settingsDeepLink(t)?.let { (label, action) ->
            val intent = MediaLocal.settingsIntent(action)
            return if (intent != null && runCatching {
                    context.startActivity(intent); true
                }.getOrDefault(false)) {
                MediaSearchResult("Opening $label settings.", emptyList())
            } else {
                MediaSearchResult("I couldn't open $label settings on this phone.", emptyList())
            }
        }
        // "Open/launch <app>".
        val openApp = Regex("\\b(open|launch|start)\\b.{0,20}\\b(app)?\\b").containsMatchIn(t) &&
            ("open " in t || "launch " in t) &&
            !("open source" in t || "open the file" in t)
        if (openApp) {
            val name = stripLeads(text, "open the app ", "open app ", "launch the app ", "launch app ",
                "open ", "launch ", "start ")
            val pkg = MediaLocal.findApp(context, name)
            if (pkg != null && MediaLocal.openApp(context, pkg)) {
                return MediaSearchResult("Opening $name.", emptyList())
            }
            // Not clearly an app launch: fall through to the controls card.
        }
        // Navigate somewhere.
        val nav = Regex("\\b(navigate|directions|drive|take me)\\b.{0,10}\\b(to)?\\b").containsMatchIn(t)
        if (nav && ("navigate to" in t || "directions to" in t || "take me to" in t)) {
            val place = stripLeads(text, "navigate to ", "directions to ", "take me to ", "navigate ")
            if (place.isNotBlank() && MediaLocal.navigate(context, place)) {
                return MediaSearchResult("Opening maps for $place.", emptyList())
            }
        }
        // The panel itself.
        if ("quick toggles" in t || "phone controls" in t || "system settings" in t ||
            "show me the controls" in t || "toggles" in t
        ) {
            return MediaSearchResult(
                "Here are the phone controls.",
                listOf(MediaLocal.togglesCard(context))
            )
        }
        return null
    }

    // The volume asks. Null when the text is not one — the caller falls
    // through to timers, settings and the controls panel.
    private fun volumeResult(context: Context, t: String): MediaSearchResult? {
        val percent = Regex("(\\d{1,3})\\s*(%|percent)").find(t)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { "volume" in t || "sound" in t || "audio" in t }
        if (percent != null) {
            return if (MediaLocal.setVolumePercent(context, percent)) {
                MediaSearchResult("Volume set to ${MediaLocal.volumePercent(context)}%.", emptyList())
            } else {
                MediaSearchResult("I couldn't change the volume.", emptyList())
            }
        }
        val mute = Regex("\\b(mute|silence|silence it)\\b").containsMatchIn(t) &&
            ("volume" in t || "sound" in t || "it" in t || "music" in t)
        val unmute = Regex("\\bunmute\\b").containsMatchIn(t)
        if (mute || unmute) {
            val ok = MediaLocal.setMuted(context, mute)
            return MediaSearchResult(
                when {
                    !ok -> "I couldn't change the volume."
                    mute -> "Sound muted."
                    else -> "Sound back on."
                },
                emptyList()
            )
        }
        val up = Regex("\\b(volume up|turn.*up|louder|raise.*volume|increase.*volume|more volume)\\b")
            .containsMatchIn(t) && ("volume" in t || "louder" in t)
        val down = Regex("\\b(volume down|turn.*down|lower.*volume|softer|quieter|decrease.*volume|reduce.*volume)\\b")
            .containsMatchIn(t) && ("volume" in t || "softer" in t || "quieter" in t)
        if (up || down) {
            val nowPercent = MediaLocal.adjustVolume(context, up)
            return MediaSearchResult(
                if (nowPercent >= 0) "Volume ${if (up) "up" else "down"} — now at $nowPercent%."
                else "I couldn't change the volume.",
                emptyList()
            )
        }
        // A bare "volume" with no direction is a controls ask, not an error:
        // the panel answers it with the slider.
        if ("volume" in t) {
            return MediaSearchResult(
                "Here's the volume controls.",
                listOf(MediaLocal.togglesCard(context))
            )
        }
        return null
    }

    private fun settingsDeepLink(t: String): Pair<String, String>? = when {
        "wifi" in t || "wi-fi" in t -> "Wi-Fi" to android.provider.Settings.ACTION_WIFI_SETTINGS
        "bluetooth" in t -> "Bluetooth" to android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
        "battery saver" in t || "power saver" in t ->
            "Battery saver" to "android.settings.BATTERY_SAVER_SETTINGS"
        "airplane" in t || "aeroplane" in t ->
            "Airplane" to android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS
        "mobile data" in t || "cellular" in t ->
            "Mobile data" to android.provider.Settings.ACTION_DATA_ROAMING_SETTINGS
        " hotspot" in t || "tethering" in t ->
            "Hotspot" to android.provider.Settings.ACTION_WIRELESS_SETTINGS
        else -> null
    }

    // "timer for 10 minutes", "30 second timer", "timer 5 min".
    private fun parseTimerSeconds(t: String): Long? {
        if (!("timer" in t)) return null
        val match = Regex("(\\d+)\\s*(second|sec|minute|min|hour|hr)").find(t) ?: return null
        val amount = match.groupValues[1].toLongOrNull() ?: return null
        return when (match.groupValues[2]) {
            "second", "sec" -> amount
            "minute", "min" -> amount * 60
            else -> amount * 3600
        }
    }

    // "alarm for 7:30", "alarm at 7am", "wake me at 6:45".
    private fun parseAlarmTime(t: String): Pair<Int, Int>? {
        if (!("alarm" in t || "wake me" in t)) return null
        val match = Regex("(\\d{1,2})\\s*[:.h]?\\s*(\\d{2})?\\s*(am|pm)?").find(
            t.substringAfterLast(" for ").substringAfterLast(" at ").substringAfterLast("wake me at ")
                .ifBlank { t }
        ) ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: 0
        when (match.groupValues[3]) {
            "pm" -> if (hour < 12) hour += 12
            "am" -> if (hour == 12) hour = 0
        }
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour to minute
    }

    // -- Local files and contacts ----------------------------------------------------------------

    private fun localResult(context: Context, text: String, t: String): MediaSearchResult? {
        // Contacts: only the specific asks, never a stray "number of" or a
        // "call me back".
        val wantsContacts = ("call " in t || "phone number of" in t || "phone number for" in t ||
            "message " in t || "text " in t || "my contacts" in t || "find contact" in t) &&
            !("call " in t && ("back" in t || "me" == stripLeads(text, "call ").lowercase()))
        val wantsFiles = ("my files" in t || "find file" in t || "find pdf" in t ||
            "search my phone" in t || "my documents" in t || "downloaded files" in t ||
            "find a file" in t || "find the file" in t || "my downloads" in t)
        if (!wantsContacts && !wantsFiles) return null
        if (wantsContacts) {
            val name = stripLeads(text, "call ", "phone number of ", "phone number for ",
                "message ", "text ", "find contact ", "contact ", "my contacts ")
            // "call me back", "text me later": not a contact ask — leave it
            // to the model rather than searching for a person named "me".
            if (name.isBlank() || name.lowercase() in CONTACT_FILLER || name.length < 2) {
                return null
            }
            if (!MediaLocal.hasContactsPermission(context)) {
                val payload = JSONObject()
                    .put("finder", MediaCard.FINDER_CONTACTS)
                    .put("needsPermission", true)
                    .put("query", name)
                return MediaSearchResult(
                    "I need the Contacts permission to search them — tap Allow on the next prompt.",
                    listOf(
                        MediaCard(
                            mediaType = MediaCard.TYPE_LOCAL_FINDER,
                            title = "Contacts",
                            subtitle = name,
                            payloadJson = payload
                        )
                    )
                )
            }
            val hits = MediaLocal.searchContacts(context, name)
            // Nothing matched: this may never have been a contact ask ("the
            // number of people..."), so hand it back to the model rather
            // than answering for a search that was not asked for.
            if (hits.isEmpty()) return null
            return finderCard("Contacts", name, hits,
                "Here ${if (hits.size == 1) "is" else "are"} ${hits.size} " +
                    "match${if (hits.size == 1) "" else "es"}.")
        }
        val broad = ("my files" in t || "my documents" in t || "downloaded files" in t ||
            "my downloads" in t)
        val query = stripLeads(text, "find file ", "find pdf ", "find a file ", "find the file ",
            "search my phone for ", "search my files for ", "my documents ", "my files ",
            "downloaded files ", "my downloads ", "find ")
        val hits = MediaLocal.searchFiles(context, query.ifBlank { "pdf" })
        if (hits.isEmpty()) {
            // A named search that found nothing is worth saying; a stray
            // trigger is not — let the model take those.
            if (!broad && query.isBlank()) return null
            return MediaSearchResult(
                "No file matching \"${query.ifBlank { "that" }}\" that Strata is allowed to see. " +
                    "Files apps downloaded show up once their folder is granted.",
                emptyList()
            )
        }
        return finderCard("Files", query, hits,
            "Here ${if (hits.size == 1) "is" else "are"} ${hits.size} " +
                "match${if (hits.size == 1) "" else "es"}.")
    }

    // Words that turn a "call/text/message X" into something that is not a
    // person: the ask falls back to the model instead of a contact search.
    private val CONTACT_FILLER = setOf(
        "me", "you", "back", "later", "it", "up", "again", "now", "there", "here",
        "a message", "an sms", "my phone", "voicemail"
    )

    private fun finderCard(
        title: String,
        query: String,
        hits: List<MediaLocal.LocalEntry>,
        answer: String
    ): MediaSearchResult {
        val entries = org.json.JSONArray()
        hits.forEach { entry ->
            entries.put(
                JSONObject()
                    .put("name", entry.name)
                    .put("detail", entry.detail)
                    .put("uri", entry.uri)
                    .put("phone", entry.phone)
                    .put("kind", entry.kind)
            )
        }
        val payload = JSONObject()
            .put("finder", if (title == "Contacts") MediaCard.FINDER_CONTACTS else MediaCard.FINDER_FILES)
            .put("query", query)
            .put("entries", entries)
        return MediaSearchResult(
            answer,
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_LOCAL_FINDER,
                    title = title,
                    subtitle = query,
                    payloadJson = payload
                )
            )
        )
    }

    // -- Podcasts ----------------------------------------------------------------------------------

    private fun podcastResult(text: String, t: String): MediaSearchResult? {
        if (!("podcast" in t)) return null
        // "episode 142", "the episode about X": the episode ask rides along.
        var episodeQuery: String? = null
        val epMatch = Regex("\\bepisode\\s+(?:number\\s+)?([0-9]+|about\\s+[a-z0-9' -]+|latest)",
            RegexOption.IGNORE_CASE).find(text)
        if (epMatch != null) {
            episodeQuery = epMatch.groupValues[1].trim()
        }
        val query = cleanMediaQuery(text, "podcast", "podcasts", "show", "episode", "episodes")
        if (query.isBlank()) return null
        val show = MediaFetchers.searchPodcastShow(query) ?: return null
        val episodes = MediaFetchers.podcastEpisodes(show.feedUrl)
        val episode = MediaFetchers.playableEpisode(episodes, episodeQuery)
            ?: return MediaSearchResult(
                "I found the show \"${show.name}\" but it has no downloadable episodes right now.",
                emptyList()
            )
        return MediaSearchResult(
            "Here's ${episode.title} from ${show.name}.",
            listOf(MediaFetchers.podcastCard(show, episode))
        )
    }

    // -- Audiobooks ----------------------------------------------------------------------------------

    private fun audiobookResult(text: String, t: String): MediaSearchResult? {
        if (!("audiobook" in t || "audio book" in t)) return null
        val query = cleanMediaQuery(text, "audiobook", "audiobooks", "audio book", "audio books")
        if (query.isBlank()) return null
        val hit = MediaFetchers.searchAudiobook(query) ?: return null
        val payload = JSONObject()
            .put("book", hit.title)
            .put("author", hit.author)
            .put("chapters", hit.chapters)
        return MediaSearchResult(
            "Here's \"${hit.title}\" by ${hit.author} — ${hit.chapters} chapters, starting with the first.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_AUDIO,
                    title = hit.title,
                    subtitle = "${hit.author} · Audiobook · ${hit.chapters} chapters",
                    artworkUrl = hit.artworkUrl,
                    streamOrDownloadUrl = hit.streamUrl,
                    fileExtension = "mp3",
                    payloadJson = payload
                )
            )
        )
    }

    // -- Ebooks ----------------------------------------------------------------------------------------

    private fun ebookResult(text: String, t: String): MediaSearchResult? {
        if (!("epub" in t || "e-book" in t || "free book" in t || "download book" in t ||
                "book by" in t || "read book" in t
            )
        ) return null
        val query = cleanMediaQuery(text, "ebook", "ebooks", "epub", "book", "books", "novel")
        if (query.isBlank()) return null
        val hit = MediaFetchers.searchEbook(query) ?: return null
        return MediaSearchResult(
            "\"${hit.title}\" by ${hit.author} is free — download the EPUB below.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_EBOOK,
                    title = hit.title,
                    subtitle = hit.author,
                    artworkUrl = hit.coverUrl,
                    streamOrDownloadUrl = hit.downloadUrl,
                    fileExtension = "epub",
                    payloadJson = JSONObject().put("author", hit.author)
                )
            )
        )
    }

    // -- APKs -------------------------------------------------------------------------------------------

    private fun apkResult(text: String, t: String): MediaSearchResult? {
        if (!(".apk" in t || " apk" in t || "apk " in t || "fdroid" in t || "f-droid" in t ||
                "open source app" in t || "open-source app" in t ||
                APP_DOWNLOAD_INTENT.containsMatchIn(t)
            )
        ) return null
        val query = cleanMediaQuery(text, "apk", "apks", "app", "apps", "fdroid", "f-droid")
        if (query.isBlank()) return null
        val hit = MediaFetchers.searchApk(query) ?: return null
        return MediaSearchResult(
            "Found ${hit.title} on ${hit.source} — download it, or install it straight away.",
            listOf(apkCard(hit))
        )
    }

    // -- Wallpapers -----------------------------------------------------------------------------------------

    private fun wallpaperResult(text: String, t: String): MediaSearchResult? {
        if (!("wallpaper" in t || "background picture" in t || "set as background" in t)) return null
        val source = if ("nasa" in t || "apod" in t || "astronomy" in t || "space picture" in t) {
            "nasa_apod"
        } else {
            null
        }
        val query = cleanMediaQuery(text, "wallpaper", "wallpapers", "background", "picture", "photo")
        val searchQuery = if (source == "nasa_apod") "astronomy" else query.ifBlank { "nature" }
        val hit = MediaFetchers.searchWallpaper(searchQuery, source) ?: return null
        return MediaSearchResult(
            "Here's a ${hit.source} picture — set it as your wallpaper or keep it.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_WALLPAPER,
                    title = hit.title,
                    subtitle = hit.source,
                    artworkUrl = hit.imageUrl,
                    streamOrDownloadUrl = hit.imageUrl,
                    fileExtension = "jpg",
                    payloadJson = JSONObject().put("credit", hit.credit)
                )
            )
        )
    }

    // -- Pictures ------------------------------------------------------------------------------------------

    // "Show me a picture of X": the unified image search's verified
    // photos as image cards (full-width, source/credit caption). The
    // optional Brave key (saved in AI settings) widens the sources;
    // without it Brave is skipped silently.
    private fun pictureResult(context: Context, text: String): MediaSearchResult? {
        val (query, count) = pictureAsk(text) ?: return null
        if (query.isBlank()) return null
        val braveKey = com.supernova.launcher.features.FeatureStore.apiKey(context, "brave")
        val hits = UnifiedImages.searchVerifiedImages(
            context, query, braveKey, preferLandscape = false, count = count
        )
        if (hits.isEmpty()) return null
        val cards = hits.map { hit ->
            val caption = listOfNotNull(
                hit.source.ifBlank { null },
                hit.license.ifBlank { null }?.let { "License: $it" },
                hit.credit.ifBlank { null }
            ).joinToString(" · ")
            MediaCard(
                mediaType = MediaCard.TYPE_IMAGE,
                title = hit.title.ifBlank { query },
                subtitle = caption,
                artworkUrl = hit.thumbnailUrl.ifBlank { hit.url },
                streamOrDownloadUrl = hit.url,
                fileExtension = hit.ext,
                payloadJson = JSONObject()
                    .put("source", hit.source)
                    .put("license", hit.license)
                    .put("credit", hit.credit)
                    .put("pageUrl", hit.pageUrl)
                    .put("width", hit.width)
                    .put("height", hit.height)
            )
        }
        val answer = if (hits.size == 1) {
            "Here's a picture of $query."
        } else {
            "Here are ${hits.size} pictures of $query."
        }
        return MediaSearchResult(answer, cards)
    }

    // -- Radio ---------------------------------------------------------------------------------------------

    private fun radioResult(text: String, t: String): MediaSearchResult? {
        if (!("radio" in t || "station" in t)) return null
        val query = cleanMediaQuery(text, "radio", "station", "stations", "live", "fm", "am")
        if (query.isBlank()) return null
        val stations = MediaFetchers.searchRadio(query)
        val station = stations.firstOrNull() ?: return null
        return MediaSearchResult(
            "Live from ${station.name}.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_AUDIO,
                    title = station.name,
                    subtitle = "Live radio",
                    artworkUrl = station.favicon,
                    streamOrDownloadUrl = station.streamUrl,
                    isLiveStream = true,
                    payloadJson = JSONObject().put("radio", true)
                )
            )
        )
    }

    // -- Music ---------------------------------------------------------------------------------------------

    private fun musicResult(text: String, t: String): MediaSearchResult? {
        val playMusic = Regex("\\b(play|stream)\\b.{0,30}\\b(music|song|track|by)\\b").containsMatchIn(t) ||
            "some music" in t || "music by" in t || "song called" in t || "song name" in t ||
            (playIntent(t) && listOf("video", "trailer", "movie", "clip").none { it in t })
        if (!playMusic) return null
        val query = cleanMediaQuery(text, "song", "songs", "track", "tracks", "music", "tune")
        if (query.isBlank()) return null
        val hit = MediaFetchers.searchMusic(query) ?: return null
        return MediaSearchResult(
            "Playing ${hit.title}${hit.artist.ifBlank { "" }}.",
            listOf(
                MediaCard(
                    mediaType = MediaCard.TYPE_AUDIO,
                    title = hit.title,
                    subtitle = hit.artist.ifBlank { "Music" },
                    artworkUrl = hit.artworkUrl,
                    streamOrDownloadUrl = hit.streamUrl,
                    fileExtension = "mp3",
                    payloadJson = JSONObject().put("artist", hit.artist)
                )
            )
        )
    }

    // -- Videos --------------------------------------------------------------------------------------------

    private fun videoResult(text: String, t: String): MediaSearchResult? {
        if (!("watch " in t || "video" in t || "movie " in t || "trailer" in t || "clip" in t)) {
            return null
        }
        val query = cleanMediaQuery(text, "video", "videos", "movie", "movies", "trailer", "clip", "clips")
        if (query.isBlank()) return null
        // One search across every open provider, length-matched to the
        // ask ("full movie" wants an hour-plus, a clip wants short):
        // up to three verified cards, so the choice is between links
        // that play, never dead ones.
        val hits = MediaFetchers.searchVideos(query, VideoDurationType.fromText(t))
        if (hits.isEmpty()) return null
        return MediaSearchResult(
            if (hits.size == 1) {
                "Here's a video — play it here, or watch it full screen."
            } else {
                "Here are a few videos — play one here, or watch it full screen."
            },
            hits
        )
    }
}

// A math ask that isn't currency: "what is 12*8", "calculate (3+4)^2",
// or a bare expression. Kept apart so looksMedia stays a cheap check.
@Suppress("ReturnCount", "MagicNumber")
private object MathProbe {
    fun isMath(t: String): Boolean {
        if (!Regex("[0-9]").containsMatchIn(t)) return false
        val hasOperator = Regex("[+\\-*/^%]|\\b(plus|minus|times|multiplied by|divided by|plus|minus)\\b")
            .containsMatchIn(t)
        if (!hasOperator) return false
        val explicit = Regex("\\b(what is|what's|calculate|compute|evaluat|how much is)\\b")
            .containsMatchIn(t)
        if (explicit) return true
        // A bare expression: digits and operators, a couple of words at most.
        val words = t.split(Regex("\\W+")).filter { it.isNotBlank() }
        return words.size <= 4 &&
            MediaMath.evalArithmetic(t.replace("plus", "+").replace("minus", "-")
                .replace("times", "*").replace("divided by", "/")) != null
    }
}
