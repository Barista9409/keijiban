package io.github.barista9409.keijiban.data

import org.json.JSONArray
import org.json.JSONObject

/** 掲示物の種類 */
enum class DocType { IMAGE, PDF, HTML }

/** 掲示物の元の場所 */
enum class SourceKind {
    /** 端末やドライブのファイル（SAF の URI。元が変わったら取り込み直す） */
    DOCUMENT,
    /** Web の URL（Google ドライブの共有リンクも可） */
    URL,
    /** 取り込んだコピーだけ（元から更新しない） */
    COPY,
}

/** 掲示物 1 つ分。中身はアプリ内の files/items/<id>.<ext> にコピーして持つ */
data class Item(
    val id: String,
    val title: String,
    val type: DocType,
    val sourceKind: SourceKind,
    val source: String,
    val fileName: String,
    val sha256: String,
    val pageCount: Int = 1,
    val addedAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val checkedAt: Long = 0L,
    val lastError: String? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    /** 自動更新するか（元がある場合だけ意味がある） */
    val autoRefresh: Boolean = true,
    /** HTML：ビューアで最後に見ていた状態（タブ・開いた項目・位置。JSON） */
    val viewState: String? = null,
) {
    val canRefresh: Boolean get() = sourceKind != SourceKind.COPY

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("title", title); put("type", type.name)
        put("sourceKind", sourceKind.name); put("source", source)
        put("fileName", fileName); put("sha256", sha256); put("pageCount", pageCount)
        put("addedAt", addedAt); put("updatedAt", updatedAt); put("checkedAt", checkedAt)
        putOpt("lastError", lastError); putOpt("etag", etag); putOpt("lastModified", lastModified)
        put("autoRefresh", autoRefresh)
        putOpt("viewState", viewState)
    }

    companion object {
        fun fromJson(o: JSONObject) = Item(
            id = o.getString("id"),
            title = o.getString("title"),
            type = DocType.valueOf(o.getString("type")),
            sourceKind = SourceKind.valueOf(o.getString("sourceKind")),
            source = o.getString("source"),
            fileName = o.getString("fileName"),
            sha256 = o.getString("sha256"),
            pageCount = o.optInt("pageCount", 1),
            addedAt = o.optLong("addedAt"),
            updatedAt = o.optLong("updatedAt"),
            checkedAt = o.optLong("checkedAt"),
            lastError = o.optStringOrNull("lastError"),
            etag = o.optStringOrNull("etag"),
            lastModified = o.optStringOrNull("lastModified"),
            autoRefresh = o.optBoolean("autoRefresh", true),
            viewState = o.optStringOrNull("viewState"),
        )
    }
}

/** ウィジェット内での収め方 */
enum class FitMode(val label: String) { FIT("全体を表示"), FILL("枠いっぱい") }

/** 寄せる位置（縦横どちらにも使う） */
enum class Align(val label: String, val fraction: Float) {
    START("上・左", 0f), CENTER("中央", 0.5f), END("下・右", 1f)
}

enum class Background(val label: String, val argb: Int) {
    WHITE("白", 0xFFFFFFFF.toInt()),
    BLACK("黒", 0xFF000000.toInt()),
    TRANSPARENT("透明", 0x00000000),
}

/** ウィジェット 1 つの設定 */
data class WidgetConfig(
    val widgetId: Int,
    val itemId: String?,
    val fit: FitMode = FitMode.FIT,
    val align: Align = Align.CENTER,
    val background: Background = Background.WHITE,
    val rounded: Boolean = true,
    val showTitle: Boolean = false,
    /** PDF のページ（0 始まり） */
    val page: Int = 0,
    /** HTML：文字の大きさ */
    val textSize: TextSize = TextSize.MEDIUM,
    /** HTML：ビューアで最後に見ていた所から表示する（false ならページの先頭から） */
    val followViewer: Boolean = true,
    /** HTML：ウィジェットに操作ボタン（タブの切り替え・上下の移動）を出す */
    /** 0.4.0 まで：ウィジェットの操作ボタン。いまは使わない（前の設定ファイルを読めるように残す） */
    val showControls: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("widgetId", widgetId); putOpt("itemId", itemId)
        put("fit", fit.name); put("align", align.name); put("background", background.name)
        put("rounded", rounded); put("showTitle", showTitle); put("page", page)
        put("textSize", textSize.name); put("followViewer", followViewer)
        put("showControls", showControls)
    }

    companion object {
        fun fromJson(o: JSONObject) = WidgetConfig(
            widgetId = o.getInt("widgetId"),
            itemId = o.optStringOrNull("itemId"),
            fit = enumOr(o.optString("fit"), FitMode.FIT),
            align = enumOr(o.optString("align"), Align.CENTER),
            background = enumOr(o.optString("background"), Background.WHITE),
            rounded = o.optBoolean("rounded", true),
            showTitle = o.optBoolean("showTitle", false),
            page = o.optInt("page", 0),
            textSize = enumOr(o.optString("textSize"), TextSize.MEDIUM),
            followViewer = o.optBoolean("followViewer", true),
            showControls = o.optBoolean("showControls", true),
        )
    }
}

/** HTML をウィジェットに出すときの文字の大きさ（ページを組む幅の倍率） */
enum class TextSize(val label: String, val scale: Float) {
    LARGE("大", 1.0f), MEDIUM("中", 0.8f), SMALL("小", 0.6f), TINY("極小", 0.45f)
}

/** 掲示物の自動更新の間隔 */
enum class RefreshInterval(val label: String, val minutes: Long) {
    OFF("しない", 0),
    M30("30 分ごと", 30),
    H1("1 時間ごと", 60),
    H3("3 時間ごと", 180),
    H6("6 時間ごと", 360),
    H12("12 時間ごと", 720),
    D1("1 日ごと", 1440),
}

data class Settings(
    val refreshInterval: RefreshInterval = RefreshInterval.H1,
    val refreshWifiOnly: Boolean = false,
    val appUpdateCheck: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("refreshInterval", refreshInterval.name)
        put("refreshWifiOnly", refreshWifiOnly)
        put("appUpdateCheck", appUpdateCheck)
    }

    companion object {
        fun fromJson(o: JSONObject?) = if (o == null) Settings() else Settings(
            refreshInterval = enumOr(o.optString("refreshInterval"), RefreshInterval.H1),
            refreshWifiOnly = o.optBoolean("refreshWifiOnly", false),
            appUpdateCheck = o.optBoolean("appUpdateCheck", true),
        )
    }
}

data class StoreState(
    val items: List<Item> = emptyList(),
    val widgets: List<WidgetConfig> = emptyList(),
    val settings: Settings = Settings(),
) {
    fun item(id: String?) = items.firstOrNull { it.id == id }
    fun widget(id: Int) = widgets.firstOrNull { it.widgetId == id }
    fun widgetsFor(itemId: String) = widgets.filter { it.itemId == itemId }

    fun toJson(): JSONObject = JSONObject().apply {
        put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        put("widgets", JSONArray().apply { widgets.forEach { put(it.toJson()) } })
        put("settings", settings.toJson())
    }

    companion object {
        fun fromJson(o: JSONObject) = StoreState(
            items = o.optJSONArray("items").objects().map(Item::fromJson),
            widgets = o.optJSONArray("widgets").objects().map(WidgetConfig::fromJson),
            settings = Settings.fromJson(o.optJSONObject("settings")),
        )
    }
}

internal fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) getString(key) else null

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

internal inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
    enumValues<T>().firstOrNull { it.name == name } ?: default
