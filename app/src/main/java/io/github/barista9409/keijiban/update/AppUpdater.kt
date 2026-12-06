package io.github.barista9409.keijiban.update

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.barista9409.keijiban.BuildConfig
import io.github.barista9409.keijiban.R
import io.github.barista9409.keijiban.data.Store
import io.github.barista9409.keijiban.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * アプリ自身の更新。GitHub Releases の update.json を見て、新しい版があれば
 * ダウンロード → SHA-256・パッケージ名・署名・版を確かめて → PackageInstaller で入れる。
 */
object AppUpdater {
    const val CHANNEL_ID = "app-update"
    private const val WORK_NAME = "app-update-check"
    private const val NOTIFY_ID = 1

    data class Release(
        val versionName: String,
        val versionCode: Long,
        val apkUrl: String,
        val sha256: String,
        val notes: String,
    )

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: Release) : State
        data class Downloading(val release: Release, val progress: Float) : State
        data class Failed(val message: String, val release: Release? = null) : State
        /** 「不明なアプリのインストール」の許可待ち。許可して戻ってきたら、そのまま続ける */
        data class NeedsPermission(val release: Release) : State
        data object Installing : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** デバッグ版はパッケージ名が違うので、アプリ内更新は使えない */
    val supported: Boolean get() = !BuildConfig.DEBUG

    fun currentVersionCode(context: Context): Long =
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))

    fun parseRelease(json: String): Release {
        val o = JSONObject(json)
        return Release(
            versionName = o.getString("versionName"),
            versionCode = o.getLong("versionCode"),
            apkUrl = o.getString("apkUrl"),
            sha256 = o.getString("sha256").lowercase(),
            notes = o.optString("notes", ""),
        )
    }

    /** 新しい版を確かめる。あれば Release を返す */
    suspend fun check(context: Context): Release? = withContext(Dispatchers.IO) {
        if (!supported) {
            _state.value = State.Failed("デバッグ版ではアプリ内アップデートは使えません")
            return@withContext null
        }
        _state.value = State.Checking
        try {
            val text = httpGet(BuildConfig.UPDATE_URL)
            val release = parseRelease(text)
            if (release.versionCode > currentVersionCode(context)) {
                _state.value = State.Available(release)
                release
            } else {
                _state.value = State.UpToDate
                null
            }
        } catch (e: Exception) {
            _state.value = State.Failed("確認できませんでした：${e.message ?: e.javaClass.simpleName}")
            null
        }
    }

    /** ダウンロードして入れる */
    suspend fun downloadAndInstall(context: Context, release: Release) = withContext(Dispatchers.IO) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            _state.value = State.NeedsPermission(release)
            return@withContext
        }
        lastRelease = release
        try {
            _state.value = State.Downloading(release, 0f)
            val apk = download(context, release)
            verify(context, apk, release)
            _state.value = State.Installing
            install(context, apk)
        } catch (e: Exception) {
            _state.value = State.Failed(e.message ?: e.javaClass.simpleName, release)
        }
    }

    /** 許可の画面から戻ってきたとき：許可されていれば、止まっていた更新を続ける */
    suspend fun resumeAfterPermission(context: Context) {
        val s = _state.value as? State.NeedsPermission ?: return
        if (context.packageManager.canRequestPackageInstalls()) downloadAndInstall(context, s.release)
    }

    /** 確認から入れるまでを一度に行う（通知から開いたとき） */
    suspend fun checkAndInstall(context: Context) {
        val release = (_state.value as? State.Available)?.release ?: check(context) ?: return
        downloadAndInstall(context, release)
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 30_000
            setRequestProperty("User-Agent", "Keijiban-Android")
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            if (conn.responseCode !in 200..299) throw IOException("サーバーのエラー（${conn.responseCode}）")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun download(context: Context, release: Release): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "keijiban-${release.versionName}.apk")
        val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "Keijiban-Android")
        }
        try {
            if (conn.responseCode !in 200..299) throw IOException("ダウンロードできませんでした（${conn.responseCode}）")
            val total = conn.contentLengthLong
            var done = 0L
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) _state.value = State.Downloading(release, done.toFloat() / total)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        return file
    }

    /** SHA-256・パッケージ名・版・署名を確かめる */
    private fun verify(context: Context, apk: File, release: Release) {
        val md = MessageDigest.getInstance("SHA-256")
        apk.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val hash = md.digest().joinToString("") { "%02x".format(it) }
        if (hash != release.sha256) throw IOException("ダウンロードしたファイルが壊れています（SHA-256 不一致）")

        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: throw IOException("APK を読めませんでした")
        if (archive.packageName != context.packageName) throw IOException("別のアプリの APK です")
        if (PackageInfoCompat.getLongVersionCode(archive) <= currentVersionCode(context)) throw IOException("今の版より新しくありません")
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (signatures(archive) != signatures(installed)) throw IOException("署名が違います（入れられません）")
    }

    @SuppressLint("PackageManagerGetSignatures")
    private fun signatures(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.let { si ->
                if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION") info.signatures
        }
        return sigs.orEmpty().map { it.toCharsString() }.toSet()
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(context, InstallResultReceiver::class.java)
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(context, sessionId, intent, flags or PendingIntent.FLAG_UPDATE_CURRENT)
            session.commit(pi.intentSender)
        }
    }

    /** 最後に入れようとした版（インストールをやめたときに「もう一度」を出すため） */
    @Volatile private var lastRelease: Release? = null

    internal fun onInstallFailed(message: String) {
        _state.value = State.Failed(message, lastRelease)
    }

    // ---------- 定期確認 ----------

    fun schedule(context: Context) {
        val wm = WorkManager.getInstance(context)
        if (!supported || !Store.get(context).current().settings.appUpdateCheck) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun notifyAvailable(context: Context, release: Release) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        // 通知を押したら、そのまま更新を始める
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_START_UPDATE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("掲示板 ${release.versionName} があります")
            .setContentText("タップすると更新します")
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(release.notes, "タップすると更新します").filter { it.isNotBlank() }.joinToString("\n")))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, n)
    }
}

class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        AppUpdater.check(applicationContext)?.let { AppUpdater.notifyAvailable(applicationContext, it) }
        return Result.success()
    }
}

/** PackageInstaller の結果を受け取る */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // 入れ替わるとアプリが再起動する
            PackageInstaller.STATUS_FAILURE_ABORTED -> AppUpdater.onInstallFailed("インストールをやめました")
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "入れられませんでした"
                AppUpdater.onInstallFailed("インストールに失敗：$msg")
                Toast.makeText(context, "インストールに失敗：$msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
