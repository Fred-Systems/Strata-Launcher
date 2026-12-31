package com.supernova.launcher.features

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// Provider definitions and the wire calls. Everything OpenAI-shaped speaks
// /chat/completions and /models; Anthropic and Gemini have their own shapes;
// Pollinations is the free, no-sign-up default and needs no key at all.
enum class AiProvider(
    val label: String,
    val baseUrl: String,
    val needsKey: Boolean,
    val style: Style,
    val keyHint: String = ""
) {
    POLLINATIONS("Pollinations (free, no sign-up)", "https://text.pollinations.ai", false, Style.POLLINATIONS),
    OPENAI("OpenAI", "https://api.openai.com/v1", true, Style.OPENAI, "sk-..."),
    ANTHROPIC("Claude (Anthropic)", "https://api.anthropic.com/v1", true, Style.ANTHROPIC, "sk-ant-..."),
    GEMINI("Gemini (Google)", "https://generativelanguage.googleapis.com/v1beta", true, Style.GEMINI, "AIza..."),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", true, Style.OPENAI, "sk-or-..."),
    PERPLEXITY("Perplexity (Sonar, online)", "https://api.perplexity.ai", true, Style.OPENAI, "pplx-..."),
    NVIDIA("NVIDIA NIM", "https://integrate.api.nvidia.com/v1", true, Style.OPENAI, "nvapi-..."),
    GROQ("Groq", "https://api.groq.com/openai/v1", true, Style.OPENAI, "gsk_..."),
    DEEPSEEK("DeepSeek", "https://api.deepseek.com/v1", true, Style.OPENAI),
    MISTRAL("Mistral", "https://api.mistral.ai/v1", true, Style.OPENAI),
    TOGETHER("Together", "https://api.together.xyz/v1", true, Style.OPENAI),
    CUSTOM("Custom (OpenAI-compatible)", "", true, Style.OPENAI, "https://your-host/v1");

    enum class Style { OPENAI, ANTHROPIC, GEMINI, POLLINATIONS }

    fun base(context: Context): String =
        if (this == CUSTOM) FeatureStore.customBaseUrl(context).trimEnd('/') else baseUrl

    companion object {
        fun of(id: String): AiProvider = entries.firstOrNull { it.name == id } ?: POLLINATIONS
        val freeDefaultModel = "openai"
    }
}

// Which pricing tier a Gemini model lives on. Google's models API
// returns no pricing, so this table is curated by hand — refresh it
// against Google's pricing page (ai.google.dev/pricing) on every
// release. A model on neither list is UNKNOWN and is never guessed at:
// free keys are refused (429) on paid-only models, so the picker sorts
// free first and warns before one is picked.
enum class ModelTier { FREE, PAID, UNKNOWN }

private val GEMINI_FREE_MODELS = setOf(
    "gemini-3.5-flash-lite", "gemini-3.6-flash",
    "gemini-4-hydrogen", "gemini-2.5-flash-lite"
)
private val GEMINI_PAID_MODELS = setOf(
    "gemini-4-carbon", "gemini-4-neon"
)

data class AiMessage(
    val role: String,
    val text: String,
    // An attached image (base64), only ever on the latest user message.
    val imageMime: String = "",
    val imageBase64: String = "",
    // Further attached images (PDF pages after the first), mime to base64.
    val extraImages: List<Pair<String, String>> = emptyList()
)

// Something the user attached to a chat message: an image the model can see,
// a text file whose contents ride along, or a file only named.
data class AiAttachment(
    val name: String,
    val mime: String,
    val imageBase64: String = "",
    val textContent: String = "",
    val sizeBytes: Long = 0L,
    // Further page images (PDF pages after the first), mime to base64.
    val extraImages: List<Pair<String, String>> = emptyList(),
    // The picked file's own URI (content://...), shown on the
    // attachment chip above the message box.
    val uri: String = "",
    // Media (video/audio/image) staged into the app's cache at pick
    // time, so the on-device converter can read it without depending on
    // the pick grant surviving. Blank for the model's own kinds.
    val localPath: String = ""
)

@Suppress("LargeClass")
object AiClient {

    // Providers with a native live web search: Gemini's googleSearch tool,
    // Claude's web_search server tool, OpenAI's web_search (Responses
    // API), OpenRouter's web plugin, and Perplexity's always-online Sonar
    // models. Everything else answers clean (no search parameters at
    // all) and keeps Strata's own RSS live lookup for current questions.
    fun supportsNativeSearch(provider: AiProvider): Boolean = when (provider) {
        AiProvider.GEMINI, AiProvider.ANTHROPIC, AiProvider.OPENAI,
        AiProvider.OPENROUTER, AiProvider.PERPLEXITY -> true
        else -> false
    }

    // The curated tier of a Gemini model id (see ModelTier above).
    fun geminiTier(model: String): ModelTier = when (model) {
        in GEMINI_FREE_MODELS -> ModelTier.FREE
        in GEMINI_PAID_MODELS -> ModelTier.PAID
        else -> ModelTier.UNKNOWN
    }

