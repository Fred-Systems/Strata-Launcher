package com.supernova.launcher.features.media

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// One picture any open-content provider offered: a direct image URL
// with whatever the provider knows about it (a thumbnail, a license
// and credit, pixel size, the page it came from). The chat's image
// card and the feed's post picture consume the same shape.
data class ImageCandidate(
    val url: String,
    val thumbnailUrl: String,
    val title: String,
    val source: String,
    val credit: String = "",
    val license: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val pageUrl: String = ""
) {
    // The file extension for saving/sharing ("jpg" when unknown).
    val ext: String
        get() {
            val lower = url.substringBefore('?').lowercase()
            return listOf("jpg", "jpeg", "png", "webp", "gif")
                .firstOrNull { lower.endsWith(".$it") } ?: "jpg"
        }

    fun toJson(): JSONObject = JSONObject()
        .put("url", url)
        .put("thumbnailUrl", thumbnailUrl)
        .put("title", title)
        .put("source", source)
        .put("credit", credit)
        .put("license", license)
        .put("width", width)
        .put("height", height)
        .put("pageUrl", pageUrl)

    companion object {
        fun fromJson(json: JSONObject): ImageCandidate = ImageCandidate(
            url = json.optString("url"),
            thumbnailUrl = json.optString("thumbnailUrl"),
            title = json.optString("title"),
            source = json.optString("source"),
            credit = json.optString("credit"),
            license = json.optString("license"),
            width = json.optInt("width"),
            height = json.optInt("height"),
            pageUrl = json.optString("pageUrl")
        )
    }
}

// The single door to every open-content picture provider: Wikipedia,
// Wikimedia Commons, Openverse, the Library of Congress, NASA, the
// Internet Archive, and (only with the user's own key) Brave — asked
// in parallel behind one deadline, merged, ranked (exact name first,
// then resolution, sane shape, known license), de-duplicated, cached
// per query, and probe-verified so only real image bytes are shown.
// Openverse's tiny anonymous quota is why the cache exists: a repeat
// ask (or a feed retry) never re-hits the sources.
@Suppress("TooManyFunctions", "MagicNumber")
object UnifiedImages {

    private const val SEARCH_DEADLINE_MS = 8000L
    private const val MAX_RESULTS = 12
    private const val PROBE_SLACK = 6
    private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val RELEVANCE_PER_TOKEN = 75.0
    private const val RELEVANCE_CAP = 225.0
    private const val EXACT_TITLE_BONUS = 150.0
    private const val RESOLUTION_800_BONUS = 20.0
    private const val RESOLUTION_2000_BONUS = 35.0
    private const val LICENSE_BONUS = 15.0
    private const val CREDIT_BONUS = 5.0
    private const val THUMBNAIL_BONUS = 5.0
    private const val ASPECT_BONUS = 10.0
    private const val LANDSCAPE_BONUS = 20.0
    private const val PORTRAIT_PENALTY = 10.0
    private const val RES_800 = 800
    private const val RES_2000 = 2000
    private const val ASPECT_MIN = 0.4
    private const val ASPECT_MAX = 2.5

    // Per-query cache, memory first (repeat asks in one session never
    // touch the network — Openverse's anonymous quota above all), then
    // the small disk cache in cacheDir/image-search.
    private val memoryCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<ImageCandidate>>>()

    private val IMAGE_STOPWORDS = setOf(
        "picture", "pictures", "photo", "photos", "image", "images", "pic", "pics"
    )

