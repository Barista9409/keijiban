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
import io.github.barista9409.keijiban.debug.DebugLog
import io.github.barista9409.keijiban.data.SourceKind
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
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
     * mode: "scroll"=覚えた位置へスクロール（ビューア・ウィジェット）、"shift0"=ページの先頭から（ウィジェット）、
     * "measure"=位置を計算するだけでスクロールしない（ウィジェットの縦長の絵）。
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
  if(mode!='measure') window.scrollTo(0,y);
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

    // ---------- ウィジェット用の縦長の絵（スクロールできるリスト） ----------

    /** 固定の見出し（sticky）をふつうの位置に戻す。縦長の 1 枚絵では、固定すると途中に重なって写るため */
    private const val UNSTICK_JS = """
(function(){
  document.querySelectorAll('*').forEach(function(e){
    var p=getComputedStyle(e).position;
    if(p=='sticky'||p=='-webkit-sticky') e.style.setProperty('position','static','important');
  });
})()"""

    /**
     * 内側でスクロールする枠（html・body の高さを画面に固定して、中の div だけスクロールさせる Web ページに多い）を、
     * 中身の高さまで伸ばす。こうしないと最初の 1 画面分しか描けない。伸ばした数を返す
     */
    private const val UNSCROLL_JS = """
(function(){
  var n=0;
  [document.documentElement, document.body].forEach(function(e){
    if(!e) return;
    var s=getComputedStyle(e);
    if(s.overflowY!='visible'||s.overflow!='visible'){ e.style.setProperty('overflow','visible','important'); n++; }
    e.style.setProperty('height','auto','important');
    e.style.setProperty('max-height','none','important');
  });
  if(!document.body) return n;
  document.body.querySelectorAll('*').forEach(function(e){
    var s=getComputedStyle(e);
    if(s.overflowY!='auto'&&s.overflowY!='scroll') return;
    if(e.clientHeight<80||e.scrollHeight<=e.clientHeight+4) return;
    e.style.setProperty('overflow-y','visible','important');
    e.style.setProperty('height','auto','important');
    e.style.setProperty('max-height','none','important');
    n++;
  });
  return n;
})()"""

    /**
     * 中身の高さ（CSS px）。表示の高さに引っぱられないように、body の下端で測る。
     * body からはみ出した中身（高さを固定した body の外に出た要素）があれば、その下端まで
     */
    private const val CONTENT_HEIGHT_JS = """
(function(){
  var b=document.body; if(!b) return document.documentElement.scrollHeight;
  var r=b.getBoundingClientRect(), m=parseFloat(getComputedStyle(b).marginBottom)||0;
  var h=Math.ceil(r.bottom+scrollY+m);
  var all=b.querySelectorAll('*');
  if(all.length<20000) for(var i=0;i<all.length;i++){
    var e=all[i];
    // 隠れている要素と、画面に固定された要素（見出しやボタン）は数えない
    if(e.offsetParent===null||getComputedStyle(e).position=='fixed') continue;
    var bt=e.getBoundingClientRect().bottom+scrollY;
    if(bt>h) h=Math.ceil(bt);
  }
  return h>50 ? h : document.documentElement.scrollHeight;
})()"""

    /**
     * 縦長の絵を帯に切って書き出した結果。
     * cssPerPx：絵の 1 ピクセルが何 CSS px か（タップの位置の計算に使う）。
     * anchorStrip：ビューアで最後に見ていた所の帯
     */
    class LongResult(val strips: Int, val stripH: Int, val width: Int, val cssPerPx: Float, val anchorStrip: Int)

    /**
     * ページ全体を幅 w ピクセルの縦長の絵にして、高さ stripH の帯に切り、dir に 0.png, 1.png… と書き出す。
     * 早く出せるように、ビューアで見ていた所の帯から描き、そこが書けたら onFirst を呼ぶ（残りはそのあと描き足す）。
     */
    suspend fun renderLong(
        context: Context, item: Item, file: File, w: Int, stripH: Int, scale: Float, followViewer: Boolean,
        dir: File,
        onFirst: suspend (LongResult) -> Unit = {},
    ): LongResult? = mutex.withLock {
        withContext(Dispatchers.Main) {
            val t0 = System.currentTimeMillis()
            DebugLog.log("HTML 描画開始 item=${item.id.take(8)} w=$w stripH=$stripH scale=$scale follow=$followViewer")
            val r = try {
                withTimeoutOrNull(90_000) { longOnMain(context, item, file, w, stripH, scale, followViewer, dir, onFirst) }
            } catch (e: Throwable) {
                DebugLog.error("HTML 描画で例外", e)
                throw e
            }
            DebugLog.log("HTML 描画終了 ${if (r == null) "失敗（時間切れか途中で中止）" else "成功 帯=${r.strips}"} ${System.currentTimeMillis() - t0}ms")
            r
        }
    }

    private suspend fun WebView.js(code: String): String? = suspendCancellableCoroutine { c ->
        evaluateJavascript(code) { if (c.isActive) c.resume(it) }
    }

    private fun unquote(raw: String?): String? = try {
        if (raw == null || raw == "null") null else JSONArray("[$raw]").getString(0)
    } catch (e: Exception) {
        null
    }

    private const val MAX_CSS_HEIGHT = 40_000
    private const val MAX_STRIPS = 1200
    /** まとめて描く帯の本数 */
    private const val CHUNK = 16

    private suspend fun longOnMain(
        context: Context, item: Item, file: File, w: Int, stripH: Int, scale: Float, followViewer: Boolean,
        dir: File, onFirst: suspend (LongResult) -> Unit,
    ): LongResult? = coroutineScope {
        val web = WebView(context.applicationContext)
        try {
            val lw = (w / scale).roundToInt().coerceAtLeast(1)
            fun layout(h: Int) {
                web.measure(View.MeasureSpec.makeMeasureSpec(lw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                web.layout(0, 0, lw, h)
            }
            val client = configure(web, item, file, interactive = false)
            web.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            web.isVerticalScrollBarEnabled = false
            web.isHorizontalScrollBarEnabled = false
            layout((lw * 1.6f).roundToInt())
            suspendCancellableCoroutine { c ->
                var fired = false
                client.onFinished = { if (!fired) { fired = true; if (c.isActive) c.resume(Unit) } }
                web.loadUrl(pageUrl(item))
            }
            // 状態（タブ・開いた項目）を戻し、ビューアで見ていた位置を測る
            DebugLog.log("  読み込み完了 lw=$lw")
            val restored = JSONObject(unquote(web.js(restoreJs(item.viewState, "measure"))) ?: run {
                DebugLog.log("  状態を戻す JavaScript が返事しなかった"); return@coroutineScope null
            })
            val innerW = restored.optInt("w").takeIf { it > 0 } ?: run {
                DebugLog.log("  ページの幅が取れなかった"); return@coroutineScope null
            }
            val physPerCss = lw.toFloat() / innerW
            val anchorCss = if (followViewer) restored.optInt("y") else 0
            // URL から取り込んだ Web ページは、読み込みのあとに中身を組み立てることが多いので少し待つ
            delay(if (item.sourceKind == SourceKind.URL) 800 else 100)
            web.js(UNSTICK_JS)
            val unscrolled = web.js(UNSCROLL_JS)
            if (unscrolled != null && unscrolled != "0") DebugLog.log("  内側でスクロールする枠を伸ばした: $unscrolled")

            // 表示の高さを中身の高さに合わせる（中身が変わらなくなるまで）
            suspend fun fitHeight(): Int {
                var h = 0
                repeat(4) {
                    web.js(UNSCROLL_JS) // 高さを変えると枠が組み直されることがある
                    val now = web.js(CONTENT_HEIGHT_JS)?.toFloatOrNull()?.roundToInt()?.coerceIn(1, MAX_CSS_HEIGHT) ?: return h
                    if (now == h) return h
                    h = now
                    layout((h * physPerCss).roundToInt().coerceAtLeast(1))
                    delay(200)
                }
                return h
            }
            val cssH = fitHeight()
            DebugLog.log("  innerW=$innerW physPerCss=$physPerCss anchorCss=$anchorCss 中身の高さ=$cssH css (表示 ${web.height}px)")
            if (cssH <= 0) return@coroutineScope null

            // 描いて帯に切る（CHUNK 本ずつまとめて描く）。PNG にするのは別のスレッドで並べて行う
            val outPerCss = physPerCss * (w.toFloat() / lw)
            val count = ((cssH * outPerCss) / stripH).toInt().plus(1).coerceIn(1, MAX_STRIPS)
            fun stripOf(css: Int) = ((css * outPerCss) / stripH).toInt().coerceIn(0, count - 1)
            val result = LongResult(count, stripH, w, 1f / outPerCss, anchorStrip = stripOf(anchorCss))
            DebugLog.log("  帯=$count 本 見ていた帯=${result.anchorStrip} dir=${dir.name}")
            dir.mkdirs()
            val k = w.toFloat() / lw
            // 見ていた所のまとまりと、その次から描く。ウィジェットに最初に見える部分
            val starts = (0 until count step CHUNK).toList()
            val first = starts.indexOfLast { it <= result.anchorStrip }.coerceAtLeast(0)
            val priority = starts.subList(first, minOf(first + 2, starts.size))
            val order = priority + starts.filter { it !in priority }
            val writes = ArrayList<Deferred<Unit>>()

            // まとまり 1 つを描く。下地を目印の色にしておき、それが残っていたら WebView がまだ描けていない
            // （ページの背景が白いだけの所と区別できる）
            fun drawChunk(start: Int, rows: Int): Bitmap {
                val chunk = Bitmap.createBitmap(w, rows * stripH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(chunk)
                canvas.drawColor(UNDRAWN)
                canvas.save()
                canvas.scale(k, k)
                canvas.translate(0f, -(start * stripH) / k)
                web.draw(canvas)
                canvas.restore()
                return chunk
            }
            fun save(start: Int, rows: Int, drawn: Bitmap) {
                writes += async(Dispatchers.IO) {
                    for (j in 0 until rows) {
                        val strip = Bitmap.createBitmap(drawn, 0, j * stripH, w, stripH)
                        val tmp = File(dir, "${start + j}.tmp")
                        tmp.outputStream().use { strip.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        tmp.renameTo(File(dir, "${start + j}.png"))
                        strip.recycle()
                    }
                    drawn.recycle()
                }
            }
            /** 描けていない所（目印の色）を白にする（最後まで描けなかったときだけ） */
            fun whiten(bmp: Bitmap) {
                val px = IntArray(bmp.width)
                for (y in 0 until bmp.height) {
                    bmp.getPixels(px, 0, bmp.width, 0, y, bmp.width, 1)
                    var changed = false
                    for (i in px.indices) if (px[i] == UNDRAWN) { px[i] = android.graphics.Color.WHITE; changed = true }
                    if (changed) bmp.setPixels(px, 0, bmp.width, 0, y, bmp.width, 1)
                }
            }

            val later = ArrayList<Int>()
            for ((n, start) in order.withIndex()) {
                val rows = minOf(CHUNK, count - start)
                // 最初のまとまりは、描けるまで少し長めに待つ（大きさを変えた直後は、まだ描けていないことが多い）
                val waits = if (n == 0) longArrayOf(300, 500, 800, 1200) else longArrayOf(300)
                val tc = System.currentTimeMillis()
                var chunk = drawChunk(start, rows)
                var tries = 0
                for (wait in waits) {
                    if (!hasUndrawn(chunk)) break
                    chunk.recycle()
                    delay(wait)
                    chunk = drawChunk(start, rows)
                    tries++
                }
                DebugLog.log("  まとまり ${start}〜${start + rows - 1}: 描き直し $tries 回, 描けていない点 ${undrawnCount(chunk)}/289, 真っ白な点 ${whiteCount(chunk)}/289, ${System.currentTimeMillis() - tc}ms")
                if (hasUndrawn(chunk)) {
                    // まだ描けていない：あとでもう一度描く。とりあえず白にして書いておく（白いまま残さないため、あとで上書き）
                    later += start
                    whiten(chunk)
                }
                save(start, rows, chunk)
                if (n == priority.size - 1) {
                    writes.awaitAll()
                    onFirst(result)
                }
                delay(1) // ほかの処理に順番をゆずる
            }
            // 描けていなかったまとまりを描き直す（先に書いた白い帯の書き込みが終わってから上書きする）
            for (round in 0 until 3) {
                if (later.isEmpty()) break
                writes.awaitAll()
                delay(600L * (round + 1))
                val again = later.toList()
                later.clear()
                for (start in again) {
                    val rows = minOf(CHUNK, count - start)
                    val chunk = drawChunk(start, rows)
                    DebugLog.log("  描き直し ${round + 1} 回目 まとまり $start: 描けていない点 ${undrawnCount(chunk)}/289")
                    if (hasUndrawn(chunk)) {
                        later += start
                        if (round == 2) { whiten(chunk); save(start, rows, chunk) } else chunk.recycle()
                    } else {
                        save(start, rows, chunk)
                    }
                }
            }
            writes.awaitAll()
            result
        } finally {
            web.stopLoading()
            web.destroy()
        }
    }

    /** 格子状に色を見て、全部同じ色なら「まだ描けていない」とみなす */
    /** WebView がまだ描いていない所の目印の色（ページではまず使わない色） */
    private const val UNDRAWN = 0xFFFE01FD.toInt()

    /** 目印の色が残っている（まだ描けていない所がある）か。格子状に見る */
    private fun hasUndrawn(bmp: Bitmap): Boolean = undrawnCount(bmp) > 0

    /** 格子状（17×17 点）に見て、真っ白な点の数（記録用） */
    private fun whiteCount(bmp: Bitmap): Int {
        var n = 0
        for (i in 0..16) for (j in 0..16) {
            if (bmp.getPixel((bmp.width - 1) * i / 16, (bmp.height - 1) * j / 16) == android.graphics.Color.WHITE) n++
        }
        return n
    }

    /** 格子状（17×17 点）に見て、目印の色が残っている点の数 */
    private fun undrawnCount(bmp: Bitmap): Int {
        var n = 0
        for (i in 0..16) for (j in 0..16) {
            val x = ((bmp.width - 1) * i / 16)
            val y = ((bmp.height - 1) * j / 16)
            if (bmp.getPixel(x, y) == UNDRAWN) n++
        }
        return n
    }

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
