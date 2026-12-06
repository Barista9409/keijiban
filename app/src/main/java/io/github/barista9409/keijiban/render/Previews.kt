package io.github.barista9409.keijiban.render

import android.content.Context
import android.graphics.Bitmap
import io.github.barista9409.keijiban.data.DocType
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.data.TextSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 掲示物を w×h の 1 枚絵にする（ウィジェット・見本・一覧のサムネイル共通） */
object Previews {
    suspend fun render(
        context: Context,
        item: Item,
        w: Int,
        h: Int,
        style: DocRenderer.WidgetStyle,
        textSize: TextSize = TextSize.MEDIUM,
        followViewer: Boolean = true,
        /** w×h が実際の大きさより縮めてあるときの縮小率（HTML のページの幅を実際の大きさで組むため） */
        pixelScale: Float = 1f,
    ): Bitmap? {
        val file = Store.get(context).fileOf(item)
        return when (item.type) {
            DocType.HTML -> HtmlRenderer.render(
                context, item, file, w, h,
                scale = textSize.scale * pixelScale, followViewer = followViewer, cornerRadiusPx = style.cornerRadiusPx,
            )?.bitmap
            else -> withContext(Dispatchers.IO) { DocRenderer.renderWidget(file, item.type, w, h, style) }
        }
    }
}
