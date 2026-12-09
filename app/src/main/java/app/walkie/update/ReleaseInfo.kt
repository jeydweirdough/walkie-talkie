package app.walkie.update

import org.json.JSONArray

/** A published GitHub release that carries an installable APK. */
data class ReleaseInfo(
    val version: String,
    val apkUrl: String,
    val apkSize: Long,
    /** Lowercase hex SHA-256 from GitHub's asset digest, if the API provided one. */
    val sha256: String?,
    val notesUrl: String,
)

object Releases {
    /**
     * Picks the newest non-draft release (pre-releases included — this project ships pre-releases)
     * that has an `.apk` asset. GitHub returns releases newest first.
     */
    fun parseLatest(json: String): ReleaseInfo? {
        val releases = JSONArray(json)
        for (i in 0 until releases.length()) {
            val release = releases.getJSONObject(i)
            if (release.optBoolean("draft")) continue
            val assets = release.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val asset = assets.getJSONObject(j)
                val name = asset.optString("name")
                if (!name.endsWith(".apk")) continue
                val digest = asset.optString("digest", "")
                return ReleaseInfo(
                    version = release.getString("tag_name").removePrefix("v"),
                    apkUrl = asset.getString("browser_download_url"),
                    apkSize = asset.optLong("size", -1),
                    sha256 = digest.removePrefix("sha256:").lowercase().takeIf { digest.startsWith("sha256:") },
                    notesUrl = release.optString("html_url"),
                )
            }
        }
        return null
    }

    /** Numeric MAJOR.MINOR.PATCH comparison; suffixes like "-local" are ignored. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = numbers(candidate)
        val b = numbers(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun numbers(version: String): List<Int> =
        version.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
}
