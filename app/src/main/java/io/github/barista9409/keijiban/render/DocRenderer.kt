package io.github.barista9409.keijiban.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import io.github.barista9409.keijiban.data.DocType
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 寸法（幅・高さ） */
data class SizeF(val width: Float, val height: Float)

/** 画像と PDF の描画。ウィジェットとビューアの両方で使う */
object DocRenderer {

    // ---------- 共通の計算（単体テストあり） ----------

    /**
     * 中身（sw×sh）を枠（w×h）に収めたときの置き場所。
     * fill=false なら全体が見えるように、true なら枠を埋めるように拡大・縮小し、
     * 余り（またははみ出し）を align（0=上・左、0.5=中央、1=下・右）で振り分ける。
     */
    fun placement(sw: Float, sh: Float, w: Float, h: Float, fill: Boolean, align: Float): RectF =
        placementLtrb(sw, sh, w, h, fill, align).let { RectF(it[0], it[1], it[2], it[3]) }

    /** placement の中身（[left, top, right, bottom]） */
    fun placementLtrb(sw: Float, sh: Float, w: Float, h: Float, fill: Boolean, align: Float): FloatArray {
        val scale = if (fill) max(w / sw, h / sh) else min(w / sw, h / sh)
        val dw = sw * scale
        val dh = sh * scale
        val left = (w - dw) * align
        val top = (h - dh) * align
        return floatArrayOf(left, top, left + dw, top + dh)
    }

    /** 2 の累乗の縮小率（デコード時の inSampleSize） */
    fun sampleSizeFor(srcW: Int, srcH: Int, needW: Int, needH: Int): Int {
        var s = 1
        while (srcW / (s * 2) >= needW && srcH / (s * 2) >= needH) s *= 2
        return s
    }

    // ---------- 画像 ----------

