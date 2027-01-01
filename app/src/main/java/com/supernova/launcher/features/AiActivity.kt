package com.supernova.launcher.features

import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.supernova.launcher.features.media.ApkDownloadHelper
import com.supernova.launcher.features.media.MediaCard
import com.supernova.launcher.features.media.MediaFetchers
import com.supernova.launcher.features.media.MediaLocal
import com.supernova.launcher.features.media.MediaSearch
import com.supernova.launcher.features.media.MediaWaveView
import org.json.JSONObject
import com.supernova.launcher.R
import com.supernova.launcher.SupernovaAccessibilityService
import com.supernova.launcher.SupernovaApp
import androidx.core.view.doOnLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

// The assistant's home: chat (main, side and temporary), the phone-control
// agent with a live screen, memory and soul editors, provider settings and
// scheduled tasks. Replies keep coming after the screen closes and arrive
// as notifications.
class AiActivity : AppCompatActivity() {

    private var chatId: String = FeatureStore.MAIN_ID
    private var tempChat: FeatureStore.Chat? = null
    private var tempPersonalized: Boolean = false
    // Auto decides per message: a task goes to the agent, anything else to
    // the chat. Chat and Agent force one.
    private enum class InputMode { AUTO, CHAT, AGENT }
    private var inputMode: InputMode = InputMode.AUTO
    private val agentMode: Boolean get() = inputMode == InputMode.AGENT
    private val modeChips = mutableListOf<Pair<InputMode, TextView>>()
    private lateinit var dotsView: TextView
    private lateinit var thinkingView: ThinkingDotsView
    private lateinit var statusLabel: TextView
    private var voiceButton: android.widget.ImageView? = null
    // The stop-reply button (shown in place of Send while a reply generates)
    // and the job it cancels.
    private var chatStopButton: android.widget.ImageView? = null
    private var chatJob: Job? = null
    private var dotsAnimator: android.animation.ObjectAnimator? = null
    private var agentJob: Job? = null
    private var agentRunning: Boolean = false
    // The last instruction the agent ran, so "try again" can re-run it.
    private var lastAgentInstruction: String? = null
    // Where the live agent panel sits in the chat: the message index it
    // follows (the instruction that started the task). -1 = nowhere yet.
    // A new agentic question re-anchors it; ordinary chat leaves it put.
    private var agentAnchorIndex: Int = -1
    private lateinit var stopTaskButton: android.widget.TextView
    private var resumed: Boolean = false

    private var pendingAttachment: AiAttachment? = null
    private lateinit var attachRow: LinearLayout

    private lateinit var avatar: AgentAvatarView
    private lateinit var nameLabel: TextView
    private lateinit var modelLabel: TextView
    private lateinit var messagesColumn: LinearLayout
    private lateinit var input: EditText
    private lateinit var modeLabel: TextView
    private lateinit var tempRow: LinearLayout
    private lateinit var livePanel: LinearLayout
    private lateinit var confirmRow: LinearLayout
    private lateinit var confirmLabelView: TextView
    private lateinit var liveStatus: TextView
    private lateinit var liveImage: ImageView
    private lateinit var thinkingButton: android.widget.TextView
    private lateinit var headerThinkingChip: android.widget.TextView
    private lateinit var voiceBar: LinearLayout
    private lateinit var voiceWave: VoiceWaveView
    private lateinit var voiceTranscript: TextView
    private var voiceSession: com.supernova.launcher.ui.VoiceInput.Session? = null
    private var activeVoicePlan: com.supernova.launcher.ui.VoiceInput.Plan? = null
    private var sendAfterVoice: Boolean = false
    private val voiceHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var levelPoller: Runnable? = null
    private lateinit var thinkingPanel: LinearLayout
    private lateinit var thinkingStatusChip: TextView
    private lateinit var thinkingTaskView: TextView
    private lateinit var thinkingElapsed: TextView
    private lateinit var thinkingStepsColumn: LinearLayout
    private lateinit var thinkingEmpty: TextView
    private val thinkingExpanded = HashSet<Int>()
    private var thinkingTicker: Runnable? = null
    private val thinkingHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val recorder = ScreenRecorder()
    // Registered in onCreate (not a field initializer) so the registry is
    // always ready before any callback can fire.
    private lateinit var projectionLauncher: androidx.activity.result.ActivityResultLauncher<Intent>

    // -- Media cards ----------------------------------------------------------------
    // One ExoPlayer for the whole chat, so only one media card ever plays at
    // a time (starting one pauses the last). The player outlives the card
    // views — a rebuild rebinds to it via mediaActiveUrl. The APK helper
    // watches the downloads the Install action started.
    private var exoPlayer: ExoPlayer? = null
    private var mediaActiveUrl: String? = null
    private var apkDownloadHelper: ApkDownloadHelper? = null
    // An Install tap sent to the install-permission screen first; on
    // resume with the right held, that install carries on by itself.
    private var pendingInstallCard: MediaCard? = null
    // The views of the audio card that is playing right now, so the position
    // poller has somewhere to write; null when nothing of this chat plays.
    private var activeAudioUi: AudioCardUi? = null
    private val mediaPoller = android.os.Handler(android.os.Looper.getMainLooper())
    private var mediaPollTick: Runnable? = null

    // The converter card's live progress views, while an on-device
    // conversion runs (one at a time, like the streaming bubble): the
    // card registers them as it renders, the conversion writes to them,
    // and the stored message is rewritten once at the end.
    private var liveConvertId: String? = null
    private var liveConvertBar: android.widget.ProgressBar? = null
    private var liveConvertLabel: TextView? = null

    // Archive URLs already given one fresh-resolve retry after a
    // playback failure, so a dead server is retried once, not forever.
    private val mediaRetryUrls = HashSet<String>()

    // What the playing card actually is, for the last-resort recovery:
    // when a stream will not play at all (the whole archive item gone),
    // the title is searched again and a living copy played instead.
    private var activeMediaTitle: String? = null
    private var activeMediaIsVideo: Boolean = false

    private class AudioCardUi(
        val playButton: TextView,
        val wave: MediaWaveView,
        val seek: android.widget.SeekBar?,
        val positionLabel: TextView?,
        val errorLabel: TextView? = null
    )

    // The video card's fullscreen state: entering fills the width in
    // landscape with the system bars hidden; leaving restores both.
    private var videoIsFullscreen: Boolean = false
    private var videoPrevOrientation: Int =
        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var videoPlayerViewRef: PlayerView? = null
    private var videoFullscreenButton: TextView? = null
    private var videoErrorLabel: TextView? = null

    // The live streaming bubble: while a reply streams in, its text so far
    // shows in a plain bubble at the end of the chat (code appearing as it
    // is written), replaced by the formatted stored reply when it lands.
    // The bubble is only added once there is text in it (no empty bubble on
    // send) and is re-added after any chat rebuild while a stream runs.
    private var liveBubbleActive: Boolean = false
    private var liveBubbleView: LinearLayout? = null
    private var liveBubbleText: TextView? = null
    @Volatile private var livePartialLatest: String = ""
    private var livePartialScheduled: Boolean = false
    private val liveBubbleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val liveBubbleTick = object : Runnable {
        override fun run() {
            livePartialScheduled = false
            if (!liveBubbleActive) return
            // Main thread: the bubble appears with its first text here.
            ensureLiveBubbleView()
            liveBubbleText?.text = livePartialLatest
            scrollChatToBottom()
        }
    }
    private val contactsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* the card's own retry button re-runs the search */ }

