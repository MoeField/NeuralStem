package pub.miku.neuralstem.player

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v0.4.24 / D-1：当前曲可用分轨结果的**磁盘索引**。
 *
 * 旧实现把「本曲有没有分离结果」只放在 `PlayerViewModel.lastStems` 这个内存 List 里。
 * 进程被杀 / 冷启动 / Activity 重建后它为 null → 开关只能走“重新分离”，
 * 即使 `files/stems-cache` 里还有完整可用的 WAV + manifest。
 *
 * 这里按 track uri 记住上一次真正载入成功的 stems；`lookup()` 使用时逐个校验文件
 * 仍在（[StemAvailability.allAlive]），失效就删除该条 —— **内存只是缓存，磁盘才是索引**。
 * 真正是否可播仍由 loadMultiTrack 的完整性校验（D-2）决定。
 */
class StemResultIndex(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 记下某个 track uri 上一次成功载入的 stems。 */
    fun remember(trackUri: String, stems: List<Triple<String, String, File>>) {
        if (trackUri.isBlank() || stems.isEmpty()) return
        runCatching {
            prefs.edit().putString(trackUri, encodeStemIndex(stems)).apply()
        }.onFailure { Log.w(TAG, "remember failed for $trackUri", it) }
    }

    /**
     * 取回该曲的索引并**在使用处校验**：
     * - 没有索引 → null；
     * - 任何文件不在了 → 删掉索引并 null（下次开开关按“无结果”重新分离）。
     */
    fun lookup(trackUri: String?): List<Triple<String, String, File>>? {
        if (trackUri.isNullOrBlank()) return null
        val raw = prefs.getString(trackUri, null) ?: return null
        val stems = runCatching { decodeStemIndex(raw) }.getOrNull()
        if (stems.isNullOrEmpty() || !StemAvailability.allAlive(stems)) {
            Log.i(TAG, "lookup: stale stem index removed for $trackUri")
            prefs.edit().remove(trackUri).apply()
            return null
        }
        return stems
    }

    fun forget(trackUri: String?) {
        if (trackUri.isNullOrBlank()) return
        prefs.edit().remove(trackUri).apply()
    }

    companion object {
        private const val TAG = "StemIndex"
        private const val PREFS_NAME = "stem-result-index"
    }
}

/** 纯 JSON 编解码（JVM 可测）；坏数据返回 null，不抛到调用方。 */
internal fun encodeStemIndex(stems: List<Triple<String, String, File>>): String {
    val arr = JSONArray()
    for ((id, label, file) in stems) {
        arr.put(
            JSONObject()
                .put("id", id)
                .put("label", label)
                .put("path", file.absolutePath),
        )
    }
    return arr.toString()
}

internal fun decodeStemIndex(raw: String): List<Triple<String, String, File>>? = runCatching {
    val arr = JSONArray(raw)
    if (arr.length() == 0) return null
    (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        val id = o.getString("id")
        val label = o.optString("label", id)
        val path = o.getString("path")
        require(path.isNotBlank()) { "blank stem path" }
        Triple(id, label, File(path))
    }
}.getOrNull()
