package com.supernova.launcher.features

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import com.supernova.launcher.SupernovaAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

// The phone-control agent, in the spirit of OpenPhoneUse: the model looks at
// the live screen (accessibility labels + screenshots), picks one small
// action, watches the result, and repeats. The user sees every step live,
// can stop it, and can drop in a new instruction while it runs.
object AgentControl {
    @Volatile var stopRequested: Boolean = false
    @Volatile var nextInstruction: String? = null
    // Set while the engine waits for the user's A-OK on a committal step.
    @Volatile var pendingConfirm: kotlinx.coroutines.CompletableDeferred<Boolean>? = null

    fun reset() {
        stopRequested = false
        nextInstruction = null
        pendingConfirm?.cancel()
        pendingConfirm = null
    }
}

@Suppress("TooManyFunctions")
object AgentEngine {

    data class StepUpdate(
        val status: String, val screenshot: Bitmap? = null, val done: Boolean = false,
        val summary: String = "", val confirmAction: String? = null,
        // Machine-readable detail for the Thinking panel: what the agent did
        // and on what, for logging only — never shown raw.
        val action: String? = null, val arg: String? = null,
        val failed: Boolean = false
    )

    private val COMMITTAL = setOf(
        "call", "dial", "message",
        "launcher_remove_home", "launcher_delete_category", "launcher_hide_app",
        "launcher_set_setting", "download"
    )

    fun isCommittal(action: String): Boolean = action in COMMITTAL

    private const val MAX_STEPS = 24
    private const val WAIT_MAX_SECONDS = 30
    private const val SEC_TO_MS = 1000L

    // A task that is really "keep this conversation going" (wait for them to
    // reply, answer, repeat) needs many more steps than a quick errand.
    private const val MAX_STEPS_CONVERSATION = 80
    private val CONVERSATION_HINTS = listOf(
        "conversation", "keep talking", "keep the chat", "wait for", "wait until",
        "when they", "when she", "when he", "when they reply", "respond back",
        "reply back", "keep responding", "back and forth", "until they stop",
        "chat with", "keep it going"
    )

    private fun stepBudget(goal: String): Int {
        val lower = goal.lowercase()
        return if (CONVERSATION_HINTS.any { it in lower }) MAX_STEPS_CONVERSATION else MAX_STEPS
    }

    suspend fun runTask(
        context: Context,
        instruction: String,
        onStep: (StepUpdate) -> Unit
    ): Result<String> {
        AgentActivityLog.attach(context)
        AgentActivityLog.begin(instruction)
        // The log never carries screenshots; the panel reads the rest.
        val onStepLogged: (StepUpdate) -> Unit = { update ->
            AgentActivityLog.record(update.copy(screenshot = null))
            onStep(update)
        }
        val result = runTaskBody(context, instruction, onStepLogged)
        AgentActivityLog.finish(
            result.getOrElse { cause -> cause.message ?: "The agent stopped." }
        )
        return result
    }

