package io.github.barista9409.keijiban

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import io.github.barista9409.keijiban.update.AppUpdater
import io.github.barista9409.keijiban.work.Refresher

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        io.github.barista9409.keijiban.debug.DebugLog.init(this)
        // ウィジェットの HTML は、画面に出さない WebView でページ全体を描く。
        // 見えている所しか描かない省メモリの動きを止める（WebView を作る前に呼ぶ必要がある）
        android.webkit.WebView.enableSlowWholeDocumentDraw()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(AppUpdater.CHANNEL_ID, "アプリのアップデート", NotificationManager.IMPORTANCE_DEFAULT),
        )
        Refresher.schedule(this)
        io.github.barista9409.keijiban.work.WidgetRedraw.schedule(this)
        AppUpdater.schedule(this)
    }
}
