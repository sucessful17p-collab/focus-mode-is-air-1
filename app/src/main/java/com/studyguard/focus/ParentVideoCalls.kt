package com.studyguard.focus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

object ParentVideoCalls {
    const val EXTRA_CALL_ID = "com.studyguard.focus.PARENT_CALL_ID"
    private const val CHANNEL = "parent_video_calls"
    private const val NOTIFICATION = 4821

    fun notifyRequest(context: Context, id: String?) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        context.getSharedPreferences("parent_control", Context.MODE_PRIVATE).edit().putString("pending_call_id", id).apply()
        if (id == null) { manager.cancel(NOTIFICATION); return }
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "Parent video calls", NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(context, MainActivity::class.java).putExtra(EXTRA_CALL_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(context, 4821, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL) else Notification.Builder(context)
        try {
            manager.notify(NOTIFICATION, builder.setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle("Parent video call requested").setContentText("Tap to join or decline.")
                .setContentIntent(pending).setOnlyAlertOnce(true).setAutoCancel(true).build())
        } catch (_: SecurityException) { }
    }
}
