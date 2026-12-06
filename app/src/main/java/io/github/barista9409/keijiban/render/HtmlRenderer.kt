package io.github.barista9409.keijiban.render

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.SourceKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * HTML の掲示物の表示。
 *
 * - 取り込んだコピーを WebView に渡す（端末内のファイルを直接読ませない）
 * - ファイルから取り込んだものは、ネットに一切つながない（外の画像・スクリプトも読まない）
 * - URL から取り込んだものは、元の URL のページとして開くので、同じサイトの画像なども読める
 * - ビューアで最後に見ていた状態（タブ・開いた項目・位置）を「表示の状態」として覚え、ウィジェットにも使う
 */
object HtmlRenderer {
    private const val LOCAL_URL = "https://keijiban.local/document.html"
    private val mutex = Mutex()

    /** WebView で開く URL（ファイルの掲示物は仮の URL、URL の掲示物は元の URL） */
    fun pageUrl(item: Item): String = if (item.sourceKind == SourceKind.URL) item.source else LOCAL_URL

    private fun sameDocument(a: String, b: String) = a.substringBefore('#') == b.substringBefore('#')

    /** 掲示物 1 つを読み込むための WebViewClient */
    class Client(
        private val page: String,
        private val offline: Boolean,
        private val file: File,
        private val interactive: Boolean,
    ) : WebViewClient() {
        /** 読み込みが終わったときの処理 */
        var onFinished: ((WebView) -> Unit)? = null

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            if (request.isForMainFrame && sameDocument(url, page)) {
                // 文字コードは null にして、ページの <meta charset> に任せる
                return WebResourceResponse("text/html", null, file.inputStream())
            }
            if (offline) {
                return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            return null
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (sameDocument(url, page)) return false // ページ内の移動（#…）
            if (interactive && request.hasGesture() &&
                (url.startsWith("http") || url.startsWith("mailto:") || url.startsWith("tel:"))
            ) {
                try {
                    view.context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {}
            }
            return true
        }

        override fun onPageFinished(view: WebView, url: String) {
            onFinished?.invoke(view)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(web: WebView, item: Item, file: File, interactive: Boolean): Client {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(interactive)
            builtInZoomControls = interactive
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100
        }
        val client = Client(pageUrl(item), item.sourceKind != SourceKind.URL, file, interactive)
        web.webViewClient = client
        return client
    }

    // ---------- 表示の状態 ----------

    /**
     * 今の状態を JSON で返す JavaScript。
     * i: ラジオ・チェックボックスの選択、d: details の開閉、a: 画面の上端にある要素の場所、o: その要素の画面上の位置
     */
    const val CAPTURE_JS = """
(function(){
  function path(el){
    var p=[];
    while(el && el.nodeType==1 && el!==document.body && el!==document.documentElement){
      if(el.id){ p.unshift('#'+CSS.escape(el.id)); return p.join('>'); }
      var i=1,s=el; while((s=s.previousElementSibling)) i++;
      p.unshift(el.tagName.toLowerCase()+':nth-child('+i+')');
      el=el.parentElement;
    }
    return 'body>'+p.join('>');
  }
  function stuck(el){
    for(var e=el; e && e.nodeType==1; e=e.parentElement){
      var pos=getComputedStyle(e).position; if(pos=='sticky'||pos=='fixed') return true;
    }
    return false;
  }
  var inputs=[].map.call(document.querySelectorAll('input[type=radio],input[type=checkbox]'),function(e){return e.checked?1:0});
  var det=[].map.call(document.querySelectorAll('details'),function(e){return e.open?1:0});
  var a=null,o=0;
  if(scrollY>4){
    for(var y=8;y<innerHeight;y+=16){
      var el=document.elementFromPoint(innerWidth/2,y);
      if(!el||el===document.body||el===document.documentElement||stuck(el)) continue;
      while(el.parentElement && el.parentElement!==document.body && el.getBoundingClientRect().width<innerWidth*0.5) el=el.parentElement;
      a=path(el); o=el.getBoundingClientRect().top; break;
    }
  }
  return JSON.stringify({i:inputs,d:det,a:a,o:o});
})()"""

    /** 状態を戻す JavaScript。mode: "scroll"=ビューア（その位置へスクロール）、"shift"=ウィジェット（その位置を先頭にする）、"top"=位置は戻さない */
    fun restoreJs(state: String?, mode: String): String {
        val s = state?.takeIf { it.isNotBlank() && runCatching { JSONObject(it) }.isSuccess } ?: "{}"
        return """
(function(s,mode){
  var ins=document.querySelectorAll('input[type=radio],input[type=checkbox]');
  if(s.i && s.i.length==ins.length){
    for(var k=0;k<ins.length;k++){
      var want=!!s.i[k];
      if(ins[k].checked!=want && (want || ins[k].type=='checkbox')){
        ins[k].checked=want; ins[k].dispatchEvent(new Event('change',{bubbles:true}));
      }
    }
  }
  var ds=document.querySelectorAll('details');
  if(s.d && s.d.length==ds.length){ for(var k=0;k<ds.length;k++) ds[k].open=!!s.d[k]; }
  if(mode=='top' || !s.a) return 0;
  var el=null; try{ el=document.querySelector(s.a); }catch(e){}
  if(!el) return 0;
  var top=el.getBoundingClientRect().top+scrollY;
  if(mode=='scroll'){ window.scrollTo(0, Math.max(0, top-(s.o||0))); return 1; }
  var y=Math.max(0, top-4);
  document.body.style.position='relative'; document.body.style.top=(-y)+'px';
  return 1;
})($s, '$mode')"""
    }

    // ---------- ウィジェット用の 1 枚絵 ----------

    /**
     * 画面に出さない WebView でページを描き、w×h の絵にする。
     * scale は文字の大きさ（0.6 なら、ページを 1/0.6 倍の幅で組んでから縮める）。
     */
    suspend fun render(
        context: Context, item: Item, file: File, w: Int, h: Int,
        scale: Float, followViewer: Boolean, cornerRadiusPx: Float,
    ): Bitmap? = mutex.withLock {
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(9_000) { renderOnMain(context, item, file, w, h, scale, followViewer, cornerRadiusPx) }
        }
    }

    /** 格子状に色を見て、全部同じ色なら「まだ描けていない」とみなす */
    private fun isBlank(bmp: Bitmap): Boolean {
        val first = bmp.getPixel(0, 0)
        for (i in 1..12) for (j in 1..12) {
            if (bmp.getPixel(bmp.width * i / 13, bmp.height * j / 13) != first) return false
        }
        return true
    }

    private suspend fun renderOnMain(
        context: Context, item: Item, file: File, w: Int, h: Int,
        scale: Float, followViewer: Boolean, cornerRadiusPx: Float,
    ): Bitmap? = suspendCancellableCoroutine { cont ->
        val main = Handler(Looper.getMainLooper())
        val web = WebView(context.applicationContext)
        var done = false
        fun finish(result: Bitmap?) {
            if (done) return
            done = true
            web.stopLoading()
            web.destroy()
            if (cont.isActive) cont.resume(result)
        }
        cont.invokeOnCancellation { main.post { finish(null) } }

        val lw = (w / scale).roundToInt().coerceAtLeast(1)
        val lh = (h / scale).roundToInt().coerceAtLeast(1)
        val client = configure(web, item, file, interactive = false)
        web.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        web.measure(View.MeasureSpec.makeMeasureSpec(lw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(lh, View.MeasureSpec.EXACTLY))
        web.layout(0, 0, lw, lh)

        var started = false
        client.onFinished = onFinished@{ view ->
            if (started) return@onFinished
            started = true
            view.evaluateJavascript(restoreJs(item.viewState, if (followViewer) "shift" else "top")) {
                // 組み直しと描画を待ってから写す。まだ真っ白なら、もう少し待って写し直す
                fun capture(attempt: Int) {
                    if (done) return
                    try {
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
                        canvas.drawColor(android.graphics.Color.WHITE)
                        canvas.scale(w.toFloat() / lw, h.toFloat() / lh)
                        canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
                        view.draw(canvas)
                        if (attempt < 3 && isBlank(bmp)) {
                            bmp.recycle()
                            main.postDelayed({ capture(attempt + 1) }, 900)
                            return
                        }
                        if (cornerRadiusPx > 0f) DocRenderer.roundCorners(bmp, cornerRadiusPx)
                        finish(bmp)
                    } catch (e: Throwable) {
                        finish(null)
                    }
                }
                main.postDelayed({ capture(0) }, 600)
            }
        }
        web.loadUrl(pageUrl(item))
    }
}
