package com.dvaosem.nakupy.ui

import android.app.Activity
import android.content.Context
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * In-app updates from GitHub Releases of dvaosem/nakupy.
 * CI publishes every build as release "build-<run number>" with nakupy.apk attached,
 * and the app's versionCode is the same run number.
 */
// Updates install through PackageInstaller (silent on Android 12+ when this app is the installer of record; test 17).
object UpdateManager {

    private const val REPO = "dvaosem/nakupy"
    private const val TAG = "UpdateManager"

    data class Release(val build: Int, val apkUrl: String, val notes: String)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun currentBuild(ctx: Context): Int {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
    }

    @Volatile var lastError: String = ""

    /** Latest published release, or null when it can't be reached. Tries the API, then the plain github.com redirect (no rate limit). */
    fun latest(): Release? {
        lastError = ""
        viaApi()?.let { return it }
        val apiErr = lastError
        viaRedirect()?.let { lastError = ""; return it }
        lastError = "$apiErr / $lastError".trim(' ', '/')
        return null
    }

    private fun viaApi(): Release? = try {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "NK28")
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) { lastError = "API ${r.code}"; return null }
            val j = JSONObject(r.body?.string() ?: return null)
            val build = j.optString("tag_name").removePrefix("build-").toIntOrNull() ?: return null
            val assets = j.optJSONArray("assets") ?: return null
            var url: String? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); break }
            }
            Release(build, url ?: return null, j.optString("body").take(300))
        }
    } catch (e: Exception) {
        Log.e(TAG, "latest failed", e); lastError = "API " + (e.javaClass.simpleName); null
    }

    private fun viaRedirect(): Release? = try {
        val noFollow = client.newBuilder().followRedirects(false).build()
        val req = Request.Builder()
            .url("https://github.com/$REPO/releases/latest")
            .header("User-Agent", "NK28")
            .build()
        noFollow.newCall(req).execute().use { r ->
            val loc = r.header("Location") ?: run { lastError = "web ${r.code}"; return null }
            val build = loc.substringAfterLast("/").removePrefix("build-").toIntOrNull() ?: run { lastError = "web tag"; return null }
            Release(build, "https://github.com/$REPO/releases/latest/download/nakupy.apk", "")
        }
    } catch (e: Exception) {
        Log.e(TAG, "redirect failed", e); lastError = "web " + (e.javaClass.simpleName); null
    }

    /** Downloads the APK into cache/updates; reports progress 0..100. */
    fun download(ctx: Context, url: String, onProgress: (Int) -> Unit): File? = try {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "nakupy.apk")
        val req = Request.Builder().url(url).header("User-Agent", "NK28").build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val body = r.body ?: return null
            val total = body.contentLength()
            var done = 0L; var last = -1
            body.byteStream().use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt()
                            if (p != last) { last = p; onProgress(p) }
                        }
                    }
                }
            }
        }
        out
    } catch (e: Exception) {
        Log.e(TAG, "download failed", e); null
    }

    /** Android requires the user to allow installs from this app once. */
    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(activity: Activity) {
        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${activity.packageName}")))
    }

    /**
     * Installs through PackageInstaller. On Android 12+ an update of an app that this app installed itself
     * is applied without a confirmation dialog; otherwise (first time, older Android) the system shows its normal prompt.
     * Falls back to the plain VIEW intent when the session cannot be created.
     */
    fun installSession(activity: Activity, apk: File) {
        try {
            val pi = activity.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(activity.packageName)
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val sid = pi.createSession(params)
            pi.openSession(sid).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("nakupy.apk", 0, apk.length()).use { out ->
                        input.copyTo(out); session.fsync(out)
                    }
                }
                val intent = Intent(activity, InstallResultReceiver::class.java).setPackage(activity.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(PendingIntent.getBroadcast(activity, sid, intent, flags).intentSender)
            }
        } catch (e: Exception) {
            Log.e(TAG, "session install failed, falling back", e)
            install(activity, apk)
        }
    }

    fun install(activity: Activity, apk: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
