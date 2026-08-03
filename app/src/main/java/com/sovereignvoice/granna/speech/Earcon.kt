package com.sovereignvoice.granna.speech

import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log

/**
 * The short tone that means "go ahead, I'm listening".
 *
 * This exists because the spoken question was the problem. Asking "Who would
 * you like to call?" out loud takes nearly two seconds, and the microphone did
 * not open until it had finished — so every time she answered promptly, which
 * is the natural thing to do, the phone heard none of it. From her side the
 * button simply did not work, over and over.
 *
 * A tone takes a tenth of a second. She can speak straight away, and the spoken
 * question still follows a couple of seconds later if she would rather wait for
 * it, so nothing is taken away from her by learning the tone or by not.
 *
 * A ToneGenerator is used rather than a recorded clip on purpose: it makes no
 * sound file, needs no decoding, and plays immediately. MediaPlayer.create()
 * costs tens of milliseconds we would be spending at exactly the wrong moment.
 */
class Earcon {

    companion object {
        private const val TAG = "Earcon"

        /**
         * Loud. She is hard of hearing and this is the cue the whole flow now
         * hangs on — if she misses it she waits, which still works, but she
         * should not have to.
         */
        private const val VOLUME = 90

        /** Kept short so it is out of the way before the microphone opens. */
        const val TONE_MS = 120

        /**
         * How long to leave between the tone and opening the microphone.
         *
         * Without this the recogniser hears our own beep, decides she has begun
         * speaking, and the whole listen-first arrangement collapses: the
         * fallback question would never fire and she would be left in silence.
         */
        const val TAIL_MS = 220L
    }

    private val generator: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, VOLUME)
    } catch (e: Exception) {
        // Some phones refuse when another app holds the audio hardware. Losing
        // the tone is survivable; the spoken question still arrives.
        Log.w(TAG, "No tone generator available", e)
        null
    }

    /** Plays the "speak now" tone. Returns immediately. */
    fun ready() {
        runCatching { generator?.startTone(ToneGenerator.TONE_PROP_BEEP, TONE_MS) }
    }

    fun release() {
        runCatching { generator?.release() }
    }
}
