package com.bytefoss.peekwell

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates from this fork's GitHub releases, inside the app: a check at most every CHECK_EVERY_MS (or on asking, in
 * Settings), then on a tap the new APK is downloaded and handed to Android's installer, which asks the user to
 * confirm. Android takes the update only if it's signed with the same key as the installed app, so a download that was
 * tampered with is refused. Test builds ("Peekwell Dev") don't update, unless a test feed is set (see testFeed).
 */
object Updater {
    const val REPO = "ahsanz024/peekwell"
    private const val LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val RELEASE_PACKAGE = "com.bytefoss.peekwell"
    private const val CHECK_EVERY_MS = 12 * 60 * 60 * 1000L
    private const val TIMEOUT_MS = 15_000
    private const val MAX_APK_BYTES = 200L shl 20 // a release is ~20 MB: anything past this isn't one
    private const val TAG = "Updater"

    /** A release on GitHub: its version ("1.10.0", from the tag "v1.10.0") and its APK. */
    data class Release(val version: String, val apkUrl: String, val size: Long)

    sealed interface Status {
        data object Off : Status // a test build
        data object Unknown : Status // not checked yet
        data object Checking : Status
        data class UpToDate(val checkedAt: Long) : Status
        data class Available(val release: Release) : Status
        data class Downloading(val release: Release, val percent: Int) : Status
        data class Installing(val release: Release) : Status
        data class Failed(val message: String, val release: Release?) : Status
    }

    private var statusState: MutableState<Status>? = null

    /** What the updater is doing, for Settings and the header; made on first use, not while a screen is drawn. */
    @JvmStatic
    fun status(ctx: Context): MutableState<Status> = statusState ?: mutableStateOf(initialStatus(ctx)).also { statusState = it }

    private fun setStatus(ctx: Context, status: Status) { status(ctx).value = status }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updates", Context.MODE_PRIVATE) // not sent by Send setup

    /**
     * Debug builds only: a URL answering like GitHub's latest release, so the whole update can be tried on a test
     * build without publishing one. Set with run-as in the "updates" prefs, key "test_feed".
     */
    private fun testFeed(ctx: Context): String? =
        if (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) prefs(ctx).getString("test_feed", null) else null

    @JvmStatic
    fun isOn(ctx: Context): Boolean = ctx.packageName == RELEASE_PACKAGE || testFeed(ctx) != null

    @JvmStatic
    fun currentVersion(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    private fun initialStatus(ctx: Context): Status {
        if (!isOn(ctx)) return Status.Off
        val p = prefs(ctx)
        val found = p.getString("version", null)
        val url = p.getString("apk_url", null)
        if (found != null && url != null && isNewer(found, currentVersion(ctx))) return Status.Available(Release(found, url, p.getLong("apk_size", 0)))
        val checkedAt = p.getLong("checked_at", 0)
        return if (checkedAt > 0) Status.UpToDate(checkedAt) else Status.Unknown
    }

    /** Checks if the last check is old enough, or [force]d. Blocking: call it off the main thread. */
    @JvmStatic
    fun check(ctx: Context, force: Boolean = false) {
        if (!isOn(ctx)) return
        val status = status(ctx).value
        if (status is Status.Checking || status is Status.Downloading || status is Status.Installing) return
        val p = prefs(ctx)
        if (!force && System.currentTimeMillis() - p.getLong("checked_at", 0) < CHECK_EVERY_MS) return
        setStatus(ctx, Status.Checking)
        try {
            val feed = testFeed(ctx)
            val release = parseRelease(get(feed ?: LATEST_URL), isHttpAllowed = feed != null)
            val now = System.currentTimeMillis()
            p.edit().putLong("checked_at", now).putString("version", release?.version).putString("apk_url", release?.apkUrl)
                .putLong("apk_size", release?.size ?: 0).apply()
            setStatus(ctx, if (release != null && isNewer(release.version, currentVersion(ctx))) Status.Available(release) else Status.UpToDate(now))
        } catch (e: Exception) {
            Log.w(TAG, "check failed", e)
            setStatus(ctx, Status.Failed("Couldn't reach GitHub to check. Is this device online?", null))
        }
    }

    /** Downloads the release and asks Android to install it. Blocking: call it off the main thread. */
    @JvmStatic
    fun install(ctx: Context, release: Release) {
        val status = status(ctx).value
        if (status is Status.Downloading || status is Status.Installing) return
        val app = ctx.applicationContext
        val file = File(File(app.cacheDir, "updates").apply { mkdirs() }, "peekwell.apk")
        try {
            download(app, release, file)
            // the one we meant: this app, newer than what's installed (Android checks the signature itself)
            val info = app.packageManager.getPackageArchiveInfo(file.path, 0) ?: throw IOException("the download isn't an app")
            if (info.packageName != app.packageName) throw IOException("the download is another app (${info.packageName})")
            if (!isNewer(info.versionName ?: "0", currentVersion(app))) throw IOException("the download isn't newer than this version")
            setStatus(app, Status.Installing(release))
            commit(app, file)
        } catch (e: Exception) {
            Log.w(TAG, "update failed", e)
            file.delete()
            setStatus(app, Status.Failed("Couldn't update: ${e.message ?: "the download stopped"}", release))
        }
    }

    private fun download(ctx: Context, release: Release, file: File) {
        setStatus(ctx, Status.Downloading(release, 0))
        val connection = open(release.apkUrl) // GitHub sends it on to its file host: https to https, followed
        try {
            if (connection.responseCode != 200) throw IOException("the download answered ${connection.responseCode}")
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: release.size
            if (total > MAX_APK_BYTES) throw IOException("the download is far too large")
            var done = 0L
            var shown = -1
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 shl 10)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        if (done > MAX_APK_BYTES) throw IOException("the download is far too large")
                        val percent = if (total > 0) (done * 100 / total).toInt().coerceAtMost(100) else 0
                        if (percent != shown) { shown = percent; setStatus(ctx, Status.Downloading(release, percent)) }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("the download stopped part way")
        } finally {
            connection.disconnect()
        }
    }

