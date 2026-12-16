package io.github.barista9409.keijiban.ui

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import io.github.barista9409.keijiban.BuildConfig
import io.github.barista9409.keijiban.data.DocType
import io.github.barista9409.keijiban.data.Item
import io.github.barista9409.keijiban.data.RefreshInterval
import io.github.barista9409.keijiban.data.SourceKind
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.ui.viewer.ViewerActivity
import io.github.barista9409.keijiban.update.AppUpdater
import io.github.barista9409.keijiban.widget.BoardWidgetProvider
import io.github.barista9409.keijiban.widget.Widgets
import io.github.barista9409.keijiban.work.Refresher
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** ブラウザなどの「共有」で受け取った文（URL 入りのはず）。受け取ったら URL の入力を出す */
    private val shared = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            startUpdateIfAsked(intent)
            takeShared(intent)
        }
        setContent { KeijibanTheme { MainScreen(shared.value) { shared.value = null } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        startUpdateIfAsked(intent)
        takeShared(intent)
    }

    private fun takeShared(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: return
        val url = io.github.barista9409.keijiban.data.Sources.extractUrl(text)
        if (url == null) {
            Toast.makeText(this, "共有された中に URL がありませんでした", Toast.LENGTH_LONG).show()
        } else {
            shared.value = url
        }
        intent.action = Intent.ACTION_MAIN // 画面を回したときなどに、もう一度受け取らない
    }

    override fun onResume() {
        super.onResume()
        // 「不明なアプリのインストール」を許可して戻ってきたら、止まっていた更新を続ける
        lifecycleScope.launch { AppUpdater.resumeAfterPermission(this@MainActivity) }
    }

    /** 更新の通知から開いたときは、そのまま更新を始める */
    private fun startUpdateIfAsked(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_START_UPDATE, false) == true) {
            intent.removeExtra(EXTRA_START_UPDATE)
            lifecycleScope.launch { AppUpdater.checkAndInstall(this@MainActivity) }
        }
    }

    companion object {
        const val EXTRA_START_UPDATE = "startUpdate"
    }
}