    fun geminiTierLabel(model: String): String = when (geminiTier(model)) {
        ModelTier.FREE -> "Free tier"
        ModelTier.PAID -> "Paid only"
        ModelTier.UNKNOWN -> "Unknown tier"
    }

    // Picker order for Gemini: free first, unknown middle, paid last
    // (stable within a tier, so the API's own order survives inside it).
    fun geminiTierRank(model: String): Int = when (geminiTier(model)) {
        ModelTier.FREE -> 0
        ModelTier.UNKNOWN -> 1
        ModelTier.PAID -> 2
    }

    // The model the UI should treat as current when none was picked yet.
    fun defaultModel(provider: AiProvider, saved: String): String = saved.ifBlank {
        when (provider) {
            AiProvider.POLLINATIONS -> "openai"
            AiProvider.ANTHROPIC -> "claude-sonnet-4-5"
            AiProvider.GEMINI -> "gemini-3.5-flash-lite"
            AiProvider.OPENROUTER -> "openrouter/auto"
            AiProvider.PERPLEXITY -> "sonar"
            AiProvider.NVIDIA -> "meta/llama-3.3-70b-instruct"
            AiProvider.GROQ -> "llama-3.3-70b-versatile"
            AiProvider.DEEPSEEK -> "deepseek-chat"
            AiProvider.MISTRAL -> "mistral-large-latest"
            AiProvider.TOGETHER -> "meta-llama/Llama-3.3-70B-Instruct-Turbo"
            else -> if (provider.needsKey) "gpt-4o-mini" else "openai"
        }
    }

