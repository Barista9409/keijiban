package io.github.barista9409.keijiban.ui.viewer

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.tween
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 拡大した部分を描き直した絵（中身の座標で持つので、動かしてもずれない） */
private class Tile(val page: Int, val content: RectF, val bitmap: Bitmap)

/**
 * ピンチで拡大・縮小、ドラッグで移動（慣性つき）、ダブルタップで拡大/全体表示。
 * 拡大して止まると、見えている部分を画面の解像度で描き直すので文字がにじまない。
 */
@Composable
fun ZoomableDocument(
    source: DocSource,
    initialPage: Int,
    onTap: () -> Unit,
    onPageChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** 今、上下のバーに隠れている高さ（ピクセル） */
    topInset: Float = 0f,
    bottomInset: Float = 0f,
    /** 全体表示の大きさを決めるときに空けておく高さ（バーを出したときの高さ） */
    reservedTop: Float = 0f,
    reservedBottom: Float = 0f,
) {
    val density = LocalDensity.current
    val gap = with(density) { 12f * this.density }
    val maxScale = 10f
    val doubleTapScale = 2.5f
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val decay = rememberSplineBasedDecay<Float>()
    val scope = rememberCoroutineScope()

    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var ox by remember { mutableFloatStateOf(0f) }
    var oy by remember { mutableFloatStateOf(0f) }
    var interacting by remember { mutableStateOf(false) }
    var animJob by remember { mutableStateOf<Job?>(null) }
    val bases = remember(source) { mutableStateMapOf<Int, Bitmap>() }
    var tiles by remember(source) { mutableStateOf<List<Tile>>(emptyList()) }

    val sizes = remember(source) { source.pageSizes.map { it.width to it.height } }
    val layout = remember(source, viewport) {
        ZoomMath.layout(
            sizes, viewport.width.toFloat(),
            (viewport.height - reservedTop - reservedBottom).coerceAtLeast(1f), gap,
        )
    }
    val vw = viewport.width.toFloat()
    val vh = viewport.height.toFloat()

    fun clampX(x: Float, s: Float = scale) = ZoomMath.clamp(x, layout.contentWidth * s, vw)
    fun clampY(y: Float, s: Float = scale) = ZoomMath.clamp(y, layout.contentHeight * s, vh, topInset, bottomInset)

    // 最初の位置（指定のページの頭）
    LaunchedEffect(layout) {
        if (layout.pages.isEmpty()) return@LaunchedEffect
        scale = 1f
        val top = layout.pages.getOrNull(initialPage)?.get(1)?.minus(gap) ?: 0f
        ox = clampX(0f, 1f)
        oy = clampY(-top + topInset, 1f)
    }

    // バーを出し入れしたら、隠れないように位置を直す
    LaunchedEffect(topInset, bottomInset) {
        if (layout.pages.isNotEmpty() && !interacting) oy = clampY(oy)
    }

    // 見えているページの土台を読む（前後 1 ページも先に読む。離れたページは捨てる）
    LaunchedEffect(source, layout) {
        snapshotFlow { visiblePages(layout, scale, oy, vh) }
            .distinctUntilChanged()
            .collectLatest { range ->
                if (range.isEmpty()) return@collectLatest
                val keep = (range.first - 1).coerceAtLeast(0)..(range.last + 1).coerceAtMost(layout.pages.lastIndex)
                bases.keys.filter { it !in keep }.forEach { bases.remove(it) }
                onPageChanged(range.first + (range.last - range.first) / 2)
                for (i in range + keep) {
                    if (bases.containsKey(i)) continue
                    val r = layout.pages[i]
                    val want = ((r[2] - r[0]) * 2f).roundToInt()
                    source.renderPage(i, want)?.let { bases[i] = it }
                }
            }
    }

    // 止まったら、見えている部分を描き直す
    LaunchedEffect(source, layout) {
        snapshotFlow { if (interacting) null else Triple(scale, ox, oy) }
            .distinctUntilChanged()
            .collectLatest { t ->
                if (t == null) return@collectLatest
                val (s, x, y) = t
                delay(120)
                val out = ArrayList<Tile>()
                for (i in visiblePages(layout, s, y, vh)) {
                    val r = layout.pages[i]
                    val screen = RectF(x + r[0] * s, y + r[1] * s, x + r[2] * s, y + r[3] * s)
                    val base = bases[i]
                    val baseW = base?.width ?: source.baseWidth(i, ((r[2] - r[0]) * 2f).roundToInt())
                    if (screen.width() <= baseW * 1.05f) continue // 土台で足りる
                    val clip = Rect(
                        max(0f, screen.left).toInt(), max(0f, screen.top).toInt(),
                        min(vw, screen.right).roundToInt(), min(vh, screen.bottom).roundToInt(),
                    )
                    val bmp = source.renderRegion(i, screen, clip) ?: continue
                    out += Tile(i, RectF((clip.left - x) / s, (clip.top - y) / s, (clip.right - x) / s, (clip.bottom - y) / s), bmp)
                }
                tiles = out
            }
    }

    fun zoomTo(target: Float, focus: Offset) {
        animJob?.cancel()
        animJob = scope.launch {
            val s0 = scale
            val x0 = ox
            val y0 = oy
            val x1 = clampX(ZoomMath.zoomAround(x0, focus.x, s0, target), target)
            val y1 = clampY(ZoomMath.zoomAround(y0, focus.y, s0, target), target)
            animate(0f, 1f, animationSpec = tween(260)) { t, _ ->
                scale = exp(ln(s0) + (ln(target) - ln(s0)) * t)
                ox = x0 + (x1 - x0) * t
                oy = y0 + (y1 - y0) * t
            }
        }
    }

    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG) }
    val placeholder = remember { Paint().apply { color = android.graphics.Color.WHITE } }

    Canvas(
        modifier
            .fillMaxSize()
            .onSizeChanged { viewport = it }
            .pointerInput(source, layout, topInset, bottomInset) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { p ->
                        zoomTo(if (scale > 1.2f) 1f else doubleTapScale, p)
                    },
                )
            }
            .pointerInput(source, layout, topInset, bottomInset) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    animJob?.cancel()
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)
                    var moved = false
                    var totalPan = Offset.Zero
                    var totalZoom = 1f
                    var pointers = 1
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.isConsumed }) break
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        val zoom = event.calculateZoom()
                        val pan = event.calculatePan()
                        val centroid = event.calculateCentroid(useCurrent = false)
                        if (!moved) {
                            totalPan += pan
                            totalZoom *= zoom
                            if (abs(1 - totalZoom) * 300f > touchSlop || totalPan.getDistance() > touchSlop) {
                                moved = true
                                interacting = true
                            }
                        }
                        if (moved) {
                            val newScale = (scale * zoom).coerceIn(1f, maxScale)
                            val nx = ZoomMath.zoomAround(ox, centroid.x, scale, newScale) + pan.x
                            val ny = ZoomMath.zoomAround(oy, centroid.y, scale, newScale) + pan.y
                            scale = newScale
                            ox = clampX(nx, newScale)
                            oy = clampY(ny, newScale)
                            event.changes.forEach { if (it.positionChange() != Offset.Zero) it.consume() }
                        }
                        // 慣性は 1 本指で離したときだけ
                        if (pressed.size != pointers) {
                            pointers = pressed.size
                            tracker.resetTracking()
                        }
                        if (pressed.size == 1) tracker.addPosition(pressed[0].uptimeMillis, pressed[0].position)
                    }
                    if (moved) {
                        val v = if (pointers == 1) tracker.calculateVelocity() else androidx.compose.ui.unit.Velocity.Zero
                        animJob = scope.launch {
                            try {
                                if (abs(v.x) + abs(v.y) > 50f) {
                                    val jx = launch {
                                        AnimationState(ox, v.x).animateDecay(decay) {
                                            val c = clampX(value)
                                            ox = c
                                            if (c != value) cancelAnimation()
                                        }
                                    }
                                    val jy = launch {
                                        AnimationState(oy, v.y).animateDecay(decay) {
                                            val c = clampY(value)
                                            oy = c
                                            if (c != value) cancelAnimation()
                                        }
                                    }
                                    jx.join(); jy.join()
                                }
                            } finally {
                                interacting = false
                            }
                        }
                    }
                }
            },
    ) {
        val s = scale
        val x = ox
        val y = oy
        drawIntoCanvas { c ->
            val canvas = c.nativeCanvas
            for (i in visiblePages(layout, s, y, vh)) {
                val r = layout.pages[i]
                val dst = RectF(x + r[0] * s, y + r[1] * s, x + r[2] * s, y + r[3] * s)
                val bmp = bases[i]
                if (bmp == null) canvas.drawRect(dst, placeholder)
                else canvas.drawBitmap(bmp, null, dst, paint)
            }
            for (t in tiles) {
                val dst = RectF(x + t.content.left * s, y + t.content.top * s, x + t.content.right * s, y + t.content.bottom * s)
                canvas.drawBitmap(t.bitmap, null, dst, paint)
            }
        }
    }
}

/** 画面に見えているページの番号 */
private fun visiblePages(layout: ZoomMath.Layout, scale: Float, oy: Float, vh: Float): IntRange {
    if (layout.pages.isEmpty() || vh <= 0f) return IntRange.EMPTY
    var first = -1
    var last = -1
    for ((i, r) in layout.pages.withIndex()) {
        val top = oy + r[1] * scale
        val bottom = oy + r[3] * scale
        if (bottom >= 0f && top <= vh) {
            if (first < 0) first = i
            last = i
        } else if (first >= 0) break
    }
    return if (first < 0) IntRange.EMPTY else first..last
}
