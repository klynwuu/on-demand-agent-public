package dev.r1reborn.agent0

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/**
 * After boot: the process starts (upload queue, side-button reader, crash recovery), and the lens
 * arm is cycled once because the motor driver can be out of step after a reboot, then parked.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = App.get(context)
        val pending = goAsync()
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED || boot == app.settings.lensSyncedBoot) {
            pending.finish()
            return
        }
        app.resyncLens { ok ->
            Log.i("agent0", "lens resync after boot: $ok")
            if (ok) app.settings.lensSyncedBoot = boot
            pending.finish()
        }
    }
}
