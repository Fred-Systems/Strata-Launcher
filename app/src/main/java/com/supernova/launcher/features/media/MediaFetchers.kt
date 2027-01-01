package com.supernova.launcher.features.media

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// The zero-auth fetchers behind the media system: every search resolves
// through public, key-free endpoints (iTunes, Audius, Internet Archive,
// Radio Browser, Gutendex, PeerTube, Wikimedia Commons, NASA, F-Droid,
// GitHub, Open-Meteo, TheMealDB, Frankfurter) to a real, playable or
// downloadable URL, wrapped in a MediaCard. Nothing here needs a signup,
// a key, or the model: the card's data is fetched, not invented.
//
// Every fetcher is null-safe end to end — a dead endpoint, a changed
// response or an empty result comes back null (or empty) and the caller
// falls through to the next source or to the model. Failures are reported
// to Diagnostics, never thrown into a chat coroutine.
@Suppress(
    "TooManyFunctions", "MagicNumber", "ReturnCount",
    "LoopWithTooManyJumpStatements", "CyclomaticComplexMethod", "ComplexCondition",
    "NestedBlockDepth", "LargeClass"
)
object MediaFetchers {

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val USER_AGENT = "StrataLauncher/1.0 (media system)"

    // probeOnce outcomes and the throttle retry.
    private const val PROBE_NO = 0
    private const val PROBE_THROTTLED = 1
    private const val PROBE_OK = 2
    private const val PROBE_ATTEMPTS = 3
    private const val PROBE_RETRY_DELAY_MS = 900L
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

    // -- Shared HTTP ------------------------------------------------------------

