package com.shosho.videodownloader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Whole-app self-update from this repo's GitHub releases (separate from
 * Engine.updateYtDlp, which only refreshes the bundled yt-dlp).
 *
 * A release is an update candidate only if it carries a version.json asset:
 *   {"versionCode": 7, "versionName": "0.4.0", "apk": "<asset name>", "sha256": "<hex>"}
 * written by release.sh. Comparing versionCode, never the tag, matters here:
 * older releases' tags don't match their builds (tag v0.3.0 holds versionCode 1).
 * Every APK must be signed with the release key or Android won't install it
 * over the existing app.
 */
object AppUpdater {
    private const val RELEASES = "https://api.github.com/repos/shosho27/Shosho-Video-Downloader-Android/releases?per_page=30"
    private const val MANIFEST = "version.json"

    class Update(
        val versionCode: Long,
        val versionName: String,
        val apkUrl: String,
        val sha256: String,
        val notes: String,
    )

    /** The newest release with a higher versionCode than [installedCode], or null. Call off the main thread. */
    fun check(installedCode: Long): Update? {
        val releases = JSONArray(get(RELEASES, "application/vnd.github+json").decodeToString())
        var best: Update? = null
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val assets = r.optJSONArray("assets") ?: continue
            val byName = (0 until assets.length()).associate {
                val a = assets.getJSONObject(it)
                a.optString("name") to a.optString("browser_download_url")
            }
            val manifestUrl = byName[MANIFEST] ?: continue
            val m = JSONObject(get(manifestUrl).decodeToString())
            val code = m.optLong("versionCode")
            val apkUrl = byName[m.optString("apk")] ?: continue
            if (code <= installedCode || code <= (best?.versionCode ?: 0)) continue
            best = Update(code, m.optString("versionName"), apkUrl, m.optString("sha256").lowercase(), r.optString("body").trim())
        }
        return best
    }

    /** Downloads the APK into cache/updates and checks its SHA-256. Call off the main thread. */
    fun download(context: Context, update: Update, onProgress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "update-${update.versionName}.apk")
        download(update.apkUrl, file, onProgress)
        val actual = MessageDigest.getInstance("SHA-256").let { md ->
            file.inputStream().use { input ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
        if (update.sha256.isEmpty() || actual != update.sha256) {
            file.delete()
            throw IllegalStateException("The downloaded update failed its checksum. Try again.")
        }
        return file
    }

    fun canInstall(context: Context) = context.packageManager.canRequestPackageInstalls()

    fun installPermissionIntent(context: Context) =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun open(url: String, accept: String?): HttpURLConnection {
        var target = URL(url)
        repeat(5) {
            val c = target.openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "ShoshoVideoDownloader-updater")
            if (accept != null) c.setRequestProperty("Accept", accept)
            when (val code = c.responseCode) {
                in 200..299 -> return c
                301, 302, 303, 307, 308 -> { target = URL(target, c.getHeaderField("Location")); c.disconnect() }
                404 -> throw FileNotFoundException(url)
                403, 429 -> throw IllegalStateException("GitHub is rate-limiting update checks. Try again in a while.")
                else -> throw IllegalStateException("Update server answered $code.")
            }
        }
        throw IllegalStateException("Too many redirects.")
    }

    private fun get(url: String, accept: String? = null): ByteArray =
        open(url, accept).let { c -> try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() } }

    private fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        val c = open(url, null)
        try {
            val total = c.contentLengthLong
            var done = 0L
            var lastPct = -1
            c.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }
}
