package com.sovereignvoice.granna.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.sovereignvoice.granna.match.Hypothesis

/**
 * Speech capture tuned for a speaker with Parkinson's.
 *
 * The original version asked the recogniser for one answer and treated anything
 * else as failure. Three things about that were wrong for Granna:
 *
 *  1. **It threw away most of what it heard.** Only the final N-best list was
 *     consulted, and only until the first entry that matched something. The
 *     correct name very often appears in a partial result, before the engine
 *     rewrites an unfamiliar name into a common English word — "marjor"
 *     becoming "major". We now keep every hypothesis from the whole turn.
 *
 *  2. **A timeout ended the attempt.** Parkinson's delays speech initiation,
 *     so the endpointer frequently fires before she has started or finished.
 *     We restart automatically, silently, and carry forward everything heard
 *     so far — a cut-off "marj" is still enough to find Marjorie.
 *
 *  3. **It reported errors to her.** "Error 7" is not information she can use,
 *     and being told she failed is the thing that made her stop trying. Nothing
 *     here surfaces an error code; the caller gets a gentle status instead.
 */
class VoiceInput(private val context: Context) {

    companion object {
        private const val TAG = "VoiceInput"

        /**
         * How long to wait after a prompt finishes before opening the mic.
         * Without this the recogniser hears the tail of our own audio.
         */
        const val PROMPT_TAIL_MS = 350L

        /** Silence tolerances. Well above stock, to allow slow speech onset. */
        private const val COMPLETE_SILENCE_MS = 4500L
        private const val POSSIBLY_COMPLETE_SILENCE_MS = 3500L
        private const val MINIMUM_INPUT_MS = 1500L

        /** Automatic, invisible retries within a single listening turn. */
        private const val MAX_SILENT_RETRIES = 2
    }

    /** What the caller is told when a turn ends. */
    sealed interface Result {
        /** At least one hypothesis was captured. */
        data class Heard(val hypotheses: List<Hypothesis>) : Result

        /** The microphone worked but she did not speak. */
        object Silence : Result

        /** Speech was detected but nothing could be transcribed. */
        data class Unclear(val hypotheses: List<Hypothesis>) : Result

        /** Recognition is unavailable — no engine, no permission, no network. */
        data class Unavailable(val reason: String) : Result
    }

    interface Listener {
        fun onListeningStarted()
        /** Fires while she is speaking, so the UI can show it is hearing her. */
        fun onLevel(rms: Float)
        fun onSpeechDetected()
        fun onPartial(text: String)
        fun onResult(result: Result)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var listener: Listener? = null

    /** Every hypothesis captured during the current turn, across retries. */
    private val collected = mutableListOf<Hypothesis>()

    private var retriesUsed = 0
    private var heardAnySpeech = false
    private var turnActive = false
    private var preferOffline = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    /**
     * Begins a listening turn. Cancels any turn already in progress.
     * [listener] is called on the main thread.
     */
    fun listen(listener: Listener) {
        this.listener = listener
        collected.clear()
        retriesUsed = 0
        heardAnySpeech = false
        turnActive = true

        if (!isAvailable()) {
            finish(Result.Unavailable("No speech recogniser installed"))
            return
        }
        startSession()
    }

    /** Ends the turn without delivering a result. */
    fun cancel() {
        turnActive = false
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
    }

    fun release() {
        cancel()
        listener = null
    }

    // ── Session handling ─────────────────────────────────────────────────────

    private fun startSession() {
        if (!turnActive) return

        // A recogniser that has already delivered a result can refuse to be
        // reused, reporting ERROR_RECOGNIZER_BUSY forever. Build a fresh one.
        destroyRecognizer()

        val r = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (e: Exception) {
            Log.e(TAG, "Could not create recogniser", e)
            finish(Result.Unavailable("Speech recogniser unavailable"))
            return
        }

        recognizer = r
        r.setRecognitionListener(recognitionListener)

        try {
            r.startListening(buildIntent())
            listener?.onListeningStarted()
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed", e)
            finish(Result.Unavailable("Microphone unavailable"))
        }
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)

