package com.supernova.launcher.features

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

// Live answers without a model round trip: stock and crypto quotes with
// history (Yahoo Finance chart API, free, no key) and headlines (DuckDuckGo Lite). A chat
// turn that asks for one of these gets the fetched numbers as its reply —
// plus a CHART_JSON line the chat renders as an interactive chart card.
@Suppress("ReturnCount", "MagicNumber", "LongMethod", "CyclomaticComplexMethod", "TooManyFunctions")
object LiveLookup {

    data class ChartData(
        val symbol: String,
        val label: String,
        val unit: String,
        val closes: List<Double>,
        val startEpochDay: Long,
        val stepDays: Int,
        val changePct: Double
    ) {
        fun toJson(): JSONObject {
            val json = JSONObject()
            json.put("symbol", symbol)
            json.put("label", label)
            json.put("unit", unit)
            val arr = org.json.JSONArray()
            closes.forEach { arr.put(it) }
            json.put("closes", arr)
            json.put("startDay", startEpochDay)
            json.put("stepDays", stepDays)
            json.put("changePct", changePct)
            return json
        }

        companion object {
            fun fromJson(json: JSONObject): ChartData? {
                val arr = json.optJSONArray("closes") ?: return null
                if (arr.length() < 2) return null
                val closes = (0 until arr.length()).map { arr.optDouble(it) }
                return ChartData(
                    symbol = json.optString("symbol"),
                    label = json.optString("label"),
                    unit = json.optString("unit", "$"),
                    closes = closes,
                    startEpochDay = json.optLong("startDay"),
                    stepDays = json.optInt("stepDays", 1).coerceAtLeast(1),
                    changePct = json.optDouble("changePct")
                )
            }
        }
    }

    data class LiveResult(val answer: String, val chart: ChartData? = null)

    private val CRYPTO = mapOf(
        "bitcoin" to "BTC-USD", "btc" to "BTC-USD",
        "ethereum" to "ETH-USD", "ether" to "ETH-USD", "eth" to "ETH-USD",
        "solana" to "SOL-USD", "sol" to "SOL-USD",
        "dogecoin" to "DOGE-USD", "doge" to "DOGE-USD",
        "xrp" to "XRP-USD", "ripple" to "XRP-USD",
        "cardano" to "ADA-USD", "ada" to "ADA-USD",
        "litecoin" to "LTC-USD", "ltc" to "LTC-USD"
    )

    private val COMPANIES = mapOf(
        "apple" to "aapl.us", "tesla" to "tsla.us", "nvidia" to "nvda.us",
        "microsoft" to "msft.us", "amazon" to "amzn.us", "alphabet" to "googl.us",
        "google" to "googl.us", "meta" to "meta.us", "facebook" to "meta.us",
        "netflix" to "nflx.us", "amd" to "amd.us", "intel" to "intc.us",
        "berkshire" to "brk-b.us", "jpmorgan" to "jpm.us", "walmart" to "wmt.us"
    )

    private val TICKER = Regex("\\b[A-Z]{1,5}\\b")
    private val PRICE_WORDS = listOf("price", "stock", "share", "shares", "quote", "worth", "trading", "market")

    // Phrasings that ask about what is happening now, so the ask goes to the
    // live news fetch rather than the model's (possibly stale) training.
    private val CURRENT_EVENTS_PHRASES = listOf(
        "latest", "what's going on", "whats going on", "going on with", "happening with",
        "happening now", "update on", "updates on", "current events", "today's news",
        "news today", "is it still", "are they still", "is he still", "is she still",
        "still going on", "what's new", "whats new", "the news", "recent news"
    )

