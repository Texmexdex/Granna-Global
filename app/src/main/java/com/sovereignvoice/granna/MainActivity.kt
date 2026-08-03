package com.sovereignvoice.granna

import android.Manifest
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sovereignvoice.granna.contacts.ContactRepository
import com.sovereignvoice.granna.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home screen and setup.
 *
 * Mostly it stays out of the way — the whole point is that she uses the button,
 * not this. Its job is to make sure everything the button needs is switched on,
 * and to provide the way in to the teaching screen.
 */
class MainActivity : AppCompatActivity() {

    private companion object {
        /**
         * Without these the app cannot do its job at all.
         *
         * Note the original list included FOREGROUND_SERVICE_CONNECTED_DEVICE,
         * which is an install-time permission. Runtime requests for it are
         * meaningless and only muddy the prompt she has to answer.
         */
        val REQUIRED = buildList {
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                // Listening for the button's broadcast. Without this the
                // sunflower does nothing at all.
                add(Manifest.permission.BLUETOOTH_SCAN)
            } else {
                // Before Android 12 a BLE scan returns an empty list without
                // location access, and does so without reporting an error —
                // which would look exactly like a button that stopped working.
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }

        /**
         * Useful but not essential. The call log supplies the familiarity
         * ranking that breaks ties between similar names; notifications carry
         * the full-screen intent that opens the dialer from a sleeping phone.
         * Refusing either leaves a working app, just a slightly worse one.
         */
        val OPTIONAL = buildList {
            add(Manifest.permission.READ_CALL_LOG)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private lateinit var binding: ActivityMainBinding

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.getStringExtra(ButtonService.EXTRA_STATUS)?.let {
                binding.tvStatus.text = it
            }
        }
    }
    private var receiverRegistered = false
    private var askedOptional = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshSetupState() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnCall.setOnClickListener {
            startActivity(Intent(this, DialerActivity::class.java))
        }

        // Long press only. The teaching screen previously sat directly beneath
        // the call button, where a tremor overshooting the target would open it
        // and leave her somewhere she did not ask to be. Requiring a sustained
        // press means a brush or an unsteady tap cannot get in.
        binding.btnSettings.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            startActivity(Intent(this, TrainingActivity::class.java))
            true
        }
        binding.btnSettings.setOnClickListener {
            Toast.makeText(this, R.string.main_settings_hint, Toast.LENGTH_SHORT).show()
        }

        binding.btnGrantPermissions.setOnClickListener { requestMissingPermissions() }
        binding.btnFullScreenSettings.setOnClickListener { openFullScreenIntentSettings() }
        binding.btnOverlaySettings.setOnClickListener { openOverlaySettings() }
    }

    override fun onResume() {
        super.onResume()
        registerStatusReceiver()
        refreshSetupState()
    }

    override fun onPause() {
        super.onPause()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(statusReceiver) }
            receiverRegistered = false
        }
    }

    private fun registerStatusReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(ButtonService.ACTION_STATUS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
    }

    // ── Setup state ──────────────────────────────────────────────────────────

    private fun refreshSetupState() {
        val missing = REQUIRED.filterNot { granted(it) }

        if (missing.isNotEmpty()) {
            binding.tvStatus.text = getString(R.string.main_permissions_needed)
            binding.btnGrantPermissions.visibility = View.VISIBLE
            binding.btnCall.isEnabled = false
            return
        }

        binding.btnGrantPermissions.visibility = View.GONE
        binding.btnCall.isEnabled = true

        // Ask for the nice-to-haves once the essentials are in place, so the
        // first thing she sees is not a wall of permission dialogs. Asked at
        // most once per launch: this runs again when the permission result
        // arrives, so re-asking on refusal would loop forever.
        if (!askedOptional) {
            val missingOptional = OPTIONAL.filterNot { granted(it) }
            if (missingOptional.isNotEmpty()) {
                askedOptional = true
                permissionLauncher.launch(missingOptional.toTypedArray())
            }
        }

        binding.btnFullScreenSettings.visibility =
            if (canUseFullScreenIntent()) View.GONE else View.VISIBLE
        binding.tvFullScreenHint.visibility = binding.btnFullScreenSettings.visibility

        // The one that decides whether the button opens anything at all.
        binding.btnOverlaySettings.visibility =
            if (canDrawOverlays()) View.GONE else View.VISIBLE
        binding.tvOverlayHint.visibility = binding.btnOverlaySettings.visibility

        startButtonService()
        showContactCount()
    }

    /**
     * Whether Android will let the service open the dialer on a press.
     *
     * Without this the background activity launch is dropped and the press
     * turns into a notification to tap — which is not something she can use.
     */
    private fun canDrawOverlays(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun openOverlaySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.fromParts("package", packageName, null)
        )
        runCatching { startActivity(intent) }.onFailure {
            // Some builds refuse the per-app form and only accept the list.
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) }
        }
    }

    private fun showContactCount() {
        binding.tvStatus.text = getString(R.string.main_starting)
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { ContactRepository(this@MainActivity).refresh().size }
            binding.tvStatus.text = buildString {
                append(getString(R.string.main_ready))
                append("\n\n")
                append(getString(R.string.main_contacts_loaded, count))
            }
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requestMissingPermissions() {
        val missing = (REQUIRED + OPTIONAL).filterNot { granted(it) }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    private fun startButtonService() {
        runCatching {
            ContextCompat.startForegroundService(this, Intent(this, ButtonService::class.java))
        }
    }

    /**
     * From Android 14, full-screen intents are no longer granted automatically
     * to apps that are not the default dialer or alarm app. Without it the
     * button cannot open the dialer on a locked phone, so it is worth checking
     * and pointing at the right settings page rather than failing quietly.
     */
    private fun canUseFullScreenIntent(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val manager = getSystemService(NotificationManager::class.java) ?: return true
        return manager.canUseFullScreenIntent()
    }

    private fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        runCatching { startActivity(intent) }.onFailure {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
            )
        }
    }
}
