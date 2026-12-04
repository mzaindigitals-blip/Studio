package com.example.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import com.example.data.ConfigPreferencesStore
import com.example.data.CustomFirebaseRepository
import com.example.model.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Lightweight 100% free background listener service using remoteMessaging FGS type
 * (avoids Android 15's 6-hour dataSync limit), NetworkCallback auto-reconnect,
 * persistent DataStore signal tracking, and AlarmManager + JobScheduler watchdog
 * recovery after Clear All or Doze sleep.
 */
class SignalMonitorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var restHeartbeatJob: Job? = null
    private val networkGeneration = MutableStateFlow(0L)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var isSoundMuted: Boolean = false
    @Volatile
    private var currentMutedPairs: Set<String> = emptySet()
    @Volatile
    private var canReceiveSignals: Boolean = true
    @Volatile
    private var currentConfigKey: String = ""
    @Volatile
    private var alertsEnabledSnapshot: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        registerNetworkWatcher()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            MonitorWatchdogReceiver.cancelWatchdog(applicationContext)
            SignalSyncJobService.cancelScheduled(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        SignalNotificationHelper.ensureChannels(this)
        val notification = SignalNotificationHelper.buildMonitorNotification(
            context = this,
            statusText = "24/7 live signal & sound alerts active · By Muhammad Zain"
        )
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            SignalNotificationHelper.MONITOR_NOTIFICATION_ID,
            notification,
            serviceType
        )

        SignalSyncJobService.schedulePeriodic(applicationContext)
        MonitorWatchdogReceiver.scheduleNextWatchdog(applicationContext)
        startMonitoring()
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w("SignalMonitorService", "OS foreground timeout reached ($fgsType); scheduling watchdog & stopping cleanly")
        if (alertsEnabledSnapshot) {
            MonitorWatchdogReceiver.scheduleNextWatchdog(applicationContext, delayMillis = 3_000L)
            SignalSyncJobService.schedulePeriodic(applicationContext)
        }
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (alertsEnabledSnapshot) {
            MonitorWatchdogReceiver.scheduleNextWatchdog(applicationContext, delayMillis = 2_000L)
            SignalSyncJobService.schedulePeriodic(applicationContext)
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networkGeneration.value = System.currentTimeMillis()
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(req, callback)
            }
            networkCallback = callback
        }
    }

    private data class MonitorStreamKey(
        val enabled: Boolean,
        val mode: ConnectionMode,
        val databaseUrl: String,
        val projectId: String,
        val apiKey: String,
        val appId: String,
        val ecoModeEnabled: Boolean,
        val networkGen: Long
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startMonitoring() {
        if (monitorJob?.isActive == true) return
        val prefsStore = ConfigPreferencesStore(applicationContext)
        val customRepo = CustomFirebaseRepository(applicationContext)

        monitorJob = serviceScope.launch {
            combine(prefsStore.preferencesFlow, networkGeneration) { prefs, netGen ->
                alertsEnabledSnapshot = prefs.backgroundAlertsEnabled
                isSoundMuted = prefs.isSoundMuted
                currentMutedPairs = prefs.mutedPairs
                canReceiveSignals = prefs.isAccessAllowedNow()
                currentConfigKey = SignalAlertDispatcher.buildConfigKey(
                    prefs.connectionMode,
                    prefs.customConfig
                )
                prefs to MonitorStreamKey(
                    enabled = prefs.backgroundAlertsEnabled,
                    mode = prefs.connectionMode,
                    databaseUrl = prefs.customConfig.databaseURL.trim(),
                    projectId = prefs.customConfig.projectId.trim(),
                    apiKey = prefs.customConfig.apiKey.trim(),
                    appId = prefs.customConfig.appId.trim(),
                    ecoModeEnabled = prefs.ecoModeEnabled,
                    networkGen = netGen
                )
            }
                .distinctUntilChanged { old, new -> old.second == new.second }
                .flatMapLatest { (prefs, streamKey) ->
                    if (!streamKey.enabled) {
                        MonitorWatchdogReceiver.cancelWatchdog(applicationContext)
                        SignalSyncJobService.cancelScheduled(applicationContext)
                        stopSelf()
                        return@flatMapLatest emptyFlow()
                    }

                    when (prefs.connectionMode) {
                        ConnectionMode.CUSTOM_RTDB -> {
                            val url = prefs.customConfig.databaseURL
                            if (url.isBlank()) {
                                emptyFlow()
                            } else if (streamKey.ecoModeEnabled) {
                                customRepo.observeRtdbSignalsEco(
                                    databaseUrl = url,
                                    limit = 20,
                                    pollIntervalMillis = 45_000L,
                                    onConnected = {},
                                    onDisconnected = {}
                                )
                            } else {
                                customRepo.observeRtdbSignals(
                                    databaseUrl = url,
                                    limit = 20,
                                    onConnected = {},
                                    onDisconnected = {}
                                )
                            }
                        }
                        ConnectionMode.CUSTOM_FIRESTORE -> {
                            if (prefs.customConfig.hasFirestoreConfig) {
                                customRepo.observeCustomFirestoreSignals(prefs.customConfig)
                            } else {
                                emptyFlow()
                            }
                        }
                        else -> emptyFlow()
                    }
                }
                .collectLatest { signals ->
                    prefsStore.recordBackgroundSyncHeartbeat()
                    SignalAlertDispatcher.evaluateAndDispatch(
                        context = applicationContext,
                        prefsStore = prefsStore,
                        configKey = currentConfigKey,
                        signals = signals,
                        canReceiveSignals = canReceiveSignals,
                        mutedPairs = currentMutedPairs,
                        isSoundMuted = isSoundMuted,
                        postSystemNotifications = true
                    )
                }
        }.also { job ->
            job.invokeOnCompletion { err ->
                if (err != null && err !is CancellationException) {
                    Log.w("SignalMonitorService", "Monitor stopped: ${err.message}", err)
                }
            }
        }

        if (restHeartbeatJob?.isActive != true) {
            restHeartbeatJob = serviceScope.launch {
                while (isActive) {
                    delay(180_000L)
                    runCatching {
                        val prefs = prefsStore.readSnapshot()
                        if (!prefs.backgroundAlertsEnabled) return@launch
                        if (prefs.connectionMode == ConnectionMode.CUSTOM_RTDB &&
                            prefs.customConfig.hasDatabaseUrl
                        ) {
                            customRepo.fetchRtdbSignalsOnce(
                                databaseUrl = prefs.customConfig.databaseURL,
                                limit = 20,
                                useEtagCache = true
                            ).onSuccess { signals ->
                                prefsStore.recordBackgroundSyncHeartbeat()
                                SignalAlertDispatcher.evaluateAndDispatch(
                                    context = applicationContext,
                                    prefsStore = prefsStore,
                                    configKey = SignalAlertDispatcher.buildConfigKey(
                                        prefs.connectionMode,
                                        prefs.customConfig
                                    ),
                                    signals = signals,
                                    canReceiveSignals = prefs.isAccessAllowedNow(),
                                    mutedPairs = prefs.mutedPairs,
                                    isSoundMuted = prefs.isSoundMuted,
                                    postSystemNotifications = true
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        isRunning = false
        networkCallback?.let { cb ->
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        restHeartbeatJob?.cancel()
        monitorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START = "com.example.action.START_MONITOR"
        private const val ACTION_STOP = "com.example.action.STOP_MONITOR"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, SignalMonitorService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SignalMonitorService::class.java))
        }
    }
}
