package io.github.barista9409.keijiban.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import io.github.barista9409.keijiban.R
import org.json.JSONObject
import java.io.File

/**
 * HTML のウィジェットの帯（ページを横長に切った絵）の置き場。
 * files/widgets/<ウィジェット ID>/ に、描くたびに新しいフォルダを作って帯を書き、meta.json で今のフォルダを指す
 */
object StripStore {
    data class Meta(
        val dir: String,
        val count: Int,
        val stripH: Int,
        val width: Int,
        /** 絵の 1 ピクセルが何 CSS px か（いまは記録だけ） */
        val cssPerPx: Float,
        val itemId: String,
        val fileName: String,
    )

    private fun root(context: Context, widgetId: Int) = File(context.filesDir, "widgets/$widgetId")

    fun newDir(context: Context, widgetId: Int): File =
        File(root(context, widgetId), "v${System.currentTimeMillis()}").apply { mkdirs() }

    fun commit(context: Context, widgetId: Int, meta: Meta) {
        val o = JSONObject()
            .put("dir", meta.dir).put("count", meta.count).put("stripH", meta.stripH).put("width", meta.width)
            .put("cssPerPx", meta.cssPerPx.toDouble()).put("itemId", meta.itemId).put("fileName", meta.fileName)
        val f = File(root(context, widgetId), "meta.json")
        val tmp = File(f.path + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f)
    }

    fun meta(context: Context, widgetId: Int): Meta? = try {
        val o = JSONObject(File(root(context, widgetId), "meta.json").readText())
        Meta(
            o.getString("dir"), o.getInt("count"), o.getInt("stripH"), o.getInt("width"),
            o.getDouble("cssPerPx").toFloat(), o.getString("itemId"), o.optString("fileName"),
        )
    } catch (e: Exception) {
        null
    }

    fun stripFile(context: Context, widgetId: Int, meta: Meta, index: Int) = File(root(context, widgetId), "${meta.dir}/$index.png")

    /** 今のものと 1 つ前のもの（ホームアプリがまだ読んでいるかもしれない）を残して消す */
    fun cleanup(context: Context, widgetId: Int) {
        val current = meta(context, widgetId)?.dir
        val dirs = root(context, widgetId).listFiles { f -> f.isDirectory }?.sortedByDescending { it.name } ?: return
        dirs.filter { it.name != current }.drop(1).forEach { it.deleteRecursively() }
    }

    fun delete(context: Context, widgetId: Int) {
        root(context, widgetId).deleteRecursively()
    }
}

/** HTML のウィジェットのリストに、帯を 1 本ずつ渡す */
class StripService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        StripFactory(applicationContext, intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID))
}

private class StripFactory(private val context: Context, private val widgetId: Int) : RemoteViewsService.RemoteViewsFactory {
    private var meta: StripStore.Meta? = null

    // アプリが止められたあと、ホームアプリがつなぎ直すと、この部品は作り直される。
    // そのときは onDataSetChanged が呼ばれないので、作られたときにも帯の一覧を読む（読まないと空のリスト＝「読み込み中…」のままになる）
    override fun onCreate() {
        meta = StripStore.meta(context, widgetId)
    }
    override fun onDataSetChanged() {
        meta = StripStore.meta(context, widgetId)
    }
    override fun onDestroy() {}
    override fun getCount(): Int {
        if (meta == null) meta = StripStore.meta(context, widgetId)
        return meta?.count ?: 0
    }
    override fun getViewTypeCount(): Int = 1
    override fun getItemId(position: Int): Long = position.toLong()
    override fun hasStableIds(): Boolean = false

    /** 読み込み中はホームアプリの標準の表示 */
    override fun getLoadingView(): RemoteViews? = null

    override fun getViewAt(position: Int): RemoteViews {
        val v = RemoteViews(context.packageName, R.layout.widget_strip)
        val m = meta ?: StripStore.meta(context, widgetId)?.also { meta = it } ?: return v
        // まだ描けていない帯は、同じ形（幅:高さ＝8:1）の白い絵で場所だけ取っておく
        val bmp = BitmapFactory.decodeFile(StripStore.stripFile(context, widgetId, m, position).path) ?: PLACEHOLDER
        v.setImageViewBitmap(R.id.strip_image, bmp)
        // タップでビューアを開く（中身は共通の intent。ここでは足すものはない）
        v.setOnClickFillInIntent(R.id.strip_root, Intent())
        return v
    }


    companion object {
        private val PLACEHOLDER: android.graphics.Bitmap =
            android.graphics.Bitmap.createBitmap(Widgets.STRIP_COLS, 1, android.graphics.Bitmap.Config.ARGB_8888)
                .apply { eraseColor(android.graphics.Color.WHITE) }
    }
}
