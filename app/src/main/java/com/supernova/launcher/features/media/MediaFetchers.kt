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
    "NestedBlockDepth"
)
object MediaFetchers {

    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val USER_AGENT = "StrataLauncher/1.0 (media system)"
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
                val artwork = track.optString("artwork")
                return TrackHit(
                    title = track.optString("title").ifBlank { query },
                    artist = track.optJSONObject("artist")?.optString("name").orEmpty(),
                    streamUrl = "https://$host/v1/tracks/$id/stream?app_name=StrataLauncher",
                    artworkUrl = if (artwork.startsWith("http")) artwork else ""
                )
            }
        }
        return null
    }

    // Internet Archive audio: search, then the item's own mp3 files.
    fun internetArchiveAudio(query: String): TrackHit? {
        val identifier = archiveSearch(query, "audio") ?: return null
        val file = archiveFile(identifier, audio = true) ?: return null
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
    // for audio, an h.264 mp4 for video.
    private fun archiveFile(identifier: String, audio: Boolean): Pair<String, String>? {
        val text = httpGet("https://archive.org/metadata/$identifier") ?: return null
        val files = json(text)?.optJSONArray("files") ?: return null
        val wanted = if (audio) listOf("mp3", "vbr mp3", "24bit flac")
        else listOf("h.264", "mpeg4", "mp4")
        var fallback: Pair<String, String>? = null
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val name = file.optString("name")
            if (name.isBlank()) continue
            val format = file.optString("format").lowercase()
            val url = "https://archive.org/download/$identifier/${encodePath(name)}"
            val matches = wanted.any { format.contains(it) || name.endsWith(".$it") }
            if (matches) return name to url
            if (fallback == null && (name.endsWith(".mp3") || name.endsWith(".mp4"))) {
                fallback = name to url
            }
        }
        return fallback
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
        val file = archiveFile(identifier, audio = false) ?: return null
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

    private fun peertubeVideo(query: String): MediaCard? {
        val instance = "sepiasearch.org"
        val text = httpGet(
            "https://$instance/api/v1/search/videos?search=" + enc(query),
            browser = true
        ) ?: return null
        val data = json(text)?.optJSONArray("data") ?: return null
        for (i in 0 until data.length()) {
            val video = data.optJSONObject(i) ?: continue
            val uuid = video.optString("uuid").ifBlank { video.optString("shortCmd") }
            if (uuid.isBlank()) continue
            val detail = json(
                httpGet("https://$instance/api/v1/videos/$uuid", browser = true)
            ) ?: video
            val files = detail.optJSONArray("files")
            for (j in 0 until (files?.length() ?: 0)) {
                val file = files?.optJSONObject(j) ?: continue
                val playback = file.optString("playbackUrl")
                if (playback.startsWith("http")) {
                    return MediaCard(
                        mediaType = MediaCard.TYPE_VIDEO,
                        title = detail.optString("name").ifBlank { query },
                        subtitle = "PeerTube",
                        artworkUrl = detail.optString("previewPath").let {
                            if (it.startsWith("http")) it
                            else "https://$instance$it"
                        },
                        streamOrDownloadUrl = playback,
                        fileExtension = "mp4",
                        payloadJson = JSONObject().put("source", "PeerTube")
                    )
                }
            }
        }
        return null
    }

    private fun wikimediaVideo(query: String): MediaCard? {
        val text = httpGet(
            "https://commons.wikimedia.org/w/api.php?action=query&generator=search" +
                "&gsrsearch=" + enc(query) + "&gsrnamespace=6&gsrlimit=6" +
                "&prop=imageinfo&iiprop=url|mime&format=json"
        ) ?: return null
        val pages = json(text)?.optJSONObject("query")?.optJSONObject("pages") ?: return null
        val keys = pages.keys()
        while (keys.hasNext()) {
            val page = pages.optJSONObject(keys.next()) ?: continue
            val info = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            if (mime != "video/webm" && mime != "video/ogv") continue
            val url = info.optString("url")
            if (url.isBlank()) continue
            return MediaCard(
                mediaType = MediaCard.TYPE_VIDEO,
                title = page.optString("title").removePrefix("File:").substringBeforeLast('.'),
                subtitle = "Wikimedia Commons",
                artworkUrl = "",
                streamOrDownloadUrl = url,
                fileExtension = if (mime == "video/webm") "webm" else "ogv",
                payloadJson = JSONObject().put("source", "Wikimedia Commons")
            )
        }
        return null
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

    // F-Droid: its package search is a page, its package data is JSON.
    private fun fdroidApk(query: String): ApkHit? {
        val searchHtml = httpGet(
            "https://f-droid.org/packages/?q=" + enc(query), browser = true
        ) ?: return null
        val packageNames = Regex("/packages/([a-zA-Z0-9._]+)/")
            .findAll(searchHtml)
            .map { it.groupValues[1] }
            .filter { it != "packages" }
            .distinct()
            .toList()
        for (pkg in packageNames.take(3)) {
            val info = json(httpGet("https://f-droid.org/api/v1/packages/$pkg")) ?: continue
            val packages = info.optJSONArray("packages") ?: continue
            for (i in 0 until packages.length()) {
                val entry = packages.optJSONObject(i) ?: continue
                val packageName = entry.optString("packageName")
                if (packageName != pkg) continue
                val apks = entry.optJSONArray("apks") ?: continue
                for (j in 0 until apks.length()) {
                    val apk = apks.optJSONObject(j) ?: continue
                    val apkName = apk.optString("apkName")
                    if (apkName.isBlank()) continue
                    return ApkHit(
                        title = entry.optString("localized", pkg).substringBeforeLast('.'),
                        packageName = pkg,
                        versionName = apk.optString("versionName"),
                        downloadUrl = "https://f-droid.org/repo/$apkName",
                        iconUrl = "https://f-droid.org/data/icons/$pkg.128.png",
                        source = "F-Droid"
                    )
                }
            }
        }
        return null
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
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                val url = asset.optString("browser_download_url")
                if (!url.endsWith(".apk", ignoreCase = true)) continue
                return ApkHit(
                    title = repo.optString("full_name").substringAfter('/'),
                    packageName = "",
                    versionName = release.optString("tag_name"),
                    downloadUrl = url,
                    iconUrl = repo.optString("owner").let {
                        repo.optJSONObject("owner")?.optString("avatar_url").orEmpty()
                    },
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
