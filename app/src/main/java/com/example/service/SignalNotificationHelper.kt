package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.model.SignalSide
import com.example.model.SignalStatus
import com.example.model.TradingSignal
import com.example.model.formatPnlPercent
import com.example.model.formatPrice

data class NotificationDiagnostics(
    val hasPermission: Boolean = true,
    val areNotificationsEnabled: Boolean = true,
    val isSignalChannelBlocked: Boolean = false,
    val isChannelSoundMuted: Boolean = false,
    val isRingerNormal: Boolean = true,
    val isIgnoringBatteryOptimizations: Boolean = false
) {
    val hasAnyBlocker: Boolean
        get() = !hasPermission ||
            !areNotificationsEnabled ||
            isSignalChannelBlocked ||
            isChannelSoundMuted ||
            !isIgnoringBatteryOptimizations
}

object SignalNotificationHelper {
    const val CHANNEL_MONITOR = "digital_vertex_monitor"
    const val CHANNEL_SIGNALS = "digital_vertex_signals_v2"
    const val CHANNEL_SIGNALS_MUTED = "digital_vertex_signals_muted_v2"
    const val MONITOR_NOTIFICATION_ID = 1001
    private const val TEST_NOTIFICATION_ID = 1999

    private fun customAlertSoundUri(context: Context): Uri {
        return Uri.parse("android.resource://${context.packageName}/${R.raw.dvx_signal_alert}")
    }

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val monitorChannel = NotificationChannel(
            CHANNEL_MONITOR,
            "Live Signal Monitor",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Digital Vertex connected to receive real-time signals in background."
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }

