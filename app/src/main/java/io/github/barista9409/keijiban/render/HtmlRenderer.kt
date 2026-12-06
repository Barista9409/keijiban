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

    /**
     * 状態を戻す JavaScript。
     * mode: "scroll"=覚えた位置へスクロール（ビューア・ウィジェット）、"shift0"=ページの先頭から（ウィジェット）。
     * dy（ウィジェットの ▲▼ で動かした量）はどちらでも足す。
     * 本当にスクロールするので、固定の見出し（sticky）もビューアと同じに見える。
     * 戻り値は JSON：y=表示の先頭、max=動かせる最大、h=表示の高さ、w=表示の幅（CSS px）、g=タブ（最初のラジオボタンの組）、i=今の選択
     */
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
  var y=0, el=null;
  if(mode!='shift0' && s.a){ try{ el=document.querySelector(s.a); }catch(e){} }
  if(el && el.getClientRects().length){
    y=el.getBoundingClientRect().top+scrollY-(s.o||0);
  }
  y += (s.dy||0);
  var max=Math.max(0, document.documentElement.scrollHeight-innerHeight);
  y=Math.round(Math.max(0, Math.min(y, max)));
  window.scrollTo(0,y);
  var groups={}, order=[];
  for(var k=0;k<ins.length;k++){
    var e=ins[k]; if(e.type!='radio'||!e.name) continue;
    var l=(e.labels&&e.labels.length?e.labels[0].textContent:(e.getAttribute('aria-label')||e.value||'')).replace(/\s+/g,' ').trim();
    if(!groups[e.name]){ groups[e.name]=[]; order.push(e.name); }
    groups[e.name].push({k:k,l:l,c:e.checked?1:0});
  }
  var g=null;
  for(var n=0;n<order.length;n++){
    var o=groups[order[n]];
    if(o.length>=2 && o.every(function(x){return x.l;})){ g=o; break; }
  }
  return JSON.stringify({y:y,max:max,h:innerHeight,w:innerWidth,g:g,i:[].map.call(ins,function(e){return e.checked?1:0;})});
})($s, '$mode')"""
    }

    /**
     * ウィジェットでタップした場所（表示の中の割合 fx, fy）をクリックする JavaScript。
     * 升目は粗いので、升目の中で中心にいちばん近い押せる要素（リンク・ボタン・タブなど）を選ぶ。
     * 押せる要素がなければ、中心の要素をクリックする（ページが自分でクリックを拾っている場合のため）。
     * ほかのページへのリンクはウィジェットでは開けないので "link" を返す
     */
    fun tapJs(fx: Float, fy: Float, cols: Int, rows: Int): String = """
