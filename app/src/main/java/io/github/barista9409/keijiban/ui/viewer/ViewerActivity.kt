package io.github.barista9409.keijiban.ui.viewer

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.barista9409.keijiban.data.DocType
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.work.Refresher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 原本を開く画面 */
class ViewerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val itemId = intent.getStringExtra(EXTRA_ITEM) ?: return finish()
        val page = intent.getIntExtra(EXTRA_PAGE, 0)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                ViewerScreen(itemId, page, onClose = { finish() })
            }
        }
    }

    fun setBarsVisible(visible: Boolean) {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (visible) c.show(WindowInsetsCompat.Type.systemBars()) else c.hide(WindowInsetsCompat.Type.systemBars())
    }

    companion object {
        private const val EXTRA_ITEM = "item"
        private const val EXTRA_PAGE = "page"

        fun intent(context: Context, itemId: String, page: Int = 0): Intent =
            Intent(context, ViewerActivity::class.java)
                .putExtra(EXTRA_ITEM, itemId)
                .putExtra(EXTRA_PAGE, page)
    }
}

@Composable
private fun ViewerScreen(itemId: String, initialPage: Int, onClose: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val activity = context as ViewerActivity
    val store = remember { Store.get(context) }
    val state by store.state.collectAsState()
    val item = state.item(itemId)
    var showUi by remember { mutableStateOf(true) }
    var page by remember { mutableIntStateOf(initialPage) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(showUi) { activity.setBarsVisible(showUi) }
    LaunchedEffect(item == null) { if (item == null) onClose() }
    if (item == null) return

    // 中身が更新されたら（ファイル名が変わる）開き直す
    var source by remember { mutableStateOf<DocSource?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(item.fileName) {
        error = null
        if (item.type == DocType.HTML) return@LaunchedEffect
        val opened = withContext(Dispatchers.IO) {
            try {
                DocSource.open(store.fileOf(item), item.type)
            } catch (e: Exception) {
                error = "開けませんでした：${e.message}"
                null
            }
        }
        val old = source
        source = opened
        old?.close()
    }
    DisposableEffect(Unit) { onDispose { source?.close() } }

    // 上のバー（ステータスバーを含む）と下のナビゲーションバーの高さ。文書がその裏に隠れないようにする
    val density = LocalDensity.current
    val navBottom = WindowInsets.navigationBars.getBottom(density).toFloat()
    var barHeight by remember { mutableFloatStateOf(with(density) { 80.dp.toPx() }) }
    var reservedBottom by remember { mutableFloatStateOf(0f) }
    if (navBottom > reservedBottom) reservedBottom = navBottom

    // HTML：閉じるとき・ほかの画面に移るときに、表示の状態を保存する（ウィジェットもその状態で描く）
    val html = remember { HtmlHolder() }
    val close: () -> Unit = if (item.type == DocType.HTML) ({ html.save(context, item.id) { onClose() } }) else onClose
    if (item.type == DocType.HTML) {
        BackHandler { close() }
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_PAUSE) html.save(context, item.id) }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0xFF202020))) {
        val src = source
        if (item.type == DocType.HTML) {
            // ページの中のタップ（タブなど）を使うので、上のバーは出したまま、その下に表示する
            HtmlView(
                item, store.fileOf(item), html,
                Modifier.fillMaxSize()
                    .padding(top = with(density) { barHeight.toDp() })
                    .navigationBarsPadding(),
            )
        } else if (src != null) {
            androidx.compose.runtime.key(src) {
                ZoomableDocument(
                    source = src,
                    initialPage = if (item.type == DocType.PDF) initialPage else 0,
                    onTap = { showUi = !showUi },
                    onPageChanged = { page = it },
                    topInset = if (showUi) barHeight else 0f,
                    bottomInset = if (showUi) navBottom else 0f,
                    reservedTop = barHeight,
                    reservedBottom = reservedBottom,
                )
            }
        } else if (error != null) {
            Text(error!!, color = Color.White, modifier = Modifier.align(Alignment.Center).padding(24.dp))
        } else {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }

        AnimatedVisibility(
            showUi || item.type == DocType.HTML, enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).onSizeChanged { if (it.height > 0) barHeight = it.height.toFloat() },
        ) {
            TopBar(
                item = item,
                pageText = if (item.pageCount > 1) "${page + 1} / ${item.pageCount}" else null,
                refreshing = refreshing,
                onBack = close,
                onRefresh = {
                    refreshing = true
                    scope.launch {
                        val r = Refresher.refreshAll(context, onlyId = item.id)
                        refreshing = false
                        val msg = when {
                            r.updated > 0 -> "新しくしました"
                            r.failed > 0 -> store.current().item(item.id)?.lastError ?: "更新できませんでした"
                            else -> "変わりはありません"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                },
                onOpenWith = { openWith(context, store.fileOf(item), item, share = false) },
                onShare = { openWith(context, store.fileOf(item), item, share = true) },
            )
        }
    }
}

@Composable
private fun TopBar(
    item: Item,
    pageText: String?,
    refreshing: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenWith: () -> Unit,
    onShare: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color(0xCC000000))
            .statusBarsPadding()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る", tint = Color.White) }
        Text(
            item.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
        )
        if (pageText != null) Text(pageText, color = Color.White, modifier = Modifier.padding(horizontal = 8.dp))
        if (refreshing) CircularProgressIndicator(Modifier.padding(8.dp).then(Modifier), strokeWidth = 2.dp)
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "メニュー", tint = Color.White) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (item.canRefresh) {
                    DropdownMenuItem(text = { Text("元から更新") }, onClick = { menu = false; onRefresh() })
                }
                DropdownMenuItem(text = { Text("ほかのアプリで開く") }, onClick = { menu = false; onOpenWith() })
                DropdownMenuItem(text = { Text("送る・共有") }, onClick = { menu = false; onShare() })
            }
        }
    }
}

/** ほかのアプリで開く／共有する（分かりやすい名前のコピーを作って渡す） */
private fun openWith(context: Context, file: File, item: Item, share: Boolean) {
    try {
        val (ext, mime) = when (item.type) {
            DocType.PDF -> "pdf" to "application/pdf"
            DocType.HTML -> "html" to "text/html"
            DocType.IMAGE -> "jpg" to "image/*"
        }
        val dir = File(context.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val safe = item.title.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "keijiban" }
        val copy = File(dir, "$safe.$ext")
        file.copyTo(copy, overwrite = true)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", copy)
        val intent = if (share) {
            Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
        } else {
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, if (share) "送る" else "開くアプリ"))
    } catch (e: Exception) {
        Toast.makeText(context, "開けませんでした：${e.message}", Toast.LENGTH_SHORT).show()
    }
}