            // Ask for as many alternatives as the engine will give us. Every one
            // is scored against her contacts, so a poor first guess costs nothing.
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 10)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)

            // Generous silence windows. Some engines ignore these, which is why
            // the retry logic below exists as well rather than instead.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, COMPLETE_SILENCE_MS)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                POSSIBLY_COMPLETE_SILENCE_MS
            )
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, MINIMUM_INPUT_MS)

            // Falls back to the on-device model when the network is unavailable
            // or has already failed us once this turn.
            if (preferOffline && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

    private fun destroyRecognizer() {
        recognizer?.let {
            try {
                it.cancel()
                it.destroy()
            } catch (e: Exception) {
                Log.w(TAG, "Error destroying recogniser", e)
            }
        }
        recognizer = null
    }

    // ── Recogniser callbacks ─────────────────────────────────────────────────

    private val recognitionListener = object : RecognitionListener {

        override fun onReadyForSpeech(params: Bundle?) {}

        override fun onBeginningOfSpeech() {
            heardAnySpeech = true
            listener?.onSpeechDetected()
        }

        override fun onRmsChanged(rmsdB: Float) {
            listener?.onLevel(rmsdB)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle?) {
            val texts = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
            if (texts.isEmpty()) return

            // Partials are kept even though they are provisional. For an unclear
            // speaker they are often closer to the truth than the final answer.
            for (t in texts) {
                if (t.isNotBlank()) collected.add(Hypothesis(t, fromPartial = true))
            }
            texts.firstOrNull()?.takeIf { it.isNotBlank() }?.let { listener?.onPartial(it) }
        }

        override fun onResults(results: Bundle?) {
            if (!turnActive) return
            harvest(results)

            if (collected.isEmpty()) {
                retryOrGiveUp(sawSpeech = heardAnySpeech)
            } else {
                finish(Result.Heard(dedupe()))
            }
        }

        override fun onError(error: Int) {
            if (!turnActive) return
            Log.d(TAG, "Recogniser error $error (retries used: $retriesUsed)")

            when (error) {
                // Nothing usable this time, but she may simply have been slow to
                // start. Try again without telling her anything went wrong.
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> retryOrGiveUp(sawSpeech = heardAnySpeech)

                // The engine is wedged. A fresh instance usually clears it.
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_CLIENT -> retryOrGiveUp(sawSpeech = heardAnySpeech)

                // Online recognition failed; the on-device model may still work.
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER -> {
                    if (!preferOffline) {
                        preferOffline = true
                        Log.w(TAG, "FALLBACK: online speech recognition failed (recogniser error $error); retrying with on-device recognition preferred (API 33+ only; older Android just retries online)")
                        retryOrGiveUp(sawSpeech = heardAnySpeech, force = true)
                    } else {
                        deliverWhatWeHave(Result.Unavailable("No connection"))
                    }
                }

                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    finish(Result.Unavailable("Microphone permission needed"))

                else -> retryOrGiveUp(sawSpeech = heardAnySpeech)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun harvest(results: Bundle?) {
        val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)

        for ((i, text) in texts.withIndex()) {
            if (text.isBlank()) continue
            val confidence = scores?.getOrNull(i) ?: -1f
            collected.add(Hypothesis(text, confidence = confidence))
        }
    }

    /**
     * Retries silently, or ends the turn with whatever was gathered.
     *
     * Anything captured across earlier attempts is still delivered — a partial
     * from a timed-out attempt is worth far more than a clean failure.
     */
    private fun retryOrGiveUp(sawSpeech: Boolean, force: Boolean = false) {
        if (turnActive && (force || retriesUsed < MAX_SILENT_RETRIES)) {
            if (!force) retriesUsed++
            // Let the engine settle before asking again, or it reports BUSY.
            handler.postDelayed({ startSession() }, 300)
            return
        }

        deliverWhatWeHave(if (sawSpeech) Result.Unclear(dedupe()) else Result.Silence)
    }

    private fun deliverWhatWeHave(fallback: Result) {
        val hypotheses = dedupe()
        if (hypotheses.isNotEmpty() && fallback is Result.Unavailable) {
            Log.w(TAG, "Recognition ended with '${fallback.reason}'; delivering ${hypotheses.size} hypotheses gathered before the failure")
        }
        finish(if (hypotheses.isNotEmpty()) Result.Heard(hypotheses) else fallback)
    }

    /** Keeps the best version of each distinct text. */
    private fun dedupe(): List<Hypothesis> =
        collected
            .filter { it.text.isNotBlank() }
            .groupBy { it.text.trim().lowercase() }
            .map { (_, group) ->
                // Prefer a final hypothesis over a partial with the same text,
                // and the highest confidence among those.
                group.maxWithOrNull(
                    compareBy<Hypothesis> { if (it.fromPartial) 0 else 1 }.thenBy { it.confidence }
                )!!
            }

    private fun finish(result: Result) {
        turnActive = false
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        listener?.onResult(result)
    }
}