    /** EXIF の向きを反映した画像の大きさ */
    fun imageSize(file: File): SizeF? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0) return null
        val rotated = exifRotation(file) % 180 != 0
        return if (rotated) SizeF(o.outHeight.toFloat(), o.outWidth.toFloat())
        else SizeF(o.outWidth.toFloat(), o.outHeight.toFloat())
    }

    /**
     * 画像を読み込む。表示上の大きさが needW×needH 以上になる範囲で小さく読み、
     * maxPixels を超えないようにする。EXIF の向きも直す。
     */
    fun decodeImage(file: File, needW: Int, needH: Int, maxPixels: Long): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        if (o.outWidth <= 0) return null
        val exif = exifMatrix(file)
        val rotated = exifRotation(file) % 180 != 0
        val (rw, rh) = if (rotated) needH to needW else needW to needH
        var sample = sampleSizeFor(o.outWidth, o.outHeight, max(1, rw), max(1, rh))
        while (o.outWidth.toLong() / sample * (o.outHeight / sample) > maxPixels) sample *= 2
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        if (exif.isIdentity) return bmp
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, exif, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    private fun exifOrientation(file: File): Int = try {
        ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (e: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun exifRotation(file: File): Int = when (exifOrientation(file)) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }

    private fun exifMatrix(file: File): Matrix = Matrix().apply {
        when (exifOrientation(file)) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
        }
    }

    // ---------- PDF ----------

    /** PDF を開いて block を実行する（PdfRenderer はスレッドをまたいで使えないので、その都度開く） */
    fun <T> withPdf(file: File, block: (PdfRenderer) -> T): T =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use(block)
        }

    /**
     * PDF のページを、ページ全体を pageRect（bitmap 上の座標）に置いたときの形で bitmap に描く。
     * pageRect が bitmap からはみ出していてもよい（見える部分だけ描かれる）。
     */
    fun renderPdfPage(page: PdfRenderer.Page, bitmap: Bitmap, pageRect: RectF) {
        val canvas = Canvas(bitmap)
        val paint = Paint().apply { color = Color.WHITE }
        canvas.drawRect(pageRect, paint) // PDF は背景が透明なので白い紙を敷く
        val m = Matrix().apply {
            postScale(pageRect.width() / page.width, pageRect.height() / page.height)
            postTranslate(pageRect.left, pageRect.top)
        }
        page.render(bitmap, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    }

    // ---------- ウィジェット用の 1 枚絵 ----------

    data class WidgetStyle(
        val fill: Boolean,
        val align: Float,
        val background: Int,
        val cornerRadiusPx: Float,
        val page: Int,
    )

    /** ウィジェットの大きさ（w×h ピクセル）の 1 枚絵を作る */
    fun renderWidget(file: File, type: DocType, w: Int, h: Int, style: WidgetStyle): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(style.background)
        when (type) {
            DocType.IMAGE -> {
                val size = imageSize(file) ?: return null
                val dest = placement(size.width, size.height, w.toFloat(), h.toFloat(), style.fill, style.align)
                val bmp = decodeImage(file, dest.width().roundToInt(), dest.height().roundToInt(), w.toLong() * h * 4)
                    ?: return null
                canvas.drawBitmap(bmp, null, dest, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                bmp.recycle()
            }
            DocType.HTML -> return null // HTML は HtmlRenderer で描く
            DocType.PDF -> withPdf(file) { pdf ->
                val index = style.page.coerceIn(0, pdf.pageCount - 1)
                pdf.openPage(index).use { page ->
                    val dest = placement(page.width.toFloat(), page.height.toFloat(), w.toFloat(), h.toFloat(), style.fill, style.align)
                    renderPdfPage(page, out, dest)
                }
            }
        }
        if (style.cornerRadiusPx > 0f) roundCorners(out, style.cornerRadiusPx)
        return out
    }

    /**
     * 文書そのものの形（余白なし）の 1 枚絵を作る。ウィジェットでは、収め方をホームアプリの ImageView に任せる
     * （ホームアプリが知らせる大きさが実物と違っても、ゆがんだり切れたりしないように）。
     * 大きさは、枠 boxW×boxH を覆う（cover=true）か、枠に収まる（false）くらいにし、maxPixels を超えないようにする
     */
    fun renderTrimmed(file: File, type: DocType, page: Int, boxW: Int, boxH: Int, cover: Boolean, maxPixels: Long, background: Int): Bitmap? {
        val (sw, sh) = when (type) {
            DocType.IMAGE -> imageSize(file)?.let { it.width to it.height } ?: return null
            DocType.PDF -> withPdf(file) { pdf ->
                pdf.openPage(page.coerceIn(0, pdf.pageCount - 1)).use { it.width.toFloat() to it.height.toFloat() }
            }
            DocType.HTML -> return null
        }
        if (sw <= 0f || sh <= 0f) return null
        var s = if (cover) max(boxW / sw, boxH / sh) else min(boxW / sw, boxH / sh)
        if (sw * s * sh * s > maxPixels) s = kotlin.math.sqrt(maxPixels / (sw * sh))
        val bw = (sw * s).roundToInt().coerceAtLeast(1)
        val bh = (sh * s).roundToInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        Canvas(out).drawColor(background)
        val dest = RectF(0f, 0f, bw.toFloat(), bh.toFloat())
        when (type) {
            DocType.IMAGE -> {
                val bmp = decodeImage(file, bw, bh, maxPixels) ?: return null
                Canvas(out).drawBitmap(bmp, null, dest, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                bmp.recycle()
            }
            DocType.PDF -> withPdf(file) { pdf ->
                pdf.openPage(page.coerceIn(0, pdf.pageCount - 1)).use { renderPdfPage(it, out, dest) }
            }
            DocType.HTML -> return null
        }
        return out
    }

    /** 角を丸く切る。bottom=false なら上の 2 つだけ（下に操作ボタンの帯がつくとき） */
    fun roundCorners(bitmap: Bitmap, radius: Float, bottom: Boolean = true) {
        val mask = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ALPHA_8)
        val c = Canvas(mask)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawRoundRect(RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat()), radius, radius, p)
        if (!bottom) c.drawRect(0f, bitmap.height / 2f, bitmap.width.toFloat(), bitmap.height.toFloat(), p)
        Canvas(bitmap).drawBitmap(mask, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
        mask.recycle()
    }
}