        val soundUri = customAlertSoundUri(context)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val signalChannel = NotificationChannel(
            CHANNEL_SIGNALS,
            "Trading Signal Alerts (Sound)",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "High-priority sound & popup alerts when a new BUY/SELL signal or TP/SL hit arrives."
            enableLights(true)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 220L, 90L, 260L)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(soundUri, audioAttributes)
        }

        val mutedChannel = NotificationChannel(
            CHANNEL_SIGNALS_MUTED,
            "Trading Signal Alerts (Silent)",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Silent signal notifications when in-app alerts are muted."
            setSound(null, null)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        manager.createNotificationChannel(monitorChannel)
        manager.createNotificationChannel(signalChannel)
        manager.createNotificationChannel(mutedChannel)
    }

    fun buildMonitorNotification(context: Context, statusText: String): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, CHANNEL_MONITOR)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle("Digital Vertex · Live Monitor")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(createLaunchIntent(context))
            .build()
    }

    fun showNewSignalNotification(
        context: Context,
        signal: TradingSignal,
        isSoundMuted: Boolean = false
    ) {
        if (!hasNotificationPermission(context)) return

        ensureChannels(context)
        val isBuy = signal.parsedSide == SignalSide.BUY
        val sideBadge = if (isBuy) "BUY" else "SELL"
        val title = "$sideBadge ${signal.symbol} (${signal.timeframe}) · ${signal.strategy}"
        val tp3Text = if (signal.tp3 > 0.0) " | TP3 ${formatPrice(signal.tp3, signal.symbol)}" else ""
        val body = "Entry ${formatPrice(signal.entry, signal.symbol)} | " +
            "SL ${formatPrice(signal.sl, signal.symbol)} | " +
            "TP1 ${formatPrice(signal.tp1, signal.symbol)} | " +
            "TP2 ${formatPrice(signal.tp2, signal.symbol)}$tp3Text | R:R ${signal.rr}"

        val channelId = if (isSoundMuted) CHANNEL_SIGNALS_MUTED else CHANNEL_SIGNALS
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (isSoundMuted) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
            .setDefaults(if (isSoundMuted) 0 else NotificationCompat.DEFAULT_LIGHTS)
            .setAutoCancel(true)
            .setSilent(isSoundMuted)
            .setContentIntent(createLaunchIntent(context))

        if (!isSoundMuted && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setSound(customAlertSoundUri(context))
            builder.setVibrate(longArrayOf(0L, 220L, 90L, 260L))
        }

        val notifId = (signal.id.hashCode() and 0x7FFFFFFF).coerceAtLeast(2000)
        NotificationManagerCompat.from(context).notify(notifId, builder.build())
    }

    fun showStatusUpdateNotification(
        context: Context,
        signal: TradingSignal,
        newStatus: SignalStatus,
        isSoundMuted: Boolean = false
    ) {
        if (!hasNotificationPermission(context)) return

        ensureChannels(context)
        val sideBadge = if (signal.parsedSide == SignalSide.BUY) "BUY" else "SELL"
        val effectivePnl = if (signal.pnlPercent != 0.0 || newStatus == SignalStatus.CLOSED) {
            signal.pnlPercent
        } else {
            signal.calculatePnlForStatus(newStatus)
        }
        val title = when (newStatus) {
            SignalStatus.TP1_HIT -> "TP1 HIT · ${signal.symbol} ($sideBadge)"
            SignalStatus.TP2_HIT -> "TP2 HIT · ${signal.symbol} ($sideBadge)"
            SignalStatus.SL_HIT -> "SL HIT · ${signal.symbol} ($sideBadge)"
            SignalStatus.CLOSED -> "CLOSED · ${signal.symbol} ($sideBadge)"
            SignalStatus.ACTIVE -> "ACTIVE · ${signal.symbol} ($sideBadge)"
        }
        val body = "Result: ${formatPnlPercent(effectivePnl)} | Entry ${formatPrice(signal.entry, signal.symbol)} | ${signal.strategy}"

        val channelId = if (isSoundMuted) CHANNEL_SIGNALS_MUTED else CHANNEL_SIGNALS
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (isSoundMuted) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
            .setDefaults(if (isSoundMuted) 0 else NotificationCompat.DEFAULT_LIGHTS)
            .setAutoCancel(true)
            .setSilent(isSoundMuted)
            .setContentIntent(createLaunchIntent(context))

        if (!isSoundMuted && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setSound(customAlertSoundUri(context))
            builder.setVibrate(longArrayOf(0L, 220L, 90L, 260L))
        }

        val notifId = (("${signal.id}_${newStatus.name}").hashCode() and 0x7FFFFFFF).coerceAtLeast(3000)
        NotificationManagerCompat.from(context).notify(notifId, builder.build())
    }

    fun showTestAlertNotification(context: Context, isSoundMuted: Boolean) {
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)
        val channelId = if (isSoundMuted) CHANNEL_SIGNALS_MUTED else CHANNEL_SIGNALS
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle("Digital Vertex · Alert Test")
            .setContentText("Background sound & popup alerts are working on this phone.")
            .setPriority(if (isSoundMuted) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setSilent(isSoundMuted)
            .setContentIntent(createLaunchIntent(context))

        if (!isSoundMuted && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setSound(customAlertSoundUri(context))
        }

        NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, builder.build())
    }

    fun isChannelSoundActive(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        ensureChannels(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = manager.getNotificationChannel(CHANNEL_SIGNALS) ?: return true
        return channel.importance >= NotificationManager.IMPORTANCE_HIGH && channel.sound != null
    }

    fun isRingerNormal(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        return am.ringerMode == AudioManager.RINGER_MODE_NORMAL
    }

    fun inspectDiagnostics(context: Context): NotificationDiagnostics {
        ensureChannels(context)
        val hasPerm = hasNotificationPermission(context)
        val areEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        var blocked = false
        var soundMuted = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = manager.getNotificationChannel(CHANNEL_SIGNALS)
            if (ch != null) {
                blocked = ch.importance == NotificationManager.IMPORTANCE_NONE
                soundMuted = ch.importance < NotificationManager.IMPORTANCE_DEFAULT || ch.sound == null
            }
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false

        return NotificationDiagnostics(
            hasNotificationPermission(context),
            areEnabled,
            blocked,
            soundMuted,
            isRingerNormal(context),
            ignoringBattery
        ).copy(hasPermission = hasPerm)
    }

    fun openNotificationSettings(context: Context) {
        ensureChannels(context)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_SIGNALS)
            }
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        runCatching { context.startActivity(intent) }.onFailure {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    fun openBatteryOptimizationSettings(context: Context) {
        val appInfoIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(appInfoIntent) }.onFailure {
            val batteryListIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(batteryListIntent) }
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun createLaunchIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
