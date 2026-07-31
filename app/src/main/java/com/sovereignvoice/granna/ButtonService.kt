package com.sovereignvoice.granna

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.UUID

/**
 * Background service that waits for the physical button and opens the dialer.
 *
 * The important change here is *how* the dialer gets opened.
 *
 * The original called `startActivity()` directly from this service. Android 10
 * blocks background activity launches, so on any recent phone that call is
 * silently dropped — press the button, nothing happens. The manifest already
 * requested USE_FULL_SCREEN_INTENT, which is the sanctioned way to do this, but
 * nothing in the code ever used it.
 *
 * A full-screen-intent notification is the same mechanism an incoming call
 * uses: the system launches the activity on our behalf, over the lock screen,
 * from a phone that is asleep.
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

        /** Ignore repeat writes from a bouncing switch. */
        private const val PRESS_DEBOUNCE_MS = 700L

        // Must match the ESP32 firmware.
        val SERVICE_UUID: UUID = UUID.fromString("12345678-1234-1234-1234-123456789abc")
        val BUTTON_CHAR_UUID: UUID = UUID.fromString("12345678-1234-1234-1234-123456789abd")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private var bluetoothManager: BluetoothManager? = null
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising = false

    private var lastPressAt = 0L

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

        startBleServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopAdvertising()
        runCatching { gattServer?.close() }
        gattServer = null
        super.onDestroy()
    }

    // ── Bluetooth ────────────────────────────────────────────────────────────

    private fun startBleServer() {
        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bluetoothManager?.adapter

        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth unavailable or switched off")
            broadcastStatus("Bluetooth is off")
            return
        }

        try {
            if (gattServer == null) {
                gattServer = bluetoothManager?.openGattServer(this, gattServerCallback)
                val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
                val characteristic = BluetoothGattCharacteristic(
                    BUTTON_CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE
                )
                characteristic.addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_WRITE or BluetoothGattDescriptor.PERMISSION_READ
                    )
                )
                service.addCharacteristic(characteristic)
                gattServer?.addService(service)
            }
            startAdvertising(adapter)
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing Bluetooth permission", e)
            broadcastStatus("Bluetooth permission needed")
        } catch (e: Exception) {
            Log.e(TAG, "Could not start the Bluetooth server", e)
            broadcastStatus("Bluetooth unavailable")
        }
    }

    private fun startAdvertising(adapter: android.bluetooth.BluetoothAdapter) {
        stopAdvertising()

        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.w(TAG, "This phone cannot advertise over Bluetooth LE")
            broadcastStatus("Bluetooth advertising unsupported")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // The service UUID goes in the advertisement, the name in the scan
        // response — together they exceed the 31-byte advertising payload.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        advertiser?.startAdvertising(settings, data, scanResponse, advertiseCallback)
    }

    private fun stopAdvertising() {
        if (!advertising) {
            runCatching { advertiser?.stopAdvertising(advertiseCallback) }
            return
        }
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        advertising = false
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            Log.i(TAG, "Advertising as a Granna listener")
            broadcastStatus("Ready — waiting for the button")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            Log.e(TAG, "Advertising failed with code $errorCode")
            broadcastStatus("Bluetooth advertising failed ($errorCode)")
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> broadcastStatus("Button connected")
                BluetoothProfile.STATE_DISCONNECTED -> broadcastStatus("Button disconnected")
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (characteristic.uuid == BUTTON_CHAR_UUID) {
                val message = String(value).trim()
                Log.i(TAG, "Button message: \"$message\"")
                if (message.equals("PRESS", ignoreCase = true)) onButtonPressed()
            }

            if (responseNeeded) {
                runCatching {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }
    }

    // ── Button handling ──────────────────────────────────────────────────────

    private fun onButtonPressed() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPressAt < PRESS_DEBOUNCE_MS) {
            Log.d(TAG, "Ignoring bounce")
            return
        }
        lastPressAt = now

        // Tell a dialer that is already open, so the same button can drive
        // scanning mode without opening a second copy.
        sendBroadcast(Intent(ACTION_BUTTON_PRESS).setPackage(packageName))

        // If the dialer is already on screen the press means "select the name
        // being read", not "start again". Relaunching here would race the
        // broadcast above and could restart the flow mid-selection.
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
     * Opens the dialer via a full-screen intent.
     *
     * A direct `startActivity()` from a background service is blocked from
     * Android 10 onwards. Posting a high-priority notification carrying a
     * full-screen intent asks the system to launch it for us — the same route
     * an incoming call takes — which works from the background and over the
     * lock screen.
     *
     * We still call `startActivity()` afterwards: when the app happens to be in
     * the foreground it is allowed, and it opens the dialer instantly rather
     * than waiting on the notification path.
     */
    private fun launchDialer() {
        val dialerIntent = Intent(this, DialerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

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

        // Allowed when we are already foreground; harmless (and ignored) when not.
        runCatching { startActivity(dialerIntent) }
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
