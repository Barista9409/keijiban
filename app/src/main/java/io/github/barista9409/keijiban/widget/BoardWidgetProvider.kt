package io.github.barista9409.keijiban.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import io.github.barista9409.keijiban.R
import io.github.barista9409.keijiban.data.FitMode
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.data.WidgetConfig
import io.github.barista9409.keijiban.render.DocRenderer
import io.github.barista9409.keijiban.render.Previews
import io.github.barista9409.keijiban.render.HtmlRenderer
import io.github.barista9409.keijiban.data.DocType
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.ui.ConfigureActivity
import io.github.barista9409.keijiban.ui.viewer.ViewerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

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
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_PINNED) {
            // アプリから「ホーム画面に置く」で置かれたウィジェットに、掲示物を割り当てる
            val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
            if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID && itemId != null) {
                Store.get(context).upsertWidget(WidgetConfig(widgetId = widgetId, itemId = itemId))
                Widgets.renderAsync(context, intArrayOf(widgetId), goAsync())
            }
            return
        }
        if (intent.action == ACTION_HTML_TAP) {
            // ウィジェットの絵をタップした：ページの中のその場所をクリックして、結果を描き直す
            val itemId = intent.getStringExtra(EXTRA_ITEM_ID) ?: return
            Widgets.tapAsync(
                context, itemId,
                fx = intent.getFloatExtra(EXTRA_FX, 0.5f), fy = intent.getFloatExtra(EXTRA_FY, 0.5f),
                w = intent.getIntExtra(EXTRA_W, 0), h = intent.getIntExtra(EXTRA_H, 0),
                scale = intent.getFloatExtra(EXTRA_SCALE, 1f),
                followViewer = intent.getBooleanExtra(EXTRA_FOLLOW, true),
                pending = goAsync(),
            )
            return
        }
        if (intent.action == ACTION_HTML_OP) {
            // ウィジェットの操作ボタン：表示の状態を変えて描き直す（ビューアを開いたときも同じ状態になる）
            val itemId = intent.getStringExtra(EXTRA_ITEM_ID) ?: return
            val inputs = intent.getIntArrayExtra(EXTRA_INPUTS)
            val dy = if (intent.hasExtra(EXTRA_DY)) intent.getIntExtra(EXTRA_DY, 0) else null
            Store.get(context).updateItem(itemId) { it.copy(viewState = HtmlRenderer.modifyState(it.viewState, inputs, dy)) }
            val ids = Widgets.allIds(context).filter { Store.get(context).current().widget(it)?.itemId == itemId }.toIntArray()
            Widgets.renderAsync(context, ids, goAsync())
            return
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val ACTION_PINNED = "io.github.barista9409.keijiban.action.PINNED"
        const val EXTRA_ITEM_ID = "itemId"
        const val ACTION_HTML_OP = "io.github.barista9409.keijiban.action.HTML_OP"
        const val EXTRA_INPUTS = "inputs"
        const val EXTRA_DY = "dy"
        const val ACTION_HTML_TAP = "io.github.barista9409.keijiban.action.HTML_TAP"
        const val EXTRA_FX = "fx"
        const val EXTRA_FY = "fy"
        const val EXTRA_W = "w"
        const val EXTRA_H = "h"
        const val EXTRA_SCALE = "scale"
        const val EXTRA_FOLLOW = "follow"
    }
}

