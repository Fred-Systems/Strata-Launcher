package com.supernova.launcher.features

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

// Agent Transparency: a local record of what the agent actually did, built
// from the same StepUpdate events the chat already consumes — no extra
// model calls, no extra tokens, ever. The timeline shows in the chat's
// Thinking panel and, by default, nothing leaves the device: the log is
// stored in this app's SharedPreferences and shown only on this screen.
// Secrets are redacted before anything is stored (see Redactor).

@Serializable
data class AgentStepEntry(
    val index: Int,
    val atMs: Long,
    val action: String,
    val title: String,
    // Redacted, human-safe detail (never raw model output or raw args with
    // secrets).
    val detail: String? = null,
    // working | waiting | done | failed | skipped | info
    val state: String,
    val result: String? = null,
    val durationMs: Long? = null
)

@Serializable
data class AgentRunLog(
    val id: String,
    val instruction: String,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val outcome: String? = null,
    val entries: List<AgentStepEntry> = emptyList()
)

// What the agent is doing right now, for the panel's header.
data class AgentActivitySnapshot(
    val run: AgentRunLog?,
    val running: Boolean,
    val current: AgentStepEntry?
)

@Suppress("TooManyFunctions", "MagicNumber", "ReturnCount")
object AgentActivityLog {
    private const val STORE_KEY = "agent_activity_log_v1"
    private const val MAX_RUNS = 10
    private const val MAX_ENTRIES = 200

    private val json = Json { ignoreUnknownKeys = true }
    private var current: AgentRunLog? = null
    @Volatile
    var running: Boolean = false
        private set
    private var openStepIndex: Int? = null
    private var openStepStartedAt: Long = 0L

    // A plain chat turn, recorded the same way (the header shows the
    // message, redacted; the steps name the provider/model and the reply
    // size — factual only, still no extra calls).
    @Synchronized
    fun beginChat(context: Context, prompt: String) {
        attach(context)
        begin(redactFreeText(prompt).ifBlank { "(chat message)" })
        record(
            AgentEngine.StepUpdate(
                status = "Thinking via ${AiEngine.modelLabel(context)}",
                action = "chat"
            )
        )
    }

    @Synchronized
    fun finishChat(answer: String) {
        val failed = answer.startsWith("I could not answer")
        record(
            AgentEngine.StepUpdate(
                status = if (failed) "The reply failed to arrive." else "Reply ready (${answer.length} characters).",
                done = true,
                summary = answer,
                action = "chat_done",
                failed = failed
            )
        )
        finish(if (failed) "No reply arrived." else "Reply sent.")
    }

    @Synchronized
    fun begin(instruction: String) {
        running = true
        current = AgentRunLog(
            id = "run-${System.currentTimeMillis()}",
            instruction = instruction.trim(),
            startedAtMs = System.currentTimeMillis()
        )
        openStepIndex = null
        persist()
    }

    private fun stateOf(update: AgentEngine.StepUpdate): String = when {
        update.failed -> "failed"
        update.confirmAction != null -> "waiting"
        update.done -> if (update.status.startsWith("Skipped", ignoreCase = true)) "skipped" else "done"
        update.status.startsWith("Skipped", ignoreCase = true) -> "skipped"
        update.action == "info" -> "info"
        else -> "working"
    }

    private fun closeOpenStep(entries: MutableList<AgentStepEntry>, failed: Boolean, now: Long) {
        val idx = openStepIndex ?: return
        val open = entries.getOrNull(idx) ?: return
        if (open.state != "working" && open.state != "waiting") return
        entries[idx] = open.copy(
            durationMs = now - openStepStartedAt,
            state = if (failed) "failed" else "done"
        )
    }

    @Synchronized
    fun record(update: AgentEngine.StepUpdate) {
        val run = current ?: AgentRunLog(
            id = "run-${System.currentTimeMillis()}",
            instruction = "",
            startedAtMs = System.currentTimeMillis()
        ).also { current = it }
        val now = System.currentTimeMillis()
        val entries = run.entries.toMutableList()
        closeOpenStep(entries, update.failed, now)
        val state = stateOf(update)
        entries += AgentStepEntry(
            index = entries.size + 1,
            atMs = now,
            action = update.action ?: "note",
            title = update.status.take(200),
            detail = redact(update.action, update.arg),
            state = state,
            result = update.summary.takeIf { it.isNotBlank() }?.let(::redactFreeText),
            durationMs = null
        )
        if (entries.size > MAX_ENTRIES) entries.removeAt(0)
        if (state == "working" || state == "waiting") {
            openStepIndex = entries.lastIndex
            openStepStartedAt = now
        } else {
            openStepIndex = null
        }
        current = run.copy(entries = entries)
        persist()
    }

