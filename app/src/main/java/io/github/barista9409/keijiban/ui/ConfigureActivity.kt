package io.github.barista9409.keijiban.ui

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.barista9409.keijiban.data.Align
import io.github.barista9409.keijiban.data.Background
import io.github.barista9409.keijiban.data.DocType
import io.github.barista9409.keijiban.data.FitMode
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.data.WidgetConfig
import io.github.barista9409.keijiban.render.DocRenderer
import io.github.barista9409.keijiban.render.Previews
import io.github.barista9409.keijiban.data.TextSize
import io.github.barista9409.keijiban.widget.Widgets
import io.github.barista9409.keijiban.ui.viewer.ViewerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** ウィジェットを置いたとき・設定し直すときの画面 */
class ConfigureActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return finish()
        // 「やめる」で閉じたら、置いたウィジェットは取り消す
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))

        // ウィジェットの縦横比（見本用）
        val opts = AppWidgetManager.getInstance(this).getAppWidgetOptions(widgetId)
        val exact = Widgets.exactSizes(opts)?.minByOrNull { it.width / it.height }
        val w = exact?.width?.toInt() ?: opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: 160
        val h = exact?.height?.toInt() ?: opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: 160
        val aspect = (w.toFloat() / h).coerceIn(0.3f, 3f)

        setContent {
            KeijibanTheme {
                ConfigureScreen(
                    widgetId = widgetId,
                    aspect = aspect,
                    widgetWidthDp = w,
                    onDone = {
                        setResult(Activity.RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
                        finish()
                    },
                    onCancel = { finish() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfigureScreen(widgetId: Int, aspect: Float, widgetWidthDp: Int, onDone: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val store = remember { Store.get(context) }
    val state by store.state.collectAsState()
    val initial = remember { store.current().widget(widgetId) ?: WidgetConfig(widgetId, itemId = null) }
    var config by remember { mutableStateOf(initial) }
    val scope = rememberCoroutineScope()
    val picker = rememberSourcePicker { item -> config = config.copy(itemId = item.id, page = 0) }
    val selected = state.item(config.itemId)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ウィジェットの設定") },
                navigationIcon = { IconButton(onClick = onCancel) { Icon(Icons.Filled.Close, "やめる") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("貼るもの", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = picker.pickFile) { Text("ファイルを選ぶ") }
                OutlinedButton(onClick = picker.askUrl) { Text("URL から") }
            }
            if (state.items.isNotEmpty()) {
                Text("貼ってあるものから選ぶ", style = MaterialTheme.typography.bodySmall)
                state.items.forEach { item ->
                    val isSel = item.id == config.itemId
                    Card(
                        Modifier.fillMaxWidth().clickable { config = config.copy(itemId = item.id, page = 0) },
                        border = if (isSel) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                        colors = CardDefaults.cardColors(),
                    ) {
                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Thumbnail(item, 48.dp)
                            Spacer(Modifier.width(12.dp))
                            Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            var deleting by remember { mutableStateOf(false) }
                            IconButton(onClick = { deleting = true }) { Icon(Icons.Filled.Delete, "削除") }
                            if (deleting) {
                                DeleteItemDialog(item, state.widgetsFor(item.id).size) {
                                    deleting = false
                                    if (store.current().item(item.id) == null && config.itemId == item.id) config = config.copy(itemId = null)
                                }
                            }
                        }
                    }
                }
            }

            if (selected != null) {
                HorizontalDivider()
                Text("見本", style = MaterialTheme.typography.titleMedium)
                Preview(selected.fileName, selected.type, config, aspect, widgetWidthDp)

                if (selected.type == DocType.HTML) {
                    Text("文字の大きさ", style = MaterialTheme.typography.titleSmall)
                    Chips(TextSize.entries, config.textSize, { it.label }) { config = config.copy(textSize = it) }
                    ToggleRow("ビューアで最後に見ていた所から表示する", config.followViewer) { config = config.copy(followViewer = it) }
                    Text(
                        "タブの選択や開いた項目は、ビューアで最後に見ていた状態になります（オフにするとページの先頭から）。" +
                            "ウィジェットは指でスクロールでき、タップするとビューアで開きます。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = {
                        context.startActivity(ViewerActivity.intent(context, selected.id))
                    }) { Text("ビューアで開いて、表示する所を選ぶ") }
                } else {
                    if (selected.type == DocType.PDF) {
                        Text(
                            "ウィジェットには全ページが縦に並び、指でスクロールできます。タップするとビューアで開きます。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Text("収め方", style = MaterialTheme.typography.titleSmall)
                        Chips(FitMode.entries, config.fit, { it.label }) { config = config.copy(fit = it) }
                        Text("寄せる位置", style = MaterialTheme.typography.titleSmall)
                        Chips(Align.entries, config.align, { it.label }) { config = config.copy(align = it) }
                    }
                    Text("背景", style = MaterialTheme.typography.titleSmall)
                    Chips(Background.entries, config.background, { it.label }) { config = config.copy(background = it) }
                }
                ToggleRow("角を丸くする", config.rounded) { config = config.copy(rounded = it) }
                if (selected.type == DocType.IMAGE) {
                    ToggleRow("名前を表示する", config.showTitle) { config = config.copy(showTitle = it) }
                }
                if (selected.type == DocType.PDF && selected.pageCount > 1) {
                    Text("最初に出すページ", style = MaterialTheme.typography.titleSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(enabled = config.page > 0, onClick = { config = config.copy(page = config.page - 1) }) { Text("−") }
                        Text("${config.page + 1} / ${selected.pageCount}", Modifier.padding(horizontal = 16.dp))
                        OutlinedButton(
                            enabled = config.page < selected.pageCount - 1,
                            onClick = { config = config.copy(page = config.page + 1) },
                        ) { Text("＋") }
                    }
                }
            }

            Button(
                enabled = selected != null,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    store.upsertWidget(config)
                    scope.launch {
                        Widgets.render(context.applicationContext, widgetId)
                        onDone()
                    }
                },
            ) { Text("貼る") }
        }
    }
}

@Composable
private fun <T> Chips(values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        values.forEach { v ->
            FilterChip(selected = v == selected, onClick = { onSelect(v) }, label = { Text(label(v)) })
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** ウィジェットの見本（実際と同じ描き方） */
@Composable
private fun Preview(fileName: String, type: DocType, config: WidgetConfig, aspect: Float, widgetWidthDp: Int) {
    val context = LocalContext.current
    val store = remember { Store.get(context) }
    val density = context.resources.displayMetrics.density
    val wPx = (220 * density * aspect.coerceAtMost(1.5f)).roundToInt()
    val hPx = (wPx / aspect).roundToInt()
    val viewState = store.state.collectAsState().value.items.firstOrNull { it.fileName == fileName }?.viewState
    val bitmap by produceState<Bitmap?>(null, fileName, config, viewState) {
        value = run {
            try {
                val item = store.current().items.firstOrNull { it.fileName == fileName } ?: return@run null
                Previews.render(
                    context, item, wPx, hPx,
                    DocRenderer.WidgetStyle(
                        fill = config.fit == FitMode.FILL, align = config.align.fraction,
                        background = config.background.argb,
                        cornerRadiusPx = if (config.rounded) 16f * density else 0f,
                        page = config.page,
                    ),
                    textSize = config.textSize,
                    followViewer = config.followViewer,
                    // 見本は実物より小さいので、同じ組み方になるように縮小率を渡す
                    pixelScale = wPx / (widgetWidthDp * density),
                )
            } catch (e: Exception) {
                null
            }
        }
    }
    // 透明の背景が分かるように、灰色の上に置く
    Box(
        Modifier.fillMaxWidth().heightIn(max = 360.dp).background(Color(0xFF9E9E9E)).padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = aspect < 1f).border(1.dp, Color(0x33000000))) {
            bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
        }
    }
}
