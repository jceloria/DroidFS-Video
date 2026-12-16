package sushi.hardcore.droidfs

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the process alive, the CPU awake and Wi-Fi at full power while LibVLC streams
 * to a cast device, so playback continues when the screen is off.
 */
class CastingService : Service() {
    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val EXTRA_DEVICE_NAME = "deviceName"
        private const val NOTIFICATION_CHANNEL_ID = "Casting"
        private const val NOTIFICATION_ID = 0x4341
        private const val LOCK_TAG = "DroidFS:Casting"

        /**
         * Called on the main thread when the user taps "Stop casting" in the notification.
         */
        var onStopRequested: (() -> Unit)? = null

        fun start(context: Context, deviceName: String) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CastingService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_DEVICE_NAME, deviceName)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CastingService::class.java))
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val listener = onStopRequested
            if (listener == null) {
                stopSelf()
            } else {
                listener()
            }
            return START_NOT_STICKY
        }
        val deviceName = intent?.getStringExtra(EXTRA_DEVICE_NAME) ?: ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManagerCompat.from(this).createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    getString(R.string.cast_notification_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.casting_to, deviceName))
            .setContentText(getString(R.string.cast_notification_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(NotificationCompat.Action(
                R.drawable.icon_close,
                getString(R.string.cast_stop),
                PendingIntent.getService(
                    this,
                    0,
                    Intent(this, CastingService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE
                )
            ))
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE))
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, builder.build(), if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        })
        acquireLocks()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF
    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG)
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
        if (wifiLock == null) {
            wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, LOCK_TAG)
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
    }

    override fun onDestroy() {
        wakeLock?.release()
        wakeLock = null
        wifiLock?.release()
        wifiLock = null
        super.onDestroy()
    }
}
