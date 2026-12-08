package id.rakeepsake.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import id.rakeepsake.RaApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Pulihkan pemantau dan jadwalkan watchdog setelah boot, update APK, unlock layar, atau alarm revive. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val supported = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_USER_PRESENT ||
            action == MonitorSurvivalHelper.ACTION_REVIVE_ALARM
        if (!supported) return

        val appContext = context.applicationContext
        val container = (appContext as? RaApp)?.container ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val wanted = runCatching { container.settings.monitorWanted.first() }.getOrDefault(false)
                if (wanted) {
                    MonitorSurvivalHelper.scheduleWatchdog(appContext)
                    if (!LiveMonitorService.isServiceRunning()) {
                        MonitorSurvivalHelper.startMonitorSafely(appContext, reason = action)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
