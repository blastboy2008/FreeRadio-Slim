package com.freeradio.slim

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class AppUpdate(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val notes: String
)

class AppUpdater(private val context: Context) {
    companion object {
        const val UPDATE_MANIFEST_URL =
            "https://raw.githubusercontent.com/blastboy2008/FreeRadio-Slim/main/update.json"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    fun check(): AppUpdate? {
        val request = Request.Builder()
            .url(UPDATE_MANIFEST_URL)
            .header("User-Agent", "FreeRadio-Slim-Android")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Сервер обновлений ответил HTTP ${response.code}")
            val json = JSONObject(response.body?.string() ?: throw IOException("Пустой ответ сервера"))
            val update = AppUpdate(
                versionCode = json.getLong("versionCode"),
                versionName = json.optString("versionName", "Новая версия"),
                apkUrl = json.getString("apkUrl"),
                notes = json.optString("notes", "")
            )
            if (!update.apkUrl.startsWith("https://")) throw IOException("Ссылка на APK должна использовать HTTPS")
            @Suppress("DEPRECATION")
            val current = context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
            return update.takeIf { it.versionCode > current }
        }
    }

    fun downloadAndInstall(update: AppUpdate, onProgress: (Int) -> Unit) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apk = File(dir, "freeradio-update.apk")
        val request = Request.Builder().url(update.apkUrl)
            .header("User-Agent", "FreeRadio-Slim-Android").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Не удалось скачать APK: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Пустой APK-файл")
            val total = body.contentLength()
            body.byteStream().use { input ->
                apk.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    var received = 0L
                    while (input.read(buffer).also { read = it } >= 0) {
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        received += read
                        if (total > 0) onProgress(((received * 100) / total).toInt().coerceIn(0, 100))
                    }
                }
            }
        }
        if (apk.length() < 100_000) {
            apk.delete()
            throw IOException("Скачанный файл слишком мал и не похож на APK")
        }
        onProgress(100)
        install(apk)
    }

    private fun install(apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settings)
            throw IOException("Разрешите установку неизвестных приложений для FreeRadio-Slim и повторите скачивание")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}
