package com.example.callscheduler.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.callscheduler.data.local.datastore.AiSettingsDataStore
import com.example.callscheduler.ui.MainActivity

class MonitoringBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = AiSettingsDataStore(context)
        if (!settings.isMonitoringEnabled()) return
        if (com.example.callscheduler.ReviewRules.mayStartMonitoringAtBoot(
                true, settings.getCurrentApiKey().isNotBlank(), Build.VERSION.SDK_INT, context.applicationInfo.targetSdkVersion
            ) && runCatching {
                ContextCompat.startForegroundService(context, Intent(context, CallMonitoringForegroundService::class.java))
            }.isSuccess
        ) return

        postResumeNotification(context)
    }
}

internal fun postResumeNotification(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = "monitoring_boot_resume"
        manager.createNotificationChannel(NotificationChannel(channel, "통화 감시 다시 켜기", NotificationManager.IMPORTANCE_DEFAULT))
        if (!manager.areNotificationsEnabled()) return
        val openApp = PendingIntent.getActivity(context, 9002, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        runCatching {
            manager.notify(9002, NotificationCompat.Builder(context, channel)
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle("통화 감시를 다시 켜려면 누르세요")
                .setContentText("앱에서 Gemini 키와 녹음 접근 권한을 확인할 수 있어요.")
                .setContentIntent(openApp).setAutoCancel(true).build())
        }
    }
