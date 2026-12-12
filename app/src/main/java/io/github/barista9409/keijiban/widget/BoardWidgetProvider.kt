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
import io.github.barista9409.keijiban.debug.DebugLog
import io.github.barista9409.keijiban.render.DocRenderer
import io.github.barista9409.keijiban.render.HtmlRenderer
import io.github.barista9409.keijiban.render.PdfStrips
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
            else -> super.onReceive(context, intent)
        }
    }

    companion object {
        const val ACTION_PINNED = "io.github.barista9409.keijiban.action.PINNED"
        const val EXTRA_ITEM_ID = "itemId"
    }
}

/** ウィジェットの描画 */
object Widgets {
    private const val TAG = "Widgets"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    /**
     * 帯の高さ＝幅 ÷ この数。帯はホームアプリへ 1 本ずつ送るが、1 回に送れる量には上限があり、
     * 帯が大きいと同時に送ったものが失敗して白く抜ける。細くして 1 本を小さくする
     */
    const val STRIP_RATIO = 16

    fun allIds(context: Context): IntArray =
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, BoardWidgetProvider::class.java))

    fun idsShowing(context: Context, itemId: String): IntArray {
        val state = Store.get(context).current()
        return allIds(context).filter { state.widget(it)?.itemId == itemId }.toIntArray()
    }

    /** スクロールできるリストのウィジェット（HTML・PDF）を全部描き直す（定期的な描き直し用） */
    suspend fun redrawLists(context: Context) {
        val state = Store.get(context).current()
        val ids = allIds(context).filter { id ->
            val type = state.item(state.widget(id)?.itemId)?.type
            type == DocType.HTML || type == DocType.PDF
        }
        DebugLog.log("定期的な描き直し ウィジェット ${ids.joinToString()}")
        for (id in ids) render(context, id)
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
                mutex.withLock { ids.forEach { renderNow(app, it) } }
            } finally {
                pending?.finish()
            }
        }
    }

    suspend fun render(context: Context, widgetId: Int) = withContext(Dispatchers.Default) {
        mutex.withLock { renderNow(context, widgetId) }
    }

    private suspend fun renderNow(context: Context, widgetId: Int) {
        val manager = AppWidgetManager.getInstance(context)
        val state = Store.get(context).current()
        val config = state.widget(widgetId)
        val item = state.item(config?.itemId)
        if (config == null || item == null) {
            manager.updateAppWidget(widgetId, messageViews(context, widgetId, null))
            return
        }
        try {
            when (item.type) {
                DocType.HTML -> renderHtml(context, widgetId, config, item)
                DocType.PDF -> renderPdf(context, widgetId, config, item)
                DocType.IMAGE -> renderDocument(context, widgetId, config, item)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "render failed", e)
            DebugLog.error("ウィジェット $widgetId 描画で例外", e)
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

    // ---------- 写真 ----------

    /**
     * 写真：写真そのものの形の絵を渡し、収め方は ImageView に任せる。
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

    // ---------- スクロールできるリスト（HTML・PDF） ----------

    /** リストの幅（ピクセル）と帯の高さ */
    private fun listSize(context: Context, widgetId: Int): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val size = widgetSize(context, AppWidgetManager.getInstance(context).getAppWidgetOptions(widgetId))
        val w = (size.width * dm.density).roundToInt().coerceIn(1, maxOf(dm.widthPixels, dm.heightPixels))
        return w to (w.toFloat() / STRIP_RATIO).roundToInt().coerceAtLeast(8)
    }

    /**
     * 帯を並べたリストをウィジェットに出す。position があればその帯までスクロールする。
     * タップはどこでもビューアで開く
     */
    private fun showList(
        context: Context, widgetId: Int, config: WidgetConfig, item: Item, meta: StripStore.Meta,
        position: Int?, background: Int,
    ) {
        val manager = AppWidgetManager.getInstance(context)
        StripStore.commit(context, widgetId, meta)
        DebugLog.log("ウィジェット $widgetId に出す dir=${meta.dir} 帯=${meta.count} 位置=$position")
        val layout = if (rounded(config)) R.layout.widget_html_rounded else R.layout.widget_html
        val views = RemoteViews(context.packageName, layout)
        val service = Intent(context, StripService::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            // 描き直すたびに別の受け取り口にする。同じだとホームアプリが前に覚えた絵（白い帯など）を使い続けることがある
            .setData(Uri.parse("keijiban://strips/$widgetId/${meta.dir}"))
        @Suppress("DEPRECATION")
        views.setRemoteAdapter(R.id.html_list, service)
        views.setEmptyView(R.id.html_list, R.id.html_empty)
        views.setInt(R.id.list_frame, "setBackgroundColor", background)
        // リストの項目のタップは、この共通の intent で受ける
        views.setPendingIntentTemplate(
            R.id.html_list,
            PendingIntent.getActivity(
                context, 300_000 + widgetId,
                ViewerActivity.intent(context, item.id, config.page)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            ),
        )
        views.setOnClickPendingIntent(R.id.html_empty, viewerIntent(context, widgetId, item.id, config.page))
        if (position != null) views.setScrollPosition(R.id.html_list, position)
        manager.updateAppWidget(widgetId, views)
        manager.notifyAppWidgetViewDataChanged(widgetId, R.id.html_list)
        markOk(context, widgetId, item)
        if (position != null) {
            // 帯を読み込み直したあとにも、もう一度位置を合わせる（描き足しは待たない）
            scope.launch {
                delay(400)
                val again = RemoteViews(context.packageName, layout)
                again.setScrollPosition(R.id.html_list, position)
                manager.partiallyUpdateAppWidget(widgetId, again)
            }
        }
    }

    /** 帯を描き終えたあと：全部そろったと記録し、描き足した帯を読み込み直させ、古い帯を消す */
    private fun finishList(context: Context, widgetId: Int) {
        StripStore.markComplete(context, widgetId)
        DebugLog.log("ウィジェット $widgetId 帯がそろった dir=${StripStore.meta(context, widgetId)?.dir}")
        AppWidgetManager.getInstance(context).notifyAppWidgetViewDataChanged(widgetId, R.id.html_list)
        StripStore.cleanup(context, widgetId)
    }

    /**
     * 描けなかったとき。途中まで出した帯があれば、前に全部そろっていた帯に戻す（白い帯が残らないように）。
     * それもなければ、前に描けた表示を残すか案内を出す
     */
    private fun failList(context: Context, widgetId: Int, item: Item, dir: java.io.File) {
        DebugLog.log("ウィジェット $widgetId 描けなかった dir=${dir.name} 今=${StripStore.meta(context, widgetId)?.dir}")
        if (StripStore.rollback(context, widgetId)) {
            DebugLog.log("  前の帯に戻した → ${StripStore.meta(context, widgetId)?.dir}")
            AppWidgetManager.getInstance(context).notifyAppWidgetViewDataChanged(widgetId, R.id.html_list)
        } else if (StripStore.meta(context, widgetId)?.dir != dir.name) {
            showFailure(context, widgetId, item)
        }
        if (StripStore.meta(context, widgetId)?.dir != dir.name) dir.deleteRecursively()
    }

    /**
     * HTML：ページ全体を横長の帯に切って、スクロールできるリストに並べる。
     * 帯の高さは ImageView が幅から決めるので、ホームアプリが知らせる大きさが実物と違っても、形はゆがまない。
     * 見ていた所の帯が書けた時点でウィジェットに出し、残りの帯はあとから描き足す
     */
    private suspend fun renderHtml(context: Context, widgetId: Int, config: WidgetConfig, item: Item) {
        val (w, stripH) = listSize(context, widgetId)
        val dir = StripStore.newDir(context, widgetId)
        val result = HtmlRenderer.renderLong(
            context, item, Store.get(context).fileOf(item), w, stripH,
            scale = config.textSize.scale, followViewer = config.followViewer, dir = dir,
        ) { first ->
            showList(
                context, widgetId, config, item,
                StripStore.Meta(dir.name, first.strips, first.stripH, first.width, first.cssPerPx, item.id, item.fileName, complete = false),
                position = first.anchorStrip, background = 0xFFFFFFFF.toInt(),
            )
        }
        if (result == null) {
            failList(context, widgetId, item, dir)
            return
        }
        finishList(context, widgetId)
    }

    /** PDF：全ページを縦に並べた帯のリスト。設定の「最初に出すページ」から出す */
    private suspend fun renderPdf(context: Context, widgetId: Int, config: WidgetConfig, item: Item) {
        val (w, stripH) = listSize(context, widgetId)
        DebugLog.log("PDF 描画開始 ウィジェット $widgetId w=$w stripH=$stripH")
        val dir = StripStore.newDir(context, widgetId)
        val background = config.background.argb
        val result = PdfStrips.render(
            Store.get(context).fileOf(item), w, stripH, gapColor(background), config.page, dir,
        ) { first ->
            showList(
                context, widgetId, config, item,
                StripStore.Meta(dir.name, first.strips, first.stripH, first.width, 0f, item.id, item.fileName, complete = false),
                position = first.startStrip, background = background,
            )
        }
        if (result == null) {
            failList(context, widgetId, item, dir)
            return
        }
        finishList(context, widgetId)
    }

    /** ページとページのすき間の色（背景が透明なら薄い灰色） */
    private fun gapColor(background: Int): Int =
        if (android.graphics.Color.alpha(background) == 0) 0xFFE0E0E0.toInt() else background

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
