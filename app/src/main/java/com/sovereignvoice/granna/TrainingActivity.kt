package com.sovereignvoice.granna

import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sovereignvoice.granna.contacts.ContactRepository
import com.sovereignvoice.granna.databinding.ActivityTrainingBinding
import com.sovereignvoice.granna.learn.AliasStore
import com.sovereignvoice.granna.learn.LearnedDataTransfer
import com.sovereignvoice.granna.match.Hypothesis
import com.sovereignvoice.granna.match.MatchTarget
import com.sovereignvoice.granna.match.NameMatcher
import com.sovereignvoice.granna.speech.VoiceInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * The screen that makes this fixable.
 *
 * The reason the original never got working was that there was no way to see
 * *why* it failed. She would say a name, it would say "didn't catch that", and
 * there was nothing to go on — no way to tell whether the microphone heard
 * nothing, whether the recogniser produced nonsense, or whether it transcribed
 * her perfectly and the matching logic threw it away. (It was usually the last
 * one.)
 *
 * Here you sit with her for twenty minutes. She says a name; you see exactly
 * what the recogniser produced and how every contact scored against it. If it
 * picked wrong, you tell it who she meant, and it remembers — so the failures
 * you find are also the failures you fix, in the same sitting.
 */
class TrainingActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTrainingBinding
    private lateinit var voice: VoiceInput
    private lateinit var repository: ContactRepository
    private lateinit var aliasStore: AliasStore
    private lateinit var transfer: LearnedDataTransfer

    private val matcher = NameMatcher()

    private var contacts: List<MatchTarget> = emptyList()
    private var lastHypotheses: List<Hypothesis> = emptyList()

    /**
     * Backup and restore go through the storage-access framework, so they need
     * no storage permission and she keeps the file wherever she likes — Drive,
     * email to yourself, a memory card.
     */
    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val ok = transfer.exportTo(uri)
        binding.tvMatches.text = getString(
            if (ok) R.string.training_backup_saved else R.string.training_backup_failed
        )
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val result = transfer.importFrom(uri)
        if (result == null) {
            binding.tvMatches.text = getString(R.string.training_restore_failed)
            return@registerForActivityResult
        }
        binding.tvMatches.text = buildString {
            append(
                getString(
                    R.string.training_restore_done,
                    result.aliasesRestored,
                    result.contactsMatched
                )
            )
            if (result.contactsNotFound.isNotEmpty()) {
                append("\n\n")
                append(
                    getString(
                        R.string.training_restore_missing,
                        result.contactsNotFound.joinToString(", ")
                    )
                )
            }
        }
        reloadContacts()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTrainingBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = ContactRepository(this)
        aliasStore = AliasStore(this)
        transfer = LearnedDataTransfer(this)
        voice = VoiceInput(this)

        binding.btnListen.setOnClickListener { startListening() }
        binding.btnTeach.setOnClickListener { chooseContact() }
        binding.btnForget.setOnClickListener { confirmForgetAll() }
        binding.btnBackup.setOnClickListener { exportLauncher.launch(transfer.suggestedFileName()) }
        binding.btnRestore.setOnClickListener { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }

        reloadContacts()
    }

    override fun onPause() {
        super.onPause()
        voice.cancel()
    }

    override fun onDestroy() {
        super.onDestroy()
        voice.release()
    }

    // ── Listening ────────────────────────────────────────────────────────────

    private fun startListening() {
        binding.btnListen.isEnabled = false
        binding.tvHeard.text = getString(R.string.training_listening)
        binding.tvMatches.text = ""
        binding.btnTeach.visibility = View.GONE
        binding.levelMeter.visibility = View.VISIBLE

        voice.listen(object : VoiceInput.Listener {
            override fun onListeningStarted() {}

            override fun onLevel(rms: Float) {
                binding.levelMeter.progress = ((rms + 2f) / 12f * 100f).coerceIn(0f, 100f).toInt()
            }

            override fun onSpeechDetected() {}

            override fun onPartial(text: String) {
                binding.tvHeard.text = getString(R.string.training_heard_label, text)
            }

            override fun onResult(result: VoiceInput.Result) {
                binding.btnListen.isEnabled = true
                binding.levelMeter.visibility = View.INVISIBLE
                showResult(result)
            }
        })
    }

    private fun showResult(result: VoiceInput.Result) {
        val hypotheses = when (result) {
            is VoiceInput.Result.Heard -> result.hypotheses
            is VoiceInput.Result.Unclear -> result.hypotheses
            else -> emptyList()
        }
        lastHypotheses = hypotheses

        if (hypotheses.isEmpty()) {
            binding.tvHeard.text = getString(R.string.training_heard_nothing)
            binding.tvMatches.text = ""
            // Still offer to teach: she may have said a name the microphone
            // never picked up, and knowing which one is worth recording.
            binding.btnTeach.visibility = View.VISIBLE
            return
        }

        // Show every hypothesis, marking partials, so it is obvious when the
        // recogniser had the right answer and then talked itself out of it.
        binding.tvHeard.text = getString(
            R.string.training_heard_label,
            hypotheses.joinToString("\n") { h ->
                buildString {
                    append("• ").append(h.text)
                    if (h.confidence >= 0f) append("  (").append((h.confidence * 100).roundToInt()).append("%)")
                    if (h.fromPartial) append("  [partial]")
                }
            }
        )

        val outcome = matcher.rank(hypotheses, contacts)
        binding.tvMatches.text = if (outcome.candidates.isEmpty()) {
            getString(R.string.training_no_matches)
        } else {
            buildString {
                append(getString(R.string.training_matches_label)).append('\n')
                for (c in outcome.candidates) {
                    append('\n')
                    append(
                        getString(
                            R.string.training_match_row,
                            c.target.displayName,
                            (c.score * 100).roundToInt(),
                            c.evidence.name.lowercase().replace('_', ' ')
                        )
                    )
                }
                append("\n\n")
                append(
                    when {
                        matcher.isConfident(outcome) -> "→ would call ${outcome.best?.target?.displayName} straight away"
                        matcher.isAmbiguous(outcome) -> "→ would ask which one"
                        else -> "→ would ask to confirm ${outcome.best?.target?.displayName}"
                    }
                )
            }
        }

        binding.btnTeach.visibility = View.VISIBLE
    }

    // ── Teaching ─────────────────────────────────────────────────────────────

    private fun chooseContact() {
        if (contacts.isEmpty()) return

        // Most-called first, so the people she actually rings are at the top of
        // a list that might otherwise be hundreds long.
        val ordered = repository.byFamiliarity()
        val labels = ordered.map { it.displayName }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.training_choose_contact)
            .setItems(labels) { _, index -> teach(ordered[index]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun teach(target: MatchTarget) {
        if (lastHypotheses.isEmpty()) return

        aliasStore.learnAll(target.id, lastHypotheses.map { it.text })

        val taught = lastHypotheses.firstOrNull { !it.fromPartial }?.text
            ?: lastHypotheses.first().text
        binding.tvMatches.text = getString(R.string.training_taught, taught, target.displayName)
        binding.btnTeach.visibility = View.GONE

        // Reload so the next attempt scores against the alias just added.
        reloadContacts()
    }

    /** Reloads contacts so newly taught aliases count in the next attempt. */
    private fun reloadContacts() {
        lifecycleScope.launch {
            contacts = withContext(Dispatchers.IO) { repository.refresh() }
        }
    }

    private fun confirmForgetAll() {
        AlertDialog.Builder(this)
            .setTitle(R.string.training_forget_all)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                aliasStore.forgetAll()
                binding.tvMatches.text = getString(R.string.training_forgotten)
                reloadContacts()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
