package io.github.barista9409.keijiban.debug

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 不具合を調べるための記録（端末の中だけ。files/debug.log）。
 * ウィジェットの描画の流れ（大きさ・描き直しの回数・描けなかった所など）を書く。
 * 掲示物の名前や中身は書かない（設定の「診断」から見て、コピーして送ってもらう）
 */
object DebugLog {
    private const val MAX_BYTES = 200_000L
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.JAPAN)
    private var file: File? = null

    fun init(context: Context) {
        file = File(context.filesDir, "debug.log")
    }

    @Synchronized
    fun log(message: String) {
        Log.i("Keijiban", message)
        val f = file ?: return
        try {
            if (f.length() > MAX_BYTES) {
                // 古い半分を捨てる
                val keep = f.readText().takeLast((MAX_BYTES / 2).toInt())
                f.writeText(keep.substringAfter('\n'))
            }
            f.appendText("${time.format(Date())} $message\n")
        } catch (_: Exception) {
        }
    }

    fun error(message: String, e: Throwable) = log("$message: ${e.javaClass.simpleName}: ${e.message}")

    @Synchronized
    fun read(): String = try {
        file?.takeIf { it.exists() }?.readText() ?: ""
    } catch (e: Exception) {
        ""
    }

    @Synchronized
    fun clear() {
        file?.delete()
    }
}
