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
import com.sovereignvoice.granna.speech.Earcon
import com.sovereignvoice.granna.speech.Prompts
import com.sovereignvoice.granna.speech.VoiceInput
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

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

        /**
         * How long to listen in silence before asking the question out loud.
         *
         * This is the heart of the change. The dialer used to speak first and
         * listen afterwards, so a name said promptly — the natural response to
         * a screen lighting up — landed while the microphone was still shut and
         * was lost completely. Two seconds is long enough that anyone who does
         * wait to be asked is asked, and short enough that the wait never feels
         * like nothing is happening.
         */
        const val GRACE_BEFORE_PROMPT_MS = 2000L
    }

    private enum class Stage { LOADING, ASK_NAME, CONFIRM, DISAMBIGUATE, SCAN, DIALING, FINISHED }

    private lateinit var binding: ActivityDialerBinding
    private lateinit var prompts: Prompts
    private lateinit var voice: VoiceInput
    private lateinit var repository: ContactRepository
    private lateinit var aliasStore: AliasStore
    private lateinit var scanner: ScanController
    private lateinit var earcon: Earcon

    /**
     * Contacts, loaded in the background while she is already being listened to.
     *
     * Reading the whole address book takes a few hundred milliseconds, and the
     * dialer used to wait for it before doing anything at all. Nothing about
     * hearing her needs the list — only matching does — so it loads alongside.
     */
    private lateinit var contactsJob: Deferred<List<MatchTarget>>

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

    /** Set as soon as the recogniser reports any sign of her voice this turn. */
    private var heardHerStart = false

    /** True once the spoken question has been asked for the current attempt. */
    private var questionAsked = false

    /**
     * Whether the flow has been started at all.
     *
     * The first turn is begun from onResume rather than onCreate, because
     * onResume also has to re-enter the current stage after an interruption,
     * and doing both would immediately replace the turn just started.
     */
    private var started = false

    /** Set by a second button press; consumed by the onResume that follows. */
    private var restartOnResume = false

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
        earcon = Earcon()

        binding.btnCancel.setOnClickListener { finishCleanly() }

        // Kicked off, not waited for. She is listened to while this runs.
        contactsJob = lifecycleScope.async(Dispatchers.IO) {
            runCatching { repository.refresh() }
                .onFailure { Log.e(TAG, "Could not load contacts", it) }
                .getOrDefault(emptyList())
        }
    }

    /**
     * The contact list, waited for only at the point something actually needs
     * it — by which time it has almost always finished loading already.
     */
    private suspend fun contacts(): List<MatchTarget> {
        if (contacts.isEmpty()) {
            contacts = contactsJob.await()
            Log.i(TAG, "Loaded ${contacts.size} contacts")
        }
        return contacts
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // A second press of the button while the dialer is already open should
        // start over rather than be swallowed, which is what happened before.
        //
        // Only recorded here, not acted on: onResume always follows, and it
        // would re-enter the current stage on top of anything started now.
        setIntent(intent)
        restartOnResume = true
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        isShowing = true
        registerButtonReceiver()

        when {
            // First time through. She pressed the button to get here, so the
            // microphone opens before anything is said to her.
            !started -> {
                started = true
                askForName(listenFirst = true)
            }

            // She pressed it again. Same reasoning: start over, listening.
            restartOnResume -> {
                restartOnResume = false
                if (stage != Stage.DIALING) restart() else resumeStage()
            }

            // Coming back from an interruption. Re-enter whatever stage we were
            // in — this is the fix for the flow dying permanently after any
            // notification took the screen.
            else -> resumeStage()
        }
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
        earcon.release()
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

    // ── Stage: ask who to call ───────────────────────────────────────────────

    /**
     * Opens the microphone, and only asks the question if she doesn't speak.
     *
     * [listenFirst] is true whenever she has just done something deliberate to
     * get here — pressed the sunflower, or pressed it again to start over. In
     * that case she is already mid-thought about who she wants, and being
     * talked at for two seconds first is exactly what used to lose the name.
     *
     * It is false when the dialer is finding its own way back to this point:
     * after a "no", or after an interruption. There she has not just chosen to
     * speak, so she is asked properly.
     */
    private fun askForName(listenFirst: Boolean) {
        stage = Stage.ASK_NAME
        pendingContact = null
        choices = emptyList()
        confirmAttempts = 0
        questionAsked = !listenFirst

        resetUi()
        // On screen straight away, whether or not it is about to be spoken.
        binding.tvInstruction.text = getString(R.string.dialer_who_to_call)

        if (listenFirst) {
            earcon.ready()
            binding.tvStatus.text = getString(R.string.dialer_listening)
            // Let the tone finish before opening the microphone, or the
            // recogniser hears it, decides she has started, and the spoken
            // question never arrives.
            handler.postDelayed({ startListeningForName(withGrace = true) }, Earcon.TAIL_MS)
        } else {
            say(Prompts.Part.Spoken(getString(R.string.speech_who_else))) {
                startListeningForName(withGrace = false)
            }
        }
    }

    private fun startListeningForName(withGrace: Boolean) {
        if (!foreground) return
        if (!hasMicPermission()) {
            softFailure(getString(R.string.dialer_need_microphone))
            return
        }

        heardHerStart = false
        binding.tvStatus.text = getString(R.string.dialer_listening)
        binding.levelMeter.visibility = View.VISIBLE

        voice.listen(object : BaseVoiceListener() {
            override fun onResult(result: VoiceInput.Result) {
                binding.levelMeter.visibility = View.INVISIBLE
                if (!foreground) return
                handler.removeCallbacks(askOutLoud)
                handleNameResult(result)
            }
        })

        if (withGrace) handler.postDelayed(askOutLoud, GRACE_BEFORE_PROMPT_MS)
    }

    /**
     * She has not started speaking, so ask her properly and listen again.
     *
     * The recogniser is cancelled rather than left running, because we are
     * about to make a noise and it would transcribe our own voice.
     */
    private val askOutLoud = Runnable {
        if (!foreground || stage != Stage.ASK_NAME) return@Runnable
        if (heardHerStart || questionAsked) return@Runnable

        questionAsked = true
        voice.cancel()
        binding.levelMeter.visibility = View.INVISIBLE
        say(
            Prompts.Part.Recorded(R.raw.who_to_call, getString(R.string.speech_who_to_call))
        ) {
            startListeningForName(withGrace = false)
        }
    }

    private fun handleNameResult(result: VoiceInput.Result) {
        when (result) {
            is VoiceInput.Result.Heard -> {
                lastHypotheses = result.hypotheses
                showHeard(result.hypotheses)
                lifecycleScope.launch {
                    val list = contacts()
                    if (!foreground) return@launch
                    if (list.isEmpty()) {
                        noContacts()
                        return@launch
                    }
                    evaluate(matcher.rank(result.hypotheses, list))
                }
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

    /** Nothing to call. Say so plainly rather than looping forever. */
    private fun noContacts() {
        stage = Stage.FINISHED
        resetUi()
        binding.tvInstruction.text = getString(R.string.dialer_no_contacts)
        binding.btnCancel.visibility = View.VISIBLE
        say(Prompts.Part.Spoken(getString(R.string.speech_no_contacts))) {}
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
            questionAsked = true
            binding.tvStatus.text = getString(R.string.dialer_once_more)
            say(Prompts.Part.Spoken(getString(R.string.speech_say_again))) {
                startListeningForName(withGrace = false)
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
                // She said no. Start over rather than offering the same person,
                // and ask out loud — she has just been told something wrong and
                // needs to hear that it is asking again.
                confirmAttempts = 0
                askForName(listenFirst = false)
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

        lifecycleScope.launch {
            // Awaited rather than read straight off the repository: that getter
            // loads the whole address book on whichever thread asks, and this
            // can be reached before the background load has finished.
            val candidates = byFamiliarity(contacts())
            if (!foreground || stage != Stage.SCAN) return@launch
            if (candidates.isEmpty()) {
                noContacts()
                return@launch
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
    }

    /** Most-called first, so the people she rings are read out soonest. */
    private fun byFamiliarity(list: List<MatchTarget>): List<MatchTarget> =
        list.sortedWith(compareByDescending<MatchTarget> { it.prior }.thenBy { it.displayName })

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
                    scanner.start(byFamiliarity(contacts))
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

        // Both of these mean she has begun. Either one cancels the spoken
        // question: interrupting her to ask who she wants, while she is part
        // way through telling us, is the worst thing the dialer could do.
        override fun onSpeechDetected() {
            heardHerStart = true
            binding.tvStatus.text = getString(R.string.dialer_hearing_you)
        }

        override fun onPartial(text: String) {
            heardHerStart = true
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

    /**
     * Start over. Reached by pressing the sunflower again, which is a
     * deliberate "let me try that again" — so it listens first, exactly like
     * the press that opened the dialer in the first place.
     */
    private fun restart() {
        scanner.stop()
        voice.cancel()
        prompts.stop()
        handler.removeCallbacks(askOutLoud)
        nameAttempts = 0
        confirmAttempts = 0
        lastHypotheses = emptyList()
        askForName(listenFirst = true)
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
            // Asked out loud: coming back from a notification or a locked
            // screen, she has no reason to know the dialer is listening again.
            Stage.ASK_NAME -> askForName(listenFirst = false)
            Stage.CONFIRM -> pendingContact?.let { confirm(it) } ?: restart()
            Stage.DISAMBIGUATE ->
                if (choices.isNotEmpty()) offerChoices(choices) else restart()
            Stage.SCAN -> beginScanning(getString(R.string.speech_lets_try_list))
        }
    }
}
