package com.studyguard.focus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.app.KeyguardManager
import android.os.PowerManager
import android.content.pm.PackageManager

object ParentVideoCalls {
    const val EXTRA_CALL_ID = "com.studyguard.focus.PARENT_CALL_ID"
    const val EXTRA_DECLINE = "com.studyguard.focus.PARENT_CALL_DECLINE"
    const val EXTRA_AUTO = "com.studyguard.focus.PARENT_CALL_AUTO"
    private const val CHANNEL = "parent_video_calls_ringing_v2"
    private const val NOTIFICATION = 4821

    fun canAutoAnswer(context: Context): Boolean {
        val prefs = context.getSharedPreferences("parent_control", Context.MODE_PRIVATE)
        val lock = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return prefs.getBoolean("enabled", false) && prefs.getBoolean("auto_answer", false) &&
            !lock.isKeyguardLocked && power.isInteractive &&
            context.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    /** Attempt once per call. The normal notification remains available if Android blocks the launch. */
    fun tryAutoAnswer(context: Context, id: String?) {
        if (id == null || !canAutoAnswer(context)) return
        val prefs = context.getSharedPreferences("parent_control", Context.MODE_PRIVATE)
        if (prefs.getString("auto_attempted_call", null) == id) return
        prefs.edit().putString("auto_attempted_call", id).apply()
        try {
            context.startActivity(Intent(context, MainActivity::class.java).putExtra(EXTRA_CALL_ID, id)
                .putExtra(EXTRA_AUTO, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } catch (_: Exception) { }
    }

    fun notifyRequest(context: Context, id: String?) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val prefs = context.getSharedPreferences("parent_control", Context.MODE_PRIVATE)
        prefs.edit().putString("pending_call_id", id).apply()
        if (id == null) { prefs.edit().remove("ringed_call_id").remove("auto_attempted_call").apply(); manager.cancel(NOTIFICATION); return }
        if (prefs.getString("ringed_call_id", null) == id) return
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        if (Build.VERSION.SDK_INT >= 24 && !manager.areNotificationsEnabled()) return
        val ringtone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Parent video call ringing", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Rings for an incoming paired parent video call."
                enableVibration(true)
                setSound(ringtone, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            }
            manager.createNotificationChannel(channel)
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
        }
        val open = Intent(context, MainActivity::class.java).putExtra(EXTRA_CALL_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, 4821, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val decline = PendingIntent.getActivity(context, 4822, Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_CALL_ID, id).putExtra(EXTRA_DECLINE, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
        try {
            builder.setSmallIcon(android.R.drawable.ic_menu_call).setCategory(Notification.CATEGORY_CALL)
                .setPriority(Notification.PRIORITY_HIGH).setContentTitle("Incoming parent video call")
                .setContentText("Tap to answer or decline.").setContentIntent(pending)
                .addAction(android.R.drawable.ic_menu_call, "View call", pending)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Decline", decline)
                .setAutoCancel(true)
            if (Build.VERSION.SDK_INT >= 26) builder.setTimeoutAfter(45_000)
            else builder.setSound(ringtone).setVibrate(longArrayOf(0, 700, 500, 700))
            val notification = builder.build().apply { if (Build.VERSION.SDK_INT >= 26) flags = flags or Notification.FLAG_INSISTENT }
            manager.notify(NOTIFICATION, notification)
            prefs.edit().putString("ringed_call_id", id).apply()
        } catch (_: SecurityException) { }
    }
}
