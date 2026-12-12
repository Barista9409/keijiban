package io.github.barista9409.keijiban.render

import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * PDF の全ページを幅 w ピクセルで縦に並べ、高さ stripH の帯に切って dir に 0.png, 1.png… と書き出す
 * （ウィジェットのスクロールできるリスト用）。
 * 早く出せるように、startPage の帯から描き、そこが書けたら onFirst を呼ぶ（残りはそのあと描き足す）
 */
object PdfStrips {
    class Result(val strips: Int, val stripH: Int, val width: Int, val startStrip: Int)

    private const val MAX_STRIPS = 3000

    suspend fun render(
        file: File, w: Int, stripH: Int, gapColor: Int, startPage: Int, dir: File,
        onFirst: suspend (Result) -> Unit,
    ): Result? = withContext(Dispatchers.IO) {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { pdf ->
                if (pdf.pageCount <= 0) return@withContext null
                // ページの位置（上端）と高さ。ページの間に少しすき間を空ける
                val gap = (w * 0.02f).roundToInt().coerceAtLeast(4)
                val heights = IntArray(pdf.pageCount) { i ->
                    pdf.openPage(i).use { (w.toFloat() * it.height / it.width).roundToInt().coerceAtLeast(1) }
                }
                val tops = IntArray(pdf.pageCount)
                var y = 0
                for (i in heights.indices) {
                    tops[i] = y
                    y += heights[i] + gap
                }
                val total = y - gap
                val count = ((total + stripH - 1) / stripH).coerceIn(1, MAX_STRIPS)
                val start = tops[startPage.coerceIn(0, pdf.pageCount - 1)] / stripH
                val result = Result(count, stripH, w, start.coerceAtMost(count - 1))
                dir.mkdirs()

                val starts = (0 until count step 16).toList()
                val first = starts.indexOfLast { it <= result.startStrip }.coerceAtLeast(0)
                val priority = starts.subList(first, minOf(first + 2, starts.size))
                val order = priority + starts.filter { it !in priority }
                for ((n, s0) in order.withIndex()) {
                    val rows = minOf(16, count - s0)
                    val top = s0 * stripH
                    val chunk = Bitmap.createBitmap(w, rows * stripH, Bitmap.Config.ARGB_8888)
                    chunk.eraseColor(gapColor)
                    for (i in heights.indices) {
                        if (tops[i] + heights[i] <= top || tops[i] >= top + chunk.height) continue
                        pdf.openPage(i).use { page ->
                            DocRenderer.renderPdfPage(page, chunk, RectF(0f, (tops[i] - top).toFloat(), w.toFloat(), (tops[i] + heights[i] - top).toFloat()))
                        }
                    }
                    for (j in 0 until rows) {
                        val strip = Bitmap.createBitmap(chunk, 0, j * stripH, w, stripH)
                        val tmp = File(dir, "${s0 + j}.tmp")
                        tmp.outputStream().use { strip.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        tmp.renameTo(File(dir, "${s0 + j}.png"))
                        strip.recycle()
                    }
                    chunk.recycle()
                    if (n == priority.size - 1) onFirst(result)
                }
                result
            }
        }
    }
}
