package io.github.barista9409.keijiban.ui.viewer

import kotlin.math.max
import kotlin.math.min

/** 拡大・移動の計算（画面に依存しない部分。単体テストあり） */
object ZoomMath {
    /**
     * 中身の左上の位置 pos を、はみ出さない範囲に収める。
     * 中身が画面より小さい向きは中央に置く。
     * padStart / padEnd は上下のバーに隠れる幅。端まで動かしたときにバーの下に入らないようにする。
     */
    fun clamp(pos: Float, contentSize: Float, viewport: Float, padStart: Float = 0f, padEnd: Float = 0f): Float {
        val avail = viewport - padStart - padEnd
        return if (contentSize <= avail) padStart + (avail - contentSize) / 2f
        else pos.coerceIn(viewport - padEnd - contentSize, padStart)
    }

    /** 動かせる範囲（下限, 上限） */
    fun bounds(contentSize: Float, viewport: Float): Pair<Float, Float> =
        if (contentSize <= viewport) ((viewport - contentSize) / 2f).let { it to it }
        else (viewport - contentSize) to 0f

    /**
     * 指の位置 focus を止めたまま、倍率を from から to に変えたときの新しい位置。
     */
    fun zoomAround(pos: Float, focus: Float, from: Float, to: Float): Float =
        focus - (focus - pos) * (to / from)

    /** ページを並べた配置（倍率 1 のとき） */
    data class Layout(
        val contentWidth: Float,
        val contentHeight: Float,
        /** 各ページの [left, top, right, bottom] */
        val pages: List<FloatArray>,
    )

    /**
     * 1 ページなら画面に全体が収まるように、複数ページなら画面の幅に合わせて縦に並べる。
     */
    fun layout(pageSizes: List<Pair<Float, Float>>, viewportW: Float, viewportH: Float, gap: Float): Layout {
        if (pageSizes.isEmpty() || viewportW <= 0f || viewportH <= 0f) return Layout(1f, 1f, emptyList())
        if (pageSizes.size == 1) {
            val (pw, ph) = pageSizes[0]
            val s = min(viewportW / pw, viewportH / ph)
            return Layout(pw * s, ph * s, listOf(floatArrayOf(0f, 0f, pw * s, ph * s)))
        }
        val rects = ArrayList<FloatArray>(pageSizes.size)
        var y = gap
        for ((pw, ph) in pageSizes) {
            val h = ph * viewportW / pw
            rects += floatArrayOf(0f, y, viewportW, y + h)
            y += h + gap
        }
        return Layout(viewportW, max(y, 1f), rects)
    }
}