    // The agent's whole step loop: deliberately one large function (the
    // baseline carried it here before the loop guard made it explicitly
    // suppressed). Each rule it trips is listed so the suppress survives
    // signature changes.
    @Suppress(
        "LoopWithTooManyJumpStatements", "LongMethod", "CyclomaticComplexMethod",
        "NestedBlockDepth", "ReturnCount"
    )
    private suspend fun runTaskBody(
        context: Context,
        instruction: String,
        onStep: (StepUpdate) -> Unit
    ): Result<String> {
        val app = context.applicationContext
        AgentControl.reset()
        // Fast paths that need no screen reading at all.
        fastPath(app, instruction.trim())?.let { done ->
            onStep(
                StepUpdate(done, screenshotIfAny(), done = true, summary = done,
                    action = "fastpath", arg = instruction)
            )
            return Result.success(done)
        }
        val confirmActions = runCatching {
            (app as com.supernova.launcher.SupernovaApp).graph.preferences.snapshot().aiConfirmActions
        }.getOrDefault(true)
        if (!SupernovaAccessibilityService.isConnected()) {
            val msg = "I need the accessibility service to drive the screen. " +
                "Turn on Strata in Settings > Accessibility, then ask again. " +
                "I can still open apps, call, message and search the web without it."
            onStep(StepUpdate(msg, screenshotIfAny(), done = true, summary = msg, action = "blocked", failed = true))
            return Result.failure(IllegalStateException(msg))
        }
        val provider = AiProvider.of(FeatureStore.providerId(app))
        val key = FeatureStore.apiKey(app, provider.name)
        if (provider.needsKey && key.isBlank()) {
            val msg = "Add a ${provider.label} API key in Providers first (or use Pollinations, free with no key)."
            onStep(StepUpdate(msg, null, done = true, summary = msg, action = "blocked", failed = true))
            return Result.failure(IllegalStateException(msg))
        }

        var goal = instruction
        var lastSay = "Starting."
        var doneChecks = 0
        var verifyingDone = false
        // Loop guard: the same action over and over (sending the same message
        // again, tapping the same spot) means the agent is stuck, not making
        // progress. Identical consecutive repeats are counted and blocked.
        var lastSig = ""
        var repeatCount = 0
        var antiLoop = ""
        onStep(StepUpdate("Looking at the screen...", screenshotIfAny(), action = "info"))
        try {
            for (step in 1..stepBudget(goal)) {
                currentCoroutineContext().ensureActive()
                if (AgentControl.stopRequested) {
                    val msg = "Stopped. $lastSay"
                    onStep(StepUpdate(msg, screenshotIfAny(), done = true, summary = msg, action = "stop"))
                    return Result.success(msg)
                }
                AgentControl.nextInstruction?.let { extra ->
                    AgentControl.nextInstruction = null
                    goal = extra
                    onStep(
                        StepUpdate("New instruction: $extra", screenshotIfAny(),
                            action = "instruction", arg = extra)
                    )
                }
                val plan = planNext(app, provider, key, goal, lastSay, antiLoop)
                antiLoop = ""
                val action = plan.optString("action")
                val arg = plan.optString("arg")
                val say = plan.optString("say").ifBlank { describe(action, arg) }
                lastSay = say
                // Block a repeated identical action before it runs: scrolling
                // (swipe) and waiting are allowed to repeat; sending the same
                // message or making the same call twice is not.
                val sig = "$action|$arg|${plan.optString("text")}"
                if (sig == lastSig) repeatCount++ else { lastSig = sig; repeatCount = 1 }
                val repeatLimit = when (action) {
                    "message", "call", "dial", "download" -> 2
                    "swipe", "wait", "back", "home" -> Int.MAX_VALUE
                    else -> 3
                }
                if (repeatCount >= repeatLimit) {
                    antiLoop = "You have now tried this exact action (\"$say\") " +
                        "$repeatCount times in a row and it is not completing the goal. " +
                        "Do NOT do it again — repeating it (sending the same message twice, " +
                        "the same tap, the same call) will not help and can annoy the person " +
                        "on the other end. Take a genuinely different step to make progress, " +
                        "or if the goal is already achieved, reply done."
                    lastSay = "That step kept repeating itself; changing approach."
                    onStep(StepUpdate(lastSay, screenshotIfAny(), action = "antiloop"))
                    delay(700)
                    continue
                }
                if (confirmActions && isCommittal(action)) {
                    val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    AgentControl.pendingConfirm = gate
                    onStep(
                        StepUpdate("Step $step: $say", screenshotIfAny(),
                            confirmAction = say, action = action, arg = arg)
                    )
                    val approved = kotlinx.coroutines.withTimeoutOrNull(60_000L) { gate.await() } ?: false
                    AgentControl.pendingConfirm = null
                    if (!approved) {
                        lastSay = "Skipped (not confirmed): $say"
                        onStep(StepUpdate(lastSay, screenshotIfAny(), action = action, arg = arg))
                        delay(700)
                        continue
                    }
                    onStep(StepUpdate("Step $step: $say", screenshotIfAny(), action = action, arg = arg))
                } else {
                    onStep(StepUpdate("Step $step: $say", screenshotIfAny(), action = action, arg = arg))
                }
                when (action) {
                    "launcher_create_category", "launcher_add_to_category",
                    "launcher_remove_from_category", "launcher_delete_category",
                    "launcher_auto_categorize", "launcher_create_folder",
                    "launcher_add_home", "launcher_add_dock", "launcher_remove_home",
                    "launcher_hide_app", "launcher_show_app", "launcher_set_setting",
                    "launcher_set_avatar" -> {
                        lastSay = LauncherAgent.execute(app, action, arg, plan)
                    }
                    "live_lookup" -> {
                        val live = LiveLookup.lookup(app, arg)
                        live?.answer ?: "Live lookup found nothing for \"$arg\"."
                    }
                    "done" -> {
                        // Never finish on the model's say-so alone: look at
                        // the screen once more and let it confirm (or carry
                        // on) before the task closes. A first "done" is a
                        // claim to verify, not an ending.
                        if (doneChecks == 0) {
                            doneChecks++
                            lastSay = "Checking the result on screen before finishing..."
                            onStep(StepUpdate(lastSay, screenshotIfAny(), action = "verify"))
                            delay(900)
                            verifyingDone = true
                        } else {
                            val summary = plan.optString("summary").ifBlank { say }
                            onStep(
                                StepUpdate(summary, screenshotIfAny(), done = true,
                                    summary = summary, action = "done")
                            )
                            return Result.success(summary)
                        }
                    }
                    "open_app" -> openAppByName(app, arg)
                    "tap_text" -> SupernovaAccessibilityService.tapText(arg)
                    "tap_xy" -> {
                        val dm = app.resources.displayMetrics
                        SupernovaAccessibilityService.tapAt(
                            plan.optDouble("x", 0.5).toFloat() * dm.widthPixels,
                            plan.optDouble("y", 0.5).toFloat() * dm.heightPixels
                        )
                    }
                    "type" -> SupernovaAccessibilityService.typeText(arg)
                    "swipe" -> {
                        val dm = app.resources.displayMetrics
                        val cx = dm.widthPixels / 2f; val cy = dm.heightPixels / 2f
                        when (arg.lowercase()) {
                            "up" -> SupernovaAccessibilityService.swipe(cx, cy + 300, cx, cy - 400)
                            "down" -> SupernovaAccessibilityService.swipe(cx, cy - 300, cx, cy + 400)
                            "left" -> SupernovaAccessibilityService.swipe(cx + 300, cy, cx - 400, cy)
                            else -> SupernovaAccessibilityService.swipe(cx - 300, cy, cx + 400, cy)
                        }
                    }
                    "back" -> SupernovaAccessibilityService.goBack()
                    "home" -> SupernovaAccessibilityService.goHome()
                    "call", "dial" -> callTarget(app, arg)
                    "message" -> messageTarget(app, arg, plan.optString("text"))
                    // wait, or wait <seconds>: a longer wait is how a
                    // conversation task lets the other person reply.
                    "wait" -> delay(
                        (arg.toIntOrNull() ?: 1).coerceIn(1, WAIT_MAX_SECONDS) * SEC_TO_MS
                    )
                    "download" -> {
                        val name = NovaMedia.saveUrlToDownloads(app, arg.trim())
                        if (name != null) "Downloaded $name to Download/Strata" else "Download failed"
                    }
                    // A screenshot the user asked for (or that helps the task):
                    // captured and kept in the gallery, and shown live above.
                    "screenshot" -> {
                        val shot = screenshotIfAny()
                        if (shot != null) {
                            val saved = NovaMedia.saveBitmapToGallery(
                                app, shot, "Strata ${System.currentTimeMillis()}"
                            ) != null
                            if (saved) "Took a screenshot and saved it to the gallery."
                            else "Took a screenshot; it is shown above but could not be saved to the gallery."
                        } else {
                            "Could not take a screenshot right now (it needs the " +
                                "accessibility service on Android 11 or newer)."
                        }
                    }
                    else -> delay(600)
                }
                delay(1100)
                // A verifying "done" already reported its status above; the
                // trailing step update would only repeat the stale say.
                if (verifyingDone) {
                    verifyingDone = false
                } else {
                    onStep(StepUpdate(say, screenshotIfAny(), action = action, arg = arg))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = "The agent stopped: ${e.message ?: "something went wrong"}"
            onStep(StepUpdate(msg, screenshotIfAny(), done = true, summary = msg, action = "error", failed = true))
            return Result.failure(e)
        }
        val msg = "I ran out of steps. Last state: $lastSay. Tell me the next instruction and I will continue."
        onStep(StepUpdate(msg, screenshotIfAny(), done = true, summary = msg, action = "out_of_steps", failed = true))
        return Result.success(msg)
    }

    @Suppress("LongParameterList")
    private suspend fun planNext(
        context: Context,
        provider: AiProvider,
        key: String,
        goal: String,
        lastSay: String,
        antiLoop: String
    ): JSONObject {
        val screen = SupernovaAccessibilityService.visibleTexts(50).joinToString("; ")
        val pkg = SupernovaAccessibilityService.currentPackage().orEmpty()
        val appName = FeatureStore.aiName(context).ifBlank { "Strata" }
        val system = """
            You are $appName running a phone-control agent. Reply with ONE JSON object only, no prose, no markdown:
            {"action":"open_app|tap_text|tap_xy|type|swipe|back|home|call|message|wait|launcher_create_category|launcher_add_to_category|launcher_remove_from_category|launcher_delete_category|launcher_auto_categorize|launcher_create_folder|launcher_add_home|launcher_add_dock|launcher_remove_home|launcher_hide_app|launcher_show_app|launcher_set_setting|launcher_set_avatar|download|screenshot|live_lookup|done","arg":"text for the action","x":0.5,"y":0.5,"text":"message body for message action","say":"short status for the user","summary":"final summary if done"}
            Rules: open_app arg is the app name. tap_text arg is visible label text to tap. type arg is the text to type into the focused field. swipe arg is up/down/left/right. call arg is a phone number or contact name. message arg is a phone number or contact name and text is the message. download arg is a direct file URL to fetch and save into Download/Strata — any kind of file (a video to watch, an APK, a document, an image, music): when the user asks you to get a file, use download with its direct link and then tell them it is saved in Download/Strata. If you do not have a direct link, find one first (open a browser or search) rather than guessing a URL that 404s. live_lookup arg is a question needing live data (a stock or crypto price, the news, weather, currency conversion, the time in a city, a Wikipedia summary): it returns the fetched answer as the step result — use it instead of guessing prices or news. Launcher customization: launcher_create_category arg is the category name. launcher_add_to_category / launcher_remove_from_category arg is "Category|App1,App2". launcher_delete_category arg is the category name. launcher_auto_categorize sorts every app into categories by what it is. launcher_create_folder arg is "FolderName|App1,App2" and puts that folder on the home screen. launcher_add_home arg is an app name. launcher_add_dock arg is "AppName" or "AppName|slot". launcher_remove_home arg is an app name. launcher_hide_app / launcher_show_app arg is an app name. launcher_set_avatar arg describes the wanted avatar (e.g. robot, ghost, spark, orb, with a colour word like pink robot) and plan name may carry a new name for the assistant; for a designed DiceBear avatar, arg may instead be a JSON config like {"style":"pixel-art","seed":"Strata","options":{"backgroundColor":"60a5fa"}} with a DiceBear style (adventurer, big-smile, bottts, dylan, fun-emoji, lorelei, micah, miniavs, notionists, open-peeps, personas, pixel-art, avataaars, thumbs) and only options that style supports (backgroundColor hex without #, eyes, hair, hairColor, skinColor, glasses, radius). launcher_set_setting arg is "key=value" with keys theme (dark/light/system), grid_cols, grid_rows, icon_scale, dock_count, drawer_columns, show_labels (true/false), accent_color, drawer_tab_content (label/icon/label_and_icon), icon_shape. done ONLY when the goal is fully achieved and the screen in front of you shows it achieved: if the goal has several parts, every part must be visibly done; if you have not yet seen the result of your last action, use wait (or another small action) and look again instead of done. Never done as a first reply unless the goal is already visibly complete. When the task is finished, the summary must tell the user what you actually did, tied back to what they asked at the start (for example "I opened ChatGPT and sent your message, as you asked" or "I set the widget's background to blue") — one or two plain sentences naming the outcome, not a list of taps. screenshot arg is empty; it captures the screen and saves it to the gallery. Messaging: the message action sends through the user's default messaging app (Google Messages or whatever they use) — you do not pick the app, just the number/contact and the text; write the body the way a real person would (short, warm, to the point) and never send the same message twice. Keeping a conversation going (wait for them to reply, then answer, and repeat): open the thread, use wait to let them reply, read their new message off the screen, and answer what they actually said — do not repeat yourself or send the same line again; keep this up (you have a large step budget for these) until the user stops you or the conversation has clearly ended (they say goodbye, or stop replying after a couple of waits). Do not give up early on a conversation task, and do not loop the same message while waiting. These chat rules apply however you chat — the message action, or opening WhatsApp, Telegram, Messenger, the ChatGPT app or any other chat app (person or AI bot) and typing there yourself: read what they said, answer that, never send the same line twice, and use wait between exchanges. Never use emojis.
        """.trimIndent()
        val prompt = buildString {
            append("Goal: ").append(goal).append("\n")
            append("Previous step status: ").append(lastSay).append("\n")
            append("Foreground app: ").append(pkg).append("\n")
            append("Visible on screen: ").append(screen.ifBlank { "(nothing readable)" })
            if (antiLoop.isNotBlank()) {
                append("\nIMPORTANT: ").append(antiLoop).append("\n")
            }
        }
        // autoResume keeps a long task going through a quota or network
        // blip instead of abandoning it mid-way.
        val raw = AiClient.chat(
            context, provider, key, FeatureStore.model(context), system, listOf(AiMessage("user", prompt)),
            autoResume = true, allowLiveSearch = false
        ).getOrElse { throw it }
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            // Not a plan at all: wait and look again rather than finishing
            // the task on a reply nobody acted on.
            return JSONObject()
                .put("action", "wait")
                .put("say", "That reply wasn't a usable plan; looking at the screen again.")
        }
        return runCatching { JSONObject(raw.substring(start, end + 1)) }
            .getOrDefault(
                JSONObject()
                    .put("action", "wait")
                    .put("say", "That reply wasn't a usable plan; looking at the screen again.")
            )
    }

    private fun describe(action: String, arg: String): String = when (action) {
        "open_app" -> "Opening $arg"
        "tap_text" -> "Tapping \"$arg\""
        "type" -> "Typing: $arg"
        "call", "dial" -> "Calling $arg"
        "message" -> "Messaging $arg"
        "back" -> "Going back"
        "home" -> "Going home"
        "wait" -> "Waiting"
        "download" -> "Downloading the file"
        else -> action
    }

    // Direct intents for the common asks, so no round trip is wasted.
    private fun fastPath(context: Context, text: String): String? {
        val lower = text.lowercase()
        val callPrefix = listOf("call ", "phone ", "dial ")
        callPrefix.firstOrNull { lower.startsWith(it) }?.let { prefix ->
            val target = text.substring(prefix.length).trim()
            callTarget(context, target)
            return "Calling $target."
        }
        val screenPrefix = listOf("take a screenshot", "screenshot")
        if (screenPrefix.any { lower.startsWith(it) }) {
            return "Screenshot taken below. You can save it from the gallery button in the AI screen."
        }
        return null
    }

    // Friendly names people say for apps whose launcher label differs, so
    // "open chatgpt" / "whatsapp" / "messages" land on the right app even when
    // its label is worded differently or the pack is unnamed.
    private val APP_ALIASES = mapOf(
        "chatgpt" to "com.openai.chatgpt", "chat gpt" to "com.openai.chatgpt",
        "openai" to "com.openai.chatgpt",
        "whatsapp" to "com.whatsapp", "wa" to "com.whatsapp",
        "messages" to "com.google.android.apps.messaging", "google messages" to "com.google.android.apps.messaging",
        "sms" to "com.google.android.apps.messaging", "texts" to "com.google.android.apps.messaging",
        "telegram" to "org.telegram.messenger",
        "instagram" to "com.instagram.android", "ig" to "com.instagram.android",
        "youtube" to "com.google.android.youtube",
        "gmail" to "com.google.android.gm", "email" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps", "google maps" to "com.google.android.apps.maps",
        "chrome" to "com.android.chrome",
        "spotify" to "com.spotify.music",
        "signal" to "org.thoughtcrime.securesms",
        "discord" to "com.discord", "reddit" to "com.reddit.frontpage",
        "tiktok" to "com.zhiliaoapp.musically", "x" to "com.twitter.android",
        "twitter" to "com.twitter.android"
    )

    fun openAppByName(context: Context, name: String): Boolean {
        val query = name.trim().lowercase()
        if (query.isEmpty()) return false
        val pm = context.packageManager
        val candidates = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        // An alias's package wins first, then the label matches, so "chatgpt"
        // finds ChatGPT whatever its label reads.
        val aliasPackage = APP_ALIASES[query]
        val match = candidates.firstOrNull {
            aliasPackage != null && it.activityInfo.packageName.equals(aliasPackage, true)
        } ?: candidates.firstOrNull {
            it.loadLabel(pm).toString().lowercase() == query
        } ?: candidates.firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(query)
        } ?: candidates.firstOrNull {
            it.activityInfo.packageName.equals(query, true)
        } ?: candidates.firstOrNull {
            aliasPackage != null && APP_ALIASES.any { (alias, pkg) ->
                query.contains(alias) && it.activityInfo.packageName.equals(pkg, true)
            }
        } ?: return false
        // Locked apps stay locked for the agent too: never open one,
        // whatever profile the lock was placed under.
        val pkg = match.activityInfo.packageName
        val key = "0/$pkg/${match.activityInfo.name}"
        if (FeatureStore.isAppLocked(context, key) ||
            pkg in FeatureStore.lockedPackages(context)
        ) {
            return false
        }
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(android.content.ComponentName(match.activityInfo.packageName, match.activityInfo.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    private fun resolveNumber(context: Context, target: String): String {
        val digits = target.filter { it.isDigit() || it == '+' }
        if (digits.length >= 3 && target.all { it.isDigit() || it == '+' || it == ' ' || it == '-' }) return digits
        val found = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$target%"), null
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        return found ?: target
    }

    private fun callTarget(context: Context, target: String): Boolean {
        val number = resolveNumber(context, target)
        val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$number"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess ||
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
    }

    // Sends through the user's default messaging app (smsto: routes to it,
    // Google Messages included). If no default is set, the chooser lets them
    // pick rather than failing silently.
    private fun messageTarget(context: Context, target: String, body: String): Boolean {
        val number = resolveNumber(context, target)
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number"))
            .putExtra("sms_body", body)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent) }.isSuccess) return true
        // No default messaging app answered smsto:: fall back to a share
        // sheet so the user can still pick one rather than nothing happening.
        return runCatching {
            context.startActivity(
                Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, body)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
    }

    private suspend fun screenshotIfAny(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (!SupernovaAccessibilityService.isConnected()) return null
        return suspendCancellableCoroutine { cont ->
            SupernovaAccessibilityService.takeScreenshot { bmp ->
                if (cont.isActive) cont.resume(bmp)
            }
        }
    }
}
