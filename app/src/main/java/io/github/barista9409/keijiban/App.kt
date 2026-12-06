package io.github.barista9409.keijiban

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import io.github.barista9409.keijiban.update.AppUpdater
import io.github.barista9409.keijiban.work.Refresher

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(AppUpdater.CHANNEL_ID, "アプリのアップデート", NotificationManager.IMPORTANCE_DEFAULT),
        )
        Refresher.schedule(this)
        AppUpdater.schedule(this)
    }
}