    // adjustResize keeps the composer (and the newest messages) right
    // above the keyboard; adjustPan is the older behaviour, kept as the
    // AI-settings opt-out. The flag is inverted (pan = on) so the absent
    // default is the resize behaviour.
    private fun applyComposerKeyboardMode() {
        val mode = if (FeatureStore.rawFlag(this, "ai_composer_pan")) {
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        } else {
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        window.setSoftInputMode(mode)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The message box rides above the keyboard by default (the
        // manifest's adjustResize); the AI settings checkbox can switch
        // the chat back to panning instead.
        applyComposerKeyboardMode()
        AgentActivityLog.attach(applicationContext)
        // The media cards' APK actions fetch over HTTP (MediaStore for the
        // public copy, the cache for the installer); no download receiver.
        apkDownloadHelper = ApkDownloadHelper(this)
        projectionLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                // A projection can only be used once, and the manager throws
                // if the answer was already spent: a message, not a crash.
                val ok = runCatching {
                    val manager = getSystemService(MediaProjectionManager::class.java)
                    val projection = manager.getMediaProjection(result.resultCode, result.data!!)
                    projection != null && recorder.start(this, projection)
                }.getOrDefault(false)
                toast(if (ok) "Recording screen. Tap Record again to stop and save." else "Recording could not start.")
            } else {
                toast("Screen recording cancelled.")
            }
        }
        chatId = intent.getStringExtra(EXTRA_CHAT_ID) ?: FeatureStore.MAIN_ID
        // Background replies arrive as notifications; ask once.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41)
        }
        // A failure here is reported and leaves a readable screen, never a
        // crash: the AI area is how the phone is controlled.
        runCatching {
            buildUi()
            FeatureStore.ensureChannel(this)
            lifecycleScope.launch {
                repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                    AiEngine.busy.collect { busy ->
                        if (::avatar.isInitialized) avatar.working = busy
                        if (::thinkingPanel.isInitialized && thinkingPanel.visibility == View.VISIBLE) {
                            refreshThinkingPanel()
                        }
                        if (::statusLabel.isInitialized) {
                            statusLabel.text = if (busy) "Thinking…" else "Ready"
                        }
                        if (::thinkingView.isInitialized) {
                            thinkingView.visibility = if (busy) View.VISIBLE else View.GONE
                        }
                    }
                }
            }
            // A post's Discuss button: a fresh side chat named for the post.
            intent.getStringExtra(EXTRA_NEW_SIDE_CHAT)?.takeIf { it.isNotBlank() }?.let { title ->
                val chat = FeatureStore.newSideChat(this@AiActivity, title)
                chatId = chat.id
                tempChat = null
            }
            ensureLiveModel()
            val ask = intent.getStringExtra(EXTRA_ASK)?.trim().orEmpty()
            if (FeatureStore.aiName(this).isBlank()) {
                // Never let the first-run naming dialog take the screen down:
                // fall back to the default name and carry on.
                runCatching { showNameSetup() }.onFailure {
                    FeatureStore.setAiName(this, "Strata")
                    refreshHeader()
                }
                if (ask.isNotBlank()) input.setText(ask)
            } else if (ask.isNotBlank()) {
                input.setText(ask)
                sendText(ask)
            }
        }.onFailure { error ->
            com.supernova.launcher.Diagnostics.caught("open the AI area", error)
            runCatching {
                toast("The AI area had a problem: ${error.message ?: "unknown error"}")
            }
            if (!::messagesColumn.isInitialized) {
                setContentView(TextView(this).apply {
                    text = "The AI area could not open.\n\n${error.message ?: ""}"
                    textSize = 15f
                    setTextColor(android.graphics.Color.WHITE)
                    setPadding(48, 96, 48, 48)
                })
            }
        }
    }

    @Suppress("MagicNumber", "LongMethod")
    private fun buildThinkingPanel(messagesFrame: android.widget.FrameLayout) {
        thinkingPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(0xFF14151A.toInt())
            setPadding(NovaUi.dp(this@AiActivity, 14), NovaUi.dp(this@AiActivity, 10),
                NovaUi.dp(this@AiActivity, 14), NovaUi.dp(this@AiActivity, 10))
        }
        run {
            val header = NovaUi.row(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val title = TextView(this).apply {
                text = "Thinking"
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.WHITE)
            }
            header.addView(title)
            thinkingStatusChip = TextView(this).apply {
                text = "Idle"
                textSize = 11f
                setTextColor(Color.WHITE)
                setPadding(NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 3),
                    NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 3))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = NovaUi.dp(this@AiActivity, 10).toFloat()
                    setColor(0xFF2E5AAC.toInt())
                }
            }
            header.addView(thinkingStatusChip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = NovaUi.dp(this@AiActivity, 10) })
            header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            header.addView(NovaUi.smallButton(this, "Clear") {
                AgentActivityLog.clear()
                thinkingExpanded.clear()
                refreshThinkingPanel()
            })
            header.addView(NovaUi.smallButton(this, "Close") { toggleThinkingPanel(false) })
            thinkingPanel.addView(header)
        }
        thinkingTaskView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.argb(200, 255, 255, 255))
            maxLines = 2
            setPadding(0, NovaUi.dp(this@AiActivity, 6), 0, 0)
        }
        thinkingPanel.addView(thinkingTaskView)
        thinkingElapsed = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.argb(150, 255, 255, 255))
            setPadding(0, NovaUi.dp(this@AiActivity, 2), 0, NovaUi.dp(this@AiActivity, 4))
        }
        thinkingPanel.addView(thinkingElapsed)
        val stepsScroll = ScrollView(this).apply {
            clipToPadding = false
        }
        thinkingStepsColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        thinkingEmpty = TextView(this).apply {
            text = "Nothing to show yet. When the agent works—or a chat reply is on its way—its steps appear here."
            textSize = 13f
            setTextColor(Color.argb(140, 255, 255, 255))
            setPadding(0, NovaUi.dp(this@AiActivity, 40), 0, 0)
            gravity = Gravity.CENTER
        }
        thinkingStepsColumn.addView(thinkingEmpty)
        stepsScroll.addView(thinkingStepsColumn)
        thinkingPanel.addView(stepsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        val footnote = TextView(this).apply {
            text = "Stored on this phone only. Secrets are hidden; screenshots stay in this chat."
            textSize = 10f
            setTextColor(Color.argb(120, 255, 255, 255))
            setPadding(0, NovaUi.dp(this@AiActivity, 6), 0, 0)
        }
        thinkingPanel.addView(footnote)
        messagesFrame.addView(thinkingPanel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        AiEngine.chatVisible = true
        AiEngine.activeChatId = chatId
        // Back from granting the install right: if it is held now, the
        // install the user tapped carries on by itself.
        val pendingInstall = pendingInstallCard
        if (pendingInstall != null) {
            pendingInstallCard = null
            val helper = apkDownloadHelper
            if (helper != null && helper.canInstall()) {
                installApkCard(pendingInstall)
            } else if (helper != null) {
                toast("Install permission still isn't on — tap Install to try again.")
            }
        }
        refreshHeader()
        refreshMessages()
        syncThinkingButton()
        if (::thinkingPanel.isInitialized && !FeatureStore.agentThinkingEnabled(this) &&
            thinkingPanel.visibility == View.VISIBLE
        ) {
            thinkingPanel.visibility = View.GONE
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_THINKING, false) == true) {
            intent.removeExtra(EXTRA_OPEN_THINKING)
            openThinkingPanel()
        }
        // Back in the chat while the agent still works (expanded from the
        // panel, or returned from another app): the floating stop button
        // is over everything again, unless the panel itself is up.
        if (agentRunning && !AgentOverlay.isShowing() &&
            FeatureStore.agentFloatingStopEnabled(this)
        ) {
            AgentStopButton.show(applicationContext) { AgentControl.stopRequested = true }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_THINKING, false)) {
            intent.removeExtra(EXTRA_OPEN_THINKING)
            openThinkingPanel()
        }
    }

    private fun openThinkingPanel() {
        if (!FeatureStore.agentThinkingEnabled(this)) {
            toast("Show Agent Thinking is off in AI settings.")
            return
        }
        toggleThinkingPanel(true)
    }

    override fun onPause() {
        resumed = false
        AiEngine.chatVisible = false
        // A video left fullscreen must not strand the whole screen sideways.
        if (videoIsFullscreen) exitVideoFullscreen()
        super.onPause()
    }

    override fun onDestroy() {
        thinkingTicker?.let { thinkingHandler.removeCallbacks(it) }
        levelPoller?.let { voiceHandler.removeCallbacks(it) }
        voiceSession?.stop()
        voiceSession = null
        com.supernova.launcher.ui.VoiceInput.stopRecording()
        AgentOverlay.hide()
        AgentStopButton.hide()
        if (recorder.isRecording) recorder.stopAndSave(this)
        clearLiveBubble()
        // The chat's media player goes with it; the APK helper holds no
        // receiver of its own any more.
        mediaPollTick?.let { mediaPoller.removeCallbacks(it) }
        mediaPollTick = null
        exoPlayer?.release()
        exoPlayer = null
        apkDownloadHelper = null
        super.onDestroy()
    }

    // -- UI ------------------------------------------------------------------

    private fun buildUi() {
        val root = NovaUi.root(this)
        // Header: a gradient card with the avatar, name and model.
        val header = NovaUi.row(this).apply {
            NovaUi.gradientHeader(this@AiActivity, this)
            setPadding(NovaUi.dp(this@AiActivity, 14), NovaUi.dp(this@AiActivity, 12),
                NovaUi.dp(this@AiActivity, 14), NovaUi.dp(this@AiActivity, 12))
        }
        avatar = AgentAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, 48), NovaUi.dp(this@AiActivity, 48)
            )
            applyCurrent(this@AiActivity)
            name = FeatureStore.aiName(this@AiActivity).ifBlank { "Strata" }
            val hex = FeatureStore.aiAvatarColor(this@AiActivity)
            if (hex.isNotBlank()) runCatching { accentColor = Color.parseColor(hex) }
            visibility = if (FeatureStore.avatarVisible(this@AiActivity)) View.VISIBLE else View.GONE
            setOnClickListener {
                jump()
                // Each tap gets a different line — a shuffled bag, reshuffled
                // when empty, so the same line never repeats back-to-back.
                state = AvatarState.RESPONDING
                postDelayed({
                    if (state == AvatarState.RESPONDING) state = AvatarState.IDLE
                }, RESPONDING_HOLD_MS)
                toast(nextAvatarTapLine())
            }
            setOnLongClickListener {
                showAvatarPicker()
                true
            }
        }
        header.addView(avatar)
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        nameLabel = TextView(this).apply {
            textSize = 19f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(android.graphics.Color.WHITE)
            // A long name ends with … instead of pushing the header apart.
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        modelLabel = TextView(this).apply {
            textSize = 12f
            setTextColor(0xCCFFFFFF.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        statusLabel = TextView(this).apply {
            text = "Ready"
            textSize = 11f
            setTextColor(0x99FFFFFF.toInt())
        }
        titles.addView(nameLabel); titles.addView(modelLabel); titles.addView(statusLabel)
        titles.setPadding(NovaUi.dp(this, 10), 0, 0, 0)
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val scrollActions = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(actions)
        }
        // Only the everyday three; everything else lives in one menu, so the
        // screen stays calm but no feature goes away.
        actions.addView(NovaUi.chip(this, "Chats", R.drawable.ic_menu_drawer_groups) { safeAction("Chats") { showChats() } })
        actions.addView(NovaUi.chip(this, "Providers", R.drawable.ic_menu_settings) { safeAction("Providers") { showProviders() } })
        // The Thinking panel, for agent tasks and plain chat alike: a live
        // timeline of what the assistant is doing, from the events it
        // already emits — no extra model calls.
        headerThinkingChip = NovaUi.chip(this, "Thinking", R.drawable.ic_feat_ai) {
            toggleThinkingPanel()
        }.apply {
            visibility = if (FeatureStore.agentThinkingEnabled(this@AiActivity)) View.VISIBLE else View.GONE
        }
        actions.addView(headerThinkingChip)
        actions.addView(NovaUi.chip(this, "More", R.drawable.ic_menu_settings) { showMoreMenu() })
        root.addView(scrollActions)

        inputMode = runCatching {
            InputMode.valueOf(FeatureStore.rawString(this, "ai_input_mode", "AUTO"))
        }.getOrDefault(InputMode.AUTO)
        // Segmented mode control: Auto / Chat / Agent, the active one lit.
        val modeRow = NovaUi.row(this).apply {
            setPadding(0, NovaUi.dp(this@AiActivity, 6), 0, NovaUi.dp(this@AiActivity, 2))
        }
        modeChips.clear()
        listOf(
            InputMode.AUTO to "Auto",
            InputMode.CHAT to "Chat",
            InputMode.AGENT to "Agent"
        ).forEach { (mode, label) ->
            val chip = NovaUi.chip(this, label) {
                inputMode = mode
                FeatureStore.setRawString(this@AiActivity, "ai_input_mode", mode.name)
                refreshMode()
                refreshHeader()
            }.apply { layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
            modeChips += mode to chip
            modeRow.addView(chip)
        }
        root.addView(modeRow)
        refreshMode()

        // Live agent panel
        livePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            NovaUi.cardBackground(this@AiActivity, this)
        }
        liveStatus = TextView(this).apply { textSize = 13f; setTextColor(NovaUi.primaryText(this@AiActivity)) }
        liveImage = ImageView(this).apply {
            adjustViewBounds = true
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 280)
            )
        }
        val liveRow = NovaUi.row(this)
        liveRow.addView(NovaUi.smallButton(this, "Hide") {
            liveImage.visibility = if (liveImage.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        })
        thinkingButton = NovaUi.smallButton(this, "Thinking") { toggleThinkingPanel() }.apply {
            visibility = if (FeatureStore.agentThinkingEnabled(this@AiActivity)) View.VISIBLE else View.GONE
        }
        liveRow.addView(thinkingButton)
        liveRow.addView(NovaUi.smallButton(this, "Stop") { stopAgentTask() })
        liveRow.addView(NovaUi.smallButton(this, "Minimize") {
            val shown = AgentOverlay.show(this, onStop = { AgentControl.stopRequested = true }) {}
            if (!shown) toast("Minimized panel needs Display over other apps; the live view stays here.")
            // The panel has its own Stop; the floating one steps aside.
            if (shown) AgentStopButton.hide()
        })
        val instructionInput = EditText(this).apply {
            hint = "New instruction while it works..."
            setSingleLine(true)
            setTextColor(NovaUi.primaryText(this@AiActivity))
        }
        liveRow.addView(instructionInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        liveRow.addView(NovaUi.iconButton(this, R.drawable.ic_nova_send, "Send instruction", primary = true) {
            val text = instructionInput.text.toString().trim()
            if (text.isNotBlank()) {
                instructionInput.text = null
                // Only a running agent has a queue: otherwise it starts now.
                if (agentJob?.isActive == true) {
                    AgentControl.nextInstruction = text
                    toast("Instruction queued for the agent.")
                } else {
                    runAgent(text)
                }
            }
        })
        confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setBackgroundResource(R.drawable.bg_nova_dialog)
            setPadding(NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 6),
                NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 6))
        }
        confirmLabelView = TextView(this).apply {
            textSize = 13f
            setTextColor(android.graphics.Color.WHITE)
        }
        confirmRow.addView(confirmLabelView, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        confirmRow.addView(NovaUi.smallButton(this, "Allow") {
            AgentControl.pendingConfirm?.complete(true)
        })
        confirmRow.addView(NovaUi.smallButton(this, "Don't allow") {
            AgentControl.pendingConfirm?.complete(false)
        })
        dotsView = TextView(this).apply {
            text = "● ● ●"
            textSize = 12f
            setTextColor(NovaUi.primaryText(this@AiActivity))
            visibility = View.GONE
            setPadding(0, 0, 0, NovaUi.dp(this@AiActivity, 4))
        }
        livePanel.addView(liveStatus); livePanel.addView(dotsView)
        livePanel.addView(confirmRow); livePanel.addView(liveImage); livePanel.addView(liveRow)
        // Added below, inside the messages scroll (not to the root first:
        // adding a child that already has a parent throws).

        // Temporary chat strip
        tempRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            NovaUi.cardBackground(this@AiActivity, this)
        }
        root.addView(tempRow)

        // Messages
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        messagesColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // The agent's live screen scrolls with the chat (past it, back to the
        // messages) instead of pinning the top of the screen.
        val messagesStack = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // The live panel is NOT pinned at the stack's top any more: it sits
        // inline in the messages, right after the instruction that started
        // it (see agentAnchorIndex), and stays there while the chat grows.
        messagesStack.addView(messagesColumn)
        // Three thick rolling dots while Strata thinks, in place of the old
        // plain "Thinking…" line.
        thinkingView = ThinkingDotsView(this).apply {
            visibility = View.GONE
            setPadding(
                NovaUi.dp(this@AiActivity, 52), NovaUi.dp(this@AiActivity, 6),
                0, NovaUi.dp(this@AiActivity, 10)
            )
        }
        messagesStack.addView(thinkingView)
        scroll.addView(messagesStack)
        messagesScroll = scroll
        // Scroll-to-bottom button: appears whenever the chat is scrolled
        // up away from the newest message.
        val messagesFrame = android.widget.FrameLayout(this)
        scroll.layoutParams = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        messagesFrame.addView(scroll)
        val toBottom = NovaUi.iconButton(this, R.drawable.ic_nova_down, "Go to the newest message",
            primary = true
        ) {
            scroll.fullScroll(View.FOCUS_DOWN)
        }.apply {
            visibility = View.GONE
            layoutParams = android.widget.FrameLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, 44), NovaUi.dp(this@AiActivity, 44),
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = NovaUi.dp(this@AiActivity, 14)
                bottomMargin = NovaUi.dp(this@AiActivity, 10)
            }
        }
        messagesFrame.addView(toBottom)
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            toBottom.visibility = if (scroll.canScrollVertically(1)) View.VISIBLE else View.GONE
        }
        // The Thinking panel: the agent's steps, live. Covers the chat
        // area when open; the composer (and Stop) stay reachable below it.
        buildThinkingPanel(messagesFrame)
        root.addView(messagesFrame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        modeLabel = TextView(this).apply {
            text = "Ask anything. Try \"remember ...\" or \"what do you remember\"."
            textSize = 12f
            setTextColor(NovaUi.secondaryText(this@AiActivity))
        }
        root.addView(modeLabel)

        // The composer: one rounded field with symbol buttons inside it —
        // attach (paperclip), voice (microphone, hideable in AI settings)
        // and send (arrow). No words, so the message gets the room.
        val inputRow = NovaUi.row(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = getDrawable(R.drawable.bg_search_card)
            setPadding(NovaUi.dp(this@AiActivity, 4), NovaUi.dp(this@AiActivity, 4),
                NovaUi.dp(this@AiActivity, 4), NovaUi.dp(this@AiActivity, 4))
            // A soft lift off the page, the way the floating composers do.
            elevation = NovaUi.dp(this@AiActivity, 3).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = NovaUi.dp(this@AiActivity, 8)
                marginStart = NovaUi.dp(this@AiActivity, 2)
                marginEnd = NovaUi.dp(this@AiActivity, 2)
            }
        }
        val hintName = FeatureStore.aiName(this).ifBlank { "Strata" }
        input = EditText(this).apply {
            hint = if (agentMode) "Tell the agent what to do..." else "Message $hintName..."
            setSingleLine(true)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setHintTextColor(NovaUi.secondaryText(this@AiActivity))
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(NovaUi.dp(this@AiActivity, 8), NovaUi.dp(this@AiActivity, 8), NovaUi.dp(this@AiActivity, 4), NovaUi.dp(this@AiActivity, 8))
        }
        attachRow = NovaUi.row(this).apply { visibility = View.GONE }
        root.addView(attachRow)
        voiceBar = NovaUi.row(this).apply {
            visibility = View.GONE
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(NovaUi.dp(this@AiActivity, 14), NovaUi.dp(this@AiActivity, 6),
                NovaUi.dp(this@AiActivity, 14), NovaUi.dp(this@AiActivity, 6))
        }
        voiceWave = VoiceWaveView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, 120), NovaUi.dp(this@AiActivity, 36)
            )
        }
        voiceBar.addView(voiceWave)
        voiceTranscript = TextView(this).apply {
            textSize = 13f
            setTextColor(NovaUi.primaryText(this@AiActivity))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        voiceBar.addView(voiceTranscript, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ).apply { marginStart = NovaUi.dp(this@AiActivity, 10) })
        root.addView(voiceBar)
        inputRow.addView(NovaUi.iconButton(this, R.drawable.ic_nova_attach, "Attach a file") {
            safeAction("Attach") { pickAttachment() }
        })
        voiceButton = NovaUi.iconButton(this, R.drawable.ic_mic, "Hold to talk",
            primary = false
        ) {
            safeAction("Voice") { startVoiceTyping() }
        }.apply {
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        beginVoicePress()
                        true
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        endVoicePress()
                        true
                    }
                    else -> false
                }
            }
        }
        inputRow.addView(voiceButton)
        inputRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(NovaUi.iconButton(this, R.drawable.ic_nova_send, "Send", primary = true) {
            safeAction("Send") {
                if (voiceActive()) {
                    sendAfterVoice = true
                    endVoicePress()
                } else {
                    sendText(input.text.toString())
                }
            }
        })
        // Stop, shown in place of Send while a reply is being generated: it
        // cancels the response wherever it is (chat or a live lookup).
        chatStopButton = NovaUi.iconButton(this, R.drawable.ic_nova_stop, "Stop", primary = true
        ) {
            safeAction("Stop") { stopResponse() }
        }.apply { visibility = View.GONE }
        inputRow.addView(chatStopButton)
        applyVoiceButtonVisibility()
        // Pinned stop for a running agent task, visible only while it runs.
        stopTaskButton = NovaUi.button(this, "■  Stop task") { stopAgentTask() }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
        }
        root.addView(stopTaskButton)
        root.addView(inputRow)
        setContentView(root)
        refreshHeader()
    }

    private var messagesScroll: ScrollView? = null

    private fun refreshHeader() {
        val name = FeatureStore.aiName(this).ifBlank { "Strata" }
        avatar.applyCurrent(this)
        avatar.visibility = if (FeatureStore.avatarVisible(this)) View.VISIBLE else View.GONE
        avatar.name = name
        val hex = FeatureStore.aiAvatarColor(this)
        if (hex.isNotBlank()) runCatching { avatar.accentColor = Color.parseColor(hex) }
        nameLabel.text = name
        nameLabel.setTextColor(android.graphics.Color.WHITE)
        modelLabel.text = AiEngine.modelLabel(this)
        modelLabel.setTextColor(0xCCFFFFFF.toInt())
        if (::input.isInitialized) {
            input.hint = if (agentMode) "Tell the agent what to do..." else "Message $name..."
        }
        refreshTempRow()
    }

    // Picks a live model for the current provider when none is saved yet:
    // on first open, after switching providers, or after adding a key. The
    // choice happens in the background; the fallback in AiClient covers the
    // meantime, and the header updates once the list arrives.
    private fun ensureLiveModel() {
        val context = this
        lifecycleScope.launch(Dispatchers.IO) {
            if (FeatureStore.model(context).isNotBlank()) return@launch
            val provider = AiProvider.of(FeatureStore.providerId(context))
            val key = FeatureStore.apiKey(context, provider.name)
            val models = AiClient.fetchModels(context, provider, key).getOrNull().orEmpty()
            // Gemini: the first FREE-tier model, not just the first
            // listed — the API's order happily puts paid-only models
            // first, and a free key picked onto one is refused (429).
            val first = if (provider == AiProvider.GEMINI) {
                models.firstOrNull { AiClient.geminiTier(it) == ModelTier.FREE }
                    ?: models.firstOrNull()
            } else {
                models.firstOrNull()
            } ?: return@launch
            // The user may have picked one while the fetch was in flight.
            if (FeatureStore.model(context).isNotBlank()) return@launch
            FeatureStore.setModel(context, first)
            withContext(Dispatchers.Main) {
                if (!isFinishing && ::modelLabel.isInitialized) refreshHeader()
            }
        }
    }

    private fun applyVoiceButtonVisibility() {
        voiceButton?.visibility =
            if (FeatureStore.hideAiVoiceButton(this)) View.GONE else View.VISIBLE
    }

    private fun currentMessages(): List<FeatureStore.ChatMsg> =
        tempChat?.messages ?: FeatureStore.chats(this).firstOrNull { it.id == chatId }?.messages.orEmpty()

    // A render failure must never take the chat down: it leaves the last
    // good list up and says so in a toast instead of crashing.
    private fun refreshMessages() {
        if (!::messagesColumn.isInitialized) return
        runCatching { refreshMessagesNow() }.onFailure { error ->
            com.supernova.launcher.Diagnostics.caught("render the chat", error)
            runCatching {
                toast("The chat list had a problem: ${error.message ?: "unknown error"}")
            }
        }
    }

    private fun timeLabel(ts: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(ts))

    private fun smallAvatar(): View {
        // Avatar visibility off: an empty spacer keeps the row layout (the
        // name above the bubble still shows who is speaking).
        if (!FeatureStore.avatarVisible(this)) {
            return View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1)
            }
        }
        return AgentAvatarView(this).apply {
            animate = false
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, 36), NovaUi.dp(this@AiActivity, 36)
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 4); rightMargin = NovaUi.dp(this@AiActivity, 8) }
            applyCurrent(this@AiActivity)
            name = FeatureStore.aiName(this@AiActivity).ifBlank { "Strata" }
            val hex = FeatureStore.aiAvatarColor(this@AiActivity)
            if (hex.isNotBlank()) runCatching { accentColor = Color.parseColor(hex) }
        }
    }

    private fun refreshMessagesNow() {
        messagesColumn.removeAllViews()
        val msgs = currentMessages()
        if (msgs.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 36),
                    NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 12))
            }
            if (FeatureStore.avatarVisible(this@AiActivity)) {
                val face = AgentAvatarView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        NovaUi.dp(this@AiActivity, 80), NovaUi.dp(this@AiActivity, 80)
                    )
                    applyCurrent(this@AiActivity)
                    name = FeatureStore.aiName(this@AiActivity).ifBlank { "Strata" }
                    val hex = FeatureStore.aiAvatarColor(this@AiActivity)
                    if (hex.isNotBlank()) runCatching { accentColor = Color.parseColor(hex) }
                }
                empty.addView(face)
            }
            empty.addView(NovaUi.title(this,
                "How can I help?", 22f).apply {
                gravity = android.view.Gravity.CENTER
                setPadding(0, NovaUi.dp(this@AiActivity, 12), 0, 0)
            })
            empty.addView(NovaUi.body(this,
                "I am ${FeatureStore.aiName(this).ifBlank { "Strata" }}. Ask me anything, or switch to Agent mode " +
                    "and I will use the phone for you — live on screen, with a stop button.", 14f).apply {
                gravity = android.view.Gravity.CENTER
            })
            listOf(
                "Organize my apps into categories",
                "What is the weather today?",
                "Create a folder for my social apps",
                "Show me photos of mountains at sunset",
                "Remind me to stretch in an hour"
            ).forEach { suggestion ->
                val card = TextView(this).apply {
                    text = suggestion
                    textSize = 14f
                    setTextColor(NovaUi.primaryText(this@AiActivity))
                    background = getDrawable(R.drawable.bg_nova_chip)
                    setPadding(NovaUi.dp(this@AiActivity, 16), NovaUi.dp(this@AiActivity, 12),
                        NovaUi.dp(this@AiActivity, 16), NovaUi.dp(this@AiActivity, 12))
                    isClickable = true
                    setOnClickListener {
                        input.setText(suggestion)
                        sendText(suggestion)
                    }
                }
                empty.addView(card, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = NovaUi.dp(this@AiActivity, 8)
                    leftMargin = NovaUi.dp(this@AiActivity, 24)
                    rightMargin = NovaUi.dp(this@AiActivity, 24)
                })
            }
            messagesColumn.addView(empty)
            // No messages to anchor to (e.g. a screenshot on a fresh chat):
            // the panel still belongs at the end of the empty state.
            if (::livePanel.isInitialized) messagesColumn.addView(livePanel)
        }
        msgs.forEachIndexed { index, msg ->
            val mine = msg.role == "user"
            // Hold any message (mine or Strata's) for Copy / Select text /
            // Edit / Delete — there is no button under the message.
            val hold: () -> Unit = { showMessageMenu(index, msg) }
            if (mine) {
                val column = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = android.view.Gravity.END
                    setPadding(NovaUi.dp(this@AiActivity, 6), NovaUi.dp(this@AiActivity, 5),
                        NovaUi.dp(this@AiActivity, 6), NovaUi.dp(this@AiActivity, 5))
                    setOnLongClickListener { hold(); true }
                }
                val bubble = TextView(this).apply {
                    text = msg.text
                    textSize = 15f
                    setTextColor(android.graphics.Color.WHITE)
                    setLineSpacing(0f, MSG_LINE_SPACING)
                    setBackgroundResource(R.drawable.bg_nova_bubble_user)
                }
                val widthPixels = resources.displayMetrics.widthPixels
                val params = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { width = (widthPixels * 0.82f).toInt() }
                bubble.setOnLongClickListener { hold(); true }
                column.addView(bubble, params)
                column.addView(NovaUi.body(this, timeLabel(msg.ts), 10f).apply {
                    setPadding(0, NovaUi.dp(this@AiActivity, 2), NovaUi.dp(this@AiActivity, 4), 0)
                })
                messagesColumn.addView(column)
            } else {
                // Assistant turn: small avatar at the left, name above the
                // formatted bubble, time below. Replies are formatted:
                // code blocks, bold, embedded pictures, file links, and
                // tappable choices from a numbered list.
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.TOP
                    setPadding(NovaUi.dp(this@AiActivity, 6), NovaUi.dp(this@AiActivity, 6),
                        NovaUi.dp(this@AiActivity, 6), NovaUi.dp(this@AiActivity, 6))
                    setOnLongClickListener { hold(); true }
                }
                row.addView(smallAvatar())
                val content = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setOnLongClickListener { hold(); true }
                }
                content.addView(NovaUi.body(this,
                    FeatureStore.aiName(this).ifBlank { "Strata" }, 12f, NovaUi.primaryText(this)))
                row.addView(content, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                // DiceBear designs in this reply (AVATAR_JSON lines, one per
                // option asked for): the lines are not read aloud; their
                // preview cards are.
                val avatarConfigs = avatarConfigsFromText(msg.text)
                addFormattedMessage(content, stripAvatarMarker(msg.text), widthFraction = 0.78f, onLongPress = hold)
                avatarConfigs.forEach { config -> addAvatarCard(content, config) }
                chartConfigsFromText(msg.text).forEach { chart -> addChartCard(content, chart) }
                // The media system's cards under their reply: a playable
                // audio/video card, an APK with its two actions, a wallpaper,
                // the phone's controls, local files and contacts, or a
                // utility (weather, recipe, currency/math, QR).
                mediaCardsFromText(msg.text).forEach { card -> addMediaCard(content, card) }
                val timeRow = NovaUi.row(this)
                timeRow.addView(NovaUi.body(this, timeLabel(msg.ts), 10f).apply {
                    setPadding(NovaUi.dp(this@AiActivity, 4), NovaUi.dp(this@AiActivity, 2), 0, 0)
                })
                if (msg.role == "assistant") {
                    timeRow.addView(
                        NovaUi.iconButton(this, R.drawable.ic_listen, "Listen") {
                            speakAloud(msg.text)
                        }.apply {
                            val listenPx = NovaUi.dp(this@AiActivity, LISTEN_BUTTON_DP)
                            layoutParams = LinearLayout.LayoutParams(listenPx, listenPx)
                                .apply { marginStart = NovaUi.dp(this@AiActivity, 6) }
                        }
                    )
                }
                content.addView(timeRow)
                messagesColumn.addView(row)
            }
            // The agent's live panel, right after the instruction that
            // started it. Rebuilt here every refresh, so it stays anchored
            // in the transcript while later messages pile up below it.
            if (index == agentAnchorIndex && ::livePanel.isInitialized) {
                messagesColumn.addView(livePanel)
            }
        }
        // A stream still running: this rebuild just removed its bubble with
        // every other view, so put it back at the end with the text so far.
        if (liveBubbleActive && livePartialLatest.isNotBlank()) {
            ensureLiveBubbleView()
        }
        // Scroll after layout, not just after a post: the rebuild has just
        // swapped every child, and scrolling against the pre-layout height
        // stranded the newest bubble below the fold until the next refresh.
        messagesColumn.doOnLayout {
            if (agentRunning) scrollAgentPanelIntoView()
            else messagesScroll?.fullScroll(View.FOCUS_DOWN)
        }
    }

    // Store the message list (temporary chat or the saved chat) as-is.
    private fun saveMessages(messages: List<FeatureStore.ChatMsg>) {
        val temp = tempChat
        if (temp != null) {
            tempChat = temp.copy(messages = messages)
            return
        }
        val chat = FeatureStore.chats(this).firstOrNull { it.id == chatId } ?: FeatureStore.mainChat(this)
        FeatureStore.putChat(this, chat.copy(messages = messages))
    }

    // Hold a message: Copy, Select text (choose the words), Edit, Delete.
    // Editing my own message re-asks (Strata answers the edit); editing
    // Strata's answer just changes that answer, with no reply.
    private fun showMessageMenu(index: Int, msg: FeatureStore.ChatMsg) {
        val mine = msg.role == "user"
        val items = if (mine) {
            listOf("Copy", "Select text", "Edit", "Delete")
        } else {
            listOf("Listen", "Copy", "Select text", "Edit", "Delete")
        }
        NovaUi.menu(
            this,
            if (mine) "Your message" else "Strata's message",
            items
        ) { which ->
            when (items[which]) {
                "Listen" -> speakAloud(msg.text)
                "Copy" -> copyText(msg.text)
                "Select text" -> showSelectableText(msg.text)
                "Edit" -> editMessage(index, msg)
                else -> {
                    val msgs = currentMessages().toMutableList()
                    if (index in msgs.indices) {
                        msgs.removeAt(index)
                        saveMessages(msgs)
                        refreshMessages()
                        toast("Message deleted.")
                    }
                }
            }
        }
    }

    // Reads a message aloud (the Listen menu item and the speaker button);
    // says so plainly when this phone has no voice engine.
    private fun speakAloud(text: String) {
        val clean = stripAvatarMarker(text)
        if (!Speaker.speak(this, clean)) {
            toast("No text-to-speech voice on this phone.")
        }
    }

    private fun maybeAutoSpeak(answer: String) {
        if (FeatureStore.rawFlag(this, "ai_auto_speak")) {
            Speaker.speak(this, stripAvatarMarker(answer))
        }
    }

    private fun showSelectableText(text: String) {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this, "Select the text you want, then copy it.", 13f))
        val view = android.widget.TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setTextIsSelectable(true)
            setPadding(NovaUi.dp(this@AiActivity, 4), NovaUi.dp(this@AiActivity, 8),
                NovaUi.dp(this@AiActivity, 4), NovaUi.dp(this@AiActivity, 8))
        }
        column.addView(view)
        dialog("Select text", column)
    }

    private fun editMessage(index: Int, msg: FeatureStore.ChatMsg) {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val field = NovaUi.input(this, if (msg.role == "user") "Your message" else "Strata's answer").apply {
            setText(msg.text)
            setSelection(msg.text.length)
        }
        column.addView(field)
        var dlg: android.app.Dialog? = null
        column.addView(NovaUi.button(this, "Save") {
            val edited = field.text?.toString().orEmpty().trim()
            if (edited.isBlank()) {
                toast("The message is empty.")
                return@button
            }
            dlg?.dismiss()
            val msgs = currentMessages()
            if (index !in msgs.indices) return@button
            if (msg.role == "user") {
                // My message edited: everything after it goes, and Strata
                // answers the edit as the next message.
                val before = msgs.take(index)
                saveMessages(before)
                refreshMessages()
                val temp = tempChat
                if (temp != null) {
                    tempChat = temp.copy(
                        messages = before + FeatureStore.ChatMsg("user", edited)
                    )
                    refreshMessages()
                    lifecycleScope.launch(Dispatchers.IO) {
                        val result = AiEngine.reply(
                            this@AiActivity, before, edited,
                            useMemory = tempPersonalized, saveMemory = false
                        )
                        val answer = result.getOrElse { "I could not answer that. ${it.message ?: ""}" }
                        withContext(Dispatchers.Main) {
                            val cur = tempChat ?: return@withContext
                            tempChat = cur.copy(
                                messages = cur.messages + FeatureStore.ChatMsg("assistant", answer)
                            )
                            refreshMessages()
                        }
                    }
                } else {
                    AiEngine.sendChatMessage(this, chatId, edited, useMemory = true, saveMemory = true) {
                        runOnUiThread { refreshMessages(); maybeNameChat(chatId) }
                    }
                    refreshMessages()
                }
            } else {
                // Strata's answer edited: change it in place, no reply.
                val updated = msgs.toMutableList().apply {
                    this[index] = FeatureStore.ChatMsg("assistant", edited)
                }
                saveMessages(updated)
                refreshMessages()
                toast("Answer updated.")
            }
        })
        dlg = NovaUi.dialog(this, "Edit message", column)
    }

    // -- Sending --------------------------------------------------------------

    private fun refreshAttachRow() {
        if (!::attachRow.isInitialized) return
        attachRow.removeAllViews()
        val att = pendingAttachment
        if (att == null) {
            attachRow.visibility = View.GONE
            return
        }
        attachRow.visibility = View.VISIBLE
        // The chip names the file and shows where it came from: its
        // content:// URI, so a conversion ask ("turn this into audio")
        // names exactly the file that will be converted on the device.
        val chipText = "Attached: ${att.name}" +
            if (att.uri.isBlank()) "" else "\n${att.uri}"
        attachRow.addView(NovaUi.body(this, chipText, 13f, NovaUi.primaryText(this)),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        attachRow.addView(NovaUi.smallButton(this, "Remove") {
            pendingAttachment = null
            refreshAttachRow()
        })
    }

    private val pickDocument = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val att = runCatching { readAttachment(uri) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (att == null) {
                    toast("That file is too big (over 8 MB) or could not be read.")
                } else {
                    pendingAttachment = att
                    refreshAttachRow()
                    toast("Attached ${att.name}.")
                }
            }
        }
    }

    private fun pickAttachment() {
        pickDocument.launch(arrayOf("*/*"))
    }

    // Voice-to-text for the message field: speech in, text in the box. The
    // way listening works (system recognizer, on-device, or recording) is
    // one shared setting (VoiceInput): Automatic tries in that order and
    // keeps whichever works as the new default.
    private val voicePermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) beginVoice() else toast("Microphone permission denied — voice typing needs it.")
    }

    private val voiceInput = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK) return@registerForActivityResult
        val spoken = result.data
            ?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull().orEmpty()
        mergeSpoken(spoken)
    }

    private fun voiceActive(): Boolean =
        voiceSession != null || com.supernova.launcher.ui.VoiceInput.isRecording

    private fun showVoiceBar() {
        if (::voiceBar.isInitialized) {
            voiceWave.clear()
            voiceTranscript.text = ""
            voiceBar.visibility = View.VISIBLE
        }
    }

    private fun hideVoiceBar() {
        levelPoller?.let { voiceHandler.removeCallbacks(it) }
        levelPoller = null
        if (::voiceBar.isInitialized) voiceBar.visibility = View.GONE
    }

    // Finger down on the mic: start listening/recording with the waveform
    // and live transcript showing. Finger up (or Send) finishes it.
    private fun beginVoicePress() {
        if (voiceActive()) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            voicePermission.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        val plan = com.supernova.launcher.ui.VoiceInput.plan(this)
        activeVoicePlan = plan
        when (plan) {
            com.supernova.launcher.ui.VoiceInput.Plan.RECOGNIZER -> launchSpeech()
            com.supernova.launcher.ui.VoiceInput.Plan.ON_DEVICE -> startOnDevicePress()
            com.supernova.launcher.ui.VoiceInput.Plan.RECORD -> startRecordPress()
        }
    }

    private fun startOnDevicePress() {
        showVoiceBar()
        voiceSession = com.supernova.launcher.ui.VoiceInput.listenOnDevice(
            this,
            onText = { spoken ->
                voiceSession = null
                activeVoicePlan = null
                hideVoiceBar()
                mergeSpoken(spoken)
                if (sendAfterVoice) {
                    sendAfterVoice = false
                    sendText(input.text.toString())
                }
            },
            onPartial = { partial ->
                if (::voiceTranscript.isInitialized) voiceTranscript.text = partial
            },
            onLevel = { level ->
                if (::voiceWave.isInitialized) voiceWave.pushLevel(level)
            },
            onError = {
                voiceSession = null
                hideVoiceBar()
                fallbackVoice()
            }
        )
        if (voiceSession == null && activeVoicePlan != null) {
            // listenOnDevice already reported the error (and fallback ran).
            activeVoicePlan = null
        }
    }

    private fun startRecordPress() {
        if (com.supernova.launcher.ui.VoiceInput.startRecord(this)) {
            showVoiceBar()
            if (::voiceTranscript.isInitialized) {
                voiceTranscript.text = "Recording…"
            }
            startLevelPoller()
        } else {
            activeVoicePlan = null
            toast("Couldn't start recording.")
        }
    }

    private fun startLevelPoller() {
        levelPoller?.let { voiceHandler.removeCallbacks(it) }
        val poller = object : Runnable {
            override fun run() {
                if (!com.supernova.launcher.ui.VoiceInput.isRecording) return
                if (::voiceWave.isInitialized) {
                    voiceWave.pushLevel(com.supernova.launcher.ui.VoiceInput.currentLevel())
                }
                voiceHandler.postDelayed(this, LEVEL_POLL_MS)
            }
        }
        levelPoller = poller
        voiceHandler.postDelayed(poller, LEVEL_POLL_MS)
    }

    // Finger up (or Send while talking): finish the press. Recognizer-intent
    // mode already handed the mic to the system UI; nothing to stop.
    private fun endVoicePress() {
        when (activeVoicePlan) {
            com.supernova.launcher.ui.VoiceInput.Plan.ON_DEVICE -> {
                voiceSession?.stop()
            }
            com.supernova.launcher.ui.VoiceInput.Plan.RECORD -> {
                val file = com.supernova.launcher.ui.VoiceInput.stopRecord()
                levelPoller?.let { voiceHandler.removeCallbacks(it) }
                levelPoller = null
                hideVoiceBar()
                activeVoicePlan = null
                if (file != null) attachRecording(file)
                if (sendAfterVoice) {
                    sendAfterVoice = false
                    sendText(input.text.toString())
                }
            }
            else -> {
                activeVoicePlan = null
            }
        }
    }

    private fun startVoiceTyping() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            beginVoice()
        } else {
            voicePermission.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }

    // Tap/click entry (permission already handled by the caller): the same
    // press lifecycle the touch hold uses.
    private fun beginVoice() {
        beginVoicePress()
    }

    // The recognizer intent couldn't even be launched (no app handles it on
    // this phone): switch to the next way that works and make it the
    // default, so the next tap goes straight there.
    private fun fallbackVoice() {
        val next = if (com.supernova.launcher.ui.VoiceInput.onDeviceAvailable(this)) {
            com.supernova.launcher.ui.VoiceInput.setMode(
                this, com.supernova.launcher.ui.VoiceInput.MODE_ON_DEVICE
            )
            com.supernova.launcher.ui.VoiceInput.Plan.ON_DEVICE
        } else {
            com.supernova.launcher.ui.VoiceInput.setMode(
                this, com.supernova.launcher.ui.VoiceInput.MODE_RECORD
            )
            com.supernova.launcher.ui.VoiceInput.Plan.RECORD
        }
        toast(
            if (next == com.supernova.launcher.ui.VoiceInput.Plan.ON_DEVICE) {
                "System voice typing isn't available — switched to on-device speech (now the default)."
            } else {
                "No voice typing on this phone — switched to recording (now the default)."
            }
        )
        when (next) {
            com.supernova.launcher.ui.VoiceInput.Plan.ON_DEVICE -> listenOnDeviceVoice()
            else -> toggleRecordChat()
        }
    }

    private fun listenOnDeviceVoice() {
        com.supernova.launcher.ui.VoiceInput.listenOnDevice(
            this,
            onText = { spoken -> mergeSpoken(spoken) },
            onError = { fallbackVoice() }
        )
    }

    private fun toggleRecordChat() {
        val started = com.supernova.launcher.ui.VoiceInput.toggleRecord(this) { file ->
            attachRecording(file)
        }
        if (started) {
            toast(
                if (com.supernova.launcher.ui.VoiceInput.isRecording) {
                    "Recording… tap the mic again to stop."
                } else {
                    "Recording stopped."
                }
            )
        } else {
            toast("Couldn't start recording.")
        }
    }

    private fun attachRecording(file: java.io.File) {
        val bytes = file.readBytes()
        val encoded = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        pendingAttachment = AiAttachment(
            name = file.name,
            mime = "audio/mp4",
            imageBase64 = encoded,
            sizeBytes = bytes.size.toLong(),
            uri = android.net.Uri.fromFile(file).toString(),
            localPath = file.absolutePath
        )
        refreshAttachRow()
        toast("Voice message attached — send when ready.")
    }

    private fun mergeSpoken(spoken: String) {
        if (spoken.isBlank()) return
        val existing = input.text?.toString().orEmpty()
        val merged = if (existing.isBlank()) spoken else existing.trimEnd() + " " + spoken
        input.setText(merged)
        input.setSelection(merged.length)
    }

    private fun launchSpeech() {
        runCatching { voiceInput.launch(com.supernova.launcher.ui.VoiceInput.recognizerIntent()) }
            .onFailure { fallbackVoice() }
    }

    // Reads the picked file: images are shrunk to a sane size and encoded,
    // text-like files ride along as text, anything else is named only.
    // Media (video, audio, image) is also staged into the cache as it is
    // picked — streamed, never held whole — so the on-device converter
    // can convert a file the model itself never has to carry (and one
    // larger than the model's own limit).
    @Suppress("MagicNumber", "ReturnCount", "CyclomaticComplexMethod", "LongMethod")
    private fun readAttachment(uri: android.net.Uri): AiAttachment? {
        val cr = contentResolver
        val name = runCatching {
            cr.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: "file"
        val size = runCatching {
            cr.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        }.getOrNull() ?: 0L
        val mime = cr.getType(uri).orEmpty()
        val ext = name.substringAfterLast('.', "").lowercase()
        val isMedia = mime.startsWith("video/") || mime.startsWith("audio/") ||
            mime.startsWith("image/") || ext in MEDIA_EXTS
        // Over the model's carry limit: media is still attachable (the
        // converter stages it by streaming, below); anything else keeps
        // the old too-big refusal.
        if (size > ATTACH_MAX_MODEL_BYTES) {
            if (!isMedia) return null
            val staged = stageMediaStream(uri, name) ?: return null
            return AiAttachment(
                name, mime.ifBlank { "application/octet-stream" },
                sizeBytes = size, uri = uri.toString(), localPath = staged.absolutePath
            )
        }
        val bytes = cr.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val isText = mime.startsWith("text/") || ext in setOf(
            "txt", "md", "json", "xml", "csv", "log", "kt", "java", "html", "ini", "yml", "yaml", "srt", "vtt"
        )
        // Documents the model can actually read: PDFs become page pictures,
        // DOCX/ODT become their text.
        val isPdf = mime == "application/pdf" || ext == "pdf"
        if (isPdf) {
            val pages = runCatching { pdfPageImages(uri, bytes) }.getOrDefault(emptyList())
            if (pages.isNotEmpty()) {
                return AiAttachment(
                    name, "image/jpeg",
                    imageBase64 = pages.first(),
                    textContent = "[Attached PDF: $name — ${pages.size} page(s) shown as pictures.]",
                    sizeBytes = size,
                    extraImages = pages.drop(1).map { "image/jpeg" to it },
                    uri = uri.toString()
                )
            }
        }
        val docText = when (ext) {
            "docx" -> decompressXmlText(bytes, "word/document.xml")
            "odt" -> decompressXmlText(bytes, "content.xml")
            else -> null
        }
        if (!docText.isNullOrBlank()) {
            return AiAttachment(
                name, "text/plain", textContent = docText.take(20_000),
                sizeBytes = size, uri = uri.toString()
            )
        }
        return when {
            mime.startsWith("image/") -> {
                val bitmap = NovaMedia.decodeSampledBytes(bytes, 1568) ?: return null
                val scaled = scaleToFit(bitmap, 1568)
                val out = java.io.ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                if (scaled !== bitmap) scaled.recycle()
                bitmap.recycle()
                AiAttachment(name, "image/jpeg",
                    android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP),
                    sizeBytes = size, uri = uri.toString(),
                    localPath = stageMediaBytes(bytes, name)?.absolutePath ?: "")
            }
            isText -> AiAttachment(name, mime.ifBlank { "text/plain" },
                textContent = bytes.decodeToString().take(20_000), sizeBytes = size,
                uri = uri.toString())
            else -> AiAttachment(
                name, mime.ifBlank { "application/octet-stream" },
                sizeBytes = size, uri = uri.toString(),
                localPath = if (isMedia) stageMediaBytes(bytes, name)?.absolutePath ?: "" else ""
            )
        }
    }

    // A picked media file into the converter's staging cache: from the
    // bytes already read (small files) or streamed straight through
    // (large ones). Null when the copy could not be made.
    private fun stageMediaBytes(bytes: ByteArray, name: String): java.io.File? = runCatching {
        val file = java.io.File(
            com.supernova.launcher.features.media.MediaConverter.sourceDir(this), safeStagedName(name)
        )
        file.outputStream().use { it.write(bytes) }
        file
    }.getOrNull()

    private fun stageMediaStream(uri: android.net.Uri, name: String): java.io.File? = runCatching {
        val file = java.io.File(
            com.supernova.launcher.features.media.MediaConverter.sourceDir(this), safeStagedName(name)
        )
        val copied = contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { out -> input.copyTo(out) }
        } ?: 0L
        if (copied == 0L) {
            file.delete()
            return null
        }
        file
    }.getOrNull()

    private fun safeStagedName(name: String): String {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return safe.ifBlank { "attachment" }
    }

    // A PDF's first pages as JPEG pictures (the model sees documents).
    private fun pdfPageImages(uri: android.net.Uri, bytes: ByteArray): List<String> {
        val fd = contentResolver.openFileDescriptor(uri, "r") ?: return emptyList()
        val renderer = android.graphics.pdf.PdfRenderer(fd)
        val pages = mutableListOf<String>()
        try {
            val count = minOf(renderer.pageCount, 3)
            for (i in 0 until count) {
                val page = renderer.openPage(i)
                try {
                    val scale = 1000f / page.width.coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(
                        (page.width * scale).toInt().coerceAtLeast(1),
                        (page.height * scale).toInt().coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888
                    )
                    bmp.eraseColor(android.graphics.Color.WHITE)
                    page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val out = java.io.ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                    bmp.recycle()
                    pages += android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
                } finally {
                    page.close()
                }
            }
        } finally {
            renderer.close()
            fd.close()
        }
        return pages
    }

    // DOCX/ODT text: unzip the XML part and strip its tags.
    private fun decompressXmlText(bytes: ByteArray, entry: String): String? = runCatching {
        val zip = java.util.zip.ZipInputStream(bytes.inputStream())
        var found: String? = null
        var item = zip.nextEntry
        while (item != null && found == null) {
            if (item.name == entry) {
                val xml = zip.readBytes().decodeToString()
                found = xml
                    .replace(Regex("</w:p>|</text:p>|</text:h>"), "\n")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&apos;", "'")
                    .replace(Regex("[ \\t]+"), " ")
                    .trim()
            }
            item = zip.nextEntry
        }
        zip.close()
        found?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun scaleToFit(source: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= maxEdge) return source
        val scale = maxEdge.toFloat() / longest
        return Bitmap.createScaledBitmap(
            source,
            (source.width * scale).toInt().coerceAtLeast(1),
            (source.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    // An assistant reply, rendered: markdown fences become code blocks,
    // **bold** and # headings get their style, pictures the AI embeds
    // (markdown images or bare image links) show inline, file links get a
    // Save chip, and a trailing numbered list becomes choice chips that send
    // the choice as the next message. Holding the bubble offers Copy,
    // Select text, Edit and Delete.
    private fun addFormattedMessage(
        column: LinearLayout,
        text: String,
        widthFraction: Float = 0.88f,
        onLongPress: (() -> Unit)? = null
    ) {
        val widthPixels = resources.displayMetrics.widthPixels
        val params = LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { width = (widthPixels * widthFraction).toInt() }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_nova_bubble_ai)
            setPadding(NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 10),
                NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 10))
        }
        val parts = text.split("```")
        parts.forEachIndexed { index, part ->
            if (index % 2 == 1) {
                val codeLines = part.trim().lines()
                val code = if (codeLines.size > 1 &&
                    codeLines.first().all { it.isLetterOrDigit() || it in "_+-" }
                ) {
                    codeLines.drop(1).joinToString("\n")
                } else {
                    codeLines.joinToString("\n")
                }
                val codeView = TextView(this).apply {
                    // Colour-coded by default (AI settings turns it off): a
                    // light general-purpose highlighter over the raw text.
                    this.text = if (FeatureStore.codeHighlighting(this@AiActivity)) {
                        highlightCode(code)
                    } else {
                        code
                    }
                    textSize = 12.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(android.graphics.Color.WHITE)
                    setBackgroundColor(0x66000000)
                    setPadding(NovaUi.dp(this@AiActivity, 8), NovaUi.dp(this@AiActivity, 6),
                        NovaUi.dp(this@AiActivity, 8), NovaUi.dp(this@AiActivity, 6))
                    setTextIsSelectable(true)
                }
                bubble.addView(codeView)
                // Code the AI wrote as a web page can be tried right here:
                // a Preview button opens it in a WebView dialog.
                if (looksLikeHtml(code)) {
                    bubble.addView(NovaUi.smallButton(this, "Preview") {
                        showHtmlPreview(code)
                    })
                }
            } else if (part.isNotBlank()) {
                addTextWithImages(bubble, part.trim())
            }
        }
        onLongPress?.let { handler ->
            bubble.setOnLongClickListener { handler(); true }
        }
        column.addView(bubble, params)

        val saves = fileUrls(text).filter { !isImageUrl(it) }.take(3)
        if (saves.isNotEmpty()) {
            val actions = NovaUi.row(this)
            saves.forEach { url ->
                actions.addView(NovaUi.smallButton(this, "Save file") { saveFileUrl(url) })
            }
            column.addView(actions)
        }

        val choices = trailingChoices(text)
        if (choices.isNotEmpty()) {
            val choiceRow = NovaUi.row(this)
            val scroll = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(choiceRow)
            }
            choices.forEach { choice ->
                choiceRow.addView(NovaUi.chip(this, choice) { sendText(choice) })
            }
            column.addView(scroll)
        }
    }

    // A code block that is a web page (or a page fragment): worth a
    // Preview button so the user can try it without leaving the chat.
    private fun looksLikeHtml(code: String): Boolean {
        val lower = code.trim().lowercase()
        if (!lower.startsWith("<") || !lower.contains(">")) return false
        return HTML_MARKERS.any { it in lower }
    }

    // A light, general-purpose code colouring: comments, strings, numbers and
    // a broad keyword list across the common languages, in one non-overlapping
    // pass (so a keyword inside a string or comment keeps the string/comment
    // colour). Purely cosmetic — the text itself is untouched.
    private fun highlightCode(code: String): CharSequence {
        val span = android.text.SpannableStringBuilder(code)
        CODE_TOKEN.findAll(code).forEach { m ->
            val color = when {
                m.groups["comment"] != null -> CODE_C_COMMENT
                m.groups["string"] != null -> CODE_C_STRING
                m.groups["keyword"] != null -> CODE_C_KEYWORD
                m.groups["number"] != null -> CODE_C_NUMBER
                else -> return@forEach
            }
            span.setSpan(
                android.text.style.ForegroundColorSpan(color),
                m.range.first, m.range.last + 1,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return span
    }

    // The Preview: the HTML as written, full screen (JavaScript on), with
    // save-as-artifact and add-to-home-screen in its own top bar.
    private fun showHtmlPreview(code: String) {
        startActivity(
            Intent(this, HtmlPreviewActivity::class.java)
                .putExtra(HtmlPreviewActivity.EXTRA_HTML, code)
        )
    }

    private fun isImageUrl(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        return listOf(".png", ".jpg", ".jpeg", ".gif", ".webp").any { path.endsWith(it) }
    }

    // Inline markdown tokens for styledText, longest-first by alternation:
    // code spans swallow their markers, then links, then emphasis.
    private val inlineMarkdown = Regex(
        "(?<code>`[^`\\n]+`)" +
            "|(?<bolditalic>\\*\\*\\*.+?\\*\\*\\*)" +
            "|(?<bold>\\*\\*.+?\\*\\*|__.+?__)" +
            "|(?<strike>~~.+?~~)" +
            "|(?<italic>\\*[^*\\n]+?\\*|_[^_\\n]+?_)" +
            "|(?<link>\\[(?<linklabel>[^\\]]+)\\]\\((?<linkurl>https?://[^)\\s]+)\\))" +
            "|(?<url>https?://\\S+)"
    )

    // Text with the AI's embedded pictures in place: markdown images and
    // bare image links become pictures; the words around them stay text.
    private val embeddedImage = Regex(
        "!\\[[^\\]]*]\\((https?://[^)\\s]+)\\)" +
            "|<img[^>]+src=[\"'](https?://[^\"']+)[\"']" +
            "|\\[[^\\]]*]\\((https?://[^)\\s]+\\.(?:png|jpe?g|gif|webp))\\)" +
            "|(https?://\\S+)"
    )

    private fun addTextWithImages(bubble: LinearLayout, body: String) {
        var last = 0
        embeddedImage.findAll(body).forEach { match ->
            val url = (1..4).firstNotNullOfOrNull { match.groupValues.getOrNull(it)?.takeIf { g -> g.isNotBlank() } }
                .orEmpty()
                .trimEnd('.', ',', ')')
            val isMarkdown = match.value.startsWith("!") || match.value.startsWith("<img") ||
                match.groupValues.getOrNull(3).isNullOrBlank().not()
            if (!isMarkdown && !isImageUrl(url)) return@forEach
            if (match.range.first > last) {
                val before = body.substring(last, match.range.first).trim()
                if (before.isNotBlank()) bubble.addView(styledText(before))
            }
            val frame = android.widget.FrameLayout(this).apply {
                background = getDrawable(R.drawable.bg_nova_chip)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 210)
                ).apply { topMargin = NovaUi.dp(this@AiActivity, 6); bottomMargin = NovaUi.dp(this@AiActivity, 6) }
            }
            val image = android.widget.ImageView(this).apply {
                adjustViewBounds = true
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val label = TextView(this).apply {
                text = "Loading picture…"
                textSize = 12f
                gravity = android.view.Gravity.CENTER
                setTextColor(NovaUi.secondaryText(this@AiActivity))
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            frame.addView(image)
            frame.addView(label)
            bubble.addView(frame)
            loadChatImage(url, image, label, frame)
            last = match.range.last + 1
        }
        if (last == 0) {
            bubble.addView(styledText(body))
            return
        }
        if (last < body.length) {
            val rest = body.substring(last).trim()
            if (rest.isNotBlank()) bubble.addView(styledText(rest))
        }
    }

    // A picture the AI put in: cached on the phone, fetched with a
    // browser-like request (many hosts refuse the bare default agent and
    // redirect http to https, which the platform will not follow for us),
    // retried once with different headers, and decoded downsampled so a
    // huge source cannot OOM the chat. A picture that will not load says
    // so on its tile with a tap-to-retry, instead of a silent blank.
    private fun chatImageFile(url: String): java.io.File {
        val dir = java.io.File(filesDir, "chat_images").apply { mkdirs() }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return java.io.File(dir, "$digest.img")
    }

    private fun decodeSampled(bytes: ByteArray, maxSide: Int = 1080): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun fetchImageBytes(url: String): ByteArray? {
        val userAgents = listOf(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Linux; Android 14) StrataLauncher"
        )
        // Direct first (two header styles), then once through a public
        // image proxy for hosts that refuse hotlinking altogether.
        val proxyUrl = runCatching {
            val bare = url.removePrefix("https://").removePrefix("http://")
            "https://images.weserv.nl/?url=" +
                java.net.URLEncoder.encode(bare, "UTF-8") + "&output=jpg"
        }.getOrNull()
        val attempts = listOf(
            url to 0,
            url to 1,
            proxyUrl to 0
        )
        for ((attemptUrl, attempt) in attempts) {
            if (attemptUrl == null) continue
            val ua = userAgents[attempt]
            var current = attemptUrl
            var hops = 0
            while (hops < 6) {
                hops++
                val conn = runCatching {
                    (URL(current).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 15_000; readTimeout = 25_000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", ua)
                        setRequestProperty("Accept", "image/avif,image/webp,image/png,image/jpeg,image/gif,*/*;q=0.8")
                        setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                        runCatching {
                            val origin = URL(current)
                            setRequestProperty(
                                "Referer",
                                if (attempt == 0) "${origin.protocol}://${origin.host}/"
                                else "https://www.google.com/"
                            )
                        }
                    }
                }.getOrNull() ?: break
                try {
                    val code = conn.responseCode
                    if (code in 301..319) {
                        val location = conn.getHeaderField("Location") ?: break
                        current = URL(URL(current), location).toString()
                        continue
                    }
                    if (code !in 200..299) break
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0
                    var failed = false
                    conn.inputStream.use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            total += read
                            if (total > 20_000_000) { failed = true; break }
                            out.write(buf, 0, read)
                        }
                    }
                    if (failed) break
                    val bytes = out.toByteArray()
                    if (decodeSampled(bytes) != null) return bytes
                    break
                } catch (e: Exception) {
                    break
                } finally {
                    conn.disconnect()
                }
            }
        }
        return null
    }

    private fun loadChatImage(
        url: String,
        target: android.widget.ImageView,
        label: TextView,
        frame: android.widget.FrameLayout
    ) {
        val file = chatImageFile(url)
        fun show(bitmap: Bitmap) {
            target.setImageBitmap(bitmap)
            label.visibility = View.GONE
            frame.setOnClickListener { showChatImageFull(url) }
        }
        fun fail() {
            label.text = "Picture could not load\nTap to try again"
            label.visibility = View.VISIBLE
            frame.setOnClickListener {
                label.text = "Loading picture…"
                label.visibility = View.VISIBLE
                loadChatImage(url, target, label, frame)
            }
        }
        if (file.exists() && file.length() > 0) {
            val cached = runCatching { decodeSampled(file.readBytes()) }.getOrNull()
            if (cached != null) {
                show(cached)
                return
            }
            runCatching { file.delete() }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val bytes = fetchImageBytes(url)
            val bitmap = bytes?.let { decodeSampled(it) }
            if (bytes != null && bitmap != null) runCatching { file.writeBytes(bytes) }
            withContext(Dispatchers.Main) {
                if (bitmap != null) show(bitmap) else fail()
            }
        }
    }

    private fun showChatImageFull(url: String) {
        val file = chatImageFile(url)
        // One fixed frame the whole picture fits first; pinch to zoom
        // into it (double-tap resets), never a grown scrollable embed.
        val image = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.52f).toInt()
            )
        }
        NovaUi.addPinchZoom(image)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(image)
        }
        var dlg: android.app.Dialog? = null
        val actions = NovaUi.row(this)
        actions.addView(NovaUi.smallButton(this, "Download") {
            lifecycleScope.launch(Dispatchers.IO) {
                val bytes = runCatching {
                    if (file.exists() && file.length() > 0) file.readBytes()
                    else fetchImageBytes(url)?.also { file.writeBytes(it) }
                }.getOrNull()
                val saved = bytes?.let {
                    NovaMedia.saveBytesToGallery(
                        this@AiActivity, it,
                        "nova_picture_${System.currentTimeMillis()}.jpg"
                    )
                }
                withContext(Dispatchers.Main) {
                    toast(
                        if (saved != null) "Saved to Pictures/Strata."
                        else "That picture could not be downloaded."
                    )
                }
            }
        })
        actions.addView(NovaUi.smallButton(this, "Share") {
            lifecycleScope.launch(Dispatchers.IO) {
                val ready = runCatching {
                    if (!file.exists() || file.length() == 0L) {
                        fetchImageBytes(url)?.let { file.writeBytes(it) }
                    }
                    file.exists() && file.length() > 0
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    if (!ready) {
                        toast("That picture could not be loaded to share.")
                        return@withContext
                    }
                    runCatching {
                        val uri = androidx.core.content.FileProvider.getUriForFile(
                            this@AiActivity, "$packageName.fileprovider", file
                        )
                        val share = Intent(Intent.ACTION_SEND)
                            .putExtra(Intent.EXTRA_STREAM, uri)
                            .setType("image/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        startActivity(Intent.createChooser(share, "Share picture"))
                    }.onFailure { toast("Sharing is not available for this picture.") }
                }
            }
        })
        actions.addView(NovaUi.smallButton(this, "Close") { dlg?.dismiss() })
        column.addView(actions)
        dlg = NovaUi.dialog(this, "Picture", column)
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = runCatching {
                if (file.exists()) decodeSampled(file.readBytes(), 1800)
                else fetchImageBytes(url)?.let { decodeSampled(it, 1800) }
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (bitmap != null) image.setImageBitmap(bitmap)
                else toast("That picture could not be loaded.")
            }
        }
    }

    // The reply's prose, typeset like prose: **bold**, *italic*, `code`,
    // ~~strike~~, [links](url) that open, # headings that grow, bullets
    // and numbered lists that line up, and a little air between paragraphs.
    // One tokenizer pass per line keeps every span honest (a bold marker
    // inside code stays code), and unmatched markers print as written.
    @Suppress("LongMethod", "CyclomaticComplexMethod", "MagicNumber")
    private fun styledText(body: String): TextView = TextView(this).apply {
        textSize = 15f
        setTextColor(android.graphics.Color.WHITE)
        setLineSpacing(0f, 1.32f)
        val spans = android.text.SpannableStringBuilder()
        val lines = body.lines()
        lines.forEachIndexed { index, rawLine ->
            if (index > 0) spans.append("\n")
            appendStyledLine(spans, rawLine)
        }
        text = spans
        setTextIsSelectable(true)
        movementMethod = android.text.method.LinkMovementMethod.getInstance()
    }

    @Suppress("MagicNumber", "CyclomaticComplexMethod", "ReturnCount")
    private fun appendStyledLine(spans: android.text.SpannableStringBuilder, rawLine: String) {
        val trimmed = rawLine.trimStart()
        val indent = rawLine.length - trimmed.length
        val heading = Regex("^(#{1,6})\\s+(.*)$").find(trimmed)
        if (heading != null) {
            val level = heading.groupValues[1].length
            val start = spans.length
            appendInlineMarkdown(spans, heading.groupValues[2])
            spans.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                start, spans.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            spans.setSpan(
                android.text.style.RelativeSizeSpan(
                    when (level) {
                        1 -> 1.3f
                        2 -> 1.2f
                        else -> 1.12f
                    }
                ),
                start, spans.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            return
        }
        if (Regex("^([-*_])(\\s*\\1){2,}\\s*$").matches(trimmed)) {
            spans.append("─".repeat(24))
            return
        }
        val bullet = Regex("^[-*+]\\s+(.*)$").find(trimmed)
        if (bullet != null) {
            repeat((indent / 2).coerceAtMost(4)) { spans.append("  ") }
            spans.append("•  ")
            appendInlineMarkdown(spans, bullet.groupValues[1])
            return
        }
        val numbered = Regex("^(\\d+)([.)])\\s+(.*)$").find(trimmed)
        if (numbered != null) {
            repeat((indent / 2).coerceAtMost(4)) { spans.append("  ") }
            val markerStart = spans.length
            spans.append("${numbered.groupValues[1]}${numbered.groupValues[2]} ")
            spans.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                markerStart, spans.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            appendInlineMarkdown(spans, numbered.groupValues[3])
            return
        }
        if (trimmed.startsWith(">")) {
            spans.append("  ")
            val start = spans.length
            appendInlineMarkdown(spans, trimmed.removePrefix(">").trimStart())
            spans.setSpan(
                android.text.style.StyleSpan(android.graphics.Typeface.ITALIC),
                start, spans.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            return
        }
        appendInlineMarkdown(spans, rawLine)
    }

    // Inline spans in one pass: code, bold-italic, bold, italic, strike,
    // markdown links and bare URLs. Leftmost-longest by alternation order
    // (code first, so markers inside backticks stay literal).
    @Suppress("MagicNumber", "LongMethod", "CyclomaticComplexMethod")
    private fun appendInlineMarkdown(spans: android.text.SpannableStringBuilder, line: String) {
        var rest = line
        while (rest.isNotEmpty()) {
            val match = inlineMarkdown.find(rest)
            if (match == null) {
                spans.append(rest)
                break
            }
            if (match.range.first > 0) spans.append(rest.substring(0, match.range.first))
            val spanStart = spans.length
            val flag = android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            when {
                match.groups["code"] != null -> {
                    spans.append(match.groups["code"]!!.value.trim('`'))
                    spans.setSpan(
                        android.text.style.TypefaceSpan("monospace"), spanStart, spans.length, flag
                    )
                    spans.setSpan(
                        android.text.style.BackgroundColorSpan(0x33000000),
                        spanStart, spans.length, flag
                    )
                }
                match.groups["linklabel"] != null -> {
                    val url = match.groups["linkurl"]!!.value
                    spans.append(match.groups["linklabel"]!!.value)
                    spans.setSpan(
                        android.text.style.UnderlineSpan(), spanStart, spans.length, flag
                    )
                    spans.setSpan(
                        android.text.style.ForegroundColorSpan(0xFF8EC5FF.toInt()),
                        spanStart, spans.length, flag
                    )
                    spans.setSpan(linkSpan(url), spanStart, spans.length, flag)
                }
                match.groups["url"] != null -> {
                    val url = match.groups["url"]!!.value.trimEnd('.', ',', ')', ':', ';', '!')
                    val trailing = match.groups["url"]!!.value.length - url.length
                    spans.append(url)
                    spans.setSpan(
                        android.text.style.ForegroundColorSpan(0xFF8EC5FF.toInt()),
                        spanStart, spans.length, flag
                    )
                    spans.setSpan(linkSpan(url), spanStart, spans.length, flag)
                    if (trailing > 0) {
                        spans.append(
                            match.groups["url"]!!.value.substring(url.length)
                        )
                    }
                }
                match.groups["bolditalic"] != null -> {
                    spans.append(match.groups["bolditalic"]!!.value.trim('*'))
                    spans.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.BOLD_ITALIC),
                        spanStart, spans.length, flag
                    )
                }
                match.groups["bold"] != null -> {
                    val inner = match.groups["bold"]!!.value
                        .removeSurrounding("**").removeSurrounding("__")
                    spans.append(inner)
                    spans.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                        spanStart, spans.length, flag
                    )
                }
                match.groups["strike"] != null -> {
                    spans.append(match.groups["strike"]!!.value.trim('~'))
                    spans.setSpan(
                        android.text.style.StrikethroughSpan(), spanStart, spans.length, flag
                    )
                }
                match.groups["italic"] != null -> {
                    val inner = match.groups["italic"]!!.value
                        .removeSurrounding("*").removeSurrounding("_")
                    spans.append(inner)
                    spans.setSpan(
                        android.text.style.StyleSpan(android.graphics.Typeface.ITALIC),
                        spanStart, spans.length, flag
                    )
                }
                else -> spans.append(match.value)
            }
            rest = rest.substring(match.range.last + 1)
        }
    }

    // A tappable link span: opens the URL in the browser.
    private fun linkSpan(url: String): android.text.style.ClickableSpan =
        object : android.text.style.ClickableSpan() {
            override fun onClick(widget: View) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
        }

    private fun copyText(value: String) {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Strata", value))
        toast("Copied.")
    }

    // Links in a reply that point at files (images, videos, docs, APKs).
    private fun fileUrls(text: String): List<String> =
        Regex("https?://\\S+").findAll(text).map { it.value.trimEnd('.', ',', ')') }
            .filter { url ->
                val path = url.substringBefore('?').lowercase()
                listOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".mp4", ".mov", ".pdf", ".apk",
                    ".txt", ".md", ".zip", ".mp3", ".wav", ".doc", ".docx", ".csv", ".json")
                    .any { path.endsWith(it) }
            }.toList()

    private fun saveFileUrl(url: String) {
        toast("Saving the file...")
        lifecycleScope.launch(Dispatchers.IO) {
            val name = NovaMedia.saveUrlToDownloads(this@AiActivity, url)
            withContext(Dispatchers.Main) {
                toast(if (name != null) "Saved to Download/Strata: $name" else "Could not save that file.")
            }
        }
    }

    // A numbered list at the very end of a reply, as tappable choices.
    private fun trailingChoices(text: String): List<String> {
        val lines = text.lineSequence().map { it.trim() }.toList()
        val choices = mutableListOf<String>()
        for (line in lines.asReversed()) {
            if (line.isBlank()) break
            val option = Regex("^(\\d+)[.)]\\s+(.+)$").matchEntire(line)?.groupValues?.get(2)?.trim()
            if (option.isNullOrBlank() || option.length > 80) break
            choices += option
            if (choices.size >= 6) break
        }
        return choices.reversed()
    }

    private fun refreshMode() {
        modeChips.forEach { (mode, chip) ->
            val active = mode == inputMode
            chip.setTextColor(if (active) Color.WHITE else NovaUi.primaryText(this))
            chip.background = getDrawable(if (active) R.drawable.bg_nova_primary else R.drawable.bg_nova_chip)
            chip.typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        }
        if (::modeLabel.isInitialized) {
            modeLabel.text = when (inputMode) {
                InputMode.AUTO ->
                    "Auto: I answer questions, and do tasks on the phone by myself. Try \"open the clock\"."
                InputMode.AGENT ->
                    "The agent will work on the phone live. Watch the screen panel, stop anytime, minimize to keep watching."
                InputMode.CHAT -> "Ask anything. Try \"remember ...\" or \"what do you remember\"."
            }
        }
        if (::input.isInitialized) {
            input.hint = when (inputMode) {
                InputMode.AGENT -> "Tell the agent what to do..."
                else -> "Message ${FeatureStore.aiName(this).ifBlank { "Strata" }}..."
            }
        }
    }

    // A message that asks for something to be done on the phone (Auto mode
    // sends these to the agent). Verb anywhere in the opening words, so
    // "can you open the clock" counts as "open the clock" does.
    private fun looksLikeTask(text: String): Boolean {
        val t = text.trim().lowercase()
        val starters = setOf(
            "open", "launch", "start", "set", "turn", "enable", "disable", "call", "text", "send",
            "message", "search", "find", "play", "install", "uninstall", "lock", "unlock", "hide",
            "show", "add", "remove", "delete", "create", "schedule", "remind", "take", "screenshot",
            "record", "go", "navigate", "order", "book", "check", "change", "move", "rename",
            "toggle", "switch", "put", "make", "do", "close", "stop", "restart", "reboot", "dial",
            "compose", "write to", "whatsapp", "email"
        )
        val words = t.split(Regex("\\W+")).filter { it.isNotBlank() }
        if (words.take(4).any { it in starters }) return true
        // "go to settings", "turn on wifi": the verb after a polite lead-in.
        return Regex("\\b(open|launch|turn|set|enable|disable|toggle|call|dial|text|send|install|uninstall|lock|hide|show|schedule|remind|record|navigate)\\b")
            .containsMatchIn(words.take(6).joinToString(" "))
    }

    // A plain "try again" / "retry" / "do it again" — the user wants the last
    // agent task run once more, not a chat answer.
    // A bare "continue" through the send box: resume the last answer (or
    // task) from where it stopped. Exact short phrases only — "continue
    // watching videos of trains" is a fresh ask, not a resumption.
    private fun isContinueRequest(text: String): Boolean {
        val t = text.trim().lowercase().trimEnd('.', '!', '?', '…')
        if (t.isEmpty()) return false
        return t in CONTINUE_PHRASES ||
            t.startsWith("continue where") || t.startsWith("continue from") ||
            t.startsWith("resume where") || t.startsWith("resume from") ||
            t.startsWith("keep going") || t.startsWith("carry on")
    }

    private fun isRetryRequest(text: String): Boolean {
        val t = text.trim().lowercase().trimEnd('.', '!', '?')
        if (t.isEmpty()) return false
        return t in setOf(
            "again", "try again", "retry", "redo", "do it again", "do that again",
            "run it again", "try that again", "one more time", "again please",
            "try it again", "go again", "run that again"
        ) || t.startsWith("try again") || t.startsWith("retry")
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun sendText(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() && pendingAttachment == null) return
        input.text = null
        // "Try again" after a task that failed or was stopped re-runs that
        // task, instead of chatting about it.
        val lastTask = lastAgentInstruction
        if (lastTask != null && isRetryRequest(text)) {
            runAgent(lastTask, display = "Try again: $lastTask")
            return
        }
        // "Continue" / "resume" / "keep going": pick the last answer back
        // up exactly where it stopped. A reply cut off by a limit (or a
        // dropped stream) is already saved whole-so-far in the chat, so
        // continuing merges into that same message. In agent mode it
        // re-runs the last task instead, like "try again" does.
        if (isContinueRequest(text)) {
            if (inputMode == InputMode.AGENT && lastTask != null) {
                runAgent(lastTask, display = "Continue: $lastTask")
            } else {
                sendContinuation()
            }
            return
        }
        // An attached media file plus conversion words ("turn this into
        // audio", "compress to 480p", "trim the first 10 seconds") is
        // converted on the device itself: no model call, no server.
        pendingAttachment?.takeIf { it.localPath.isNotBlank() }?.let { att ->
            com.supernova.launcher.features.media.ConverterIntent
                .parse(text, att.mime, att.name)?.let { parsed ->
                    sendConversion(text, att, parsed)
                    return
                }
        }
        val mode = if (inputMode == InputMode.AUTO) {
            // Strata's own layout/widget/settings asks are deterministic ops,
            // not screen-driving tasks: they stay in chat even when the words
            // look task-shaped ("add a clock widget" starts with "add").
            if (looksLikeTask(text) && !LauncherOps.looksLike(text)) {
                InputMode.AGENT
            } else {
                InputMode.CHAT
            }
        } else inputMode
        if (mode == InputMode.AGENT) { runAgent(text); return }
        // Media asks (a podcast to play, a song, radio, an audiobook, an
        // ebook, a video, an open-source app, a wallpaper, the phone's own
        // controls, local files and contacts, weather, a recipe, currency
        // and math, a QR code) are resolved by the media system itself —
        // real URLs fetched from the free services, no model call, no
        // invented links. The bubble goes in first, as for a live lookup.
        if (MediaSearch.looksMedia(text)) {
            sendMediaAsk(text)
            return
        }
        // Strata's own asks (add a widget, rearrange the home screen, change
        // a setting) resolve into one confirmed card, applied through the
        // launcher's own repository when the user taps Apply.
        if (LauncherOps.looksLike(text)) {
            sendLauncherOpAsk(text)
            return
        }
        // Live questions (a stock/crypto price, the news) are answered from
        // the fetched numbers themselves, chart included — no model call.
        // Except when the provider grounds its own answers in live web
        // search: then the model answers from the web (with sources),
        // and the RSS lookup stands down rather than answering first.
        if (LiveLookup.looksLive(text) && !nativeSearchActive()) {
            sendLiveLookup(text)
            return
        }
        sendChatNormal(text)
    }

    // The chosen provider grounds live answers natively (and the toggle
    // is on): live questions go to the model with its web search, not to
    // the RSS lookup that stands in for providers without one.
    private fun nativeSearchActive(): Boolean =
        FeatureStore.liveWebSearch(this) &&
            !FeatureStore.geminiGroundingUnavailable(this) &&
            AiClient.supportsNativeSearch(AiProvider.of(FeatureStore.providerId(this)))

    // "Continue": the last assistant message picks up where it stopped.
    // Its partial text is already saved in the chat (a truncated reply
    // is stored whole-so-far, stream partials included); the model gets
    // the history plus a continue instruction, and what it writes next
    // is merged into that same message — seamless even mid-word.
    private fun sendContinuation() {
        val temp = tempChat
        val messages = temp?.messages
            ?: (FeatureStore.chats(this).firstOrNull { it.id == chatId }
                ?: FeatureStore.mainChat(this)).messages
        val lastIndex = messages.indexOfLast { it.role == "assistant" }
        if (lastIndex < 0 || messages[lastIndex].text.isBlank()) {
            toast("Nothing to continue yet — ask me something first.")
            return
        }
        val partial = messages[lastIndex].text
        setThinking(true)
        setResponding(true)
        if (::thinkingView.isInitialized) thinkingView.visibility = View.VISIBLE
        showLiveBubble()
        chatJob = lifecycleScope.launch(Dispatchers.IO) {
            AgentActivityLog.beginChat(applicationContext, "Continue")
            val result = AiEngine.reply(
                this@AiActivity, messages, CONTINUE_PROMPT,
                useMemory = temp == null || tempPersonalized,
                saveMemory = temp == null,
                onPartial = { partialText -> updateLivePartial(partialText) }
            )
            AgentActivityLog.finishChat(result.getOrNull().orEmpty())
            withContext(Dispatchers.Main) {
                clearLiveBubble()
                setResponding(false)
                setThinking(false)
                if (::thinkingView.isInitialized) thinkingView.visibility = View.GONE
                val continuation = result.getOrNull().orEmpty()
                if (continuation.isBlank()) {
                    toast("That answer could not be continued just now.")
                    refreshMessages()
                    return@withContext
                }
                val merged = mergeContinuation(partial, continuation)
                if (MediaSearch.hasFakeReplyMarkers(merged)) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val clean = MediaSearch.sanitizeAssistantReply(applicationContext, merged)
                        withContext(Dispatchers.Main) {
                            storeMergedContinuation(partial, clean)
                            refreshMessages()
                            avatarResponded(clean)
                            maybeAutoSpeak(clean)
                        }
                    }
                } else {
                    storeMergedContinuation(partial, merged)
                    refreshMessages()
                    avatarResponded(continuation)
                    maybeAutoSpeak(continuation)
                }
            }
        }
    }

    // A mid-word cut joins with nothing between; anything else gets a
    // breath of whitespace so sentences do not fuse.
    private fun mergeContinuation(partial: String, continuation: String): String {
        val cont = continuation.trimStart()
        if (partial.isEmpty() || cont.isEmpty()) return partial + cont
        val lastChar = partial.last()
        val firstChar = cont.first()
        val wordSplit = lastChar.isLetterOrDigit() && firstChar.isLetterOrDigit()
        return if (wordSplit) partial + cont else partial + "\n" + cont
    }

    // The merged text replaces the partial message it grew from (found
    // by its exact text, in the main chat or a temporary one alike).
    @Suppress("ReturnCount")
    private fun storeMergedContinuation(partial: String, merged: String) {
        val temp = tempChat
        if (temp != null) {
            val idx = temp.messages.indexOfLast { it.role == "assistant" && it.text == partial }
            if (idx >= 0) {
                tempChat = temp.copy(messages = temp.messages.mapIndexed { i, msg ->
                    if (i == idx) msg.copy(text = merged) else msg
                })
            }
            return
        }
        val chat = FeatureStore.chats(this).firstOrNull { it.id == chatId } ?: return
        val idx = chat.messages.indexOfLast { it.role == "assistant" && it.text == partial }
        if (idx < 0) return
        FeatureStore.putChat(
            this,
            chat.copy(messages = chat.messages.mapIndexed { i, msg ->
                if (i == idx) msg.copy(text = merged) else msg
            })
        )
    }

    // An attached file to convert: the user's bubble goes in, a converter
    // card shows the live progress of the on-device conversion, and the
    // stored message is rewritten at the end with the result card
    // (Open / Share / where it was saved). Nothing leaves the phone.
    @Suppress("MagicNumber")
    private fun sendConversion(
        text: String,
        att: AiAttachment,
        parsed: com.supernova.launcher.features.media.ConverterIntent.Parsed
    ) {
        pendingAttachment = null
        refreshAttachRow()
        appendUser(text.ifBlank { "Convert ${att.name}." })
        val convertId = "conv-" + System.currentTimeMillis()
        liveConvertId = convertId
        setThinking(true)
        setResponding(true)
        val running = converterCardJson(convertId, parsed, att, state = "running", progress = 0)
        appendAssistant("Converting ${att.name} on this phone…\nMEDIA_CARD_JSON: $running")
        val request = com.supernova.launcher.features.media.MediaConverter.Request(
            parsed, java.io.File(att.localPath), att.name, att.mime
        )
        chatJob = lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                com.supernova.launcher.features.media.MediaConverter.convert(
                    applicationContext, request
                ) { pct ->
                    lifecycleScope.launch(Dispatchers.Main) { updateLiveConvertProgress(pct) }
                }
            }
            withContext(Dispatchers.Main) {
                setThinking(false)
                setResponding(false)
                liveConvertId = null
                liveConvertBar = null
                liveConvertLabel = null
                val finalText = result.fold(
                    onSuccess = { out ->
                        "Done — converted on this phone and saved to ${out.savedTo}." +
                            "\nMEDIA_CARD_JSON: " +
                            converterCardJson(convertId, parsed, att, "done", 100, out)
                    },
                    onFailure = { e ->
                        "I couldn't convert ${att.name} on this phone. " +
                            "${e.message ?: "Something went wrong."}" +
                            "\nMEDIA_CARD_JSON: " +
                            converterCardJson(convertId, parsed, att, "error", 0, error = e.message)
                    }
                )
                replaceConvertPlaceholder(convertId, finalText)
                refreshMessages()
                val spoken = finalText.substringBefore("\nMEDIA_CARD_JSON")
                avatarResponded(spoken)
                if (!resumed) {
                    FeatureStore.notifyAi(
                        this@AiActivity, FeatureStore.aiName(this@AiActivity).ifBlank { "Strata" }, spoken
                    )
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun converterCardJson(
        convertId: String,
        parsed: com.supernova.launcher.features.media.ConverterIntent.Parsed,
        att: AiAttachment,
        state: String,
        progress: Int,
        out: com.supernova.launcher.features.media.MediaConverter.Outcome? = null,
        error: String? = null
    ): String {
        val payload = org.json.JSONObject()
            .put("convertId", convertId)
            .put("state", state)
            .put("progress", progress)
            .put("operation", parsed.op.name.lowercase())
            .put("sourceName", att.name)
        if (out != null) {
            payload.put("savedTo", out.savedTo)
            payload.put("resultName", out.fileName)
            payload.put("resultMime", out.mime)
            payload.put("resultUri", out.mediaUri)
            payload.put("sizeBytes", out.sizeBytes)
        }
        if (!error.isNullOrBlank()) payload.put("error", error)
        return MediaCard(
            mediaType = MediaCard.TYPE_CONVERTER,
            title = converterTitle(parsed),
            subtitle = att.name,
            streamOrDownloadUrl = out?.mediaUri ?: "",
            fileExtension = out?.fileName?.substringAfterLast('.', "") ?: "",
            payloadJson = payload
        ).toJson().toString()
    }

    private fun converterTitle(
        parsed: com.supernova.launcher.features.media.ConverterIntent.Parsed
    ): String = when (parsed.op) {
        com.supernova.launcher.features.media.ConverterIntent.Op.EXTRACT_AUDIO -> "Extract audio"
        com.supernova.launcher.features.media.ConverterIntent.Op.CHANGE_QUALITY ->
            "Compress to ${parsed.targetHeight}p"
        com.supernova.launcher.features.media.ConverterIntent.Op.TRIM -> "Trim"
        com.supernova.launcher.features.media.ConverterIntent.Op.CONVERT_IMAGE ->
            "Convert to ${parsed.targetFormat.uppercase()}"
        com.supernova.launcher.features.media.ConverterIntent.Op.TO_PDF -> "Make PDF"
    }

    @Suppress("MagicNumber")
    private fun updateLiveConvertProgress(pct: Int) {
        liveConvertBar?.progress = pct.coerceIn(0, 100)
        liveConvertLabel?.text = "${pct.coerceIn(0, 100)}%"
    }

    // The running converter card's stored message becomes the finished
    // one (found by the convert id it carries), in the main chat and in
    // a temporary one alike.
    private fun replaceConvertPlaceholder(convertId: String, finalText: String) {
        val temp = tempChat
        if (temp != null) {
            tempChat = temp.copy(
                messages = temp.messages.map { msg ->
                    if (msg.role == "assistant" && convertId in msg.text) msg.copy(text = finalText)
                    else msg
                }
            )
            return
        }
        val chat = FeatureStore.chats(this).firstOrNull { it.id == chatId } ?: return
        FeatureStore.putChat(
            this,
            chat.copy(
                messages = chat.messages.map { msg ->
                    if (msg.role == "assistant" && convertId in msg.text) msg.copy(text = finalText)
                    else msg
                }
            )
        )
    }

    // A live lookup: the user's bubble goes in FIRST, before the fetch, so
    // the question is on screen while the answer is; the numbers (and the
    // chart) land under it. A lookup that fails falls through to the normal
    // chat, the question already shown.
    private fun sendLiveLookup(text: String) {
        setThinking(true)
        if (::thinkingView.isInitialized) thinkingView.visibility = View.VISIBLE
        appendUser(text)
        refreshMessages()
        setResponding(true)
        chatJob = lifecycleScope.launch(Dispatchers.IO) {
            AgentActivityLog.beginChat(applicationContext, text)
            val live = LiveLookup.lookup(applicationContext, text)
            withContext(Dispatchers.Main) {
                setThinking(false)
                setResponding(false)
                if (::thinkingView.isInitialized) thinkingView.visibility = View.GONE
                if (live != null) {
                    AgentActivityLog.finishChat(live.answer)
                    val stored = live.chart?.let { chart ->
                        live.answer + "\nCHART_JSON: " + chart.toJson().toString()
                    } ?: live.answer
                    appendAssistant(stored)
                    refreshMessages()
                    avatarResponded(live.answer)
                    maybeAutoSpeak(live.answer)
                } else {
                    AgentActivityLog.finishChat("I could not answer that. Live lookup failed.")
                    // Already stored above: send without storing twice.
                    sendChatNormal(text, userStored = true)
                }
            }
        }
    }

    // While a reply is being generated the Send button becomes a Stop: it
    // cancels the response (chat, temporary chat, or a live lookup) wherever
    // it is, including an auto-resume wait.
    private fun setResponding(on: Boolean) {
        chatStopButton?.visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun stopResponse() {
        chatJob?.cancel()
        chatJob = null
        clearLiveBubble()
        setResponding(false)
        setThinking(false)
        if (::thinkingView.isInitialized) thinkingView.visibility = View.GONE
    }

    // A media ask, resolved by the media system: the bubble goes in first,
    // the fetchers run off the main thread, and the answer lands with its
    // cards under it (or on its own, when the action already ran — the
    // torch is on; there is nothing to show). An ask the system could not
    // resolve falls through to the normal chat, the question already shown.
    private fun sendMediaAsk(text: String) {
        setThinking(true)
        if (::thinkingView.isInitialized) thinkingView.visibility = View.VISIBLE
        appendUser(text)
        refreshMessages()
        setResponding(true)
        chatJob = lifecycleScope.launch(Dispatchers.IO) {
            AgentActivityLog.beginChat(applicationContext, text)
            val media = MediaSearch.resolve(applicationContext, text)
            withContext(Dispatchers.Main) {
                setThinking(false)
                setResponding(false)
                if (::thinkingView.isInitialized) thinkingView.visibility = View.GONE
                if (media != null && media.answer.isNotBlank()) {
                    AgentActivityLog.finishChat(media.answer)
                    val stored = media.cards.joinToString("") {
                        "\nMEDIA_CARD_JSON: " + it.toJson().toString()
                    }
                    appendAssistant(media.answer + stored)
                    refreshMessages()
                    avatarResponded(media.answer)
                    maybeAutoSpeak(media.answer)
                } else {
                    AgentActivityLog.finishChat("I could not find that. Falling back to a normal answer.")
                    // Already stored above: send without storing twice.
                    sendChatNormal(text, userStored = true)
                }
            }
        }
    }

    // A launcher ask (add a widget, rearrange, change a Strata setting):
    // resolved against the live layout into one confirmed card; nothing
    // changes until Apply is tapped on it. Unresolved asks fall through to
    // the normal chat, the question already shown.
    private fun sendLauncherOpAsk(text: String) {
        setThinking(true)
        if (::thinkingView.isInitialized) thinkingView.visibility = View.VISIBLE
        appendUser(text)
        refreshMessages()
        setResponding(true)
        chatJob = lifecycleScope.launch(Dispatchers.IO) {
            AgentActivityLog.beginChat(applicationContext, text)
            val op = runCatching { LauncherOps.resolve(applicationContext, text) }.getOrNull()
            withContext(Dispatchers.Main) {
                setThinking(false)
                setResponding(false)
                if (::thinkingView.isInitialized) thinkingView.visibility = View.GONE
                if (op != null && op.answer.isNotBlank()) {
                    AgentActivityLog.finishChat(op.answer)
                    val stored = op.card?.let {
                        "\nMEDIA_CARD_JSON: " + it.toJson().toString()
                    }.orEmpty()
                    appendAssistant(op.answer + stored)
                    refreshMessages()
                    avatarResponded(op.answer)
                    maybeAutoSpeak(op.answer)
                } else {
                    AgentActivityLog.finishChat("I could not work that out. Falling back to a normal answer.")
                    sendChatNormal(text, userStored = true)
                }
            }
        }
    }

    // userStored: the live-question path already put the user's bubble in
    // the chat before fetching, so storing again would duplicate it.
    private fun sendChatNormal(text: String, userStored: Boolean = false) {
        val temp = tempChat
        if (temp != null) {
            val updated = if (userStored) temp
                else temp.copy(messages = temp.messages + FeatureStore.ChatMsg("user", text))
            tempChat = updated
            // The attachment row is views: take it and refresh it HERE, on the
            // main thread. Doing it inside the IO coroutine below touched the
            // view hierarchy off its thread and crashed the launcher on every
            // temporary-chat send.
            val att = pendingAttachment.also { pendingAttachment = null }
            refreshAttachRow()
            refreshMessages()
            // The temporary chat replies through AiEngine.reply directly (no
            // busy flag for the collector to see), so its thinking dots are
            // shown and hidden here.
            if (::thinkingView.isInitialized) thinkingView.visibility = View.VISIBLE
            setResponding(true)
            showLiveBubble()
            chatJob = lifecycleScope.launch(Dispatchers.IO) {
                AgentActivityLog.beginChat(applicationContext, text)
                val result = AiEngine.reply(this@AiActivity, updated.messages.dropLast(1), text,
                    useMemory = tempPersonalized, saveMemory = false, attachment = att,
                    onPartial = { partial -> updateLivePartial(partial) })
                // A cut-off reply keeps what was written (saved below as
                // the answer), so "continue" can resume from that spot.
                val answer = result.getOrElse {
                    livePartialLatest.ifBlank { "I could not answer that. ${it.message ?: ""}" }
                }
                AgentActivityLog.finishChat(answer)
                withContext(Dispatchers.Main) {
                    clearLiveBubble()
                    setResponding(false)
                    if (::thinkingView.isInitialized) thinkingView.visibility = View.GONE
                    storeTempChatAnswer(answer)
                }
            }
            return
        }
        val att = pendingAttachment.also { pendingAttachment = null; refreshAttachRow() }
        setThinking(true)
        setResponding(true)
        chatJob = AiEngine.sendChatMessage(this, chatId, text, useMemory = true, saveMemory = true,
            attachment = att, alreadyStored = userStored,
            onDone = { answer ->
                runOnUiThread {
                    clearLiveBubble()
                    setResponding(false)
                    setThinking(false)
                    if (resumed) refreshMessages()
                    avatarResponded(answer)
                    maybeAutoSpeak(answer)
                    maybeNameChat(chatId)
                }
            },
            onPartial = { partial -> updateLivePartial(partial) })
        // Show the user's bubble at once, then the stored reply lands via onDone.
        // The live bubble goes on after this rebuild (which recreates every
        // message view), so the stream paints into a bubble that survives.
        val local = (FeatureStore.chats(this).firstOrNull { it.id == chatId }?.messages.orEmpty())
        if (local.lastOrNull()?.text != text) refreshMessages() else refreshMessages()
        showLiveBubble()
    }

    // Stores a temporary-chat answer (cleaned of invented card markers
    // first when it carries any — the resolution runs off-thread).
    private fun storeTempChatAnswer(answer: String) {
        fun shown(finalText: String) {
            refreshMessages()
            avatarResponded(finalText)
            maybeAutoSpeak(finalText)
            if (!resumed) {
                val who = FeatureStore.aiName(this).ifBlank { "Strata" }
                FeatureStore.notifyAi(this, who, finalText)
            }
        }
        if (MediaSearch.hasFakeReplyMarkers(answer)) {
            lifecycleScope.launch(Dispatchers.IO) {
                val clean = MediaSearch.sanitizeAssistantReply(applicationContext, answer)
                withContext(Dispatchers.Main) {
                    val latest = tempChat ?: return@withContext
                    tempChat = latest.copy(
                        messages = latest.messages + FeatureStore.ChatMsg("assistant", clean)
                    )
                    shown(clean)
                }
            }
            return
        }
        val cur = tempChat ?: return
        tempChat = cur.copy(messages = cur.messages + FeatureStore.ChatMsg("assistant", answer))
        shown(answer)
    }

    // A chat answer just landed: the avatar presents it (responding) for a
    // moment, or shakes its head on a failure, then settles back to idle.
    // The busy flow already drove it to thinking while waiting.
    private fun avatarResponded(answer: String) {
        if (!::avatar.isInitialized) return
        if (answer.startsWith("I could not answer")) {
            avatar.state = AvatarState.ERROR
            return
        }
        avatar.state = AvatarState.RESPONDING
        avatar.postDelayed({
            if (::avatar.isInitialized && avatar.state == AvatarState.RESPONDING) {
                avatar.state = AvatarState.IDLE
            }
        }, RESPONDING_HOLD_MS)
    }

    private fun setThinking(on: Boolean) {
        if (!::dotsView.isInitialized) return
        dotsAnimator?.cancel()
        if (!on) {
            dotsView.visibility = View.GONE
            return
        }
        dotsView.visibility = View.VISIBLE
        dotsAnimator = android.animation.ObjectAnimator.ofFloat(dotsView, "alpha", 1f, 0.2f).apply {
            duration = 450
            repeatMode = android.animation.ValueAnimator.REVERSE
            repeatCount = android.animation.ValueAnimator.INFINITE
            start()
        }
    }

    // The agent's work reads as a conversation: the instruction goes into the
    // chat, every step shows on the live screen, and the final summary is one
    // assistant message when the task ends.
    // The pinned stop: ends the task wherever the panel has scrolled to.
    private fun stopAgentTask() {
        AgentControl.stopRequested = true
        agentJob?.cancel()
        agentRunning = false
        AgentOverlay.hide()
        AgentStopButton.hide()
        thinkingTicker?.let { thinkingHandler.removeCallbacks(it) }
        if (::avatar.isInitialized) avatar.state = AvatarState.IDLE
        setThinking(false)
        if (::stopTaskButton.isInitialized) stopTaskButton.visibility = View.GONE
        if (::liveStatus.isInitialized) liveStatus.text = "Agent stopped."
        if (::thinkingPanel.isInitialized && thinkingPanel.visibility == View.VISIBLE) {
            refreshThinkingPanel()
        }
        appendAssistant("Agent stopped.")
        toast("Agent stopped.")
    }

    private val avatarTapBag = mutableListOf<String>()

    private fun nextAvatarTapLine(): String {
        if (avatarTapBag.isEmpty()) avatarTapBag.addAll(AVATAR_TAP_LINES.shuffled())
        val who = FeatureStore.aiName(this).ifBlank { "Strata" }
        return avatarTapBag.removeAt(0).replace("{name}", who)
    }

    private fun syncThinkingButton() {
        val on = FeatureStore.agentThinkingEnabled(this)
        if (::thinkingButton.isInitialized) {
            thinkingButton.visibility = if (on) View.VISIBLE else View.GONE
        }
        if (::headerThinkingChip.isInitialized) {
            headerThinkingChip.visibility = if (on) View.VISIBLE else View.GONE
        }
    }

    // One agent step, on the UI thread: the live panel, the confirmation
    // row, the screenshot, the floating panel, and the avatar's state
    // (focused while a committal step waits, working through the rest).
    private fun onAgentStepUi(update: AgentEngine.StepUpdate) {
        runOnUiThread {
            if (::thinkingPanel.isInitialized && thinkingPanel.visibility == View.VISIBLE) {
                refreshThinkingPanel()
            }
            liveStatus.text = update.status
            if (::avatar.isInitialized) {
                avatar.state = if (update.confirmAction != null) {
                    AvatarState.TOOL
                } else {
                    AvatarState.WORKING
                }
            }
            if (update.confirmAction != null) {
                confirmRow.visibility = View.VISIBLE
                confirmLabelView.text = "The agent wants to: ${update.confirmAction}. Allow it?"
            } else {
                confirmRow.visibility = View.GONE
            }
            update.screenshot?.let {
                liveImage.visibility = View.VISIBLE
                liveImage.setImageBitmap(it)
            }
            if (AgentOverlay.isShowing()) {
                AgentOverlay.update(update.status, update.screenshot, update.confirmAction)
            }
        }
    }

    // -- Thinking panel -------------------------------------------------------

    @Suppress("MagicNumber")
    private fun toggleThinkingPanel(show: Boolean? = null) {
        if (!::thinkingPanel.isInitialized) return
        val showIt = show ?: (thinkingPanel.visibility != View.VISIBLE)
        if (showIt && !FeatureStore.agentThinkingEnabled(this)) {
            toast("Show Agent Thinking is off in AI settings.")
            return
        }
        thinkingPanel.visibility = if (showIt) View.VISIBLE else View.GONE
        if (showIt) {
            refreshThinkingPanel()
            startThinkingTicker()
        } else {
            thinkingTicker?.let { thinkingHandler.removeCallbacks(it) }
        }
    }

    @Suppress("MagicNumber")
    private fun startThinkingTicker() {
        thinkingTicker?.let { thinkingHandler.removeCallbacks(it) }
        val tick = object : Runnable {
            override fun run() {
                if (!::thinkingPanel.isInitialized || thinkingPanel.visibility != View.VISIBLE) return
                refreshElapsed()
                thinkingHandler.postDelayed(this, 1000)
            }
        }
        thinkingTicker = tick
        thinkingHandler.postDelayed(tick, 1000)
    }

    @Suppress("MagicNumber")
    private fun formatElapsed(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val minutes = total / 60
        val seconds = total % 60
        return if (minutes > 0) String.format(java.util.Locale.US, "%d:%02d elapsed", minutes, seconds)
        else String.format(java.util.Locale.US, "%ds elapsed", seconds)
    }

    @Suppress("MagicNumber")
    private fun refreshElapsed() {
        if (!::thinkingElapsed.isInitialized) return
        val run = AgentActivityLog.snapshot().run ?: return
        val end = run.endedAtMs ?: System.currentTimeMillis()
        val steps = run.entries.size
        thinkingElapsed.text = "${formatElapsed(end - run.startedAtMs)} · $steps step${if (steps == 1) "" else "s"}"
    }

    @Suppress("MagicNumber")
    private fun refreshThinkingPanel() {
        if (!::thinkingStepsColumn.isInitialized) return
        val snapshot = AgentActivityLog.snapshot()
        val run = snapshot.run
        thinkingTaskView.text = run?.instruction?.take(220)?.let { "“$it”" }.orEmpty()
        thinkingStatusChip.text = when {
            snapshot.running -> "Working…"
            run?.outcome == null -> "Idle"
            isFailureOutcome(run.outcome) -> "Stopped"
            else -> "Done"
        }
        thinkingStatusChip.setBackgroundColor(
            when {
                snapshot.running -> 0xFF1D4ED8.toInt()
                run?.outcome == null -> 0xFF3F4A5A.toInt()
                isFailureOutcome(run.outcome) -> 0xFF7F2D2D.toInt()
                else -> 0xFF14532D.toInt()
            }
        )
        refreshElapsed()
        thinkingStepsColumn.removeAllViews()
        if (run == null || run.entries.isEmpty()) {
            thinkingStepsColumn.addView(thinkingEmpty)
            return
        }
        thinkingEmpty.visibility = View.GONE
        run.entries.forEach { entry -> thinkingStepsColumn.addView(thinkingRow(entry)) }
    }

    private fun isFailureOutcome(outcome: String): Boolean =
        outcome.startsWith("I ran out", ignoreCase = true) ||
            outcome.startsWith("The agent", ignoreCase = true) ||
            outcome.startsWith("Stopped", ignoreCase = true)

    @Suppress("MagicNumber")
    private fun thinkingTexts(entry: com.supernova.launcher.features.AgentStepEntry): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@AiActivity).apply {
                text = entry.title
                textSize = 13.5f
                setTextColor(Color.WHITE)
                maxLines = 2
            })
            addView(TextView(this@AiActivity).apply {
                val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date(entry.atMs))
                val duration = entry.durationMs?.let { ms ->
                    if (ms >= 1000) String.format(java.util.Locale.US, " · %.1fs", ms / 1000.0) else " · <1s"
                }.orEmpty()
                text = "step ${entry.index} · $time$duration"
                textSize = 10.5f
                setTextColor(Color.argb(150, 255, 255, 255))
            })
        }

    @Suppress("MagicNumber")
    private fun thinkingRow(entry: com.supernova.launcher.features.AgentStepEntry): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, NovaUi.dp(this@AiActivity, 6), 0, NovaUi.dp(this@AiActivity, 6))
            setOnClickListener {
                if (thinkingExpanded.contains(entry.index)) thinkingExpanded.remove(entry.index)
                else thinkingExpanded.add(entry.index)
                refreshThinkingPanel()
            }
        }
        val head = NovaUi.row(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val dot = TextView(this).apply {
            text = "●"
            textSize = 14f
            setTextColor(thinkingDotColor(entry.state))
            setPadding(0, 0, NovaUi.dp(this@AiActivity, 8), 0)
        }
        head.addView(dot)
        val texts = thinkingTexts(entry)
        head.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val chevron = TextView(this).apply {
            text = if (thinkingExpanded.contains(entry.index)) "▲" else "▼"
            textSize = 10f
            setTextColor(Color.argb(150, 255, 255, 255))
        }
        head.addView(chevron)
        row.addView(head)
        if (thinkingExpanded.contains(entry.index)) {
            row.addView(thinkingDetail(entry))
        }
        // Hairline separator between steps.
        val divider = View(this).apply { setBackgroundColor(0x14FFFFFF) }
        row.addView(divider, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 1)
        ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) })
        return row
    }

    private fun thinkingDotColor(state: String): Int = when (state) {
        "working" -> 0xFF60A5FA.toInt()
        "waiting", "skipped" -> 0xFFFBBF24.toInt()
        "done" -> 0xFF34D399.toInt()
        "failed" -> 0xFFF87171.toInt()
        else -> 0xFF9CA3AF.toInt()
    }

    @Suppress("MagicNumber")
    private fun thinkingDetail(entry: com.supernova.launcher.features.AgentStepEntry): View {
        val detail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(NovaUi.dp(this@AiActivity, 24), NovaUi.dp(this@AiActivity, 4), 0, 0)
        }
        fun line(label: String, value: String?) {
            if (value.isNullOrBlank()) return
            val t = TextView(this).apply {
                text = "$label: $value"
                textSize = 11.5f
                setTextColor(Color.argb(190, 255, 255, 255))
            }
            detail.addView(t)
        }
        line("Tool", entry.action)
        line("Detail", entry.detail)
        line("Result", entry.result)
        return detail
    }

    // The floating stop button (on by default): over everything while the
    // agent works, unless the minimized panel is up instead. Needs Display
    // over other apps; without it, nothing shows (the panel's own
    // permission ask is unchanged).
    private fun showFloatingStopIfEnabled() {
        if (FeatureStore.agentFloatingStopEnabled(this)) {
            AgentStopButton.show(applicationContext) { AgentControl.stopRequested = true }
        }
    }

    // The avatar's closing state for a finished run: a hop on success, a
    // small shake on failure, straight back to idle when stopped.
    private fun agentFinishState(result: Result<String>): AvatarState = when {
        AgentControl.stopRequested -> AvatarState.IDLE
        result.isSuccess -> AvatarState.COMPLETED
        else -> AvatarState.ERROR
    }

    @Suppress("MagicNumber")
    // Arming the agent UI for a fresh task: panel, stop button, the
    // Thinking button's setting, and a clean expansion state.
    private fun armAgentUi(instruction: String, display: String = instruction) {
        AgentControl.stopRequested = false
        agentRunning = true
        val panelOn = FeatureStore.agentPanelEnabled(this)
        livePanel.visibility = if (panelOn) View.VISIBLE else View.GONE
        showFloatingStopIfEnabled()
        if (::stopTaskButton.isInitialized) stopTaskButton.visibility = View.VISIBLE
        syncThinkingButton()
        // A fresh task: collapse the panel's expansion state, keep it live if
        // it was open.
        thinkingExpanded.clear()
        if (::thinkingPanel.isInitialized && thinkingPanel.visibility == View.VISIBLE) {
            refreshThinkingPanel()
        }
        liveStatus.text = "Starting agent..."
        setThinking(true)
        appendUser(display)
        // The panel anchors right after this instruction in the transcript.
        agentAnchorIndex = currentMessages().lastIndex
    }

    // Brings the inline agent panel into view when it has scrolled off —
    // only then, so reading back through the chat while it works is not
    // fought on every step.
    private fun scrollAgentPanelIntoView() {
        val scroll = messagesScroll ?: return
        if (!::livePanel.isInitialized || livePanel.parent == null ||
            livePanel.visibility != View.VISIBLE
        ) return
        scroll.post {
            val panelLoc = IntArray(2)
            livePanel.getLocationOnScreen(panelLoc)
            val scrollLoc = IntArray(2)
            scroll.getLocationOnScreen(scrollLoc)
            val topOnScreen = panelLoc[1] - scrollLoc[1]
            val bottomOnScreen = topOnScreen + livePanel.height
            if (topOnScreen < 0 || bottomOnScreen > scroll.height) {
                val top = livePanel.top + messagesColumn.top
                val maxY = (messagesColumn.height - scroll.height).coerceAtLeast(0)
                scroll.scrollTo(0, top.coerceIn(0, maxY))
            }
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun runAgent(instruction: String, display: String = instruction) {
        lastAgentInstruction = instruction
        armAgentUi(instruction, display)
        refreshMessages()
        scrollAgentPanelIntoView()
        agentJob?.cancel()
        agentJob = lifecycleScope.launch(Dispatchers.IO) {
            var lastSay = ""
            val result = AgentEngine.runTask(this@AiActivity, instruction) { update ->
                if (update.status.isNotBlank()) lastSay = update.status
                if (update.summary.isNotBlank()) lastSay = update.summary
                onAgentStepUi(update)
            }
            withContext(Dispatchers.Main) {
                agentRunning = false
                AgentStopButton.hide()
                if (::thinkingPanel.isInitialized && thinkingPanel.visibility == View.VISIBLE) {
                    refreshThinkingPanel()
                }
                if (::avatar.isInitialized) {
                    avatar.state = agentFinishState(result)
                }
                if (::stopTaskButton.isInitialized) stopTaskButton.visibility = View.GONE
                setThinking(false)
                // Always a closing line, whichever way it ended.
                val closing = result.getOrElse {
                    if (lastSay.isNotBlank()) lastSay
                    else "The agent could not finish: ${it.message ?: "unknown error"}"
                }
                // A task that failed or ran out of steps invites a retry: say
                // "try again" and it runs the same instruction once more.
                val failed = result.isFailure || "ran out of steps" in closing ||
                    closing.startsWith("The agent stopped") || closing.startsWith("I ran out")
                if (closing.isNotBlank()) {
                    appendAssistant(
                        if (failed) "$closing\n\nSay \"try again\" and I will run that task once more."
                        else closing
                    )
                }
                // Blocked on the accessibility service: offer to open those
                // settings right here, so the user can turn Strata on and go
                // straight back to the task.
                if (result.isFailure && "accessibility" in closing.lowercase()) {
                    NovaUi.confirm(
                        this@AiActivity, "Accessibility needed",
                        "The agent drives the screen through Strata's accessibility service, " +
                            "which is off. Turn it on and the task will run.",
                        "Open Accessibility settings"
                    ) {
                        runCatching {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    }
                }
                // The agent may have changed my avatar (or name) on the way.
                refreshHeader()
                if (!resumed) FeatureStore.notifyAi(this@AiActivity, "Agent finished", closing)
            }
        }
    }

    private fun appendUser(text: String) {
        if (text.isBlank()) return
        val temp = tempChat
        if (temp != null) {
            tempChat = temp.copy(messages = temp.messages + FeatureStore.ChatMsg("user", text))
            return
        }
        val chat = FeatureStore.chats(this).firstOrNull { it.id == chatId } ?: FeatureStore.mainChat(this)
        FeatureStore.putChat(this, chat.copy(messages = chat.messages + FeatureStore.ChatMsg("user", text)))
    }

    // -- Streaming bubble -----------------------------------------------------
    // A plain bubble at the chat's end holding the reply's text so far,
    // updated on a throttle from whichever thread the stream arrives on.
    // The stored, formatted reply replaces it wholesale when it lands.
    // Nothing is shown until there is text: an empty bubble on send is noise,
    // and a reply that never streams (final-results-only, a fallback) never
    // shows one at all.

    /** Marks a stream as running; the bubble itself appears with its first text. */
    private fun showLiveBubble() {
        clearLiveBubble()
        liveBubbleActive = true
    }

    @Suppress("MagicNumber")
    private fun ensureLiveBubbleView() {
        if (liveBubbleView != null || !::messagesColumn.isInitialized) return
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_nova_bubble_ai)
            setPadding(
                NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 10),
                NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 10)
            )
        }
        val text = TextView(this).apply {
            textSize = 15f
            setTextColor(android.graphics.Color.WHITE)
            setLineSpacing(0f, 1.32f)
        }
        bubble.addView(text)
        val widthPixels = resources.displayMetrics.widthPixels
        messagesColumn.addView(
            bubble,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                width = (widthPixels * 0.78f).toInt()
                marginStart = NovaUi.dp(this@AiActivity, 44)
                topMargin = NovaUi.dp(this@AiActivity, 4)
            }
        )
        liveBubbleView = bubble
        liveBubbleText = text
        text.text = livePartialLatest
        scrollChatToBottom()
    }

    // Runs on the stream's IO thread: it only records the text and schedules
    // the (throttled) main-thread tick that does the view work — never touch
    // the hierarchy from here.
    private fun updateLivePartial(partial: String) {
        livePartialLatest = partial
        if (partial.isBlank()) return
        if (livePartialScheduled) return
        livePartialScheduled = true
        liveBubbleHandler.postDelayed(liveBubbleTick, LIVE_PARTIAL_THROTTLE_MS)
    }

    private fun clearLiveBubble() {
        liveBubbleActive = false
        liveBubbleHandler.removeCallbacks(liveBubbleTick)
        livePartialScheduled = false
        liveBubbleView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        liveBubbleView = null
        liveBubbleText = null
        livePartialLatest = ""
    }

    private fun scrollChatToBottom() {
        if (!::messagesColumn.isInitialized) return
        messagesColumn.post {
            var parent = messagesColumn.parent
            while (parent != null) {
                if (parent is ScrollView) {
                    parent.scrollTo(0, messagesColumn.bottom)
                    break
                }
                parent = parent.parent
            }
        }
    }

    // Every assistant line lands here. One carrying invented card
    // markers (APP_CARD_JSON, a raw {"query": ...} tool blob) is first
    // cleaned off-thread — fakes stripped, real fetched cards appended
    // by the media system — and only then stored and shown.
    private fun appendAssistant(text: String) {
        if (text.isBlank()) return
        if (MediaSearch.hasFakeReplyMarkers(text)) {
            runCatching {
                lifecycleScope.launch(Dispatchers.IO) {
                    val clean = MediaSearch.sanitizeAssistantReply(applicationContext, text)
                    withContext(Dispatchers.Main) { appendAssistantNow(clean) }
                }
            }.onFailure { appendAssistantNow(MediaSearch.stripFakeReplyMarkers(text)) }
            return
        }
        appendAssistantNow(text)
    }

    private fun appendAssistantNow(text: String) {
        if (text.isBlank()) return
        val temp = tempChat
        if (temp != null) {
            tempChat = temp.copy(messages = temp.messages + FeatureStore.ChatMsg("assistant", text))
        } else {
            val chat = FeatureStore.chats(this).firstOrNull { it.id == chatId } ?: FeatureStore.mainChat(this)
            if (chat.messages.lastOrNull()?.text != text) {
                FeatureStore.putChat(this, chat.copy(messages = chat.messages + FeatureStore.ChatMsg("assistant", text)))
            }
        }
        refreshMessages()
    }

    // -- Temporary chat --------------------------------------------------------

    private fun refreshTempRow() {
        if (!::tempRow.isInitialized) return
        tempRow.removeAllViews()
        if (tempChat == null) { tempRow.visibility = View.GONE; return }
        tempRow.visibility = View.VISIBLE
        tempRow.addView(NovaUi.body(this,
            "Temporary chat. Nothing here is saved or remembered, and it disappears when you leave it.", 13f))
        val row = NovaUi.row(this)
        val personalize = CheckBox(this).apply {
            text = "Personalize (use my memory, still save nothing)"
            isChecked = tempPersonalized
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked -> tempPersonalized = checked }
        }
        row.addView(personalize, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(NovaUi.smallButton(this, "Add as side chat") { promoteTemp() })
        row.addView(NovaUi.smallButton(this, "Discard") {
            tempChat = null; refreshHeader(); refreshMessages(); toast("Temporary chat deleted.")
        })
        tempRow.addView(row)
    }

    private fun promoteTemp() {
        val temp = tempChat ?: return
        val side = FeatureStore.newSideChat(this, "Side chat")
        FeatureStore.putChat(this, side.copy(title = "From temporary", messages = temp.messages))
        tempChat = null
        chatId = side.id
        refreshHeader(); refreshMessages()
        toast("Saved as a side chat. Everything in it is now part of my memory of our conversations.")
    }

    // -- Dialogs ----------------------------------------------------------------

    // Button actions never take the screen down: a failure becomes a
    // readable toast instead of a crash.
    private fun safeAction(label: String, block: () -> Unit) {
        runCatching { block() }.onFailure {
            toast("$label failed: ${it.message ?: "unknown error"}")
        }
    }

    private fun dialog(title: String, view: View): android.app.Dialog {
        NovaUi.darkCard(this, view)
        return NovaUi.dialog(this, title, view)
    }

    private fun showNameSetup(editing: Boolean = false) {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this, "What should I be called? Pick one or write your own. You can rename me later."))
        val nameInput = NovaUi.input(this, "Name")
        nameInput.setText(FeatureStore.aiName(this))
        val suggestions = NovaUi.row(this)
        FeatureStore.NAME_SUGGESTIONS.forEach { suggestion ->
            suggestions.addView(NovaUi.smallButton(this, suggestion) { nameInput.setText(suggestion) })
        }
        val scroll = android.widget.HorizontalScrollView(this).apply { addView(suggestions) }
        column.addView(scroll)
        column.addView(nameInput)
        // (name field)
        column.addView(NovaUi.body(this, "Avatar colour"))
        val colors = listOf(
            "#7C8CFF" to "Indigo", "#2EC4B6" to "Teal", "#FF8C42" to "Orange",
            "#EF476F" to "Rose", "#8AC926" to "Green", "#FFD166" to "Amber"
        )
        val colorRow = NovaUi.row(this)
        var chosen = FeatureStore.aiAvatarColor(this)
        colors.forEach { (hex, label) ->
            colorRow.addView(NovaUi.smallButton(this, label) {
                chosen = hex; FeatureStore.setAiAvatarColor(this, hex); refreshHeader()
            })
        }
        column.addView(colorRow)
        column.addView(NovaUi.body(this, "Avatar style (long-press my avatar in chat to change later)"))
        AVATAR_STYLES.chunked(4).forEach { chunk ->
            val styleRow = NovaUi.row(this)
            chunk.forEach { (value, label) ->
                styleRow.addView(NovaUi.smallButton(this, label) {
                    FeatureStore.setAvatarStyle(this, value)
                    FeatureStore.clearDiceBearAvatar(this)
                    refreshHeader()
                    refreshMessages()
                })
            }
            column.addView(styleRow)
        }
        column.addView(NovaUi.body(this, "Or a DiceBear face — tap to wear it:"))
        val diceScroll = android.widget.HorizontalScrollView(this)
        fun refillDice() {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            DiceBear.randomBatch(6, seed = FeatureStore.aiName(this@AiActivity).ifBlank { null })
                .forEach { config -> row.addView(diceThumb(config, onSelect = { chosen -> saveDiceAvatar(chosen) })) }
            diceScroll.removeAllViews()
            diceScroll.addView(row)
        }
        refillDice()
        column.addView(diceScroll)
        column.addView(NovaUi.smallButton(this, "More faces") { refillDice() })
        var dlg: android.app.Dialog? = null
        column.addView(NovaUi.button(this, "Save name") {
            val value = nameInput.text.toString().trim()
            if (value.isNotBlank()) {
                FeatureStore.setAiName(this, value)
                if (chosen.isNotBlank()) FeatureStore.setAiAvatarColor(this, chosen)
                dlg?.dismiss()
                refreshHeader(); refreshMessages()
                toast("I am $value now.")
            } else toast("Write a name first.")
        })
        dlg = NovaUi.dialog(
            this, if (editing) "Rename the assistant" else "Meet your assistant", column
        )
        dlg?.setCancelable(editing)
    }

    private fun showAvatarPicker() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this,
            "Pick my face. DiceBear suggestions first — tap one and it's saved. " +
                "Or describe one and I will design it. I also change it when you ask in chat or tell the agent to."))
        // The choice being previewed: a DiceBear config, a built-in style,
        // or (untouched) whatever is already saved.
        var draftDice: DiceBearConfig? = null
        var draftStyle: String? = null
        val preview = AgentAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, 96), NovaUi.dp(this@AiActivity, 96)
            )
            applyCurrent(this@AiActivity)
            name = FeatureStore.aiName(this@AiActivity).ifBlank { "Strata" }
            val hex = FeatureStore.aiAvatarColor(this@AiActivity)
            if (hex.isNotBlank()) runCatching { accentColor = Color.parseColor(hex) }
        }
        val previewRow = NovaUi.row(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
        previewRow.addView(preview)
        column.addView(previewRow)
        fun selectDice(config: DiceBearConfig) {
            draftDice = config
            draftStyle = null
            preview.showDiceBear(config)
        }
        fun selectBuiltin(style: String) {
            draftStyle = style
            draftDice = null
            preview.showBuiltin(style)
        }
        // DiceBear suggestions, an AI-designed face, then the drawn styles.
        // Tapping a suggestion wears it right away (and it sticks).
        avatarDiceSection(column) { config -> selectDice(config); saveDiceAvatar(config) }
        avatarAiSection(column) { config -> selectDice(config) }
        avatarOptionsSection(column) { style -> selectBuiltin(style) }
        var dlg: android.app.Dialog? = null
        column.addView(NovaUi.button(this, "Build my own avatar…") {
            dlg?.dismiss()
            showAvatarBuilder()
        })
        column.addView(NovaUi.smallButton(this, "Rename me") { showNameSetup(editing = true) })
        column.addView(NovaUi.button(this, "Save avatar") {
            draftDice?.let { config ->
                FeatureStore.setDiceBearAvatar(this@AiActivity, config)
                FeatureStore.setDiceBearDraft(this@AiActivity, config)
            }
            draftStyle?.let { style ->
                FeatureStore.setAvatarStyle(this@AiActivity, style)
                FeatureStore.clearDiceBearAvatar(this@AiActivity)
            }
            refreshHeader()
            refreshMessages()
            if (draftDice != null || draftStyle != null) toast("Avatar saved — that's me now.")
            dlg?.dismiss()
        })
        dlg = dialog("Avatar", column)
    }

    // The DiceBear section of the avatar picker: a random suggestion grid
    // (fresh batch on "More suggestions"); tapping a face previews it.
    private fun avatarDiceSection(column: LinearLayout, onSelect: (DiceBearConfig) -> Unit) {
        column.addView(NovaUi.title(this, "DiceBear", 17f))
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(grid)
        val status = NovaUi.body(this, "Loading suggestions…", 13f)
        column.addView(status)
        loadDiceBatch(grid, status, onSelect)
        column.addView(NovaUi.smallButton(this, "More suggestions") {
            loadDiceBatch(grid, status, onSelect)
        })
    }

    private fun loadDiceBatch(
        grid: LinearLayout,
        status: TextView,
        onSelect: (DiceBearConfig) -> Unit
    ) {
        status.text = "Loading suggestions…"
        grid.removeAllViews()
        var failures = 0
        val batch = DiceBear.randomBatch(
            DICE_BATCH_COUNT,
            seed = FeatureStore.aiName(this).ifBlank { null }
        )
        batch.chunked(DICE_GRID_COLS).forEach { chunk ->
            val row = NovaUi.row(this)
            chunk.forEach { config ->
                row.addView(diceThumb(config, onSelect, onFail = {
                    failures += 1
                    if (failures == 1) status.text = "Some faces did not load — check the connection."
                }))
            }
            grid.addView(row)
        }
        if (failures == 0) status.text = "Tap a face to wear it."
    }

    // Thumbs sized to actually fit the dialog width: four across with
    // gaps, capped at the usual size and floored so faces stay tappable
    // on narrow phones (the F21 Pro is 240dp wide — a fixed 64dp thumb
    // ran off the edge).
    @Suppress("MagicNumber")
    private fun diceThumbSizePx(): Int {
        val density = resources.displayMetrics.density
        val screenDp = resources.displayMetrics.widthPixels / density
        val usable = screenDp - DICE_DIALOG_INSET_DP
        val perThumb = (usable / DICE_GRID_COLS) - DICE_THUMB_GAP_DP
        return NovaUi.dp(this@AiActivity, perThumb.toInt().coerceIn(DICE_THUMB_MIN_DP, DICE_THUMB_DP))
    }

    // A DiceBear face tile: a neutral placeholder (the style's initial) under
    // the render, so a slow or dead network never shows an empty box. The
    // bitmap is fetched at the shared size so one cache serves every surface.
    @Suppress("MagicNumber")
    private fun diceThumb(
        config: DiceBearConfig,
        onSelect: (DiceBearConfig) -> Unit,
        onFail: (() -> Unit)? = null
    ): View {
        val sizePx = diceThumbSizePx()
        val placeholder = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(sizePx, sizePx)
            gravity = Gravity.CENTER
            text = config.style.take(1).uppercase()
            textSize = 24f
            setTextColor(0xCCFFFFFF.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x33445566)
            }
        }
        val face = android.widget.ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(sizePx, sizePx)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            visibility = View.INVISIBLE
            contentDescription = config.style
        }
        val cell = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                marginEnd = NovaUi.dp(this@AiActivity, DICE_THUMB_GAP_DP)
                bottomMargin = NovaUi.dp(this@AiActivity, DICE_THUMB_GAP_DP)
            }
            isClickable = true
            contentDescription = config.style
            setOnClickListener { onSelect(config) }
            addView(placeholder)
            addView(face)
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = DiceBear.fetchBitmap(this@AiActivity, config)
            withContext(Dispatchers.Main) {
                if (bitmap != null) {
                    face.setImageBitmap(bitmap)
                    face.visibility = View.VISIBLE
                    placeholder.visibility = View.GONE
                } else {
                    // Still tappable — saving a face that failed to load
                    // retries the fetch when it is next drawn.
                    onFail?.invoke()
                }
            }
        }
        return cell
    }


    private fun saveDiceAvatar(config: DiceBearConfig) {
        FeatureStore.setDiceBearAvatar(this, config)
        FeatureStore.setDiceBearDraft(this, config)
        refreshHeader()
        refreshMessages()
        toast("Avatar saved.")
    }

    // The Create-with-AI section of the avatar picker: describe a face,
    // the assistant designs it, the preview shows it.
    private fun avatarAiSection(column: LinearLayout, onSelect: (DiceBearConfig) -> Unit) {
        column.addView(NovaUi.title(this, "Create with AI", 17f))
        val describe = EditText(this).apply {
            hint = "A pixel-art robot with blue eyes…"
            setSingleLine(true)
            setTextColor(NovaUi.primaryText(this@AiActivity))
        }
        column.addView(describe)
        val status = NovaUi.body(this, "", 13f)
        column.addView(NovaUi.button(this, "Create avatar") {
            val text = describe.text?.toString().orEmpty().trim()
            if (text.isBlank()) {
                toast("Describe the avatar first.")
                return@button
            }
            status.text = "Thinking of a face…"
            lifecycleScope.launch {
                val config = diceBearFromAi(text)
                withContext(Dispatchers.Main) {
                    onSelect(config)
                    status.text = "A ${config.style} — Save it, or describe changes and create again."
                }
            }
        })
        column.addView(status)
    }

    // Avatar Options: the original drawn styles, as alternatives.
    private fun avatarOptionsSection(column: LinearLayout, onSelect: (String) -> Unit) {
        column.addView(NovaUi.title(this, "Avatar Options", 17f))
        column.addView(NovaUi.body(this,
            "The built-in drawn faces. Picking one replaces the DiceBear avatar.", 13f))
        AVATAR_STYLES.chunked(4).forEach { chunk ->
            val row = NovaUi.row(this)
            chunk.forEach { (value, label) ->
                row.addView(NovaUi.smallButton(this, label) { onSelect(value) })
            }
            column.addView(row)
        }
    }

    // A DiceBear config designed by the assistant from a description: the
    // model answers with one JSON object (the same AVATAR_JSON shape chat
    // uses), validated against the known styles/options; anything unusable
    // falls back to the keyword design, so Create always yields a face.
    private suspend fun diceBearFromAi(description: String): DiceBearConfig {
        val prompt = "Design a DiceBear avatar for this description: \"$description\". " +
            "Reply with ONLY one JSON object like " +
            "{\"style\":\"pixel-art\",\"seed\":\"Strata\"," +
            "\"options\":{\"backgroundColor\":\"60a5fa\",\"radius\":50}}. " +
            "Style must be one of: adventurer, big-smile, bottts, dylan, fun-emoji, lorelei, micah, " +
            "miniavs, notionists, open-peeps, personas, pixel-art, avataaars, thumbs. " +
            "Options only from: backgroundColor (hex without #, or omit), eyes, hair, hairColor, " +
            "skinColor, glasses, radius. Seed: one short memorable word."
        val raw = AiEngine.askOnce(this, prompt).getOrNull()
        val config = raw?.let { text ->
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start >= 0 && end > start) {
                runCatching {
                    DiceBearConfig.fromJson(JSONObject(text.substring(start, end + 1)))
                }.getOrNull()
            } else {
                null
            }
        }
        return config ?: DiceBear.fromDescription(
            description,
            base = FeatureStore.diceBearDraft(this) ?: FeatureStore.diceBearConfig(this)
        )
    }

    // The DiceBear design carried in an assistant reply (its AVATAR_JSON
    // line), or null when the reply carries none.
    // Every DiceBear design in this reply, in order (the model may offer
    // several when asked for options), capped so a chatty reply can't
    // flood the column with cards.
    private fun avatarConfigsFromText(text: String): List<DiceBearConfig> =
        AVATAR_JSON_REGEX.findAll(text)
            .mapNotNull { match ->
                runCatching { DiceBearConfig.fromJson(JSONObject(match.groupValues[1])) }.getOrNull()
            }
            .take(MAX_AVATAR_CARDS)
            .toList()

    // The reply as it should read: the AVATAR_JSON/CHART_JSON lines and the
    // MEDIA_CARD_JSON markers (with their payloads, which may run over
    // several lines) are machinery, not prose, so they come out — their
    // cards show instead.
    private fun stripAvatarMarker(text: String): String {
        val kept = StringBuilder()
        var copied = 0
        mediaCardJsonRanges(text).forEach { range ->
            kept.append(text, copied, range[MEDIA_RANGE_MARKER])
            var after = range[MEDIA_RANGE_END] + 1
            // Swallow the newline the card's line ended with, so no blank
            // line is left where it was.
            if (after < text.length && text[after] == '\n') after++
            copied = after
        }
        kept.append(text, copied, text.length)
        return kept.toString().lineSequence()
            .filter { !it.contains(AVATAR_JSON_MARKER) && !it.startsWith(CHART_JSON_MARKER) }
            .joinToString("\n")
            .trim()
    }

    // Every "MEDIA_CARD_JSON:" marker in a reply together with its JSON
    // object, brace-matched and string-aware: a card written across several
    // lines (or holding braces inside its text) is read whole, where the old
    // single-line regex left it showing as raw text. Each range is
    // [markerStart, jsonStart, jsonEnd]. The brace walker is inherently
    // branchy (string/escape/depth states), so the complexity suppresses are
    // the honest description of it.
    @Suppress("NestedBlockDepth", "CyclomaticComplexMethod")
    private fun mediaCardJsonRanges(text: String): List<IntArray> {
        val ranges = mutableListOf<IntArray>()
        var searchFrom = 0
        while (searchFrom < text.length) {
            val markerAt = text.indexOf(MEDIA_CARD_JSON_MARKER, searchFrom)
            if (markerAt < 0) break
            var jsonStart = markerAt + MEDIA_CARD_JSON_MARKER.length
            while (jsonStart < text.length && text[jsonStart].isWhitespace()) jsonStart++
            if (jsonStart >= text.length || text[jsonStart] != '{') {
                searchFrom = markerAt + MEDIA_CARD_JSON_MARKER.length
                continue
            }
            var depth = 0
            var inString = false
            var escaped = false
            var end = -1
            var k = jsonStart
            while (k < text.length) {
                val c = text[k]
                when {
                    escaped -> escaped = false
                    inString && c == '\\' -> escaped = true
                    c == '"' -> inString = !inString
                    !inString && c == '{' -> depth++
                    !inString && c == '}' -> {
                        depth--
                        if (depth == 0) {
                            end = k
                            break
                        }
                    }
                }
                k++
            }
            if (end >= 0) {
                ranges += intArrayOf(markerAt, jsonStart, end)
                searchFrom = end + 1
            } else {
                searchFrom = markerAt + MEDIA_CARD_JSON_MARKER.length
            }
        }
        return ranges
    }

    private fun chartConfigsFromText(text: String): List<LiveLookup.ChartData> =
        CHART_JSON_REGEX.findAll(text)
            .mapNotNull { match ->
                runCatching { LiveLookup.ChartData.fromJson(JSONObject(match.groupValues[1])) }.getOrNull()
            }
            .toList()

    // The media cards carried in an assistant reply (its MEDIA_CARD_JSON
    // markers, one per card — single- or multi-line), capped so a reply
    // cannot flood the column.
    private fun mediaCardsFromText(text: String): List<MediaCard> =
        mediaCardJsonRanges(text)
            .mapNotNull { range ->
                val json = text.substring(range[MEDIA_RANGE_JSON_START], range[MEDIA_RANGE_END] + 1)
                runCatching { MediaCard.fromJson(JSONObject(json)) }.getOrNull()
            }
            .take(MediaCard.maxCards())
            .toList()

    // A live price chart under its reply: drag across it to inspect any day.
    @Suppress("MagicNumber")
    private fun addChartCard(content: LinearLayout, chart: LiveLookup.ChartData) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            NovaUi.cardBackground(this@AiActivity, this)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
            setPadding(
                NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 8),
                NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 8)
            )
        }
        card.addView(NovaUi.body(this, chart.label, 13f, NovaUi.primaryText(this)))
        val view = StockChartView(this).apply { data = chart }
        card.addView(view, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 150)
        ))
        content.addView(card)
    }

    // -- Media cards ----------------------------------------------------------------

    // The dispatcher: each mediaType has its own card; anything unknown still
    // shows (its title, subtitle, and link when it has one) rather than
    // swallowing the reply whole.
    private fun addMediaCard(content: LinearLayout, card: MediaCard) {
        when (card.mediaType) {
            MediaCard.TYPE_AUDIO -> addAudioCard(content, card)
            MediaCard.TYPE_VIDEO -> addVideoCard(content, card)
            MediaCard.TYPE_APK -> addApkCard(content, card)
            MediaCard.TYPE_EBOOK -> addEbookCard(content, card)
            MediaCard.TYPE_WALLPAPER -> addWallpaperCard(content, card)
            MediaCard.TYPE_IMAGE -> addImageCard(content, card)
            MediaCard.TYPE_SYSTEM_CONTROL -> addSystemControlCard(content, card)
            MediaCard.TYPE_LOCAL_FINDER -> addLocalFinderCard(content, card)
            MediaCard.TYPE_UTILITY -> addUtilityCard(content, card)
            MediaCard.TYPE_CONVERTER -> addConverterCard(content, card)
            else -> addGenericMediaCard(content, card)
        }
    }

    // The shell every card starts from: a rounded column with the
    // artwork-and-title header on top (artwork optional).
    @Suppress("NestedBlockDepth", "MagicNumber", "CyclomaticComplexMethod")
    private fun mediaCardShell(card: MediaCard, artworkPx: Int): LinearLayout {
        val cardView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            NovaUi.cardBackground(this@AiActivity, this)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
            setPadding(
                NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 8),
                NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 8)
            )
        }
        if (card.title.isNotBlank() || card.subtitle.isNotBlank()) {
            val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val isApk = card.mediaType == MediaCard.TYPE_APK
            val installedIcon = if (isApk) installedAppIconBitmap(card.packageName) else null
            if (artworkPx > 0 && (card.artworkUrl.isNotBlank() || isApk)) {
                val art = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundResource(R.drawable.bg_nova_chip)
                    // Rounded artwork tile, clipped by its own outline.
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(
                            view: View, outline: android.graphics.Outline
                        ) {
                            val radius = NovaUi.dp(this@AiActivity, 12).toFloat()
                            outline.setRoundRect(0, 0, view.width, view.height, radius)
                        }
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        NovaUi.dp(this@AiActivity, artworkPx), NovaUi.dp(this@AiActivity, artworkPx)
                    ).apply { rightMargin = NovaUi.dp(this@AiActivity, 10) }
                }
                // An apk card always shows its icon: the installed app's own
                // when it is on the phone, else the fetched artwork, else a
                // monogram tile (GitHub releases publish no icon URL).
                if (installedIcon != null) {
                    art.setImageBitmap(installedIcon)
                } else if (isApk) {
                    art.setImageBitmap(monogramBitmap(card.title))
                    card.artworkUrl.takeIf { it.isNotBlank() }?.let { loadMediaArtwork(it, art) }
                } else {
                    loadMediaArtwork(card.artworkUrl, art)
                }
                header.addView(art)
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            if (card.title.isNotBlank()) {
                texts.addView(NovaUi.body(this, card.title, 15f, NovaUi.primaryText(this)).apply {
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                })
            }
            if (card.subtitle.isNotBlank()) {
                texts.addView(NovaUi.body(this, card.subtitle, 12f, NovaUi.secondaryText(this)))
            }
            header.addView(
                texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            cardView.addView(header)
        }
        return cardView
    }

    // The installed app's own icon as a bitmap, for an apk card whose app is
    // already on the phone. Null when it is not installed.
    private fun installedAppIconBitmap(packageName: String): Bitmap? {
        if (packageName.isBlank()) return null
        return runCatching {
            val drawable = packageManager.getApplicationIcon(packageName)
            val size = NovaUi.dp(this, 96).coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }

    // A monogram tile for an app with no icon to show: the title's first
    // letter on a colour picked from its name (the same idea as the apps
    // area's letter tiles), so an apk card always carries an icon.
    @Suppress("MagicNumber")
    private fun monogramBitmap(title: String): Bitmap {
        val size = 144
        val palette = intArrayOf(
            0xFF3E6AE1.toInt(), 0xFF1F9D66.toInt(), 0xFF8A4FE8.toInt(),
            0xFFD97706.toInt(), 0xFFDB2777.toInt(), 0xFF0891B2.toInt()
        )
        val color = palette[(title.hashCode() and 0x7FFFFFFF) % palette.size]
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.color = android.graphics.Color.WHITE
        paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
        paint.textSize = size * 0.52f
        paint.textAlign = android.graphics.Paint.Align.CENTER
        val letter = title.trim().firstOrNull()?.uppercase() ?: "?"
        canvas.drawText(letter, size / 2f, size / 2f + size * 0.19f, paint)
        return bitmap
    }

    // A card's artwork through the chat's own picture cache and fetch (the
    // same files and retries the embedded pictures use), downsampled; a
    // picture that will not load leaves the chip background, nothing more.
    private fun loadMediaArtwork(url: String, target: ImageView) {
        val file = chatImageFile(url)
        if (file.exists() && file.length() > 0) {
            val cached = runCatching { decodeSampled(file.readBytes(), ARTWORK_MAX_PX) }.getOrNull()
            if (cached != null) {
                target.setImageBitmap(cached)
                return
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val bytes = fetchImageBytes(url)
            val bitmap = bytes?.let { decodeSampled(it, ARTWORK_MAX_PX) }
            if (bytes != null && bitmap != null) runCatching { file.writeBytes(bytes) }
            withContext(Dispatchers.Main) {
                if (bitmap != null) target.setImageBitmap(bitmap)
            }
        }
    }

    // An audio card: artwork, title, the wave, transport controls, a
    // scrubbable bar (hidden for live radio), and a Download button. It
    // plays through the chat's one ExoPlayer — starting it pauses whatever
    // played before — and a rebuild rebinds to the player via mediaActiveUrl.
    @Suppress("MagicNumber", "CyclomaticComplexMethod", "LongMethod")
    private fun addAudioCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 56)
        val wave = MediaWaveView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 34)
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 8) }
        }
        cardView.addView(wave)
        val controls = NovaUi.row(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
        }
        val playing = mediaActiveUrl == card.streamOrDownloadUrl && isPlayerPlaying()
        val positionLabel = NovaUi.body(this, "", 11.5f, NovaUi.secondaryText(this))
        val errorLabel = NovaUi.body(this, "", 11.5f, NovaUi.secondaryText(this)).apply {
            visibility = View.GONE
        }
        var seekBar: android.widget.SeekBar? = null
        if (!card.isLiveStream && card.streamOrDownloadUrl.isNotBlank()) {
            seekBar = android.widget.SeekBar(this).apply {
                max = 1000
                // A light thumb and track on the card's dark plate, so the
                // bar reads as part of the player instead of a system widget.
                runCatching {
                    val tint = android.content.res.ColorStateList.valueOf(
                        android.graphics.Color.WHITE
                    )
                    progressTintList = tint
                    thumbTintList = tint
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        bar: android.widget.SeekBar, progress: Int, fromUser: Boolean
                    ) {
                        if (fromUser && mediaActiveUrl == card.streamOrDownloadUrl) {
                            exoPlayer?.seekTo(durationMs() * progress / 1000)
                        }
                    }
                    override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
                    override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
                })
            }
        }
        // Created empty, then wired: the handler needs the button itself,
        // which a lambda inside its own initializer cannot name.
        val playButton = NovaUi.smallButton(this, if (playing) "Pause" else "Play") {}
        playButton.apply {
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(
                NovaUi.dp(this@AiActivity, 26), NovaUi.dp(this@AiActivity, 10),
                NovaUi.dp(this@AiActivity, 26), NovaUi.dp(this@AiActivity, 10)
            )
        }
        playButton.setOnClickListener {
            toggleAudioPlayback(card, playButton, wave, seekBar, positionLabel, errorLabel)
        }
        controls.addView(playButton)
        if (!card.isLiveStream && card.streamOrDownloadUrl.isNotBlank()) {
            controls.addView(NovaUi.smallButton(this, "-15s") { skipMedia(-15_000) })
            controls.addView(NovaUi.smallButton(this, "+30s") { skipMedia(30_000) })
        }
        cardView.addView(controls)
        cardView.addView(positionLabel)
        seekBar?.let { cardView.addView(it) }
        cardView.addView(errorLabel)
        if (!card.isLiveStream && card.streamOrDownloadUrl.isNotBlank()) {
            val actions = NovaUi.row(this)
            actions.addView(NovaUi.smallButton(this, "Download") { downloadMediaCard(card) })
            cardView.addView(actions)
        }
        content.addView(cardView)
        // A rebuild while this card plays: rebind the poller to its views.
        if (mediaActiveUrl == card.streamOrDownloadUrl && isPlayerPlaying()) {
            activeAudioUi = AudioCardUi(playButton, wave, seekBar, positionLabel, errorLabel)
            wave.active = true
            startMediaPoller()
        }
    }

    private fun isPlayerPlaying(): Boolean =
        exoPlayer?.isPlaying == true || exoPlayer?.playbackState == Player.STATE_BUFFERING

    private fun durationMs(): Long = (exoPlayer?.duration ?: 0L).coerceAtLeast(0L)

    // Play/pause for an audio card: starting a new URL stops the old card's
    // views (its wave settles, its button says Play) before the player moves.
    @Suppress("LongParameterList")
    private fun toggleAudioPlayback(
        card: MediaCard,
        playButton: TextView,
        wave: MediaWaveView,
        seekBar: android.widget.SeekBar?,
        positionLabel: TextView,
        errorLabel: TextView? = null
    ) {
        val url = card.streamOrDownloadUrl
        if (url.isBlank()) return
        // Same URL, live player: pause/resume. Same URL but the player fell
        // to IDLE (it errored or ended): fall through and set the item fresh.
        if (mediaActiveUrl == url && exoPlayer != null &&
            exoPlayer?.playbackState != Player.STATE_IDLE
        ) {
            if (exoPlayer?.isPlaying == true) {
                exoPlayer?.pause()
                playButton.text = "Play"
                wave.active = false
                stopMediaPoller()
            } else {
                exoPlayer?.play()
                playButton.text = "Pause"
                wave.active = true
                errorLabel?.visibility = View.GONE
                // Re-point the poller at THESE views: a rebuild while the
                // player sat paused left activeAudioUi on views that are
                // gone, and the bar would have followed ghosts.
                activeAudioUi =
                    AudioCardUi(playButton, wave, seekBar, positionLabel, errorLabel)
                startMediaPoller()
            }
            return
        }
        // A different card (or the first play): the old one stands down.
        activeAudioUi?.let { old ->
            old.playButton.text = "Play"
            old.wave.active = false
        }
        val player = ensurePlayer()
        mediaActiveUrl = url
        activeMediaTitle = card.title
        activeMediaIsVideo = false
        errorLabel?.visibility = View.GONE
        playButton.text = "Loading…"
        wave.active = true
        activeAudioUi = AudioCardUi(playButton, wave, seekBar, positionLabel, errorLabel)
        // Resolve at the moment of use: Audius endpoints sign a fresh direct
        // URL per request (valid ~2h), so a URL stored on the card at search
        // time is dead by the time the user taps Play tomorrow. Resolving
        // here (one ranged read on IO) is what keeps old cards playable;
        // direct files (podcasts, Archive) resolve to themselves.
        lifecycleScope.launch {
            val fresh = withContext(Dispatchers.IO) { MediaFetchers.resolveFreshUrl(url) }
            withContext(Dispatchers.Main) {
                if (mediaActiveUrl != url) return@withContext // another card took over
                player.setMediaItem(MediaItem.fromUri(fresh))
                player.prepare()
                player.play()
                playButton.text = "Pause"
                startMediaPoller()
            }
        }
    }

    private fun skipMedia(deltaMs: Long) {
        val player = exoPlayer ?: return
        val target = (player.currentPosition + deltaMs).coerceIn(0L, durationMs().coerceAtLeast(0L))
        player.seekTo(target)
    }

    // The chat's one player, created on first use. Its error listener is the
    // difference between a dead button and an answer: a stream that will
    // not play (a signed URL gone stale, an undecodable codec) resets the
    // card's controls, says so on the card, and clears the active URL so
    // the next tap starts the media item fresh instead of resuming a corpse.
    private fun ensurePlayer(): ExoPlayer = exoPlayer ?: ExoPlayer.Builder(this).build().also {
        exoPlayer = it
        it.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                onMediaPlaybackError()
            }
        })
    }

    // A stream that will not play: an archive.org file gets one fresh
    // try first — its download servers fail in bursts (503 pages where
    // the media should be), and the item's metadata names a working
    // alternate server to aim at directly. Anything else, or a second
    // failure, lands on the card's own error line.
    private fun onMediaPlaybackError() {
        val player = exoPlayer
        val url = mediaActiveUrl?.takeIf { "archive.org" in it }
        if (player != null && url != null && mediaRetryUrls.add(url)) {
            val wasReady = player.playWhenReady
            lifecycleScope.launch(Dispatchers.IO) {
                val fresh = freshArchiveUrl(url)
                withContext(Dispatchers.Main) {
                    if (fresh != null && mediaActiveUrl == url) {
                        mediaActiveUrl = fresh
                        player.setMediaItem(MediaItem.fromUri(fresh))
                        player.prepare()
                        player.playWhenReady = wasReady
                    } else {
                        retryMediaByTitle(player, url, wasReady)
                    }
                }
            }
            return
        }
        val current = mediaActiveUrl
        if (player != null && current != null) {
            retryMediaByTitle(player, current, player.playWhenReady)
            return
        }
        showMediaError()
    }

    // Last resort for a stream that will not play: search its title
    // again and play what the fetchers verify this time — a whole
    // archive item can be gone while a living copy sits elsewhere.
    // Once per title, so a genuinely missing file still ends in the
    // card's own error line rather than a loop.
    private fun retryMediaByTitle(player: ExoPlayer, failedUrl: String, wasReady: Boolean) {
        val title = activeMediaTitle?.takeIf { it.isNotBlank() }
        if (title == null || !mediaRetryUrls.add("title:$title")) {
            showMediaError()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val fresh = titleMediaUrl(title, activeMediaIsVideo)
            withContext(Dispatchers.Main) {
                if (!fresh.isNullOrBlank() && fresh != failedUrl && mediaActiveUrl == failedUrl) {
                    mediaActiveUrl = fresh
                    player.setMediaItem(MediaItem.fromUri(fresh))
                    player.prepare()
                    player.playWhenReady = wasReady
                } else {
                    showMediaError()
                }
            }
        }
    }

    // A verified playable URL re-found by title (the recovery path for
    // both playback and download when the card's own link is dead).
    private fun titleMediaUrl(title: String, isVideo: Boolean): String? {
        val candidate = if (isVideo) {
            MediaFetchers.searchVideos(title).firstOrNull()?.streamOrDownloadUrl
        } else {
            MediaFetchers.searchMusic(title)?.streamUrl
                ?.let { MediaFetchers.resolveFreshUrl(it) }
        } ?: return null
        return candidate.takeIf { MediaFetchers.probePlayable(it, video = isVideo) }
    }

    private fun showMediaError() {
        mediaActiveUrl = null
        activeAudioUi?.let { ui ->
            ui.playButton.text = "Play"
            ui.wave.active = false
            ui.errorLabel?.apply {
                text = "Couldn't play this one. Check your connection, or use Download below."
                visibility = View.VISIBLE
            }
        }
        videoErrorLabel?.apply {
            text = "This video couldn't play here. Download it below, or open it in your browser."
            visibility = View.VISIBLE
        }
        stopMediaPoller()
        toast("Couldn't play that media.")
    }

    // A working direct link for an archive.org file, from the item's
    // metadata alternate locations (the servers that hold it now).
    @Suppress("ReturnCount")
    private fun freshArchiveUrl(url: String): String? {
        val identifier = archiveItemId(url) ?: return null
        val text = MediaFetchers.httpGet("https://archive.org/metadata/$identifier") ?: return null
        val root = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return null
        val servers = root.optJSONObject("alternate_locations")?.optJSONArray("servers") ?: return null
        val server = servers.optJSONObject(0) ?: return null
        val host = server.optString("server")
        val dir = server.optString("dir")
        if (host.isBlank() || dir.isBlank()) return null
        val file = url.substringAfterLast('/').substringBefore('?')
        val decoded = runCatching { java.net.URLDecoder.decode(file, "UTF-8") }.getOrDefault(file)
        val encoded = runCatching {
            java.net.URLEncoder.encode(decoded, "UTF-8").replace("+", "%20")
        }.getOrDefault(file)
        return "https://$host$dir/$encoded"
    }

    // The archive.org item an URL belongs to: /download/<id>/... or a
    // direct <host>/<n>/items/<id>/... link.
    @Suppress("ReturnCount")
    private fun archiveItemId(url: String): String? {
        val parts = url.substringAfter("://", "").substringAfter('/', "").split('/')
        val downloadAt = parts.indexOf("download")
        if (downloadAt >= 0) return parts.getOrNull(downloadAt + 1)?.takeIf { it.isNotBlank() }
        val itemsAt = parts.indexOf("items")
        if (itemsAt >= 0) return parts.getOrNull(itemsAt + 1)?.takeIf { it.isNotBlank() }
        return null
    }

    // While a card plays, its bar and time follow the player; the poller
    // stops itself when playback ends or the views go away.
    private fun startMediaPoller() {
        stopMediaPoller()
        val tick = object : Runnable {
            @Suppress("ReturnCount", "MagicNumber")
            override fun run() {
                val player = exoPlayer
                val ui = activeAudioUi
                if (player == null || ui == null) return
                val duration = player.duration.coerceAtLeast(0L)
                val position = player.currentPosition.coerceAtLeast(0L)
                ui.seek?.let { bar ->
                    if (duration > 0) {
                        bar.progress = (position * 1000 / duration).toInt().coerceIn(0, 1000)
                    }
                }
                ui.positionLabel?.text =
                    "${formatMediaTime(position)} / ${formatMediaTime(duration)}"
                if (player.playbackState == Player.STATE_ENDED ||
                    (player.playbackState == Player.STATE_IDLE && position == 0L)
                ) {
                    ui.playButton.text = "Play"
                    ui.wave.active = false
                    stopMediaPoller()
                    return
                }
                if (!player.isPlaying && player.playbackState == Player.STATE_READY) {
                    // Paused (not ended): keep the views, stop burning frames.
                    stopMediaPoller()
                    return
                }
                mediaPoller.postDelayed(this, MEDIA_POLL_MS)
            }
        }
        mediaPollTick = tick
        mediaPoller.post(tick)
    }

    private fun stopMediaPoller() {
        mediaPollTick?.let { mediaPoller.removeCallbacks(it) }
        mediaPollTick = null
    }

    @Suppress("MagicNumber")
    private fun formatMediaTime(ms: Long): String {
        val totalSeconds = ms / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return "%d:%02d".format(minutes, seconds)
    }

    // A video card: the chat's one player drives a compact PlayerView (its
    // own controls give play/pause and scrubbing), with a Fullscreen button
    // (and the controller's own) for landscape immersive playback, a Rotate
    // button that turns the screen sideways, Download, and an Open fallback
    // when the codec defeats the player. Starting it stands the audio card down.
    @Suppress("MagicNumber", "LongMethod")
    private fun addVideoCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 0)
        val url = card.streamOrDownloadUrl
        if (url.isBlank()) {
            cardView.addView(NovaUi.body(this, "No video to play.", 12f))
            content.addView(cardView)
            return
        }
        activeAudioUi?.let { old ->
            old.playButton.text = "Play"
            old.wave.active = false
        }
        stopMediaPoller()
        val playerView = PlayerView(this).apply {
            useController = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 200)
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
        }
        videoPlayerViewRef = playerView
        val player = ensurePlayer()
        mediaActiveUrl = url
        activeMediaTitle = card.title
        activeMediaIsVideo = true
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        playerView.setPlayer(player)
        playerView.setFullscreenButtonClickListener(
            object : PlayerView.FullscreenButtonClickListener {
                override fun onFullscreenButtonClick(wasFullscreen: Boolean) {
                    toggleVideoFullscreen()
                }
            }
        )
        playerView.setFullscreenButtonState(videoIsFullscreen)
        cardView.addView(playerView)
        val errorLabel = NovaUi.body(this, "", 11.5f, NovaUi.secondaryText(this)).apply {
            visibility = View.GONE
        }
        videoErrorLabel = errorLabel
        cardView.addView(errorLabel)
        val actions = NovaUi.row(this)
        val fullscreenButton = NovaUi.smallButton(
            this, if (videoIsFullscreen) "Exit fullscreen" else "Fullscreen"
        ) { toggleVideoFullscreen() }
        videoFullscreenButton = fullscreenButton
        actions.addView(fullscreenButton)
        actions.addView(
            NovaUi.smallButton(this, "Rotate") { toggleVideoRotation() }
        )
        actions.addView(NovaUi.smallButton(this, "Download") { downloadMediaCard(card) })
        actions.addView(
            NovaUi.smallButton(this, "Open") {
                runCatching {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        )
        cardView.addView(actions)
        content.addView(cardView)
    }

    // Fullscreen: landscape with the system bars hidden and the player
    // grown to fill the width (16:9 of the long side). Exiting restores the
    // orientation the screen had and the compact height.
    @Suppress("MagicNumber")
    private fun toggleVideoFullscreen() {
        val playerView = videoPlayerViewRef ?: return
        if (videoIsFullscreen) {
            exitVideoFullscreen()
            return
        }
        videoPrevOrientation = requestedOrientation
        // A locked landscape, not the sensor's: sensor-landscape lets the
        // accelerometer pick a side as the phone is tilted back upright
        // on the way out, which flipped the screen back and forth and
        // relaid the whole chat every time — the "not responding" jank.
        requestedOrientation =
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        runCatching {
            val controller = androidx.core.view.WindowCompat.getInsetsController(
                window, window.decorView
            )
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // Fill the landscape height, which is the SHORT side in portrait
        // terms. The old long-side*9/16 height was taller than the rotated
        // screen itself — the player overflowed its scroll parent, layout
        // thrashed through the rotation, and the phone reported Strata as
        // not responding. The resize is also posted so it lands after the
        // rotation relayout, not in the middle of it.
        val metrics = resources.displayMetrics
        val shortSide = minOf(metrics.widthPixels, metrics.heightPixels)
        playerView.post {
            playerView.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, shortSide
            )
        }
        videoIsFullscreen = true
        videoFullscreenButton?.text = "Exit fullscreen"
        playerView.setFullscreenButtonState(true)
    }

    @Suppress("MagicNumber")
    private fun exitVideoFullscreen() {
        // Back to where the screen was — except a sensor/unspecified
        // "where" (the usual case), which goes portrait outright: handing
        // the screen back to the sensor while the phone is still tilted
        // sideways made it flip between the two orientations as the hand
        // moved, relayouting the chat on every flip.
        requestedOrientation = when (videoPrevOrientation) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            else -> videoPrevOrientation
        }
        runCatching {
            androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        // Posted like the entry resize, so the shrink lands with the
        // rotation's relayout instead of fighting it mid-turn.
        videoPlayerViewRef?.post {
            videoPlayerViewRef?.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this, 200)
            )
        }
        videoIsFullscreen = false
        videoFullscreenButton?.text = "Fullscreen"
        videoPlayerViewRef?.setFullscreenButtonState(false)
    }

    // The sideways button: landscape/sensor for watching, portrait for
    // reading the chat again. It only turns the screen; fullscreen state
    // (bars, player size) is untouched.
    private fun toggleVideoRotation() {
        val landscape =
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        val portrait = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val next = if (requestedOrientation == portrait) landscape else portrait
        requestedOrientation = next
        toast(
            if (next == portrait) "Portrait." else "Turned sideways — rotate the phone or tap Rotate."
        )
    }

    // A card's file into the public folder its kind belongs in (podcasts,
    // music, movies, pictures, downloads), with the system's own progress
    // notification. True when the download started.
    @Suppress("DEPRECATION")
    private fun enqueueMediaDownload(
        url: String,
        fileName: String,
        dir: String,
        mime: String,
        title: String
    ): Boolean {
        if (url.isBlank()) return false
        return runCatching {
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(title)
                .setDescription(title)
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                // Hosts that serve browsers refuse DownloadManager's bare
                // agent outright (403s were the silent download failures);
                // present the request the way a browser would.
                .addRequestHeader(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
                )
                .addRequestHeader("Accept", "*/*")
                .setAllowedNetworkTypes(
                    DownloadManager.Request.NETWORK_WIFI or
                        DownloadManager.Request.NETWORK_MOBILE
                )
                .setDestinationInExternalPublicDir(dir, fileName)
            if (mime.isNotBlank()) request.setMimeType(mime)
            manager.enqueue(request)
            true
        }.onFailure { error ->
            com.supernova.launcher.Diagnostics.caught("media download", error)
        }.getOrDefault(false)
    }

    // The file's name: the URL's own when it has one, the title otherwise,
    // with the card's extension kept. Percent-escapes are decoded and any
    // character a filesystem refuses is folded to an underscore — a title
    // full of colons and slashes was another silent download failure.
    private fun mediaFileName(card: MediaCard, fallbackExt: String): String {
        val fromUrl = card.streamOrDownloadUrl.substringAfterLast('/').substringBefore('?')
        val decoded = runCatching { Uri.decode(fromUrl) }.getOrDefault(fromUrl)
        val rawBase = decoded.ifBlank {
            card.title.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)
                .ifBlank { "strata_media" }
        }
        val safeBase = rawBase.replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_', '.').ifBlank { "strata_media" }
        val ext = card.fileExtension.ifBlank { fallbackExt }
            .lowercase().replace(Regex("[^a-z0-9]"), "")
        val safeExt = ext.ifBlank { "bin" }
        return if (safeBase.endsWith(".$safeExt", ignoreCase = true)) {
            safeBase
        } else {
            "$safeBase.$safeExt"
        }
    }

    private fun downloadDirFor(card: MediaCard): String = when (card.mediaType) {
        MediaCard.TYPE_AUDIO -> when {
            card.payloadJson.optBoolean("radio") -> Environment.DIRECTORY_MUSIC
            card.payloadJson.optString("podcast").isNotBlank() -> Environment.DIRECTORY_PODCASTS
            else -> Environment.DIRECTORY_MUSIC
        }
        MediaCard.TYPE_VIDEO -> Environment.DIRECTORY_MOVIES
        MediaCard.TYPE_WALLPAPER -> Environment.DIRECTORY_PICTURES
        else -> Environment.DIRECTORY_DOWNLOADS
    }

    // Resolve fresh, verify it really serves media, then enqueue: a signed
    // URL from search time may be expired, and an unverified URL is how a
    // tiny HTML error page got saved as an "unplayable video" before.
    private fun downloadMediaCard(card: MediaCard) {
        val name = mediaFileName(card, "bin")
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(card.fileExtension.lowercase())
            ?: "application/octet-stream"
        toast("Preparing $name…")
        lifecycleScope.launch {
            val isVideo = card.mediaType == MediaCard.TYPE_VIDEO
            val fresh = withContext(Dispatchers.IO) {
                val resolved = MediaFetchers.resolveFreshUrl(card.streamOrDownloadUrl)
                when {
                    MediaFetchers.probePlayable(resolved, video = isVideo) -> resolved
                    else -> {
                        // The card's link is dead (the archive item/server
                        // behind it gone): aim at a working alternate
                        // server, then at a living copy found by title.
                        val reaimed = freshArchiveUrl(resolved)
                        if (reaimed != null && MediaFetchers.probePlayable(reaimed, video = isVideo)) {
                            reaimed
                        } else {
                            titleMediaUrl(card.title, isVideo)
                        }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                if (fresh == null) {
                    toast("That file couldn't be verified — try again in a moment.")
                    return@withContext
                }
                val ok = enqueueMediaDownload(fresh, name, downloadDirFor(card), mime, card.title)
                val foundCopy = fresh != card.streamOrDownloadUrl
                val copyNote = if (foundCopy) " (a living copy was found)" else ""
                toast(
                    if (ok) {
                        "Downloading $name$copyNote — the notification tracks it."
                    } else {
                        "Could not start the download."
                    }
                )
            }
        }
    }

    // A conversion of an attached file: while it runs, a live progress
    // bar (registered so the conversion can write to it); when it
    // finishes, the result file with Open and Share and where it was
    // saved. All on the phone — the card is the whole interface.
    @Suppress("MagicNumber")
    private fun addConverterCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 0)
        val payload = card.payloadJson
        when (payload.optString("state", "done")) {
            "running" -> {
                val sourceName = payload.optString("sourceName", "this file")
                cardView.addView(NovaUi.body(
                    this, "Converting $sourceName on this phone…", 12f,
                    NovaUi.secondaryText(this)
                ))
                val bar = android.widget.ProgressBar(
                    this, null, android.R.attr.progressBarStyleHorizontal
                ).apply {
                    max = 100
                    progress = payload.optInt("progress")
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
                }
                val label = NovaUi.body(
                    this, "${payload.optInt("progress")}%", 12f, NovaUi.secondaryText(this)
                )
                if (payload.optString("convertId") == liveConvertId) {
                    liveConvertBar = bar
                    liveConvertLabel = label
                }
                cardView.addView(bar)
                cardView.addView(label)
            }
            "error" -> cardView.addView(NovaUi.body(
                this,
                payload.optString("error", "The conversion could not be finished on this phone."),
                12f, NovaUi.secondaryText(this)
            ))
            else -> {
                val savedTo = payload.optString("savedTo")
                val size = payload.optLong("sizeBytes", 0L)
                cardView.addView(NovaUi.body(
                    this,
                    "Saved to $savedTo" + if (size > 0) " (${formatFileSize(size)})" else "",
                    12f, NovaUi.secondaryText(this)
                ))
                val actions = NovaUi.row(this)
                actions.addView(NovaUi.smallButton(this, "Open") { openConvertedFile(card) })
                actions.addView(NovaUi.smallButton(this, "Share") { shareConvertedFile(card) })
                cardView.addView(actions)
            }
        }
        content.addView(cardView)
    }

    // The converted file in whatever app handles it: its MediaStore URI
    // with a read grant, so no file path ever leaves the app.
    private fun openConvertedFile(card: MediaCard) {
        val uri = card.payloadJson.optString("resultUri").ifBlank { card.streamOrDownloadUrl }
        val mime = card.payloadJson.optString("resultMime")
        if (uri.isBlank()) {
            toast("No file to open.")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(uri), mime.ifBlank { "*/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching { startActivity(intent) }.isSuccess
        if (!opened) {
            toast("No app here can open that — find it in ${card.payloadJson.optString("savedTo")}.")
        }
    }

    private fun shareConvertedFile(card: MediaCard) {
        val uri = card.payloadJson.optString("resultUri").ifBlank { card.streamOrDownloadUrl }
        val mime = card.payloadJson.optString("resultMime")
        if (uri.isBlank()) {
            toast("No file to share.")
            return
        }
        val intent = Intent(Intent.ACTION_SEND)
            .setType(mime.ifBlank { "*/*" })
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching {
            startActivity(Intent.createChooser(intent, "Share converted file"))
        }.onFailure { toast("Sharing could not start.") }
    }

    @Suppress("MagicNumber")
    private fun formatFileSize(bytes: Long): String = when {
        bytes >= 1_000_000L -> "%.1f MB".format(bytes / 1_000_000.0)
        bytes >= 1_000L -> "${bytes / 1_000} KB"
        else -> "$bytes B"
    }

    // A card of a kind this build does not know yet: still worth showing —
    // its title, its line, and its link when it has one.
    private fun addGenericMediaCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 0)
        if (card.streamOrDownloadUrl.isNotBlank()) {
            val actions = NovaUi.row(this)
            actions.addView(
                NovaUi.smallButton(this, "Open") {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(card.streamOrDownloadUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            )
            cardView.addView(actions)
        }
        content.addView(cardView)
    }

    // An app card with its two actions: "Download APK" saves the file into
    // Downloads (over HTTP into MediaStore, the path this phone honours) and
    // stops there; "Install" (or "Open App" when it is already installed)
    // checks the unknown-sources right, fetches the apk into the cache — or
    // reuses one an earlier tap left there — and hands it to Android's
    // installer.
    private fun addApkCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 48)
        val installed = card.packageName.isNotBlank() &&
            packageManager.getLaunchIntentForPackage(card.packageName) != null
        val actions = NovaUi.row(this)
        if (installed) {
            actions.addView(
                NovaUi.smallButton(this, "Open App") { MediaLocal.openApp(this, card.packageName) }
            )
        }
        actions.addView(
            NovaUi.smallButton(this, "Download APK") {
                val name = mediaFileName(card, "apk")
                val helper = apkDownloadHelper
                if (helper == null) {
                    toast("Could not start the download.")
                    return@smallButton
                }
                toast("Downloading $name to Downloads…")
                lifecycleScope.launch {
                    val result = runCatching { helper.downloadToDownloads(card.streamOrDownloadUrl, name) }
                    toast(
                        result.getOrNull()?.let { "Saved $name to Downloads." }
                            ?: "Could not download $name: ${result.exceptionOrNull()?.message ?: "unknown error"}"
                    )
                }
            }
        )
        if (!installed) {
            actions.addView(NovaUi.smallButton(this, "Install") { installApkCard(card) })
        }
        cardView.addView(actions)
        content.addView(cardView)
    }

    @Suppress("ReturnCount")
    private fun installApkCard(card: MediaCard) {
        val helper = apkDownloadHelper ?: return
        val name = mediaFileName(card, "apk")
        // The install right, granted in place: the system screen opens
        // and, when the user comes back with it granted (or already
        // held — some phones report it late), the install continues by
        // itself instead of leaving them to tap Install again.
        if (!helper.canInstall()) {
            pendingInstallCard = card
            val intent = helper.installPermissionIntent()
            if (intent == null) {
                toast("Installing isn't supported this way on this phone.")
                return
            }
            runCatching { startActivity(intent) }
                .onFailure { toast("Couldn't open the install-permission screen.") }
            return
        }
        // A file an earlier tap already fetched: straight to the installer.
        helper.cachedApk(name)?.let { file ->
            helper.installFile(file)
            return
        }
        toast("Downloading $name — the installer opens when it lands.")
        lifecycleScope.launch {
            val started = runCatching {
                helper.downloadAndInstall(card.streamOrDownloadUrl, name)
            }.getOrDefault(false)
            if (!started) {
                toast("The download couldn't start — tap Install to try again.")
            }
        }
    }

    // An ebook card: Read opens the built-in EPUB reader right in the chat
    // flow; Download EPUB saves the file through the download manager.
    private fun addEbookCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 48)
        val actions = NovaUi.row(this)
        actions.addView(
            NovaUi.smallButton(this, "Read") {
                startActivity(
                    Intent(this, com.supernova.launcher.features.media.EbookReaderActivity::class.java)
                        .putExtra(
                            com.supernova.launcher.features.media.EbookReaderActivity.EXTRA_URL,
                            card.streamOrDownloadUrl
                        )
                        .putExtra(
                            com.supernova.launcher.features.media.EbookReaderActivity.EXTRA_TITLE,
                            card.title
                        )
                        .putExtra(
                            com.supernova.launcher.features.media.EbookReaderActivity.EXTRA_AUTHOR,
                            card.payloadJson.optString("author")
                        )
                )
            }
        )
        actions.addView(
            NovaUi.smallButton(this, "Download EPUB") {
                val name = mediaFileName(card, card.fileExtension.ifBlank { "epub" })
                val ok = enqueueMediaDownload(
                    card.streamOrDownloadUrl, name,
                    Environment.DIRECTORY_DOWNLOADS,
                    "application/epub+zip", card.title
                )
                toast(if (ok) "Downloading $name." else "Could not start the download.")
            }
        )
        cardView.addView(actions)
        content.addView(cardView)
    }

    // A wallpaper: a preview, Set Home / Set Lock (the picture itself,
    // centre-cropped to the screen), and Download into Pictures.
    @Suppress("MagicNumber")
    private fun addWallpaperCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 0)
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundResource(R.drawable.bg_nova_chip)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 180)
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
        }
        loadMediaArtwork(card.streamOrDownloadUrl.ifBlank { card.artworkUrl }, preview)
        cardView.addView(preview)
        val actions = NovaUi.row(this)
        actions.addView(
            NovaUi.smallButton(this, "Set Home") {
                setWallpaperCard(card, android.app.WallpaperManager.FLAG_SYSTEM)
            }
        )
        actions.addView(
            NovaUi.smallButton(this, "Set Lock") {
                setWallpaperCard(card, android.app.WallpaperManager.FLAG_LOCK)
            }
        )
        actions.addView(
            NovaUi.smallButton(this, "Download") {
                val name = mediaFileName(card, "jpg")
                val ok = enqueueMediaDownload(
                    card.streamOrDownloadUrl, name,
                    Environment.DIRECTORY_PICTURES, "image/jpeg", card.title
                )
                toast(if (ok) "Saving $name to Pictures." else "Could not start the download.")
            }
        )
        cardView.addView(actions)
        content.addView(cardView)
    }

    // A fetched photo: a full-width picture with its source/license/
    // credit caption (in the subtitle), tap to view full-size, and
    // Save / Share / Source actions. The bytes are probe-verified by
    // the search before the card exists, so the picture always loads.
    @Suppress("MagicNumber")
    private fun addImageCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 0)
        val url = card.streamOrDownloadUrl.ifBlank { card.artworkUrl }
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundResource(R.drawable.bg_nova_chip)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NovaUi.dp(this@AiActivity, 220)
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
            setOnClickListener {
                if (url.isNotBlank()) {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.onFailure { toast("No app here can open that picture.") }
                }
            }
        }
        loadMediaArtwork(card.artworkUrl.ifBlank { url }, preview)
        cardView.addView(preview)
        val credit = card.payloadJson.optString("credit")
        if (credit.isNotBlank() && credit !in card.subtitle) {
            cardView.addView(NovaUi.body(this, credit, 11f))
        }
        val actions = NovaUi.row(this)
        actions.addView(
            NovaUi.smallButton(this, "Save") {
                val name = mediaFileName(card, card.fileExtension.ifBlank { "jpg" })
                val mime = when (card.fileExtension.lowercase()) {
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    "gif" -> "image/gif"
                    else -> "image/jpeg"
                }
                val ok = enqueueMediaDownload(
                    url, name, Environment.DIRECTORY_PICTURES, mime, card.title
                )
                toast(if (ok) "Saving $name to Pictures." else "Could not start the download.")
            }
        )
        actions.addView(NovaUi.smallButton(this, "Share") { shareImageCard(card) })
        val pageUrl = card.payloadJson.optString("pageUrl")
        if (pageUrl.isNotBlank()) {
            actions.addView(
                NovaUi.smallButton(this, "Source") {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(pageUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.onFailure { toast("No browser here can open that page.") }
                }
            )
        }
        cardView.addView(actions)
        content.addView(cardView)
    }

    // Share fetches the verified picture to a cache file and hands it
    // to the system share sheet through the app's FileProvider.
    private fun shareImageCard(card: MediaCard) {
        val url = card.streamOrDownloadUrl.ifBlank { card.artworkUrl }
        if (url.isBlank()) {
            toast("No picture to share.")
            return
        }
        val ext = card.fileExtension.lowercase().ifBlank { "jpg" }
        lifecycleScope.launch(Dispatchers.IO) {
            val bytes = fetchImageBytes(url)
            val uri = bytes?.let { data ->
                runCatching {
                    val file = java.io.File(cacheDir, "shared-picture.$ext")
                    file.writeBytes(data)
                    androidx.core.content.FileProvider.getUriForFile(
                        this@AiActivity, "$packageName.fileprovider", file
                    )
                }.getOrNull()
            }
            withContext(Dispatchers.Main) {
                if (uri == null) {
                    toast("The picture would not load to share.")
                    return@withContext
                }
                val intent = Intent(Intent.ACTION_SEND)
                    .setType("image/*")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                runCatching {
                    startActivity(Intent.createChooser(intent, "Share picture"))
                }.onFailure { toast("Sharing could not start.") }
            }
        }
    }

    @Suppress("MagicNumber")
    private fun setWallpaperCard(card: MediaCard, target: Int) {
        val url = card.streamOrDownloadUrl.ifBlank { card.artworkUrl }
        if (url.isBlank()) return
        toast("Setting the wallpaper…")
        lifecycleScope.launch(Dispatchers.IO) {
            val bytes = fetchImageBytes(url)
            val bitmap = bytes?.let { decodeSampled(it, 1600) }
            withContext(Dispatchers.Main) {
                if (bitmap == null) {
                    toast("The picture would not load.")
                    return@withContext
                }
                val ok = runCatching {
                    NovaMedia.setWallpaper(this@AiActivity, bitmap, target)
                    true
                }.getOrDefault(false)
                if (ok) {
                    // This screen now has a wallpaper of the user's own: the
                    // weather picture stops going there (the other screen
                    // keeps getting it), and a static apply replaces any
                    // live wallpaper.
                    when (target) {
                        android.app.WallpaperManager.FLAG_SYSTEM ->
                            FeatureStore.setWeatherWpAutoHome(this@AiActivity, false)
                        android.app.WallpaperManager.FLAG_LOCK ->
                            FeatureStore.setWeatherWpAutoLock(this@AiActivity, false)
                    }
                    FeatureStore.setLiveWallpaperOn(this@AiActivity, false)
                    FeatureStore.markOurWallpaperSet(this@AiActivity)
                }
                toast(if (ok) "Wallpaper set." else "This phone would not take that wallpaper.")
            }
        }
    }

    // The phone's own controls: quick toggles (flashlight, do-not-disturb,
    // brightness, volume) or one-tap deep links (Wi-Fi, Bluetooth, battery
    // saver, timer, alarm, apps, navigation), by the card's payload shape.
    // A card the assistant itself emitted carries a single "action" instead
    // (volume_up, open_wifi, quick_toggles…) — rendered by the same rows.
    private fun addSystemControlCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 0)
        val payload = card.payloadJson
        val action = payload.optString("action").lowercase()
        when {
            payload.optString("control") == "launcher_op" -> addLauncherOpRows(cardView, card)
            action.isNotBlank() -> addSystemActionRows(cardView, payload, action)
            payload.optString("control") == MediaCard.CONTROL_LINKS -> addLinkRows(cardView, payload)
            else -> addToggleRows(cardView, payload)
        }
        content.addView(cardView)
    }

    // A launcher op card: what will happen is in the subtitle; Apply runs it
    // through LauncherOps against the live layout and reports the outcome.
    private fun addLauncherOpRows(cardView: LinearLayout, card: MediaCard) {
        val payload = card.payloadJson
        val applyButton = NovaUi.smallButton(this, "Apply") {}
        applyButton.setOnClickListener {
            applyButton.isEnabled = false
            applyButton.text = "Working…"
            lifecycleScope.launch(Dispatchers.IO) {
                val result = runCatching {
                    LauncherOps.execute(applicationContext, payload)
                }.getOrElse { error ->
                    com.supernova.launcher.Diagnostics.caught("launcher op", error)
                    "That didn't work: ${error.message ?: "unknown error"}"
                }
                withContext(Dispatchers.Main) {
                    applyButton.text = "Done"
                    toast(result)
                }
            }
        }
        cardView.addView(applyButton)
    }

    // One working control for the assistant's "action" payloads: volume gets
    // a slider plus steppers, the toggles their switches, the settings
    // their screens — and anything unrecognised still lands somewhere real.
    @Suppress(
        "MagicNumber", "LongMethod", "CyclomaticComplexMethod", "ComplexCondition",
        "NestedBlockDepth"
    )
    private fun addSystemActionRows(cardView: LinearLayout, payload: JSONObject, action: String) {
        when (action) {
            "volume", "volume_up", "volume_down", "volume_set", "mute", "unmute" -> {
                // Nothing changes at render time: chat rebuilds re-render
                // every card, so an action applied while drawing would run
                // again on every refresh. The slider shows the asked-for
                // level (or the current one) and applies when dragged; the
                // steppers and Mute apply on tap.
                val initial = if (payload.has("value")) {
                    payload.optInt("value", MediaLocal.volumePercent(this)).coerceIn(0, 100)
                } else {
                    MediaLocal.volumePercent(this)
                }
                val levelLabel = NovaUi.body(
                    this, "$initial%", 12f, NovaUi.primaryText(this)
                )
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = NovaUi.dp(this@AiActivity, 4) }
                }
                row.addView(
                    NovaUi.body(this, "Volume", 13f, NovaUi.primaryText(this)),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                val slider = android.widget.SeekBar(this).apply {
                    max = 100
                    progress = initial
                    layoutParams = LinearLayout.LayoutParams(
                        NovaUi.dp(this@AiActivity, 130), ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setOnSeekBarChangeListener(object :
                        android.widget.SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(
                            bar: android.widget.SeekBar, progress: Int, fromUser: Boolean
                        ) {
                            if (fromUser && MediaLocal.setVolumePercent(this@AiActivity, progress)) {
                                levelLabel.text = "$progress%"
                            }
                        }
                        override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
                        override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
                    })
                }
                row.addView(slider)
                row.addView(levelLabel)
                cardView.addView(row)
                val steps = NovaUi.row(this)
                steps.addView(
                    NovaUi.smallButton(this, "Quieter") {
                        val now = MediaLocal.adjustVolume(this@AiActivity, up = false)
                        if (now >= 0) {
                            slider.progress = now
                            levelLabel.text = "$now%"
                        }
                    }
                )
                steps.addView(
                    NovaUi.smallButton(this, "Louder") {
                        val now = MediaLocal.adjustVolume(this@AiActivity, up = true)
                        if (now >= 0) {
                            slider.progress = now
                            levelLabel.text = "$now%"
                        }
                    }
                )
                steps.addView(
                    NovaUi.smallButton(this, "Mute") {
                        if (MediaLocal.setMuted(this@AiActivity, muted = true)) {
                            slider.progress = 0
                            levelLabel.text = "0%"
                        }
                    }
                )
                cardView.addView(steps)
            }
            "flashlight_on", "flashlight_off" -> {
                val on = action == "flashlight_on"
                val button = NovaUi.smallButton(
                    this, if (on) "Turn flashlight on" else "Turn flashlight off"
                ) {
                    toast(
                        if (MediaLocal.setTorch(this@AiActivity, on)) {
                            if (on) "Flashlight is on." else "Flashlight is off."
                        } else {
                            "The flashlight is busy in another app."
                        }
                    )
                }
                cardView.addView(button)
            }
            "dnd_on", "dnd_off" -> {
                if (!MediaLocal.canChangeDnd(this)) {
                    cardView.addView(
                        NovaUi.smallButton(this, "Allow Do-not-disturb access") {
                            openSystemScreen("android.settings.notification.zen")
                        }
                    )
                } else {
                    val on = action == "dnd_on"
                    cardView.addView(
                        NovaUi.smallButton(
                            this, if (on) "Turn Do-not-disturb on" else "Turn Do-not-disturb off"
                        ) {
                            toast(
                                if (MediaLocal.setDnd(this@AiActivity, on)) {
                                    if (on) "Do-not-disturb is on." else "Do-not-disturb is off."
                                } else {
                                    "Do-not-disturb could not be changed."
                                }
                            )
                        }
                    )
                }
            }
            "brightness" -> {
                if (!MediaLocal.canWriteSettings(this)) {
                    cardView.addView(
                        NovaUi.smallButton(this, "Allow brightness control") {
                            openSystemScreen(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                        }
                    )
                } else if (payload.has("value")) {
                    // Applied on tap, not at render (rebuilds re-render cards).
                    val target = payload.optInt("value", 50).coerceIn(0, 100)
                    cardView.addView(
                        NovaUi.smallButton(this, "Set brightness to $target%") {
                            toast(
                                if (MediaLocal.setBrightness(
                                        this@AiActivity, target * 255 / 100
                                    )
                                ) {
                                    "Brightness set to $target%."
                                } else {
                                    "Brightness could not be changed."
                                }
                            )
                        }
                    )
                } else {
                    addToggleRows(cardView, MediaLocal.togglesCard(this).payloadJson)
                }
            }
            "open_wifi" -> cardView.addView(
                NovaUi.smallButton(this, "Open Wi-Fi settings") {
                    openSystemScreen(Settings.ACTION_WIFI_SETTINGS)
                }
            )
            "open_bluetooth" -> cardView.addView(
                NovaUi.smallButton(this, "Open Bluetooth settings") {
                    openSystemScreen(Settings.ACTION_BLUETOOTH_SETTINGS)
                }
            )
            "open_battery" -> cardView.addView(
                NovaUi.smallButton(this, "Open battery settings") {
                    openSystemScreen(Settings.ACTION_BATTERY_SAVER_SETTINGS)
                }
            )
            "quick_toggles" -> addToggleRows(cardView, MediaLocal.togglesCard(this).payloadJson)
            else -> {
                // An action this build does not know by name: land on the
                // closest real control instead of a dead card.
                val guessed = when {
                    "volume" in action || "sound" in action || "audio" in action ->
                        MediaLocal.togglesCard(this).payloadJson
                    "wifi" in action || "wi-fi" in action ->
                        JSONObject().put("control", MediaCard.CONTROL_LINKS)
                            .put("links", org.json.JSONArray().put(
                                MediaLocal.settingsLink("Wi-Fi", Settings.ACTION_WIFI_SETTINGS)
                            ))
                    "bluetooth" in action ->
                        JSONObject().put("control", MediaCard.CONTROL_LINKS)
                            .put("links", org.json.JSONArray().put(
                                MediaLocal.settingsLink("Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS)
                            ))
                    else -> null
                }
                if (guessed != null &&
                    guessed.optString("control") == MediaCard.CONTROL_LINKS
                ) {
                    addLinkRows(cardView, guessed)
                } else if (guessed != null) {
                    addToggleRows(cardView, guessed)
                } else {
                    cardView.addView(
                        NovaUi.smallButton(this, "Open Android Settings") {
                            openSystemScreen(Settings.ACTION_SETTINGS)
                        }
                    )
                }
            }
        }
    }

    @Suppress("MagicNumber", "LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth")
    private fun addToggleRows(cardView: LinearLayout, payload: JSONObject) {
        val toggles = MediaCard.jsonArray(payload, "toggles")
        if (toggles.isEmpty()) {
            cardView.addView(NovaUi.body(this, "No controls this phone exposes.", 12f))
            return
        }
        toggles.forEach { toggle ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = NovaUi.dp(this@AiActivity, 4) }
            }
            val label = toggle.optString("label")
            row.addView(
                NovaUi.body(this, label, 13f, NovaUi.primaryText(this)),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            when (toggle.optString("kind")) {
                "flashlight" -> {
                    var on = toggle.optBoolean("on")
                    // Created empty, then wired: the handler names the button.
                    val button = NovaUi.smallButton(this, if (on) "On" else "Off") {}
                    button.setOnClickListener {
                        val next = !on
                        if (MediaLocal.setTorch(this@AiActivity, next)) {
                            on = next
                            button.text = if (on) "On" else "Off"
                        } else {
                            toast("The flashlight is busy in another app.")
                        }
                    }
                    row.addView(button)
                }
                "dnd" -> {
                    if (toggle.optBoolean("needsGrant")) {
                        row.addView(
                            NovaUi.smallButton(this, "Allow") {
                                openSystemScreen("android.settings.notification.zen")
                            }
                        )
                    } else {
                        var on = toggle.optBoolean("on")
                        val button = NovaUi.smallButton(this, if (on) "On" else "Off") {}
                        button.setOnClickListener {
                            val next = !on
                            if (MediaLocal.setDnd(this@AiActivity, next)) {
                                on = next
                                button.text = if (on) "On" else "Off"
                            } else {
                                toast("Do not disturb could not be changed.")
                            }
                        }
                        row.addView(button)
                    }
                }
                "volume" -> {
                    val level = toggle.optInt("value", MediaLocal.volumePercent(this))
                        .coerceIn(0, 100)
                    val bar = android.widget.SeekBar(this).apply {
                        max = 100
                        progress = level
                        layoutParams = LinearLayout.LayoutParams(
                            NovaUi.dp(this@AiActivity, 140),
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        setOnSeekBarChangeListener(object :
                            android.widget.SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(
                                bar: android.widget.SeekBar, progress: Int, fromUser: Boolean
                            ) {
                                if (fromUser) {
                                    MediaLocal.setVolumePercent(this@AiActivity, progress)
                                }
                            }
                            override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
                            override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
                        })
                    }
                    row.addView(bar)
                }
                "brightness" -> {
                    if (toggle.optBoolean("needsGrant")) {
                        row.addView(
                            NovaUi.smallButton(this, "Allow") {
                                openSystemScreen(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                            }
                        )
                    } else {
                        val level = toggle.optInt("value", 128).coerceIn(0, 255)
                        val bar = android.widget.SeekBar(this).apply {
                            max = 255
                            progress = level
                            layoutParams = LinearLayout.LayoutParams(
                                NovaUi.dp(this@AiActivity, 140),
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                            setOnSeekBarChangeListener(object :
                                android.widget.SeekBar.OnSeekBarChangeListener {
                                override fun onProgressChanged(
                                    bar: android.widget.SeekBar, progress: Int, fromUser: Boolean
                                ) {
                                    if (fromUser) MediaLocal.setBrightness(this@AiActivity, progress)
                                }
                                override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
                                override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
                            })
                        }
                        row.addView(bar)
                    }
                }
            }
            cardView.addView(row)
        }
    }

    private fun addLinkRows(cardView: LinearLayout, payload: JSONObject) {
        val links = MediaCard.jsonArray(payload, "links")
        if (links.isEmpty()) {
            cardView.addView(NovaUi.body(this, "No shortcuts.", 12f))
            return
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        links.forEach { link ->
            column.addView(
                NovaUi.smallButton(this, link.optString("label")) { runControlLink(link) },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = NovaUi.dp(this@AiActivity, 4) }
            )
        }
        cardView.addView(column)
    }

    private fun runControlLink(link: JSONObject) {
        when (link.optString("kind")) {
            "settings" -> openSystemScreen(link.optString("action"))
            "timer" -> MediaLocal.openTimer(this, link.optLong("seconds"))
            "alarm" -> MediaLocal.openAlarm(this, link.optInt("hour"), link.optInt("minute"))
            "open_app" -> MediaLocal.openApp(this, link.optString("package"))
            "navigate" -> MediaLocal.navigate(this, link.optString("place"))
        }
    }

    private fun openSystemScreen(action: String) {
        val ok = runCatching {
            startActivity(
                Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
        if (!ok) toast("That screen is not available on this phone.")
    }

    // Local files and contacts: a row per hit — a file with Open, a contact
    // with Call and Message — or the permission button when the search needs
    // one first.
    @Suppress("MagicNumber", "LongMethod")
    private fun addLocalFinderCard(content: LinearLayout, card: MediaCard) {
        val cardView = mediaCardShell(card, artworkPx = 0)
        val payload = card.payloadJson
        if (payload.optBoolean("needsPermission")) {
            cardView.addView(
                NovaUi.smallButton(this, "Allow contacts") {
                    runCatching {
                        contactsPermissionLauncher.launch(android.Manifest.permission.READ_CONTACTS)
                    }
                }
            )
            content.addView(cardView)
            return
        }
        val entries = MediaCard.jsonArray(payload, "entries")
        if (entries.isEmpty()) {
            cardView.addView(NovaUi.body(this, "Nothing found.", 12f))
            content.addView(cardView)
            return
        }
        entries.forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = NovaUi.dp(this@AiActivity, 4) }
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(NovaUi.body(this, entry.optString("name"), 13f, NovaUi.primaryText(this)))
            texts.addView(NovaUi.body(this, entry.optString("detail"), 11.5f))
            row.addView(
                texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            val phone = entry.optString("phone")
            if (phone.isNotBlank()) {
                row.addView(
                    NovaUi.smallButton(this, "Call") {
                        runCatching {
                            startActivity(
                                Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                )
                row.addView(
                    NovaUi.smallButton(this, "Message") {
                        runCatching {
                            startActivity(
                                Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phone"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                )
            } else {
                row.addView(
                    NovaUi.smallButton(this, "Open") {
                        openLocalFile(entry.optString("uri"), entry.optString("name"))
                    }
                )
            }
            cardView.addView(row)
        }
        content.addView(cardView)
    }

    private fun openLocalFile(uriText: String, name: String) {
        if (uriText.isBlank()) return
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "*/*"
        val ok = runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse(uriText), mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
        if (!ok) toast("No app can open that file.")
    }

    // A utility card: weather, a recipe, a currency/math result, or a QR
    // code — each its own compact layout.
    private fun addUtilityCard(content: LinearLayout, card: MediaCard) {
        when (card.payloadJson.optString("utility")) {
            MediaCard.UTIL_WEATHER -> addWeatherUtility(content, card)
            MediaCard.UTIL_RECIPE -> addRecipeUtility(content, card)
            MediaCard.UTIL_CURRENCY_MATH -> addCurrencyMathUtility(content, card)
            MediaCard.UTIL_QR -> addQrUtility(content, card)
            else -> addGenericMediaCard(content, card)
        }
    }

    @Suppress("MagicNumber")
    private fun addWeatherUtility(content: LinearLayout, card: MediaCard) {
        val payload = card.payloadJson
        val cardView = mediaCardShell(card, artworkPx = 0)
        val tempText = WeatherUnits.temp(this, payload.optDouble("tempC"))
        val (_, condition) = GeoWeather.describe(payload.optInt("code"), true)
        val big = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        big.addView(NovaUi.title(this, tempText, 30f))
        big.addView(
            NovaUi.body(this, "  $condition", 13f),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        cardView.addView(big)
        val high = WeatherUnits.temp(this, payload.optDouble("highC"))
        val low = WeatherUnits.temp(this, payload.optDouble("lowC"))
        val precip = payload.optInt("precipProb")
        val wind = payload.optDouble("windKmh")
        val windText = if (WeatherUnits.fahrenheit(this)) {
            "${(wind * 0.621371).toInt()} mph"
        } else {
            "${wind.toInt()} km/h"
        }
        cardView.addView(
            NovaUi.body(this, "High $high · Low $low · Rain $precip% · Wind $windText", 12.5f)
        )
        content.addView(cardView)
    }

    @Suppress("MagicNumber")
    private fun addRecipeUtility(content: LinearLayout, card: MediaCard) {
        val payload = card.payloadJson
        val cardView = mediaCardShell(card, artworkPx = 64)
        val ingredients = MediaCard.jsonArray(payload, "ingredients")
        if (ingredients.isNotEmpty()) {
            cardView.addView(
                NovaUi.body(this, "Ingredients — tick them off:", 12.5f, NovaUi.primaryText(this))
            )
            ingredients.forEach { ingredient ->
                val measure = ingredient.optString("measure")
                val text = ingredient.optString("name") +
                    if (measure.isNotBlank()) " — $measure" else ""
                cardView.addView(
                    CheckBox(this).apply {
                        this.text = text
                        setTextColor(NovaUi.primaryText(this@AiActivity))
                        textSize = 12.5f
                    }
                )
            }
        }
        val instructions = payload.optString("instructions")
        if (instructions.isNotBlank()) {
            cardView.addView(NovaUi.body(this, instructions.take(900), 12.5f))
        }
        val actions = NovaUi.row(this)
        actions.addView(
            NovaUi.smallButton(this, "Start cooking timer") {
                val minutes = Regex("(\\d+)\\s*(min|minute)").find(instructions.lowercase())
                    ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 30
                MediaLocal.openTimer(this, minutes * 60L)
            }
        )
        val youtube = payload.optString("youtubeUrl")
        if (youtube.isNotBlank()) {
            actions.addView(
                NovaUi.smallButton(this, "Watch") {
                    runCatching {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(youtube))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            )
        }
        cardView.addView(actions)
        content.addView(cardView)
    }

    @Suppress("MagicNumber")
    private fun addCurrencyMathUtility(content: LinearLayout, card: MediaCard) {
        val payload = card.payloadJson
        val cardView = mediaCardShell(card, artworkPx = 0)
        val result = payload.optString("result")
        val big = NovaUi.title(this, result, 24f)
        big.setTextIsSelectable(true)
        cardView.addView(big)
        val expression = payload.optString("expression")
        val rate = payload.optString("rate")
        val detail = buildString {
            if (expression.isNotBlank()) append(expression)
            if (rate.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append("rate $rate")
            }
        }
        if (detail.isNotBlank()) {
            cardView.addView(NovaUi.body(this, detail, 12f))
        }
        val actions = NovaUi.row(this)
        actions.addView(
            NovaUi.smallButton(this, "Copy") {
                val manager = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                manager.setPrimaryClip(android.content.ClipData.newPlainText("result", result))
                toast("Copied.")
            }
        )
        cardView.addView(actions)
        content.addView(cardView)
    }

    @Suppress("MagicNumber")
    private fun addQrUtility(content: LinearLayout, card: MediaCard) {
        val payload = card.payloadJson
        val text = payload.optString("text")
        val cardView = mediaCardShell(card, artworkPx = 0)
        val bitmap = MediaLocal.qrBitmap(text, QR_SIZE_PX)
        if (bitmap == null) {
            cardView.addView(NovaUi.body(this, "That QR code could not be drawn.", 12f))
            content.addView(cardView)
            return
        }
        val image = ImageView(this).apply {
            setImageBitmap(bitmap)
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, 220), NovaUi.dp(this@AiActivity, 220)
            ).apply {
                topMargin = NovaUi.dp(this@AiActivity, 6)
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        cardView.addView(image)
        val actions = NovaUi.row(this)
        actions.addView(NovaUi.smallButton(this, "Share") { shareQrCode(bitmap, text) })
        actions.addView(
            NovaUi.smallButton(this, "Save") {
                val saved = NovaMedia.saveBitmapToGallery(
                    this@AiActivity, bitmap, "strata_qr_${System.currentTimeMillis()}.jpg"
                )
                toast(if (saved != null) "Saved to Pictures." else "Could not save the QR code.")
            }
        )
        cardView.addView(actions)
        content.addView(cardView)
    }

    // The QR as a picture: written into the FileProvider's share staging area
    // and sent through the share sheet (a content:// URI the receiving app
    // can read).
    @Suppress("MagicNumber")
    private fun shareQrCode(bitmap: Bitmap, text: String) {
        val ok = runCatching {
            val dir = File(cacheDir, "share").apply { mkdirs() }
            val file = File(dir, "qr_${System.currentTimeMillis()}.png")
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, text)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    null
                )
            )
            true
        }.getOrDefault(false)
        if (!ok) toast("Could not share the QR code.")
    }

    // The designed avatar, as a card under the reply: its face, and Save /
    // Discard while it is not the worn one. Saving wears it everywhere at
    // once (header, message rows); follow-up messages adjust from it.
    private fun addAvatarCard(content: LinearLayout, config: DiceBearConfig?) {
        if (config == null) return
        FeatureStore.setDiceBearDraft(this, config)
        content.addView(avatarPreviewCard(config))
    }

    private fun avatarPreviewCard(config: DiceBearConfig): View {
        val saved = FeatureStore.diceBearConfig(this) == config
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            NovaUi.cardBackground(this@AiActivity, this)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = NovaUi.dp(this@AiActivity, 6) }
        }
        val thumb = AgentAvatarView(this).apply {
            animate = false
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, AVATAR_CARD_THUMB_DP),
                NovaUi.dp(this@AiActivity, AVATAR_CARD_THUMB_DP)
            ).apply { marginEnd = NovaUi.dp(this@AiActivity, 10) }
            showDiceBear(config)
        }
        card.addView(thumb)
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(NovaUi.body(this,
            if (saved) "Saved — this is me now." else "New DiceBear me (${config.style}).", 13f))
        if (!saved) {
            texts.addView(NovaUi.body(this,
                "Tap Save to wear it, or ask for changes.", 12f))
            val buttons = NovaUi.row(this)
            buttons.addView(NovaUi.smallButton(this, "Save avatar") {
                FeatureStore.setDiceBearAvatar(this@AiActivity, config)
                FeatureStore.setDiceBearDraft(this@AiActivity, config)
                refreshHeader()
                refreshMessages()
                toast("Avatar saved — that's me now.")
            })
            buttons.addView(NovaUi.smallButton(this, "Discard") {
                (card.parent as? ViewGroup)?.removeView(card)
                toast("Discarded. Ask for changes any time.")
            })
            texts.addView(buttons)
        }
        card.addView(texts)
        return card
    }

    // The avatar builder: pick a species (person, cat, owl, dog, fox),
    // then its colours and features, with a live preview. Saved as the
    // CUSTOM avatar; the assistant can also build one from a description
    // in chat ("make your avatar a blonde woman with glasses").
    private fun showAvatarBuilder() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var params = FeatureStore.customAvatarParams(this)
            ?: NovaAvatarView.AvatarParams()
        val preview = NovaAvatarView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AiActivity, 96), NovaUi.dp(this@AiActivity, 96)
            )
            style = "CUSTOM"
            customParams = params
            name = FeatureStore.aiName(this@AiActivity).ifBlank { "Strata" }
            val hex = FeatureStore.aiAvatarColor(this@AiActivity)
            if (hex.isNotBlank()) runCatching { accentColor = Color.parseColor(hex) }
        }
        val previewRow = NovaUi.row(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
        previewRow.addView(preview)
        column.addView(previewRow)
        val options = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(options)

        fun refresh() {
            preview.customParams = params
            preview.invalidate()
            options.removeAllViews()
            // Species.
            options.addView(NovaUi.body(this, "Species", 13f, NovaUi.primaryText(this)))
            val speciesRow = NovaUi.row(this)
            listOf(
                "HUMAN" to "Person", "CAT" to "Cat", "OWL" to "Owl",
                "DOG" to "Dog", "FOX" to "Fox"
            ).forEach { (value, label) ->
                val active = params.species == value
                speciesRow.addView(NovaUi.smallButton(this, if (active) "[$label]" else label) {
                    params = params.copy(species = value)
                    refresh()
                })
            }
            options.addView(speciesRow)
            if (params.species == "HUMAN") {
                options.addView(NovaUi.body(this, "Skin tone", 13f, NovaUi.primaryText(this)))
                val skins = listOf(
                    0xFFFFDFC4.toInt() to "Fair", 0xFFF1C27D.toInt() to "Light",
                    0xFFE0AC69.toInt() to "Tan", 0xFFC68642.toInt() to "Honey",
                    0xFF8D5524.toInt() to "Brown", 0xFF6B4226.toInt() to "Deep"
                )
                skins.chunked(3).forEach { chunk ->
                    val r = NovaUi.row(this)
                    chunk.forEach { (hex, label) ->
                        r.addView(NovaUi.smallButton(this, if (params.skin == hex) "[$label]" else label) {
                            params = params.copy(skin = hex); refresh()
                        })
                    }
                    options.addView(r)
                }
                options.addView(NovaUi.body(this, "Hair colour", 13f, NovaUi.primaryText(this)))
                val hairs = listOf(
                    0xFF4A3226.toInt() to "Brown", 0xFF171717.toInt() to "Black",
                    0xFFE8C872.toInt() to "Blonde", 0xFFA04020.toInt() to "Red",
                    0xFFC0C4CC.toInt() to "Silver", 0xFFB5522D.toInt() to "Ginger"
                )
                hairs.chunked(3).forEach { chunk ->
                    val r = NovaUi.row(this)
                    chunk.forEach { (hex, label) ->
                        r.addView(NovaUi.smallButton(this, if (params.hair == hex) "[$label]" else label) {
                            params = params.copy(hair = hex); refresh()
                        })
                    }
                    options.addView(r)
                }
                options.addView(NovaUi.body(this, "Hair style", 13f, NovaUi.primaryText(this)))
                val styles = listOf(
                    0 to "Bob", 1 to "Short", 2 to "Curly", 3 to "Bun",
                    4 to "Side-swept", 5 to "Spiky", 6 to "Long"
                )
                styles.chunked(4).forEach { chunk ->
                    val r = NovaUi.row(this)
                    chunk.forEach { (value, label) ->
                        r.addView(NovaUi.smallButton(this, if (params.hairStyle == value) "[$label]" else label) {
                            params = params.copy(hairStyle = value); refresh()
                        })
                    }
                    options.addView(r)
                }
                options.addView(CheckBox(this).apply {
                    text = "Glasses"
                    isChecked = params.glasses
                    setTextColor(NovaUi.primaryText(this@AiActivity))
                    setOnCheckedChangeListener { _, on ->
                        params = params.copy(glasses = on); refresh()
                    }
                })
            } else {
                options.addView(NovaUi.body(this, "Fur colour", 13f, NovaUi.primaryText(this)))
                val furs = listOf(
                    0xFFE8944A.toInt() to "Ginger", 0xFFE07B39.toInt() to "Orange",
                    0xFF8B5A2B.toInt() to "Brown", 0xFFA9825A.toInt() to "Tan",
                    0xFF9AA0A6.toInt() to "Grey", 0xFF333338.toInt() to "Black",
                    0xFFF2E8D5.toInt() to "Cream"
                )
                furs.chunked(4).forEach { chunk ->
                    val r = NovaUi.row(this)
                    chunk.forEach { (hex, label) ->
                        r.addView(NovaUi.smallButton(this, if (params.fur == hex) "[$label]" else label) {
                            params = params.copy(fur = hex); refresh()
                        })
                    }
                    options.addView(r)
                }
            }
        }
        refresh()
        var dlg: android.app.Dialog? = null
        val buttons = NovaUi.row(this)
        buttons.addView(NovaUi.smallButton(this, "Surprise me") {
            val species = listOf("HUMAN", "CAT", "OWL", "DOG", "FOX").random()
            val rnd = kotlin.random.Random
            params = params.copy(
                species = species,
                skin = listOf(0xFFFFDFC4, 0xFFF1C27D, 0xFFE0AC69, 0xFFC68642, 0xFF8D5524, 0xFF6B4226)
                    .random().toInt(),
                hair = listOf(0xFF4A3226, 0xFF171717, 0xFFE8C872, 0xFFA04020, 0xFFC0C4CC, 0xFFB5522D)
                    .random().toInt(),
                hairStyle = rnd.nextInt(7),
                glasses = rnd.nextBoolean(),
                fur = listOf(0xFFE8944A, 0xFFE07B39, 0xFF8B5A2B, 0xFFA9825A, 0xFF9AA0A6, 0xFF333338, 0xFFF2E8D5)
                    .random().toInt()
            )
            refresh()
        })
        buttons.addView(NovaUi.smallButton(this, "Use this avatar") {
            FeatureStore.setCustomAvatar(this@AiActivity, params)
            refreshHeader()
            refreshMessages()
            dlg?.dismiss()
            toast("Custom avatar saved — that's me now.")
        })
        column.addView(buttons)
        dlg = dialog("Build your avatar", column)
    }

    // Delete whatever chat is open (a Discuss side chat, any side chat, or
    // the temporary one). The main chat cannot be deleted, only cleared
    // from the Chats list.
    private fun deleteCurrentChat() {
        val temp = tempChat
        if (temp != null) {
            tempChat = null
            chatId = FeatureStore.MAIN_ID
            refreshHeader(); refreshMessages()
            toast("Temporary chat discarded.")
            return
        }
        if (chatId == FeatureStore.MAIN_ID) {
            toast("The main chat cannot be deleted. Clear it from Chats if you want it empty.")
            return
        }
        val title = FeatureStore.chats(this)
            .firstOrNull { it.id == chatId }?.title?.ifBlank { "Side chat" } ?: "Side chat"
        NovaUi.confirm(this, title, "Delete this chat and all its messages?", "Delete") {
            FeatureStore.deleteChat(this, chatId)
            chatId = FeatureStore.MAIN_ID
            refreshHeader(); refreshMessages()
            toast("Chat deleted.")
        }
    }

    // "Feed posts kept: last N" — preset counts plus a custom number, for
    // the feed posts the AI keeps before the oldest drop off.
    @Suppress("MagicNumber")
    private fun addPostKeepSetting(column: LinearLayout) {
        // The button's own click refreshes its label, so the listener is
        // attached after the val exists (a lambda inside the initializer
        // could not reference it — a forward reference).
        val postKeep = NovaUi.button(this,
            "Feed posts kept: last ${FeatureStore.postKeepCount(this)}") { }
        postKeep.setOnClickListener {
            val counts = listOf(3, 5, 10, 20)
            NovaUi.menu(this, "Feed posts kept", counts.map { "Last $it" } + "Custom…") { which ->
                if (which < counts.size) {
                    FeatureStore.setPostKeepCount(this, counts[which])
                    postKeep.text = "Feed posts kept: last ${FeatureStore.postKeepCount(this)}"
                } else {
                    val field = NovaUi.input(this, "How many posts to keep (1 to 50)")
                    field.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    val col = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(field)
                        addView(NovaUi.button(this@AiActivity, "Keep") {
                            val n = field.text?.toString()?.toIntOrNull()
                            if (n != null && n in 1..50) {
                                FeatureStore.setPostKeepCount(this@AiActivity, n)
                                postKeep.text =
                                    "Feed posts kept: last ${FeatureStore.postKeepCount(this@AiActivity)}"
                            } else {
                                toast("Enter a number from 1 to 50.")
                            }
                        })
                    }
                    NovaUi.dialog(this, "Custom keep count", col)
                }
            }
        }
        column.addView(postKeep)
        column.addView(NovaUi.body(this,
            "Older posts drop off automatically once this many are kept. Like or dislike a post " +
                "and I write more of what you like.", 13f))
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun showAiSettings() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this,
            "Small everyday choices for the chat screen. Everything takes effect at once."))
        val hideVoice = CheckBox(this).apply {
            text = "Hide the voice button"
            isChecked = FeatureStore.hideAiVoiceButton(this@AiActivity)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setHideAiVoiceButton(this@AiActivity, checked)
                applyVoiceButtonVisibility()
            }
        }
        column.addView(hideVoice)
        column.addView(NovaUi.body(this,
            "Voice turns speech into a message with the microphone button beside the message box. " +
                "Hide it when the attach and send symbols are all you use — turn this off to bring it back.", 13f))
        val floatingStop = CheckBox(this).apply {
            text = "Floating stop button while the agent works"
            isChecked = FeatureStore.agentFloatingStopEnabled(this@AiActivity)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setAgentFloatingStopEnabled(this@AiActivity, checked)
                if (checked && !agentRunning) {
                    // Nothing to stop yet; the button appears with the next task.
                } else if (checked && agentRunning) {
                    AgentStopButton.show(applicationContext) { AgentControl.stopRequested = true }
                } else {
                    AgentStopButton.hide()
                }
                if (checked && !AgentOverlay.canDraw(this@AiActivity)) {
                    toast("The floating button needs Display over other apps; the agent's Stop in chat always works.")
                }
            }
        }
        column.addView(floatingStop)
        column.addView(NovaUi.body(this,
            "A small Stop button floats over everything while the agent drives the phone, " +
                "so a task can be stopped from any app. " +
                "Drag it to move it; tap it to stop. Needs Display over other apps.", 13f))
        val showAvatar = CheckBox(this).apply {
            text = "Show my avatar"
            isChecked = FeatureStore.avatarVisible(this@AiActivity)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setAvatarVisible(this@AiActivity, checked)
                refreshHeader()
                refreshMessages()
            }
        }
        column.addView(showAvatar)
        column.addView(NovaUi.body(this,
            "My face in the header and beside my messages. Hide it and the chat is " +
                "text-only; the avatar itself is unchanged.", 13f))
        val autoSpeak = CheckBox(this).apply {
            text = "Read replies aloud automatically"
            isChecked = FeatureStore.rawFlag(this@AiActivity, "ai_auto_speak")
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setRawFlag(this@AiActivity, "ai_auto_speak", checked)
            }
        }
        column.addView(autoSpeak)
        column.addView(NovaUi.body(this,
            "Off: tap the speaker button under a reply (or Listen in its menu) to hear it read out.", 13f))
        val composerAboveKeyboard = CheckBox(this).apply {
            text = "Keep the message box above the keyboard"
            isChecked = !FeatureStore.rawFlag(this@AiActivity, "ai_composer_pan")
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setRawFlag(this@AiActivity, "ai_composer_pan", !checked)
                applyComposerKeyboardMode()
            }
        }
        column.addView(composerAboveKeyboard)
        column.addView(NovaUi.body(this,
            "On (the default): while you type, the message box sits right above the keyboard. " +
                "Off: the whole screen pans up instead.", 13f))
        addPostKeepSetting(column)
        val codeColor = CheckBox(this).apply {
            text = "Colour-code code in replies"
            isChecked = FeatureStore.codeHighlighting(this@AiActivity)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setCodeHighlighting(this@AiActivity, checked)
                refreshMessages()
            }
        }
        column.addView(codeColor)
        column.addView(NovaUi.body(this,
            "On (the default): code blocks are shown with colours for keywords, strings, " +
                "numbers and comments. Off: plain monospace.", 13f))
        val finalOnly = CheckBox(this).apply {
            text = "Only deliver final results (no live streaming)"
            isChecked = FeatureStore.aiStreamFinalOnly(this@AiActivity)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setAiStreamFinalOnly(this@AiActivity, checked)
            }
        }
        column.addView(finalOnly)
        column.addView(NovaUi.body(this,
            "On (the default): wait for the whole reply, then show it once, formatted. " +
                "Off: replies stream in as they are written, code included.", 13f))
        val liveSearch = CheckBox(this).apply {
            text = "Live web search — off uses Strata's RSS news instead"
            isChecked = FeatureStore.liveWebSearch(this@AiActivity)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setLiveWebSearch(this@AiActivity, checked)
            }
        }
        column.addView(liveSearch)
        column.addView(NovaUi.body(this,
            "Per provider, and on by default — except Gemini, which starts OFF: free-tier " +
                "Gemini keys cannot use Google Search grounding at all (it needs billing on " +
                "the API project; a Google AI Pro subscription alone does not unlock it), so " +
                "Gemini answers come from Strata's RSS news lookup until you turn Gemini's " +
                "switch on. Claude, OpenAI, OpenRouter and Perplexity ground their answers in " +
                "live web results when this is on, sources listed under the reply. Either way " +
                "this switch applies to the provider in use right now.", 13f))
        val voiceMode = NovaUi.button(this,
            "Voice input: ${com.supernova.launcher.ui.VoiceInput.modeLabel(this)}") {
            val modes = listOf(
                com.supernova.launcher.ui.VoiceInput.MODE_AUTO to "Automatic",
                com.supernova.launcher.ui.VoiceInput.MODE_RECOGNIZER to "System voice typing",
                com.supernova.launcher.ui.VoiceInput.MODE_ON_DEVICE to "On-device speech (Android 12+)",
                com.supernova.launcher.ui.VoiceInput.MODE_RECORD to "Record audio (voice messages)"
            )
            NovaUi.menu(this, "Voice input", modes.map { it.second }) { which ->
                com.supernova.launcher.ui.VoiceInput.setMode(this, modes[which].first)
                toast("Voice input: ${modes[which].second}.")
            }
        }
        column.addView(voiceMode)
        column.addView(NovaUi.body(this,
            "Shared by chat and the search bars. Automatic tries the system recognizer, then " +
                "on-device speech, then recording — and keeps whichever works as the default.", 13f))
        val diceDefault = CheckBox(this).apply {
            text = "DiceBear by default for avatar changes"
            isChecked = FeatureStore.avatarDicebearDefault(this@AiActivity)
            setTextColor(NovaUi.primaryText(this@AiActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setAvatarDicebearDefault(this@AiActivity, checked)
            }
        }
        column.addView(diceDefault)
        column.addView(NovaUi.body(this,
            "On: when you ask me (in chat or through the agent) for a new face, I design a " +
                "DiceBear unless you name a built-in style. Off: built-in drawn styles come first.", 13f))
        dialog("AI settings", column)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun showMoreMenu() {
        val searchLabel = "Live web search: " +
            if (FeatureStore.liveWebSearch(this)) "On" else "Off (RSS news instead)"
        NovaUi.menu(
            this, "Strata",
            listOf(
                "Memory", "Soul", "Scheduled tasks", "Feed posts", "Artifacts", "AI images",
                "Media", "Screenshot", "Record the screen", "AI settings", "Rename me",
                "Avatar", "Delete this chat", searchLabel
            )
        ) { which ->
            when (which) {
                0 -> safeAction("Memory") { showMemory() }
                1 -> safeAction("Soul") { showSoul() }
                2 -> safeAction("Tasks") { showTasks() }
                3 -> safeAction("Feed posts") { showPosts() }
                4 -> safeAction("Artifacts") { showArtifacts() }
                5 -> safeAction("AI images") { startActivity(Intent(this, AiImageActivity::class.java)) }
                6 -> safeAction("Media") { startActivity(Intent(this, MediaActivity::class.java)) }
                7 -> safeAction("Screenshot") { takeScreenshotNow() }
                8 -> safeAction("Record") { toggleRecording() }
                9 -> safeAction("AI settings") { showAiSettings() }
                10 -> safeAction("Rename") { showNameSetup(editing = true) }
                AVATAR_MENU_INDEX -> safeAction("Avatar") { showAvatarPicker() }
                LIVE_SEARCH_MENU_INDEX -> safeAction("Live web search") { toggleLiveWebSearch() }
                else -> safeAction("Delete chat") { deleteCurrentChat() }
            }
        }
    }

    // The More menu's web-search switch: off hands live questions back
    // to Strata's own RSS lookup (news digests, prices with charts);
    // on lets supporting providers ground answers in the web again.
    private fun toggleLiveWebSearch() {
        val now = !FeatureStore.liveWebSearch(this)
        FeatureStore.setLiveWebSearch(this, now)
        toast(
            if (now) {
                "Live web search on — supporting providers ground answers in the web."
            } else {
                "Live web search off — news and prices use Strata's RSS lookup again."
            }
        )
    }

    // The saved web pages: open one full screen, pin it to the home
    // screen, or delete it for good.
    private fun showArtifacts() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this,
            "Web pages you saved from AI code previews. Open one, put it on your home screen, or delete it."))
        fun rebuildList() {
            column.removeAllViews()
            column.addView(NovaUi.body(this,
                "Web pages you saved from AI code previews. Open one, put it on your home screen, or delete it."))
            val all = Artifacts.list(this)
            if (all.isEmpty()) {
                column.addView(NovaUi.body(this,
                    "Nothing saved yet. Tap Preview on a web page in chat, then Save as artifact."))
                return
            }
            all.forEach { artifact ->
                val row = NovaUi.row(this)
                val whenText = java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(artifact.ts))
                row.addView(NovaUi.body(this, "${artifact.title}\n$whenText", 14f,
                    NovaUi.primaryText(this)), LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ))
                row.addView(NovaUi.smallButton(this, "Open") {
                    startActivity(
                        Intent(this, HtmlPreviewActivity::class.java)
                            .putExtra(HtmlPreviewActivity.EXTRA_ARTIFACT_ID, artifact.id)
                    )
                })
                row.addView(NovaUi.smallButton(this, "Home") {
                    if (Artifacts.pinToHome(this, artifact)) {
                        toast("Confirm the shortcut to add it to your home screen.")
                    } else {
                        toast("Pinning shortcuts is not supported by this launcher.")
                    }
                })
                row.addView(NovaUi.smallButton(this, "Delete") {
                    Artifacts.delete(this, artifact.id)
                    rebuildList()
                })
                column.addView(row)
            }
        }
        rebuildList()
        dialog("Artifacts", column)
    }

    private fun showChats() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlg: android.app.Dialog? = null
        val chats = FeatureStore.chats(this)
        val ordered = listOfNotNull(chats.firstOrNull { it.id == FeatureStore.MAIN_ID }) +
            chats.filter { it.id != FeatureStore.MAIN_ID }
        ordered.forEach { chat ->
            val row = NovaUi.row(this)
            // The title takes the space the buttons leave: a long name
            // ellipsizes instead of pushing Rename/Delete off the row.
            row.addView(NovaUi.smallButton(this, chat.title.ifBlank { "Chat" }) {
                tempChat = null; chatId = chat.id; refreshHeader(); refreshMessages()
                dlg?.dismiss()
            }.apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(NovaUi.smallButton(this, "Rename") { renameChat(chat.id) })
            if (chat.id == FeatureStore.MAIN_ID) {
                row.addView(NovaUi.smallButton(this, "Clear") {
                    FeatureStore.clearChat(this, chat.id); refreshMessages(); toast("Main chat cleared.")
                })
            } else {
                row.addView(NovaUi.smallButton(this, "Delete") {
                    FeatureStore.deleteChat(this, chat.id)
                    if (chatId == chat.id) chatId = FeatureStore.MAIN_ID
                    refreshHeader(); refreshMessages()
                    dlg?.dismiss(); toast("Chat deleted.")
                })
            }
            column.addView(row)
        }
        column.addView(NovaUi.button(this, "New side chat") {
            val chat = FeatureStore.newSideChat(this)
            tempChat = null; chatId = chat.id; refreshHeader(); refreshMessages()
            dlg?.dismiss()
            toast("Side chat started.")
        })
        column.addView(NovaUi.button(this, "Temporary chat (not saved)") {
            tempChat = FeatureStore.Chat("temp", "Temporary"); tempPersonalized = false
            refreshHeader(); refreshMessages()
            dlg?.dismiss()
        })
        dlg = dialog("Chats", column)
    }

    private fun renameChat(id: String) {
        val chat = FeatureStore.chats(this).firstOrNull { it.id == id } ?: return
        val field = NovaUi.input(this, "Chat name")
        field.setText(chat.title)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(field)
        var dlg: android.app.Dialog? = null
        column.addView(NovaUi.button(this, "Save name") {
            val name = field.text?.toString()?.trim().orEmpty()
            if (name.isNotBlank()) {
                FeatureStore.putChat(this, chat.copy(title = name))
                dlg?.dismiss()
                refreshHeader()
                toast("Chat renamed.")
            }
        })
        dlg = NovaUi.dialog(this, "Rename chat", column)
    }

    // A side chat with a few messages gets a name the assistant writes,
    // instead of staying "Side chat". The user can rename it after.
    private fun maybeNameChat(id: String) {
        if (id == FeatureStore.MAIN_ID) return
        val chat = FeatureStore.chats(this).firstOrNull { it.id == id } ?: return
        if (chat.title.isNotBlank() && chat.title != "Side chat") return
        if (chat.messages.size < 3) return
        val firstUser = chat.messages.firstOrNull { it.role == "user" }?.text ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val title = AiEngine.askOnce(
                this@AiActivity,
                "Give this conversation a short title of at most five words. " +
                    "Reply with the title only, no quotes.\n\nUser: ${firstUser.take(400)}",
                allowLiveSearch = false
            ).getOrNull()?.trim()?.lineSequence()?.firstOrNull()?.take(48)
            if (title.isNullOrBlank()) return@launch
            withContext(Dispatchers.Main) {
                val current = FeatureStore.chats(this@AiActivity).firstOrNull { it.id == id } ?: return@withContext
                if (current.title.isBlank() || current.title == "Side chat") {
                    FeatureStore.putChat(this@AiActivity, current.copy(title = title))
                    refreshHeader()
                }
            }
        }
    }

    // Strata's long-term memory, organized: what the file is (the header it
    // opens with in every conversation), the facts by kind, and the tools
    // to add or forget. Facts are grouped by their opening words so
    // preferences, people and commitments read apart at a glance.
    private fun showMemory() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fill() {
            column.removeAllViews()
            // About this file — the note that heads MEMORY.md.
            val about = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                NovaUi.cardBackground(this@AiActivity, this)
                setPadding(NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 10),
                    NovaUi.dp(this@AiActivity, 12), NovaUi.dp(this@AiActivity, 10))
            }
            about.addView(NovaUi.body(this,
                "**About this file.** This is Strata’s long-term memory. It holds the facts and " +
                    "preferences Muse has decided are worth keeping about you and your life, " +
                    "gathered over time from your conversations and from your mail, chats, phone " +
                    "notifications, bank records and social activity. Strata reads it at the start " +
                    "of each conversation, and a background job brings it up to date after your " +
                    "conversations go quiet. It reflects Strata's understanding and can be out of " +
                    "date. You can edit anything here, or ask Strata to forget something. This " +
                    "note is not part of the file.", 13f, NovaUi.primaryText(this)))
            about.addView(NovaUi.body(this,
                "# MEMORY.md\n" +
                    "<!-- Your curated long-term memory: durable facts, preferences, and " +
                    "commitments. Keep it tight: promote what lasts here, and leave raw " +
                    "day-to-day detail in your daily notes. -->", 12f))
            column.addView(about)

            val mem = FeatureStore.memory(this)
            column.addView(NovaUi.title(this, "Remembered facts", 17f))
            if (mem.isEmpty()) {
                column.addView(NovaUi.body(this,
                    "Nothing remembered yet. Ask Strata to remember things, or add one below."))
            } else {
                column.addView(NovaUi.body(this, "${mem.size} fact(s), kept on this phone."))
                fun groupOf(fact: String): String {
                    val t = fact.lowercase()
                    return when {
                        t.startsWith("prefer") || t.contains("likes") ||
                            t.contains("favourite") || t.contains("favorite") -> "Preferences"
                        t.contains("family") || t.contains("wife") || t.contains("husband") ||
                            t.contains("mother") || t.contains("father") || t.contains("son") ||
                            t.contains("daughter") || t.contains("friend") -> "People"
                        t.contains("work") || t.contains("job") || t.contains("school") ||
                            t.contains("lives") || t.contains("live in") ||
                            t.contains("address") -> "Life and work"
                        t.startsWith("must") || t.contains("never") ||
                            t.contains("always") || t.contains("allergic") ||
                            t.contains("kosher") -> "Rules and care"
                        else -> "Facts"
                    }
                }
                mem.withIndex().groupBy { groupOf(it.value) }
                    .entries.sortedBy { it.key }.forEach { (group, items) ->
                        column.addView(NovaUi.body(this, group, 13f, NovaUi.primaryText(this)))
                        items.forEach { (index, fact) ->
                            val card = LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = android.view.Gravity.CENTER_VERTICAL
                                NovaUi.cardBackground(this@AiActivity, this)
                                setPadding(NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 8),
                                    NovaUi.dp(this@AiActivity, 10), NovaUi.dp(this@AiActivity, 8))
                            }
                            card.addView(NovaUi.body(this, fact, 14f, NovaUi.primaryText(this)),
                                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                            card.addView(NovaUi.smallButton(this, "Forget") {
                                val updated = FeatureStore.memory(this).toMutableList()
                                    .apply { removeAt(index) }
                                FeatureStore.saveMemory(this, updated); fill()
                            })
                            card.layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = NovaUi.dp(this@AiActivity, 6) }
                            column.addView(card)
                        }
                    }
            }
            column.addView(NovaUi.title(this, "Add or forget", 17f))
            val add = NovaUi.input(this, "Add a fact about me...")
            column.addView(add)
            column.addView(NovaUi.button(this, "Add to memory") {
                val text = add.text.toString().trim()
                if (text.isNotBlank()) { FeatureStore.remember(this, text); fill() }
            })
            column.addView(NovaUi.button(this, "Forget everything") {
                FeatureStore.saveMemory(this, emptyList()); fill(); toast("Memory cleared.")
            })
        }
        fill()
        val scroll = android.widget.ScrollView(this).apply { addView(column) }
        dialog("Memory", scroll)
    }

    private fun showSoul() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this,
            "This is my soul: the persona I follow. Edit it freely. (Changing it will be flagged to you here, and I will say so in chat.)"))
        val editor = NovaUi.input(this, "SOUL.md", multiline = true)
        editor.setText(FeatureStore.soul(this))
        column.addView(editor)
        column.addView(NovaUi.button(this, "Save soul") {
            FeatureStore.setSoul(this, editor.text.toString())
            appendAssistant("I updated my soul file as you asked. I will act from the new version from now on.")
            toast("Soul saved.")
        })
        column.addView(NovaUi.button(this, "Reset soul to the default") {
            FeatureStore.resetSoul(this); editor.setText(FeatureStore.SOUL_DEFAULT); toast("Soul reset to the default.")
        })
        dialog("Soul", column)
    }

    private fun showProviders() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fill() {
            column.removeAllViews()
            val current = AiProvider.of(FeatureStore.providerId(this))
            column.addView(NovaUi.body(this, "Provider: ${current.label}\nModel: ${AiClient.defaultModel(current, FeatureStore.model(this))}"))
            column.addView(NovaUi.body(this,
                "Pollinations is free and needs no sign-up. For other providers, paste a key: you can save several keys per provider and rotate between them. Keys stay on this phone."))
            AiProvider.entries.forEach { provider ->
                val marker = if (provider == current) "* " else ""
                column.addView(NovaUi.smallButton(this, "$marker${provider.label}") {
                    FeatureStore.setProviderId(this, provider.name); fill(); refreshHeader()
                    ensureLiveModel()
                })
            }
            if (current == AiProvider.CUSTOM) {
                val base = NovaUi.input(this, "Server address, e.g. https://my-host/v1")
                base.setText(FeatureStore.customBaseUrl(this))
                column.addView(base)
                column.addView(NovaUi.button(this, "Save server address") {
                    FeatureStore.setCustomBaseUrl(this, base.text.toString()); toast("Saved.")
                })
            }
            if (current.needsKey) {
                val keys = FeatureStore.apiKeys(this, current.name)
                if (keys.isEmpty()) column.addView(NovaUi.body(this, "No ${current.label} key saved yet."))
                keys.forEachIndexed { index, key ->
                    val masked = if (key.length > 7) key.take(3) + "••••••" + key.takeLast(2) else "••••••"
                    val row = NovaUi.row(this)
                    row.addView(NovaUi.body(this, "Key ${index + 1}: $masked", 13f, NovaUi.primaryText(this)),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(NovaUi.smallButton(this, if (index == 0) "Active" else "Use") {
                        val reordered = keys.toMutableList().apply { removeAt(index); add(0, key) }
                        FeatureStore.setApiKeys(this, current.name, reordered); fill()
                    })
                    row.addView(NovaUi.smallButton(this, "Delete") {
                        FeatureStore.removeApiKey(this, current.name, index); fill()
                    })
                    column.addView(row)
                }
                val keyInput = NovaUi.input(this, current.keyHint.ifBlank { "Paste an API key" })
                column.addView(keyInput)
                column.addView(NovaUi.button(this, "Add key") {
                    val value = keyInput.text.toString().trim()
                    if (value.isNotBlank()) {
                        FeatureStore.addApiKey(this, current.name, value); fill(); toast("Key saved on this phone.")
                        ensureLiveModel()
                    }
                })
            }
            // Brave Image Search (optional): web-wide pictures for the
            // picture search, under its own provider name (independent
            // of the chat provider above). No key: Brave is skipped.
            val braveKeys = FeatureStore.apiKeys(this, "brave")
            if (braveKeys.isNotEmpty()) {
                val saved = braveKeys.first()
                val masked = if (saved.length > 7) {
                    saved.take(3) + "••••••" + saved.takeLast(2)
                } else {
                    "••••••"
                }
                val braveRow = NovaUi.row(this)
                braveRow.addView(
                    NovaUi.body(this, "Brave image search key: $masked", 13f, NovaUi.primaryText(this)),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                braveRow.addView(NovaUi.smallButton(this, "Remove") {
                    FeatureStore.setApiKeys(this, "brave", emptyList())
                    fill()
                    toast("Brave key removed.")
                })
                column.addView(braveRow)
            } else {
                column.addView(
                    NovaUi.body(
                        this,
                        "Brave image search key (optional): without one, picture search uses the free sources only.",
                        13f, NovaUi.primaryText(this)
                    )
                )
            }
            val braveInput = NovaUi.input(this, "Brave Search API key (optional)")
            column.addView(braveInput)
            column.addView(NovaUi.button(this, "Save Brave key") {
                val value = braveInput.text.toString().trim()
                if (value.isNotBlank()) {
                    FeatureStore.setApiKeys(this, "brave", listOf(value))
                    fill()
                    toast("Brave key saved on this phone.")
                }
            })
            // Thinking level, for the models that reason.
            val thinking = FeatureStore.thinkingLevel(this, current.name)
            val thinkRow = NovaUi.row(this)
            thinkRow.addView(NovaUi.body(this, "Thinking:", 13f, NovaUi.primaryText(this)))
            listOf("" to "Default", "LOW" to "Low", "MEDIUM" to "Medium", "HIGH" to "High")
                .forEach { (value, label) ->
                    thinkRow.addView(NovaUi.smallButton(this, if (thinking == value) "[$label]" else label) {
                        FeatureStore.setThinkingLevel(this, current.name, value)
                        fill()
                    })
                }
            column.addView(thinkRow)
            column.addView(NovaUi.smallButton(this, "How to get an API key") {
                showKeyHelp(current)
            })
            column.addView(NovaUi.button(this, "Fetch live models") {
                toast("Fetching models from ${current.label}...")
                lifecycleScope.launch(Dispatchers.IO) {
                    val key = FeatureStore.apiKey(this@AiActivity, current.name)
                    val result = AiClient.fetchModels(this@AiActivity, current, key)
                    withContext(Dispatchers.Main) {
                        val models = result.getOrElse { emptyList() }
                        if (models.isEmpty()) {
                            toast("Could not fetch models: ${result.exceptionOrNull()?.message ?: "empty list"}")
                        } else {
                            showModelPicker(current, models)
                        }
                    }
                }
            })
            val imageModelInput = NovaUi.input(this, "Image model for ${current.label} (blank = default)")
            imageModelInput.setText(FeatureStore.imageModel(this, current.name))
            column.addView(imageModelInput)
            column.addView(NovaUi.button(this, "Save image model") {
                FeatureStore.setImageModel(this, current.name, imageModelInput.text.toString())
                toast("Image model saved for ${current.label}.")
            })
            column.addView(NovaUi.body(this, "Keys stay on this phone and survive switching providers — pick a provider above and its models are still here."))

            column.addView(NovaUi.body(this, "Current model: ${AiClient.defaultModel(current, FeatureStore.model(this))}. Change it above any time."))
        }
        fill()
        dialog("Providers and keys", column)
    }

    // Where each provider's key comes from, with Gemini first: free to
    // start, and the shortest sign-up.
    private fun showKeyHelp(provider: AiProvider) {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this,
            "Recommended first: Gemini. It is free to start and the key takes a minute:\n" +
                "1) Open Google AI Studio. 2) Sign in with a Google account. 3) Tap Get API key.\n" +
                "4) Create API key. 5) Copy it (it starts AIza...) and paste it here under Gemini (Google).",
            13f, NovaUi.primaryText(this)))
        column.addView(NovaUi.body(this,
            "One catch: Google Search grounding (live web search) is NOT on the free tier — " +
                "its limit there is 0, so grounded calls are refused. Grounding needs billing " +
                "enabled on the API project in AI Studio (Paid Tier 1); a Google AI Pro " +
                "subscription alone does not unlock it. That is why live search starts OFF " +
                "for Gemini here: with it off, news and prices use Strata's built-in RSS lookup " +
                "instead, which needs no key at all. Paid key? Turn Gemini's switch on in AI " +
                "settings and Strata re-tests it.",
            13f))
        column.addView(NovaUi.button(this, "Open the Gemini key page") {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://aistudio.google.com/app/apikey")))
            }
        })
        val help = mapOf(
            AiProvider.OPENAI to "OpenAI: platform.openai.com, API keys, Create new secret key (starts sk-). Needs billing.",
            AiProvider.ANTHROPIC to "Claude: console.anthropic.com, API keys, Create key (starts sk-ant-).",
            AiProvider.OPENROUTER to "OpenRouter: openrouter.ai, Keys, Create key (starts sk-or-). Many models, one key.",
            AiProvider.GROQ to "Groq: console.groq.com, API keys (starts gsk_). Fast and free to try.",
            AiProvider.NVIDIA to "NVIDIA: build.nvidia.com, pick a model, Get API key (starts nvapi-).",
            AiProvider.POLLINATIONS to "Pollinations is free and needs no key at all: just pick it as the provider."
        )
        column.addView(NovaUi.body(this,
            help[provider] ?: "Open the provider's developer console (the API section of its site), create a key, and paste it here. The hint under the field shows what its keys look like.",
            13f))
        column.addView(NovaUi.body(this,
            "Paste the key into the field under the provider and tap Add key. Keys stay on this phone.", 12f))
        dialog("How to get a key", column)
    }

    private fun showModelPicker(provider: AiProvider, models: List<String>) {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val current = AiClient.defaultModel(provider, FeatureStore.model(this))
        // Gemini: free-tier models first, every row labelled with its
        // tier (Google's API carries no pricing, so the tiers are the
        // curated table in AiProviders — unknown stays unknown).
        val ordered = if (provider == AiProvider.GEMINI) {
            column.addView(NovaUi.body(this,
                "Free-tier models first. Paid-only models need billing on the API project — " +
                    "a free key is refused there.", 12f))
            models.sortedWith(compareBy { AiClient.geminiTierRank(it) })
        } else {
            models
        }
        ordered.take(120).forEach { model ->
            val tierSuffix = if (provider == AiProvider.GEMINI) {
                " · ${AiClient.geminiTierLabel(model)}"
            } else {
                ""
            }
            val label = (if (model == current) "* " else "") + model + tierSuffix
            column.addView(NovaUi.smallButton(this, label) {
                FeatureStore.setModel(this, model); refreshHeader(); toast("Model set to $model.")
                if (provider == AiProvider.GEMINI &&
                    AiClient.geminiTier(model) == ModelTier.PAID
                ) {
                    toast("$model is paid-only: a free Gemini key will be refused (429). " +
                        "Pick a free-tier model above unless your project has billing.")
                }
            })
        }
        dialog("Live models from ${provider.label}", column)
    }

    private fun showTasks() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun fill() {
            column.removeAllViews()
            // How this screen works, field by field, before anything else.
            column.addView(NovaUi.body(this,
                "Scheduled tasks run by themselves in the background — you write what to do " +
                    "once, and Strata does it at the time you pick, then notifies you with the result. " +
                    "You do not need to keep this screen open.", 13f, NovaUi.primaryText(this)))
            column.addView(NovaUi.body(this,
                "Task — the instruction itself, in plain words. Examples: “Check the weather and tell me " +
                    "how to dress”, “Read me the headlines”, “Check if the machine shop replied”. Write it " +
                    "like you would say it in chat.", 13f))
            column.addView(NovaUi.body(this,
                "In how many minutes — when it runs, counted from now. 60 means one hour from now, " +
                    "1440 means tomorrow at this time. For a task at a set clock time (for example " +
                    "“every day at 8:00”), work out the minutes until then and tick Repeat every day.", 13f))
            column.addView(NovaUi.body(this,
                "Repeat every day — unticked runs once; ticked runs again every day at the same time " +
                    "until you delete it below.", 13f))
            column.addView(NovaUi.body(this,
                "Run as agent — unticked, Strata answers in chat (weather, news, questions, searches). " +
                    "Ticked, Strata controls the phone itself: opens apps, taps, types, screenshots — " +
                    "use it for jobs that need doing on the phone, not just asking. Agent tasks need " +
                    "Strata turned on in Accessibility settings.", 13f))
            column.addView(NovaUi.body(this,
                "Results arrive as a notification (and agent results also land in the main chat). " +
                    "Delete removes a task so it never runs again.", 13f))
            column.addView(NovaUi.title(this, "Your tasks", 16f))
            val tasks = FeatureStore.tasks(this)
            if (tasks.isEmpty()) {
                column.addView(NovaUi.body(this,
                    "No scheduled tasks yet. Fill in the fields below and tap Schedule task."))
            }
            tasks.forEach { task ->
                val whenText = java.text.SimpleDateFormat("EEE d MMM, HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(task.triggerEpochMs))
                val row = NovaUi.row(this)
                row.addView(NovaUi.body(this,
                    "${if (task.agent) "Agent" else "Chat"}${if (task.daily) " daily" else ""} · $whenText\n${task.prompt}",
                    13f, NovaUi.primaryText(this)),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(NovaUi.smallButton(this, "Delete") {
                    FeatureStore.removeTask(this, task.id); TaskScheduler.cancel(this, task); fill()
                })
                column.addView(row)
            }
            column.addView(NovaUi.title(this, "New task", 16f))
            val prompt = NovaUi.input(this, "What should I do? e.g. Check the weather and tell me how to dress, or the news")
            column.addView(prompt)
            val minutes = NovaUi.input(this, "In how many minutes from now? (60 = one hour; 1440 = tomorrow this time)")
            minutes.setText("60"); minutes.inputType = android.text.InputType.TYPE_CLASS_NUMBER
            column.addView(minutes)
            val daily = CheckBox(this).apply {
                text = "Repeat every day at this time"
                setTextColor(NovaUi.primaryText(this@AiActivity))
            }
            val agent = CheckBox(this).apply {
                text = "Run as agent — control the phone (opens apps, taps, types)"
                setTextColor(NovaUi.primaryText(this@AiActivity))
            }
            column.addView(daily); column.addView(agent)
            column.addView(NovaUi.button(this, "Schedule task") {
                val text = prompt.text.toString().trim()
                if (text.isBlank()) { toast("Write the task first."); return@button }
                val mins = minutes.text.toString().toIntOrNull() ?: 60
                val at = System.currentTimeMillis() + mins.coerceAtLeast(1) * 60_000L
                val task = FeatureStore.ScheduledTask(
                    id = "task-" + UUID.randomUUID().toString().take(8),
                    prompt = text,
                    triggerEpochMs = at,
                    daily = daily.isChecked,
                    agent = agent.isChecked
                )
                FeatureStore.addTask(this, task); TaskScheduler.schedule(this, task)
                val whenText = java.text.SimpleDateFormat("EEE d MMM, HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(at))
                fill()
                toast("Task scheduled for $whenText${if (daily.isChecked) ", repeating daily" else ""}.")
            })
        }
        fill()
        dialog("Scheduled tasks", column)
    }

    // The post's picture in the background: the image the AI embedded from
    // the internet when it gave a URL, else one generated from its IMAGE line.
    private fun generatePostImage(post: FeatureStore.AiPost) {
        lifecycleScope.launch(Dispatchers.IO) {
            FeatureStore.attachPostImage(this@AiActivity, post)
        }
    }

    private fun showPosts() {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(NovaUi.body(this,
            "AI-written feed posts appear here, with images. While AI feed is on in Settings, posts are generated on your topics (or your interests and the day's news)."))
        val topic = NovaUi.input(this, "Topic (blank = your interests and the news)")
        val length = NovaUi.input(this, "Length in words (40 to 1200)")
        length.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        column.addView(topic); column.addView(length)
        val latest = FeatureStore.posts(this).firstOrNull()
        val preview = TextView(this).apply {
            textSize = 14f
            setTextColor(NovaUi.primaryText(this@AiActivity))
            if (latest != null) text = "${latest.title}\n\n${latest.body}"
        }
        column.addView(preview)
        column.addView(NovaUi.button(this, "Generate a post now") {
            val graph = (application as SupernovaApp).graph
            lifecycleScope.launch(Dispatchers.IO) {
                val prefs = graph.preferences.snapshot()
                val topicText = topic.text.toString().trim().ifBlank { prefs.aiFeedTopic }
                val words = length.text.toString().toIntOrNull() ?: prefs.aiFeedLengthWords
                val memory = FeatureStore.memory(this@AiActivity)
                val interests = memory.joinToString("; ")
                // Today's real stories for the user's interests, so the post
                // is written about something that actually happened.
                val digest = LiveLookup.newsDigest(
                    memory.take(3).ifEmpty { listOf(topicText.ifBlank { "top stories" }) }
                )
                val prompt = buildString {
                    append("Write one feed post of about ").append(words.coerceIn(40, 1200))
                    append(" words, focused on current news from around the world today, chosen and framed for this user. Topic: ").append(topicText.ifBlank { "the user's interests (${interests.ifBlank { "technology and the world today" }}) and what is happening in the world right now" }).append("\n")
                    if (digest.isNotBlank()) {
                        append("These are real stories from today (title (source): snippet). ")
                        append("Write the post about the single most newsworthy one that fits the ")
                        append("user's interests, grounded in what these articles say — do not invent ")
                        append("events or details:\n")
                        append(digest)
                        append("\n")
                    }
                    val votes = FeatureStore.postVoteSummary(this@AiActivity)
                    if (votes.isNotBlank()) {
                        append(votes).append(" ")
                        append("Write this post in the style of what the user liked and away from ")
                        append("what they did not like.\n")
                    }
                    append("Focus on ONE specific thing: pick a single one of the user's interests ")
                    append("and write about just that — do not blend several topics or headlines in.\n")
                    val recent = FeatureStore.recentPostTopics(this@AiActivity)
                    if (recent.isNotBlank()) {
                        append("These recent posts already covered the topics and pictures below. Do ")
                        append("NOT write about the same thing or use the same or a similar picture:\n")
                        append(recent)
                        append("\n")
                    }
                    append("Reply in exactly this format:\nTITLE: <one line title>\nBODY: <the post>\n" +
                        "IMAGE_QUERY: <short search terms naming the specific person, place, " +
                        "event or thing the post is about, e.g. Frank Sinatra performing live>\n" +
                        "IMAGE: <one line describing an image that fits the post, " +
                        "used only if no real photo is found>")
                    append("\nThe BODY is plain text: never put the image URL, a markdown image, or a ")
                    append("source/link line in it — the picture is attached separately.")
                }
                val raw = AiEngine.askOnce(this@AiActivity, prompt).getOrElse {
                    withContext(Dispatchers.Main) { toast("Could not write a post: ${it.message ?: ""}") }
                    return@launch
                }
                val (title, body) = AiEngine.parsePost(raw, "Feed post")
                val imageLine = raw.lineSequence().firstOrNull { it.startsWith("IMAGE:") }
                    ?.removePrefix("IMAGE:")?.trim().orEmpty()
                val imageUrl = raw.lineSequence().firstOrNull { it.startsWith("IMAGE_URL:") }
                    ?.removePrefix("IMAGE_URL:")?.trim().orEmpty()
                    .substringBefore(' ').trim(' ', '"', '\'')
                    .ifBlank {
                        Regex("!\\[[^\\]]*]\\((https?://[^)\\s]+)\\)").find(body)
                            ?.groupValues?.getOrNull(1).orEmpty()
                    }
                val imageQuery = raw.lineSequence()
                    .firstOrNull { it.startsWith("IMAGE_QUERY:") }
                    ?.removePrefix("IMAGE_QUERY:")?.trim().orEmpty()
                val post = FeatureStore.AiPost(
                    title, body, imageLine.ifBlank { title }, imageUrl = imageUrl,
                    imageQuery = imageQuery
                )
                FeatureStore.addPost(this@AiActivity, post)
                generatePostImage(post)
                withContext(Dispatchers.Main) {
                    preview.text = "${post.title}\n\n${post.body}"
                    toast("Post written. It also shows in the feed posts list next time.")
                }
            }
        })
        val posts = FeatureStore.posts(this)
        if (posts.isNotEmpty()) {
            column.addView(NovaUi.body(this, "Older posts"))
            posts.take(5).forEach { post ->
                column.addView(NovaUi.smallButton(this, post.title.take(60)) {
                    startActivity(Intent(this, AiImageActivity::class.java)
                        .putExtra(AiImageActivity.EXTRA_PROMPT, post.imagePrompt))
                })
            }
        }
        dialog("Feed posts", column)
    }

    // -- Screen tools -------------------------------------------------------------

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun takeScreenshotNow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !SupernovaAccessibilityService.isConnected()) {
            NovaUi.confirm(
                this, "Accessibility needed",
                "Screenshots and phone control need Strata turned on in Accessibility " +
                    "settings. Nothing else changes.",
                "Open Accessibility settings"
            ) {
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            return
        }
        // The screenshot shows in the panel, anchored at the chat's end.
        agentAnchorIndex = currentMessages().lastIndex
        refreshMessages()
        livePanel.visibility = View.VISIBLE
        liveStatus.text = "Taking a screenshot..."
        SupernovaAccessibilityService.takeScreenshot { bitmap ->
            if (bitmap == null) {
                liveStatus.text = "Screenshot failed."
                liveImage.visibility = View.GONE
                return@takeScreenshot
            }
            liveImage.visibility = View.VISIBLE
            liveImage.setImageBitmap(bitmap)
            liveStatus.text = "Screenshot. Use Save in AI images to keep it, or it is in your gallery."
            lifecycleScope.launch(Dispatchers.IO) {
                NovaMedia.saveBitmapToGallery(this@AiActivity, bitmap, "nova_screenshot_${System.currentTimeMillis()}.jpg")
            }
            appendAssistant("Screenshot taken and saved to your gallery.")
        }
    }

    private fun toggleRecording() {
        if (recorder.isRecording) {
            val file = recorder.stopAndSave(this)
            toast(if (file != null) "Recording saved to your gallery (Movies)." else "Recording stopped.")
            return
        }
        @Suppress("DEPRECATION")
        val manager = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    companion object {
        // The marker line a designed avatar rides on in a chat reply.
        private const val AVATAR_JSON_MARKER = "AVATAR_JSON:"
        private val AVATAR_JSON_REGEX = Regex("""AVATAR_JSON:\s*(\{.*\})""")

        // The marker line a live price chart rides on in a chat reply.
        private const val CHART_JSON_MARKER = "CHART_JSON:"
        private val CHART_JSON_REGEX = Regex("""CHART_JSON:\s*(\{.*\})""")

        // The marker lines a media card rides on in a chat reply (one per
        // card): the media system's whole payload, re-parsed on reopen.
        private const val MEDIA_CARD_JSON_MARKER = "MEDIA_CARD_JSON:"

        // An attachment the model itself carries is capped (it rides as
        // base64/text); media over the cap is still picked, staged for
        // the on-device converter instead of carried to the model.
        private const val ATTACH_MAX_MODEL_BYTES = 8_000_000L

        // What a bare "continue" sends in place of a fresh question, and
        // the short phrases that count as one.
        private const val CONTINUE_PROMPT =
            "[The user asked you to continue. Continue your previous message exactly " +
                "where it stopped, mid-word or mid-sentence if that is where it ended. " +
                "Do not repeat anything you already said, do not restart, and do not " +
                "add a preamble — just the continuation text.]"
        private val CONTINUE_PHRASES = setOf(
            "continue", "resume", "go on", "keep going", "carry on",
            "continue please", "please continue", "resume please",
            "pick up where you left off", "where were we", "and then",
            "then what", "what happened next", "finish that", "finish it",
            "complete it"
        )
        private val MEDIA_EXTS = setOf(
            "mp4", "webm", "mov", "mkv", "3gp", "m4v", "mp3", "m4a", "aac",
            "ogg", "wav", "opus", "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic"
        )

        // Indices into a mediaCardJsonRanges entry: where the marker starts,
        // where the JSON object starts, where it ends.
        private const val MEDIA_RANGE_MARKER = 0
        private const val MEDIA_RANGE_JSON_START = 1
        private const val MEDIA_RANGE_END = 2

        // How often a playing card's bar and time follow the player, the
        // pixel cap a card's artwork is decoded to, and the QR's side.
        private const val MEDIA_POLL_MS = 500L
        private const val LIVE_PARTIAL_THROTTLE_MS = 150L
        private const val MSG_LINE_SPACING = 1.3f
        private const val ARTWORK_MAX_PX = 512
        private const val QR_SIZE_PX = 512

        // How long the avatar stays in its responding state after an answer
        // lands before settling back to idle.
        private const val RESPONDING_HOLD_MS = 1200L
        // Most avatar preview cards one reply may offer.
        private const val MAX_AVATAR_CARDS = 4
        private const val LISTEN_BUTTON_DP = 30
        // The More menu's Avatar entry (its list grew with Artifacts).
        private const val AVATAR_MENU_INDEX = 11
        // The More menu's last entry: the live-web-search switch.
        private const val LIVE_SEARCH_MENU_INDEX = 13
        // Code colouring: one pass over comments/strings/keywords/numbers.
        private const val CODE_C_COMMENT = 0xFF7CA54B.toInt()
        private const val CODE_C_STRING = 0xFFCE9178.toInt()
        private const val CODE_C_KEYWORD = 0xFF569CD6.toInt()
        private const val CODE_C_NUMBER = 0xFFB5CEA8.toInt()
        private val CODE_TOKEN = Regex(
            "(?<comment>//[^\\n]*|/\\*[\\s\\S]*?\\*/|<!--[\\s\\S]*?-->|#[^\\n]*)" +
                "|(?<string>\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*')" +
                "|(?<keyword>\\b(?:" +
                "fun|val|var|if|else|when|for|while|return|class|object|interface|import|package|" +
                "public|private|protected|static|void|int|float|double|boolean|bool|string|" +
                "true|false|null|nil|def|self|None|True|False|lambda|elif|except|pass|break|" +
                "continue|global|del|raise|yield|async|await|function|const|let|this|new|try|" +
                "catch|finally|throw|extends|implements|in|of|is|as|with|switch|case|do|struct|" +
                "enum|impl|pub|use|mod|fn|mut|loop|match|super|constructor|virtual|override|" +
                "abstract|final|unsigned|signed|typedef|sizeof|from|to|each|operator|inline|" +
                "reified|companion|init|data|sealed|open|annotation|expect|actual|suspend|" +
                "vararg|on|where|typeof|instanceof|delete|undefined|NaN" +
                ")\\b)" +
                "|(?<number>\\b\\d+(?:\\.\\d+)?\\b)"
        )
        private val HTML_MARKERS = listOf(
            "<!doctype", "<html", "<body", "<div", "<p>", "<p ", "<button", "<section"
        )
        private const val LEVEL_POLL_MS = 120L
        // The DiceBear suggestion grid: how many faces per batch/row, and
        // the render size a thumbnail is fetched at.
        private const val DICE_BATCH_COUNT = 12
        private const val DICE_GRID_COLS = 4
        private const val DICE_THUMB_DP = 64
        private const val DICE_THUMB_MIN_DP = 40
        private const val DICE_THUMB_GAP_DP = 6
        private const val DICE_DIALOG_INSET_DP = 48
        private const val AVATAR_CARD_THUMB_DP = 56

        private val AVATAR_STYLES = listOf(
            "ORB" to "Orb", "ROBOT" to "Robot", "SPARK" to "Spark", "GHOST" to "Ghost",
            "FACE" to "Face", "FACE2" to "Face short", "FACE3" to "Face curly", "FACE4" to "Face bun",
            "FACE5" to "Young man", "FACE6" to "Young spiky", "FACE7" to "Long hair", "FACE8" to "Glasses",
            "FACE9" to "Blonde", "FACE10" to "Silver", "FACE11" to "Redhead", "FACE12" to "Raven bun",
            "CAT" to "Cat", "OWL" to "Owl"
        )
        // One response per avatar tap, shuffled so it never repeats twice.
        private val AVATAR_TAP_LINES = listOf(
            "{name}, at your service.",
            "Still here. Ask away.",
            "Yes? I'm listening.",
            "Mm-hm. Go on.",
            "Present and accounted for.",
            "You've got my attention.",
            "What are we solving now?",
            "Right here.",
            "Tap noted. No rush.",
            "I'm yours for the next question.",
            "Good taste in assistants.",
            "Busy doing nothing. Your turn.",
            "That tickles a little. Carry on.",
            "Ask me something worth answering.",
            "I'm ready when you are.",
            "Poke received. What do you need?",
            "Here, as always.",
            "Less poking, more asking?",
            "I'll take that as a hello.",
            "Hello to you too.",
            "At your service — {name}, officially.",
            "You rang?",
            "Standing by.",
            "One tap, one thought: ask away.",
            "Still the same {name} since yesterday.",
            "If that was a test, I pass.",
            "Attention: got it.",
            "What can {name} do for you?",
            "I'm not going anywhere.",
            "Good. Now the question?",
            "Records show: poked.",
            "A tap a day keeps the silence away.",
            "Here to help, hold the poking.",
            "Say the word.",
            "Ready. Set. Ask.",
            "{name} reporting for duty."
        )

        const val EXTRA_ASK = "nova_ask"
        // Opens a new side chat with this title (a feed post's Discuss).
        const val EXTRA_NEW_SIDE_CHAT = "nova_new_side_chat_title"
        const val EXTRA_CHAT_ID = "nova_chat_id"
        // Open with the agent's Thinking panel up (the overlay's Thinking button).
        const val EXTRA_OPEN_THINKING = "nova_open_thinking"

        // Strata AI in its own task, so it gets its own card on the system's
        // recent-apps (overview) screen. Launched into the caller's task — the
        // launcher's home task, which has no recents card of its own — the chat
        // would never surface in recents; its own taskAffinity plus NEW_TASK
        // gives it a task of its own to show there.
        fun newTaskIntent(context: Context): Intent =
            Intent(context, AiActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

// Screen recording through MediaProjection, saved to Movies.
class ScreenRecorder {
    private var recorder: MediaRecorder? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var outputFile: File? = null

    val isRecording: Boolean get() = recorder != null

    @Suppress("DEPRECATION")
    fun start(context: Context, mediaProjection: MediaProjection): Boolean {
        return runCatching {
            stopInternal()
            projection = mediaProjection
            val metrics = context.resources.displayMetrics
            val file = File(context.cacheDir, "nova_recording_${System.currentTimeMillis()}.mp4")
            outputFile = file
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
            val hasAudio = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasAudio) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(file.absolutePath)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (hasAudio) rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setVideoSize(metrics.widthPixels, metrics.heightPixels)
            rec.setVideoFrameRate(30)
            rec.setVideoEncodingBitRate(8 * 1024 * 1024)
            rec.prepare()
            val display = mediaProjection.createVirtualDisplay(
                "nova-recording", metrics.widthPixels, metrics.heightPixels,
                metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                rec.surface, null, null
            )
            virtualDisplay = display
            rec.start()
            recorder = rec
            true
        }.getOrDefault(false)
    }

    private fun stopInternal() {
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        runCatching { virtualDisplay?.release() }
        recorder = null; virtualDisplay = null
        runCatching { projection?.stop() }
        projection = null
    }

    fun stopAndSave(context: Context): File? {
        val file = outputFile
        stopInternal()
        outputFile = null
        if (file == null || !file.exists() || file.length() == 0L) return null
        NovaMedia.saveVideoToGallery(context, file)
        file.delete()
        return file
    }
}

// Gallery and wallpaper helpers shared by the Strata screens.
object NovaMedia {

    fun saveBitmapToGallery(context: Context, bitmap: Bitmap, name: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Strata")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        context.contentResolver.openOutputStream(uri)?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        return uri
    }

    fun saveBytesToGallery(context: Context, bytes: ByteArray, name: String): Uri? {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return saveBitmapToGallery(context, bitmap, name)
    }

    // Downloads a file the assistant linked to, into Download/Strata. It never
    // throws: a bad URL, a redirect, an HTTP error (a video link that is really
    // a page, a 404) or a dropped connection all return null and the caller
    // toasts — an exception here used to crash the app, since the save runs in
    // a coroutine. A half-written entry is cleaned up on failure.
    @Suppress("MagicNumber")
    fun saveUrlToDownloads(context: Context, url: String): String? {
        val name = url.substringAfterLast('/').substringBefore('?')
            .ifBlank { "nova_file_${System.currentTimeMillis()}" }
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        var uri: android.net.Uri? = null
        val result = runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/Strata")
                }
            }
            val inserted = context.contentResolver
                .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
            uri = inserted
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Strata-Launcher")
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                context.contentResolver.openOutputStream(inserted)?.use { out ->
                    conn.inputStream.use { input -> input.copyTo(out) }
                } ?: return@runCatching null
            } finally {
                conn.disconnect()
            }
            name
        }.getOrNull()
        if (result == null) {
            uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        }
        return result
    }

    fun saveVideoToGallery(context: Context, file: File) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Strata")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
        context.contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        }
    }

    fun setWallpaper(context: Context, bitmap: Bitmap, target: Int) {
        val metrics = context.resources.displayMetrics
        val cropped = centerCrop(bitmap, metrics.widthPixels, metrics.heightPixels)
        val manager = android.app.WallpaperManager.getInstance(context)
        manager.setBitmap(cropped, null, true, target)
        if (cropped !== bitmap) cropped.recycle()
    }

    // Downsampled decode for display: a full-resolution photo (tens of
    // megapixels) drawn into a card is the "trying to draw too large a
    // bitmap" crash — sample by bounds so nothing oversized ever reaches
    // a view. Null when the data is not a decodable picture.
    fun decodeSampledBytes(bytes: ByteArray, maxSide: Int = 1280): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    fun decodeSampledFile(path: String, maxSide: Int = 1280): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, opts)
    }

    fun centerCrop(source: Bitmap, targetW: Int, targetH: Int): Bitmap {
        if (targetW <= 0 || targetH <= 0) return source
        val scale = maxOf(targetW.toFloat() / source.width, targetH.toFloat() / source.height)
        val scaledW = (source.width * scale).toInt().coerceAtLeast(1)
        val scaledH = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, scaledW, scaledH, true)
        val x = ((scaledW - targetW) / 2).coerceAtLeast(0)
        val y = ((scaledH - targetH) / 2).coerceAtLeast(0)
        val w = minOf(targetW, scaledW); val h = minOf(targetH, scaledH)
        val out = Bitmap.createBitmap(scaled, x, y, w, h)
        if (scaled !== source && scaled !== out) scaled.recycle()
        return out
    }

    fun saveToWallpaperOptions(context: Context, bytes: ByteArray, prompt: String): File? {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val dir = FeatureStore.wallpaperOptionsDir(context)
        val safeName = prompt.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)
        val file = File(dir, "ai_${System.currentTimeMillis()}_${safeName.ifBlank { "wallpaper" }}.jpg")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bitmap.recycle()
        return file
    }
}
