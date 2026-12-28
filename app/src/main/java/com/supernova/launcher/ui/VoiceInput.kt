package com.supernova.launcher.ui

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.supernova.launcher.features.FeatureStore
import java.io.File

// How voice input works, shared by the AI chat and the search bars (one
// setting, ai_input "voice_input_mode"): "auto" (default) tries the
// recognizer intent, then the on-device recognizer (Android 12+), then
// recording — and whichever way first works becomes the stored default.
// Explicit modes: "recognizer", "ondevice", "record".
@Suppress("TooManyFunctions")
object VoiceInput {

    enum class Plan { RECOGNIZER, ON_DEVICE, RECORD }

    const val MODE_AUTO = "auto"
    const val MODE_RECOGNIZER = "recognizer"
    const val MODE_ON_DEVICE = "ondevice"
    const val MODE_RECORD = "record"

    fun mode(context: Context): String =
        FeatureStore.rawString(context, KEY_MODE, MODE_AUTO).ifBlank { MODE_AUTO }

    fun setMode(context: Context, mode: String) =
        FeatureStore.setRawString(context, KEY_MODE, mode)

    fun modeLabel(context: Context): String = when (mode(context)) {
        MODE_RECOGNIZER -> "System voice typing"
        MODE_ON_DEVICE -> "On-device speech"
        MODE_RECORD -> "Record audio"
        else -> "Automatic"
    }

    // A recognizer activity exists to answer ACTION_RECOGNIZE_SPEECH.
    fun recognizerAvailable(context: Context): Boolean =
        runCatching {
            context.packageManager.queryIntentActivities(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0
            ).isNotEmpty()
        }.getOrDefault(false)

    fun onDeviceAvailable(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

    // The way to listen now. In auto mode the first working way wins and is
    // stored as the new default, so a phone without a recognizer app stops
    // falling through the chain on every tap.
    fun plan(context: Context): Plan {
        val chosen = mode(context)
        val wanted = when (chosen) {
            MODE_RECOGNIZER -> Plan.RECOGNIZER
            MODE_ON_DEVICE -> if (onDeviceAvailable(context)) Plan.ON_DEVICE else Plan.RECORD
            MODE_RECORD -> Plan.RECORD
            else -> autoPlan(context)
        }
        return wanted
    }

    private fun autoPlan(context: Context): Plan {
        val picked = when {
            recognizerAvailable(context) -> Plan.RECOGNIZER
            onDeviceAvailable(context) -> Plan.ON_DEVICE
            else -> Plan.RECORD
        }
        if (picked != Plan.RECOGNIZER) {
            setMode(context, modeName(picked))
        }
        return picked
    }

    private fun modeName(plan: Plan): String = when (plan) {
        Plan.RECOGNIZER -> MODE_RECOGNIZER
        Plan.ON_DEVICE -> MODE_ON_DEVICE
        Plan.RECORD -> MODE_RECORD
    }

    fun recognizerIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
        )
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak now")

    // A running on-device session: stop() finishes it and the final text
    // arrives via the callbacks.
    class Session internal constructor(
        private val recognizer: SpeechRecognizer,
        private val onStopped: () -> Unit
    ) {
        fun stop() {
            runCatching { recognizer.stopListening() }
            onStopped()
        }
    }

    // On-device speech (Android 12+): heard text arrives via [onText],
    // partials stream via [onPartial], loudness via [onLevel]; [onError]
    // fires when the engine can't help (caller falls back).
    @Suppress("LongParameterList", "ReturnCount")
    fun listenOnDevice(
        context: Context,
        onText: (String) -> Unit,
        onPartial: (String) -> Unit = {},
        onLevel: (Float) -> Unit = {},
        onError: () -> Unit
    ): Session? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onError()
            return null
        }
        val recognizer = runCatching {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }.getOrNull()
        if (recognizer == null) {
            onError()
            return null
        }
        recognizer.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onResults(results: android.os.Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                recognizer.destroy()
                if (text.isNotBlank()) onText(text) else onError()
            }

            override fun onError(error: Int) {
                recognizer.destroy()
                onError()
            }

            override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                // SpeechRecognizer RMS is roughly -2..10 dB; map to 0..1.
                onLevel(((rmsdB + RMS_FLOOR_DB) / RMS_RANGE_DB).coerceIn(0f, 1f))
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: android.os.Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotBlank()) onPartial(text)
            }
            override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit
        })
        val session = Session(recognizer) { }
        val started = runCatching { recognizer.startListening(recognizerIntent()) }.isSuccess
        if (!started) {
            recognizer.destroy()
            onError()
            return null
        }
        return session
    }

    // -- Recording fallback ---------------------------------------------------
    // When no recognizer exists at all, the mic still captures audio: the
    // chat attaches it as a voice message. Search can't transcribe audio,
    // so search falls back to the phone's voice web search instead.

    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null

    val isRecording: Boolean get() = recorder != null

    fun startRecord(context: Context): Boolean {
        if (recorder != null) return true
        val file = File(context.cacheDir, "voice_${System.currentTimeMillis()}.m4a")
        val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION") MediaRecorder()
        }
        return runCatching {
            created.setAudioSource(MediaRecorder.AudioSource.MIC)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setOutputFile(file.absolutePath)
            created.setMaxDuration(RECORD_MAX_MS)
            created.prepare()
            created.start()
            recorder = created
            recordingFile = file
            true
        }.getOrDefault(false)
    }

    // Stops recording and returns the audio file (null when nothing usable
    // was captured).
    fun stopRecord(): File? {
        val active = recorder ?: return null
        recorder = null
        runCatching { active.stop() }
        runCatching { active.release() }
        val file = recordingFile
        recordingFile = null
        return file?.takeIf { it.length() > 0 }
    }

    // Toggles recording: starts when idle, stops and hands back the file
    // when tapped again. False = couldn't start (caller explains).
    fun toggleRecord(context: Context, onStopped: (File) -> Unit): Boolean {
        if (recorder != null) {
            stopRecord()?.let(onStopped)
            return true
        }
        return startRecord(context)
    }

    // Current input level 0..1 (resets the recorder's peak on each read).
    fun currentLevel(): Float = runCatching {
        (recorder?.maxAmplitude ?: 0).toFloat() / MAX_AMPLITUDE
    }.getOrDefault(0f)

    private const val MAX_AMPLITUDE = 32767f

    fun stopRecording() {
        val active = recorder ?: return
        recorder = null
        runCatching { active.stop() }
        runCatching { active.release() }
        recordingFile = null
    }

    private const val KEY_MODE = "voice_input_mode"
    private const val RECORD_MAX_MS = 120_000
    private const val RMS_FLOOR_DB = 2f
    private const val RMS_RANGE_DB = 12f
}
