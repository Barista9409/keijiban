package io.github.barista9409.keijiban.ui

import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.barista9409.keijiban.data.Background
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.Sources
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.render.DocRenderer
import io.github.barista9409.keijiban.render.Previews
import io.github.barista9409.keijiban.data.TextSize
import io.github.barista9409.keijiban.widget.Widgets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun KeijibanTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme(primary = Color(0xFF8D6E63), secondary = Color(0xFFC8A27A))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

/**
 * 掲示物を選ぶ・取り込むための部品。
 * pickFile() でファイル選択、askUrl() で URL 入力を出す（askUrlWith は入力欄に URL を入れた状態で出す）。取り込めたら onImported が呼ばれる。
 */
class SourcePickerState internal constructor(
    val pickFile: () -> Unit,
    val askUrl: () -> Unit,
    val askUrlWith: (String) -> Unit,
    val busy: Boolean,
)

@Composable
fun rememberSourcePicker(replaceId: String? = null, onImported: (Item) -> Unit): SourcePickerState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var urlDialog by remember { mutableStateOf(false) }
    var urlInitial by remember { mutableStateOf<String?>(null) }

    fun run(block: suspend () -> Item) {
        busy = true
        scope.launch {
            try {
                val item = block()
                Widgets.refresh(context, item.id)
                onImported(item)
            } catch (e: Exception) {
                Toast.makeText(context, "取り込めませんでした：${Sources.friendlyMessage(e)}", Toast.LENGTH_LONG).show()
            } finally {
                busy = false
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run { Sources.importDocument(context, uri, replaceId) }
    }

    if (urlDialog) {
        UrlDialog(
            initial = urlInitial,
            onDismiss = { urlDialog = false },
            onOk = { url -> urlDialog = false; run { Sources.importUrl(context, url, replaceId) } },
        )
    }
    if (busy) {
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text("取り込み中…") },
            text = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() } },
        )
    }
    return SourcePickerState(
        pickFile = { launcher.launch(arrayOf("image/*", "application/pdf", "text/html")) },
        askUrl = { urlInitial = null; urlDialog = true },
        askUrlWith = { urlInitial = it; urlDialog = true },
        busy = busy,
    )
}

@Composable
private fun UrlDialog(initial: String?, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var text by remember { mutableStateOf(initial.orEmpty()) }
    val url = Sources.extractUrl(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("URL から貼る") },
        text = {
            Column {
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    label = { Text("URL") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Web ページ・写真・PDF の URL のほか、Google ドライブ・スプレッドシート・ドキュメントの共有リンクも使えます" +
                        "（共有を「リンクを知っている全員」にしておいてください）。元が更新されると、こちらも自動で新しくなります。\n" +
                        "ブラウザで開いているページは、ブラウザの「共有」から「掲示板」を選んでも貼れます。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = url != null, onClick = { url?.let(onOk) }) { Text("貼る") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("やめる") } },
    )
}

/**
 * 掲示物を消す。貼っていたウィジェットは空になる（タップで選び直せる）。
 * 端末のファイルは消さず、読む許可だけ返す
 */
fun deleteItems(context: android.content.Context, ids: Collection<String>) {
    val store = Store.get(context)
    ids.forEach { id ->
        val item = store.current().item(id) ?: return@forEach
        if (item.sourceKind == io.github.barista9409.keijiban.data.SourceKind.DOCUMENT) {
            try {
                context.contentResolver.releasePersistableUriPermission(
                    android.net.Uri.parse(item.source), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (e: Exception) {
            }
        }
        store.removeItem(id)
    }
    Widgets.refresh(context)
}

/** 掲示物を消す前の確認 */
@Composable
fun DeleteItemDialog(item: Item, widgetCount: Int, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("「${item.title}」を削除しますか？") },
        text = {
            Text(
                (if (widgetCount > 0) "貼っているウィジェット（$widgetCount 個）は空になります。" else "") +
                    when (item.sourceKind) {
                        io.github.barista9409.keijiban.data.SourceKind.URL -> "元の Web ページには影響しません。"
                        else -> "元のファイルは消えません。"
                    },
            )
        },
        confirmButton = { TextButton(onClick = { deleteItems(context, listOf(item.id)); onDismiss() }) { Text("削除") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("やめる") } },
    )
}

/** 掲示物の小さな見本 */
@Composable
fun Thumbnail(item: Item, size: Dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val px = with(androidx.compose.ui.platform.LocalDensity.current) { size.roundToPx() }
    val bitmap by produceState<Bitmap?>(null, item.fileName, item.viewState, px) {
        value = try {
            Previews.render(
                context, item, px, px,
                DocRenderer.WidgetStyle(fill = true, align = 0f, background = Background.WHITE.argb, cornerRadiusPx = 0f, page = 0),
                textSize = TextSize.TINY, followViewer = false,
            )
        } catch (e: Exception) {
            null
        }
    }
    Box(modifier.size(size).clip(RoundedCornerShape(8.dp)).background(Color(0xFFE0E0E0))) {
        bitmap?.let { Image(it.asImageBitmap(), contentDescription = null, modifier = Modifier.size(size)) }
    }
}

private val dateFormat = SimpleDateFormat("M/d HH:mm", Locale.JAPAN)
fun formatTime(ms: Long): String = if (ms <= 0) "—" else dateFormat.format(Date(ms))