(function(fx,fy,cols,rows){
  var x=fx*innerWidth, y=fy*innerHeight, cw=innerWidth/cols, ch=innerHeight/rows;
  var sel='a[href],button,label,summary,input,select,[onclick],[role=button],[role=tab],[tabindex]';
  var best=null, bd=1e9;
  for(var i=-2;i<=2;i++) for(var j=-2;j<=2;j++){
    var el=document.elementFromPoint(x+i*cw/5, y+j*ch/5); if(!el) continue;
    var c=el.closest(sel); if(!c) continue;
    var d=i*i+j*j; if(d<bd){ bd=d; best=c; }
  }
  if(best && best.tagName=='A'){
    var h=best.getAttribute('href')||'';
    if(h.charAt(0)!='#') return 'link';
  }
  if(!best) best=document.elementFromPoint(x,y);
  if(!best) return 'none';
  best.click();
  return 'ok';
})($fx,$fy,$cols,$rows)"""

    /** ウィジェットのボタンで状態を変える。inputs=新しい選択（タブを変えたときは位置を先頭に戻す）、dy=動かした量 */
    fun modifyState(state: String?, inputs: IntArray?, dy: Int?): String {
        val o = try { JSONObject(state ?: "{}") } catch (e: Exception) { JSONObject() }
        if (inputs != null) {
            o.put("i", org.json.JSONArray(inputs.toList()))
            o.remove("a"); o.remove("o")
            o.put("dy", 0)
        }
        if (dy != null) o.put("dy", dy)
        return o.toString()
    }

    /** restoreJs の戻り値 */
    data class PageInfo(
        val y: Int,
        val max: Int,
        val height: Int,
        /** タブ：表示名と、それを選んだときの選択の並び */
        val tabs: List<Pair<String, IntArray>>,
        val currentTab: Int,
        /** 表示の幅（CSS px） */
        val width: Int = 0,
    ) {
        companion object {
            fun parse(json: String?): PageInfo? = try {
                val o = JSONObject(json ?: return null)
                val inputs = o.optJSONArray("i")?.let { a -> IntArray(a.length()) { a.getInt(it) } } ?: IntArray(0)
                val g = o.optJSONArray("g")
                val tabs = ArrayList<Pair<String, IntArray>>()
                var current = -1
                if (g != null) {
                    val members = (0 until g.length()).map { g.getJSONObject(it) }
                    for ((n, m) in members.withIndex()) {
                        val next = inputs.copyOf()
                        for (other in members) next[other.getInt("k")] = 0
                        next[m.getInt("k")] = 1
                        tabs += m.getString("l") to next
                        if (m.optInt("c") == 1) current = n
                    }
                }
                PageInfo(o.optInt("y"), o.optInt("max"), o.optInt("h"), tabs, current, o.optInt("w"))
            } catch (e: Exception) {
                null
            }
        }
    }

    // ---------- ウィジェット用の 1 枚絵 ----------

    /**
     * 画面に出さない WebView でページを描き、w×h の絵にする。
     * scale は文字の大きさ（0.6 なら、ページを 1/0.6 倍の幅で組んでから縮める）。
     */
    class Result(val bitmap: Bitmap, val info: PageInfo?)

    suspend fun render(
        context: Context, item: Item, file: File, w: Int, h: Int,
        scale: Float, followViewer: Boolean, cornerRadiusPx: Float, roundBottom: Boolean = true,
    ): Result? = mutex.withLock {
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(15_000) { renderOnMain(context, item, file, w, h, scale, followViewer, cornerRadiusPx, roundBottom) }
        }
    }

    /**
     * ウィジェットでのタップ：画面に出さない WebView でページを今の状態にし、その場所をクリックして、新しい状態を返す。
     * w×h はウィジェットの絵の大きさ（ピクセル）、scale は描くときと同じ値。
     * 戻り値：新しい状態（JSON）。変わらなかったときやほかのページへのリンクだったときは null
     */
    suspend fun tap(
        context: Context, item: Item, file: File, w: Int, h: Int,
        scale: Float, followViewer: Boolean, fx: Float, fy: Float, cols: Int, rows: Int,
    ): String? = mutex.withLock {
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(12_000) { tapOnMain(context, item, file, w, h, scale, followViewer, fx, fy, cols, rows) }
        }
    }

    private suspend fun tapOnMain(
        context: Context, item: Item, file: File, w: Int, h: Int,
        scale: Float, followViewer: Boolean, fx: Float, fy: Float, cols: Int, rows: Int,
    ): String? = suspendCancellableCoroutine { cont ->
        val main = Handler(Looper.getMainLooper())
        val web = WebView(context.applicationContext)
        var done = false
        fun finish(result: String?) {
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
        web.measure(View.MeasureSpec.makeMeasureSpec(lw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(lh, View.MeasureSpec.EXACTLY))
        web.layout(0, 0, lw, lh)
        var started = false
        client.onFinished = onFinished@{ view ->
            if (started) return@onFinished
            started = true
            view.evaluateJavascript(restoreJs(item.viewState, if (followViewer) "scroll" else "shift0")) {
                main.postDelayed({
                    if (done) return@postDelayed
                    view.evaluateJavascript(tapJs(fx, fy, cols, rows)) { r ->
                        if (r?.contains("ok") != true) return@evaluateJavascript finish(null)
                        // 開いた・切り替わった結果が落ち着くのを待ってから、状態を取る
                        main.postDelayed({
                            if (done) return@postDelayed
                            view.evaluateJavascript(CAPTURE_JS) { raw ->
                                val json = try {
                                    if (raw == null || raw == "null") null else org.json.JSONArray("[$raw]").getString(0)
                                } catch (e: Exception) {
                                    null
                                }
                                finish(json?.let { mergeTapState(item.viewState, it, followViewer) })
                            }
                        }, 500)
                    }
                }, 300)
            }
        }
        web.loadUrl(pageUrl(item))
    }

    /**
     * タップ後に取った状態を、今の状態に重ねる。
     * 「最後に見ていた所から」なら位置も新しいものにする（▲▼ のずれは位置に含まれるので 0 に戻す）。
     * 「ページの先頭から」なら位置（▲▼ のずれ）はそのまま
     */
    fun mergeTapState(old: String?, captured: String, followViewer: Boolean): String {
        val o = try { JSONObject(old ?: "{}") } catch (e: Exception) { JSONObject() }
        val c = JSONObject(captured)
        o.put("i", c.opt("i")); o.put("d", c.opt("d"))
        if (followViewer) {
            if (c.isNull("a")) o.remove("a") else o.put("a", c.get("a"))
            o.put("o", c.optDouble("o", 0.0))
            o.put("dy", 0)
        }
        return o.toString()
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
        scale: Float, followViewer: Boolean, cornerRadiusPx: Float, roundBottom: Boolean,
    ): Result? = suspendCancellableCoroutine { cont ->
        val main = Handler(Looper.getMainLooper())
        val web = WebView(context.applicationContext)
        var done = false
        fun finish(result: Result?) {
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
            view.evaluateJavascript(restoreJs(item.viewState, if (followViewer) "scroll" else "shift0")) { raw ->
                val info = try {
                    PageInfo.parse(org.json.JSONArray("[$raw]").getString(0))
                } catch (e: Exception) {
                    null
                }
                // 画面に出していない WebView は JavaScript のスクロールが View に届かないことがあるので、こちらでも動かす
                if (info != null && info.y > 0 && info.width > 0) {
                    view.scrollTo(0, (info.y.toFloat() * lw / info.width).roundToInt())
                }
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
                        if (cornerRadiusPx > 0f) DocRenderer.roundCorners(bmp, cornerRadiusPx, roundBottom)
                        finish(Result(bmp, info))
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