    fun looksLive(query: String): Boolean {
        val lower = query.lowercase()
        if ("news" in lower || "headline" in lower || "headlines" in lower) return true
        val weatherAsk = listOf("weather", "temperature", "forecast", "raining").any { it in lower }
        if (weatherAsk) return true
        val convertAsk = "convert" in lower || CURRENCY_PATTERN.containsMatchIn(lower)
        if (convertAsk || "wikipedia" in lower || "what time" in lower) return true
        val cryptoHit = CRYPTO.keys.any { it in lower }
        val priced = listOf("price", "worth", "$", "cost").any { it in lower }
        if (cryptoHit && priced) return true
        if (cryptoHit && lower.split(Regex("[^a-z]+")).any { it in CRYPTO }) return true
        val companyHit = COMPANIES.keys.any { it in lower }
        if (companyHit && PRICE_WORDS.any { it in lower }) return true
        val ticker = TICKER.findAll(query).firstOrNull { it.value.length >= 2 }
        if (ticker != null && PRICE_WORDS.any { it in lower }) return true
        // A question that smells like "what is going on right now": routed to
        // the live news fetch so the answer is grounded in what is actually
        // happening, not the model's training. Checked last, so a weather,
        // time, currency or quote ask wins first.
        return CURRENT_EVENTS_PHRASES.any { it in lower }
    }

    suspend fun lookup(context: android.content.Context, query: String): LiveResult? =
        withContext(Dispatchers.IO) {
            runCatching {
                val lower = query.lowercase()
                when {
                    "news" in lower || "headline" in lower -> newsLookup(query)
                    currencyAmount(lower) != null -> currencyLookup(lower)
                    isTimeQuery(lower) -> timeLookup(lower)
                    "wikipedia" in lower -> wikipediaLookup(query)
                    "weather" in lower || "temperature" in lower || "forecast" in lower ||
                        "raining" in lower -> weatherLookup(context, lower)
                    else -> quoteLookup(query, lower)
                }
            }.getOrNull()
        }

    // -- Yahoo Finance quotes (free chart API, no key) ------------------------

    private data class YahooQuote(
        val price: Double,
        val changePct: Double,
        val dayHigh: Double,
        val dayLow: Double,
        val closes: List<Double>,
        val startEpochDay: Long,
        val stepDays: Int
    )

