package com.sovereignvoice.granna.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Everything the app says out loud.
 *
 * Speaks a sequence of parts in order — a recorded clip where one exists,
 * synthesised speech for the parts that change, such as a contact's name — and
 * calls back exactly once when the whole sequence has finished.
 *
 * Two details matter more than they look:
 *
 *  - **Audio focus.** Without it the prompt competes with whatever else the
 *    phone is doing, and the recogniser ends up transcribing our own voice.
 *  - **One completion callback.** The original chained MediaPlayer completion
 *    handlers directly into starting the microphone. If a clip failed to load,
 *    the chain stopped silently and the app sat there listening to nothing, or
 *    never listened at all.
 */
class Prompts(
    context: Context,
    private val onReady: () -> Unit = {}
) {

    companion object {
        private const val TAG = "Prompts"
        private const val SPEECH_RATE = 0.88f
    }

    sealed interface Part {
        /** A recorded clip, with text to synthesise if the clip cannot play. */
        data class Recorded(val resId: Int, val fallbackText: String) : Part

        /** Synthesised speech — used for names and other varying text. */
        data class Spoken(val text: String) : Part
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var mediaPlayer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus = false

    /** Sequence currently being spoken. */
    private var queue: List<Part> = emptyList()
    private var queueIndex = 0
    private var onSequenceDone: (() -> Unit)? = null
    private var speaking = false

    /** Set while a sequence is pending TTS initialisation. */
    private var pendingSequence: (() -> Unit)? = null

    private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        tts = TextToSpeech(appContext) { status ->
            handler.post {
                if (status == TextToSpeech.SUCCESS) {
                    configureTts()
                    ttsReady = true
                } else {
                    Log.e(TAG, "TextToSpeech failed to initialise (status=$status)")
                    // Recorded clips still work without it, so carry on.
                    ttsReady = false
                }
                runPendingSequence()
                onReady()
            }
        }
    }

    /**
     * Runs a sequence that was waiting on TTS start-up.
     *
     * The reference is cleared *before* invoking, because the sequence calls
     * back into [say], which may legitimately queue a new pending one — and
     * clearing afterwards would discard it.
     */
    private fun runPendingSequence() {
        val pending = pendingSequence ?: return
        pendingSequence = null
        pending()
    }

    private fun configureTts() {
        val engine = tts ?: return
        val result = engine.setLanguage(Locale.US)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.w(TAG, "US English voice data unavailable")
        }
        // A little slower than default. Names are the part that must be clear.
        engine.setSpeechRate(SPEECH_RATE)
        engine.setPitch(1.0f)
        engine.setAudioAttributes(audioAttributes)
    }

    // ── Speaking ─────────────────────────────────────────────────────────────

    /**
     * Speaks [parts] in order, then invokes [onDone] on the main thread.
     *
     * [onDone] runs exactly once — including when a clip is missing, the
     * synthesiser fails, or the sequence is empty. The caller can rely on being
     * called back, which is what lets the dialer be written as a state machine
     * rather than a chain of nested callbacks.
     */
    fun say(vararg parts: Part, onDone: () -> Unit) {
        say(parts.toList(), onDone)
    }

    fun say(parts: List<Part>, onDone: () -> Unit) {
        stop()

        if (parts.isEmpty()) {
            handler.post(onDone)
            return
        }

        // TTS may still be starting up. Recorded-only sequences can go now;
        // anything needing synthesis waits for initialisation.
        val needsTts = parts.any { it is Part.Spoken }
        if (needsTts && !ttsReady && tts != null && pendingSequence == null) {
            pendingSequence = { say(parts, onDone) }
            // Don't wait forever if the engine never comes up.
            handler.postDelayed({ runPendingSequence() }, 2500)
            return
        }

        queue = parts
        queueIndex = 0
        onSequenceDone = onDone
        speaking = true
        requestFocus()
        advance()
    }

    private fun advance() {
        if (!speaking) return

        if (queueIndex >= queue.size) {
            val done = onSequenceDone
            onSequenceDone = null
            speaking = false
            releaseFocus()
            // A short gap before the caller opens the microphone, so the tail
            // of our own audio is not transcribed as her answer.
            handler.postDelayed({ done?.invoke() }, VoiceInput.PROMPT_TAIL_MS)
            return
        }

        val part = queue[queueIndex]
        queueIndex++

        when (part) {
            is Part.Recorded -> playRecorded(part)
            is Part.Spoken -> speak(part.text)
        }
    }

    private fun playRecorded(part: Part.Recorded) {
        try {
            releasePlayer()
            val mp = MediaPlayer.create(appContext, part.resId)
            if (mp == null) {
                Log.w(TAG, "Clip ${part.resId} unavailable; synthesising instead")
                speak(part.fallbackText)
                return
            }
            mediaPlayer = mp
            mp.setOnCompletionListener {
                releasePlayer()
                handler.post { advance() }
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "Clip playback error ($what/$extra); synthesising instead")
                releasePlayer()
                handler.post { speak(part.fallbackText) }
                true
            }
            mp.start()
        } catch (e: Exception) {
            Log.e(TAG, "Could not play clip ${part.resId}", e)
            speak(part.fallbackText)
        }
    }

    private fun speak(text: String) {
        val engine = tts
        if (engine == null || !ttsReady || text.isBlank()) {
            // Nothing to play — keep the sequence moving rather than stalling.
            handler.post { advance() }
            return
        }

        val utteranceId = "granna-${System.nanoTime()}"
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}

            override fun onDone(id: String?) {
                if (id == utteranceId) handler.post { advance() }
            }

            @Deprecated("Required by the platform interface")
            override fun onError(id: String?) {
                if (id == utteranceId) handler.post { advance() }
            }

            override fun onError(id: String?, errorCode: Int) {
                if (id == utteranceId) handler.post { advance() }
            }
        })

        val params = Bundle()
        // Full volume. The original set this to 0.5, which is hard to hear.
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)

        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "speak() refused for \"$text\"")
            handler.post { advance() }
        }
    }

    fun stop() {
        speaking = false
        onSequenceDone = null
        queue = emptyList()
        queueIndex = 0
        // Drop any sequence still waiting on TTS start-up. Without this, a
        // newer sequence sees a stale pending one and skips its spoken parts.
        pendingSequence = null
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
        try {
            tts?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping speech", e)
        }
        releaseFocus()
    }

    fun release() {
        stop()
        pendingSequence = null
        try {
            tts?.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "Error shutting down speech", e)
        }
        tts = null
    }

    private fun releasePlayer() {
        mediaPlayer?.let {
            try {
                if (it.isPlaying) it.stop()
                it.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing player", e)
            }
        }
        mediaPlayer = null
    }

    // ── Audio focus ──────────────────────────────────────────────────────────

    private fun requestFocus() {
        if (hasFocus) return
        hasFocus = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(audioAttributes)
                    .setWillPauseWhenDucked(true)
                    .build()
                focusRequest = request
                audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not take audio focus", e)
            false
        }
    }

    private fun releaseFocus() {
        if (!hasFocus) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not release audio focus", e)
        }
        focusRequest = null
        hasFocus = false
    }
}