    // Ranked candidates for [query] from every provider (unverified),
    // served from the per-query disk cache when one is fresh.
    @Suppress("ReturnCount")
    fun searchOpenImages(
        context: Context,
        query: String,
        braveKey: String = "",
        preferLandscape: Boolean = false
    ): List<ImageCandidate> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val key = cacheKey(clean, braveKey, preferLandscape)
        memoryCache[key]?.let { (stamp, list) ->
            if (list.isNotEmpty() && System.currentTimeMillis() - stamp <= CACHE_TTL_MS) {
                return list
            }
        }
        val cached = cacheRead(context, clean, braveKey, preferLandscape)
        if (cached != null) {
            memoryCache[key] = System.currentTimeMillis() to cached
            return cached
        }
        val providers: List<() -> List<ImageCandidate>> = listOf(
            { MediaFetchers.wikipediaImageCandidates(clean) },
            { MediaFetchers.commonsImageCandidates(clean) },
            { MediaFetchers.openverseImageCandidates(clean) },
            { MediaFetchers.locImageCandidates(clean) },
            { MediaFetchers.nasaImageCandidates(clean) },
            { MediaFetchers.archiveImageCandidates(clean) },
            { MediaFetchers.braveImageCandidates(clean, braveKey) }
        )
        // Parallel, abandoned at the deadline — the same shape as
        // UnifiedVideos: a stuck blocking read cannot be cancelled,
        // so whoever finished by then is ranked and the rest are not
        // there this time.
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
        val all = mutableListOf<ImageCandidate>()
        jobs.forEach { job ->
            if (job.isCompleted) {
                all += runBlocking { runCatching { job.await() } }.getOrDefault(emptyList())
            } else {
                job.cancel()
            }
        }
        val ranked = rank(all, clean, preferLandscape)
        cacheWrite(context, clean, braveKey, preferLandscape, ranked)
        return ranked
    }

    // The first [count] candidates whose bytes really are images, in
    // ranked order (falling through to the next candidate on failure,
    // and to the thumbnail when the full URL is dead but it lives).
    fun searchVerifiedImages(
        context: Context,
        query: String,
        braveKey: String = "",
        preferLandscape: Boolean = false,
        count: Int = 1
    ): List<ImageCandidate> {
        val ranked = searchOpenImages(context, query, braveKey, preferLandscape)
        val wanted = count.coerceAtLeast(1)
        val verified = mutableListOf<ImageCandidate>()
        var probed = 0
        for (candidate in ranked) {
            if (verified.size >= wanted || probed >= wanted + PROBE_SLACK) break
            probed++
            when {
                MediaFetchers.probeImage(candidate.url) -> verified += candidate
                candidate.thumbnailUrl.isNotBlank() &&
                    candidate.thumbnailUrl != candidate.url &&
                    MediaFetchers.probeImage(candidate.thumbnailUrl) ->
                    verified += candidate.copy(url = candidate.thumbnailUrl)
                else -> Unit
            }
        }
        return verified
    }

    // Best first, de-duplicated by URL and by near-identical title.
    internal fun rank(
        candidates: List<ImageCandidate>,
        query: String,
        preferLandscape: Boolean = false
    ): List<ImageCandidate> {
        val tokens = UnifiedVideos.queryTokens(query) - IMAGE_STOPWORDS
        val normalizedQuery = UnifiedVideos.normalizeTitle(query)
        val usable = candidates.filter { it.url.startsWith("http") }.distinctBy { it.url }
        val deduped = usable.groupBy { UnifiedVideos.normalizeTitle(it.title) }
            .values.mapNotNull { group ->
                group.maxByOrNull { scoreOf(it, tokens, normalizedQuery, preferLandscape) }
            }
        return deduped
            .sortedByDescending { scoreOf(it, tokens, normalizedQuery, preferLandscape) }
            .take(MAX_RESULTS)
    }

    // Relevance first (the ask's own words in the title, an exact
    // title above all), then resolution, a sane shape, a known
    // license, and the landscape preference when asked for.
    internal fun scoreOf(
        candidate: ImageCandidate,
        tokens: Set<String>,
        normalizedQuery: String,
        preferLandscape: Boolean = false
    ): Double {
        val title = UnifiedVideos.normalizeTitle(candidate.title)
        var score = 0.0
        if (normalizedQuery.isNotBlank() && title == normalizedQuery) {
            score += EXACT_TITLE_BONUS
        }
        if (tokens.isNotEmpty()) {
            val titleWords = title.split(' ').toSet()
            score += (tokens.count { it in titleWords } * RELEVANCE_PER_TOKEN)
                .coerceAtMost(RELEVANCE_CAP)
        }
        score += resolutionBonus(candidate)
        score += shapeBonus(candidate, preferLandscape)
        val license = candidate.license.trim().lowercase()
        if (license.isNotBlank() && license != "unknown") score += LICENSE_BONUS
        if (candidate.credit.isNotBlank()) score += CREDIT_BONUS
        if (candidate.thumbnailUrl.isNotBlank()) score += THUMBNAIL_BONUS
        return score
    }

    private fun resolutionBonus(candidate: ImageCandidate): Double {
        val longSide = maxOf(candidate.width, candidate.height)
        return when {
            longSide >= RES_2000 -> RESOLUTION_2000_BONUS
            longSide >= RES_800 -> RESOLUTION_800_BONUS
            else -> 0.0
        }
    }

    private fun shapeBonus(candidate: ImageCandidate, preferLandscape: Boolean): Double {
        if (candidate.width <= 0 || candidate.height <= 0) return 0.0
        val ratio = candidate.width.toDouble() / candidate.height
        var bonus = if (ratio in ASPECT_MIN..ASPECT_MAX) ASPECT_BONUS else 0.0
        if (preferLandscape && candidate.width > candidate.height) bonus += LANDSCAPE_BONUS
        if (preferLandscape && candidate.width < candidate.height) bonus -= PORTRAIT_PENALTY
        return bonus
    }

    // -- Per-query disk cache --------------------------------------------------

    private fun cacheKey(query: String, braveKey: String, preferLandscape: Boolean): String =
        query.trim().lowercase() + "|" + if (preferLandscape) "landscape" else "any" +
            "|" + if (braveKey.isBlank()) "nokey" else "key"

    private fun cacheFile(context: Context, key: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) } + ".json"
        return File(File(context.cacheDir, "image-search").apply { mkdirs() }, name)
    }

    private fun cacheRead(
        context: Context, query: String, braveKey: String, preferLandscape: Boolean
    ): List<ImageCandidate>? {
        val file = cacheFile(context, cacheKey(query, braveKey, preferLandscape))
        if (!file.exists()) return null
        val parsed = runCatching {
            val root = JSONObject(file.readText())
            val fresh = System.currentTimeMillis() - root.optLong("ts", 0L) <= CACHE_TTL_MS
            val items = if (fresh) root.optJSONArray("items") else null
            items?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { ImageCandidate.fromJson(it) }
                }
            }
        }.getOrNull()
        return parsed?.takeIf { it.isNotEmpty() }
    }

    private fun cacheWrite(
        context: Context, query: String, braveKey: String, preferLandscape: Boolean,
        candidates: List<ImageCandidate>
    ) {
        runCatching {
            val items = JSONArray()
            candidates.forEach { items.put(it.toJson()) }
            val root = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("items", items)
            cacheFile(context, cacheKey(query, braveKey, preferLandscape))
                .writeText(root.toString())
            memoryCache[cacheKey(query, braveKey, preferLandscape)] =
                System.currentTimeMillis() to candidates
        }
    }
}
