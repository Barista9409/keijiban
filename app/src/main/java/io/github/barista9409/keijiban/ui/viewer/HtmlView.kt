package io.github.barista9409.keijiban.ui.viewer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.render.HtmlRenderer
import io.github.barista9409.keijiban.widget.Widgets
import org.json.JSONArray
import java.io.File

/** 表示中の WebView を持っておき、閉じる前に「表示の状態」を保存する */
class HtmlHolder {
    internal var web: WebView? = null

    /** 今の状態（タブ・開いた項目・位置）を掲示物に保存し、ウィジェットも描き直す。終わったら done を呼ぶ */
    fun save(context: Context, itemId: String, done: () -> Unit = {}) {
        val w = web ?: return done()
        var called = false
        val main = Handler(Looper.getMainLooper())
        fun finish() {
            if (!called) { called = true; done() }
        }
        main.postDelayed({ finish() }, 800) // 返事がなくても閉じられるように
        try {
            w.evaluateJavascript(HtmlRenderer.CAPTURE_JS) { result ->
                val json = try {
                    if (result == null || result == "null") null else JSONArray("[$result]").getString(0)
                } catch (e: Exception) {
                    null
                }
                if (json != null) {
                    val store = Store.get(context)
                    val before = store.current().item(itemId)?.viewState
                    if (before != json) {
                        store.updateItem(itemId) { it.copy(viewState = json) }
                        Widgets.refresh(context, itemId)
                    }
                }
                finish()
            }
        } catch (e: Exception) {
            finish()
        }
    }
}

/** HTML の掲示物を開く。ピンチで拡大・縮小、タブや折りたたみもそのまま使える */
@Composable
fun HtmlView(item: Item, file: File, holder: HtmlHolder, modifier: Modifier = Modifier) {
    // 中身が更新されたら（ファイル名が変わる）読み込み直す
    key(item.fileName) {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                WebView(ctx).also { web ->
                    val client = HtmlRenderer.configure(web, item, file, interactive = true)
                    var restored = false
                    client.onFinished = { view ->
                        if (!restored) {
                            restored = true
                            view.evaluateJavascript(HtmlRenderer.restoreJs(Store.get(ctx).current().item(item.id)?.viewState, "scroll"), null)
                        }
                    }
                    web.loadUrl(HtmlRenderer.pageUrl(item))
                    holder.web = web
                }
            },
            onRelease = { web ->
                if (holder.web === web) holder.web = null
                web.destroy()
            },
        )
    }
}
