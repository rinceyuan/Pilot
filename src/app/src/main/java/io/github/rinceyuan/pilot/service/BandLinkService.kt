package io.github.rinceyuan.pilot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.rinceyuan.pilot.MainActivity
import io.github.rinceyuan.pilot.PilotApplication
import io.github.rinceyuan.pilot.R
import io.github.rinceyuan.pilot.data.TokenStore

/**
 * Keeps Pilot's process (and with it the process-wide MainViewModel that owns the band link) alive while 手环联动
 * is on, so the band keeps working after the activity is swiped away, and brings it back after a reboot or a
 * system kill (START_STICKY).
 */
class BandLinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startPending = false
        // Always answer startForegroundService() with startForeground(), even when about to stop.
        val foreground = runCatching { goForeground() }
            .onFailure { Log.w(TAG, "startForeground failed", it) }
            .isSuccess
        if (!foreground || !TokenStore(applicationContext).wearBridgeEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Creates the view model (and its band link) when nothing else has, e.g. after a reboot.
        (application as PilotApplication).mainViewModel(fromBackground = true)
        return START_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        // The 1.0.5 channel showed a permanent notification; its importance cannot be changed once created.
        runCatching { nm.deleteNotificationChannel(OLD_CHANNEL_ID) }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            // Android raises a foreground service's channel to LOW unless the user turned it down, so the app
            // cannot hide this itself; 手环联动 offers to open this channel's settings (openNotificationSettings).
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "手环联动（后台连接）", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "保持与小米手环的连接；关闭此类通知不影响连接"
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("手环联动运行中")
            .setContentText("Pilot 保持与手环的连接")
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "BandLinkService"
        private const val OLD_CHANNEL_ID = "band_link"
        private const val CHANNEL_ID = "band_link_silent"
        private const val NOTIFICATION_ID = 4711

        /** Starts the service; refused (and ignored) while Pilot may not start a foreground service. */
        /** A startForegroundService() not yet answered by onStartCommand (see [stop]). */
        @Volatile private var startPending = false

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, BandLinkService::class.java))
                startPending = true
            }.onFailure { Log.w(TAG, "start refused", it) }
        }

        fun stop(context: Context) {
            // Stopped before its onStartCommand ran, the service never calls startForeground and the system kills
            // the app (quick 手环联动 on/off). Left alone it starts, sees the link turned off and stops itself.
            if (startPending) return
            context.stopService(Intent(context, BandLinkService::class.java))
        }

        /** The user turned this service's notification off (the service keeps running without it). */
        fun isNotificationHidden(context: Context): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            if (!nm.areNotificationsEnabled()) return true
            return nm.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        }

        /** Opens the system settings of this notification's channel, where the user can turn it off. */
        fun openNotificationSettings(context: Context) {
            val channel = Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CHANNEL_ID)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(channel) }.onFailure {
                runCatching {
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }
}

/** Restarts the band link after a reboot or an app update when 手环联动 is on. */
class BandLinkBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (TokenStore(context.applicationContext).wearBridgeEnabled) BandLinkService.start(context)
    }
}
