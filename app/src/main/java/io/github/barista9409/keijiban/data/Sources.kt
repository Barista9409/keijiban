package io.github.barista9409.keijiban.data

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID

/** 掲示物の取り込みと、元からの更新 */
object Sources {
    private const val MAX_BYTES = 100L * 1024 * 1024

    sealed interface RefreshResult {
        data object Updated : RefreshResult
        data object Unchanged : RefreshResult
        data class Failed(val message: String) : RefreshResult
    }

    /** ファイル（SAF の URI）から新しい掲示物を作る */
    suspend fun importDocument(context: Context, uri: Uri, replaceId: String? = null): Item =
        withContext(Dispatchers.IO) {
            val persisted = try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            } catch (e: SecurityException) {
                false
            }
            val name = displayName(context, uri)
            val fetched = context.contentResolver.openInputStream(uri)?.use { copyToTemp(context, it) }
                ?: throw IOException("ファイルを開けませんでした")
            commit(
                context, fetched, replaceId,
                title = name?.substringBeforeLast('.') ?: "掲示物",
                kind = if (persisted) SourceKind.DOCUMENT else SourceKind.COPY,
                source = uri.toString(),
            )
        }

    /** URL から新しい掲示物を作る */
    suspend fun importUrl(context: Context, rawUrl: String, replaceId: String? = null): Item =
        withContext(Dispatchers.IO) {
            val url = normalizeUrl(extractUrl(rawUrl) ?: throw IOException("URL が読み取れません"))
            val res = download(context, url, null, null)
            val fetched = res.file ?: throw IOException("ダウンロードできませんでした")
            commit(
                context, fetched, replaceId,
                title = res.fileName?.substringBeforeLast('.') ?: htmlTitle(fetched.file) ?: titleFromUrl(url),
                kind = SourceKind.URL, source = url,
                etag = res.etag, lastModified = res.lastModified,
            )
        }

    /** 元のファイル・URL を見に行き、変わっていたら取り込み直す */
    suspend fun refresh(context: Context, item: Item): RefreshResult = withContext(Dispatchers.IO) {
        val store = Store.get(context)
        val now = System.currentTimeMillis()
        try {
            val result: RefreshResult = when (item.sourceKind) {
                SourceKind.COPY -> RefreshResult.Unchanged
                SourceKind.DOCUMENT -> {
                    val uri = Uri.parse(item.source)
                    val tmp = context.contentResolver.openInputStream(uri)?.use { copyToTemp(context, it) }
                        ?: throw IOException("元のファイルを開けませんでした")
                    applyIfChanged(context, item, tmp, null, null)
                }
                SourceKind.URL -> {
                    val res = download(context, item.source, item.etag, item.lastModified)
                    if (res.file == null) {
                        RefreshResult.Unchanged // 304 Not Modified
                    } else {
                        applyIfChanged(context, item, res.file, res.etag, res.lastModified)
                    }
                }
            }
            store.updateItem(item.id) { it.copy(checkedAt = now, lastError = null) }
            result
        } catch (e: Exception) {
            val msg = friendlyMessage(e)
            store.updateItem(item.id) { it.copy(checkedAt = now, lastError = msg) }
            RefreshResult.Failed(msg)
        }
    }

    private fun applyIfChanged(
        context: Context, item: Item, tmp: Fetched, etag: String?, lastModified: String?,
    ): RefreshResult {
        if (tmp.sha256 == item.sha256) {
            tmp.file.delete()
            Store.get(context).updateItem(item.id) { it.copy(etag = etag ?: it.etag, lastModified = lastModified ?: it.lastModified) }
            return RefreshResult.Unchanged
        }
        commit(context, tmp, item.id, item.title, item.sourceKind, item.source, etag, lastModified, keepTitle = true)
        return RefreshResult.Updated
    }

    /** 一時ファイルを確かめてから files/items に置き、Store に記録する */
    private fun commit(
        context: Context, fetched: Fetched, replaceId: String?,
        title: String, kind: SourceKind, source: String,
        etag: String? = null, lastModified: String? = null, keepTitle: Boolean = false,
    ): Item {
        val store = Store.get(context)
        val type = detectType(fetched.file) ?: run {
            fetched.file.delete()
            throw IOException("写真・PDF・HTML ではありません（共有の設定やリンクを確かめてください）")
        }
        val pages = when (type) {
            DocType.PDF -> pdfPageCount(fetched.file) ?: run {
                fetched.file.delete(); throw IOException("PDF を開けませんでした")
            }
            DocType.IMAGE, DocType.HTML -> 1
        }
        val old = replaceId?.let { store.current().item(it) }
        val id = old?.id ?: UUID.randomUUID().toString()
        val ext = when (type) {
            DocType.PDF -> "pdf"
            DocType.HTML -> "html"
            DocType.IMAGE -> "img"
        }
        // 版ごとに名前を変える（開いているビューアやウィジェットの描画を壊さないため）
        val fileName = "$id-${fetched.sha256.take(12)}.$ext"
        val dest = File(store.itemsDir, fileName)
        if (!fetched.file.renameTo(dest)) {
            fetched.file.copyTo(dest, overwrite = true); fetched.file.delete()
        }
        val now = System.currentTimeMillis()
        val item = (old ?: Item(
            id = id, title = title, type = type, sourceKind = kind, source = source,
            fileName = fileName, sha256 = fetched.sha256,
        )).copy(
            title = if (keepTitle && old != null) old.title else title,
            type = type, sourceKind = kind, source = source,
            fileName = fileName, sha256 = fetched.sha256, pageCount = pages,
            updatedAt = now, checkedAt = now, lastError = null,
            etag = etag, lastModified = lastModified,
        )
        store.upsertItem(item)
        if (old != null && old.fileName != fileName) File(store.itemsDir, old.fileName).delete()
        return item
    }

    // ---------- ダウンロード ----------

    private class Fetched(val file: File, val sha256: String)

    private class Downloaded(val file: Fetched?, val etag: String?, val lastModified: String?, val fileName: String?)

    private fun download(context: Context, url: String, etag: String?, lastModified: String?): Downloaded {
        var current = URL(url)
        repeat(8) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Keijiban-Android")
                if (etag != null) setRequestProperty("If-None-Match", etag)
                if (lastModified != null) setRequestProperty("If-Modified-Since", lastModified)
            }
            try {
                when (val code = conn.responseCode) {
                    in 300..399 -> {
                        if (code == 304) return Downloaded(null, etag, lastModified, null)
                        val loc = conn.getHeaderField("Location") ?: throw IOException("転送先がありません")
                        current = URL(current, loc)
                    }
                    in 200..299 -> {
                        val len = conn.contentLengthLong
                        if (len > MAX_BYTES) throw IOException("ファイルが大きすぎます")
                        val fetched = conn.inputStream.use { copyToTemp(context, it) }
                        return Downloaded(
                            fetched,
                            conn.getHeaderField("ETag"),
                            conn.getHeaderField("Last-Modified"),
                            fileNameFromDisposition(conn.getHeaderField("Content-Disposition")),
                        )
                    }
                    401, 403 -> throw IOException("見る権限がありません（共有を「リンクを知っている全員」にしてください）")
                    404 -> throw IOException("見つかりません（URL を確かめてください）")
                    else -> throw IOException("サーバーのエラー（$code）")
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("転送が多すぎます")
    }

    private fun copyToTemp(context: Context, input: InputStream): Fetched {
        val dir = File(context.cacheDir, "incoming").apply { mkdirs() }
        val tmp = File.createTempFile("incoming", ".tmp", dir) // 頭の文字は 3 文字以上必要
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        tmp.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_BYTES) {
                    tmp.delete(); throw IOException("ファイルが大きすぎます")
                }
                md.update(buf, 0, n)
                out.write(buf, 0, n)
            }
        }
        return Fetched(tmp, md.digest().joinToString("") { "%02x".format(it) })
    }

    // ---------- 判定 ----------

    fun detectType(file: File): DocType? {
        val head = ByteArray(1024)
        val n = file.inputStream().use { it.read(head) }
        if (n <= 0) return null
        if (looksLikePdf(head, n)) return DocType.PDF
        if (looksLikeHtml(head, n)) return DocType.HTML
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        return if (opts.outWidth > 0 && opts.outHeight > 0) DocType.IMAGE else null
    }

    /** 先頭 1KB に %PDF- があれば PDF とみなす（PDF の仕様でもそうなっている） */
    fun looksLikePdf(head: ByteArray, n: Int): Boolean {
        val sig = "%PDF-".toByteArray()
        for (i in 0..(n - sig.size)) {
            if ((sig.indices).all { head[i + it] == sig[it] }) return true
        }
        return false
    }

    /** 先頭（BOM・空白・コメントを飛ばしたところ）が <!DOCTYPE html か <html なら HTML とみなす */
    fun looksLikeHtml(head: ByteArray, n: Int): Boolean {
        val text = String(head, 0, n, Charsets.ISO_8859_1).lowercase()
        var i = if (text.startsWith("\u00ef\u00bb\u00bf")) 3 else 0
        while (true) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (text.startsWith("<!--", i)) {
                val end = text.indexOf("-->", i)
                if (end < 0) return false
                i = end + 3
                continue
            }
            break
        }
        return text.startsWith("<!doctype html", i) || text.startsWith("<html", i) ||
            text.startsWith("<head", i) || text.startsWith("<meta", i)
    }

    private fun pdfPageCount(file: File): Int? = try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { it.pageCount.takeIf { c -> c > 0 } }
        }
    } catch (e: Exception) {
        null
    }

    // ---------- URL・名前 ----------

    /**
     * Google ドライブ・ドキュメント・スプレッドシート・スライドの共有リンクを、
     * 中身を直接ダウンロードできる URL に直す。ほかはそのまま。
     */
    fun normalizeUrl(url: String): String {
        val drive = Regex("""^https?://drive\.google\.com/(?:file/d/|open\?id=|uc\?(?:.*&)?id=)([\w-]+)""").find(url)
        if (drive != null) return "https://drive.google.com/uc?export=download&id=${drive.groupValues[1]}"
        val docs = Regex("""^https?://docs\.google\.com/(spreadsheets|document|presentation)/d/([\w-]+)""").find(url)
        if (docs != null) {
            val (kind, id) = docs.destructured
            return "https://docs.google.com/$kind/d/$id/export?format=pdf"
        }
        return url
    }

    /**
     * 入力や共有された文字から URL を取り出す。「題名 https://…」のような共有の文でもよい。
     * http(s):// がなければ、ドメインらしいもの（example.com/…）に https:// を付ける。取り出せなければ null
     */
    fun extractUrl(text: String): String? {
        // URL は ASCII の文字だけ（日本語の括弧や句点が続いていても、そこで切る）
        Regex("""https?://[\x21-\x7E]+""", RegexOption.IGNORE_CASE).find(text)?.let { return it.value.trimEnd('.', ',', ')', ']', '"', '\'') }
        val t = text.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        return if (Regex("""^[\w-]+(\.[\w-]+)+(:\d+)?(/.*)?$""").matches(t)) "https://$t" else null
    }

    /** HTML の <title> を読む（先頭 64KB まで）。ないか空なら null */
    fun htmlTitle(file: File): String? = try {
        val head = file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n = 0
            while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            String(buf, 0, n, Charsets.UTF_8)
        }
        titleFromHtml(head)
    } catch (e: Exception) {
        null
    }

    fun titleFromHtml(html: String): String? {
        val raw = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1) ?: return null
        val t = raw.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&#39;", "'").replace("&nbsp;", " ").replace(Regex("""\s+"""), " ").trim()
        return t.take(80).ifBlank { null }
    }

    fun titleFromUrl(url: String): String {
        if (url.contains("google.com")) return "Google ドライブのファイル"
        val last = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val decoded = try { URLDecoder.decode(last, "UTF-8") } catch (e: Exception) { last }
        return decoded.substringBeforeLast('.').ifBlank { "掲示物" }
    }

    fun fileNameFromDisposition(header: String?): String? {
        if (header == null) return null
        Regex("""filename\*=UTF-8''([^;]+)""", RegexOption.IGNORE_CASE).find(header)?.let {
            return try { URLDecoder.decode(it.groupValues[1], "UTF-8") } catch (e: Exception) { null }
        }
        return Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)
    }

    private fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    fun friendlyMessage(e: Throwable): String = when (e) {
        is java.net.UnknownHostException -> "ネットにつながりません"
        is java.net.SocketTimeoutException -> "時間切れになりました"
        is SecurityException -> "元のファイルを読む権限がなくなりました（選び直してください）"
        is java.io.FileNotFoundException -> "元のファイルが見つかりません"
        else -> e.message ?: e.javaClass.simpleName
    }
}