/** ウィジェットの描画 */
object Widgets {
    private const val TAG = "Widgets"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    fun allIds(context: Context): IntArray =
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, BoardWidgetProvider::class.java))

    /** 全部、または指定した掲示物を貼っているウィジェットを描き直す */
    fun refresh(context: Context, itemId: String? = null) {
        val store = Store.get(context).current()
        val ids = allIds(context).filter { id ->
            itemId == null || store.widget(id)?.itemId == itemId
        }.toIntArray()
        if (ids.isNotEmpty()) renderAsync(context, ids, null)
    }

    fun renderAsync(context: Context, ids: IntArray, pending: android.content.BroadcastReceiver.PendingResult?) {
        val app = context.applicationContext
        scope.launch {
            try {
                mutex.withLock { ids.forEach { render(app, it) } }
            } finally {
                pending?.finish()
            }
        }
    }

    /** タップした場所をページの中でクリックし、状態が変わったらその掲示物のウィジェットを描き直す */
    fun tapAsync(
        context: Context, itemId: String, fx: Float, fy: Float, w: Int, h: Int, scale: Float, followViewer: Boolean,
        pending: android.content.BroadcastReceiver.PendingResult?,
    ) {
        val app = context.applicationContext
        scope.launch {
            try {
                mutex.withLock {
                    val store = Store.get(app)
                    val item = store.current().item(itemId) ?: return@withLock
                    if (item.type != DocType.HTML || w <= 0 || h <= 0) return@withLock
                    val next = try {
                        HtmlRenderer.tap(app, item, store.fileOf(item), w, h, scale, followViewer, fx, fy, GRID_COLS, GRID_ROWS)
                    } catch (e: Throwable) {
                        Log.w(TAG, "tap failed", e)
                        null
                    }
                    if (next == null || next == item.viewState) return@withLock
                    store.updateItem(itemId) { it.copy(viewState = next) }
                    allIds(app).filter { store.current().widget(it)?.itemId == itemId }.forEach { render(app, it) }
                }
            } finally {
                pending?.finish()
            }
        }
    }

    const val GRID_COLS = 8
    const val GRID_ROWS = 16
    private var cellIds: IntArray? = null

    /** 升目の View の ID（行ごと、左から） */
    private fun cells(context: Context): IntArray = cellIds ?: IntArray(GRID_COLS * GRID_ROWS) { n ->
        @Suppress("DiscouragedApi")
        context.resources.getIdentifier("cell_${n / GRID_COLS}_${n % GRID_COLS}", "id", context.packageName)
    }.also { cellIds = it }

    suspend fun render(context: Context, widgetId: Int) = withContext(Dispatchers.Default) {
        renderNow(context, widgetId)
    }

    private suspend fun renderNow(context: Context, widgetId: Int) {
        val manager = AppWidgetManager.getInstance(context)
        val store = Store.get(context)
        val state = store.current()
        val config = state.widget(widgetId)
        val item = state.item(config?.itemId)
        if (config == null || item == null) {
            val views = RemoteViews(context.packageName, R.layout.widget_board)
            views.setViewVisibility(R.id.widget_bar, View.GONE)
            views.setViewVisibility(R.id.widget_image, View.GONE)
            views.setViewVisibility(R.id.widget_title, View.GONE)
            views.setViewVisibility(R.id.widget_empty, View.VISIBLE)
            views.setOnClickPendingIntent(R.id.widget_content, configureIntent(context, widgetId))
            manager.updateAppWidget(widgetId, views)
            return
        }

        val sizes = targetSizes(context, manager.getAppWidgetOptions(widgetId))
        // ビットマップは全部あわせて「画面の 1.5 倍の面積」までなので、余裕をもって画面 1 枚分に抑える
        val dm = context.resources.displayMetrics
        val total = sizes.sumOf { (it.width * it.height * dm.density * dm.density).toDouble() }.toFloat()
        val k = minOf(1f, sqrt(dm.widthPixels.toFloat() * dm.heightPixels / total))

        val built = ArrayList<Pair<android.util.SizeF, RemoteViews>>()
        var failed = false
        for ((n, size) in sizes.withIndex()) {
            val v = buildViews(context, widgetId, config, item, size, k, n)
            if (v == null) failed = true else built += size to v
        }
        if (failed) {
            // 描けなかったときは、前に描けた絵を残す（初めてのときだけ案内を出す）
            if (prefs(context).getString("ok_$widgetId", null) == item.id) return
            val v = RemoteViews(context.packageName, R.layout.widget_board)
            v.setViewVisibility(R.id.widget_bar, View.GONE)
            v.setViewVisibility(R.id.widget_image, View.GONE)
            v.setViewVisibility(R.id.widget_empty, View.VISIBLE)
            v.setTextViewText(R.id.widget_empty, "表示できませんでした\nタップして設定")
            v.setViewVisibility(R.id.widget_title, View.GONE)
            v.setOnClickPendingIntent(R.id.widget_content, configureIntent(context, widgetId))
            manager.updateAppWidget(widgetId, v)
            return
        }
        val views = if (Build.VERSION.SDK_INT >= 31 && built.size > 1) {
            // 縦向き・横向きなど、ホームアプリが使う大きさごとに絵を用意する。どれを出すかはホームアプリが選ぶ
            RemoteViews(built.toMap())
        } else {
            built.first().second
        }
        manager.updateAppWidget(widgetId, views)
        prefs(context).edit().putString("ok_$widgetId", item.id).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)

    /** 大きさ 1 つぶんの見た目を作る。描けなかったら null */
    private suspend fun buildViews(
        context: Context, widgetId: Int, config: WidgetConfig, item: Item, size: android.util.SizeF, k: Float, sizeIndex: Int,
    ): RemoteViews? {
        val density = context.resources.displayMetrics.density
        val w = (size.width * density * k).roundToInt().coerceAtLeast(1)
        val fullH = (size.height * density * k).roundToInt().coerceAtLeast(1)
        // 角の丸め：Android 12 以降はウィジェット全体を切り抜く（絵と操作ボタンの帯がぴったり収まる）。それより前は絵の角を丸める
        val clip = Build.VERSION.SDK_INT >= 31
        val layout = if (clip && config.rounded) R.layout.widget_board_rounded else R.layout.widget_board
        val views = RemoteViews(context.packageName, layout)
        views.setViewVisibility(R.id.widget_bar, View.GONE)
        val radius = if (config.rounded && !clip) 16f * density * k else 0f
        val controls = item.type == DocType.HTML && config.showControls
        // 操作ボタンの帯のぶんだけ、絵を低くする
        val barPx = if (controls) (context.resources.getDimension(R.dimen.widget_bar_height) * k).roundToInt() else 0
        val h = (fullH - barPx).coerceAtLeast(1)

        var info: HtmlRenderer.PageInfo? = null
        val bitmap = try {
            if (item.type == DocType.HTML) {
                HtmlRenderer.render(
                    context, item, Store.get(context).fileOf(item), w, h,
                    scale = config.textSize.scale * k, followViewer = config.followViewer,
                    cornerRadiusPx = radius, roundBottom = !controls,
                )?.also { info = it.info }?.bitmap
            } else {
                Previews.render(
                    context, item, w, h,
                    DocRenderer.WidgetStyle(
                        fill = config.fit == FitMode.FILL,
                        align = config.align.fraction,
                        background = config.background.argb,
                        cornerRadiusPx = radius,
                        page = config.page,
                    ),
                    pixelScale = k,
                )
            }
        } catch (e: Throwable) {
            Log.w(TAG, "render failed", e)
            null
        } ?: return null
        views.setViewVisibility(R.id.widget_empty, View.GONE)
        views.setViewVisibility(R.id.widget_image, View.VISIBLE)
        views.setImageViewBitmap(R.id.widget_image, bitmap)
        views.setViewVisibility(R.id.widget_title, if (config.showTitle) View.VISIBLE else View.GONE)
        views.setTextViewText(R.id.widget_title, item.title)
        views.setOnClickPendingIntent(R.id.widget_content, viewerIntent(context, widgetId, item.id, config))
        if (controls) {
            bindControls(context, views, widgetId, item, info, sizeIndex)
            // ブラウザのように：絵をタップすると、ページの中のその場所を押したことにする
            views.setViewVisibility(R.id.widget_grid, View.VISIBLE)
            val scale = config.textSize.scale * k
            for ((n, id) in cells(context).withIndex()) {
                val fx = (n % GRID_COLS + 0.5f) / GRID_COLS
                val fy = (n / GRID_COLS + 0.5f) / GRID_ROWS
                val intent = Intent(context, BoardWidgetProvider::class.java)
                    .setAction(BoardWidgetProvider.ACTION_HTML_TAP)
                    .setData(android.net.Uri.parse("keijiban://tap/$widgetId/$sizeIndex/$n"))
                    .putExtra(BoardWidgetProvider.EXTRA_ITEM_ID, item.id)
                    .putExtra(BoardWidgetProvider.EXTRA_FX, fx)
                    .putExtra(BoardWidgetProvider.EXTRA_FY, fy)
                    .putExtra(BoardWidgetProvider.EXTRA_W, w)
                    .putExtra(BoardWidgetProvider.EXTRA_H, h)
                    .putExtra(BoardWidgetProvider.EXTRA_SCALE, scale)
                    .putExtra(BoardWidgetProvider.EXTRA_FOLLOW, config.followViewer)
                views.setOnClickPendingIntent(
                    id,
                    PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
                )
            }
        }
        return views
    }

    /** 操作ボタン：◀ タブ ▶ と ▲ ▼ */
    private fun bindControls(context: Context, views: RemoteViews, widgetId: Int, item: Item, info: HtmlRenderer.PageInfo?, sizeIndex: Int) {
        views.setViewVisibility(R.id.widget_bar, View.VISIBLE)
        views.setOnClickPendingIntent(R.id.bar_open, viewerIntent(context, widgetId, item.id, null))
        val tabs = info?.tabs.orEmpty()
        val cur = info?.currentTab ?: -1
        val hasTabs = tabs.size >= 2
        for (id in intArrayOf(R.id.bar_prev, R.id.bar_next)) views.setViewVisibility(id, if (hasTabs) View.VISIBLE else View.INVISIBLE)
        views.setTextViewText(R.id.bar_tab, if (hasTabs && cur >= 0) tabs[cur].first else "")
        if (hasTabs) {
            val prev = if (cur <= 0) tabs.lastIndex else cur - 1
            val next = if (cur < 0 || cur >= tabs.lastIndex) 0 else cur + 1
            views.setOnClickPendingIntent(R.id.bar_prev, opIntent(context, widgetId, sizeIndex, item.id, 1, inputs = tabs[prev].second))
            views.setOnClickPendingIntent(R.id.bar_next, opIntent(context, widgetId, sizeIndex, item.id, 2, inputs = tabs[next].second))
            // タブ名を押したら、ビューアでその状態を開く
            views.setOnClickPendingIntent(R.id.bar_tab, viewerIntent(context, widgetId, item.id, null))
        }
        val y = info?.y ?: 0
        val max = info?.max ?: 0
        val step = ((info?.height ?: 400) * 0.8f).roundToInt().coerceAtLeast(40)
        val dy = currentDy(item.viewState)
        val canUp = y > 0
        val canDown = y < max
        views.setTextColor(R.id.bar_up, if (canUp) 0xFFFFFFFF.toInt() else 0x55FFFFFF)
        views.setTextColor(R.id.bar_down, if (canDown) 0xFFFFFFFF.toInt() else 0x55FFFFFF)
        views.setOnClickPendingIntent(R.id.bar_up, opIntent(context, widgetId, sizeIndex, item.id, 3, dy = dy - minOf(step, y)))
        views.setOnClickPendingIntent(R.id.bar_down, opIntent(context, widgetId, sizeIndex, item.id, 4, dy = dy + minOf(step, max - y)))
    }

    private fun currentDy(state: String?): Int = try {
        org.json.JSONObject(state ?: "{}").optInt("dy", 0)
    } catch (e: Exception) {
        0
    }

    private fun opIntent(context: Context, widgetId: Int, sizeIndex: Int, itemId: String, code: Int, inputs: IntArray? = null, dy: Int? = null): PendingIntent {
        // 大きさごとに別の中身になるので、data で区別する
        val intent = Intent(context, BoardWidgetProvider::class.java)
            .setAction(BoardWidgetProvider.ACTION_HTML_OP)
            .setData(android.net.Uri.parse("keijiban://op/$widgetId/$sizeIndex/$code"))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            .putExtra(BoardWidgetProvider.EXTRA_ITEM_ID, itemId)
        if (inputs != null) intent.putExtra(BoardWidgetProvider.EXTRA_INPUTS, inputs)
        if (dy != null) intent.putExtra(BoardWidgetProvider.EXTRA_DY, dy)
        return PendingIntent.getBroadcast(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * 絵を用意する大きさ（dp）。Android 12 以降はホームアプリが教えてくれる実際の大きさ（縦向き用・横向き用など）を全部使う。
     * それより前は最小・最大の大きさから、今の向きに合うものを推測する
     */
    private fun targetSizes(context: Context, options: Bundle): List<android.util.SizeF> {
        exactSizes(options)?.let { list ->
            // 同じ大きさがあれば 1 つにまとめる。多すぎるときは 2 つまで（縦長・横長）
            val uniq = list.distinctBy { it.width.roundToInt() to it.height.roundToInt() }
            return if (uniq.size <= 2) uniq else listOf(uniq.minBy { it.width / it.height }, uniq.maxBy { it.width / it.height })
        }
        val landscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
        val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
        val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
        val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        val wDp = (if (landscape) maxW else minW).takeIf { it > 0 } ?: 160
        val hDp = (if (landscape) minH else maxH).takeIf { it > 0 } ?: 160
        return listOf(android.util.SizeF(wDp.toFloat(), hDp.toFloat()))
    }

    /** Android 12 以降：ウィジェットの実際の大きさ（dp）の一覧 */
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

    private fun viewerIntent(context: Context, widgetId: Int, itemId: String, config: WidgetConfig?): PendingIntent {
        val intent = ViewerActivity.intent(context, itemId, config?.page ?: 0)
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
