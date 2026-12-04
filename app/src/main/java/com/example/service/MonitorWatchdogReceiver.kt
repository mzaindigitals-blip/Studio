package com.example.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.example.data.ConfigPreferencesStore
import com.example.data.CustomFirebaseRepository
import com.example.model.ConnectionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Revives SignalMonitorService and performs a wake-locked REST signal check on:
 * - Phone reboot (BOOT_COMPLETED / QUICKBOOT_POWERON)
 * - App update (MY_PACKAGE_REPLACED)
 * - Recent Apps "Clear All" task removal or periodic Doze watchdog alarm
 */
class MonitorWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DigitalVertex:WatchdogSync")?.apply {
                setReferenceCounted(false)
                acquire(25_000L)
            }
        }.getOrNull()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val prefsStore = ConfigPreferencesStore(appContext)
                val prefs = prefsStore.readSnapshot()
                if (!prefs.backgroundAlertsEnabled) {
                    cancelWatchdog(appContext)
                    SignalSyncJobService.cancelScheduled(appContext)
                    return@launch
                }

                val canMonitorCustom = prefs.connectionMode == ConnectionMode.CUSTOM_RTDB ||
                    prefs.connectionMode == ConnectionMode.CUSTOM_FIRESTORE
                if (!canMonitorCustom) return@launch

                SignalSyncJobService.schedulePeriodic(appContext)
                scheduleNextWatchdog(appContext, delayMillis = WATCHDOG_INTERVAL_MS)

                if (prefs.connectionMode == ConnectionMode.CUSTOM_RTDB && prefs.customConfig.hasDatabaseUrl) {
                    val repo = CustomFirebaseRepository(appContext)
                    repo.fetchRtdbSignalsOnce(prefs.customConfig.databaseURL, limit = 20, useEtagCache = true)
                        .onSuccess { signals ->
                            prefsStore.recordBackgroundSyncHeartbeat()
                            val canReceive = prefs.isAccessAllowedNow()
                            val configKey = SignalAlertDispatcher.buildConfigKey(
                                prefs.connectionMode,
                                prefs.customConfig
                            )
                            SignalAlertDispatcher.evaluateAndDispatch(
                                context = appContext,
                                prefsStore = prefsStore,
                                configKey = configKey,
                                signals = signals,
                                canReceiveSignals = canReceive,
                                mutedPairs = prefs.mutedPairs,
                                isSoundMuted = prefs.isSoundMuted,
                                postSystemNotifications = true
                            )
                        }
                }

                if (!SignalMonitorService.isRunning) {
                    tryReviveMonitorService(appContext)
                }
            } catch (e: Exception) {
                Log.w("MonitorWatchdog", "Watchdog check failed: ${e.message}")
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_WATCHDOG_CHECK = "com.example.action.WATCHDOG_CHECK"
        private const val REQUEST_CODE = 4042
        private const val WATCHDOG_INTERVAL_MS = 3 * 60_000L

        fun tryReviveMonitorService(context: Context) {
            runCatching {
                SignalMonitorService.start(context)
            }.onFailure { err ->
                // On Android 12+ if battery optimization is active and app was swiped away,
                // startForegroundService from background may be deferred while Alarm/Job REST continues safely.
                Log.d("MonitorWatchdog", "FGS start deferred by OS (${err.javaClass.simpleName}); REST watchdog remains active")
            }
        }

        fun scheduleNextWatchdog(context: Context, delayMillis: Long = WATCHDOG_INTERVAL_MS) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = createPendingIntent(context)
            val triggerAt = System.currentTimeMillis() + delayMillis
            runCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }.onFailure {
                runCatching { alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
            }
        }

        fun cancelWatchdog(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            alarmManager.cancel(createPendingIntent(context))
        }

        private fun createPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MonitorWatchdogReceiver::class.java).apply {
                action = ACTION_WATCHDOG_CHECK
            }
            return PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }
    }
}
