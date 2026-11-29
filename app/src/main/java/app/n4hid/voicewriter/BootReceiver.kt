package app.n4hid.voicewriter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/**
 * Brings the floating mic button back after the phone restarts, if the user had it on.
 * It never starts the microphone by itself: recording only begins when the user taps the mic.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!FloatingService.isWanted(context)) return
        if (!Settings.canDrawOverlays(context)) return
        // Android 14+ does not allow a microphone service to start from boot, so ask for one tap instead.
        if (Build.VERSION.SDK_INT >= 34) {
            notifyTapToStart(context)
            return
        }
        try {
            val start = Intent(context, FloatingService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(start) else context.startService(start)
        } catch (e: Exception) {
            notifyTapToStart(context)
        }
    }

    companion object {
        fun notifyTapToStart(context: Context) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (Build.VERSION.SDK_INT >= 26) {
                    nm.createNotificationChannel(NotificationChannel("n4hid_boot", "ভাসমান মাইক ফিরিয়ে আনা", NotificationManager.IMPORTANCE_DEFAULT))
                }
                val open = Intent(context, MainActivity::class.java).putExtra("start_floating", true)
                val pending = PendingIntent.getActivity(context, 7, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, "n4hid_boot") else Notification.Builder(context)
                @Suppress("DEPRECATION")
                val notification = builder
                    .setContentTitle("ভাসমান মাইক চালু করুন")
                    .setContentText("এখানে ট্যাপ করলে ভাসমান মাইক আবার চালু হবে")
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .build()
                nm.notify(7, notification)
            } catch (e: Exception) {
                // no notification permission: nothing more we can do
            }
        }
    }
}
