package com.mma.motionamp

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

class MmaApplication : Application() {

    companion object {
        const val EVM_CHANNEL_ID = "mma_evm_processing_channel"
    }

    override fun onCreate() {
        super.onCreate()
        createProcessingNotificationChannel()
    }

    private fun createProcessingNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            EVM_CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}
