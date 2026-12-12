package io.github.barista9409.keijiban.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import io.github.barista9409.keijiban.R
import io.github.barista9409.keijiban.debug.DebugLog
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
        /** 帯が全部そろっているか（false＝見える所だけ先に出して、描き足している途中） */
        val complete: Boolean = true,
    )

    private fun root(context: Context, widgetId: Int) = File(context.filesDir, "widgets/$widgetId")
    private fun metaFile(context: Context, widgetId: Int) = File(root(context, widgetId), "meta.json")
    private fun prevFile(context: Context, widgetId: Int) = File(root(context, widgetId), "meta.prev.json")

    fun newDir(context: Context, widgetId: Int): File =
        File(root(context, widgetId), "v${System.currentTimeMillis()}").apply { mkdirs() }

    private fun write(f: File, meta: Meta) {
        val o = JSONObject()
            .put("dir", meta.dir).put("count", meta.count).put("stripH", meta.stripH).put("width", meta.width)
            .put("cssPerPx", meta.cssPerPx.toDouble()).put("itemId", meta.itemId).put("fileName", meta.fileName)
            .put("complete", meta.complete)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f)
    }

    private fun read(f: File): Meta? = try {
        val o = JSONObject(f.readText())
        Meta(
            o.getString("dir"), o.getInt("count"), o.getInt("stripH"), o.getInt("width"),
            o.getDouble("cssPerPx").toFloat(), o.getString("itemId"), o.optString("fileName"),
            o.optBoolean("complete", true),
        )
    } catch (e: Exception) {
        null
    }

    /** 新しい帯を今のものにする。今のものが全部そろっていれば、失敗したときに戻せるように控えておく */
    fun commit(context: Context, widgetId: Int, meta: Meta) {
        meta(context, widgetId)?.takeIf { it.complete && it.dir != meta.dir }?.let { write(prevFile(context, widgetId), it) }
        write(metaFile(context, widgetId), meta)
    }

    fun markComplete(context: Context, widgetId: Int) {
        meta(context, widgetId)?.let { write(metaFile(context, widgetId), it.copy(complete = true)) }
    }

    /** 今のものが描きかけなら、控えておいた全部そろった帯に戻す。戻したら true */
    fun rollback(context: Context, widgetId: Int): Boolean {
        val cur = meta(context, widgetId) ?: return false
        if (cur.complete) return false
        val prev = read(prevFile(context, widgetId)) ?: return false
        if (!File(root(context, widgetId), prev.dir).isDirectory) return false
        write(metaFile(context, widgetId), prev)
        File(root(context, widgetId), cur.dir).deleteRecursively()
        return true
    }

    fun meta(context: Context, widgetId: Int): Meta? = read(metaFile(context, widgetId))

    fun stripFile(context: Context, widgetId: Int, meta: Meta, index: Int) = File(root(context, widgetId), "${meta.dir}/$index.png")

    /** 今のものと、戻すために控えたものを残して消す */
    fun cleanup(context: Context, widgetId: Int) {
        val keep = setOfNotNull(meta(context, widgetId)?.dir, read(prevFile(context, widgetId))?.dir)
        root(context, widgetId).listFiles { f -> f.isDirectory }?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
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
        DebugLog.log("リスト $widgetId 作成 dir=${meta?.dir} 帯=${meta?.count}")
    }
    override fun onDataSetChanged() {
        meta = StripStore.meta(context, widgetId)
        missingLogged = 0
        DebugLog.log("リスト $widgetId 読み直し dir=${meta?.dir} 帯=${meta?.count} そろい=${meta?.complete}")
    }

    /** ファイルがなかった帯の記録は、読み直しごとに 5 件まで */
    private var missingLogged = 0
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
        // 待っても絵ができなかった帯は、同じ形（幅:高さ＝STRIP_RATIO:1）の白い絵で場所だけ取っておく
        // 送る量を半分にするため、色の細かさを落として読む（文字や表には十分）
        val opts = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
        val bmp = load(m, position, opts) ?: run {
            if (missingLogged++ < 5) DebugLog.log("リスト $widgetId 帯 $position の絵がない dir=${m.dir}")
            PLACEHOLDER
        }
        v.setImageViewBitmap(R.id.strip_image, bmp)
        // タップでビューアを開く（中身は共通の intent。ここでは足すものはない）
        v.setOnClickFillInIntent(R.id.strip_root, Intent())
        return v
    }


    /**
     * 帯の絵を読む。描き足している途中でまだできていない帯は、できるまで待つ（最大 WAIT_MS）。
     * 白い仮の絵を渡すと、ホームアプリがそれを覚えて、あとで絵ができても白いまま出し続けることがあるため。
     * ここはホームアプリから別のスレッドで呼ばれるので、待ってもよい（その間は「読み込み中」が出る）
     */
    private fun load(m: StripStore.Meta, position: Int, opts: BitmapFactory.Options): android.graphics.Bitmap? {
        val f = StripStore.stripFile(context, widgetId, m, position)
        val started = System.currentTimeMillis()
        var waited = false
        while (true) {
            if (f.exists()) BitmapFactory.decodeFile(f.path, opts)?.let {
                if (waited) DebugLog.log("リスト $widgetId 帯 $position ができるまで ${System.currentTimeMillis() - started}ms 待った")
                return it
            }
            if (System.currentTimeMillis() - started > WAIT_MS) return null
            // 描き終わった・別の描き直しに替わった（フォルダが消えた）なら、もう待っても来ない
            val now = StripStore.meta(context, widgetId)
            if (now == null || now.dir != m.dir || now.complete) {
                if (f.exists()) continue
                return null
            }
            waited = true
            try { Thread.sleep(50) } catch (e: InterruptedException) { return null }
        }
    }

    companion object {
        private const val WAIT_MS = 20_000L
        private val PLACEHOLDER: android.graphics.Bitmap =
            android.graphics.Bitmap.createBitmap(Widgets.STRIP_RATIO, 1, android.graphics.Bitmap.Config.RGB_565)
                .apply { eraseColor(android.graphics.Color.WHITE) }
    }
}
