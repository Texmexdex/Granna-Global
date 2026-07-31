package com.sovereignvoice.granna

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Brings the button back after a restart, so the phone recovering from a flat
 * battery overnight does not quietly leave her without a way to call anyone.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) return

        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ButtonService::class.java)
            )
        } catch (e: Exception) {
            // Some versions refuse a foreground service start this early in
            // boot. The service also starts whenever the app is opened.
            Log.w("BootReceiver", "Could not start the service at boot", e)
        }
    }
}
