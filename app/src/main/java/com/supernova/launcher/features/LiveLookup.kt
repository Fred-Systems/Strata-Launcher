package com.supernova.launcher.features

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

// Live answers without a model round trip: stock and crypto quotes with
// history (Yahoo Finance chart API, free, no key) and headlines (DuckDuckGo Lite). A chat
// turn that asks for one of these gets the fetched numbers as its reply —
// plus a CHART_JSON line the chat renders as an interactive chart card.
@Suppress("ReturnCount", "MagicNumber", "LongMethod", "CyclomaticComplexMethod")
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

    fun looksLive(query: String): Boolean {
        val lower = query.lowercase()
        if ("news" in lower || "headline" in lower || "headlines" in lower) return true
        val cryptoHit = CRYPTO.keys.any { it in lower }
        val priced = listOf("price", "worth", "$", "cost").any { it in lower }
        if (cryptoHit && priced) return true
        if (cryptoHit && lower.split(Regex("[^a-z]+")).any { it in CRYPTO }) return true
        val companyHit = COMPANIES.keys.any { it in lower }
        if (companyHit && PRICE_WORDS.any { it in lower }) return true
        val ticker = TICKER.findAll(query).firstOrNull { it.value.length >= 2 }
        return ticker != null && PRICE_WORDS.any { it in lower }
    }

    suspend fun lookup(query: String): LiveResult? = withContext(Dispatchers.IO) {
        runCatching {
            val lower = query.lowercase()
            when {
                "news" in lower || "headline" in lower -> newsLookup(query)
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
            URLEncoder.encode(symbol, "UTF-8") + "?range=3mo&interval=1d"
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

    // -- News (DuckDuckGo Lite) ------------------------------------------------

    private fun newsLookup(query: String): LiveResult? {
        val topic = query.substringAfter("news", "").substringAfter("about", "").trim()
            .ifBlank { query.removeSuffix(" news").trim() }
        val searchText = if (topic.isBlank()) query else "$topic news"
        val html = httpGet(
            "https://lite.duckduckgo.com/lite/?q=" + URLEncoder.encode(searchText, "UTF-8")
        ) ?: return null
        val titles = Regex("""class='result-link'[^>]*>([^<]+)</a>""").findAll(html)
            .map { unescapeHtml(it.groupValues[1].trim()) }.toList()
        val snippets = Regex("""class='result-snippet'[^>]*>([^<]+)""").findAll(html)
            .map { unescapeHtml(it.groupValues[1].trim()) }.toList()
        if (titles.isEmpty()) return null
        val answer = buildString {
            append("Latest on ${topic.ifBlank { "that" }}:\n")
            titles.take(MAX_NEWS).forEachIndexed { index, title ->
                append("\n${index + 1}. $title")
                snippets.getOrNull(index)?.let { append(" — $it") }
            }
        }
        return LiveResult(answer)
    }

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

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_POINTS = 60
    private const val HISTORY_DAYS = 180
    private const val MAX_NEWS = 5
}
