package com.phonecloud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build

object Notif {
    private fun build(ctx: Context, text: String): Notification {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val b: Notification.Builder
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("pc", "Phone Cloud", NotificationManager.IMPORTANCE_LOW)
            )
            b = Notification.Builder(ctx, "pc")
        } else {
            b = Notification.Builder(ctx)
        }
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return b.setContentTitle("Phone Cloud")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    fun startFg(s: Service, text: String) {
        val n = build(s, text)
        if (Build.VERSION.SDK_INT >= 29) {
            s.startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            s.startForeground(1, n)
        }
    }
}