    fun httpGet(url: String, browser: Boolean = false): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty(
                    "User-Agent",
                    if (browser) BROWSER_UA else USER_AGENT
                )
                setRequestProperty("Accept", "*/*")
            }
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("media fetch", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    // POST a JSON body (the provider APIs that are not GET searches).
    // Null on any failure, like httpGet.
    fun httpPostJson(url: String, json: String, browser: Boolean = false): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "POST"
                instanceFollowRedirects = true
                setRequestProperty(
                    "User-Agent",
                    if (browser) BROWSER_UA else USER_AGENT
                )
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "*/*")
                doOutput = true
            }
            connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("media fetch", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    // GET with a bearer token (the key-gated provider APIs).
    private fun httpGetAuth(url: String, token: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "*/*")
            }
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("media fetch", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun enc(query: String): String = URLEncoder.encode(query.trim(), "UTF-8")

    private fun json(text: String?): JSONObject? =
        text?.let { runCatching { JSONObject(it) }.getOrNull() }

    // An iTunes artwork URL at a usable size (the feed carries 100x100).
    private fun itunesArtwork(url: String): String =
        url.replaceAfterLast('/', "600x600bb").substringBefore('?')

    // -- Podcasts (iTunes search + the show's RSS) ------------------------------

    data class RssEpisode(
        val title: String,
        val enclosureUrl: String,
        val imageUrl: String,
        val episodeNumber: Int,
        val duration: String,
        val date: String
    )

    data class PodcastShow(
        val name: String,
        val author: String,
        val feedUrl: String,
        val artworkUrl: String
    )

    fun searchPodcastShow(query: String): PodcastShow? {
        val text = httpGet(
            "https://itunes.apple.com/search?term=" + enc(query) +
                "&media=podcast&entity=podcast&limit=5"
        ) ?: return null
        val results = json(text)?.optJSONArray("results") ?: return null
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val feed = item.optString("feedUrl")
            if (feed.isBlank()) continue
            return PodcastShow(
                name = item.optString("collectionName").ifBlank { query },
                author = item.optString("artistName"),
                feedUrl = feed,
                artworkUrl = itunesArtwork(item.optString("artworkUrl100"))
            )
        }
        return null
    }

    // The show's episodes, newest first (RSS order), each with its audio.
    fun podcastEpisodes(feedUrl: String): List<RssEpisode> {
        val xml = httpGet(feedUrl, browser = true) ?: return emptyList()
        val items = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .map { it.groupValues[1] }
            .mapNotNull { body -> rssEpisode(body) }
        return items.toList()
    }

    private fun rssEpisode(body: String): RssEpisode? {
        fun tag(name: String): String =
            Regex("<$name[^>]*>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()

        val title = tag("title").unescapeXml()
        if (title.isBlank()) return null
        // The enclosure carries the audio; some feeds also wrap it in its
        // own namespaced tag.
        val enclosure = Regex("<enclosure[^>]*url=[\"']([^\"']+)[\"']")
            .find(body)?.groupValues?.getOrNull(1).orEmpty()
        val audio = enclosure.ifBlank {
            Regex("<itunes:audio[^>]*>(.*?)</itunes:audio>", RegexOption.DOT_MATCHES_ALL)
                .find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        }
        if (audio.isBlank() || !audio.startsWith("http")) return null
        val image = Regex("<itunes:image[^>]*href=[\"']([^\"']+)[\"']")
            .find(body)?.groupValues?.getOrNull(1).orEmpty()
        val number = tag("itunes:episode").toIntOrNull() ?: -1
        return RssEpisode(
            title = title,
            enclosureUrl = audio,
            imageUrl = image,
            episodeNumber = number,
            duration = tag("itunes:duration"),
            date = tag("pubDate")
        )
    }

    // Which episode the ask points at: a number ("142"), a title keyword,
    // or "latest"/nothing for the newest.
    fun pickEpisode(episodes: List<RssEpisode>, episodeQuery: String?): RssEpisode? {
        if (episodes.isEmpty()) return null
        val ask = episodeQuery?.trim().orEmpty().lowercase()
        if (ask.isEmpty() || ask == "latest" || ask == "newest" || ask == "most recent") {
            return episodes.first()
        }
        val number = ask.filter { it.isDigit() }.toIntOrNull()
        if (number != null) {
            episodes.firstOrNull { it.episodeNumber == number }?.let { return it }
        }
        episodes.firstOrNull { it.title.lowercase().contains(ask) }?.let { return it }
        // "episode 142" when the feed numbers differ: the title's own number.
        if (number != null) {
            episodes.firstOrNull { Regex("#?\\b$number\\b").containsMatchIn(it.title) }
                ?.let { return it }
        }
        return episodes.first()
    }

    // The picked episode when its enclosure really serves audio; otherwise
    // the next episodes in feed order that do (some feeds point at dead or
    // HTML enclosures). Falls back to the pick itself when no probe passes.
    fun playableEpisode(episodes: List<RssEpisode>, episodeQuery: String?): RssEpisode? {
        val picked = pickEpisode(episodes, episodeQuery) ?: return null
        val order = listOf(picked) + episodes.filter { it != picked }
        for (episode in order.take(3)) {
            if (probePlayable(episode.enclosureUrl, video = false)) return episode
        }
        return picked
    }

    fun podcastCard(show: PodcastShow, episode: RssEpisode): MediaCard = MediaCard(
        mediaType = MediaCard.TYPE_AUDIO,
        title = episode.title,
        subtitle = listOf(show.name, episode.duration.ifBlank { "" })
            .filter { it.isNotBlank() }.joinToString(" · "),
        artworkUrl = episode.imageUrl.ifBlank { show.artworkUrl },
        streamOrDownloadUrl = episode.enclosureUrl,
        fileExtension = extensionOf(episode.enclosureUrl).ifBlank { "mp3" },
        payloadJson = JSONObject().apply {
            put("podcast", show.name)
            put("author", show.author)
            if (episode.episodeNumber >= 0) put("episode", episode.episodeNumber)
            if (episode.date.isNotBlank()) put("date", episode.date)
        }
    )

    // -- Music (Audius, Internet Archive after it) ------------------------------

    private val AUDIUS_HOSTS = listOf(
        "api.audius.co", "uda1.audius.co", "udgr1.audius.co", "use1.audius.co"
    )

    data class TrackHit(
        val title: String,
        val artist: String,
        val streamUrl: String,
        val artworkUrl: String
    )

    fun searchMusic(query: String): TrackHit? {
        audiusSearch(query)?.let { return it }
        return internetArchiveAudio(query)
    }

    private fun audiusSearch(query: String): TrackHit? {
        for (host in AUDIUS_HOSTS) {
            val text = httpGet(
                "https://$host/v1/tracks/search?query=" + enc(query) +
                    "&app_name=StrataLauncher&limit=5"
            ) ?: continue
            val data = json(text)?.optJSONArray("data") ?: continue
            for (i in 0 until data.length()) {
                val track = data.optJSONObject(i) ?: continue
                val id = track.optString("id")
                if (id.isBlank()) continue
                // The stream endpoint is stable but answers with redirects
                // to a signed file URL that expires in about two hours.
                // Storing that signed URL on the card (as v0.4.44 did) made
                // yesterday's card unplayable today; storing the endpoint
                // and resolving it fresh at play/download time (AiActivity)
                // keeps every card playable. The probe here just proves the
                // track behind the endpoint really serves audio.
                val endpoint = "https://$host/v1/tracks/$id/stream?app_name=StrataLauncher"
                if (!probePlayable(endpoint, video = false)) continue
                return TrackHit(
                    title = track.optString("title").ifBlank { query },
                    artist = audiusArtist(track),
                    streamUrl = endpoint,
                    artworkUrl = audiusArtwork(track)
                )
            }
        }
        return null
    }

    private fun audiusArtist(track: JSONObject): String =
        track.optJSONObject("user")?.optString("name").orEmpty()
            .ifBlank { track.optJSONObject("artist")?.optString("name").orEmpty() }

    // Audius artwork is an object of sizes; older responses carried a plain
    // string. Either way the card wants the 480px cover.
    private fun audiusArtwork(track: JSONObject): String {
        val artwork = track.opt("artwork")
        if (artwork is JSONObject) {
            val sized = artwork.optString("480x480").ifBlank { artwork.optString("150x150") }
            if (sized.startsWith("http")) return sized
        }
        if (artwork is String && artwork.startsWith("http")) return artwork
        val cover = track.optString("cover_art_sizes")
        return if (cover.isNotBlank()) "https://creatornode.audius.co/ipfs/$cover/480x480.jpg" else ""
    }

    // Follows a redirect chain to its final URL with one small ranged read.
    // Used at play/download time (never stored on a card): Audius endpoints
    // sign a fresh direct URL per request, valid ~2 hours, so resolving at
    // the moment of use is what keeps old cards playable. The starting URL
    // is kept when the chain cannot be followed (the player may still manage).
    fun resolveFreshUrl(startUrl: String): String {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(startUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Range", "bytes=0-1023")
            }
            if (connection.responseCode in 200..399) {
                connection.inputStream.use { it.read(ByteArray(16)) }
                connection.url.toString()
            } else {
                startUrl
            }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("media resolve", e)
            startUrl
        } finally {
            connection?.disconnect()
        }
    }

    // Does this URL actually serve media bytes? One ranged read, redirects
    // followed: the status must be success, the type must not be an error
    // page, a 200 body must not be a few hundred bytes (the classic saved
    // "video" that was really an HTML error), and the first bytes must
    // carry a media signature (mp4 ftyp, WebM, MP3 frame/ID3, Ogg). This is
    // what stops cards from offering files that cannot play or download —
    // candidates are probed in order and the first real media wins.
    fun probePlayable(url: String, video: Boolean): Boolean {
        if (!url.startsWith("http")) return false
        // Archive.org answers 503/429 in bursts while it throttles; one
        // short pause and a second look rides those out instead of writing
        // a playable file off as dead.
        repeat(PROBE_ATTEMPTS) { attempt ->
            val result = probeOnce(url, video)
            if (result != PROBE_THROTTLED || attempt == PROBE_ATTEMPTS - 1) {
                return result == PROBE_OK
            }
            Thread.sleep(PROBE_RETRY_DELAY_MS)
        }
        return false
    }

    // PROBE_OK when the bytes are real media, PROBE_THROTTLED when the host
    // is merely busy (worth one more look), PROBE_NO otherwise.
    @Suppress("MagicNumber")
    private fun probeOnce(url: String, video: Boolean): Int {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Range", "bytes=0-2047")
            }
            val code = connection.responseCode
            if (code == 503 || code == 429) return PROBE_THROTTLED
            if (code !in 200..299) return PROBE_NO
            val type = connection.contentType?.lowercase().orEmpty()
            if (type.contains("text/html") || type.contains("application/json") ||
                type.contains("text/xml") || type.contains("application/xml")
            ) return PROBE_NO
            if (code == 200 && connection.contentLengthLong in 1..8192) return PROBE_NO
            val buffer = ByteArray(2048)
            val read = connection.inputStream.use { it.read(buffer) }
            if (read < 4) return PROBE_NO
            val head = buffer.copyOf(read)
            val playable = when {
                video -> isMp4Head(head) || isWebmHead(head)
                type.startsWith("audio/") -> true
                isMp3Head(head) || isOggHead(head) || isMp4Head(head) -> true
                else -> false
            }
            if (playable) PROBE_OK else PROBE_NO
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("media probe", e)
            PROBE_NO
        } finally {
            connection?.disconnect()
        }
    }

    private fun isMp4Head(head: ByteArray): Boolean =
        head.size >= 8 &&
            (head[4].toInt() and 0xFF) == 0x66 && // f
            (head[5].toInt() and 0xFF) == 0x74 && // t
            (head[6].toInt() and 0xFF) == 0x79 && // y
            (head[7].toInt() and 0xFF) == 0x70 // p

    private fun isWebmHead(head: ByteArray): Boolean =
        head.size >= 4 &&
            (head[0].toInt() and 0xFF) == 0x1A &&
            (head[1].toInt() and 0xFF) == 0x45 &&
            (head[2].toInt() and 0xFF) == 0xDF &&
            (head[3].toInt() and 0xFF) == 0xA3

    private fun isMp3Head(head: ByteArray): Boolean =
        head.size >= 3 &&
            ((head[0].toInt() and 0xFF) == 0x49 && // I
                (head[1].toInt() and 0xFF) == 0x44 && // D
                (head[2].toInt() and 0xFF) == 0x33 || // 3
                (head[0].toInt() and 0xFF) == 0xFF &&
                (head[1].toInt() and 0xE0) == 0xE0)

    private fun isOggHead(head: ByteArray): Boolean =
        head.size >= 4 &&
            (head[0].toInt() and 0xFF) == 0x4F && // O
            (head[1].toInt() and 0xFF) == 0x67 && // g
            (head[2].toInt() and 0xFF) == 0x67 && // g
            (head[3].toInt() and 0xFF) == 0x53 // S

    // Internet Archive audio: search, then the item's own mp3 files.
    fun internetArchiveAudio(query: String): TrackHit? {
        val identifier = archiveSearch(query, "audio") ?: return null
        val file = firstPlayable(archiveCandidates(identifier, audio = true), video = false)
            ?: return null
        return TrackHit(
            title = file.first,
            artist = "Internet Archive",
            streamUrl = file.second,
            artworkUrl = archiveArtwork(identifier)
        )
    }

    private fun archiveSearch(query: String, mediatype: String): String? {
        val text = httpGet(
            "https://archive.org/advancedsearch.php?q=" + enc(query) +
                "+AND+mediatype:$mediatype&fl%5B%5D=identifier&fl%5B%5D=title" +
                "&rows=5&page=1&output=json"
        ) ?: return null
        val docs = json(text)?.optJSONObject("response")?.optJSONArray("docs") ?: return null
        for (i in 0 until docs.length()) {
            val id = docs.optJSONObject(i)?.optString("identifier")
            if (!id.isNullOrBlank()) return id
        }
        return null
    }

    // (display name, download url) of the item's best media file: an mp3
    // for audio, an h.264 mp4 for video. Candidates are scored instead of
    // taking the first match — the metadata lists originals and derivatives
    // together, and the first mp4 is often a multi-GB original a phone
    // cannot stream or finish downloading, while a modest derivative
    // right below it plays at once.
    // The item's media files, best first (scored), capped — the caller
    // probes them in order and takes the first that really serves media.
    private fun archiveCandidates(identifier: String, audio: Boolean): List<Pair<String, String>> {
        val text = httpGet("https://archive.org/metadata/$identifier") ?: return emptyList()
        val files = json(text)?.optJSONArray("files") ?: return emptyList()
        val scored = mutableListOf<Pair<Int, Pair<String, String>>>()
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val name = file.optString("name")
            if (name.isBlank()) continue
            val lowerName = name.lowercase()
            val format = file.optString("format").lowercase()
            val sizeBytes = file.optLong("size", 0L)
            val score = if (audio) {
                archiveAudioScore(lowerName, format, sizeBytes)
            } else {
                archiveVideoScore(lowerName, format, sizeBytes)
            } ?: continue
            scored += score to (name to "https://archive.org/download/$identifier/${encodePath(name)}")
        }
        return scored.sortedByDescending { it.first }.take(4).map { it.second }
    }

    // The first candidate whose bytes pass the probe — and only that one.
    // An unverified candidate is never offered: a card that then fails to
    // play or download is worse than no card, so when nothing verifies the
    // search comes up empty and the ask falls through to another source.
    private fun firstPlayable(
        candidates: List<Pair<String, String>>,
        video: Boolean
    ): Pair<String, String>? {
        for (candidate in candidates) {
            if (probePlayable(candidate.second, video = video)) return candidate
        }
        return null
    }

    private fun archiveAudioScore(lowerName: String, format: String, sizeBytes: Long): Int? {
        var score = when {
            format.contains("mp3") -> 50
            lowerName.endsWith(".mp3") -> 40
            format.contains("flac") -> 5
            else -> return null
        }
        // Prefer a phone-sane size: huge masters stream poorly.
        score += when {
            sizeBytes in 1..150_000_000L -> 10
            sizeBytes > 400_000_000L -> -20
            else -> 0
        }
        return score
    }

    private fun archiveVideoScore(lowerName: String, format: String, sizeBytes: Long): Int? {
        // Only real mp4 video: h.264/MPEG4 derivatives the phone can decode.
        // (WebM/ogv originals are left to Wikimedia's own entry.)
        if (!lowerName.endsWith(".mp4")) return null
        var score = 40
        if (format.contains("mpeg4") || format.contains("h.264") || format.contains("h264")) {
            score += 30
        }
        // The 512kb/360p/480p-class derivatives are the streaming sweet spot.
        score += when {
            "512kb" in lowerName -> 20
            "360" in lowerName -> 12
            "480" in lowerName -> 10
            else -> 0
        }
        score += when {
            sizeBytes in 1..300_000_000L -> 10
            sizeBytes > 1_000_000_000L -> -40
            else -> 0
        }
        if ("thumb" in lowerName || "preview" in lowerName) score -= 50
        return score
    }

    private fun archiveArtwork(identifier: String): String =
        "https://archive.org/services/img/$identifier"

    // The unified search's archive candidates: the most-downloaded
    // movie items for the query (popularity is the ranking signal),
    // each with its best-scoring mp4 files and their real lengths.
    fun archiveVideoCandidates(query: String): List<VideoCandidate> =
        archiveTopIdentifiers(query, "movies", 3).flatMap { (identifier, downloads) ->
            archiveVideoFiles(identifier).take(2).map { (name, url, seconds) ->
                VideoCandidate(
                    title = name.substringBeforeLast('.', name),
                    source = "Internet Archive",
                    artworkUrl = archiveArtwork(identifier),
                    url = url,
                    ext = "mp4",
                    durationSec = seconds?.toInt(),
                    popularity = downloads
                )
            }
        }

    private fun archiveTopIdentifiers(
        query: String,
        mediatype: String,
        count: Int
    ): List<Pair<String, Double>> {
        // No sort: the archive's own relevance order is the point (a
        // downloads sort surfaced popular videos about something else
        // entirely — downloads ride along only as a ranking tiebreak).
        val text = httpGet(
            "https://archive.org/advancedsearch.php?q=" + enc(query) +
                "+AND+mediatype:$mediatype&fl%5B%5D=identifier&fl%5B%5D=title" +
                "&fl%5B%5D=downloads&rows=10&page=1&output=json"
        ) ?: return emptyList()
        val docs = json(text)?.optJSONObject("response")?.optJSONArray("docs") ?: return emptyList()
        return (0 until docs.length()).mapNotNull { i ->
            val doc = docs.optJSONObject(i) ?: return@mapNotNull null
            val identifier = doc.optString("identifier").takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            identifier to doc.optDouble("downloads", 0.0)
        }.take(count)
    }

    // (file name, download url, length in seconds) of an item's best
    // mp4s, scored exactly as the audio path scores its candidates.
    private fun archiveVideoFiles(identifier: String): List<Triple<String, String, Double?>> {
        val text = httpGet("https://archive.org/metadata/$identifier") ?: return emptyList()
        val files = json(text)?.optJSONArray("files") ?: return emptyList()
        val scored = mutableListOf<Pair<Int, Triple<String, String, Double?>>>()
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val name = file.optString("name")
            if (name.isBlank()) continue
            val score = archiveVideoScore(
                name.lowercase(), file.optString("format").lowercase(), file.optLong("size", 0L)
            ) ?: continue
            val seconds = file.optDouble("length", -1.0).takeIf { it > 0 }
            scored += score to Triple(
                name, "https://archive.org/download/$identifier/${encodePath(name)}", seconds
            )
        }
        return scored.sortedByDescending { it.first }.take(2).map { it.second }
    }

    private fun encodePath(path: String): String =
        path.split('/').joinToString("/") { part ->
            runCatching { URLEncoder.encode(part, "UTF-8").replace("+", "%20") }
                .getOrDefault(part)
        }

    // -- Live radio (Radio Browser) ----------------------------------------------

    private val RADIO_HOSTS = listOf(
        "de1.api.radio-browser.info", "de2.api.radio-browser.info",
        "at1.api.radio-browser.info", "nl1.api.radio-browser.info"
    )

    data class RadioStation(val name: String, val streamUrl: String, val favicon: String)

    fun searchRadio(query: String): List<RadioStation> {
        for (host in RADIO_HOSTS) {
            val text = httpGet(
                "https://$host/json/stations/search?name=" + enc(query) +
                    "&limit=8&hidebroken=true&order=clickcount&reverse=true"
            ) ?: continue
            val arr = runCatching { org.json.JSONArray(text) }.getOrNull() ?: continue
            val stations = (0 until arr.length()).mapNotNull { i ->
                val station = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = station.optString("url_resolved").ifBlank { station.optString("url") }
                if (url.isBlank()) return@mapNotNull null
                RadioStation(
                    name = station.optString("name").ifBlank { query },
                    streamUrl = url,
                    favicon = station.optString("favicon")
                )
            }
            if (stations.isNotEmpty()) return stations
        }
        return emptyList()
    }

    // -- Audiobooks (LibriVox, through the Internet Archive) ---------------------

    data class AudiobookHit(
        val title: String,
        val author: String,
        val streamUrl: String,
        val artworkUrl: String,
        val chapters: Int
    )

    fun searchAudiobook(query: String): AudiobookHit? {
        val text = httpGet(
            "https://archive.org/advancedsearch.php?q=" + enc(query) +
                "+AND+collection:librivoxaudio&fl%5B%5D=identifier&fl%5B%5D=title" +
                "&fl%5B%5D=creator&rows=5&page=1&output=json"
        ) ?: return null
        val docs = json(text)?.optJSONObject("response")?.optJSONArray("docs") ?: return null
        for (i in 0 until docs.length()) {
            val doc = docs.optJSONObject(i) ?: continue
            val identifier = doc.optString("identifier")
            if (identifier.isBlank()) continue
            val chapters = archiveChapterFiles(identifier)
            if (chapters.isEmpty()) continue
            // The first chapter in track order starts the book.
            val first = chapters.first()
            return AudiobookHit(
                title = doc.optString("title").ifBlank { query },
                author = doc.optString("creator").ifBlank { "LibriVox" },
                streamUrl = first.second,
                artworkUrl = archiveArtwork(identifier),
                chapters = chapters.size
            )
        }
        return null
    }

    // The item's mp3 chapters in name order (LibriVox names them 01-, 02-…).
    private fun archiveChapterFiles(identifier: String): List<Pair<String, String>> {
        val text = httpGet("https://archive.org/metadata/$identifier") ?: return emptyList()
        val files = json(text)?.optJSONArray("files") ?: return emptyList()
        return (0 until files.length()).mapNotNull { i ->
            val file = files.optJSONObject(i) ?: return@mapNotNull null
            val name = file.optString("name")
            if (!name.endsWith(".mp3")) return@mapNotNull null
            name to "https://archive.org/download/$identifier/${encodePath(name)}"
        }.sortedBy { it.first }
    }

    // -- Ebooks (Gutendex / Project Gutenberg) -----------------------------------

    data class EbookHit(
        val title: String,
        val author: String,
        val downloadUrl: String,
        val coverUrl: String
    )

    fun searchEbook(query: String): EbookHit? {
        val text = httpGet("https://gutendex.com/books?search=" + enc(query)) ?: return null
        val results = json(text)?.optJSONArray("results") ?: return null
        for (i in 0 until results.length()) {
            val book = results.optJSONObject(i) ?: continue
            val formats = book.optJSONObject("formats") ?: continue
            val epub = formats.optString("application/epub+zip")
            if (epub.isBlank()) continue
            val authors = book.optJSONArray("authors")
            val author = (0 until (authors?.length() ?: 0))
                .mapNotNull { j -> authors?.optJSONObject(j)?.optString("name") }
                .joinToString(", ")
            return EbookHit(
                title = book.optString("title").ifBlank { query },
                author = author.ifBlank { "Project Gutenberg" },
                downloadUrl = epub,
                coverUrl = formats.optString("image/jpeg").substringBefore('?')
            )
        }
        return null
    }

    // -- Videos (Internet Archive, PeerTube, Wikimedia Commons) ------------------

    // The unified video search's front door: every provider at once
    // (UnifiedVideos), ranked, then probed — only candidates whose
    // bytes verify as real video become cards, and at most three do,
    // so the user picks between working options, never dead links.
    fun searchVideos(
        query: String,
        duration: VideoDurationType = VideoDurationType.ANY
    ): List<MediaCard> {
        val ranked = UnifiedVideos.searchOpenVideos(query, duration)
        val cards = mutableListOf<MediaCard>()
        var probed = 0
        for (candidate in ranked) {
            if (cards.size >= MAX_VIDEO_CARDS || probed >= MAX_VIDEO_PROBES) break
            probed++
            if (!probePlayable(candidate.url, video = true)) continue
            cards += MediaCard(
                mediaType = MediaCard.TYPE_VIDEO,
                title = candidate.title,
                subtitle = candidate.source,
                artworkUrl = candidate.artworkUrl,
                streamOrDownloadUrl = candidate.url,
                fileExtension = candidate.ext.ifBlank { "mp4" },
                payloadJson = JSONObject().put("source", candidate.source)
            )
        }
        return cards
    }

    private const val MAX_VIDEO_CARDS = 3
    private const val MAX_VIDEO_PROBES = 6

    // SepiaSearch aggregates many instances; its search results carry no
    // files. The direct file lives on the video's own instance (the host in
    // the result's url), at /api/v1/videos/<uuid> — asking SepiaSearch for
    // the detail was the dead end that left PeerTube unplayable. The
    // unified search probes the winner like every other candidate; no
    // unverified fallback is offered here any more.
    fun peertubeVideoCandidates(query: String): List<VideoCandidate> {
        val text = httpGet(
            "https://sepiasearch.org/api/v1/search/videos?search=" + enc(query) + "&count=8",
            browser = true
        ) ?: return emptyList()
        val data = json(text)?.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<VideoCandidate>()
        for (i in 0 until minOf(data.length(), 4)) {
            val video = data.optJSONObject(i) ?: continue
            val pageUrl = video.optString("url")
            val host = pageUrl.substringAfter("://", "").substringBefore('/')
            val uuid = video.optString("uuid")
                .ifBlank { pageUrl.substringAfterLast('/') }
            if (host.isBlank() || uuid.isBlank()) continue
            val detail = json(
                httpGet("https://$host/api/v1/videos/$uuid", browser = true)
            ) ?: continue
            val file = peertubeFiles(detail).firstOrNull() ?: continue
            out += VideoCandidate(
                title = detail.optString("name").ifBlank { video.optString("name", query) },
                source = "PeerTube",
                artworkUrl = video.optString("previewUrl")
                    .ifBlank { video.optString("thumbnailUrl") },
                url = file,
                ext = "mp4",
                durationSec = detail.optInt("duration").takeIf { it > 0 },
                popularity = video.optDouble("views", 0.0)
            )
        }
        return out
    }

    // The instance's own mp4 files, best phone-sized first (720p, then 480p,
    // then whatever exists), skipping torrent-only entries.
    private fun peertubeFiles(detail: JSONObject): List<String> {
        val files = detail.optJSONArray("files") ?: return emptyList()
        val byLabel = mutableMapOf<String, String>()
        for (j in 0 until files.length()) {
            val file = files.optJSONObject(j) ?: continue
            val url = file.optString("fileUrl")
            if (!url.startsWith("http") || !url.endsWith(".mp4", ignoreCase = true)) continue
            val label = file.optJSONObject("resolution")?.optString("label")
                ?: file.optString("resolution")
            if (label.isNotBlank()) byLabel[label] = url
        }
        val ordered = listOf("720p", "480p", "360p", "1080p", "240p")
            .mapNotNull { byLabel[it] }
        return ordered + byLabel.values.filter { it !in ordered }
    }

    // Commons originals are usually VP9 WebM, which many phone decoders
    // refuse — the source of most "video won't play" results. The API's
    // derivatives carry smaller transcodes; take the 480p-class one (and a
    // true MP4 original whenever the file itself is one). The unified
    // search probes these like every other candidate.
    fun wikimediaVideoCandidates(query: String): List<VideoCandidate> {
        val text = httpGet(
            "https://commons.wikimedia.org/w/api.php?action=query&generator=search" +
                "&gsrsearch=" + enc(query) + "&gsrnamespace=6&gsrlimit=6" +
                "&prop=videoinfo&viprop=url|mime|derivatives|length&format=json"
        ) ?: return emptyList()
        val pages = json(text)?.optJSONObject("query")?.optJSONObject("pages") ?: return emptyList()
        val out = mutableListOf<VideoCandidate>()
        val keys = pages.keys()
        while (keys.hasNext() && out.size < 4) {
            val page = pages.optJSONObject(keys.next()) ?: continue
            val info = page.optJSONArray("videoinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            val original = info.optString("url")
            if (original.isBlank()) continue
            val url: String
            val ext: String
            if (mime == "video/mp4") {
                url = original
                ext = "mp4"
            } else if (mime == "video/webm" || mime == "video/ogv" || mime.isBlank()) {
                url = commonsDerivative(info) ?: original
                ext = extensionOf(url).ifBlank { "webm" }
            } else {
                continue
            }
            out += VideoCandidate(
                title = page.optString("title").removePrefix("File:")
                    .substringBeforeLast('.'),
                source = "Wikimedia Commons",
                artworkUrl = "",
                url = url.substringBefore('?'),
                ext = ext,
                durationSec = info.optDouble("length", 0.0).toInt().takeIf { it > 0 }
            )
        }
        return out
    }

    private fun commonsDerivative(info: JSONObject): String? {
        val derivatives = info.optJSONArray("derivatives") ?: return null
        var best: String? = null
        var bestScore = Int.MIN_VALUE
        for (i in 0 until derivatives.length()) {
            val der = derivatives.optJSONObject(i) ?: continue
            val src = der.optString("src")
            if (!src.startsWith("http")) continue
            val key = der.optString("transcodekey")
            val score = when {
                key.contains("480p") -> 30
                key.contains("360p") -> 25
                key.contains("720p") -> 20
                key.contains("240p") -> 15
                src.endsWith(".webm", ignoreCase = true) -> 10
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                best = src
            }
        }
        return best
    }

    // -- More open-content video (NASA, Library of Congress, Odysee) ------------

    // NASA's image & video library needs no key: a search lists items,
    // each item's collection.json lists its files. Prefer a phone-sized
    // mp4 (720p/1080p) over the multi-gigabyte original masters.
    fun nasaVideoCandidates(query: String): List<VideoCandidate> {
        val text = httpGet(
            "https://images-api.nasa.gov/search?q=" + enc(query) +
                "&media_type=video&page_size=6",
            browser = true
        ) ?: return emptyList()
        val items = json(text)?.optJSONObject("collection")?.optJSONArray("items")
            ?: return emptyList()
        val out = mutableListOf<VideoCandidate>()
        for (i in 0 until minOf(items.length(), 4)) {
            val item = items.optJSONObject(i) ?: continue
            val album = item.optString("href").takeIf { it.startsWith("http") } ?: continue
            val meta = item.optJSONArray("data")?.optJSONObject(0)
            val title = meta?.optString("title").orEmpty().ifBlank { query }
            var thumb = ""
            val links = item.optJSONArray("links")
            for (j in 0 until (links?.length() ?: 0)) {
                val href = links?.optJSONObject(j)?.optString("href").orEmpty()
                if (href.contains("~medium.jpg")) thumb = href
                if (thumb.isBlank() && href.endsWith(".jpg")) thumb = href
            }
            val filesText = httpGet(album, browser = true) ?: continue
            val files = runCatching { org.json.JSONArray(filesText) }.getOrNull() ?: continue
            val mp4 = pickNasaMp4(files) ?: continue
            out += VideoCandidate(
                title = title, source = "NASA", artworkUrl = thumb, url = mp4, ext = "mp4"
            )
        }
        return out
    }

    private fun pickNasaMp4(files: org.json.JSONArray): String? {
        val mp4s = (0 until files.length()).mapNotNull { i ->
            files.optString(i).takeIf { it.substringBefore('?').lowercase().endsWith(".mp4") }
        }
        if (mp4s.isEmpty()) return null
        fun rankOf(url: String): Int {
            val lower = url.lowercase()
            var score = 0
            if ("720" in lower) score += 40
            if ("1080" in lower) score += 30
            if ("~medium" in lower) score += 20
            if ("~orig" in lower) score -= 50
            if ("~large" in lower) score -= 10
            if ("caption" in lower || "subtitle" in lower) score -= 100
            return score
        }
        return mp4s.maxByOrNull { rankOf(it) }
    }

    // The Library of Congress's open collections: search for video
    // items, then read the item's own file list for a downloadable mp4.
    // Best effort behind the browser agent — the service is slow, and a
    // miss here never holds up the other providers.
    fun locVideoCandidates(query: String): List<VideoCandidate> {
        val text = httpGet(
            "https://www.loc.gov/search/?q=" + enc(query) +
                "&fo=json&c=12&at=results,pagination",
            browser = true
        ) ?: return emptyList()
        val results = json(text)?.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<VideoCandidate>()
        var fetched = 0
        for (i in 0 until results.length()) {
            if (fetched >= 2 || out.size >= 2) break
            val result = results.optJSONObject(i) ?: continue
            val id = result.optString("id")
            if (!id.startsWith("https://www.loc.gov/item/")) continue
            if (!locLooksVideo(result)) continue
            fetched++
            val itemText = httpGet(id.trimEnd('/') + "/?fo=json", browser = true) ?: continue
            val item = json(itemText)?.optJSONObject("item") ?: continue
            val mp4 = locMp4(item) ?: continue
            out += VideoCandidate(
                title = item.optString("title").ifBlank { result.optString("title", query) },
                source = "Library of Congress",
                artworkUrl = item.optJSONArray("image_url")?.optString(0).orEmpty(),
                url = mp4,
                ext = "mp4"
            )
        }
        return out
    }

    private fun locLooksVideo(result: JSONObject): Boolean {
        val types = result.optJSONArray("type")
            ?.let { arr -> (0 until arr.length()).joinToString(" ") { arr.optString(it) } }
            .orEmpty().lowercase()
        val mimes = result.optJSONArray("mime_type")
            ?.let { arr -> (0 until arr.length()).joinToString(" ") { arr.optString(it) } }
            .orEmpty().lowercase()
        return "video" in types || "webcast" in types || "motion" in types || "video" in mimes
    }

    private fun locMp4(item: JSONObject): String? {
        val resources = item.optJSONArray("resources") ?: return null
        var fallback: String? = null
        for (i in 0 until resources.length()) {
            val files = resources.optJSONObject(i)?.optJSONArray("files") ?: continue
            for (j in 0 until files.length()) {
                val file = files.optJSONObject(j) ?: continue
                val url = file.optString("url")
                if (!url.startsWith("http")) continue
                val mime = file.optString("mime_type")
                val isMp4 = mime.contains("mp4") ||
                    url.substringBefore('?').lowercase().endsWith(".mp4")
                if (!isMp4) continue
                if (mime.contains("mp4")) return url
                if (fallback == null) fallback = url
            }
        }
        return fallback
    }

    // Odysee (LBRY): claim_search needs no key. A claim's own page URL
    // redirects to its direct mp4, which the unified probe verifies
    // like every other candidate.
    fun odyseeVideoCandidates(query: String): List<VideoCandidate> {
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "claim_search")
            .put(
                "params", JSONObject()
                    .put("text", query)
                    .put("stream_types", org.json.JSONArray().put("video"))
                    .put("page_size", 5)
            )
            .put("id", 1)
            .toString()
        val text = httpPostJson("https://api.na-backend.odysee.com/api/v1/proxy", body)
            ?: return emptyList()
        val items = json(text)?.optJSONObject("result")?.optJSONArray("items")
            ?: return emptyList()
        val out = mutableListOf<VideoCandidate>()
        for (i in 0 until items.length()) {
            val claim = items.optJSONObject(i) ?: continue
            val value = claim.optJSONObject("value") ?: continue
            if (value.optString("stream_type") != "video") continue
            val claimId = claim.optString("claim_id")
            val name = claim.optString("normalized_name").ifBlank { claim.optString("name") }
            if (claimId.isBlank() || name.isBlank()) continue
            out += VideoCandidate(
                title = value.optString("title").ifBlank { name },
                source = "Odysee",
                artworkUrl = value.optJSONObject("thumbnail")?.optString("url").orEmpty(),
                url = "https://odysee.com/\$/stream/$name/$claimId",
                ext = "mp4",
                durationSec = value.optJSONObject("video")?.optInt("duration")?.takeIf { it > 0 },
                popularity = claim.optJSONObject("meta")?.optString("support_amount")
                    ?.toDoubleOrNull() ?: 0.0
            )
        }
        return out
    }

    // Europeana's open video (TYPE:VIDEO, reusability open). Needs a
    // free API key in local.properties (europeanaApiKey) — without one
    // this provider quietly skips itself.
    fun europeanaVideoCandidates(query: String): List<VideoCandidate> {
        val key = com.supernova.launcher.BuildConfig.EUROPEANA_API_KEY
        if (key.isBlank()) return emptyList()
        val text = httpGet(
            "https://api.europeana.eu/search.json?wskey=" + enc(key) +
                "&query=" + enc(query) +
                "&qf=TYPE%3AVIDEO&qf=REUSABILITY%3Aopen&media=true&rows=8"
        ) ?: return emptyList()
        val items = json(text)?.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<VideoCandidate>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val shownBy = item.optString("edmIsShownBy")
            if (!shownBy.substringBefore('?').lowercase().endsWith(".mp4")) continue
            out += VideoCandidate(
                title = item.optJSONArray("dcTitle")?.optString(0).orEmpty().ifBlank { query },
                source = "Europeana",
                artworkUrl = item.optString("edmPreview"),
                url = shownBy,
                ext = "mp4"
            )
        }
        return out
    }

    // Vimeo's Creative Commons videos, where a downloadable mp4 is
    // offered. Needs a token in local.properties (vimeoAccessToken) —
    // without one this provider quietly skips itself.
    fun vimeoVideoCandidates(query: String): List<VideoCandidate> {
        val token = com.supernova.launcher.BuildConfig.VIMEO_ACCESS_TOKEN
        if (token.isBlank()) return emptyList()
        val text = httpGetAuth(
            "https://api.vimeo.com/videos?query=" + enc(query) +
                "&per_page=8&fields=name,duration,license,link,pictures.sizes.link," +
                "download.link,download.type,download.quality",
            token
        ) ?: return emptyList()
        val data = json(text)?.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<VideoCandidate>()
        for (i in 0 until data.length()) {
            val video = data.optJSONObject(i) ?: continue
            if (!vimeoOpenLicense(video.optString("license"))) continue
            val downloads = video.optJSONArray("download") ?: continue
            var best: String? = null
            var bestRank = Int.MAX_VALUE
            for (j in 0 until downloads.length()) {
                val download = downloads.optJSONObject(j) ?: continue
                val link = download.optString("link")
                if (!link.substringBefore('?').lowercase().endsWith(".mp4")) continue
                val rank = when (download.optString("quality")) {
                    "720p" -> 0
                    "1080p" -> 1
                    "360p" -> 2
                    else -> 3
                }
                if (rank < bestRank) {
                    bestRank = rank
                    best = link
                }
            }
            val file = best ?: continue
            val sizes = video.optJSONObject("pictures")?.optJSONArray("sizes")
            out += VideoCandidate(
                title = video.optString("name").ifBlank { query },
                source = "Vimeo",
                artworkUrl = sizes?.optJSONObject(0)?.optString("link").orEmpty(),
                url = file,
                ext = "mp4",
                durationSec = video.optInt("duration").takeIf { it > 0 }
            )
        }
        return out
    }

    // Creative Commons / public domain only: anything that names a
    // license must name an open one; an unnamed license is left to the
    // download list (Vimeo only offers downloads the owner allowed).
    private fun vimeoOpenLicense(license: String): Boolean {
        val lower = license.lowercase()
        if (lower.isBlank()) return true
        return "cc" in lower || "public" in lower || lower == "0" || "zero" in lower
    }

    // -- APKs (F-Droid, GitHub Releases) ------------------------------------------

    data class ApkHit(
        val title: String,
        val packageName: String,
        val versionName: String,
        val downloadUrl: String,
        val iconUrl: String,
        val source: String
    )

    fun searchApk(query: String): ApkHit? {
        fdroidApk(query)?.let { return it }
        return githubApk(query)
    }

    // F-Droid: its package search is a page and its per-package API is
    // gone (404s now); the repo index (index-v1.json) is the ground
    // truth both replaced it with. It is far too big to fetch per ask,
    // so only the candidate packages' entries are pulled from it: the
    // search page names candidates (scored as before), then the index
    // is fetched once and each wanted package's version array is cut
    // out of it, keeping the newest version's apkName — the only name
    // guaranteed to exist at /repo/<apkName>.
    private fun fdroidApk(query: String): ApkHit? {
        val searchHtml = httpGet(
            "https://f-droid.org/packages/?q=" + enc(query), browser = true
        ) ?: return null
        val packageNames = Regex("/packages/([a-zA-Z0-9._]+)/")
            .findAll(searchHtml)
            .map { it.groupValues[1] }
            .filter { it != "packages" }
            .distinct()
            .sortedByDescending { fdroidScore(it, query) }
            .take(4)
            .toList()
        if (packageNames.isEmpty()) return null
        val index = httpGet("https://f-droid.org/repo/index-v1.json") ?: return null
        for (pkg in packageNames) {
            val entry = newestIndexEntry(index, pkg) ?: continue
            val apkName = entry.optString("apkName")
            if (apkName.isBlank()) continue
            return ApkHit(
                title = fdroidTitle(pkg),
                packageName = pkg,
                versionName = entry.optString("versionName"),
                downloadUrl = "https://f-droid.org/repo/$apkName",
                iconUrl = "https://f-droid.org/data/icons/$pkg.128.png",
                source = "F-Droid"
            )
        }
        return null
    }

    // The newest version entry of [pkg] in the repo index.
    private fun newestIndexEntry(index: String, pkg: String): JSONObject? {
        val versions = packageVersions(index, pkg) ?: return null
        val entries = runCatching { JSONArray(versions) }.getOrNull() ?: return null
        var best: JSONObject? = null
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            if (best == null || entry.optInt("versionCode") > best.optInt("versionCode")) {
                best = entry
            }
        }
        return best
    }

    // The raw version array `[...]` of [pkg] in the index text, cut by
    // bracket depth: version entries hold nested arrays, so a regex to
    // the first `]` is not enough.
    private fun packageVersions(index: String, pkg: String): String? {
        val key = index.indexOf("\"$pkg\":")
        if (key < 0) return null
        val open = index.indexOf('[', key)
        if (open < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        var i = open
        while (i < index.length) {
            val c = index[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return index.substring(open, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    // The search page lists lookalikes first; the package that actually
    // matches the words asked for wins.
    private fun fdroidScore(pkg: String, query: String): Int {
        val lowerPkg = pkg.lowercase()
        val tokens = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 1 }
        var score = 0
        tokens.forEach { token ->
            if (token in lowerPkg) score += 10
            if (lowerPkg.substringAfterLast('.') == token) score += 20
        }
        return score
    }

    // The API carries no display name; the package's last segment, tidied,
    // is the honest title until the app itself is installed.
    private fun fdroidTitle(pkg: String): String {
        val segment = pkg.substringAfterLast('.')
        return segment.replaceFirstChar { it.uppercase() }
    }

    // GitHub Releases: the repo search, then its newest release's .apk asset.
    private fun githubApk(query: String): ApkHit? {
        val text = httpGet(
            "https://api.github.com/search/repositories?q=" + enc("$query android") +
                "&sort=stars&order=desc&per_page=5"
        ) ?: return null
        val items = json(text)?.optJSONArray("items") ?: return null
        for (i in 0 until items.length()) {
            val repo = items.optJSONObject(i) ?: continue
            val fullName = repo.optString("full_name")
            if (fullName.isBlank()) continue
            val release = json(
                httpGet("https://api.github.com/repos/$fullName/releases/latest")
            ) ?: continue
            val assets = release.optJSONArray("assets") ?: continue
            // Releases often ship several apks (arm64, x86, universal,
            // debug); the universal/arm build is the one this phone runs.
            var bestAsset: String? = null
            var bestApkScore = Int.MIN_VALUE
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                val url = asset.optString("browser_download_url")
                if (!url.endsWith(".apk", ignoreCase = true)) continue
                val name = asset.optString("name").lowercase()
                val score = when {
                    "debug" in name -> -50
                    "arm64" in name -> 30
                    "universal" in name -> 25
                    "arm-v7" in name || "armeabi" in name -> 10
                    "x86" in name -> -10
                    else -> 0
                }
                if (score > bestApkScore) {
                    bestApkScore = score
                    bestAsset = url
                }
            }
            if (bestAsset != null) {
                return ApkHit(
                    title = repo.optString("full_name").substringAfter('/'),
                    packageName = "",
                    versionName = release.optString("tag_name"),
                    downloadUrl = bestAsset,
                    // No artwork URL exists for a GitHub release apk; the
                    // card draws a monogram tile (or the real icon once
                    // installed) instead of the repo owner's avatar.
                    iconUrl = "",
                    source = "GitHub"
                )
            }
        }
        return null
    }

    // -- Pictures (the unified image search's providers) ---------------------
    // Every candidate is merged by UnifiedImages, ranked, probed for real
    // image bytes, and only then shown. Each provider is key-free except
    // Brave (skipped silently without a saved key).

    // Wikipedia: the exact-title page's lead image first (the photo of
    // the person/place itself), then search hits with page images.
    fun wikipediaImageCandidates(query: String): List<ImageCandidate> {
        val out = mutableListOf<ImageCandidate>()
        val exact = json(
            httpGet(
                "https://en.wikipedia.org/w/api.php?action=query&format=json" +
                    "&titles=" + enc(query) +
                    "&prop=pageimages|info&inprop=url&piprop=original|thumbnail&pithumbsize=800"
            )
        )?.optJSONObject("query")?.optJSONObject("pages")
        exact?.let { pages ->
            val keys = pages.keys()
            while (keys.hasNext() && out.size < 2) {
                val page = pages.optJSONObject(keys.next()) ?: continue
                val thumb = page.optJSONObject("thumbnail")?.optString("source").orEmpty()
                val original = page.optJSONObject("original")?.optString("source").orEmpty()
                val url = thumb.ifBlank { original }
                if (url.isBlank()) continue
                out += ImageCandidate(
                    url = url,
                    thumbnailUrl = thumb.ifBlank { url },
                    title = page.optString("title").ifBlank { query },
                    source = "Wikipedia",
                    credit = "Wikipedia",
                    pageUrl = page.optString("fullurl")
                )
            }
        }
        val searched = json(
            httpGet(
                "https://en.wikipedia.org/w/api.php?action=query&format=json&generator=search" +
                    "&gsrsearch=" + enc(query) + "&gsrlimit=6" +
                    "&prop=pageimages|info&inprop=url&piprop=thumbnail|original&pithumbsize=800"
            )
        )?.optJSONObject("query")?.optJSONObject("pages") ?: return out
        val keys = searched.keys()
        while (keys.hasNext() && out.size < 8) {
            val page = searched.optJSONObject(keys.next()) ?: continue
            val thumb = page.optJSONObject("thumbnail")?.optString("source").orEmpty()
            val original = page.optJSONObject("original")?.optString("source").orEmpty()
            val url = thumb.ifBlank { original }
            if (url.isBlank()) continue
            out += ImageCandidate(
                url = url,
                thumbnailUrl = thumb.ifBlank { url },
                title = page.optString("title").ifBlank { query },
                source = "Wikipedia",
                credit = "Wikipedia",
                pageUrl = page.optString("fullurl")
            )
        }
        return out
    }

    // Wikimedia Commons: file search with sizes, mime and license/about
    // metadata. JPEG/PNG/WebP only (SVG posters render poorly offline).
    fun commonsImageCandidates(query: String): List<ImageCandidate> {
        val text = httpGet(
            "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search" +
                "&gsrsearch=" + enc(query) + "&gsrnamespace=6&gsrlimit=10" +
                "&prop=imageinfo&iiprop=url|size|mime|extmetadata&iiurlwidth=800"
        ) ?: return emptyList()
        val pages = json(text)?.optJSONObject("query")?.optJSONObject("pages")
            ?: return emptyList()
        val out = mutableListOf<ImageCandidate>()
        val keys = pages.keys()
        while (keys.hasNext() && out.size < 10) {
            val page = pages.optJSONObject(keys.next()) ?: continue
            val info = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            if (mime != "image/jpeg" && mime != "image/png" && mime != "image/webp") continue
            val direct = info.optString("url")
            val thumb = info.optString("thumburl")
            val url = if (thumb.startsWith("http")) thumb else direct
            if (!url.startsWith("http")) continue
            val meta = info.optJSONObject("extmetadata")
            val license = meta?.optJSONObject("LicenseShortName")?.optString("value").orEmpty()
            val artist = meta?.optJSONObject("Artist")?.optString("value").orEmpty()
                .replace(Regex("<[^>]+>"), "").trim()
            out += ImageCandidate(
                url = url,
                thumbnailUrl = thumb.ifBlank { url },
                title = page.optString("title").removePrefix("File:")
                    .substringBeforeLast('.').replace('_', ' '),
                source = "Wikimedia Commons",
                credit = artist.ifBlank { "Wikimedia Commons" },
                license = license,
                width = info.optInt("width"),
                height = info.optInt("height"),
                pageUrl = info.optString("descriptionurl")
            )
        }
        return out
    }

    // Openverse: anonymous search is only ~10/day per IP. A 429 comes
    // back as a plain miss here (httpGet null) — never retried in a loop;
    // UnifiedImages' per-query cache keeps repeat asks off the quota.
    fun openverseImageCandidates(query: String): List<ImageCandidate> {
        val text = httpGet(
            "https://api.openverse.org/v1/images/?q=" + enc(query) +
                "&page_size=20&mature=false"
        ) ?: return emptyList()
        val results = json(text)?.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<ImageCandidate>()
        for (i in 0 until minOf(results.length(), 10)) {
            val item = results.optJSONObject(i) ?: continue
            val url = item.optString("url")
            if (!url.startsWith("http")) continue
            val license = item.optString("license") +
                item.optString("license_version").let { if (it.isBlank()) "" else " $it" }
            out += ImageCandidate(
                url = url,
                thumbnailUrl = item.optString("thumbnail").ifBlank { url },
                title = item.optString("title").ifBlank { query },
                source = "Openverse",
                credit = item.optString("creator").ifBlank { "Openverse" },
                license = license.trim(),
                width = item.optInt("width"),
                height = item.optInt("height"),
                pageUrl = item.optString("foreign_landing_url")
            )
        }
        return out
    }

    // Library of Congress photos: the JSON search, best-effort behind the
    // browser agent like the video side.
    fun locImageCandidates(query: String): List<ImageCandidate> {
        val text = httpGet(
            "https://www.loc.gov/photos/?q=" + enc(query) + "&fo=json&c=12",
            browser = true
        ) ?: return emptyList()
        val results = json(text)?.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<ImageCandidate>()
        for (i in 0 until results.length()) {
            if (out.size >= 6) break
            val item = results.optJSONObject(i) ?: continue
            val url = locImageUrl(item) ?: continue
            out += ImageCandidate(
                url = url,
                thumbnailUrl = url,
                title = item.optString("title").ifBlank { query },
                source = "Library of Congress",
                credit = "Library of Congress",
                pageUrl = item.optString("id").ifBlank { item.optString("url") }
            )
        }
        return out
    }

    private fun locImageUrl(item: JSONObject): String? {
        val tiles = item.optJSONArray("image_url")
        if (tiles != null && tiles.length() > 0) {
            // Smallest tile first, largest last (#h=<px>): take the
            // biggest real picture, not the 150px thumbnail.
            val sized = (0 until tiles.length())
                .map { tiles.optString(it) }
                .filter { it.startsWith("http") }
                .maxByOrNull { Regex("#h=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
            if (sized != null) return sized
        }
        val imageUrl = item.optString("image_url").ifBlank { null }
        if (!imageUrl.isNullOrBlank() && imageUrl.startsWith("http")) return imageUrl
        val urls = item.optJSONArray("urls") ?: return null
        for (j in 0 until urls.length()) {
            val candidate = urls.optString(j)
            val lower = candidate.substringBefore('?').lowercase()
            if (candidate.startsWith("http") &&
                (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                    lower.endsWith(".webp"))
            ) return candidate
        }
        return null
    }

    // NASA's image library (the video side's sibling): search, then the
    // item's file list, preferring a phone-sized jpg over the master.
    fun nasaImageCandidates(query: String): List<ImageCandidate> {
        val text = httpGet(
            "https://images-api.nasa.gov/search?q=" + enc(query) +
                "&media_type=image&page_size=6",
            browser = true
        ) ?: return emptyList()
        val items = json(text)?.optJSONObject("collection")?.optJSONArray("items")
            ?: return emptyList()
        val out = mutableListOf<ImageCandidate>()
        for (i in 0 until minOf(items.length(), 4)) {
            val item = items.optJSONObject(i) ?: continue
            val album = item.optString("href").takeIf { it.startsWith("http") } ?: continue
            val meta = item.optJSONArray("data")?.optJSONObject(0)
            val title = meta?.optString("title").orEmpty().ifBlank { query }
            val nasaId = meta?.optString("nasa_id").orEmpty()
            var thumb = ""
            val links = item.optJSONArray("links")
            for (j in 0 until (links?.length() ?: 0)) {
                val href = links?.optJSONObject(j)?.optString("href").orEmpty()
                if (href.contains("~medium.jpg")) thumb = href
                if (thumb.isBlank() && href.endsWith(".jpg")) thumb = href
            }
            val filesText = httpGet(album, browser = true) ?: continue
            val files = runCatching { JSONArray(filesText) }.getOrNull() ?: continue
            val jpg = pickNasaImage(files) ?: thumb.takeIf { it.isNotBlank() } ?: continue
            out += ImageCandidate(
                url = jpg,
                thumbnailUrl = thumb.ifBlank { jpg },
                title = title,
                source = "NASA",
                credit = "NASA",
                pageUrl = if (nasaId.isBlank()) "" else "https://images.nasa.gov/details/$nasaId"
            )
        }
        return out
    }

    private fun pickNasaImage(files: JSONArray): String? {
        val jpgs = (0 until files.length()).mapNotNull { i ->
            files.optString(i).takeIf {
                val lower = it.substringBefore('?').lowercase()
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
            }
        }
        if (jpgs.isEmpty()) return null
        fun rankOf(url: String): Int {
            val lower = url.lowercase()
            var score = 0
            if ("~medium" in lower) score += 40
            if ("~large" in lower) score += 30
            if ("~small" in lower) score -= 10
            if ("~orig" in lower) score -= 50
            if ("thumb" in lower) score -= 20
            if ("caption" in lower || "subtitle" in lower) score -= 100
            return score
        }
        return jpgs.maxByOrNull { rankOf(it) }
    }

    // Internet Archive images: search page, then the item's own jpg
    // (smallest master that is still a real picture, not a thumbnail).
    fun archiveImageCandidates(query: String): List<ImageCandidate> {
        val text = httpGet(
            "https://archive.org/advancedsearch.php?q=" + enc(query) +
                "+AND+mediatype:image&fl%5B%5D=identifier&fl%5B%5D=title" +
                "&rows=8&page=1&output=json"
        ) ?: return emptyList()
        val docs = json(text)?.optJSONObject("response")?.optJSONArray("docs")
            ?: return emptyList()
        val out = mutableListOf<ImageCandidate>()
        for (i in 0 until docs.length()) {
            if (out.size >= 4) break
            val doc = docs.optJSONObject(i) ?: continue
            val id = doc.optString("identifier")
            if (id.isBlank()) continue
            val title = doc.optString("title").ifBlank { query }
            val metaText = httpGet("https://archive.org/metadata/" + enc(id)) ?: continue
            val files = json(metaText)?.optJSONArray("files") ?: continue
            val file = pickArchiveImage(files) ?: continue
            val name = file.optString("name")
            if (name.isBlank()) continue
            out += ImageCandidate(
                url = "https://archive.org/download/$id/" + name.replace(" ", "%20"),
                thumbnailUrl = "https://archive.org/download/$id/" + name.replace(" ", "%20"),
                title = title,
                source = "Internet Archive",
                credit = "Internet Archive",
                pageUrl = "https://archive.org/details/$id"
            )
        }
        return out
    }

    private fun pickArchiveImage(files: JSONArray): JSONObject? {
        var best: JSONObject? = null
        var bestScore = Int.MIN_VALUE
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val name = file.optString("name").lowercase()
            val isImage = name.endsWith(".jpg") || name.endsWith(".jpeg") ||
                name.endsWith(".png") || name.endsWith(".webp")
            if (!isImage) continue
            if ("thumb" in name || name.contains("__")) continue
            val size = file.optString("size").toLongOrNull() ?: 0L
            // Prefer a real photo (hundreds of KB) over both thumbnails
            // and multi-megabyte originals a phone would crawl on.
            val score = when {
                size in 100_000..8_000_000 -> 50
                size in 20_000..100_000 -> 30
                size > 8_000_000 -> 10
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                best = file
            }
        }
        return best
    }

    // Brave Image Search: only with the user's own saved key (AI
    // settings); no key means this provider is skipped silently. The
    // API wants the key in X-Subscription-Token, not Authorization.
    fun braveImageCandidates(query: String, apiKey: String): List<ImageCandidate> {
        if (apiKey.isBlank()) return emptyList()
        val text = httpGetHeader(
            "https://api.search.brave.com/res/v1/images/search?q=" + enc(query) + "&count=10",
            "X-Subscription-Token", apiKey
        ) ?: return emptyList()
        val results = json(text)?.optJSONObject("web")?.optJSONArray("results")
            ?: return emptyList()
        val out = mutableListOf<ImageCandidate>()
        for (i in 0 until minOf(results.length(), 8)) {
            val item = results.optJSONObject(i) ?: continue
            val thumb = item.optJSONObject("thumbnail")
            val direct = item.optJSONObject("properties")?.optString("url").orEmpty()
                .ifBlank { item.optString("url") }
                .ifBlank { thumb?.optString("original").orEmpty() }
            if (!direct.startsWith("http")) continue
            val thumbUrl = thumb?.optString("src").orEmpty().ifBlank { direct }
            val pageUrl = item.optString("url").takeIf { it != direct }.orEmpty()
            out += ImageCandidate(
                url = direct,
                thumbnailUrl = thumbUrl,
                title = item.optString("title").ifBlank { query },
                source = "Brave",
                credit = item.optString("source").ifBlank { "Brave Image Search" },
                pageUrl = pageUrl
            )
        }
        return out
    }

    // GET with one extra header (Brave's token header); null on failure.
    private fun httpGetHeader(url: String, header: String, value: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty(header, value)
                setRequestProperty("Accept", "application/json")
            }
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("brave image search", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    // Does this URL serve real image bytes? One ranged read: JPEG, PNG,
    // WebP or GIF signatures (or an image/* type with sane size) count;
    // an HTML error page or a few-hundred-byte stub does not. Candidates
    // are probed in ranked order and the first real images win, so a
    // dead link is never shown.
    fun probeImage(url: String): Boolean {
        if (!url.startsWith("http")) return false
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Range", "bytes=0-2047")
            }
            if (connection.responseCode !in 200..299) return false
            val type = connection.contentType?.lowercase().orEmpty()
            if (type.contains("text/html") || type.contains("application/json") ||
                type.contains("text/xml") || type.contains("application/xml")
            ) return false
            if (connection.responseCode == 200 &&
                connection.contentLengthLong in 1..8192
            ) return false
            val buffer = ByteArray(2048)
            val read = connection.inputStream.use { it.read(buffer) }
            if (read < 4) return false
            val head = buffer.copyOf(read)
            isImageHead(head) || type.startsWith("image/")
        } catch (e: java.io.IOException) {
            com.supernova.launcher.Diagnostics.caught("image probe", e)
            false
        } finally {
            connection?.disconnect()
        }
    }

    internal fun isImageHead(head: ByteArray): Boolean {
        fun byteAt(i: Int) = head.getOrNull(i)?.toInt()?.and(0xFF) ?: 0
        return when {
            // JPEG: FF D8 FF
            byteAt(0) == 0xFF && byteAt(1) == 0xD8 && byteAt(2) == 0xFF -> true
            // PNG: 89 50 4E 47
            byteAt(0) == 0x89 && byteAt(1) == 0x50 && byteAt(2) == 0x4E && byteAt(3) == 0x47 ->
                true
            // WEBP: "RIFF" .... "WEBP"
            byteAt(0) == 0x52 && byteAt(1) == 0x49 && byteAt(2) == 0x46 && byteAt(3) == 0x46 &&
                byteAt(8) == 0x57 && byteAt(9) == 0x45 && byteAt(10) == 0x42 && byteAt(11) == 0x50 ->
                true
            // GIF: "GIF8"
            byteAt(0) == 0x47 && byteAt(1) == 0x49 && byteAt(2) == 0x46 && byteAt(3) == 0x38 -> true
            else -> false
        }
    }

    // -- Wallpapers (Wikimedia Commons, NASA APOD) --------------------------------

    data class WallpaperHit(
        val title: String,
        val imageUrl: String,
        val source: String,
        val credit: String
    )

    fun searchWallpaper(query: String, source: String?): WallpaperHit? {
        if (source == "nasa_apod") {
            nasaApod()?.let { return it }
        }
        wikimediaWallpaper(query)?.let { return it }
        return nasaApod()
    }

    private fun wikimediaWallpaper(query: String): WallpaperHit? {
        val text = httpGet(
            "https://commons.wikimedia.org/w/api.php?action=query&generator=search" +
                "&gsrsearch=" + enc(query) + "&gsrnamespace=6&gsrlimit=10" +
                "&prop=imageinfo&iiprop=url|size|mime&format=json"
        ) ?: return null
        val pages = json(text)?.optJSONObject("query")?.optJSONObject("pages") ?: return null
        var best: WallpaperHit? = null
        var bestPixels = 0
        val keys = pages.keys()
        while (keys.hasNext()) {
            val page = pages.optJSONObject(keys.next()) ?: continue
            val info = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            if (mime != "image/jpeg" && mime != "image/png") continue
            val url = info.optString("url")
            if (url.isBlank()) continue
            val pixels = info.optInt("width") * info.optInt("height")
            if (pixels > bestPixels) {
                bestPixels = pixels
                best = WallpaperHit(
                    title = page.optString("title").removePrefix("File:").substringBeforeLast('.'),
                    imageUrl = url,
                    source = "Wikimedia Commons",
                    credit = page.optString("title")
                )
            }
        }
        return best
    }

    private fun nasaApod(): WallpaperHit? {
        val info = json(httpGet("https://api.nasa.gov/planetary/apod?api_key=DEMO_KEY"))
            ?: return null
        if (info.optString("media_type") != "image") return null
        val url = info.optString("hdurl").ifBlank { info.optString("url") }
        if (url.isBlank()) return null
        return WallpaperHit(
            title = info.optString("title").ifBlank { "NASA APOD" },
            imageUrl = url,
            source = "NASA APOD",
            credit = "NASA/APOD"
        )
    }

    // -- Weather (Open-Meteo, as a card payload) ----------------------------------

    data class WeatherReading(
        val place: String,
        val tempC: Double,
        val highC: Double,
        val lowC: Double,
        val precipProb: Int,
        val code: Int,
        val windKmh: Double
    )

    fun weather(query: String): WeatherReading? {
        var place = query
        for (lead in listOf("weather in", "weather for", "forecast in", "forecast for")) {
            if (place.lowercase().startsWith(lead)) {
                place = place.substring(lead.length).trim()
            }
        }
        place = place.trim().trim('?')
        if (place.isBlank()) return null
        val geo = json(
            httpGet(
                "https://geocoding-api.open-meteo.com/v1/search?name=" + enc(place) +
                    "&count=1&language=en&format=json"
            )
        )?.optJSONArray("results")?.optJSONObject(0) ?: return null
        val lat = geo.optDouble("latitude")
        val lon = geo.optDouble("longitude")
        if (lat == 0.0 && lon == 0.0) return null
        val placeName = listOfNotNull(
            geo.optString("name").ifBlank { null },
            geo.optString("country").ifBlank { null }
        ).joinToString(", ")
        val forecast = json(
            httpGet(
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,weather_code,wind_speed_10m" +
                    "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                    "&forecast_days=1&timezone=auto"
            )
        ) ?: return null
        val current = forecast.optJSONObject("current") ?: return null
        val daily = forecast.optJSONObject("daily")
        return WeatherReading(
            place = placeName.ifBlank { place },
            tempC = current.optDouble("temperature_2m"),
            highC = daily?.optJSONArray("temperature_2m_max")?.optDouble(0) ?: 0.0,
            lowC = daily?.optJSONArray("temperature_2m_min")?.optDouble(0) ?: 0.0,
            precipProb = daily?.optJSONArray("precipitation_probability_max")?.optInt(0) ?: 0,
            code = current.optInt("weather_code"),
            windKmh = current.optDouble("wind_speed_10m")
        )
    }

    // -- Recipes (TheMealDB) -------------------------------------------------------

    data class RecipeHit(
        val name: String,
        val thumbnail: String,
        val instructions: String,
        val ingredients: List<Pair<String, String>>,
        val youtubeUrl: String,
        val sourceUrl: String
    )

    fun searchRecipe(query: String): RecipeHit? {
        val text = httpGet(
            "https://www.themealdb.com/api/json/v1/1/search.php?s=" + enc(query)
        ) ?: return null
        val meals = json(text)?.optJSONArray("meals") ?: return null
        val meal = meals.optJSONObject(0) ?: return null
        val ingredients = mutableListOf<Pair<String, String>>()
        var index = 1
        while (index <= 20) {
            val name = meal.optString("strIngredient$index")
            val measure = meal.optString("strMeasure$index")
            if (name.isNotBlank() && name != "null") {
                ingredients += name.trim() to measure.trim()
            }
            index++
        }
        return RecipeHit(
            name = meal.optString("strMeal").ifBlank { query },
            thumbnail = meal.optString("strMealThumb"),
            instructions = meal.optString("strInstructions"),
            ingredients = ingredients,
            youtubeUrl = meal.optString("strYoutube"),
            sourceUrl = meal.optString("strSource")
        )
    }

    // -- Currency (Frankfurter, open.er-api after it) ------------------------------

    data class CurrencyResult(
        val amount: Double,
        val from: String,
        val to: String,
        val converted: Double,
        val rate: Double
    )

    private val CURRENCY_ASK = Regex(
        "(?:convert\\s+)?([0-9][0-9.,]*)\\s*([a-z]{3})\\s+(?:to|in|into)\\s*([a-z]{3})",
        RegexOption.IGNORE_CASE
    )

    fun currency(query: String): CurrencyResult? {
        val match = CURRENCY_ASK.find(query) ?: return null
        val amount = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val from = match.groupValues[2].uppercase()
        val to = match.groupValues[3].uppercase()
        if (from == to || from.length != 3 || to.length != 3) return null
        val frank = json(httpGet("https://api.frankfurter.app/latest?from=$from&to=$to"))
        val rate = frank?.optJSONObject("rates")?.optDouble(to)
        if (rate != null && rate > 0) {
            return CurrencyResult(amount, from, to, amount * rate, rate)
        }
        val fallback = json(httpGet("https://open.er-api.com/v6/latest/$from"))
        val fallbackRate = fallback?.optJSONObject("rates")?.optDouble(to) ?: return null
        return CurrencyResult(amount, from, to, amount * fallbackRate, fallbackRate)
    }

    // -- Shared helpers -------------------------------------------------------------

    fun extensionOf(url: String): String {
        val name = url.substringAfterLast('/').substringBefore('?').lowercase()
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return ""
        return name.substring(dot + 1)
    }

    private fun String.unescapeXml(): String = this
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace(Regex("&#(\\d+);")) {
            it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: it.value
        }
}
