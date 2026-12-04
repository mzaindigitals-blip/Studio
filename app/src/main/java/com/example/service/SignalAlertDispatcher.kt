package com.example.service

import android.content.Context
import android.os.PowerManager
import com.example.data.ConfigPreferencesStore
import com.example.data.SoundAlertPlayer
import com.example.model.ConnectionMode
import com.example.model.CustomFirebaseConfig
import com.example.model.SignalStatus
import com.example.model.TradingSignal
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

data class SignalAlertDelta(
    val newlyArrived: List<TradingSignal> = emptyList(),
    val statusChanged: List<TradingSignal> = emptyList(),
    val seededBaseline: Boolean = false
)

object SignalAlertDispatcher {
    private val stateMutex = Mutex()
    private val backgroundSoundPlayer by lazy { SoundAlertPlayer() }
    private const val MAX_AGE_MS = 24L * 3600_000L

    fun buildConfigKey(mode: ConnectionMode, config: CustomFirebaseConfig, authUserId: String? = null): String {
        return "${mode.name}:${config.databaseURL.trim()}:${config.projectId.trim()}:${authUserId.orEmpty()}"
    }

    suspend fun evaluateAndDispatch(
        context: Context?,
        prefsStore: ConfigPreferencesStore,
        configKey: String,
        signals: List<TradingSignal>,
        canReceiveSignals: Boolean,
        mutedPairs: Set<String>,
        isSoundMuted: Boolean,
        postSystemNotifications: Boolean
    ): SignalAlertDelta {
        val validSignals = signals.filter { it.id.isNotBlank() && it.isMeaningfulSignal() }
        if (validSignals.isEmpty()) {
            return SignalAlertDelta()
        }

        val delta = stateMutex.withLock {
            val prefs = prefsStore.readSnapshot()
            val storedKey = prefs.notifiedSignalsStateKey
            val storedMap = prefs.notifiedSignalStatuses

            if (storedKey != configKey || storedMap.isEmpty()) {
                val baseline = validSignals.take(45).associate { it.id to it.parsedStatus.name }
                prefsStore.commitNotifiedStates(configKey, baseline)
                return@withLock SignalAlertDelta(seededBaseline = true)
            }

            val updatedMap = storedMap.toMutableMap()
            var mapMutated = false
            val newlyArrived = mutableListOf<TradingSignal>()
            val statusChanged = mutableListOf<TradingSignal>()
            val now = System.currentTimeMillis()

            validSignals.forEach { sig ->
                val prevRaw = updatedMap[sig.id]
                val prevStatus = prevRaw?.let { SignalStatus.fromRaw(it) }
                val currentStatus = sig.parsedStatus
                val symUpper = sig.symbol.trim().uppercase(Locale.US)
                val isAllowedPair = symUpper !in mutedPairs
                val ts = sig.effectiveTimestampMillis()
                val isFresh = ts <= 0L || (now - ts) <= MAX_AGE_MS

                if (prevStatus == null) {
                    updatedMap[sig.id] = currentStatus.name
                    mapMutated = true
                    if (canReceiveSignals && isAllowedPair && isFresh) {
                        newlyArrived.add(sig)
                    }
                } else if (prevStatus != currentStatus) {
                    updatedMap[sig.id] = currentStatus.name
                    mapMutated = true
                    if (currentStatus != SignalStatus.ACTIVE && canReceiveSignals && isAllowedPair && isFresh) {
                        statusChanged.add(sig)
                    }
                }
            }

            if (mapMutated) {
                prefsStore.commitNotifiedStates(configKey, updatedMap)
            }

            SignalAlertDelta(
                newlyArrived = newlyArrived,
                statusChanged = statusChanged
            )
        }

        if (postSystemNotifications && context != null &&
            (delta.newlyArrived.isNotEmpty() || delta.statusChanged.isNotEmpty())
        ) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DigitalVertex:AlertDispatch")?.apply {
                    setReferenceCounted(false)
                    acquire(6_000L)
                }
            }.getOrNull()

            try {
                delta.newlyArrived.forEach { sig ->
                    SignalNotificationHelper.showNewSignalNotification(context, sig, isSoundMuted)
                }
                delta.statusChanged.forEach { sig ->
                    SignalNotificationHelper.showStatusUpdateNotification(context, sig, sig.parsedStatus, isSoundMuted)
                }
                // Fallback audible chime ONLY if OEM/system stripped notification channel audio while ringer is normal
                if (!isSoundMuted &&
                    !SignalNotificationHelper.isChannelSoundActive(context) &&
                    SignalNotificationHelper.isRingerNormal(context)
                ) {
                    backgroundSoundPlayer.playSignalAlert()
                }
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
            }
        }

        return delta
    }
}
