package com.sovereignvoice.granna.scan

import android.os.Handler
import android.os.Looper
import com.sovereignvoice.granna.match.MatchTarget
import com.sovereignvoice.granna.speech.Prompts

/**
 * Single-switch scanning — the guarantee that she can always complete a call.
 *
 * The app reads names aloud, one at a time, most-called first. She presses the
 * button when it says the one she wants. No speech, no aiming at a touch
 * target, no dead end.
 *
 * This is a long-established assistive-technology pattern, and it is here
 * because the alternatives fail her specifically: voice recognition is the
 * thing that has been letting her down, and a tremor makes a grid of tappable
 * faces unreliable. One large physical button she is already using is the one
 * input we know works.
 *
 * Timing is deliberately unhurried. Parkinson's slows the path from "that's
 * her" to a finger actually moving, and a scanner that advances faster than
 * that reaction is worse than no scanner at all.
 */
class ScanController(
    private val prompts: Prompts,
    private val callbacks: Callbacks
) {

    companion object {
        /**
         * Pause after a name finishes before moving on. Generous on purpose —
         * this is the window in which she has to react and press.
         */
        const val DWELL_MS = 2800L

        /** How many names to read before offering to start over. */
        const val PAGE_SIZE = 12
    }

    interface Callbacks {
        /** A name is being read now; [index] is 1-based within the page. */
        fun onAnnounce(target: MatchTarget, index: Int, total: Int)

        /** She pressed while [target] was current. */
        fun onSelected(target: MatchTarget)

        /** The page finished without a selection. */
        fun onPageFinished()
    }

    private val handler = Handler(Looper.getMainLooper())

    private var items: List<MatchTarget> = emptyList()
    private var position = -1
    private var running = false

    /** Guards against a press landing between two names. */
    private var currentTarget: MatchTarget? = null

    val isRunning: Boolean get() = running

    /** Begins reading [candidates], most familiar first. */
    fun start(candidates: List<MatchTarget>) {
        stop()
        items = candidates.take(PAGE_SIZE)
        if (items.isEmpty()) {
            callbacks.onPageFinished()
            return
        }
        running = true
        position = -1
        advance()
    }

    /**
     * Called when the button is pressed.
     *
     * Returns true when a name was selected. A press with nothing current — in
     * the gap between two names — is ignored rather than guessed at, because
     * calling the wrong person is the failure that discourages her most.
     */
    fun select(): Boolean {
        val target = currentTarget ?: return false
        stop()
        callbacks.onSelected(target)
        return true
    }

    fun stop() {
        running = false
        currentTarget = null
        handler.removeCallbacksAndMessages(null)
    }

    private fun advance() {
        if (!running) return

        position++
        if (position >= items.size) {
            running = false
            currentTarget = null
            callbacks.onPageFinished()
            return
        }

        val target = items[position]
        currentTarget = target
        callbacks.onAnnounce(target, position + 1, items.size)

        prompts.say(listOf(Prompts.Part.Spoken(spokenName(target)))) {
            if (!running) return@say
            // She keeps the whole dwell window to react after the name ends.
            handler.postDelayed({ advance() }, DWELL_MS)
        }
    }

    /**
     * What to read for a contact. Prefers the first name — it is shorter, and
     * she recognises it faster than a formal "Marjorie Hall".
     */
    private fun spokenName(target: MatchTarget): String =
        target.givenName.takeIf { it.isNotBlank() } ?: target.displayName
}
