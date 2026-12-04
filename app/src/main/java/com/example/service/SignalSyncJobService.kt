package com.example.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.example.data.ConfigPreferencesStore
import com.example.data.CustomFirebaseRepository
import com.example.model.ConnectionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 100% Free Android JobScheduler backup poller (survives "Clear All" task swipe and phone reboots).
 * Performs a tiny ~1KB RTDB REST check every 15 minutes and attempts to revive SignalMonitorService.
 */
class SignalSyncJobService : JobService() {
    private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runningJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        runningJob = jobScope.launch {
            try {
                val appContext = applicationContext
                val prefsStore = ConfigPreferencesStore(appContext)
                val prefs = prefsStore.readSnapshot()
                if (!prefs.backgroundAlertsEnabled) {
                    cancelScheduled(appContext)
                    return@launch
                }

                if (prefs.connectionMode == ConnectionMode.CUSTOM_RTDB && prefs.customConfig.hasDatabaseUrl) {
                    val repo = CustomFirebaseRepository(appContext)
                    val res = repo.fetchRtdbSignalsOnce(prefs.customConfig.databaseURL, limit = 20, useEtagCache = true)
                    res.onSuccess { signals ->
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

                MonitorWatchdogReceiver.scheduleNextWatchdog(appContext)
                if (!SignalMonitorService.isRunning) {
                    MonitorWatchdogReceiver.tryReviveMonitorService(appContext)
                }
            } catch (e: Exception) {
                Log.w("SignalSyncJobService", "Periodic sync failed: ${e.message}")
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        runningJob?.cancel()
        return true
    }

    override fun onDestroy() {
        jobScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 4041

        fun schedulePeriodic(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val existing = scheduler.allPendingJobs.any { it.id == JOB_ID }
            if (existing) return

            val component = ComponentName(context, SignalSyncJobService::class.java)
            val info = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60_000L)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }

        fun cancelScheduled(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            scheduler.cancel(JOB_ID)
        }
    }
}
