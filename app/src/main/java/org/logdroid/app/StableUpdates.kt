package org.logdroid.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

private const val REPOSITORY = "v0v4yk/LogDroid"
private const val MAX_RELEASE_CHARS = 256 * 1024
private val stableVersion = Regex("""v?(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})""")

internal data class StableUpdate(val tag: String) {
    val url get() = "https://github.com/$REPOSITORY/releases/tag/$tag"
}

internal fun isNewerStableVersion(candidate: String, installed: String): Boolean {
    val next = stableVersion.matchEntire(candidate)?.groupValues ?: return false
    val current = stableVersion.matchEntire(installed)?.groupValues ?: return false
    for (index in 1..3) {
        val difference = next[index].toInt().compareTo(current[index].toInt())
        if (difference != 0) return difference > 0
    }
    return false
}

internal fun isUploadedReleaseApk(name: String, state: String): Boolean {
    if (state != "uploaded") return false
    if (name == "LogDroid.apk") return true
    if (!name.startsWith("LogDroid-") || !name.endsWith(".apk")) return false
    return stableVersion.matches(name.removePrefix("LogDroid-").removeSuffix(".apk"))
}

internal sealed interface UpdateResult {
    data object Checking : UpdateResult
    data object Current : UpdateResult
    data object Failed : UpdateResult
    data class Available(val release: StableUpdate) : UpdateResult
}

internal suspend fun checkStableUpdate(installed: String): UpdateResult = withContext(Dispatchers.IO) {
    val connection = URL("https://api.github.com/repos/$REPOSITORY/releases/latest")
        .openConnection() as HttpURLConnection
    connection.connectTimeout = 4000
    connection.readTimeout = 4000
    connection.instanceFollowRedirects = false
    connection.setRequestProperty("Accept", "application/vnd.github+json")
    connection.setRequestProperty("User-Agent", "LogDroid")
    try {
        if (connection.responseCode != HttpURLConnection.HTTP_OK) return@withContext UpdateResult.Failed
        val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val result = StringBuilder()
            val buffer = CharArray(4096)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                if (result.length + count > MAX_RELEASE_CHARS) return@withContext UpdateResult.Failed
                result.append(buffer, 0, count)
            }
            result.toString()
        }
        val release = JSONObject(body)
        val tag = release.optString("tag_name")
        if (release.optBoolean("draft", true) || release.optBoolean("prerelease", true) ||
            !isNewerStableVersion(tag, installed)) return@withContext UpdateResult.Current
        val assets = release.optJSONArray("assets") ?: return@withContext UpdateResult.Failed
        (0 until assets.length()).firstNotNullOfOrNull { index ->
            assets.optJSONObject(index)?.takeIf {
                isUploadedReleaseApk(it.optString("name"), it.optString("state"))
            }?.let { UpdateResult.Available(StableUpdate(tag)) }
        } ?: UpdateResult.Current
    } catch (_: IOException) {
        UpdateResult.Failed
    } catch (_: JSONException) {
        UpdateResult.Failed
    } finally {
        connection.disconnect()
    }
}