    suspend fun fetchModels(context: Context, provider: AiProvider, apiKey: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                when (provider.style) {
                    AiProvider.Style.POLLINATIONS -> {
                        val body = httpGet("https://text.pollinations.ai/models")
                        val arr = JSONArray(body)
                        (0 until arr.length()).mapNotNull { i ->
                            val o = arr.optJSONObject(i) ?: return@mapNotNull null
                            o.optString("name").ifBlank { null }
                        }.ifEmpty { listOf("openai", "openai-large", "mistral") }
                    }
                    AiProvider.Style.ANTHROPIC -> {
                        val body = httpGet("${provider.base(context)}/models", headers = anthropicHeaders(apiKey))
                        val arr = JSONObject(body).optJSONArray("data") ?: JSONArray()
                        (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("id")?.ifBlank { null } }
                    }
                    AiProvider.Style.GEMINI -> {
                        val body = httpGet("${provider.base(context)}/models?pageSize=200&key=${URLEncoder.encode(apiKey, "UTF-8")}")
                        val arr = JSONObject(body).optJSONArray("models") ?: JSONArray()
                        (0 until arr.length()).mapNotNull { i ->
                            arr.optJSONObject(i)?.optString("name")?.removePrefix("models/")?.ifBlank { null }
                        }.filter { it.startsWith("gemini") }
                    }
                    else -> {
                        val body = httpGet("${provider.base(context)}/models", headers = bearer(apiKey))
                        val arr = JSONObject(body).optJSONArray("data") ?: JSONArray()
                        (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("id")?.ifBlank { null } }
                            .sorted()
                    }
                }
            }
        }

    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    suspend fun chat(
        context: Context,
        provider: AiProvider,
        apiKey: String,
        model: String,
        system: String,
        messages: List<AiMessage>,
        // Resume a quota/network interruption on its own: the free provider
        // gets a longer cool-down, the keyed ones a short one, up to a couple
        // of tries. The wait is cancellable, so leaving the screen stops it.
        autoResume: Boolean = false,
        // False for Strata's own internal calls (memory learning, chat
        // titles, agent planning, feed posts): they never ground, so a
        // free-tier Gemini key is never burned on a search it cannot use.
        allowLiveSearch: Boolean = true
    ): Result<String> {
        suspend fun once(useSearch: Boolean): Result<String> = withContext(Dispatchers.IO) {
            runCatching {
                val cleanModel = defaultModel(provider, model)
                when (provider.style) {
                    AiProvider.Style.POLLINATIONS -> pollinationsChat(cleanModel, system, messages)
                    AiProvider.Style.ANTHROPIC -> anthropicChat(
                        provider, apiKey, cleanModel, system, messages, useSearch
                    )
                    AiProvider.Style.GEMINI -> geminiChat(provider, apiKey, cleanModel, system, messages, useSearch)
                    else -> {
                        val base = provider.base(context)
                        if (base.isBlank()) throw IllegalStateException("Add your server address in provider settings")
                        openAiChat(
                            base.trimEnd('/'), apiKey, cleanModel, system, messages,
                            thinking = FeatureStore.thinkingLevel(context, provider.name),
                            provider = provider, liveSearch = useSearch
                        )
                    }
                }
            }
        }
        var useSearch = allowLiveSearch && liveSearchActive(context, provider)
        var result = once(useSearch)
        // Gemini grounding on a free-tier key answers HTTP 429 (the
        // grounding limit there is 0): remember that for Gemini, say so
        // once, and retry without grounding — autoResume below then
        // only ever retries the ungrounded request, never the
        // identical grounded one that just failed.
        val geminiRefused = provider == AiProvider.GEMINI &&
            isHttp429(result.exceptionOrNull())
        if (result.isFailure && useSearch && geminiRefused) {
            noteGeminiGroundingRefused(context)
            useSearch = false
            result = once(false)
        } else if (result.isFailure && useSearch && isSearchRejection(result.exceptionOrNull())) {
            // A model or key tier that refuses the search parameters
            // answers HTTP 400: retry once without them, seamlessly —
            // the user never sees the rejection, and providers without
            // native search (the RSS lookup's territory) are exactly
            // what this falls back to.
            useSearch = false
            result = once(false)
        }
        var resumes = 0
        while (result.isFailure && autoResume && resumes < MAX_AUTO_RESUMES) {
            delay(if (provider == AiProvider.POLLINATIONS) RESUME_FREE_MS else RESUME_WAIT_MS)
            result = once(useSearch)
            resumes++
        }
        return result
    }

    private const val MAX_AUTO_RESUMES = 2
    private const val RESUME_FREE_MS = 45_000L
    private const val RESUME_WAIT_MS = 10_000L
    private const val MAX_SOURCES = 5
    private const val ANTHROPIC_SEARCH_MAX_USES = 5

    // A provider refusing the native-search parameters: its HTTP 400
    // (unsupported tool / grounding parameter on this model or tier).
    private fun isSearchRejection(error: Throwable?): Boolean =
        error?.message?.contains("HTTP 400") == true

    private fun isHttp429(error: Throwable?): Boolean =
        error?.message?.contains("HTTP 429") == true

    // Whether grounding should ride on this call at all: the provider's
    // own switch (Gemini's starts off — free keys cannot ground), and
    // for Gemini not already known-refused.
    private fun liveSearchActive(context: Context, provider: AiProvider): Boolean =
        supportsNativeSearch(provider) &&
            FeatureStore.liveWebSearchEnabled(context, provider.name) &&
            !(provider == AiProvider.GEMINI && FeatureStore.geminiGroundingUnavailable(context))

    // Gemini grounding answered 429: persist that for Gemini (later
    // calls skip grounding instead of failing first every time) and
    // tell the user once, plainly, what happened and how to undo it.
    private fun noteGeminiGroundingRefused(context: Context) {
        val firstTime = !FeatureStore.geminiGroundingUnavailable(context)
        FeatureStore.setGeminiGroundingUnavailable(context, true)
        if (!firstTime) return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(
                context,
                "Gemini web grounding needs billing on the API project, so Strata " +
                    "turned it off for Gemini — news uses the RSS lookup. Paid key? " +
                    "Turn live search back on in AI settings to re-test.",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    // An engine error as one diagnosable line: its message, plus the
    // quota fields Google buries in the body (quotaId / limit / reset)
    // that tell a free-tier refusal from a transient one. The body used
    // to be truncated blind at 300 characters, quotaId and all.
    @Suppress("MagicNumber")
    private fun summarizeHttpError(code: Int, body: String): String {
        val error = runCatching { JSONObject(body) }.getOrNull()?.optJSONObject("error")
        val message = error?.optString("message").orEmpty().ifBlank { body.take(300) }
        var quota = ""
        val details = error?.optJSONArray("details") ?: JSONArray()
        for (i in 0 until details.length()) {
            val violations = details.optJSONObject(i)?.optJSONArray("violations") ?: continue
            for (j in 0 until violations.length()) {
                val violation = violations.optJSONObject(j) ?: continue
                val bits = listOf(
                    violation.optString("quotaId").takeIf { it.isNotBlank() },
                    violation.optString("quotaLimit").takeIf { it.isNotBlank() }
                        ?.let { "limit $it" },
                    violation.optString("quotaLimitResetTime").ifBlank {
                        violation.optString("quotaResetTime")
                    }.takeIf { it.isNotBlank() }?.let { "resets $it" },
                    violation.optJSONObject("quotaDimensions")?.optString("model")
                        ?.takeIf { it.isNotBlank() }
                ).filterNotNull()
                if (bits.isNotEmpty()) quota = bits.joinToString(", ")
            }
        }
        return if (quota.isBlank()) "HTTP $code: $message" else "HTTP $code: $message [$quota]"
    }

    // The sources a grounded answer came from, appended under it as
    // plain links (title — url), so the chat shows where live facts
    // came from without any new card kind.
    private fun withSources(text: String, sources: List<Pair<String, String>>): String {
        val seen = LinkedHashMap<String, String>()
        sources.forEach { (title, url) ->
            if (url.startsWith("http")) seen.putIfAbsent(url, title)
        }
        if (seen.isEmpty()) return text
        val lines = seen.entries.take(MAX_SOURCES).joinToString("\n") { (url, title) ->
            if (title.isBlank()) "- $url" else "- ${title.trim()} — $url"
        }
        return "$text\n\nSources:\n$lines"
    }

    // Streaming twin of chat(): the reply is handed over piece by piece via
    // onPartial (the accumulated text each time) so code can be watched as
    // it is written. OpenAI-shaped providers stream SSE deltas, Anthropic
    // streams its text deltas, Pollinations tries its OpenAI endpoint, and
    // Gemini (and anything that answers JSON instead of a stream) falls
    // back to the whole reply at once. A stream that yields nothing throws,
    // and the caller falls back to the resumable plain call.
    @Suppress("LongParameterList")
    suspend fun chatStream(
        context: Context,
        provider: AiProvider,
        apiKey: String,
        model: String,
        system: String,
        messages: List<AiMessage>,
        onPartial: (String) -> Unit,
        // Internal calls (see chat()): never grounded when false.
        allowLiveSearch: Boolean = true
    ): Result<String> = withContext(Dispatchers.IO) {
        val streamed = runCatching {
            val cleanModel = defaultModel(provider, model)
            val useSearch = allowLiveSearch && liveSearchActive(context, provider)
            when (provider.style) {
                AiProvider.Style.POLLINATIONS -> pollinationsStream(cleanModel, system, messages, onPartial)
                AiProvider.Style.ANTHROPIC -> anthropicStream(
                    provider, apiKey, cleanModel, system, messages, useSearch, onPartial
                )
                AiProvider.Style.GEMINI -> geminiChat(provider, apiKey, cleanModel, system, messages, useSearch)
                    .also { onPartial(it) }
                else -> {
                    val base = provider.base(context)
                    if (base.isBlank()) throw IllegalStateException("Add your server address in provider settings")
                    openAiStream(
                        base.trimEnd('/'), apiKey, cleanModel, system, messages,
                        thinking = FeatureStore.thinkingLevel(context, provider.name),
                        provider = provider, liveSearch = useSearch,
                        onPartial = onPartial
                    )
                }
            }
        }
        // A grounded Gemini stream refused 429: remember it here too, so
        // the caller's plain-call fallback goes straight ungrounded.
        val geminiRefused = provider == AiProvider.GEMINI &&
            isHttp429(streamed.exceptionOrNull())
        if (streamed.isFailure && allowLiveSearch && geminiRefused) {
            noteGeminiGroundingRefused(context)
        }
        streamed
    }

    private fun pollinationsChat(model: String, system: String, messages: List<AiMessage>): String {
        val all = mutableListOf<AiMessage>()
        if (system.isNotBlank()) all += AiMessage("system", system)
        all += messages
        val payload = JSONObject()
            .put("model", model)
            .put("private", true)
            .put("messages", JSONArray(all.map { JSONObject().put("role", it.role).put("content", it.text) }))
        val body = httpPost("https://text.pollinations.ai/", payload.toString(), emptyMap())
        // The endpoint answers plain text; guard against a JSON wrapper.
        return if (body.trimStart().startsWith("{")) {
            runCatching {
                val o = JSONObject(body)
                o.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content")?.ifBlank { null }
                    ?: o.optString("response").ifBlank { body }
            }.getOrDefault(body)
        } else body
    }

    @Suppress("LongParameterList")
    private fun openAiPayload(
        model: String, system: String, messages: List<AiMessage>, thinking: String, stream: Boolean,
        provider: AiProvider? = null, liveSearch: Boolean = false
    ): JSONObject {
        val all = mutableListOf<AiMessage>()
        if (system.isNotBlank()) all += AiMessage("system", system)
        all += messages
        val payload = JSONObject()
            .put("model", model)
            .put("messages", JSONArray(all.map { msg ->
                val content: Any = if (msg.imageBase64.isNotBlank()) {
                    val arr = JSONArray()
                        .put(JSONObject().put("type", "text").put("text", msg.text))
                        .put(JSONObject().put("type", "image_url").put("image_url",
                            JSONObject().put("url", "data:${msg.imageMime};base64,${msg.imageBase64}")))
                    msg.extraImages.forEach { (mime, data) ->
                        arr.put(JSONObject().put("type", "image_url").put("image_url",
                            JSONObject().put("url", "data:$mime;base64,$data")))
                    }
                    arr
                } else msg.text
                JSONObject().put("role", msg.role).put("content", content)
            }))
        // Providers that take a reasoning effort get the level the user set;
        // the ones that don't ignore it.
        if (thinking.isNotBlank()) payload.put("reasoning_effort", thinking.lowercase())
        // OpenRouter's web plugin grounds any model in live results; the
        // sources it used come back as url_citation annotations.
        if (liveSearch && provider == AiProvider.OPENROUTER) {
            payload.put("plugins", JSONArray().put(JSONObject().put("id", "web")))
        }
        if (stream) payload.put("stream", true)
        return payload
    }

    @Suppress("LongParameterList")
    private fun openAiChat(
        base: String, key: String, model: String, system: String, messages: List<AiMessage>,
        thinking: String = "", provider: AiProvider? = null, liveSearch: Boolean = false
    ): String {
        // OpenAI's own web search lives on the Responses API — the chat
        // completions endpoint has no such tool. If that call is refused
        // (a model without search, a tier without it), the plain call
        // answers instead; the user never sees the rejection.
        if (liveSearch && provider == AiProvider.OPENAI) {
            runCatching { return openAiResponsesChat(base, key, model, system, messages) }
        }
        val payload = openAiPayload(model, system, messages, thinking, stream = false, provider, liveSearch)
        val body = httpPost("$base/chat/completions", payload.toString(), bearer(key))
        val root = JSONObject(body)
        val choices = root.optJSONArray("choices") ?: throw IllegalStateException("No reply from provider")
        val text = choices.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
            .ifBlank { choices.optJSONObject(0)?.optJSONObject("delta")?.optString("content").orEmpty() }
            .ifBlank { throw IllegalStateException("Empty reply from provider") }
        return withSources(text, openAiSources(root, provider))
    }

    // The sources an OpenAI-shaped answer was grounded in: Perplexity's
    // top-level citations, and the url_citation annotations OpenRouter's
    // web plugin (and search-preview models) attach to the message.
    private fun openAiSources(root: JSONObject, provider: AiProvider?): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        if (provider == AiProvider.PERPLEXITY) {
            val citations = root.optJSONArray("citations") ?: JSONArray()
            for (i in 0 until citations.length()) {
                val url = citations.optString(i)
                if (url.isNotBlank()) out += "" to url
            }
        }
        val annotations = root.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optJSONArray("annotations") ?: JSONArray()
        for (i in 0 until annotations.length()) {
            val citation = annotations.optJSONObject(i)?.optJSONObject("url_citation") ?: continue
            out += citation.optString("title") to citation.optString("url")
        }
        return out
    }

    // OpenAI's Responses API with its web_search tool: the answer text
    // plus the sources the search used (the web_search_call's source
    // list and the message's url_citations).
    @Suppress("CyclomaticComplexMethod")
    private fun openAiResponsesChat(
        base: String, key: String, model: String, system: String, messages: List<AiMessage>
    ): String {
        val input = JSONArray(messages.map { msg ->
            val content = JSONArray()
                .put(JSONObject().put("type", "input_text").put("text", msg.text))
            if (msg.imageBase64.isNotBlank()) {
                content.put(JSONObject().put("type", "input_image")
                    .put("image_url", "data:${msg.imageMime};base64,${msg.imageBase64}"))
            }
            JSONObject().put("role", msg.role).put("content", content)
        })
        val payload = JSONObject()
            .put("model", model)
            .put("input", input)
            .put("tools", JSONArray().put(JSONObject().put("type", "web_search")))
        if (system.isNotBlank()) payload.put("instructions", system)
        val body = httpPost("$base/responses", payload.toString(), bearer(key))
        val root = JSONObject(body)
        val sources = mutableListOf<Pair<String, String>>()
        val collected = StringBuilder()
        val output = root.optJSONArray("output") ?: JSONArray()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            if (item.optString("type") == "web_search_call") {
                val found = item.optJSONObject("action")?.optJSONArray("sources") ?: JSONArray()
                for (j in 0 until found.length()) {
                    val source = found.optJSONObject(j) ?: continue
                    sources += source.optString("title") to source.optString("url")
                }
            }
            val contents = item.optJSONArray("content") ?: JSONArray()
            for (j in 0 until contents.length()) {
                val part = contents.optJSONObject(j) ?: continue
                collected.append(part.optString("text"))
                val annotations = part.optJSONArray("annotations") ?: JSONArray()
                for (k in 0 until annotations.length()) {
                    val citation = annotations.optJSONObject(k)?.optJSONObject("url_citation") ?: continue
                    sources += citation.optString("title") to citation.optString("url")
                }
            }
        }
        val text = root.optString("output_text").ifBlank { collected.toString() }
        return withSources(text, sources)
            .ifBlank { throw IllegalStateException("Empty reply from provider") }
    }

    // OpenAI-shaped SSE: "data: {choices:[{delta:{content}}]}" lines until
    // [DONE]. A provider that ignores stream:true answers one JSON line —
    // handled by parsing a leading "{" the same way.
    @Suppress("LongParameterList")
    private fun openAiStream(
        base: String, key: String, model: String, system: String, messages: List<AiMessage>,
        thinking: String, provider: AiProvider? = null, liveSearch: Boolean = false,
        onPartial: (String) -> Unit
    ): String {
        // OpenAI with web search answers whole (the Responses API's
        // stream is a different shape); handed over in one piece, like
        // Gemini's streaming fallback.
        if (liveSearch && provider == AiProvider.OPENAI) {
            return openAiResponsesChat(base, key, model, system, messages).also { onPartial(it) }
        }
        val payload = openAiPayload(model, system, messages, thinking, stream = true, provider, liveSearch)
        val acc = StringBuilder()
        httpPostStream("$base/chat/completions", payload.toString(), bearer(key)) { line ->
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return@httpPostStream
            runCatching {
                val json = JSONObject(data)
                val delta = json.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("delta")?.optString("content").orEmpty()
                val whole = json.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty()
                if (delta.isNotEmpty()) {
                    acc.append(delta)
                    onPartial(acc.toString())
                } else if (whole.isNotEmpty() && acc.isEmpty()) {
                    acc.append(whole)
                    onPartial(acc.toString())
                }
            }
        }
        return acc.toString().ifBlank { throw IllegalStateException("Empty reply from provider") }
    }

    // Pollinations' OpenAI endpoint streams like any OpenAI-shaped server;
    // when it does not, the plain text call answers whole.
    private fun pollinationsStream(
        model: String, system: String, messages: List<AiMessage>, onPartial: (String) -> Unit
    ): String {
        val streamed = runCatching {
            val all = mutableListOf<AiMessage>()
            if (system.isNotBlank()) all += AiMessage("system", system)
            all += messages
            val payload = JSONObject()
                .put("model", model)
                .put("private", true)
                .put("stream", true)
                .put("messages", JSONArray(all.map {
                    JSONObject().put("role", it.role).put("content", it.text)
                }))
            val acc = StringBuilder()
            httpPostStream("https://text.pollinations.ai/openai", payload.toString(), emptyMap()) { line ->
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") return@httpPostStream
                runCatching {
                    val delta = JSONObject(data).optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("delta")?.optString("content").orEmpty()
                    if (delta.isNotEmpty()) {
                        acc.append(delta)
                        onPartial(acc.toString())
                    }
                }
            }
            acc.toString()
        }.getOrNull().orEmpty()
        if (streamed.isNotBlank()) return streamed
        return pollinationsChat(model, system, messages).also { onPartial(it) }
    }

    // Anthropic SSE: content_block_delta events carry the text pieces.
    @Suppress("LongParameterList")
    private fun anthropicStream(
        p: AiProvider, key: String, model: String, system: String, messages: List<AiMessage>,
        liveSearch: Boolean, onPartial: (String) -> Unit
    ): String {
        val payload = JSONObject()
            .put("model", model)
            .put("max_tokens", 4096)
            .put("stream", true)
            .put("messages", JSONArray(messages.map { msg ->
                JSONObject()
                    .put("role", if (msg.role == "assistant") "assistant" else "user")
                    .put("content", msg.text)
            }))
        if (liveSearch) {
            payload.put("tools", JSONArray().put(
                JSONObject()
                    .put("type", "web_search_20250305")
                    .put("name", "web_search")
                    .put("max_uses", ANTHROPIC_SEARCH_MAX_USES)
            ))
        }
        if (system.isNotBlank()) payload.put("system", system)
        val acc = StringBuilder()
        httpPostStream(
            "${p.baseUrl}/messages", payload.toString(),
            anthropicHeaders(key) + mapOf("Accept" to "text/event-stream")
        ) { line ->
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return@httpPostStream
            runCatching {
                val json = JSONObject(data)
                if (json.optString("type") == "content_block_delta") {
                    val text = json.optJSONObject("delta")?.optString("text").orEmpty()
                    if (text.isNotEmpty()) {
                        acc.append(text)
                        onPartial(acc.toString())
                    }
                }
            }
        }
        return acc.toString().ifBlank { throw IllegalStateException("Empty reply from Claude") }
    }

    @Suppress("LongParameterList")
    private fun anthropicChat(
        p: AiProvider, key: String, model: String, system: String,
        messages: List<AiMessage>, liveSearch: Boolean = false
    ): String {
        val payload = JSONObject()
            .put("model", model)
            .put("max_tokens", 4096)
            .put("messages", JSONArray(messages.map { msg ->
                val content: Any = if (msg.imageBase64.isNotBlank()) {
                    val arr = JSONArray()
                        .put(JSONObject().put("type", "image").put("source",
                            JSONObject()
                                .put("type", "base64")
                                .put("media_type", msg.imageMime)
                                .put("data", msg.imageBase64)))
                    msg.extraImages.forEach { (mime, data) ->
                        arr.put(JSONObject().put("type", "image").put("source",
                            JSONObject()
                                .put("type", "base64")
                                .put("media_type", mime)
                                .put("data", data)))
                    }
                    arr.put(JSONObject().put("type", "text").put("text", msg.text))
                    arr
                } else msg.text
                JSONObject()
                    .put("role", if (msg.role == "assistant") "assistant" else "user")
                    .put("content", content)
            }))
        if (liveSearch) {
            payload.put("tools", JSONArray().put(
                JSONObject()
                    .put("type", "web_search_20250305")
                    .put("name", "web_search")
                    .put("max_uses", ANTHROPIC_SEARCH_MAX_USES)
            ))
        }
        if (system.isNotBlank()) payload.put("system", system)
        val body = httpPost("${p.baseUrl}/messages", payload.toString(), anthropicHeaders(key))
        val content = JSONObject(body).optJSONArray("content") ?: JSONArray()
        val text = (0 until content.length()).mapNotNull { i ->
            val o = content.optJSONObject(i)
            if (o?.optString("type") == "text") o.optString("text") else null
        }.joinToString("\n")
        return withSources(text, anthropicSources(content))
            .ifBlank { throw IllegalStateException("Empty reply from Claude") }
    }

    // The pages Claude's web search actually opened (the tool result's
    // hits) and the ones its text cites, as (title, url) sources.
    @Suppress("CyclomaticComplexMethod")
    private fun anthropicSources(content: JSONArray): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "web_search_tool_result" -> {
                    val hits = block.optJSONArray("content") ?: JSONArray()
                    for (j in 0 until hits.length()) {
                        val hit = hits.optJSONObject(j) ?: continue
                        out += hit.optString("title") to hit.optString("url")
                    }
                }
                "text" -> {
                    val citations = block.optJSONArray("citations") ?: JSONArray()
                    for (j in 0 until citations.length()) {
                        val citation = citations.optJSONObject(j) ?: continue
                        out += citation.optString("title") to citation.optString("url")
                    }
                }
                else -> Unit
            }
        }
        return out
    }

    @Suppress("LongParameterList")
    private fun geminiChat(
        p: AiProvider, key: String, model: String, system: String,
        messages: List<AiMessage>, liveSearch: Boolean = false
    ): String {
        val contents = JSONArray(messages.map { msg ->
            val parts = JSONArray().put(JSONObject().put("text", msg.text))
            if (msg.imageBase64.isNotBlank()) {
                parts.put(JSONObject().put("inline_data",
                    JSONObject()
                        .put("mime_type", msg.imageMime)
                        .put("data", msg.imageBase64)))
                msg.extraImages.forEach { (mime, data) ->
                    parts.put(JSONObject().put("inline_data",
                        JSONObject()
                            .put("mime_type", mime)
                            .put("data", data)))
                }
            }
            JSONObject()
                .put("role", if (msg.role == "assistant") "model" else "user")
                .put("parts", parts)
        })
        val payload = JSONObject().put("contents", contents)
        if (system.isNotBlank()) {
            payload.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        }
        // Gemini's grounded search. Strata sends no function
        // declarations of its own, so googleSearch never has to share
        // the tools array with anything here.
        if (liveSearch) {
            payload.put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
        }
        val url = "${p.baseUrl}/models/${URLEncoder.encode(model, "UTF-8")}:generateContent?key=${URLEncoder.encode(key, "UTF-8")}"
        val body = httpPost(url, payload.toString(), emptyMap())
        val candidates = JSONObject(body).optJSONArray("candidates") ?: throw IllegalStateException("No reply from Gemini")
        val first = candidates.optJSONObject(0)
        val parts = first?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val text = (0 until parts.length()).mapNotNull { i ->
            parts.optJSONObject(i)?.optString("text")?.ifBlank { null }
        }
            .joinToString("\n")
        // The pages the answer was grounded in, when it was grounded.
        val chunks = first?.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks") ?: JSONArray()
        val sources = (0 until chunks.length()).mapNotNull { i ->
            val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: return@mapNotNull null
            web.optString("title") to web.optString("uri")
        }
        return withSources(text, sources)
            .ifBlank { throw IllegalStateException("Empty reply from Gemini") }
    }

    // Free image generation: Pollinations, no key, no sign-up.
    fun imageUrl(
        prompt: String, width: Int = 1080, height: Int = 1920,
        seed: Int = (0..999999).random(), model: String = "flux"
    ): String {
        val encoded = URLEncoder.encode(prompt.trim(), "UTF-8").replace("+", "%20")
        return "https://image.pollinations.ai/prompt/$encoded" +
            "?width=$width&height=$height&seed=$seed&nologo=true&model=$model"
    }

    private fun genImageUrl(prompt: String, seed: Int): String {
        val encoded = URLEncoder.encode(prompt.trim(), "UTF-8").replace("+", "%20")
        return "https://gen.pollinations.ai/image/$encoded" +
            "?width=1080&height=1920&seed=$seed&model=flux&nologo=true"
    }

    // Generate with the chosen provider when it has a key (OpenAI-shaped
    // image endpoints), otherwise the free Pollinations chain.
    suspend fun generateImageBytes(
        context: Context, prompt: String, onStatus: (String) -> Unit = {}
    ): Result<ByteArray> {
        // Images can use a provider of their own; the chat one otherwise.
        val provider = AiProvider.of(
            FeatureStore.imageProviderId(context).ifBlank { FeatureStore.providerId(context) }
        )
        val key = FeatureStore.apiKey(context, provider.name)
        if (provider.needsKey && key.isNotBlank() && provider.style == AiProvider.Style.OPENAI) {
            val model = FeatureStore.imageModel(context, provider.name)
                .ifBlank { if (provider == AiProvider.OPENROUTER) "openai/dall-e-3" else "dall-e-3" }
            val viaProvider = runCatching {
                val base = provider.base(context)
                if (base.isBlank()) throw IllegalStateException("Add your server address first")
                val payload = JSONObject()
                    .put("model", model)
                    .put("prompt", prompt)
                    .put("n", 1)
                    .put("size", "1024x1792")
                    .put("response_format", "b64_json")
                val body = httpPost("$base/images/generations", payload.toString(), bearer(key))
                val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
                val first = data.optJSONObject(0) ?: throw IllegalStateException("No image returned")
                val b64 = first.optString("b64_json")
                if (b64.isNotBlank()) android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                else fetchBytes(first.optString("url")).getOrThrow()
            }
            if (viaProvider.isSuccess) return viaProvider
            onStatus("That provider could not generate the image — trying the free service…")
        }
        // The model the user picked for images, also on the free service.
        val freeModel = FeatureStore.imageModel(context, AiProvider.POLLINATIONS.name)
            .ifBlank { FeatureStore.imageModel(context, provider.name) }
            .ifBlank { "flux" }
        return fetchImageBytes(prompt, onStatus, model = freeModel)
    }

    suspend fun fetchBytes(url: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching { httpBytes(url) }
    }

    // The free image service answers 503 (busy) and 402 (allowance) in
    // turns, so generation walks a small chain — fresh seeds, the turbo
    // model, then the gen endpoint — with pauses between attempts.
    suspend fun fetchImageBytes(
        prompt: String,
        onStatus: (String) -> Unit = {},
        model: String = "flux"
    ): Result<ByteArray> {
        val attempts = listOf(
            "the standard model" to imageUrl(prompt, model = model),
            "a fresh seed" to imageUrl(prompt, model = model),
            "the turbo model" to imageUrl(prompt, model = "turbo"),
            "the alternate endpoint" to genImageUrl(prompt, (0..999999).random()),
            "the standard model again" to imageUrl(prompt, model = model)
        )
        var lastError: Throwable? = null
        attempts.forEachIndexed { index, (label, url) ->
            if (index > 0) {
                // The free Classic API allows one image every 45 seconds
                // per IP: a 402 means wait out the slot, not hammer it.
                val limited = httpCodeOf(lastError) == "402"
                onStatus(
                    if (limited) {
                        "The free service allows one image every 45 seconds — " +
                            "waiting, then trying $label..."
                    } else {
                        "The free image service is busy — trying $label..."
                    }
                )
                kotlinx.coroutines.delay(if (limited) 45_000L else 3_000L)
            }
            val result = fetchBytes(url)
            if (result.isSuccess) return result
            lastError = result.exceptionOrNull()
        }
        return Result.failure(
            IllegalStateException(
                "The free image service stayed busy (HTTP ${httpCodeOf(lastError)}). " +
                    "It allows one image every 45 seconds — wait a bit and generate again."
            )
        )
    }

    private fun httpCodeOf(error: Throwable?): String =
        error?.message?.substringAfter("HTTP ", "")?.substringBefore(" ", "")?.take(3).orEmpty()

    // -- HTTP plumbing --------------------------------------------------------

    private fun bearer(key: String): Map<String, String> =
        if (key.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer $key")

    private fun anthropicHeaders(key: String): Map<String, String> = mapOf(
        "x-api-key" to key,
        "anthropic-version" to "2023-06-01"
    )

    private fun open(url: String, method: String, headers: Map<String, String>): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        conn.setRequestProperty("Accept", "application/json, text/plain, */*")
        conn.setRequestProperty("User-Agent", "Strata/1.0")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
        if (conn.responseCode !in 200..299) {
            throw IllegalStateException(summarizeHttpError(conn.responseCode, text))
        }
        return text
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): String {
        val conn = open(url, "GET", headers)
        try { return readBody(conn) } finally { conn.disconnect() }
    }

    private fun httpPost(url: String, json: String, headers: Map<String, String>): String {
        val conn = open(url, "POST", headers + mapOf("Content-Type" to "application/json"))
        conn.doOutput = true
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(json) }
            return readBody(conn)
        } finally { conn.disconnect() }
    }

    // POST and hand back each response line as it arrives (SSE streams):
    // a non-200 answer throws with its body, like the plain calls.
    private fun httpPostStream(
        url: String, json: String, headers: Map<String, String>, onLine: (String) -> Unit
    ) {
        val conn = open(url, "POST", headers + mapOf("Content-Type" to "application/json"))
        conn.doOutput = true
        conn.readTimeout = 180_000
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(json) }
            if (conn.responseCode !in 200..299) {
                val text = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
                throw IllegalStateException(summarizeHttpError(conn.responseCode, text))
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).forEachLine(onLine)
        } finally {
            conn.disconnect()
        }
    }

    private fun httpBytes(url: String): ByteArray {
        val conn = open(url, "GET", emptyMap())
        try {
            conn.readTimeout = 180_000
            if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
            return conn.inputStream.use { it.readBytes() }
        } finally { conn.disconnect() }
    }
}