    private fun fetchYahoo(symbol: String): YahooQuote? {
        val url = "https://query1.finance.yahoo.com/v8/finance/chart/" +
            URLEncoder.encode(symbol, "UTF-8") + "?range=1y&interval=1d"
        var connection: HttpURLConnection? = null
        val text = try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            } else {
                connection.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("live lookup", e)
            null
        } finally {
            connection?.disconnect()
        } ?: return null
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val result = root.optJSONObject("chart")?.optJSONArray("result")?.optJSONObject(0) ?: return null
        val meta = result.optJSONObject("meta") ?: return null
        val price = meta.optDouble("regularMarketPrice")
        if (price <= 0) return null
        val prevClose = meta.optDouble("regularMarketPreviousClose")
        val changePct = if (prevClose > 0) (price - prevClose) / prevClose * 100 else 0.0
        val timestamps = result.optJSONArray("timestamp") ?: org.json.JSONArray()
        val quoteArr = result.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0)
        val closesArr = quoteArr?.optJSONArray("close") ?: org.json.JSONArray()
        val pairs = (0 until minOf(timestamps.length(), closesArr.length())).mapNotNull { i ->
            val close = if (closesArr.isNull(i)) 0.0 else closesArr.optDouble(i)
            val day = runCatching {
                java.time.Instant.ofEpochSecond(timestamps.optLong(i))
                    .atZone(java.time.ZoneOffset.UTC).toLocalDate().toEpochDay()
            }.getOrNull()
            if (close > 0 && day != null) day to close else null
        }
        if (pairs.size < 2) return yahooFallback(price, changePct, meta, pairs)
        val tail = pairs.takeLast(HISTORY_DAYS)
        val stride = maxOf(1, tail.size / MAX_POINTS)
        val sampled = tail.filterIndexed { index, _ -> index % stride == 0 }
        val stepDays = if (sampled.size > 1) {
            ((sampled.last().first - sampled.first().first) / (sampled.size - 1)).toInt().coerceAtLeast(1)
        } else {
            1
        }
        return YahooQuote(
            price = price,
            changePct = changePct,
            dayHigh = meta.optDouble("regularMarketDayHigh"),
            dayLow = meta.optDouble("regularMarketDayLow"),
            closes = sampled.map { it.second },
            startEpochDay = sampled.first().first,
            stepDays = stepDays
        )
    }

    private fun yahooFallback(
        price: Double,
        changePct: Double,
        meta: JSONObject,
        pairs: List<Pair<Long, Double>>
    ): YahooQuote = YahooQuote(
        price = price,
        changePct = changePct,
        dayHigh = meta.optDouble("regularMarketDayHigh"),
        dayLow = meta.optDouble("regularMarketDayLow"),
        closes = pairs.map { it.second },
        startEpochDay = pairs.firstOrNull()?.first ?: 0L,
        stepDays = 1
    )

    private fun quoteLookup(query: String, lower: String): LiveResult? {
        val (symbol, label, unit) = resolveSymbol(query, lower) ?: return null
        val quote = fetchYahoo(symbol) ?: return null
        if (quote.price <= 0) return null
        val chart = if (quote.closes.size >= 2) {
            ChartData(
                symbol = symbol.removeSuffix("-USD"),
                label = label,
                unit = unit,
                closes = quote.closes,
                startEpochDay = quote.startEpochDay,
                stepDays = quote.stepDays,
                changePct = if (quote.closes.first() > 0) {
                    (quote.closes.last() - quote.closes.first()) / quote.closes.first() * 100
                } else {
                    quote.changePct
                }
            )
        } else {
            null
        }
        val direction = when {
            quote.changePct > 0.05 -> "up"
            quote.changePct < -0.05 -> "down"
            else -> "flat"
        }
        val answer = buildString {
            append("$label: ${formatPrice(quote.price, unit)} — $direction " +
                "${String.format(Locale.US, "%+.2f%%", quote.changePct)} today.")
            if (quote.dayHigh > 0 && quote.dayLow > 0) {
                append(" High ${formatPrice(quote.dayHigh, unit)}, low ${formatPrice(quote.dayLow, unit)}.")
            }
            if (chart != null) append(" The chart below is the recent history — drag across it to inspect any day.")
        }
        return LiveResult(answer, chart)
    }

    private fun resolveSymbol(query: String, lower: String): Triple<String, String, String>? {
        val crypto = CRYPTO.entries.firstOrNull { (word, _) ->
            lower.split(Regex("[^a-z]+")).contains(word)
        }
        if (crypto != null) {
            return Triple(crypto.value, crypto.key.replaceFirstChar { it.uppercase() } + " (USD)", "$")
        }
        val company = COMPANIES.entries.firstOrNull { (word, _) -> word in lower }
        if (company != null) {
            val name = company.key.replaceFirstChar { it.uppercase() }
            val ticker = company.value.removeSuffix(".us").uppercase(Locale.US)
            return Triple(ticker, "$name ($ticker)", "$")
        }
        val ticker = TICKER.findAll(query).firstOrNull { it.value.length >= 2 }?.value
            ?: return null
        return Triple(ticker, ticker, "$")
    }

    // -- News: Google News RSS first (real headlines), DuckDuckGo Lite after --

    private fun cleanTopic(query: String): String {
        var topic = query.lowercase()
        val leads = listOf(
            "what's", "whats", "latest", "top stories", "news about", "news on", "about", "the latest"
        )
        for (lead in leads) {
            if (topic.startsWith(lead)) topic = topic.removePrefix(lead).trim()
        }
        topic = topic.removeSuffix(" news").removeSuffix(" headlines").trim()
        topic = topic.removePrefix("about ").trim()
        return topic.ifBlank { "top stories" }
    }

    // -- News (Google News RSS for curation, Bing News RSS for depth) -----------

    // One story: what Google surfaced (title, source), enriched with the
    // outlet's own words when Bing carries the same story (snippet and a
    // direct article URL that can be deep-read).
    data class NewsStory(
        val title: String,
        val source: String,
        val snippet: String,
        val url: String
    )

    // The day's stories for a topic in Google's pick order, enriched with
    // Bing's snippets and direct links where the two agree on the story.
    fun newsStories(topic: String): List<NewsStory> {
        val google = httpGet(
            "https://news.google.com/rss/search?q=" +
                URLEncoder.encode(if (topic == "top stories") "top stories" else topic, "UTF-8") +
                "&hl=en-US&gl=US&ceid=US:en"
        )?.let { parseGoogleStories(it) }.orEmpty()
        if (google.isEmpty()) return emptyList()
        val bing = httpGet(
            "https://www.bing.com/news/search?q=" + URLEncoder.encode(topic, "UTF-8") + "&format=rss"
        )?.let { parseBingStories(it) }.orEmpty()
        return google.mapIndexed { index, story ->
            val match = bing.firstOrNull { it.title.normalizedTitle() == story.title.normalizedTitle() }
                ?: bing.firstOrNull {
                    val head = it.title.normalizedTitle().take(TITLE_MATCH_CHARS)
                    head.isNotBlank() && story.title.normalizedTitle().startsWith(head)
                }
                // The topic feed carries other outlets' picks: anchor Bing's
                // search on the headline itself for the stories shown.
                ?: if (index < MAX_NEWS) bingStoryFor(story.title) else null
            if (match != null) story.copy(snippet = match.snippet, url = match.url) else story
        }
    }

    // Bing's news search anchored on a headline: its top result is the story
    // itself (or closely related coverage of the same event), with the
    // outlet's own snippet and a direct article URL.
    private fun bingStoryFor(title: String): NewsStory? {
        val xml = httpGet(
            "https://www.bing.com/news/search?q=" + URLEncoder.encode(title, "UTF-8") + "&format=rss"
        ) ?: return null
        return parseBingStories(xml).firstOrNull()
    }

    // A compact digest of real stories for the given interests, for prompts
    // that must be grounded in what actually happened: one line per story.
    fun newsDigest(queries: List<String>): String {
        val lines = mutableListOf<String>()
        queries.take(MAX_DIGEST_QUERIES).forEach { query ->
            if (query.isBlank()) return@forEach
            newsStories(query).take(STORIES_PER_DIGEST).forEach { story ->
                lines.add(
                    buildString {
                        append("- ${story.title}")
                        if (story.source.isNotBlank()) append(" (${story.source})")
                        if (story.snippet.isNotBlank()) append(": ${story.snippet}")
                    }
                )
            }
        }
        return lines.joinToString("\n").take(DIGEST_CHARS)
    }

    private fun newsLookup(query: String): LiveResult? {
        val topic = cleanTopic(query)
        val stories = newsStories(topic)
        if (stories.isNotEmpty()) {
            val answer = buildString {
                append("Latest on $topic:\n")
                stories.take(MAX_NEWS).forEachIndexed { index, story ->
                    append("\n${index + 1}. ${story.title}")
                    if (story.source.isNotBlank()) append(" (${story.source})")
                    if (story.snippet.isNotBlank()) append("\n   ${story.snippet}")
                    // The top stories get the article's own words too when
                    // the outlet's page can be fetched; snippets carry the
                    // rest, and a page that will not give text is skipped.
                    if (index < DEEP_READS && story.url.isNotBlank()) {
                        articleExcerpt(story.url)?.let { append("\n   From the article: $it") }
                    }
                }
            }
            return LiveResult(answer)
        }
        return duckNewsLookup(topic)
    }

    // (title, source, related-coverage note) per Google News item; its
    // description is a list of related-coverage links, kept as the fallback
    // snippet when Bing has no matching story.
    private fun parseGoogleStories(xml: String): List<NewsStory> {
        val items = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
        return items.mapNotNull { match ->
            val body = match.groupValues[1]
            val rawTitle = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.getOrNull(1) ?: return@mapNotNull null
            val title = unescapeHtml(rawTitle.trim())
            // "Headline - Source": the source is whatever follows the last
            // dash, and only when a dash is there at all.
            val clean = title.substringBeforeLast(" - ").trim()
            val source = if (clean != title) title.substringAfterLast(" - ").trim() else ""
            if (clean.isBlank()) return@mapNotNull null
            NewsStory(clean, source, parseRelatedCoverage(body), "")
        }.distinctBy { it.title }.toList()
    }

    // The related-coverage list inside a Google News description, flattened
    // to plain "title; title; ..." text.
    private fun parseRelatedCoverage(itemBody: String): String {
        val desc = Regex("<description>(.*?)</description>", RegexOption.DOT_MATCHES_ALL)
            .find(itemBody)?.groupValues?.getOrNull(1).orEmpty()
        // The description arrives HTML-escaped, so unescape first and only
        // then strip the anchor tags it turns into.
        val titles = Regex("<a[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
            .findAll(unescapeHtml(desc))
            .map { m ->
                m.groupValues[1].replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ").trim()
            }
            .filter { it.isNotBlank() }
            .distinct()
            .drop(1) // the first entry repeats the story's own headline
            .joinToString("; ")
        return titles.take(SNIPPET_CHARS)
    }

    private fun parseBingStories(xml: String): List<NewsStory> {
        val items = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
        return items.mapNotNull { match ->
            val body = match.groupValues[1]
            val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.getOrNull(1)
                ?.let { unescapeHtml(it.trim()) }.orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val desc = Regex("<description>(.*?)</description>", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.getOrNull(1).orEmpty()
            val snippet = unescapeHtml(desc).replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ").trim().take(SNIPPET_CHARS)
            val link = Regex("<link>(.*?)</link>", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.getOrNull(1).orEmpty()
            NewsStory(title, "", snippet, directUrl(link))
        }.distinctBy { it.title }.toList()
    }

    // Bing's RSS links wrap the article in a redirect carrying the real URL
    // in its url= parameter; unwrap it so the article can be fetched.
    private fun directUrl(link: String): String {
        val unescaped = link.replace("&amp;", "&")
        val encoded = Regex("[?&]url=([^&]+)").find(unescaped)?.groupValues?.getOrNull(1)
            ?: return unescaped
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(unescaped)
    }

    private fun String.normalizedTitle(): String =
        lowercase(Locale.US).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    // The first meaty paragraphs of an article page as plain text: enough of
    // the story to answer with the article's own words, not just the
    // headline. Null when the page will not give text (paywall, bot wall,
    // JavaScript-only), so the caller falls back to the feed snippet.
    fun articleExcerpt(url: String): String? {
        if (!url.startsWith("http")) return null
        val html = browserGet(url) ?: return null
        val text = html
            .replace(Regex("(?is)<(script|style|nav|header|footer|aside|form|noscript)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?s)<!--.*?-->"), " ")
            .replace(Regex("(?i)</(p|div|h[1-6]|li|article|section|tr)>"), "\n")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
        val paragraphs = text.split("\n")
            .map { unescapeHtml(it).replace(Regex("\\s+"), " ").trim() }
            .filter { it.length >= MIN_PARAGRAPH_CHARS && it.count { c -> c.isLetter() } * 2 > it.length }
            .take(EXCERPT_PARAGRAPHS)
        return paragraphs.joinToString(" ").take(EXCERPT_CHARS).ifBlank { null }
    }

    private fun duckNewsLookup(topic: String): LiveResult? {
        val html = httpGet(
            "https://lite.duckduckgo.com/lite/?q=" + URLEncoder.encode("$topic news", "UTF-8")
        ) ?: return null
        val titles = Regex("""class='result-link'[^>]*>([^<]+)</a>""").findAll(html)
            .map { unescapeHtml(it.groupValues[1].trim()) }.toList()
        val snippets = Regex("""class='result-snippet'[^>]*>([^<]+)""").findAll(html)
            .map { unescapeHtml(it.groupValues[1].trim()) }.toList()
        // Homepage-shaped results (the outlet's front page, not a story) are
        // noise for a "latest news" ask; keep story-shaped titles only.
        val stories = titles.filter { title ->
            snippets.getOrNull(titles.indexOf(title))?.isNotBlank() == true
        }
        val picked = stories.ifEmpty { titles }
        if (picked.isEmpty()) return null
        val answer = buildString {
            append("Latest on $topic:\n")
            picked.take(MAX_NEWS).forEachIndexed { index, title ->
                append("\n${index + 1}. $title")
            }
        }
        return LiveResult(answer)
    }


    // -- Currency conversion (open.er-api.com, free, no key) -------------------

    private val CURRENCY_PATTERN = Regex("(\\d+(?:\\.\\d+)?)\\s*([a-z]{3})\\s+(?:to|in)\\s*([a-z]{3})")
    private val CURRENCY_NAMES = mapOf(
        "dollar" to "USD", "dollars" to "USD", "euro" to "EUR", "euros" to "EUR",
        "pound" to "GBP", "pounds" to "GBP", "yen" to "JPY", "franc" to "CHF",
        "francs" to "CHF", "shekel" to "ILS", "shekels" to "ILS", "rupee" to "INR",
        "rupees" to "INR", "yuan" to "CNY"
    )

    private fun currencyCode(token: String): String? {
        val word = token.lowercase(Locale.US)
        return CURRENCY_NAMES[word] ?: word.takeIf { it.length == 3 && it.all { c -> c.isLetter() } }
            ?.uppercase(Locale.US)
    }

    private fun currencyAmount(lower: String): Triple<Double, String, String>? {
        val convert = Regex("convert\\s+([0-9][0-9.,]*)\\s+([a-z ]+)\\s+to\\s+([a-z ]+)").find(lower)
        val match = convert ?: CURRENCY_PATTERN.find(lower) ?: return null
        val amount = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val from = currencyCode(match.groupValues[2].trim().split(" ").lastOrNull().orEmpty()) ?: return null
        val to = currencyCode(match.groupValues[3].trim().split(" ").lastOrNull().orEmpty()) ?: return null
        return Triple(amount, from, to)
    }

    private fun currencyLookup(lower: String): LiveResult? {
        val (amount, from, to) = currencyAmount(lower) ?: return null
        if (from == to) {
            return LiveResult("${formatNum(amount)} $from is just $from — same currency.")
        }
        val text = httpGet("https://open.er-api.com/v6/latest/$from") ?: return null
        val rates = runCatching { JSONObject(text).optJSONObject("rates") }.getOrNull() ?: return null
        if (!rates.has(to)) return null
        val converted = amount * rates.optDouble(to)
        return LiveResult(
            "${formatNum(amount)} $from = ${formatNum(converted)} $to " +
                "(1 $from ≈ ${formatNum(rates.optDouble(to))} $to)."
        )
    }

    private fun formatNum(value: Double): String =
        if (value >= 1000) String.format(Locale.US, "%,.2f", value)
        else String.format(Locale.US, "%.2f", value)

    // -- Time in a city (java.time, no network) --------------------------------

    private val CITY_ZONES = mapOf(
        "tokyo" to "Asia/Tokyo", "seoul" to "Asia/Seoul", "beijing" to "Asia/Shanghai",
        "shanghai" to "Asia/Shanghai", "hong kong" to "Asia/Hong_Kong",
        "singapore" to "Asia/Singapore", "bangkok" to "Asia/Bangkok",
        "mumbai" to "Asia/Kolkata", "india" to "Asia/Kolkata", "delhi" to "Asia/Kolkata",
        "dhaka" to "Asia/Dhaka", "karachi" to "Asia/Karachi", "dubai" to "Asia/Dubai",
        "jerusalem" to "Asia/Jerusalem", "tel aviv" to "Asia/Jerusalem",
        "cairo" to "Africa/Cairo", "lagos" to "Africa/Lagos", "nairobi" to "Africa/Nairobi",
        "london" to "Europe/London", "paris" to "Europe/Paris", "berlin" to "Europe/Berlin",
        "madrid" to "Europe/Madrid", "rome" to "Europe/Rome", "moscow" to "Europe/Moscow",
        "reykjavik" to "Atlantic/Reykjavik", "new york" to "America/New_York",
        "los angeles" to "America/Los_Angeles", "san francisco" to "America/Los_Angeles",
        "chicago" to "America/Chicago", "denver" to "America/Denver",
        "toronto" to "America/Toronto", "mexico city" to "America/Mexico_City",
        "sao paulo" to "America/Sao_Paulo", "sydney" to "Australia/Sydney",
        "perth" to "Australia/Perth", "auckland" to "Pacific/Auckland",
        "honolulu" to "Pacific/Honolulu", "anchorage" to "America/Anchorage",
        "utc" to "UTC", "gmt" to "UTC"
    )

    private fun isTimeQuery(lower: String): Boolean =
        (lower.contains("time in") || lower.contains("what time")) &&
            CITY_ZONES.keys.any { it in lower }

    private fun timeLookup(lower: String): LiveResult? {
        val city = CITY_ZONES.entries.firstOrNull { it.key in lower } ?: return null
        val zone = runCatching { java.time.ZoneId.of(city.value) }.getOrNull() ?: return null
        val now = java.time.ZonedDateTime.now(zone)
        val formatted = java.time.format.DateTimeFormatter
            .ofPattern("h:mm a · EEEE, d MMMM yyyy", Locale.US)
            .format(now)
        val niceName = city.key.replaceFirstChar { it.uppercase() }
        return LiveResult("In $niceName it is $formatted.")
    }

    // -- Wikipedia summary (explicit "wikipedia" asks) --------------------------

    private fun wikipediaLookup(query: String): LiveResult? {
        var topic = query.lowercase()
        for (lead in listOf("wikipedia", "who is", "what is", "tell me about", "about")) {
            topic = topic.removePrefix(lead).trim()
        }
        topic = topic.removeSuffix("wikipedia").trim().trim('?')
        if (topic.isBlank()) return null
        val title = topic.split(" ").joinToString("_") { it.replaceFirstChar { c -> c.uppercase() } }
        val text = httpGet(
            "https://en.wikipedia.org/api/rest_v1/page/summary/" +
                URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        ) ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val extract = json.optString("extract")
        if (extract.isBlank()) return null
        val displayTitle = json.optString("title", topic)
        val cut = extract.indexOf("\n\n").takeIf { it > 0 } ?: extract.length
        val first = extract.substring(0, minOf(cut, 700)).trim()
        return LiveResult("$displayTitle — $first")
    }

    // -- Weather (Open-Meteo geocoding + forecast, free, no key) ----------------

    private fun weatherLookup(context: android.content.Context, lower: String): LiveResult? {
        var place = lower
        val leads = listOf(
            "what is the weather in", "weather in", "temperature in", "forecast in",
            "forecast for", "weather", "temperature", "raining in", "is it raining in",
            "today", "tomorrow"
        )
        for (lead in leads) {
            place = place.removePrefix(lead).trim()
        }
        place = place.trim('?').trim()
        val forecastText: String?
        val placeName: String
        val geo = if (place.isNotBlank()) {
            val geoText = httpGet(
                "https://geocoding-api.open-meteo.com/v1/search?name=" +
                    URLEncoder.encode(place, "UTF-8") + "&count=1&language=en&format=json"
            ) ?: return null
            val results = runCatching { JSONObject(geoText).optJSONArray("results") }.getOrNull()
            val first = results?.optJSONObject(0) ?: return null
            placeName = listOfNotNull(
                first.optString("name").ifBlank { null },
                first.optString("country").ifBlank { null }
            ).joinToString(", ")
            first.optDouble("latitude") to first.optDouble("longitude")
        } else {
            val loc = FeatureStore.cachedLocation(context)
                ?: kotlinx.coroutines.runBlocking {
                    GeoWeather.weather(context).getOrNull()?.latLon
                }
                ?: return null
            placeName = "here"
            loc.lat to loc.lon
        }
        val (lat, lon) = geo
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&hourly=temperature_2m&forecast_days=2&timezone=auto"
        forecastText = httpGet(url) ?: return null
        val current = runCatching { JSONObject(forecastText).optJSONObject("current") }.getOrNull()
            ?: return null
        val temp = current.optDouble("temperature_2m")
        val humidity = current.optInt("relative_humidity_2m")
        val code = current.optInt("weather_code")
        val wind = current.optDouble("wind_speed_10m")
        val (condition, label) = GeoWeather.describe(code, true)
        val fahrenheit = com.supernova.launcher.features.WeatherUnits.fahrenheit(context)
        val tempText = com.supernova.launcher.features.WeatherUnits.temp(context, temp)
        val windText = if (fahrenheit) "${(wind * MPH_PER_KMH).toInt()} mph" else "${wind.toInt()} km/h"
        val coming = runCatching {
            val hourly = JSONObject(forecastText).optJSONObject("hourly")
            val times = hourly?.optJSONArray("time") ?: org.json.JSONArray()
            val temps = hourly?.optJSONArray("temperature_2m") ?: org.json.JSONArray()
            val now = System.currentTimeMillis()
            val parts = mutableListOf<String>()
            var i = 0
            while (i < minOf(times.length(), temps.length()) && parts.size < COMING_HOURS) {
                val raw = times.optString(i)
                val at = runCatching {
                    java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).parse(raw)?.time
                }.getOrNull()
                if (at != null && at >= now - 900_000) {
                    val hour = raw.substringAfterLast('T').take(5)
                    val label = com.supernova.launcher.features.WeatherUnits.hourLabel(context, hour)
                    val temp = com.supernova.launcher.features.WeatherUnits
                        .shortTemp(context, temps.optDouble(i))
                    parts += "$label $temp"
                }
                i++
            }
            parts.joinToString(", ")
        }.getOrNull().orEmpty()
        val answer = buildString {
            append("$label in $placeName: $tempText, humidity $humidity%, wind $windText.")
            if (condition == GeoWeather.Condition.RAIN) append(" Bring an umbrella.")
            if (coming.isNotBlank()) append(" Coming hours: $coming.")
        }
        return LiveResult(answer)
    }

    private const val MPH_PER_KMH = 0.621371

    private fun unescapeHtml(text: String): String = text
        .replace("&amp;", "&").replace("&quot;", "\"")
        .replace("&#x27;", "'").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">")

    @Suppress("MagicNumber")
    private fun formatPrice(value: Double, unit: String): String =
        if (value >= 1000) String.format(Locale.US, "%s%s", unit, String.format(Locale.US, "%,.2f", value))
        else String.format(Locale.US, "%s%.2f", unit, value)

    private fun httpGet(url: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "StrataLauncher/1.0")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                null
            } else {
                connection.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("live lookup", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    // A plain browser-shaped GET for article pages (many outlets refuse
    // non-browser agents), with its own shorter timeouts.
    private fun browserGet(url: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = ARTICLE_TIMEOUT_MS
                readTimeout = ARTICLE_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", BROWSER_UA)
                setRequestProperty("Accept", "text/html")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                null
            } else {
                connection.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("article excerpt", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_POINTS = 120
    private const val HISTORY_DAYS = 365
    private const val MAX_NEWS = 5
    private const val SNIPPET_CHARS = 320
    private const val DEEP_READS = 2
    private const val EXCERPT_PARAGRAPHS = 3
    private const val EXCERPT_CHARS = 700
    private const val MIN_PARAGRAPH_CHARS = 80
    private const val ARTICLE_TIMEOUT_MS = 8_000
    private const val TITLE_MATCH_CHARS = 40
    private const val MAX_DIGEST_QUERIES = 3
    private const val STORIES_PER_DIGEST = 3
    private const val DIGEST_CHARS = 2600
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
    private const val COMING_HOURS = 6
}
