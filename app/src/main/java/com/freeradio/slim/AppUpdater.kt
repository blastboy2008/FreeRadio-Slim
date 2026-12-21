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
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class AppUpdate(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val notes: String,
    val sha256: String = ""
)

class AppUpdater(private val context: Context) {
    companion object {
        // The release workflow attaches update.json and the APK to each GitHub Release.
        const val UPDATE_MANIFEST_URL =
            "https://github.com/blastboy2008/FreeRadio-Slim/releases/latest/download/update.json"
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
            if (!response.isSuccessful) {
                throw IOException("GitHub Releases ответил HTTP ${response.code}. Возможно, релиз ещё не опубликован.")
            }

            val json = JSONObject(response.body?.string() ?: throw IOException("Пустой ответ сервера"))
            val update = AppUpdate(
                versionCode = json.getLong("versionCode"),
                versionName = json.optString("versionName", "Новая версия"),
                apkUrl = json.getString("apkUrl"),
                notes = json.optString("notes", ""),
                sha256 = json.optString("sha256", "")
            )

            val apkUri = Uri.parse(update.apkUrl)
            if (apkUri.scheme != "https" || apkUri.host != "github.com") {
                throw IOException("Ссылка на APK должна вести на GitHub по HTTPS")
            }
            if (update.sha256.isNotBlank() && !update.sha256.matches(Regex("(?i)[0-9a-f]{64}"))) {
                throw IOException("Некорректная контрольная сумма APK в update.json")
            }

            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val currentVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode.toLong()
            }
            return update.takeIf { it.versionCode > currentVersionCode }
        }
    }

    fun downloadAndInstall(update: AppUpdate, onProgress: (Int) -> Unit) {
        ensureInstallPermission()
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val partialApk = File(dir, "freeradio-update.apk.part")
        val apk = File(dir, "freeradio-update.apk")
        partialApk.delete()

        val request = Request.Builder()
            .url(update.apkUrl)
            .header("User-Agent", "FreeRadio-Slim-Android")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Не удалось скачать APK: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Пустой APK-файл")
            val total = body.contentLength()
            body.byteStream().use { input ->
                partialApk.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        received += read
                        if (total > 0) {
                            onProgress(((received * 100) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
        }

        if (partialApk.length() < 100_000) {
            partialApk.delete()
            throw IOException("Скачанный файл слишком мал и не похож на APK")
        }

        if (update.sha256.isNotBlank()) {
            val actualSha256 = sha256(partialApk)
            if (!actualSha256.equals(update.sha256, ignoreCase = true)) {
                partialApk.delete()
                throw IOException("Контрольная сумма APK не совпала. Установка отменена.")
            }
        }

        if (apk.exists() && !apk.delete()) {
            partialApk.delete()
            throw IOException("Не удалось заменить предыдущий файл обновления")
        }
        if (!partialApk.renameTo(apk)) {
            partialApk.delete()
            throw IOException("Не удалось подготовить APK к установке")
        }

        onProgress(100)
        install(apk)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun ensureInstallPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settings = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settings)
            throw IOException("Разрешите установку неизвестных приложений для FreeRadio-Slim и повторите скачивание")
        }
    }

    private fun install(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }
}
