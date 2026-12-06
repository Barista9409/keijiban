package io.github.barista9409.keijiban.ui.viewer

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import io.github.barista9409.keijiban.data.DocType
import io.github.barista9409.keijiban.render.DocRenderer
import io.github.barista9409.keijiban.render.SizeF
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** ビューアに出す文書（PDF は複数ページ、画像は 1 ページ） */
interface DocSource : AutoCloseable {
    val pageSizes: List<SizeF>

    /** ページ全体を、幅 widthPx くらいで描く（ズーム前の土台） */
    suspend fun renderPage(index: Int, widthPx: Int): Bitmap?

    /**
     * 拡大したときの、画面に見えている部分だけを画面の解像度で描く。
     * pageOnScreen はページ全体の画面上の位置、clip は描く範囲（画面座標）。
     * 描き直しのいらない文書（画像）は null を返す。
     */
    suspend fun renderRegion(index: Int, pageOnScreen: RectF, clip: Rect): Bitmap?

    /** 土台の絵の幅（ピクセル）。これより大きく表示するときに renderRegion を使う */
    fun baseWidth(index: Int, requested: Int): Int

    companion object {
        fun open(file: File, type: DocType): DocSource = when (type) {
            DocType.PDF -> PdfSource(file)
            DocType.IMAGE -> ImageSource(file)
            DocType.HTML -> throw IllegalArgumentException("HTML は HtmlView で開く")
        }
    }
}

private class PdfSource(file: File) : DocSource {
    // PdfRenderer は同時に 1 ページしか開けず、スレッドもまたげないので専用の 1 本で扱う
    private val thread: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val pdf = PdfRenderer(fd)
    @Volatile private var closed = false

    /** 閉じたあとに呼ばれても落ちないようにする */
    private suspend fun <T> onThread(block: () -> T): T? {
        if (closed) return null
        return try {
            withContext(thread) { if (closed) null else block() }
        } catch (e: RejectedExecutionException) {
            null
        }
    }

    override val pageSizes: List<SizeF> = (0 until pdf.pageCount).map { i ->
        pdf.openPage(i).use { SizeF(it.width.toFloat(), it.height.toFloat()) }
    }

    override fun baseWidth(index: Int, requested: Int): Int {
        val s = pageSizes[index]
        var w = requested.coerceAtMost(MAX_SIDE)
        var h = (w * s.height / s.width)
        if (h > MAX_SIDE) { w = (w * MAX_SIDE / h).toInt(); h = MAX_SIDE.toFloat() }
        return w.coerceAtLeast(1)
    }

    override suspend fun renderPage(index: Int, widthPx: Int): Bitmap? = onThread {
        val s = pageSizes[index]
        val w = baseWidth(index, widthPx)
        val h = (w * s.height / s.width).roundToInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        pdf.openPage(index).use { DocRenderer.renderPdfPage(it, bmp, RectF(0f, 0f, w.toFloat(), h.toFloat())) }
        bmp
    }

    override suspend fun renderRegion(index: Int, pageOnScreen: RectF, clip: Rect): Bitmap? = onThread {
        if (clip.width() <= 0 || clip.height() <= 0) return@onThread null
        val bmp = Bitmap.createBitmap(clip.width(), clip.height(), Bitmap.Config.ARGB_8888)
        val rect = RectF(pageOnScreen).apply { offset(-clip.left.toFloat(), -clip.top.toFloat()) }
        pdf.openPage(index).use { DocRenderer.renderPdfPage(it, bmp, rect) }
        bmp
    }

    override fun close() {
        // 描画中に閉じないよう、専用スレッドの上で閉じる
        if (closed) return
        closed = true
        val t = thread
        t.executor.execute {
            try { pdf.close() } catch (_: Exception) {}
            try { fd.close() } catch (_: Exception) {}
        }
        t.close()
    }

    companion object { const val MAX_SIDE = 4096 }
}

private class ImageSource(private val file: File) : DocSource {
    private val io: CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO
    override val pageSizes: List<SizeF> = listOfNotNull(DocRenderer.imageSize(file))

    override fun baseWidth(index: Int, requested: Int): Int = Int.MAX_VALUE

    override suspend fun renderPage(index: Int, widthPx: Int): Bitmap? = withContext(io) {
        // 拡大しても粗くならないように、メモリが許す範囲で大きく読む（最大 1600 万画素）
        val s = pageSizes.firstOrNull() ?: return@withContext null
        val maxPixels = 16_000_000L
        val k = sqrt(maxPixels / (s.width * s.height)).coerceAtMost(1f)
        DocRenderer.decodeImage(file, (s.width * k).toInt(), (s.height * k).toInt(), maxPixels)
    }

    override suspend fun renderRegion(index: Int, pageOnScreen: RectF, clip: Rect): Bitmap? = null

    override fun close() {}
}
