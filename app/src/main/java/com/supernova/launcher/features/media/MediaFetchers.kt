package com.supernova.launcher.features.media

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
    private const val PROBE_ATTEMPTS = 2
    private const val PROBE_RETRY_DELAY_MS = 600L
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

    fun searchVideo(query: String): MediaCard? {
        internetArchiveVideo(query)?.let { return it }
        peertubeVideo(query)?.let { return it }
        wikimediaVideo(query)?.let { return it }
        return null
    }

    private fun internetArchiveVideo(query: String): MediaCard? {
        val identifier = archiveSearch(query, "movies") ?: return null
        val file = firstPlayable(archiveCandidates(identifier, audio = false), video = true)
            ?: return null
        return MediaCard(
            mediaType = MediaCard.TYPE_VIDEO,
            title = file.first.substringBeforeLast('.', file.first),
            subtitle = "Internet Archive",
            artworkUrl = archiveArtwork(identifier),
            streamOrDownloadUrl = file.second,
            fileExtension = "mp4",
            payloadJson = JSONObject().put("source", "archive.org")
        )
    }

    // SepiaSearch aggregates many instances; its search results carry no
    // files. The direct file lives on the video's own instance (the host in
    // the result's url), at /api/v1/videos/<uuid> — asking SepiaSearch for
    // the detail was the dead end that left PeerTube unplayable.
    private fun peertubeVideo(query: String): MediaCard? {
        val text = httpGet(
            "https://sepiasearch.org/api/v1/search/videos?search=" + enc(query) + "&count=5",
            browser = true
        ) ?: return null
        val data = json(text)?.optJSONArray("data") ?: return null
        for (i in 0 until data.length()) {
            val video = data.optJSONObject(i) ?: continue
            val pageUrl = video.optString("url")
            val host = pageUrl.substringAfter("://", "").substringBefore('/')
            val uuid = video.optString("uuid")
                .ifBlank { pageUrl.substringAfterLast('/') }
            if (host.isBlank() || uuid.isBlank()) continue
            val detail = json(
                httpGet("https://$host/api/v1/videos/$uuid", browser = true)
            ) ?: continue
            val playback = peertubeFiles(detail)
                .firstOrNull { probePlayable(it, video = true) }
                ?: peertubeFiles(detail).firstOrNull() ?: continue
            return MediaCard(
                mediaType = MediaCard.TYPE_VIDEO,
                title = detail.optString("name").ifBlank { video.optString("name", query) },
                subtitle = "PeerTube",
                artworkUrl = video.optString("previewUrl")
                    .ifBlank { video.optString("thumbnailUrl") },
                streamOrDownloadUrl = playback,
                fileExtension = "mp4",
                payloadJson = JSONObject().put("source", "PeerTube")
            )
        }
        return null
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
    // true MP4 original whenever the file itself is one).
    private fun wikimediaVideo(query: String): MediaCard? {
        val text = httpGet(
            "https://commons.wikimedia.org/w/api.php?action=query&generator=search" +
                "&gsrsearch=" + enc(query) + "&gsrnamespace=6&gsrlimit=6" +
                "&prop=videoinfo&viprop=url|mime|derivatives&format=json"
        ) ?: return null
        val pages = json(text)?.optJSONObject("query")?.optJSONObject("pages") ?: return null
        val keys = pages.keys()
        while (keys.hasNext()) {
            val page = pages.optJSONObject(keys.next()) ?: continue
            val info = page.optJSONArray("videoinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            val original = info.optString("url")
            if (original.isBlank()) continue
            if (mime == "video/mp4") {
                if (probePlayable(original.substringBefore('?'), video = true)) {
                    return commonsVideoCard(page, original, "mp4")
                }
                continue
            }
            if (mime != "video/webm" && mime != "video/ogv" && mime.isNotBlank()) continue
            val derivative = commonsDerivative(info) ?: original
            if (!probePlayable(derivative.substringBefore('?'), video = true)) continue
            val ext = extensionOf(derivative).ifBlank { "webm" }
            return commonsVideoCard(page, derivative, ext)
        }
        return null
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

    private fun commonsVideoCard(page: JSONObject, url: String, ext: String): MediaCard =
        MediaCard(
            mediaType = MediaCard.TYPE_VIDEO,
            title = page.optString("title").removePrefix("File:").substringBeforeLast('.'),
            subtitle = "Wikimedia Commons",
            artworkUrl = "",
            streamOrDownloadUrl = url.substringBefore('?'),
            fileExtension = ext,
            payloadJson = JSONObject().put("source", "Wikimedia Commons")
        )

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

    // F-Droid: its package search is a page, its package data is JSON. The
    // API answers with the package's suggested version (no per-apk list, no
    // display name), and the apk itself lives at
    // repo/<package>_<suggestedVersionCode>.apk — reading an "apks" array
    // that is not there is what made every F-Droid install fail.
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
            .toList()
        for (pkg in packageNames.take(4)) {
            val info = json(httpGet("https://f-droid.org/api/v1/packages/$pkg")) ?: continue
            val suggested = info.optInt("suggestedVersionCode", 0)
            if (suggested <= 0) continue
            var versionName = ""
            val packages = info.optJSONArray("packages")
            for (i in 0 until (packages?.length() ?: 0)) {
                val entry = packages?.optJSONObject(i) ?: continue
                if (entry.optInt("versionCode") == suggested) {
                    versionName = entry.optString("versionName")
                    break
                }
            }
            return ApkHit(
                title = fdroidTitle(pkg),
                packageName = pkg,
                versionName = versionName,
                downloadUrl = "https://f-droid.org/repo/${pkg}_$suggested.apk",
                iconUrl = "https://f-droid.org/data/icons/$pkg.128.png",
                source = "F-Droid"
            )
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