private var lastAutoCheck = 0L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(sharedUrl: String?, onSharedTaken: () -> Unit) {
    val context = LocalContext.current
    val store = remember { Store.get(context) }
    val state by store.state.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var topMenu by remember { mutableStateOf(false) }
    var deletingUnused by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // 取り込めたら、そのままホーム画面に置くか聞く（やめても一覧に残り、あとで「ホーム画面に置く」やウィジェットの設定で選べる）
    val picker = rememberSourcePicker { item -> pinWidget(context, item) }
    LaunchedEffect(sharedUrl) {
        if (sharedUrl != null) {
            picker.askUrlWith(sharedUrl)
            onSharedTaken()
        }
    }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // 開いたとき：掲示物を確認（5 分以内は省く）、アプリの新しい版も確認
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val now = System.currentTimeMillis()
        if (now - lastAutoCheck > 5 * 60_000) {
            lastAutoCheck = now
            launch { Refresher.refreshAll(context, onlyAuto = true) }
            if (AppUpdater.supported && store.current().settings.appUpdateCheck) launch { AppUpdater.check(context) }
        }
    }

    if (showSettings) {
        BackHandler { showSettings = false }
        SettingsScreen(onBack = { showSettings = false })
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("掲示板") },
                actions = {
                    IconButton(enabled = !refreshing, onClick = {
                        refreshing = true
                        scope.launch {
                            val r = Refresher.refreshAll(context)
                            refreshing = false
                            Toast.makeText(
                                context,
                                when {
                                    r.checked == 0 -> "元から更新できる掲示物がありません"
                                    r.failed > 0 -> "${r.updated} 件を新しくしました（${r.failed} 件は失敗）"
                                    r.updated > 0 -> "${r.updated} 件を新しくしました"
                                    else -> "変わりはありません"
                                },
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }) { Icon(Icons.Filled.Refresh, "すべて更新") }
                    IconButton(onClick = { showSettings = true }) { Icon(Icons.Filled.Settings, "設定") }
                    Box {
                        IconButton(onClick = { topMenu = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                        DropdownMenu(expanded = topMenu, onDismissRequest = { topMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("ウィジェットに貼っていないものを削除") },
                                onClick = { topMenu = false; deletingUnused = true },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            Box {
                ExtendedFloatingActionButton(
                    onClick = { addMenu = true },
                    icon = { Icon(Icons.Filled.Add, null) },
                    text = { Text("貼る") },
                )
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(text = { Text("写真・PDF・HTML を選ぶ") }, onClick = { addMenu = false; picker.pickFile() })
                    DropdownMenuItem(text = { Text("URL から") }, onClick = { addMenu = false; picker.askUrl() })
                }
            }
        },
    ) { padding ->
        if (deletingUnused) {
            val unused = state.items.filter { state.widgetsFor(it.id).isEmpty() }
            AlertDialog(
                onDismissRequest = { deletingUnused = false },
                title = { Text(if (unused.isEmpty()) "削除するものはありません" else "${unused.size} 件を削除しますか？") },
                text = {
                    Text(
                        if (unused.isEmpty()) "どれもウィジェットに貼ってあります。" else
                            unused.joinToString("\n") { "・${it.title}" } + "\n\n元のファイルや Web ページは消えません。",
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        deletingUnused = false
                        if (unused.isNotEmpty()) {
                            deleteItems(context, unused.map { it.id })
                            Toast.makeText(context, "${unused.size} 件を削除しました", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text(if (unused.isEmpty()) "OK" else "削除") }
                },
                dismissButton = if (unused.isEmpty()) null else ({ TextButton(onClick = { deletingUnused = false }) { Text("やめる") } }),
            )
        }
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { UpdateCard() }
            if (refreshing) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (state.items.isEmpty()) {
                item { EmptyGuide() }
            }
            items(state.items, key = { it.id }) { item ->
                ItemCard(item, widgetCount = state.widgetsFor(item.id).size)
            }
        }
    }
}

@Composable
private fun EmptyGuide() {
    Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("まだ何も貼っていません", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        Text(
            "右下の「貼る」から写真・PDF・HTML を選ぶか、ホーム画面を長押し →「ウィジェット」→「掲示板」を置いてください。" +
                "ウィジェットは長押しして端をドラッグすると、好きな大きさにできます。",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ItemCard(item: Item, widgetCount: Int) {
    val context = LocalContext.current
    val store = remember { Store.get(context) }
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val replacePicker = rememberSourcePicker(replaceId = item.id) { }

    Card(
        Modifier.fillMaxWidth().clickable { context.startActivity(ViewerActivity.intent(context, item.id)) },
        colors = CardDefaults.cardColors(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Thumbnail(item, 64.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val kind = when (item.sourceKind) {
                    SourceKind.DOCUMENT -> "ファイル"
                    SourceKind.URL -> "URL"
                    SourceKind.COPY -> "取り込んだコピー"
                }
                val type = when (item.type) {
                    DocType.PDF -> "PDF ${item.pageCount} ページ"
                    DocType.HTML -> "HTML"
                    DocType.IMAGE -> "写真"
                }
                Text("$type・$kind・ウィジェット $widgetCount 個", style = MaterialTheme.typography.bodySmall)
                Text(
                    "更新 ${formatTime(item.updatedAt)}" + if (item.canRefresh) "（確認 ${formatTime(item.checkedAt)}${if (!item.autoRefresh) "・自動更新なし" else ""}）" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
                item.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (refreshing) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
            }
            IconButton(onClick = { deleting = true }) { Icon(Icons.Filled.Delete, "削除") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "メニュー") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("ホーム画面に置く") }, onClick = { menu = false; pinWidget(context, item) })
                    if (item.canRefresh) {
                        DropdownMenuItem(text = { Text("今すぐ元から更新") }, onClick = {
                            menu = false
                            refreshing = true
                            scope.launch {
                                val r = Refresher.refreshAll(context, onlyId = item.id)
                                refreshing = false
                                Toast.makeText(context, if (r.updated > 0) "新しくしました" else if (r.failed > 0) "更新できませんでした" else "変わりはありません", Toast.LENGTH_SHORT).show()
                            }
                        })
                        DropdownMenuItem(
                            text = { Text(if (item.autoRefresh) "自動更新をやめる" else "自動更新する") },
                            onClick = { menu = false; store.updateItem(item.id) { it.copy(autoRefresh = !it.autoRefresh) } },
                        )
                    }
                    DropdownMenuItem(text = { Text("名前を変える") }, onClick = { menu = false; renaming = true })
                    DropdownMenuItem(text = { Text("別のファイルに差し替え") }, onClick = { menu = false; replacePicker.pickFile() })
                    DropdownMenuItem(text = { Text("別の URL に差し替え") }, onClick = { menu = false; replacePicker.askUrl() })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("削除") }, onClick = { menu = false; deleting = true })
                }
            }
        }
    }

    if (renaming) {
        var text by remember { mutableStateOf(item.title) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("名前を変える") },
            text = { OutlinedTextField(text, { text = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    renaming = false
                    store.updateItem(item.id) { it.copy(title = text.trim().ifBlank { it.title }) }
                    Widgets.refresh(context, item.id)
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("やめる") } },
        )
    }
    if (deleting) DeleteItemDialog(item, widgetCount) { deleting = false }
}

/** ホーム画面にウィジェットを置くよう頼む（置けたら、この掲示物を割り当てる） */
private fun pinWidget(context: android.content.Context, item: Item) {
    val manager = AppWidgetManager.getInstance(context)
    if (!manager.isRequestPinAppWidgetSupported) {
        Toast.makeText(context, "このホームアプリでは使えません。ホーム画面を長押しして「ウィジェット」から置いてください", Toast.LENGTH_LONG).show()
        return
    }
    val callback = android.app.PendingIntent.getBroadcast(
        context, item.id.hashCode(),
        Intent(context, BoardWidgetProvider::class.java)
            .setAction(BoardWidgetProvider.ACTION_PINNED)
            .putExtra(BoardWidgetProvider.EXTRA_ITEM_ID, item.id),
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0),
    )
    manager.requestPinAppWidget(ComponentName(context, BoardWidgetProvider::class.java), null, callback)
}

/** アプリの更新の案内。一覧でも設定でも同じものを出し、その場で最後まで進められる */
@Composable
fun UpdateCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by AppUpdater.state.collectAsState()
    val release = when (val s = state) {
        is AppUpdater.State.Available -> s.release
        is AppUpdater.State.Downloading -> s.release
        is AppUpdater.State.Failed -> s.release
        else -> null
    }
    if (release == null && state !is AppUpdater.State.NeedsPermission && state !is AppUpdater.State.Installing) return
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp)) {
            when (val s = state) {
                is AppUpdater.State.Available -> {
                    Text("新しい版 ${s.release.versionName} があります", style = MaterialTheme.typography.titleMedium)
                    if (s.release.notes.isNotBlank()) Text(s.release.notes, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = { scope.launch { AppUpdater.downloadAndInstall(context, s.release) } }) { Text("アップデート") }
                }
                is AppUpdater.State.Downloading -> {
                    Text("ダウンロード中…")
                    LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                }
                is AppUpdater.State.Installing -> Text("インストール中…")
                is AppUpdater.State.NeedsPermission -> {
                    Text("新しい版 ${s.release.versionName} を入れるには、最初の 1 回だけ「この提供元のアプリを許可」をオンにしてください", style = MaterialTheme.typography.bodyMedium)
                    Text("オンにして戻ってくると、そのまま更新が始まります", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        context.startActivity(
                            Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                        )
                    }) { Text("許可の画面を開く") }
                }
                is AppUpdater.State.Failed -> {
                    Text(s.message, color = MaterialTheme.colorScheme.error)
                    if (s.release != null) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { scope.launch { AppUpdater.downloadAndInstall(context, s.release) } }) { Text("もう一度") }
                    }
                }
                else -> Unit
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { Store.get(context) }
    val state by store.state.collectAsState()
    val settings = state.settings
    val update by AppUpdater.state.collectAsState()
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("設定") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "戻る") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("掲示物の自動更新", style = MaterialTheme.typography.titleMedium)
            Text(
                "元のファイルや URL の中身が変わったら、ウィジェットも新しくします。アプリを開いたときにも確認します。",
                style = MaterialTheme.typography.bodySmall,
            )
            RefreshInterval.entries.forEach { interval ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        store.updateSettings { it.copy(refreshInterval = interval) }
                        Refresher.schedule(context)
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = settings.refreshInterval == interval, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Text(interval.label)
                }
            }
            SwitchRow("Wi-Fi のときだけ", settings.refreshWifiOnly) { v ->
                store.updateSettings { it.copy(refreshWifiOnly = v) }
                Refresher.schedule(context)
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("アプリのアップデート", style = MaterialTheme.typography.titleMedium)
            Text("今の版：${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyMedium)
            SwitchRow("1 日 1 回、新しい版を確認する", settings.appUpdateCheck) { v ->
                store.updateSettings { it.copy(appUpdateCheck = v) }
                AppUpdater.schedule(context)
            }
            Button(enabled = AppUpdater.supported && update !is AppUpdater.State.Checking, onClick = {
                scope.launch {
                    val r = AppUpdater.check(context)
                    if (r == null && AppUpdater.state.value is AppUpdater.State.UpToDate) {
                        Toast.makeText(context, "最新の版です", Toast.LENGTH_SHORT).show()
                    }
                }
            }) { Text("今すぐ確認") }
            when (val s = update) {
                is AppUpdater.State.Failed -> if (s.release == null) Text(s.message, color = MaterialTheme.colorScheme.error)
                is AppUpdater.State.Checking -> Text("確認中…")
                else -> Unit
            }
            UpdateCard()
            if (!AppUpdater.supported) Text("（デバッグ版のため使えません）", style = MaterialTheme.typography.bodySmall)

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("診断", style = MaterialTheme.typography.titleMedium)
            Text("ウィジェットの表示がおかしいときに、原因を調べるための画面です。", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                context.startActivity(Intent(context, io.github.barista9409.keijiban.debug.DiagnosticsActivity::class.java))
            }) { Text("診断を開く") }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
