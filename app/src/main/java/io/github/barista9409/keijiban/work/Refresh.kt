package io.github.barista9409.keijiban.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.RefreshInterval
import io.github.barista9409.keijiban.data.Sources
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.widget.Widgets
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** 掲示物の自動更新（元のファイル・URL を見て、変わっていたら取り込み直す） */
object Refresher {
    private const val WORK_NAME = "content-refresh"
    private val mutex = Mutex()

    data class Summary(val updated: Int, val failed: Int, val checked: Int)

    /** 全部（または 1 つ）を確認する。変わったものはウィジェットも描き直す */
    suspend fun refreshAll(context: Context, onlyId: String? = null, onlyAuto: Boolean = false): Summary =
        mutex.withLock {
            val store = Store.get(context)
            val targets: List<Item> = store.current().items.filter {
                it.canRefresh && (onlyId == null || it.id == onlyId) && (!onlyAuto || it.autoRefresh)
            }
            var updated = 0
            var failed = 0
            for (item in targets) {
                when (Sources.refresh(context, item)) {
                    Sources.RefreshResult.Updated -> {
                        updated++
                        Widgets.refresh(context, item.id)
                    }
                    is Sources.RefreshResult.Failed -> failed++
                    Sources.RefreshResult.Unchanged -> Unit
                }
            }
            Summary(updated, failed, targets.size)
        }

    /** 設定に合わせて定期実行を組み直す */
    fun schedule(context: Context) {
        val settings = Store.get(context).current().settings
        val wm = WorkManager.getInstance(context)
        if (settings.refreshInterval == RefreshInterval.OFF) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<RefreshWorker>(settings.refreshInterval.minutes, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (settings.refreshWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build(),
            )
            .build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}

class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        Refresher.refreshAll(applicationContext, onlyAuto = true)
        return Result.success()
    }
}

/**
 * ウィジェットの定期的な描き直し（1 時間ごと）。
 * 描画やホームアプリへの受け渡しがうまくいかず表示が崩れても、そのままにならないように
 */
object WidgetRedraw {
    private const val WORK_NAME = "widget-redraw"

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<WidgetRedrawWorker>(1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}

class WidgetRedrawWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        Widgets.redrawLists(applicationContext)
        return Result.success()
    }
}
