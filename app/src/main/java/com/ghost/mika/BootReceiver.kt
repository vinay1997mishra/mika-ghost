package com.ghost.mika

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restart the Ghost bridge after a reboot if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean(MainActivity.KEY_BRIDGE_ON, false)) {
                BridgeService.start(context)
            }
        }
    }
}
