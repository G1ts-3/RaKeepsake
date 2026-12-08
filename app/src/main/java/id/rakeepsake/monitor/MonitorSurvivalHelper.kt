package id.rakeepsake.monitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import id.rakeepsake.RaApp
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Utilitas izin baterai, navigasi pengaturan MIUI, serta penjadwalan watchdog pemantau
 * agar service perekam live tetap berjalan atau segera pulih saat ponsel dalam keadaan sleep.
 */
object MonitorSurvivalHelper {
    private const val WATCHDOG_WORK_NAME = "live-monitor-watchdog"
    private const val ACTION_WATCHDOG_ALARM = "id.rakeepsake.action.WATCHDOG_ALARM"

    fun isXiaomiDevice(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
            b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(true)
    }

    fun openBatteryOptimizationSettings(context: Context): Boolean {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(direct) }.isSuccess) return true
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(list) }.isSuccess
    }

    fun openMiuiAutostartSettings(context: Context): Boolean {
        val autostart = Intent().apply {
            setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(autostart) }.isSuccess) return true
        return openAppDetailsSettings(context)
    }

    /** Buka langsung layar "Penghemat baterai MIUI -> Tanpa pembatasan" untuk aplikasi ini. */
    fun openMiuiBatterySaverSettings(context: Context): Boolean {
        val label = runCatching {
            context.applicationInfo.loadLabel(context.packageManager).toString()
        }.getOrDefault("RaKeepsake")
        val miuiBattery = Intent().apply {
            setClassName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
            putExtra("package_name", context.packageName)
            putExtra("package_label", label)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(miuiBattery) }.isSuccess) return true
        val fallbackBattery = Intent("miui.intent.action.POWER_HIDE_MODE_APP_LIST").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(fallbackBattery) }.isSuccess) return true
        return openAppDetailsSettings(context)
    }

    fun openAppDetailsSettings(context: Context): Boolean {
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(details) }.isSuccess
    }

    /** Mulai foreground service dengan penanganan aman untuk pembatasan BG FGS Android 12+. */
    fun startMonitorSafely(context: Context, reason: String = "watchdog"): Boolean {
        return try {
            ContextCompat.startForegroundService(context, Intent(context, LiveMonitorService::class.java))
            true
        } catch (t: Throwable) {
            android.util.Log.w("LiveMonitorWatchdog", "Gagal startForegroundService ($reason): ${t.message}")
            false
        }
    }

    fun scheduleWatchdog(context: Context) {
        val req = PeriodicWorkRequestBuilder<LiveWatchdogWorker>(15, TimeUnit.MINUTES)
            .addTag(WATCHDOG_WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WATCHDOG_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            req,
        )
    }

    fun cancelWatchdog(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WATCHDOG_WORK_NAME)
        cancelAlarmRevive(context)
    }

    /** Jadwalkan alarm ringan (allow-while-idle, tanpa butuh izin exact alarm) untuk membangunkan receiver bila service dihentikan paksa. */
    fun scheduleAlarmRevive(context: Context, delayMs: Long = 5 * 60_000L) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = revivePendingIntent(context)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(15_000L)
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
    }

    fun cancelAlarmRevive(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(revivePendingIntent(context)) }
    }

    private fun revivePendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, BootReceiver::class.java).setAction(ACTION_WATCHDOG_ALARM)
        return PendingIntent.getBroadcast(
            context,
            901,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    const val ACTION_REVIVE_ALARM = ACTION_WATCHDOG_ALARM
}

/** Worker periodik setiap 15 menit untuk memastikan LiveMonitorService aktif ketika monitorWanted menyala. */
class LiveWatchdogWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as? RaApp)?.container ?: return Result.success()
        val wanted = runCatching { container.settings.monitorWanted.first() }.getOrDefault(false)
        if (wanted && !LiveMonitorService.isServiceRunning()) {
            MonitorSurvivalHelper.startMonitorSafely(applicationContext, reason = "workmanager-watchdog")
        }
        return Result.success()
    }
}