    @Synchronized
    fun finish(outcome: String) {
        val run = current ?: return
        // Close any step still marked as working.
        val entries = run.entries.toMutableList()
        val failed = outcome.startsWith("I ran out", ignoreCase = true) ||
            outcome.startsWith("The agent stopped", ignoreCase = true)
        openStepIndex?.let { idx ->
            entries.getOrNull(idx)?.let { open ->
                if (open.state == "working" || open.state == "waiting") {
                    entries[idx] = open.copy(
                        state = if (failed) "failed" else "done",
                        durationMs = System.currentTimeMillis() - openStepStartedAt
                    )
                }
            }
        }
        current = run.copy(
            entries = entries,
            endedAtMs = System.currentTimeMillis(),
            outcome = redactFreeText(outcome).take(300)
        )
        running = false
        persist()
    }

    @Synchronized
    fun snapshot(): AgentActivitySnapshot {
        val run = current ?: persisted().lastOrNull()
        return AgentActivitySnapshot(
            run = run,
            running = running,
            current = run?.entries?.lastOrNull { it.state == "working" || it.state == "waiting" }
                ?: run?.entries?.lastOrNull()
        )
    }

    @Synchronized
    fun clear() {
        current = null
        running = false
        openStepIndex = null
        val ctx = appContextRef ?: return
        FeatureStore.setRawString(ctx, STORE_KEY, "")
    }

    private var appContextRef: Context? = null
    fun attach(context: Context) {
        if (appContextRef == null) appContextRef = context.applicationContext
    }

    private fun persist() {
        val context = appContextRef ?: return
        val currentRun = current ?: return
        val prior = persisted().filter { it.id != currentRun.id }
        // Keep the freshest runs plus the in-flight one.
        val all = (prior + listOf(currentRun)).sortedByDescending { it.startedAtMs }.take(MAX_RUNS)
        runCatching {
            val encoded = json.encodeToString(ListSerializer(AgentRunLog.serializer()), all)
            FeatureStore.setRawString(context, STORE_KEY, encoded)
        }
    }

    fun persisted(): List<AgentRunLog> {
        val context = appContextRef ?: return emptyList()
        val raw = FeatureStore.rawString(context, STORE_KEY, "")
        if (raw.isBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(AgentRunLog.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    // -- Redaction -----------------------------------------------------------

    // No chain-of-thought, no secrets, no typed passwords: whatever leaves
    // the model that looks sensitive is masked before it is stored or shown.
    private val SECRET_PATTERNS = listOf(
        Regex("sk-[A-Za-z0-9_\\-]{6,}"),
        Regex("Bearer\\s+\\S+", RegexOption.IGNORE_CASE),
        Regex("(?i)(api[_-]?key|password|token|secret)\\s*[:=]\\s*\\S+"),
        Regex("\\d{12,}") // card-ish digit runs
    )

    private fun maskSecrets(text: String): String {
        var out = text
        for (pattern in SECRET_PATTERNS) out = pattern.replace(out, "••••••")
        return out
    }

    private fun maskDigits(text: String): String =
        Regex("\\d{3,}").replace(text) { match -> "•".repeat(match.value.length) }

    private fun redactFreeText(text: String): String =
        maskSecrets(text).replace(Regex("\\s+"), " ").trim().take(300)

    // What may be shown about one step: the action, and only as much of its
    // argument as is safe.
    fun redact(action: String?, arg: String?): String? {
        if (arg.isNullOrBlank()) return null
        val cleaned = maskSecrets(arg).replace(Regex("\\s+"), " ").trim()
        return when (action) {
            // The one thing never, ever shown: what was typed into a field.
            "type" -> "Typed ${arg.length} characters"
            "call", "dial", "message" -> maskDigits(cleaned).take(120)
            "download" -> runCatching {
                java.net.URI(cleaned.substringAfter("://", cleaned)).host ?: "the file"
            }.getOrDefault("the file")
            else -> cleaned.take(140)
        }
    }
}
