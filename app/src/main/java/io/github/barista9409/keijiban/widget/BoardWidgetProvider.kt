package io.github.barista9409.keijiban.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import io.github.barista9409.keijiban.R
import io.github.barista9409.keijiban.data.Align
import io.github.barista9409.keijiban.data.DocType
import io.github.barista9409.keijiban.data.FitMode
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.data.WidgetConfig
import io.github.barista9409.keijiban.render.DocRenderer
import io.github.barista9409.keijiban.render.HtmlRenderer
import io.github.barista9409.keijiban.ui.ConfigureActivity
import io.github.barista9409.keijiban.ui.viewer.ViewerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class BoardWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        Widgets.renderAsync(context, ids, goAsync())
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle) {
        // サイズが変わったら、その大きさで描き直す
        Widgets.renderAsync(context, intArrayOf(id), goAsync())
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        Store.get(context).removeWidgets(ids)
        ids.forEach { StripStore.delete(context, it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_PINNED -> {
                // アプリから「ホーム画面に置く」で置かれたウィジェットに、掲示物を割り当てる
                val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
                if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID && itemId != null) {
                    Store.get(context).upsertWidget(WidgetConfig(widgetId = widgetId, itemId = itemId))
                    Widgets.renderAsync(context, intArrayOf(widgetId), goAsync())
                }
            }
            ACTION_HTML_OP -> {
                // ◀ ▶：タブを切り替えて描き直す（ビューアを開いたときも同じ状態になる）
                val itemId = intent.getStringExtra(EXTRA_ITEM_ID) ?: return
                val inputs = intent.getIntArrayExtra(EXTRA_INPUTS) ?: return
                Store.get(context).updateItem(itemId) { it.copy(viewState = HtmlRenderer.modifyState(it.viewState, inputs, null)) }
                val ids = Widgets.idsShowing(context, itemId)
                Widgets.renderAsync(context, ids, goAsync())
            }
            ACTION_HTML_TAP -> {
                // 帯の升目をタップした：ページの中のその場所を押して描き直す
                val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                val strip = intent.getIntExtra(EXTRA_STRIP, -1)
                val col = intent.getIntExtra(EXTRA_COL, -1)
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID || strip < 0 || col < 0) return
                Widgets.tapAsync(context, widgetId, strip, col, goAsync())
            }
            else -> super.onReceive(context, intent)
        }
    }

    companion object {
        const val ACTION_PINNED = "io.github.barista9409.keijiban.action.PINNED"
        const val EXTRA_ITEM_ID = "itemId"
        const val ACTION_HTML_OP = "io.github.barista9409.keijiban.action.HTML_OP"
        const val EXTRA_INPUTS = "inputs"
        const val ACTION_HTML_TAP = "io.github.barista9409.keijiban.action.HTML_TAP"
        const val EXTRA_STRIP = "strip"
        const val EXTRA_COL = "col"
    }
}

/** ウィジェットの描画 */
object Widgets {
    private const val TAG = "Widgets"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    /** 帯 1 本の升目の数（横）。widget_strip.xml の strip_cell_0〜7 と合わせる */
    const val STRIP_COLS = 8

