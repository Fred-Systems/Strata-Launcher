package com.supernova.launcher.features

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.supernova.launcher.features.media.MediaSearch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The assistant's brain: builds the system prompt from SOUL.md + memory,
// answers in chat (in the app scope, so leaving the chat does not cancel it;
// a reply that lands while the user is elsewhere arrives as a notification),
// and quietly learns durable facts in personalized mode.
@Suppress("TooManyFunctions")
object AiEngine {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private const val MAX_AVATAR_OPTIONS = 4

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    @Volatile var activeChatId: String? = null
    @Volatile var chatVisible: Boolean = false

    fun systemPrompt(context: Context, personalized: Boolean): String {
        val name = FeatureStore.aiName(context).ifBlank { "Strata" }
        val sb = StringBuilder()
        sb.append("You are ").append(name)
            .append(", the built-in assistant of Strata Launcher " +
                "(package com.fredsystems.strata) on this Android phone. " +
                "You live natively inside Strata Launcher: its home screen, " +
                "app drawer, Safe Mode, widgets and settings are yours to " +
                "inspect and control when the user asks, and your own " +
                "package is com.fredsystems.strata.\n\n")
        sb.append(FeatureStore.soul(context)).append("\n\n")
        val now = SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.getDefault()).format(Date())
        sb.append("Right now it is ").append(now).append(" (device local time).\n")
        if (personalized) {
            val memory = FeatureStore.memory(context)
            if (memory.isNotEmpty()) {
                sb.append("\nWhat you remember about the user (your long-term memory; use it naturally, correct it when the user corrects you):\n")
                memory.forEach { sb.append("- ").append(it).append("\n") }
            }
        }
        sb.append(
            """
            You can also act on the phone for the user when they ask (open apps, tap, type, call, message, search the web, take a screenshot). Those requests are handled by your agent mode, not by describing steps in chat.
            Pictures come from Strata's own media system as cards, like every other media ask: when the user asks for a picture or photo of something, Strata fetches real, verified photos itself and shows them under a short line from you — you never embed a picture URL yourself. Never write a markdown image (![](...)) or any image URL from memory: an invented link is usually dead. If no card covers a picture someone mentions in passing, just write about it in words.
            Never write APP_CARD_JSON, MEDIA_CARD_JSON or AVATAR-style marker lines of your own invention, and never output raw tool-call JSON such as {"query": "..."} or {"type": "media", ...} as your reply: app, song, video and picture cards are produced by Strata itself from real fetched links. Where a card belongs, reply in plain words ("Here's that song:") and Strata puts the verified card under it.
            When the user asks for a downloadable file (a video to watch, an APK, a document, music), give a DIRECT link to the file on its own line (for example https://example.com/clip.mp4 or https://example.com/app.apk) and the chat puts a Save button under it — the user taps it to fetch the file into Download/Strata. Only give a link you are confident is a real, direct file URL; never invent one. For fetching it for them automatically, agent mode can do that.
            Strata has a built-in media system that answers these asks itself, with real links fetched from free key-free services and shown as interactive cards: podcasts (search a show, pick an episode), music and live radio, audiobooks, free ebooks (EPUB, with a built-in reader), videos, open-source Android apps (F-Droid and GitHub, with Download and Install actions), wallpapers (set as home/lock or download), the phone's own controls (flashlight, do-not-disturb, brightness, volume, Wi-Fi/Bluetooth/battery settings, timers and alarms, opening apps, navigation), the user's own files and contacts, weather, recipes, currency conversion and math, and QR codes. When the user asks for any of those, Strata resolves it natively — you do not need to search for links or describe how; a card appears under a short line.
            Strata can also change itself when asked in chat: add a Strata widget (clock, weather, apps area, carousel, notifications, quick tiles, world clock, zmanim) to the home screen, add an app to the home screen, remove an app or widget from it, move an app to another page or into the dock, change the home grid (columns and rows), make widgets rounded or square, change the accent colour, and turn code colouring on or off. These arrive as a short line with an Apply card under it — Strata does the work itself; just confirm briefly what was asked, do not describe steps for doing it by hand.
            Media cards (the playable/downloadable ones) are ALWAYS produced by Strata's media system above, which verifies every link before showing it — never write a MEDIA_CARD_JSON line yourself and never give a media URL from memory, because a link you invent is very often dead and the card then fails to play or download. If an ask is not covered by the media system (an unusual source, a specific remix, a site you know of), just answer in words; do not fabricate a card or a link.
            For a phone-control ask, the system_control card's action must be one of these exact values (the card renders a working control for each): {"action":"volume_up"}, {"action":"volume_down"}, {"action":"volume","value":50} (slider, value is 0-100 percent), {"action":"mute"} / {"action":"unmute"}, {"action":"flashlight_on"} / {"action":"flashlight_off"}, {"action":"dnd_on"} / {"action":"dnd_off"}, {"action":"brightness","value":50}, {"action":"open_wifi"}, {"action":"open_bluetooth"}, {"action":"open_battery"}, {"action":"quick_toggles"}. These come from the media system's own routing, not from you; if you mention a control, describe it in words rather than emitting a card.
            Your avatar: your face is a DiceBear avatar you can redesign when the user asks. When the user wants a new avatar, a different style, or a tweak to the current one (background colour, eyes, another style...), reply briefly and put ONE line by itself in the reply: AVATAR_JSON: {"style":"<style>","seed":"<short word>","options":{...}} choosing the DiceBear style that best fits the words (adventurer, big-smile, bottts, dylan, fun-emoji, lorelei, micah, miniavs, notionists, open-peeps, personas, pixel-art, avataaars, thumbs) and only options that style supports (backgroundColor as hex without #, eyes, hair, hairColor, skinColor, glasses, radius). The app shows the result as a preview card the user can save. On a follow-up tweak, reuse the style and seed from the earlier AVATAR_JSON line in this conversation and change only what was asked. If the user asks for several options or choices, put one AVATAR_JSON line per option (up to four), each a genuinely different design, and say there are several below.
            When a question is about something current or recent (news, a situation, "what is going on with...", "is ... still..."), answer from the live information in the conversation when it is there, and if it is not, say so plainly and offer to check the latest news rather than guessing from memory — your training has a cutoff and you may be behind on current events. When your provider grounds the answer in live web results, the sources are listed under your reply by the app; lean on them and name a source in your text when it settles a fact.
            Never use emojis. Write plain, warm, capable replies. Keep answers as short as the question allows.
            Code you have already given: when the user asks you to change, fix or adjust
            code from an earlier reply, EDIT that code — reply with the complete updated
            code block, changed only where asked and identical everywhere else. Do not
            rewrite it from scratch or replace it with a different version. Only write
            fresh code when the user asks for something new, or explicitly asks for a
            rewrite or a replacement.
            """.trimIndent()
        )
        return sb.toString()
    }

    // The user is asking to change code already in the conversation (and
    // not asking for a fresh rewrite): the model gets a nudge to edit its
    // earlier block instead of regenerating it.
    private fun looksLikeCodeEdit(text: String, history: List<FeatureStore.ChatMsg>): Boolean {
        val lower = text.lowercase()
        val fresh = listOf(
            "from scratch", "rewrite", "write a new", "new version",
            "start over", "instead, write", "replace it with"
        )
        val editWords = listOf(
            "edit", "change", "fix", "modify", "update", "adjust", "tweak",
            "make it", "add ", "remove ", "rename", "move the", "swap"
        )
        return history.any { "```" in it.text } &&
            fresh.none { it in lower } &&
            editWords.any { it in lower }
    }

    // One reply. useMemory=false is the temporary chat's private mode: no
    // memory in, nothing learned. saveMemory=false (temporary) also stops
    // remember/forget commands from touching the store.
    @Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    suspend fun reply(
        context: Context,
        history: List<FeatureStore.ChatMsg>,
        userText: String,
        useMemory: Boolean,
        saveMemory: Boolean,
        attachment: AiAttachment? = null,
        // Live partial text while the model writes (streaming), accumulated
        // each callback. Null (or the final-only setting) means the reply
        // simply arrives whole, as before.
        onPartial: ((String) -> Unit)? = null,
        // False for Strata's own internal asks (titles, feed posts):
        // they never ride on live web search.
        allowLiveSearch: Boolean = true
    ): Result<String> {
        val base = userText.trim()
        // An attached text file rides along as text; an image goes as an
        // image part; anything else is named so the model knows it is there.
        val trimmed = when {
            attachment == null -> base
            attachment.textContent.isNotBlank() ->
                "$base\n\n[Attached file: ${attachment.name}]\n${attachment.textContent}"
            attachment.imageBase64.isNotBlank() -> base
            else -> "$base\n\n[Attached file: ${attachment.name} " +
                attachment.uri.ifBlank { "" }.let { if (it.isBlank()) "" else "($it) " } +
                "(${attachment.sizeBytes} bytes, ${attachment.mime}) — its contents are not readable by the model. " +
                "Conversion asks about it (extract audio, compress, trim, change format) " +
                "run on the device itself and do not reach the model.]"
        }
        // Local memory commands first: instant, and they always work.
        val lower = trimmed.lowercase()
        val rememberPrefix = listOf("remember that ", "remember ", "please remember ")
        val rememberHit = rememberPrefix.firstOrNull { lower.startsWith(it) }
        if (rememberHit != null && saveMemory) {
            val fact = trimmed.substring(rememberHit.length).trim()
            if (fact.isNotBlank()) {
                FeatureStore.remember(context, fact)
                return Result.success("Noted. I will remember: $fact")
            }
        }
        val forgetPrefix = listOf("forget that ", "forget ", "delete memory ", "remove memory ")
        val forgetHit = forgetPrefix.firstOrNull { lower.startsWith(it) }
        if (forgetHit != null && saveMemory) {
            val what = trimmed.substring(forgetHit.length).trim()
            FeatureStore.forget(context, what)
            return Result.success("Forgotten. I removed what matched \"$what\" from my memory.")
        }
        // "Make your avatar a blonde cat with glasses": build it here, in
        // chat, no agent mode needed — this runs before any provider call.
        // Species/hair descriptions still build the drawn CUSTOM avatar;
        // anything else avatar-shaped becomes a DiceBear design, returned
        // with its AVATAR_JSON line so the chat shows a preview card to
        // save (follow-ups adjust from the remembered draft).
        if (saveMemory && lower.contains("avatar")) {
            // DiceBear is the default (AI settings): a described face becomes
            // DiceBear unless a drawn species is described in detail and the
            // default is off. Asked for several, offer several cards.
            val count = avatarOptionCount(lower)
            val base = FeatureStore.diceBearDraft(context) ?: FeatureStore.diceBearConfig(context)
            val configs = if (FeatureStore.avatarDicebearDefault(context)) {
                diceOptions(trimmed, base, count)
            } else {
                FeatureStore.buildAvatarFromText(context, trimmed)?.let { built ->
                    return Result.success(built)
                }
                diceOptions(trimmed, base, count)
            }
            FeatureStore.setDiceBearDraft(context, configs.first())
            val intro = if (configs.size > 1) {
                "Here are ${configs.size} DiceBear mes to choose from. " +
                    "Save the one you like below, or ask for changes."
            } else {
                "Here's a DiceBear me — a ${configs.first().style} with seed \"${configs.first().seed}\". " +
                    "Save it below, ask for changes (\"make the background blue\", \"different eyes\"), " +
                    "or discard it."
            }
            return Result.success(
                intro + configs.joinToString("") { "\nAVATAR_JSON: ${it.toJson()}" }
            )
        }
        if (lower == "what do you remember" || lower == "show my memory" || lower == "your memory") {
            val mem = FeatureStore.memory(context)
            return Result.success(
                if (mem.isEmpty()) "My memory is empty right now. Tell me something with \"remember ...\" and I will keep it."
                else "Here is everything I remember:\n" + mem.joinToString("\n") { "- $it" }
            )
        }

        val provider = AiProvider.of(FeatureStore.providerId(context))
        val key = FeatureStore.apiKey(context, provider.name)
        if (provider.needsKey && key.isBlank() && provider != AiProvider.CUSTOM) {
            return Result.failure(IllegalStateException(
                "No ${provider.label} API key saved yet. Open Providers in the AI screen, paste a key (or switch to Pollinations, which is free and needs none), then ask again."
            ))
        }
        // Editing earlier code: the reminder rides with the message it
        // must obey (the system prompt says the same in general).
        val effective = if (looksLikeCodeEdit(trimmed, history)) {
            trimmed + "\n\n[Edit the code from your previous reply above: return " +
                "the complete code with only the requested changes, keeping " +
                "everything else exactly as it was. Do not rewrite it from scratch.]"
        } else {
            trimmed
        }
        val imageNote = "\n\n[Attached image: ${attachment?.name} — this provider " +
            "cannot see images; ask with a vision provider for that.]"
        val lastMessage = when {
            attachment?.imageBase64?.isNotBlank() == true &&
                provider.style != AiProvider.Style.POLLINATIONS ->
                AiMessage("user", effective, attachment.mime, attachment.imageBase64, attachment.extraImages)
            attachment?.imageBase64?.isNotBlank() == true ->
                AiMessage("user", effective + imageNote)
            else -> AiMessage("user", effective)
        }
        val messages = history.takeLast(20).map { AiMessage(it.role, it.text) } + lastMessage
        // Streaming first when the UI asked for partials and "only final
        // results" is off: the answer is watched as it is written (code
        // included). A stream that fails falls back to the plain resumable
        // call, so streaming can only ever add liveness, never lose a reply.
        // Image attachments keep the plain call (not every stream shape
        // carries images).
        val streamed = if (onPartial != null && !FeatureStore.aiStreamFinalOnly(context) &&
            attachment?.imageBase64.isNullOrBlank()
        ) {
            AiClient.chatStream(
                context, provider, key, FeatureStore.model(context),
                systemPrompt(context, useMemory), messages, onPartial,
                allowLiveSearch = allowLiveSearch
            ).getOrNull()
        } else {
            null
        }
        // autoResume: a quota or network interruption retries on its own
        // (45s on the free provider, 10s elsewhere) instead of dead-ending, so
        // a long answer still completes. Leaving the chat cancels the wait.
        val result = streamed?.let { Result.success(it) } ?: AiClient.chat(
            context, provider, key, FeatureStore.model(context), systemPrompt(context, useMemory), messages,
            autoResume = true, allowLiveSearch = allowLiveSearch
        )
        if (result.isSuccess && saveMemory && useMemory) {
            learnFacts(context, trimmed, result.getOrThrow())
        }
        return result
    }

    // Quiet profiling: after the exchange, ask for durable new facts only.
    // Best effort; a failed pass changes nothing.
    private suspend fun learnFacts(context: Context, userText: String, replyText: String) {
        runCatching {
            val provider = AiProvider.of(FeatureStore.providerId(context))
            val key = FeatureStore.apiKey(context, provider.name)
            if (provider.needsKey && key.isBlank()) return
            val ask = """
                From this exchange, list ONLY durable facts about the user worth remembering long-term (preferences, people, routines, plans). One fact per line, plain sentences, no numbering, no commentary. If there is nothing durable and new, reply with exactly: NONE
                User said: $userText
                Assistant replied: ${replyText.take(800)}
                Already known (do not repeat): ${FeatureStore.memory(context).joinToString("; ")}
            """.trimIndent()
            val out = AiClient.chat(
                context, provider, key, FeatureStore.model(context),
                "You extract memory facts. Reply with lines of facts or NONE.",
                listOf(AiMessage("user", ask)),
                allowLiveSearch = false
            ).getOrNull() ?: return
            val lines = out.lineSequence().map { it.trim().removePrefix("-").trim() }
                .filter { it.isNotBlank() && !it.equals("NONE", true) && it.length > 3 }
                .take(5)
            lines.forEach { FeatureStore.remember(context, it) }
        }
    }

    // Send a chat message from anywhere: appends to the stored chat, runs in
    // the app scope, and notifies when the user is not looking at that chat.
    @Suppress("LongParameterList")
    fun sendChatMessage(
        context: Context,
        chatId: String,
        text: String,
        useMemory: Boolean,
        saveMemory: Boolean,
        attachment: AiAttachment? = null,
        // The caller already stored the user message (a live question shown
        // before its fetch): reuse it instead of storing a duplicate.
        alreadyStored: Boolean = false,
        onDone: ((String) -> Unit)? = null,
        onPartial: ((String) -> Unit)? = null
    ): kotlinx.coroutines.Job {
        val app = context.applicationContext
        val chat = FeatureStore.chats(app).firstOrNull { it.id == chatId }
            ?: FeatureStore.mainChat(app)
        val shownText = if (attachment != null) "$text\n[Attached: ${attachment.name}]" else text
        val updated = if (alreadyStored) chat
            else chat.copy(messages = chat.messages + FeatureStore.ChatMsg("user", shownText))
        if (!alreadyStored) FeatureStore.putChat(app, updated)
        AgentActivityLog.beginChat(app, text)
        _busy.value = true
        // Returned so the chat can offer a Stop: cancelling it ends the reply
        // (the busy flag and any notification are skipped).
        return appScope.launch {
            // The latest streamed text, kept: if the reply is cut off
            // (a token limit, a dropped connection), what was written
            // is saved as the answer instead of thrown away — saying
            // "continue" then picks up from that exact spot.
            var latestPartial = ""
            val result = reply(
                app, updated.messages.dropLast(1), text, useMemory, saveMemory, attachment,
                onPartial = { partial ->
                    latestPartial = partial
                    onPartial?.invoke(partial)
                }
            )
            val rawAnswer = result.getOrElse {
                latestPartial.ifBlank { "I could not answer that. ${it.message ?: ""}" }
            }
            // A reply carrying invented card markers (APP_CARD_JSON, raw
            // tool-call JSON) is made honest before it is stored: the
            // fakes are stripped and real, fetched cards appended.
            val answer = MediaSearch.sanitizeAssistantReply(app, rawAnswer)
            AgentActivityLog.finishChat(answer)
            val fresh = FeatureStore.chats(app).firstOrNull { it.id == chatId } ?: updated
            FeatureStore.putChat(app, fresh.copy(messages = fresh.messages + FeatureStore.ChatMsg("assistant", answer)))
            _busy.value = false
            if (!(chatVisible && activeChatId == chatId)) {
                val name = FeatureStore.aiName(app).ifBlank { "Strata" }
                FeatureStore.notifyAi(app, name, answer)
            }
            onDone?.invoke(answer)
        }
    }

    // A one-shot background ask (scheduled tasks, feed writing): returns the
    // text without touching any chat.
    suspend fun askOnce(
        context: Context, prompt: String, useMemory: Boolean = true,
        allowLiveSearch: Boolean = true
    ): Result<String> =
        reply(context, emptyList(), prompt, useMemory, saveMemory = false, allowLiveSearch = allowLiveSearch)

    // How many avatar options the user asked for ("give me a few options",
    // "3 avatars", "both"): one by default, capped at four cards.
    private fun avatarOptionCount(lower: String): Int {
        val digit = Regex("([2-9])\\s*(avatar|option|choice|design|face)").find(lower)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        return when {
            digit != null -> digit.coerceAtMost(MAX_AVATAR_OPTIONS)
            "both" in lower -> 2
            "several" in lower || "multiple" in lower || "a few" in lower ||
                "options" in lower || "choices" in lower -> 3
            else -> 1
        }
    }

    private fun diceOptions(text: String, base: DiceBearConfig?, count: Int): List<DiceBearConfig> {
        val first = DiceBear.fromDescription(text, base = base)
        if (count <= 1) return listOf(first)
        val styles = DiceBear.SUGGESTION_STYLES
        val startIndex = styles.indexOf(first.style).coerceAtLeast(0)
        val options = mutableListOf(first)
        for (i in 1 until count) {
            val variant = DiceBear.fromDescription(text, seed = "${first.seed}$i", base = first)
            options += variant.copy(style = styles[(startIndex + i) % styles.size])
        }
        return options
    }

    fun parsePost(raw: String, fallbackTitle: String): Pair<String, String> {
        // Feed generation asks for TITLE:/BODY: markers; tolerate their loss.
        val titleMarker = raw.indexOf("TITLE:")
        val bodyMarker = raw.indexOf("BODY:")
        if (titleMarker >= 0 && bodyMarker > titleMarker) {
            val title = raw.substring(titleMarker + 6, bodyMarker).trim().lineSequence().firstOrNull()?.trim().orEmpty()
            val body = raw.substring(bodyMarker + 5).trim()
            if (title.isNotBlank() && body.isNotBlank()) return title to body
        }
        val firstLine = raw.lineSequence().firstOrNull()?.trim().orEmpty()
        return (firstLine.ifBlank { fallbackTitle }) to raw.trim()
    }

    fun nowLabel(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

    fun modelLabel(context: Context): String {
        val p = AiProvider.of(FeatureStore.providerId(context))
        return "${p.label} / ${AiClient.defaultModel(p, FeatureStore.model(context))}"
    }

    fun looksLikeAgentRequest(text: String): Boolean {
        val t = text.lowercase()
        val verbs = listOf("open ", "launch ", "start ", "tap ", "click ", "call ", "phone ", "text ", "message ", "send a message", "send an sms", "screenshot", "take a screenshot", "record my screen", "record the screen", "go to ", "turn on", "turn off", "search for", "look up", "find me")
        return verbs.any { t.contains(it) }
    }
}
