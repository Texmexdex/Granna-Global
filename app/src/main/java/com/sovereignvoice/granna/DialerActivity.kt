package com.sovereignvoice.granna

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sovereignvoice.granna.contacts.ContactRepository
import com.sovereignvoice.granna.databinding.ActivityDialerBinding
import com.sovereignvoice.granna.learn.AliasStore
import com.sovereignvoice.granna.match.Candidate
import com.sovereignvoice.granna.match.Hypothesis
import com.sovereignvoice.granna.match.MatchEvidence
import com.sovereignvoice.granna.match.MatchOutcome
import com.sovereignvoice.granna.match.MatchTarget
import com.sovereignvoice.granna.match.NameMatcher
import com.sovereignvoice.granna.match.TextNormalizer
import com.sovereignvoice.granna.scan.ScanController
import com.sovereignvoice.granna.speech.Prompts
import com.sovereignvoice.granna.speech.VoiceInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The voice dialer, rewritten as an explicit state machine.
 *
 * The previous version was a chain of callbacks with a single `isActive` flag,
 * and it had two structural problems beyond the recognition failures:
 *
 *  - `isActive` was cleared in `onPause` and never restored, because there was
 *    no `onResume`. One notification part-way through and every callback
 *    silently returned; the screen sat there doing nothing.
 *  - Failure paths ended by showing an error and waiting for a tap. For someone
 *    whose tremor makes tapping unreliable, that is a dead end.
 *
 * Here, every stage is re-enterable, so pausing and resuming picks up where it
 * left off, and no stage can terminate without a way forward: repeated trouble
 * hands over to single-switch scanning rather than giving up.
 */
class DialerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DialerActivity"

        /**
         * True while the dialer is on screen.
         *
         * The service checks this so that a press meant to *select* a name
         * during scanning does not also try to open the dialer. Those two paths
         * race — the broadcast is asynchronous, so the relaunch could arrive
         * first and restart the flow out from under her selection.
         */
        @Volatile
        var isShowing: Boolean = false
            private set


        /** Failed attempts at hearing a name before we switch to scanning. */
        const val MAX_NAME_ATTEMPTS = 2

        /** Unclear yes/no answers before we stop asking and offer the list. */
        const val MAX_CONFIRM_ATTEMPTS = 2

        /** Pause after the call is placed, so she sees who is being rung. */
        const val DIAL_DISMISS_MS = 2500L
    }

    private enum class Stage { LOADING, ASK_NAME, CONFIRM, DISAMBIGUATE, SCAN, DIALING, FINISHED }

    private lateinit var binding: ActivityDialerBinding
    private lateinit var prompts: Prompts
    private lateinit var voice: VoiceInput
    private lateinit var repository: ContactRepository
    private lateinit var aliasStore: AliasStore
    private lateinit var scanner: ScanController

    private val matcher = NameMatcher()
    private val handler = Handler(Looper.getMainLooper())

    private var stage = Stage.LOADING
    private var contacts: List<MatchTarget> = emptyList()

    private var pendingContact: MatchTarget? = null
    private var choices: List<Candidate> = emptyList()

    private var nameAttempts = 0
    private var confirmAttempts = 0

    /**
     * Everything the recogniser produced for the name she is currently trying
     * to say. Kept so that however she eventually gets there — a second
     * attempt, choosing from a list, or scanning — we can file what she
     * originally said against the contact she actually wanted.
     */
    private var lastHypotheses: List<Hypothesis> = emptyList()

    /** True between onResume and onPause; nothing speaks or listens outside it. */
    private var foreground = false

    // ── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()

        binding = ActivityDialerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = ContactRepository(this)
        aliasStore = AliasStore(this)
        voice = VoiceInput(this)
        prompts = Prompts(this)
        scanner = ScanController(prompts, scanCallbacks)

        binding.btnCancel.setOnClickListener { finishCleanly() }

        loadContacts()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // A second press of the button while the dialer is already open should
        // start over rather than be swallowed, which is what happened before.
        setIntent(intent)
        if (stage != Stage.DIALING) restart()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        isShowing = true
        registerButtonReceiver()
        // Re-enter whatever stage we were in. This is the fix for the flow
        // dying permanently after any interruption.
        resumeStage()
    }

    override fun onPause() {
        super.onPause()
        foreground = false
        isShowing = false
        unregisterButtonReceiver()
        voice.cancel()
        prompts.stop()
        scanner.stop()
        handler.removeCallbacksAndMessages(null)
    }

    override fun onDestroy() {
        super.onDestroy()
        foreground = false
        isShowing = false
        handler.removeCallbacksAndMessages(null)
        scanner.stop()
        voice.release()
        prompts.release()
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ── Physical switch input ────────────────────────────────────────────────

    /**
     * The same button that opened the dialer doubles as the selector during
     * scanning, so she never has to find a second control.
     */
    private val buttonReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ButtonService.ACTION_BUTTON_PRESS) onSwitchPressed()
        }
    }
    private var receiverRegistered = false

    private fun registerButtonReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(ButtonService.ACTION_BUTTON_PRESS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(buttonReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(buttonReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterButtonReceiver() {
        if (!receiverRegistered) return
        runCatching { unregisterReceiver(buttonReceiver) }
        receiverRegistered = false
    }

    /**
     * The volume keys act as a backup switch. They are large, physical, and
     * always present — useful if the button is out of range or its battery is
     * flat, and much easier to hit than anything on the screen.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (stage == Stage.SCAN) {
                onSwitchPressed()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun onSwitchPressed() {
        when (stage) {
            Stage.SCAN -> scanner.select()
            // Outside scanning a press means "start over", which is the most
            // useful thing it can mean when something has gone wrong.
            Stage.ASK_NAME, Stage.CONFIRM, Stage.DISAMBIGUATE -> restart()
            else -> {}
        }
    }

    // ── Contact loading ──────────────────────────────────────────────────────

    private fun loadContacts() {
        stage = Stage.LOADING
        binding.tvInstruction.text = getString(R.string.dialer_getting_ready)
        binding.tvStatus.text = ""

        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { repository.refresh() }
            contacts = loaded
            Log.i(TAG, "Loaded ${loaded.size} contacts")

            if (loaded.isEmpty()) {
                // Nothing to call. Say so plainly rather than looping forever.
                stage = Stage.FINISHED
                binding.tvInstruction.text = getString(R.string.dialer_no_contacts)
                binding.btnCancel.visibility = View.VISIBLE
                say(Prompts.Part.Spoken(getString(R.string.speech_no_contacts))) {}
                return@launch
            }
            askForName(firstTime = true)
        }
    }

    // ── Stage: ask who to call ───────────────────────────────────────────────

    private fun askForName(firstTime: Boolean) {
        stage = Stage.ASK_NAME
        pendingContact = null
        choices = emptyList()
        confirmAttempts = 0

        resetUi()
        binding.tvInstruction.text = getString(R.string.dialer_who_to_call)

        val part = if (firstTime) {
            Prompts.Part.Recorded(R.raw.who_to_call, getString(R.string.speech_who_to_call))
        } else {
            Prompts.Part.Spoken(getString(R.string.speech_who_else))
        }

        say(part) { startListeningForName() }
    }

    private fun startListeningForName() {
        if (!foreground) return
        if (!hasMicPermission()) {
            softFailure(getString(R.string.dialer_need_microphone))
            return
        }

        binding.tvStatus.text = getString(R.string.dialer_listening)
        binding.levelMeter.visibility = View.VISIBLE

        voice.listen(object : BaseVoiceListener() {
            override fun onResult(result: VoiceInput.Result) {
                binding.levelMeter.visibility = View.INVISIBLE
                if (!foreground) return
                handleNameResult(result)
            }
        })
    }

    private fun handleNameResult(result: VoiceInput.Result) {
        when (result) {
            is VoiceInput.Result.Heard -> {
                lastHypotheses = result.hypotheses
                showHeard(result.hypotheses)
                evaluate(matcher.rank(result.hypotheses, contacts))
            }

            is VoiceInput.Result.Unclear -> {
                lastHypotheses = result.hypotheses
                nameAttempts++
                nextAfterFailedName()
            }

            VoiceInput.Result.Silence -> {
                nameAttempts++
                nextAfterFailedName()
            }

            is VoiceInput.Result.Unavailable -> {
                // Speech is not going to work at all right now. Go straight to
                // the list rather than asking her to keep trying.
                Log.w(TAG, "Speech unavailable: ${result.reason}")
                beginScanning(getString(R.string.speech_lets_try_list))
            }
        }
    }

    private fun evaluate(outcome: MatchOutcome) {
        val best = outcome.best
        if (best == null) {
            nameAttempts++
            nextAfterFailedName()
            return
        }

        nameAttempts = 0
        when {
            matcher.isAmbiguous(outcome) -> offerChoices(outcome.candidates.take(3))
            else -> confirm(best.target)
        }
    }

    /**
     * Two failed attempts is enough. Rather than asking a third time — which is
     * where she used to give up — hand over to scanning, which cannot fail.
     */
    private fun nextAfterFailedName() {
        if (nameAttempts >= MAX_NAME_ATTEMPTS) {
            beginScanning(getString(R.string.speech_lets_try_list))
        } else {
            binding.tvStatus.text = getString(R.string.dialer_once_more)
            say(Prompts.Part.Spoken(getString(R.string.speech_say_again))) {
                startListeningForName()
            }
        }
    }

    // ── Stage: disambiguate ──────────────────────────────────────────────────

    /**
     * Several people fit what she said. Read them back numbered — a digit is
     * shorter and more distinct than a name, so it survives poor articulation
     * far better than asking her to repeat herself.
     */
    private fun offerChoices(candidates: List<Candidate>) {
        stage = Stage.DISAMBIGUATE
        choices = candidates

        resetUi()
        binding.tvInstruction.text = getString(R.string.dialer_which_one)
        renderChoiceButtons(candidates.map { it.target })

        val parts = mutableListOf<Prompts.Part>(
            Prompts.Part.Spoken(getString(R.string.speech_which_one))
        )
        candidates.forEachIndexed { index, candidate ->
            parts += Prompts.Part.Spoken(
                getString(R.string.speech_choice_item, index + 1, candidate.target.displayName)
            )
        }

        say(parts) { listenForChoice() }
    }

    private fun listenForChoice() {
        if (!foreground) return
        binding.tvStatus.text = getString(R.string.dialer_listening)
        binding.levelMeter.visibility = View.VISIBLE

        voice.listen(object : BaseVoiceListener() {
            override fun onResult(result: VoiceInput.Result) {
                binding.levelMeter.visibility = View.INVISIBLE
                if (!foreground) return

                val hypotheses = (result as? VoiceInput.Result.Heard)?.hypotheses
                    ?: (result as? VoiceInput.Result.Unclear)?.hypotheses
                    ?: emptyList()

                if (hypotheses.isEmpty()) {
                    beginScanning(getString(R.string.speech_lets_try_list))
                    return
                }

                // Either a number, or the name said more completely this time.
                val picked = hypotheses.firstNotNullOfOrNull { h ->
                    TextNormalizer.parseChoiceNumber(h.text)
                        ?.let { choices.getOrNull(it - 1)?.target }
                }
                if (picked != null) {
                    confirm(picked)
                    return
                }

                val refined = matcher.rank(hypotheses, choices.map { it.target })
                val best = refined.best
                if (best != null && matcher.isConfident(refined)) {
                    confirm(best.target)
                } else {
                    beginScanning(getString(R.string.speech_lets_try_list))
                }
            }
        })
    }

    // ── Stage: confirm ───────────────────────────────────────────────────────

    private fun confirm(target: MatchTarget) {
        stage = Stage.CONFIRM
        pendingContact = target

        resetUi()
        binding.tvInstruction.text = getString(R.string.dialer_call_name, target.displayName)
        binding.btnConfirm.visibility = View.VISIBLE
        binding.btnRetry.visibility = View.VISIBLE
        binding.btnConfirm.setOnClickListener { dial(target) }
        binding.btnRetry.setOnClickListener { restart() }

        say(
            listOf(
                Prompts.Part.Recorded(R.raw.call_prefix, getString(R.string.speech_you_want_to_call)),
                Prompts.Part.Spoken(target.displayName),
                Prompts.Part.Recorded(R.raw.is_that_correct, getString(R.string.speech_is_that_correct))
            )
        ) { listenForConfirmation() }
    }

    private fun listenForConfirmation() {
        if (!foreground) return
        binding.tvStatus.text = getString(R.string.dialer_say_yes_or_no)
        binding.levelMeter.visibility = View.VISIBLE

        voice.listen(object : BaseVoiceListener() {
            override fun onResult(result: VoiceInput.Result) {
                binding.levelMeter.visibility = View.INVISIBLE
                if (!foreground) return
                handleConfirmation(result)
            }
        })
    }

    private fun handleConfirmation(result: VoiceInput.Result) {
        val target = pendingContact ?: run { restart(); return }

        val hypotheses = (result as? VoiceInput.Result.Heard)?.hypotheses
            ?: (result as? VoiceInput.Result.Unclear)?.hypotheses
            ?: emptyList()

        // Any clear yes or no across the hypotheses decides it. A "no" anywhere
        // wins — see TextNormalizer.classifyConfirmation.
        val verdicts = hypotheses.mapNotNull { TextNormalizer.classifyConfirmation(it.text) }

        when {
            verdicts.any { !it } -> {
                // She said no. Start over rather than offering the same person.
                confirmAttempts = 0
                askForName(firstTime = false)
            }

            verdicts.any { it } -> dial(target)

            else -> {
                confirmAttempts++
                if (confirmAttempts >= MAX_CONFIRM_ATTEMPTS) {
                    beginScanning(getString(R.string.speech_lets_try_list))
                } else {
                    say(
                        listOf(
                            Prompts.Part.Spoken(
                                getString(R.string.speech_confirm_retry, target.displayName)
                            )
                        )
                    ) { listenForConfirmation() }
                }
            }
        }
    }

    // ── Stage: scanning ──────────────────────────────────────────────────────

    /**
     * The path that always works. Names are read aloud, most-called first, and
     * she presses the button on the one she wants.
     */
    private fun beginScanning(introduction: String) {
        stage = Stage.SCAN
        nameAttempts = 0
        confirmAttempts = 0

        resetUi()
        binding.tvInstruction.text = getString(R.string.dialer_press_when_you_hear)
        binding.tvStatus.text = ""

        val candidates = repository.byFamiliarity()
        if (candidates.isEmpty()) {
            finishCleanly()
            return
        }

        say(
            listOf(
                Prompts.Part.Spoken(introduction),
                Prompts.Part.Spoken(getString(R.string.speech_press_when_you_hear))
            )
        ) {
            if (foreground) scanner.start(candidates)
        }
    }

    private val scanCallbacks = object : ScanController.Callbacks {
        override fun onAnnounce(target: MatchTarget, index: Int, total: Int) {
            binding.tvInstruction.text = target.displayName
            binding.tvStatus.text = getString(R.string.dialer_scan_position, index, total)
        }

        override fun onSelected(target: MatchTarget) {
            // She has actively chosen this person, so it needs no confirmation.
            dial(target)
        }

        override fun onPageFinished() {
            if (!foreground) return
            // Never simply stop. Offer to go round again.
            say(Prompts.Part.Spoken(getString(R.string.speech_start_list_again))) {
                if (foreground && stage == Stage.SCAN) {
                    scanner.start(repository.byFamiliarity())
                }
            }
        }
    }

    // ── Dialling ─────────────────────────────────────────────────────────────

    private fun dial(target: MatchTarget) {
        if (stage == Stage.DIALING) return
        stage = Stage.DIALING

        scanner.stop()
        voice.cancel()
        prompts.stop()

        val number = target.primaryNumber
        if (number.isNullOrBlank()) {
            softFailure(getString(R.string.dialer_no_number, target.displayName))
            return
        }

        // However she got here, remember what she originally said for this
        // person. This is what makes the next attempt succeed first time.
        rememberAttempt(target)

        resetUi()
        binding.tvInstruction.text = getString(R.string.dialer_calling, target.displayName)
        binding.tvStatus.text = number

        val canCall = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

        val intent = Intent(
            if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL,
            Uri.parse("tel:" + Uri.encode(number))
        )

        try {
            startActivity(intent)
            handler.postDelayed({ finishCleanly() }, DIAL_DISMISS_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Could not place call", e)
            softFailure(getString(R.string.dialer_could_not_call))
        }
    }

    /**
     * Files what the recogniser heard against the contact she actually wanted.
     *
     * The valuable case is when speech failed and she reached the person by
     * scanning instead: whatever it misheard then is exactly the mapping worth
     * learning, and next time that same misheard phrase will resolve instantly.
     */
    private fun rememberAttempt(target: MatchTarget) {
        aliasStore.recordCall(target.id)
        if (lastHypotheses.isEmpty()) return

        // Nothing to learn when it already matched the filed name cleanly.
        val alreadyObvious = matcher.rank(lastHypotheses, listOf(target))
            .best?.let { it.score >= 0.95 && it.evidence == MatchEvidence.EXACT_NAME } ?: false
        if (alreadyObvious) return

        aliasStore.learnAll(target.id, lastHypotheses.map { it.text })
        lastHypotheses = emptyList()
    }

    // ── Shared helpers ───────────────────────────────────────────────────────

    private abstract inner class BaseVoiceListener : VoiceInput.Listener {
        override fun onListeningStarted() {
            binding.tvStatus.text = getString(R.string.dialer_listening)
        }

        override fun onLevel(rms: Float) {
            // Roughly -2..10 dB in practice; map to a visible bar.
            val scaled = ((rms + 2f) / 12f * 100f).coerceIn(0f, 100f)
            binding.levelMeter.progress = scaled.toInt()
        }

        override fun onSpeechDetected() {
            binding.tvStatus.text = getString(R.string.dialer_hearing_you)
        }

        override fun onPartial(text: String) {
            binding.tvHeard.text = getString(R.string.dialer_heard, text)
        }
    }

    private fun say(part: Prompts.Part, onDone: () -> Unit) = say(listOf(part), onDone)

    private fun say(parts: List<Prompts.Part>, onDone: () -> Unit) {
        if (!foreground) return
        prompts.say(parts) { if (foreground) onDone() }
    }

    private fun showHeard(hypotheses: List<Hypothesis>) {
        hypotheses.firstOrNull { !it.fromPartial }?.text?.let {
            binding.tvHeard.text = getString(R.string.dialer_heard, it)
        }
    }

    private fun renderChoiceButtons(targets: List<MatchTarget>) {
        binding.choiceContainer.removeAllViews()
        binding.choiceContainer.visibility = View.VISIBLE
        targets.forEachIndexed { index, target ->
            val button = Button(this).apply {
                text = getString(R.string.dialer_choice_label, index + 1, target.displayName)
                textSize = 24f
                setTextColor(0xFF000000.toInt())
                backgroundTintList = android.content.res.ColorStateList
                    .valueOf(0xFF00CC44.toInt())
                minHeight = resources.getDimensionPixelSize(R.dimen.choice_button_height)
                setOnClickListener { confirm(target) }
            }
            val params = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.choice_button_height)
            ).apply { bottomMargin = 16 }
            binding.choiceContainer.addView(button, params)
        }
    }

    private fun resetUi() {
        binding.btnConfirm.visibility = View.GONE
        binding.btnRetry.visibility = View.GONE
        binding.levelMeter.visibility = View.INVISIBLE
        binding.levelMeter.progress = 0
        binding.choiceContainer.visibility = View.GONE
        binding.choiceContainer.removeAllViews()
        binding.tvHeard.text = ""
        binding.tvStatus.text = ""
    }

    private fun restart() {
        scanner.stop()
        voice.cancel()
        prompts.stop()
        nameAttempts = 0
        confirmAttempts = 0
        lastHypotheses = emptyList()
        askForName(firstTime = false)
    }

    /**
     * Something went wrong that she cannot fix by speaking. Say it plainly,
     * leave a way out, and never blame her for it.
     */
    private fun softFailure(message: String) {
        stage = Stage.FINISHED
        resetUi()
        binding.tvInstruction.text = message
        binding.btnRetry.visibility = View.VISIBLE
        binding.btnRetry.setOnClickListener { restart() }
    }

    private fun finishCleanly() {
        stage = Stage.FINISHED
        scanner.stop()
        voice.cancel()
        prompts.stop()
        finish()
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Re-enters the current stage after an interruption. */
    private fun resumeStage() {
        when (stage) {
            Stage.LOADING, Stage.DIALING, Stage.FINISHED -> {}
            Stage.ASK_NAME -> askForName(firstTime = false)
            Stage.CONFIRM -> pendingContact?.let { confirm(it) } ?: restart()
            Stage.DISAMBIGUATE ->
                if (choices.isNotEmpty()) offerChoices(choices) else restart()
            Stage.SCAN -> beginScanning(getString(R.string.speech_lets_try_list))
        }
    }
}