    /** Hands the APK to Android's installer; UpdateReceiver hears back, and shows the confirmation it asks for. */
    private fun commit(ctx: Context, file: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            // where Android allows it (an app updating itself, from Android 12), no confirmation; else it asks anyway
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("peekwell.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            // mutable: the installer adds its status, and the confirmation to show, to this intent
            val answer = PendingIntent.getBroadcast(ctx, id, Intent(ctx, UpdateReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            session.commit(answer.intentSender)
        }
    }

    internal fun onInstallerAnswer(ctx: Context, intent: Intent) {
        val release = (status(ctx).value as? Status.Installing)?.release
        when (val result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> setStatus(ctx, Status.UpToDate(System.currentTimeMillis())) // this process ends now
            else -> {
                File(File(ctx.cacheDir, "updates"), "peekwell.apk").delete()
                Log.w(TAG, "installer said $result: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                setStatus(ctx, when {
                    release == null -> initialStatus(ctx)
                    result == PackageInstaller.STATUS_FAILURE_ABORTED -> Status.Available(release) // cancelled: offer it again
                    result == PackageInstaller.STATUS_FAILURE_CONFLICT || result == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        Status.Failed("Android refused it: it isn't signed like this copy of Peekwell", release)
                    result == PackageInstaller.STATUS_FAILURE_STORAGE -> Status.Failed("Not enough space to install it", release)
                    else -> Status.Failed("Android couldn't install it", release)
                })
            }
        }
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = TIMEOUT_MS
        readTimeout = TIMEOUT_MS
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "Peekwell-updater")
    }

    private fun get(url: String): String {
        val connection = open(url).apply { setRequestProperty("Accept", "application/vnd.github+json") }
        try {
            if (connection.responseCode == 404) return "{}" // no release yet
            if (connection.responseCode != 200) throw IOException("GitHub answered ${connection.responseCode}")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * The release in GitHub's answer for the latest one, if it's published and has an APK over https; null if not.
     * [isHttpAllowed] only for a test feed on the computer beside a test build.
     */
    @JvmStatic
    @JvmOverloads
    fun parseRelease(json: String, isHttpAllowed: Boolean = false): Release? {
        val root = JSONObject(json)
        if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val version = root.optString("tag_name").removePrefix("v").ifEmpty { return null }
        val assets = root.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val url = asset.optString("browser_download_url")
            val isSecure = url.startsWith("https://") || (isHttpAllowed && url.startsWith("http://"))
            if (asset.optString("name").endsWith(".apk") && isSecure) return Release(version, url, asset.optLong("size"))
        }
        return null
    }

    /** Whether [candidate] ("1.10.0") is a later version than [current] ("1.9.0"), number by number. */
    @JvmStatic
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}

/** Android's installer answering Updater: a confirmation to show, or how the update went. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = Updater.onInstallerAnswer(ctx, intent)
}
