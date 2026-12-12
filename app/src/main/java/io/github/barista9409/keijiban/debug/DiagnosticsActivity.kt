package io.github.barista9409.keijiban.debug

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.barista9409.keijiban.BuildConfig
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.ui.KeijibanTheme
import io.github.barista9409.keijiban.widget.StripStore
import io.github.barista9409.keijiban.widget.Widgets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 診断：ウィジェットが正しく出ないときに調べる画面。
 * - 保存してある帯の絵を、ウィジェットと同じように並べて見る（ここでも白ければ描く段階、ここでは正しければホームアプリに渡す段階の問題）
 * - 描画の記録を見る・コピーする
 */
class DiagnosticsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { KeijibanTheme { DiagnosticsScreen(onBack = { finish() }) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showing by remember { mutableIntStateOf(-1) }
    var reload by remember { mutableIntStateOf(0) }
    var logText by remember { mutableStateOf(DebugLog.read()) }

    if (showing >= 0) {
        BackHandler { showing = -1 }
        StripsScreen(showing, onBack = { showing = -1 })
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("診断") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "ウィジェットの表示がおかしいときに使います。「帯を見る」で、ウィジェット用に保存してある絵をそのまま並べます。" +
                    "ここでも白ければ絵を作る段階、ここでは正しければホーム画面に渡す段階の問題です。",
                style = MaterialTheme.typography.bodySmall,
            )
            val ids = remember(reload) { Widgets.allIds(context).toList() }
            if (ids.isEmpty()) Text("ウィジェットは置かれていません")
            ids.forEach { id ->
                val summary = remember(reload, id) { widgetSummary(context, id) }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(summary, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { showing = id }) { Text("帯を見る") }
                            OutlinedButton(onClick = {
                                Toast.makeText(context, "描き直しています…", Toast.LENGTH_SHORT).show()
                                scope.launch {
                                    Widgets.render(context.applicationContext, id)
                                    reload++
                                    logText = DebugLog.read()
                                    Toast.makeText(context, "描き直しました", Toast.LENGTH_SHORT).show()
                                }
                            }) { Text("描き直す") }
                        }
                    }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("記録", style = MaterialTheme.typography.titleMedium)
            Text(
                "ウィジェットを描いた流れの記録です（掲示物の名前や中身は入っていません）。おかしくなったら「コピー」して送ってください。",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val text = header(context) + "\n" + ids.joinToString("\n") { widgetSummary(context, it) } + "\n\n" + DebugLog.read().takeLast(30_000)
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("掲示板の記録", text))
                    Toast.makeText(context, "コピーしました", Toast.LENGTH_SHORT).show()
                }) { Text("コピー") }
                OutlinedButton(onClick = { logText = DebugLog.read(); reload++ }) { Text("読み直す") }
                OutlinedButton(onClick = { DebugLog.clear(); logText = "" }) { Text("消す") }
            }
            SelectionContainer {
                Text(
                    logText.takeLast(20_000).ifEmpty { "（まだ記録はありません）" },
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    modifier = Modifier.fillMaxWidth().background(Color(0x11000000)).padding(8.dp),
                )
            }
        }
    }
}

private fun header(context: android.content.Context): String {
    val dm = context.resources.displayMetrics
    return "掲示板 ${BuildConfig.VERSION_NAME} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) / " +
        "画面 ${dm.widthPixels}x${dm.heightPixels} density=${dm.density}"
}

/** ウィジェット 1 つの状態（種類・帯の数・ファイルがそろっているか・ホームアプリが知らせる大きさ） */
private fun widgetSummary(context: android.content.Context, id: Int): String {
    val state = Store.get(context).current()
    val config = state.widget(id)
    val item = state.item(config?.itemId)
    val sb = StringBuilder("ウィジェット $id: ${item?.type ?: "掲示物なし"}")
    val options = android.appwidget.AppWidgetManager.getInstance(context).getAppWidgetOptions(id)
    val sizes = Widgets.exactSizes(options)?.joinToString { "${it.width.toInt()}x${it.height.toInt()}" }
    sb.append("\n 大きさ(dp): ").append(sizes ?: "min ${options.getInt("appWidgetMinWidth")}x${options.getInt("appWidgetMinHeight")} max ${options.getInt("appWidgetMaxWidth")}x${options.getInt("appWidgetMaxHeight")}")
    val meta = StripStore.meta(context, id)
    if (meta != null) {
        val missing = (0 until meta.count).count { !StripStore.stripFile(context, id, meta, it).exists() }
        sb.append("\n 帯: ${meta.count} 本 (${meta.width}x${meta.stripH}) dir=${meta.dir} そろい=${meta.complete} ない帯=$missing")
        if (item != null && meta.fileName != item.fileName) sb.append("\n （中身が新しくなる前の帯）")
    } else if (item?.type != io.github.barista9409.keijiban.data.DocType.IMAGE) {
        sb.append("\n 帯: なし")
    }
    return sb.toString()
}

/** 保存してある帯を、ウィジェットと同じように縦に並べる（ないものは赤、真っ白なものは番号を赤で示す） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StripsScreen(widgetId: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val meta = remember { StripStore.meta(context, widgetId) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ウィジェット $widgetId の帯") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
            )
        },
    ) { padding ->
        if (meta == null) {
            Text("帯はありません", Modifier.padding(padding).padding(16.dp))
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            items(meta.count) { i ->
                val bmp by produceState<Bitmap?>(null, i) {
                    value = withContext(Dispatchers.IO) {
                        BitmapFactory.decodeFile(StripStore.stripFile(context, widgetId, meta, i).path)
                    }
                }
                val ratio = meta.width.toFloat() / meta.stripH
                Box(Modifier.fillMaxWidth().aspectRatio(ratio)) {
                    val b = bmp
                    if (b != null) {
                        Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    } else {
                        Box(Modifier.fillMaxSize().background(Color(0x55FF0000)))
                    }
                    val white = remember(b) { b != null && isAllWhite(b) }
                    Text(
                        "$i", fontSize = 9.sp,
                        color = if (b == null || white) Color.Red else Color(0x88000000),
                        modifier = Modifier.align(Alignment.CenterStart).padding(start = 2.dp),
                    )
                }
            }
        }
    }
}

private fun isAllWhite(b: Bitmap): Boolean {
    for (i in 0..8) for (j in 0..4) {
        if (b.getPixel((b.width - 1) * i / 8, (b.height - 1) * j / 4) != android.graphics.Color.WHITE) return false
    }
    return true
}
