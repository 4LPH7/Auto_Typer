package com.alph7.autotyper.update

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import com.alph7.autotyper.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val MAX_APK_BYTES = 200L * 1024 * 1024
private const val MAX_SUMS_BYTES = 64L * 1024

/**
 * Updates the GitHub build from the project's releases.
 *
 * The APK streams straight into a PackageInstaller session while it is hashed: no file is
 * written. A hash that doesn't match the release's SHA256SUMS.txt abandons the session, and
 * Android then installs the update over this app, keeping its data.
 */
class StoreUpdater(private val activity: ComponentActivity) {
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.MINUTES).build()
    private var release: Release? = null

    /** The newer version's label, or null when this build is current or GitHub can't be reached. */
    suspend fun check(): String? = withContext(Dispatchers.IO) {
        abandonLeftovers()
        val current = parseVersion(BuildConfig.VERSION_NAME) ?: return@withContext null
        val latest = try {
            get(LATEST_URL).use { parseRelease(it.content.string()) }
        } catch (_: IOException) {
            null
        }
        release = latest?.takeIf { isNewer(it.version, current) && APK_ASSET in it.assets }
        release?.label
    }

    /** Downloads, verifies and hands the update to Android. Returns a message for the user on failure. */
    suspend fun install(): String? {
        val target = release ?: return "No update to install."
        if (!activity.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
            )
            return "Allow Auto Typer to install updates, then tap Update again."
        }
        return withContext(Dispatchers.IO) {
            try {
                stageAndCommit(target)
                null
            } catch (e: IOException) {
                "Update failed: ${e.message}"
            }
        }
    }

    private fun stageAndCommit(target: Release) {
        val sumsUrl = target.assets[SUMS_ASSET] ?: throw IOException("the release has no checksums")
        val expected = get(sumsUrl).use { parseSums(readLimited(it, MAX_SUMS_BYTES)) }[APK_ASSET]
            ?: throw IOException("the release lists no checksum for the APK")

        val installer = activity.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(activity.packageName)
        val id = installer.createSession(params)
        activeSession = id
        try {
            installer.openSession(id).use { session ->
                val digest = MessageDigest.getInstance("SHA-256")
                get(target.assets.getValue(APK_ASSET)).use { response ->
                    val length = response.content.contentLength()
                    if (length > MAX_APK_BYTES) throw IOException("the download is too large")
                    session.openWrite("base.apk", 0, length).use { out ->
                        response.content.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                if (total > MAX_APK_BYTES) throw IOException("the download is too large")
                                digest.update(buffer, 0, n)
                                out.write(buffer, 0, n)
                            }
                            session.fsync(out)
                        }
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != expected) throw IOException("the download doesn't match its checksum")
                session.commit(resultSender(id))
            }
        } catch (e: IOException) {
            installer.abandonSession(id)
            activeSession = NO_SESSION
            throw e
        }
    }

    private fun resultSender(id: Int) = PendingIntent.getBroadcast(
        activity,
        id,
        Intent(activity, InstallResultReceiver::class.java),
        // Android fills in the result extras, so the intent has to be mutable.
        PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
    ).intentSender

    /** Sessions a killed earlier attempt left open hold a partial APK: drop them. */
    private fun abandonLeftovers() {
        val installer = activity.packageManager.packageInstaller
        installer.mySessions.filter { it.sessionId != activeSession }
            .forEach { runCatching { installer.abandonSession(it.sessionId) } }
    }

    private fun get(url: String): Response {
        val request = Request.Builder().url(url).header("User-Agent", "AutoTyper/${BuildConfig.VERSION_NAME}").build()
        val response = http.newCall(request).execute()
        if (!response.isSuccessful) {
            response.close()
            throw IOException("GitHub answered ${response.code}")
        }
        return response
    }

    // OkHttp 4 types the body as nullable; a response from execute() always has one.
    private val Response.content: ResponseBody
        get() = body ?: throw IOException("empty response")

    private fun readLimited(response: Response, limit: Long): String {
        val source = response.content.source()
        if (!source.request(limit + 1)) return source.buffer.readUtf8()
        throw IOException("the checksum file is too large")
    }

    private companion object {
        const val NO_SESSION = -1

        // Survives activity recreation, so a rotation during the install prompt keeps its session.
        @Volatile var activeSession = NO_SESSION
    }
}
