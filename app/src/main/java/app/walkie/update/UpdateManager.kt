package app.walkie.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    /** No internet right now — normal for this app; nothing to do. */
    data object Offline : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: ReleaseInfo) : UpdateState
    data class Downloading(val release: ReleaseInfo, val progress: Float) : UpdateState
    data class ReadyToInstall(val release: ReleaseInfo, val apk: File) : UpdateState
    /** Android's "Install unknown apps" switch is off for this app. */
    data class NeedsInstallPermission(val release: ReleaseInfo, val apk: File) : UpdateState
    data class Installing(val release: ReleaseInfo) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Optional self-updater backed by GitHub Releases. Only talks to the network when the phone
 * happens to have a validated internet connection; the walkie-talkie itself never needs one.
 *
 * Security: the APK must have our package name and a higher versionCode, match the size (and
 * SHA-256 when GitHub provides it), and Android itself refuses any update not signed with the
 * same key as the installed app.
 */
class UpdateManager(
    context: Context,
    private val scope: CoroutineScope,
    /** "owner/repo"; blank disables the updater. */
    private val repo: String,
    private val currentVersion: String,
) {
    private val app = context.applicationContext
    private val dir = File(app.cacheDir, "updates")
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    private var job: Job? = null

    val enabled: Boolean get() = repo.isNotBlank()

    init {
        // Leftovers from a previous (installed or abandoned) update.
        dir.listFiles()?.forEach { it.delete() }
    }

    /** [automatic]: launched by the app itself — stays quiet when offline and only auto-downloads on unmetered networks. */
    fun check(automatic: Boolean) {
        if (!enabled || job?.isActive == true) return
        when (_state.value) {
            is UpdateState.Downloading, is UpdateState.Installing, is UpdateState.ReadyToInstall -> return
            else -> Unit
        }
        job = scope.launch {
            if (!hasInternet()) {
                _state.value = if (automatic) UpdateState.Idle else UpdateState.Offline
                return@launch
            }
            _state.value = UpdateState.Checking
            val release = try {
                withContext(Dispatchers.IO) { Releases.parseLatest(httpGet("https://api.github.com/repos/$repo/releases?per_page=10")) }
            } catch (e: Exception) {
                Log.w(TAG, "update check failed", e)
                _state.value = if (automatic) UpdateState.Idle else UpdateState.Failed("Couldn't check for updates: ${e.message}")
                return@launch
            }
            if (release == null || !Releases.isNewer(release.version, currentVersion)) {
                _state.value = UpdateState.UpToDate
                return@launch
            }
            _state.value = UpdateState.Available(release)
            if (!automatic || isUnmetered()) downloadNow(release)
        }
    }

    fun download() {
        val release = (_state.value as? UpdateState.Available)?.release ?: return
        if (job?.isActive == true) return
        job = scope.launch { downloadNow(release) }
    }

    private suspend fun downloadNow(release: ReleaseInfo) {
        _state.value = UpdateState.Downloading(release, 0f)
        _state.value = try {
            val apk = withContext(Dispatchers.IO) { fetchApk(release) }
            UpdateState.ReadyToInstall(release, apk)
        } catch (e: Exception) {
            Log.w(TAG, "download failed", e)
            UpdateState.Failed("Download failed: ${e.message}")
        }
    }

    fun install() {
        val (release, apk) = when (val s = _state.value) {
            is UpdateState.ReadyToInstall -> s.release to s.apk
            is UpdateState.NeedsInstallPermission -> s.release to s.apk
            else -> return
        }
        if (!app.packageManager.canRequestPackageInstalls()) {
            _state.value = UpdateState.NeedsInstallPermission(release, apk)
            return
        }
        _state.value = UpdateState.Installing(release)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { ApkInstaller.install(app, apk) }
            } catch (e: Exception) {
                _state.value = UpdateState.Failed("Install failed: ${e.message}")
            }
        }
    }

    /** Called by [InstallResultReceiver]. On success Android restarts the app into the new version. */
    internal fun onInstallResult(status: Int, message: String?) {
        val installing = _state.value as? UpdateState.Installing ?: return
        _state.value = when (status) {
            PackageInstaller.STATUS_SUCCESS -> UpdateState.UpToDate
            PackageInstaller.STATUS_FAILURE_ABORTED ->
                dir.listFiles()?.firstOrNull()?.let { UpdateState.ReadyToInstall(installing.release, it) }
                    ?: UpdateState.Failed("Update cancelled")
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                UpdateState.Failed("This build can't update the installed app (different signing key). Uninstall once, then install the latest release.")
            else -> UpdateState.Failed("Install failed: ${message ?: "status $status"}")
        }
    }

    // ---------------------------------------------------------------- network & verification

    private fun fetchApk(release: ReleaseInfo): File {
        dir.mkdirs()
        val target = File(dir, "walkie-${release.version}.apk")
        val partial = File(dir, "${target.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = open(release.apkUrl)
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            val total = release.apkSize.takeIf { it > 0 } ?: conn.contentLengthLong
            var read = 0L
            var lastProgress = 0f
            conn.inputStream.use { input ->
                partial.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        read += n
                        if (read > MAX_APK_BYTES) throw IOException("APK too large")
                        val progress = if (total > 0) read.toFloat() / total else 0f
                        if (progress - lastProgress >= 0.02f) {
                            lastProgress = progress
                            _state.value = UpdateState.Downloading(release, progress)
                        }
                    }
                }
            }
            if (release.apkSize > 0 && read != release.apkSize) throw IOException("size mismatch")
        } finally {
            conn.disconnect()
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (release.sha256 != null && release.sha256 != actual) {
            partial.delete()
            throw IOException("checksum mismatch")
        }
        verifyArchive(partial)
        if (!partial.renameTo(target)) throw IOException("can't save APK")
        return target
    }

    private fun verifyArchive(apk: File) {
        val pm = app.packageManager
        val archive: PackageInfo = (
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apk.path, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION") pm.getPackageArchiveInfo(apk.path, 0)
            }
            ) ?: throw IOException("not a valid APK")
        if (archive.packageName != app.packageName) {
            apk.delete()
            throw IOException("APK is for ${archive.packageName}, not ${app.packageName}")
        }
        val installed = PackageInfoCompat.getLongVersionCode(pm.getPackageInfo(app.packageName, 0))
        if (PackageInfoCompat.getLongVersionCode(archive) <= installed) {
            apk.delete()
            throw IOException("APK is not newer than the installed build")
        }
    }

    private fun httpGet(url: String): String {
        val conn = open(url)
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            // Generic client name only — no device or user details.
            setRequestProperty("User-Agent", "walkie-updater")
            setRequestProperty("Accept", "application/vnd.github+json")
        }

    private fun hasInternet(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun isUnmetered(): Boolean =
        app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false

    private companion object {
        const val TAG = "WT.Update"
        const val MAX_APK_BYTES = 200L * 1024 * 1024
    }
}