    fun allIds(context: Context): IntArray =
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, BoardWidgetProvider::class.java))

    fun idsShowing(context: Context, itemId: String): IntArray {
        val state = Store.get(context).current()
        return allIds(context).filter { state.widget(it)?.itemId == itemId }.toIntArray()
    }

    /** 全部、または指定した掲示物を貼っているウィジェットを描き直す */
    fun refresh(context: Context, itemId: String? = null) {
        val ids = if (itemId == null) allIds(context) else idsShowing(context, itemId)
        if (ids.isNotEmpty()) renderAsync(context, ids, null)
    }

    fun renderAsync(context: Context, ids: IntArray, pending: android.content.BroadcastReceiver.PendingResult?) {
        val app = context.applicationContext
        scope.launch {
            try {
                mutex.withLock { ids.forEach { renderNow(app, it, Scroll.ANCHOR) } }
            } finally {
                pending?.finish()
            }
        }
    }

    suspend fun render(context: Context, widgetId: Int) = withContext(Dispatchers.Default) {
        mutex.withLock { renderNow(context, widgetId, Scroll.ANCHOR) }
    }

    /** HTML のリストをどこへスクロールするか */
    private enum class Scroll {
        /** ビューアで最後に見ていた所（「最後に見ていた所から」がオフなら先頭） */
        ANCHOR,
        /** 今の位置のまま */
        KEEP,
    }

    /** 帯の升目のタップ：ページのその場所を押し、状態が変わったら描き直す */
    fun tapAsync(context: Context, widgetId: Int, strip: Int, col: Int, pending: android.content.BroadcastReceiver.PendingResult?) {
        val app = context.applicationContext
        scope.launch {
            try {
                mutex.withLock {
                    val store = Store.get(app)
                    val config = store.current().widget(widgetId) ?: return@withLock
                    val item = store.current().item(config.itemId) ?: return@withLock
                    val meta = StripStore.meta(app, widgetId) ?: return@withLock
                    if (item.type != DocType.HTML || meta.itemId != item.id || meta.fileName != item.fileName) return@withLock
                    val cellW = meta.width.toFloat() / STRIP_COLS
                    val tap = HtmlRenderer.Tap(
                        x = (col + 0.5f) * cellW * meta.cssPerPx,
                        y = (strip + 0.5f) * meta.stripH * meta.cssPerPx,
                        cellW = cellW * meta.cssPerPx,
                        cellH = meta.stripH * meta.cssPerPx,
                    )
                    val result = renderHtml(app, widgetId, config, item, Scroll.KEEP, tap) ?: return@withLock
                    val next = result.newState
                    if (next != null && next != item.viewState) {
                        store.updateItem(item.id) { it.copy(viewState = next) }
                        // 同じ掲示物を貼っているほかのウィジェットも新しい状態で描く
                        idsShowing(app, item.id).filter { it != widgetId }.forEach { renderNow(app, it, Scroll.KEEP) }
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "tap failed", e)
            } finally {
                pending?.finish()
            }
        }
    }

    private suspend fun renderNow(context: Context, widgetId: Int, scroll: Scroll) {
        val manager = AppWidgetManager.getInstance(context)
        val state = Store.get(context).current()
        val config = state.widget(widgetId)
        val item = state.item(config?.itemId)
        if (config == null || item == null) {
            manager.updateAppWidget(widgetId, messageViews(context, widgetId, null))
            return
        }
        try {
            if (item.type == DocType.HTML) renderHtml(context, widgetId, config, item, scroll, null)
            else renderDocument(context, widgetId, config, item)
        } catch (e: Throwable) {
            Log.w(TAG, "render failed", e)
            showFailure(context, widgetId, item)
        }
    }

    /** 掲示物がない・描けなかったときの表示 */
    private fun messageViews(context: Context, widgetId: Int, text: String?): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_board)
        v.setViewVisibility(R.id.widget_empty, View.VISIBLE)
        if (text != null) v.setTextViewText(R.id.widget_empty, text)
        v.setOnClickPendingIntent(R.id.widget_content, configureIntent(context, widgetId))
        return v
    }

    /** 描けなかったとき：前に描けた絵を残す（初めてのときだけ案内を出す） */
    private fun showFailure(context: Context, widgetId: Int, item: Item) {
        if (prefs(context).getString("ok_$widgetId", null) == item.id) return
        AppWidgetManager.getInstance(context).updateAppWidget(widgetId, messageViews(context, widgetId, "表示できませんでした\nタップして設定"))
    }

    private fun markOk(context: Context, widgetId: Int, item: Item) =
        prefs(context).edit().putString("ok_$widgetId", item.id).apply()

    private fun prefs(context: Context) = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)

    /** 角を丸くするか（Android 12 以降はウィジェット全体を切り抜く） */
    private fun rounded(config: WidgetConfig) = config.rounded && Build.VERSION.SDK_INT >= 31

    // ---------- 写真・PDF ----------

    /**
     * 写真・PDF：文書そのものの形の絵を渡し、収め方は ImageView に任せる。
     * ホームアプリが知らせる大きさは実物とずれることがあるので、形を合わせた絵は作らない
     */
    private suspend fun renderDocument(context: Context, widgetId: Int, config: WidgetConfig, item: Item) {
        val dm = context.resources.displayMetrics
        val size = widgetSize(context, AppWidgetManager.getInstance(context).getAppWidgetOptions(widgetId))
        // 実物がもう少し大きくても粗くならないように、大きめに描く（画面 1 枚分まで）
        val boxW = (size.width * dm.density * 1.25f).roundToInt().coerceAtLeast(1)
        val boxH = (size.height * dm.density * 1.25f).roundToInt().coerceAtLeast(1)
        val fill = config.fit == FitMode.FILL
        val bitmap = withContext(Dispatchers.IO) {
            DocRenderer.renderTrimmed(
                Store.get(context).fileOf(item), item.type, config.page, boxW, boxH, cover = fill,
                maxPixels = dm.widthPixels.toLong() * dm.heightPixels, background = config.background.argb,
            )
        } ?: return showFailure(context, widgetId, item)
        val views = RemoteViews(context.packageName, if (rounded(config)) R.layout.widget_board_rounded else R.layout.widget_board)
        val target = when {
            fill -> R.id.img_crop
            config.align == Align.START -> R.id.img_start
            config.align == Align.END -> R.id.img_end
            else -> R.id.img_center
        }
        views.setViewVisibility(target, View.VISIBLE)
        views.setImageViewBitmap(target, bitmap)
        // 絵のまわりの余りは、選んだ背景の色にする
        views.setInt(R.id.widget_content, "setBackgroundColor", config.background.argb)
        views.setViewVisibility(R.id.widget_title, if (config.showTitle) View.VISIBLE else View.GONE)
        views.setTextViewText(R.id.widget_title, item.title)
        views.setOnClickPendingIntent(R.id.widget_content, viewerIntent(context, widgetId, item.id, config.page))
        AppWidgetManager.getInstance(context).updateAppWidget(widgetId, views)
        markOk(context, widgetId, item)
    }

    // ---------- HTML ----------

    /**
     * HTML：ページ全体を横長の帯に切って、スクロールできるリストに並べる。
     * 帯の高さは ImageView が幅から決めるので、ホームアプリが知らせる大きさが実物と違っても、形はゆがまない
     */
    private suspend fun renderHtml(
        context: Context, widgetId: Int, config: WidgetConfig, item: Item, scroll: Scroll, tap: HtmlRenderer.Tap?,
    ): HtmlRenderer.LongResult? {
        val manager = AppWidgetManager.getInstance(context)
        val dm = context.resources.displayMetrics
        val size = widgetSize(context, manager.getAppWidgetOptions(widgetId))
        val w = (size.width * dm.density).roundToInt().coerceIn(1, maxOf(dm.widthPixels, dm.heightPixels))
        val stripH = (w.toFloat() / STRIP_COLS).roundToInt().coerceAtLeast(8)
        val dir = StripStore.newDir(context, widgetId)
        val result = HtmlRenderer.renderLong(
            context, item, Store.get(context).fileOf(item), w, stripH,
            scale = config.textSize.scale, followViewer = config.followViewer, dir = dir, tap = tap,
        )
        if (result == null) {
            dir.deleteRecursively()
            if (tap == null) showFailure(context, widgetId, item)
            return null
        }
        if (!result.changed) {
            dir.deleteRecursively()
            return result
        }
        StripStore.commit(
            context, widgetId,
            StripStore.Meta(dir.name, result.strips, result.stripH, result.width, result.cssPerPx, item.id, item.fileName),
        )

        val interactive = config.showControls
        val views = RemoteViews(context.packageName, if (rounded(config)) R.layout.widget_html_rounded else R.layout.widget_html)
        val service = Intent(context, StripService::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .setData(Uri.parse("keijiban://strips/$widgetId"))
        @Suppress("DEPRECATION")
        views.setRemoteAdapter(R.id.html_list, service)
        views.setEmptyView(R.id.html_list, R.id.html_empty)
        // 升目のタップ：操作するならページのその場所を押す、しないならビューアを開く
        views.setPendingIntentTemplate(
            R.id.html_list,
            if (interactive) {
                PendingIntent.getBroadcast(
                    context, 0,
                    Intent(context, BoardWidgetProvider::class.java)
                        .setAction(BoardWidgetProvider.ACTION_HTML_TAP)
                        .setData(Uri.parse("keijiban://tap/$widgetId"))
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
            } else {
                PendingIntent.getActivity(
                    context, 300_000 + widgetId,
                    ViewerActivity.intent(context, item.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
            },
        )
        if (interactive) bindControls(context, views, widgetId, item, result.info)
        val position = when {
            result.jumpStrip != null -> result.jumpStrip
            scroll == Scroll.ANCHOR -> result.anchorStrip
            else -> null
        }
        if (position != null) views.setScrollPosition(R.id.html_list, position)
        manager.updateAppWidget(widgetId, views)
        manager.notifyAppWidgetViewDataChanged(widgetId, R.id.html_list)
        markOk(context, widgetId, item)
        if (position != null) {
            // 帯を読み込み直したあとにも、もう一度位置を合わせる
            delay(600)
            val again = RemoteViews(context.packageName, if (rounded(config)) R.layout.widget_html_rounded else R.layout.widget_html)
            again.setScrollPosition(R.id.html_list, position)
            manager.partiallyUpdateAppWidget(widgetId, again)
        }
        StripStore.cleanup(context, widgetId)
        return result
    }

    /** 操作ボタン：◀ タブ ▶ と「開く」 */
    private fun bindControls(context: Context, views: RemoteViews, widgetId: Int, item: Item, info: HtmlRenderer.PageInfo?) {
        views.setViewVisibility(R.id.widget_bar, View.VISIBLE)
        views.setOnClickPendingIntent(R.id.bar_open, viewerIntent(context, widgetId, item.id, 0))
        val tabs = info?.tabs.orEmpty()
        val cur = info?.currentTab ?: -1
        val hasTabs = tabs.size >= 2
        for (id in intArrayOf(R.id.bar_prev, R.id.bar_next)) views.setViewVisibility(id, if (hasTabs) View.VISIBLE else View.INVISIBLE)
        views.setTextViewText(R.id.bar_tab, if (hasTabs && cur >= 0) tabs[cur].first else item.title)
        views.setOnClickPendingIntent(R.id.bar_tab, viewerIntent(context, widgetId, item.id, 0))
        if (hasTabs) {
            val prev = if (cur <= 0) tabs.lastIndex else cur - 1
            val next = if (cur < 0 || cur >= tabs.lastIndex) 0 else cur + 1
            views.setOnClickPendingIntent(R.id.bar_prev, opIntent(context, widgetId, item.id, 1, tabs[prev].second))
            views.setOnClickPendingIntent(R.id.bar_next, opIntent(context, widgetId, item.id, 2, tabs[next].second))
        }
    }

    private fun opIntent(context: Context, widgetId: Int, itemId: String, code: Int, inputs: IntArray): PendingIntent {
        val intent = Intent(context, BoardWidgetProvider::class.java)
            .setAction(BoardWidgetProvider.ACTION_HTML_OP)
            .setData(Uri.parse("keijiban://op/$widgetId/$code"))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .putExtra(BoardWidgetProvider.EXTRA_ITEM_ID, itemId)
            .putExtra(BoardWidgetProvider.EXTRA_INPUTS, inputs)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    // ---------- 大きさ ----------

    /**
     * ウィジェットの大きさ（dp）の見当。Android 12 以降はホームアプリが教える大きさのうち、今の向きに合うもの。
     * 実物とずれることがあるので、形を決めるのには使わない（HTML の文字の大きさと、絵の細かさの目安だけ）
     */
    private fun widgetSize(context: Context, options: Bundle): android.util.SizeF {
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        exactSizes(options)?.let { list ->
            return if (landscape) list.maxBy { it.width / it.height } else list.minBy { it.width / it.height }
        }
        val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
        val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
        val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
        val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        val wDp = (if (landscape) maxW else minW).takeIf { it > 0 } ?: 160
        val hDp = (if (landscape) minH else maxH).takeIf { it > 0 } ?: 160
        return android.util.SizeF(wDp.toFloat(), hDp.toFloat())
    }

    /** Android 12 以降：ホームアプリが教えるウィジェットの大きさ（dp）の一覧 */
    fun exactSizes(options: Bundle): List<android.util.SizeF>? {
        if (Build.VERSION.SDK_INT < 31) return null
        val list = if (Build.VERSION.SDK_INT >= 33) {
            options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, android.util.SizeF::class.java)
        } else {
            @Suppress("DEPRECATION")
            options.getParcelableArrayList<android.util.SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
        }
        return list?.filter { it.width > 0 && it.height > 0 }?.takeIf { it.isNotEmpty() }
    }

    // ---------- 開く ----------

    private fun viewerIntent(context: Context, widgetId: Int, itemId: String, page: Int): PendingIntent {
        val intent = ViewerActivity.intent(context, itemId, page)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        return PendingIntent.getActivity(
            context, widgetId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun configureIntent(context: Context, widgetId: Int): PendingIntent {
        val intent = Intent(context, ConfigureActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context, 100_000 + widgetId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
