package com.sovereignvoice.granna

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Waits for the sunflower button and opens the dialer.
 *
 * ── Why this no longer runs a GATT server ──────────────────────────────────
 *
 * It used to advertise a service and wait for the ESP32 to connect to it and
 * write a characteristic. That meant a connection had to be established, kept
 * alive, and re-established every time Android decided to tear it down to save
 * power — which it does, without warning, and which is why the button stopped
 * working. It also meant four radio round trips before a press did anything.
 *
 * A press is one bit of information travelling one way. It does not need a
 * connection. The button now broadcasts an ordinary advertisement and this
 * listens for it, which removes every failure mode that involved a link going
 * stale, and cuts the time from press to dialer to a fraction of a second.
 *
 * We broadcast a short acknowledgement back so the button knows it was heard
 * and can switch itself off rather than shouting into the dark. That is what
 * lets it run for years on one battery, and it is also what makes its light
 * mean something: two blinks and she knows the phone has her.
 */
class ButtonService : Service() {

    companion object {
        private const val TAG = "ButtonService"

        const val CHANNEL_ID = "granna_service"
        const val ALERT_CHANNEL_ID = "granna_button_alert"

        const val ACTION_STATUS_UPDATE = "com.sovereignvoice.granna.STATUS_UPDATE"
        const val ACTION_BUTTON_PRESS = "com.sovereignvoice.granna.BUTTON_PRESS"
        const val EXTRA_STATUS = "status"

        private const val ONGOING_NOTIFICATION_ID = 1
        private const val ALERT_NOTIFICATION_ID = 2

        // ── The protocol. Must match granna_button.ino ───────────────────────

        /** Reserved by the Bluetooth SIG for testing and internal use. */
        private const val COMPANY_ID = 0xFFFF

        private const val PROTOCOL_VERSION: Byte = 0x02

        private const val TAG_PRESS_0: Byte = 'G'.code.toByte()
        private const val TAG_PRESS_1: Byte = 'B'.code.toByte()
        private const val TAG_ACK_0: Byte = 'G'.code.toByte()
        private const val TAG_ACK_1: Byte = 'A'.code.toByte()

        /** tag(2) + version(1) + session(2) + counter(1) */
        private const val PAYLOAD_LENGTH = 6

        /**
         * How long to broadcast the acknowledgement.
         *
         * The button stops the moment it hears one, so this is only an upper
         * bound for the case where it has already given up and gone to sleep.
         */
        private const val ACK_ADVERTISE_MS = 2000L

        /**
         * How long a press identifier is remembered.
         *
         * The button repeats the same packet for several seconds, so without
         * this one press would open the dialer dozens of times. Each press
         * carries a fresh random identifier, so a genuine second press is never
         * suppressed — this only silences the repeats of the one before it.
         */
        private const val SESSION_MEMORY_MS = 30_000L

        /** Backstop against a bouncing contact in the sunflower. */
        private const val PRESS_DEBOUNCE_MS = 800L
    }

    private val handler = Handler(Looper.getMainLooper())

    private var adapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    private var scanning = false
    private var advertisingAck = false
    private var currentScanMode = -1

    private var lastSession: List<Byte>? = null
    private var lastSessionAt = 0L
    private var lastPressAt = 0L

    /**
     * A speech engine held open purely to keep the system's TTS service warm.
     *
     * Starting it cold takes anywhere up to a couple of seconds, and the dialer
     * used to pay that on its very first prompt — right when she is waiting to
     * be asked who she wants to call. Holding one open here means that process
     * is already running by the time the dialer needs it.
     */
    private var ttsWarmup: TextToSpeech? = null

    // ── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    ONGOING_NOTIFICATION_ID,
                    buildOngoingNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(ONGOING_NOTIFICATION_ID, buildOngoingNotification())
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not start in the foreground", e)
        }

        registerSystemReceivers()
        warmUpSpeech()
        startScanning()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        stopScanning()
        stopAckAdvertising()
        runCatching { unregisterReceiver(systemReceiver) }
        runCatching { ttsWarmup?.shutdown() }
        ttsWarmup = null
        super.onDestroy()
    }

    private fun warmUpSpeech() {
        runCatching {
            ttsWarmup = TextToSpeech(applicationContext) { status ->
                Log.d(TAG, "Speech engine warm (status=$status)")
            }
        }
    }

    // ── Listening for the button ─────────────────────────────────────────────

    private fun startScanning() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        adapter = manager?.adapter

        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            Log.w(TAG, "Bluetooth unavailable or switched off")
            broadcastStatus(getString(R.string.service_bluetooth_off))
            scanning = false
            return
        }

        if (!hasScanPermission()) {
            Log.w(TAG, "Scan permission not granted")
            broadcastStatus(getString(R.string.service_permission_needed))
            return
        }

        scanner = bt.bluetoothLeScanner
        val le = scanner
        if (le == null) {
            Log.w(TAG, "This phone has no BLE scanner")
            broadcastStatus(getString(R.string.service_bluetooth_unsupported))
            return
        }

        stopScanning()

        // Matches only our own packets, and does it in the Bluetooth chip rather
        // than by waking the app for every advertisement in the building.
        val prefix = byteArrayOf(TAG_PRESS_0, TAG_PRESS_1, PROTOCOL_VERSION)
        val mask = byteArrayOf(-1, -1, -1)
        val filter = ScanFilter.Builder()
            .setManufacturerData(COMPANY_ID, prefix, mask)
            .build()

        val mode = desiredScanMode()
        val settings = ScanSettings.Builder()
            .setScanMode(mode)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
            .setReportDelay(0)
            .build()

        try {
            le.startScan(listOf(filter), settings, scanCallback)
            scanning = true
            currentScanMode = mode
            Log.i(TAG, "Listening for the button (scan mode $mode)")
            broadcastStatus(getString(R.string.service_waiting))
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing Bluetooth permission", e)
            broadcastStatus(getString(R.string.service_permission_needed))
        } catch (e: Exception) {
            Log.e(TAG, "Could not start scanning", e)
            broadcastStatus(getString(R.string.service_bluetooth_unsupported))
        }
    }

    private fun stopScanning() {
        if (!scanning) return
        runCatching { scanner?.stopScan(scanCallback) }
        scanning = false
        currentScanMode = -1
    }

    /**
     * A continuous scan is the difference between her press landing instantly
     * and landing a second or two later, but it is also a real drain. So we
     * only run flat out when the drain does not matter: on the charger, or with
     * the screen already on. Otherwise the radio duty-cycles, and the button —
     * which keeps shouting for six seconds — is still heard well within that.
     */
    private fun desiredScanMode(): Int =
        if (isCharging() || isScreenOn()) {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        } else {
            ScanSettings.SCAN_MODE_BALANCED
        }

    private fun isCharging(): Boolean = runCatching {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        bm?.isCharging == true
    }.getOrDefault(false)

    private fun isScreenOn(): Boolean = runCatching {
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
    }.getOrDefault(false)

    private fun restartScanIfModeChanged() {
        if (!scanning) {
            startScanning()
            return
        }
        if (desiredScanMode() != currentScanMode) startScanning()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val payload = result?.scanRecord?.getManufacturerSpecificData(COMPANY_ID) ?: return
            handler.post { onPacket(payload) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { onScanResult(0, it) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed with code $errorCode")
            scanning = false
            broadcastStatus(getString(R.string.service_bluetooth_unsupported))
            // Most scan failures are transient — the adapter cycling, or another
            // app hogging a slot. Keep trying rather than leaving her button dead
            // until the phone is rebooted.
            handler.postDelayed({ startScanning() }, 5_000)
        }
    }

    /**
     * A packet from the button.
     *
     * The filter has already established that this is ours, so all that is left
     * is to work out whether it is a new press or one of the repeats of a press
     * we have already acted on.
     */
    private fun onPacket(payload: ByteArray) {
        if (payload.size < PAYLOAD_LENGTH) return
        if (payload[0] != TAG_PRESS_0 || payload[1] != TAG_PRESS_1) return
        if (payload[2] != PROTOCOL_VERSION) return

        val session = listOf(payload[3], payload[4], payload[5])
        val now = SystemClock.elapsedRealtime()

        val repeat = session == lastSession && (now - lastSessionAt) < SESSION_MEMORY_MS
        lastSession = session
        lastSessionAt = now

        // Answer every time, including the repeats. If the button is still
        // shouting it means it has not heard us yet, and the sooner it does the
        // sooner it stops spending battery.
        sendAck(session)

        if (repeat) return
        if (now - lastPressAt < PRESS_DEBOUNCE_MS) return
        lastPressAt = now

        Log.i(TAG, "Button pressed")
        onButtonPressed()
    }

    // ── Answering the button ─────────────────────────────────────────────────

    private fun sendAck(session: List<Byte>) {
        if (advertisingAck) return

        val bt = adapter ?: return
        if (!bt.isEnabled || !hasAdvertisePermission()) return

        advertiser = bt.bluetoothLeAdvertiser
        val le = advertiser ?: return

        val payload = byteArrayOf(
            TAG_ACK_0, TAG_ACK_1, PROTOCOL_VERSION,
            session[0], session[1], session[2]
        )

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(ACK_ADVERTISE_MS.toInt())
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(COMPANY_ID, payload)
            .build()

        try {
            le.startAdvertising(settings, data, ackCallback)
            advertisingAck = true
            // setTimeout stops the radio but tells us nothing, so clear the flag
            // ourselves or we would never advertise again.
            handler.postDelayed({ stopAckAdvertising() }, ACK_ADVERTISE_MS + 250)
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot acknowledge: advertise permission missing", e)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot acknowledge", e)
        }
    }

    private fun stopAckAdvertising() {
        if (!advertisingAck) return
        runCatching { advertiser?.stopAdvertising(ackCallback) }
        advertisingAck = false
    }

    private val ackCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            Log.w(TAG, "Acknowledgement failed with code $errorCode")
            advertisingAck = false
        }
    }

    // ── Opening the dialer ───────────────────────────────────────────────────

    private fun onButtonPressed() {
        // Tell a dialer that is already open, so the same button can drive
        // scanning mode without opening a second copy.
        sendBroadcast(Intent(ACTION_BUTTON_PRESS).setPackage(packageName))

        // If the dialer is already on screen the press means "select the name
        // being read", not "start again". Relaunching here would race the
        // broadcast above and could restart the flow out from under her.
        if (DialerActivity.isShowing) {
            Log.d(TAG, "Dialer already open; press forwarded as a selection")
            return
        }

        wakeScreen()
        launchDialer()
    }

    private fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wakeLock = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "Granna:ButtonWake"
            )
            @Suppress("DEPRECATION")
            wakeLock.acquire(5_000)
        } catch (e: Exception) {
            Log.w(TAG, "Could not wake the screen", e)
        }
    }

    /**
     * Opens the dialer.
     *
     * From Android 10, a service cannot simply call startActivity() — the
     * background activity launch is dropped, silently. There are two ways past
     * that, and which one is available decides how this behaves.
     *
     * **Overlay permission granted.** "Display over other apps" exempts us from
     * the restriction outright, so we launch directly. Instant, works whether
     * the phone is awake, asleep or locked, and no notification appears at all.
     * This is the path worth having.
     *
     * **Otherwise, a full-screen intent.** A high-priority notification carrying
     * one asks the system to launch on our behalf, the same route an incoming
     * call takes. The catch is that the system only honours it when the screen
     * is off or locked. Awake and unlocked, it degrades to a heads-up
     * notification she has to notice and tap — which is not a button any more,
     * and is exactly the failure this path was supposed to prevent. It stays as
     * the fallback because it is better than nothing, not because it is good.
     */
    private fun launchDialer() {
        val dialerIntent = Intent(this, DialerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        if (canLaunchDirectly()) {
            runCatching { startActivity(dialerIntent) }
                .onFailure { Log.e(TAG, "Direct launch refused", it) }
            return
        }

        Log.w(TAG, "No overlay permission; falling back to a full-screen intent")

        val fullScreenPendingIntent = PendingIntent.getActivity(
            this, 0, dialerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_button_pressed))
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setContentIntent(fullScreenPendingIntent)
            .setAutoCancel(true)
            .setTimeoutAfter(30_000)
            .build()

        try {
            NotificationManagerCompat.from(this).notify(ALERT_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.e(TAG, "Notification permission missing; cannot use full-screen intent", e)
        }

        // Still worth trying: allowed when the app happens to be foreground.
        runCatching { startActivity(dialerIntent) }
    }

    private fun canLaunchDirectly(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(this)

    // ── Reacting to the phone's own state ────────────────────────────────────

    /**
     * Bluetooth being switched off and on again — airplane mode, or the phone
     * simply deciding to — used to leave the button dead until the app was
     * opened by hand. Nobody was going to notice that had happened.
     */
    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                        BluetoothAdapter.STATE_ON -> {
                            scanning = false
                            handler.postDelayed({ startScanning() }, 500)
                        }
                        BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                            scanning = false
                            advertisingAck = false
                            broadcastStatus(getString(R.string.service_bluetooth_off))
                        }
                    }
                }

                Intent.ACTION_POWER_CONNECTED,
                Intent.ACTION_POWER_DISCONNECTED,
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_SCREEN_OFF -> restartScanIfModeChanged()
            }
        }
    }

    private fun registerSystemReceivers() {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        // These are system broadcasts, so the receiver has to stay exported.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(systemReceiver, filter)
        }
    }

    // ── Permissions ──────────────────────────────────────────────────────────

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * Scanning needs different permissions depending on the version.
     *
     * Up to Android 11 a BLE scan returns nothing at all without location
     * access, because a list of nearby radios can be used to work out where
     * someone is. From Android 12 there is a dedicated permission, and the
     * manifest declares we will never use it for location, which is true.
     */
    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            granted(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasAdvertisePermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            true
        }

    // ── Notifications ────────────────────────────────────────────────────────

    private fun broadcastStatus(status: String) {
        sendBroadcast(
            Intent(ACTION_STATUS_UPDATE)
                .setPackage(packageName)
                .putExtra(EXTRA_STATUS, status)
        )
    }

    private fun buildOngoingNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.service_running))
            .setContentText(getString(R.string.service_waiting))
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return

        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.service_channel_description) }
        )

        // Must be IMPORTANCE_HIGH, or the system will not honour the
        // full-screen intent that opens the dialer.
        manager.createNotificationChannel(
            NotificationChannel(
                ALERT_CHANNEL_ID,
                getString(R.string.service_alert_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.service_alert_channel_description)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
        )
    }
}
