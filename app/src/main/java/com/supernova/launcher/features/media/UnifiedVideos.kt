package com.supernova.launcher.features.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

// One video any open-content provider offered: a direct playable or
// downloadable URL with whatever the provider knows about it (a
// thumbnail, a duration, a popularity count). The chat's video card and
// the downloader consume the same shape no matter which service the
// link came from.
data class VideoCandidate(
    val title: String,
    val source: String,
    val artworkUrl: String,
    val url: String,
    val ext: String,
    val durationSec: Int? = null,
    val popularity: Double = 0.0
)

// How long the user is asking for: a full movie (an hour or more, so
// trailers and clips fall away), a short (under twenty minutes), or any
// video at all. Read off the ask's own words.
enum class VideoDurationType {
    ANY, MOVIE, SHORT;

    companion object {
        fun fromText(t: String): VideoDurationType = when {
            listOf(
                "full movie", "feature film", "whole movie", "movie length",
                "movie-length", "at least an hour", "long movie", "full film"
            ).any { it in t } -> MOVIE
            listOf("short", "trailer", "teaser", "clip", "brief").any { it in t } -> SHORT
            else -> ANY
        }
    }
}

// The single door to every open-content video provider: all of them are
// asked at once, in parallel, each behind its own short timeout, so a
// slow or failing service never holds up the fast ones — and the LLM
// (and the chat) only ever deal with this one search. Ranking is pure
// and shared: relevance to the ask first (query words found in the
// title outweigh everything else combined), then duration, a direct
// file plus a thumbnail, and popularity — with near-identical titles
// from different providers collapsed to one.
object UnifiedVideos {

    private const val SEARCH_DEADLINE_MS = 6000L
    private const val MAX_RESULTS = 8
    private const val ARTWORK_BONUS = 20.0
    private const val DIRECT_BONUS = 20.0
    private const val DURATION_BONUS = 15.0
    private const val POPULARITY_CAP = 30.0
    // Per query word found in the title. Deliberately heavier than
    // everything else combined: a popular video about something else
    // must never outrank the one the user actually asked for.
    private const val RELEVANCE_PER_TOKEN = 75.0
    private const val RELEVANCE_CAP = 225.0
    private const val MOVIE_MIN_SEC = 3600
    private const val SHORT_MAX_SEC = 1200

    // Words that say nothing about which video: the ask's verbs and
    // filler, dropped before relevance is counted.
    private val QUERY_STOPWORDS = setOf(
        "video", "videos", "movie", "movies", "film", "films", "clip", "clips",
        "trailer", "trailers", "watch", "please", "show", "play", "some", "find",
        "look", "looking", "search", "give", "need", "want", "about", "with",
        "from", "this", "that", "the", "and", "for", "you", "full", "online",
        "free", "link", "links", "get", "got", "can"
    )

    @Suppress("MagicNumber")
    fun searchOpenVideos(query: String, duration: VideoDurationType): List<VideoCandidate> {
        val providers: List<() -> List<VideoCandidate>> = listOf(
            { MediaFetchers.archiveVideoCandidates(query) },
            { MediaFetchers.peertubeVideoCandidates(query) },
            { MediaFetchers.wikimediaVideoCandidates(query) },
            { MediaFetchers.nasaVideoCandidates(query) },
            { MediaFetchers.locVideoCandidates(query) },
            { MediaFetchers.odyseeVideoCandidates(query) },
            { MediaFetchers.europeanaVideoCandidates(query) },
            { MediaFetchers.vimeoVideoCandidates(query) }
        )
        // Parallel, but abandoned at the deadline: a provider stuck in
        // a blocking socket read cannot be cancelled out of it, so
        // awaiting every provider would let the slowest service set
        // the answer's latency. Whoever finished by then is ranked;
        // the rest are simply not there this time.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val jobs = providers.map { provider ->
            scope.async { runCatching { provider() }.getOrDefault(emptyList()) }
        }
        val deadline = System.nanoTime() + SEARCH_DEADLINE_MS * 1_000_000L
        runBlocking {
            while (System.nanoTime() < deadline && jobs.any { !it.isCompleted }) {
                delay(25)
            }
        }
        val all = mutableListOf<VideoCandidate>()
        jobs.forEach { job ->
            if (job.isCompleted) {
                all += runBlocking { runCatching { job.await() } }.getOrDefault(emptyList())
            } else {
                job.cancel()
            }
        }
        return rank(all, duration, query)
    }

    // Duration-filtered, de-duplicated, best first. A candidate whose
    // duration nobody reported stays in (kept, but unbonused): the
    // probed bytes still count more than a missing number.
    @Suppress("MagicNumber")
    fun rank(
        candidates: List<VideoCandidate>,
        duration: VideoDurationType,
        query: String = ""
    ): List<VideoCandidate> {
        val tokens = queryTokens(query)
        val filtered = candidates.filter { keepsDuration(it, duration) }
        val deduped = filtered.groupBy { normalizeTitle(it.title) }
            .values.mapNotNull { group -> group.maxByOrNull { scoreOf(it, duration, tokens) } }
        return deduped.sortedByDescending { scoreOf(it, duration, tokens) }.take(MAX_RESULTS)
    }

    private const val MIN_TOKEN_LEN = 3

    // The query's meaningful words: lowercased, at least three letters,
    // filler dropped. What relevance is counted against.
    internal fun queryTokens(query: String): Set<String> =
        query.lowercase().split(Regex("[^\\p{L}0-9]+"))
            .filter { it.length >= MIN_TOKEN_LEN && it !in QUERY_STOPWORDS }
            .toSet()

    private fun keepsDuration(candidate: VideoCandidate, duration: VideoDurationType): Boolean {
        val seconds = candidate.durationSec ?: return true
        return when (duration) {
            VideoDurationType.MOVIE -> seconds >= MOVIE_MIN_SEC
            VideoDurationType.SHORT -> seconds < SHORT_MAX_SEC
            VideoDurationType.ANY -> true
        }
    }

    @Suppress("MagicNumber")
    internal fun scoreOf(
        candidate: VideoCandidate,
        duration: VideoDurationType,
        tokens: Set<String> = emptySet()
    ): Double {
        var score = 0.0
        if (tokens.isNotEmpty()) {
            val titleWords = normalizeTitle(candidate.title).split(' ').toSet()
            val matched = tokens.count { it in titleWords }
            score += (matched * RELEVANCE_PER_TOKEN).coerceAtMost(RELEVANCE_CAP)
        }
        if (candidate.artworkUrl.isNotBlank()) score += ARTWORK_BONUS
        val url = candidate.url.substringBefore('?').lowercase()
        if (url.endsWith(".mp4") || url.endsWith(".webm") || url.endsWith(".m3u8")) {
            score += DIRECT_BONUS
        }
        if (candidate.popularity > 0) {
            score += kotlin.math.ln(1.0 + candidate.popularity).coerceAtMost(POPULARITY_CAP)
        }
        val seconds = candidate.durationSec
        if (seconds != null && duration != VideoDurationType.ANY) {
            val matches = when (duration) {
                VideoDurationType.MOVIE -> seconds >= MOVIE_MIN_SEC
                VideoDurationType.SHORT -> seconds < SHORT_MAX_SEC
                VideoDurationType.ANY -> true
            }
            if (matches) score += DURATION_BONUS
        }
        return score
    }

    // Titles compared loosely enough that the same video served by two
    // providers (differing only in case, punctuation or spacing) is one.
    internal fun normalizeTitle(title: String): String =
        title.lowercase()
            .replace(Regex("[^\\p{L}0-9]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
}
