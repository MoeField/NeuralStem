package pub.miku.neuralstem.playlist

import android.app.Application
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 歌单持久化（多列表 + 曲目）。
 *
 * ## 为何用 JSON 文件而非 Room/DataStore
 * 项目暂无 Room/DataStore（guide 未要求数据库）；歌单是轻量结构，
 * 一个 JSON 文件足够，且零新依赖。文件：`filesDir/playlists.json`。
 *
 * ## 数据模型（歌单/切歌打通后）
 * - 两种歌单：[ListType.FILE]（手动加、可排序）/ [ListType.FOLDER]（随外部文件夹、不排序）。
 * - **不变量**：单轨播放的曲目必须属于"当前歌单"（歌单 = 播放队列）。
 * - 每个歌单记 [Playlist.lastPlayedUri]/[Playlist.lastPositionMs]（"回到歌单继续播"）。
 * - **默认歌单**（[Playlist.isDefault]）：文件类型、不可删、可清空、不改名。
 *
 * ## 迁移（旧 JSON → 新模型）
 * - 旧数据无 `type` → 由 `folderUri` 推断（非空 = FOLDER，否则 FILE）。
 * - 旧数据无 `isDefault`/进度字段 → 默认值。
 * - **若无"默认歌单" → 自动创建一个并持久化**（保证"不切歌单就进默认歌单"成立）。
 */
class PlaylistStore internal constructor(
    private val dir: File,
    private val defaultListName: String = DEFAULT_LIST_NAME,
) {

    /** 生产入口；[dir] 重载供 JVM 单测（不依赖 Application.filesDir）。 */
    constructor(app: Application) : this(
        app.filesDir,
        app.getString(pub.miku.neuralstem.R.string.playlist_default_name),
    )

    /** 歌单类型：文件选择 / 文件夹。 */
    enum class ListType { FILE, FOLDER }

    data class TrackRef(val uri: String, val title: String)

    data class Playlist(
        val id: String,
        val name: String,
        val type: ListType = ListType.FILE,
        val folderUri: String? = null,   // 仅 FOLDER 歌单
        val tracks: List<TrackRef> = emptyList(),
        /** 默认歌单标记：不可删、可清空、不改名。 */
        val isDefault: Boolean = false,
        /** 进度记忆：最后播放的曲目 uri + 位置(ms)。 */
        val lastPlayedUri: String? = null,
        val lastPositionMs: Long = 0L,
    )

    private val file = File(dir, PLAYLISTS_FILE)

    /**
     * P1-10：损坏状态按文件路径进程级共享；同一文件的多个 Store 实例
     * （PlaylistViewModel / PlayerViewModel）不会互相看不到。
     */
    private val corruptKey: String get() = file.absolutePath
    val isCorrupt: Boolean get() = corruptKey in corruptFiles

    /** readRaw 最近一次失败是否为 IO（可重试），而非 JSON 解析失败（真损坏）。 */
    private var lastReadIoError = false

    /** 默认歌单的稳定 id（便于"取默认歌单"）。 */
    val defaultListId: String = DEFAULT_LIST_ID

    /**
     * 读取歌单。**保证**：返回结果里**必有一个默认歌单**（没有则创建并持久化）。
     */
    fun load(): List<Playlist> {
        val raw = readRaw()
        if (raw == null) {
            if (lastReadIoError) {
                // P1-10：IO 失败不等于文件损坏，不能永久拒写；保留文件，下次再试。
                Log.w(TAG, "playlists.json 读取 IO 失败，暂按空歌单运行（不标记 corrupt）")
                return ensureDefault(emptyList())
            }
            // ★2026-11-09（P0-2）：解析失败**绝不能**用空结果回写覆盖原文件
            //   （旧行为：ensureDefault(empty) → save → 1000+ 首永久丢失）。
            //   保留一份损坏副本，本次只在内存里返回默认歌单；文件保持原样。
            corruptFiles += corruptKey
            backupCorrupt()
            return ensureDefault(emptyList())
        }
        corruptFiles -= corruptKey
        val withDefault = ensureDefault(raw)
        val migrated = migrateUnreadableFileUris(withDefault)
        // ★ 只要规范化**产生了任何变化**（新增默认歌单，或改动了字段）就落盘，
        //   否则会出现“内存已修正、文件仍是旧值”的不一致（下次又读到旧的）。
        if (migrated != raw) {
            save(migrated)
        }
        return migrated
    }

    /** 解析失败时保留现场：复制为 `playlists.json.corrupt-<ts>`，供用户/日志恢复。 */
    private fun backupCorrupt() {
        runCatching {
            val parent = file.parentFile ?: return
            val size = file.length()
            // 同一个损坏文件会被 load() 反复读到（进度轮询/进歌单页）——同尺寸副本只留一份。
            val already = parent.listFiles()?.any {
                it.name.startsWith("${file.name}.corrupt-") && it.length() == size
            } == true
            if (already) return
            val backup = File(parent, "${file.name}.corrupt-${System.currentTimeMillis()}")
            file.copyTo(backup, overwrite = false)
            // 只保留最近 3 份，避免损坏文件长期存在时无限堆积。
            parent.listFiles()
                ?.filter { it.name.startsWith("${file.name}.corrupt-") }
                ?.sortedBy { it.name }
                ?.dropLast(3)
                ?.forEach { runCatching { it.delete() } }
            Log.w(TAG, "playlists.json 解析失败 → 已保留损坏副本 ${backup.name}（不用空数据覆盖）")
        }.onFailure { Log.w(TAG, "backup corrupt playlists failed", it) }
    }

    /**
     * ★将旧版存下的「读不了的 `file://` 绝对路径」改写成 `content://`。
     *
     * ## 为何需要（2026-10-26）
     * 旧版 SAF 导入会把 `content://` 转成 `/storage/emulated/0/...` 存进歌单。
     * 但本包 `targetSdk=37`（Android 14+ 强制分区存储）：
     * SAF 的 `tree/...` 授权**只对 `content://` 通道有效**，转绝对路径后必然 `EACCES`
     * → 用户看到的就是“歌在歌单里，但一点就跳过”。
     *
     * ⇒ 修复后读取走 [MediaSourceReader]（`ContentResolver`），但**旧数据不会自动变好**，
     * 所以在这里做一次性迁移。
     *
     * ## 只迁移「真的读不了」的
     * 能读的 `file://`（App 私有目录、缓存 WAV、用户的旧导入）**不动**：
     * 它们能正常工作，改了反而多一次 ContentResolver 开销。
     * 另外 `netease://` / `ncm://` / `content://` 一律不动。
     */
    private fun migrateUnreadableFileUris(list: List<Playlist>): List<Playlist> {
        var any = false
        val out = list.map { p ->
            val fixedTracks = p.tracks.map { t ->
                val nu = migrateUri(t.uri)
                if (nu != null) {
                    any = true
                    t.copy(uri = nu)
                } else t
            }
            // 进度记忆里的 uri 同步改（否则“继续播放”会指向失效条目）
            val fixedLast = p.lastPlayedUri?.let { migrateUri(it) }
            if (fixedLast != null) any = true
            if (fixedTracks == p.tracks && fixedLast == null) p
            else p.copy(tracks = fixedTracks, lastPlayedUri = fixedLast ?: p.lastPlayedUri)
        }
        if (any) Log.i(TAG, "migrate: 已把部分 file:// 条目改写为 content://")
        return out
    }

    /** @return 改写后的 uri；不需要/不能改写时返回 null */
    private fun migrateUri(uri: String): String? {
        if (!uri.startsWith("file://")) return null
        val path = runCatching { java.net.URI(uri).path }.getOrNull() ?: return null
        val f = File(path)
        // 能读就不动 —— 它本来就工作正常
        if (f.exists() && f.canRead()) return null
        val content = SafPathResolver.toContentUri(path) ?: return null
        return content.toString()
    }

    /** @return null = 文件存在但解析失败（调用方必须保留原文件，不得回写空数据）。 */
    private fun readRaw(): List<Playlist>? {
        if (!file.exists()) return emptyList()
        lastReadIoError = false
        return runCatching {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val tArr = o.optJSONArray("tracks") ?: JSONArray()
                val tracks = (0 until tArr.length()).map { j ->
                    val t = tArr.getJSONObject(j)
                    TrackRef(t.getString("uri"), t.optString("title"))
                }
                val folderUri = o.optString("folderUri").ifBlank { null }
                // 迁移：无 type → 由 folderUri 推断
                val type = o.optString("type").ifBlank { null }?.let {
                    runCatching { ListType.valueOf(it) }.getOrNull()
                } ?: if (folderUri != null) ListType.FOLDER else ListType.FILE
                Playlist(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    type = type,
                    folderUri = folderUri,
                    tracks = tracks,
                    isDefault = o.optBoolean("isDefault", false),
                    lastPlayedUri = o.optString("lastPlayedUri").ifBlank { null },
                    lastPositionMs = o.optLong("lastPositionMs", 0L),
                )
            }
        }.onFailure {
            lastReadIoError = it is java.io.IOException
            Log.w(TAG, "load failed (io=${lastReadIoError})", it)
        }.getOrNull()
    }

    /** 确保存在一个默认歌单；若已有标记为 default 的，保留（且强制规范）。 */
    private fun ensureDefault(list: List<Playlist>): List<Playlist> {
        val existing = list.firstOrNull { it.isDefault }
        if (existing != null) {
            // 规范默认歌单：FILE 类型、不可删、名为"默认歌单"
            return list.map {
                if (it.isDefault) {
                    it.copy(type = ListType.FILE, isDefault = true, name = defaultListName)
                } else it
            }
        }
        val def = Playlist(
            id = DEFAULT_LIST_ID,
            name = defaultListName,
            type = ListType.FILE,
            isDefault = true,
        )
        return listOf(def) + list
    }

    /** 记某歌单“最后播放的曲目 + 位置”(ms)。（播放器直接调用，不经 PlaylistViewModel。） */
    fun recordProgress(listId: String, trackUri: String?, positionMs: Long) {
        if (isCorrupt) {
            Log.w(TAG, "recordProgress refused: playlists.json is corrupt")
            return
        }
        // ★P1：load→modify→save 必须整体串行，否则 PlaylistViewModel 的整份快照
        //   可以插在中间，把刚编辑的歌单/进度覆盖掉（save 内部的锁不够）。
        synchronized(IO_LOCK) {
            val cur = load()
            var changed = false
            val next = cur.map {
                if (it.id == listId &&
                    (it.lastPlayedUri != trackUri || it.lastPositionMs != positionMs)
                ) {
                    changed = true
                    it.copy(lastPlayedUri = trackUri, lastPositionMs = positionMs)
                } else it
            }
            if (changed) save(next)
        }
    }

    /**
     * ★T-6：从某歌单移除一首失效曲（播放器直写，避免依赖 [PlaylistViewModel] 的内存缓存）。
     * 若被移除的正是进度记录曲（[Playlist.lastPlayedUri]）→ 一并清空进度。
     * @return 是否发生了变更（供调用方决定是否刷新）。
     */
    fun removeTrackFromList(listId: String, trackUri: String): Boolean {
        synchronized(IO_LOCK) {
            val cur = load()
            var changed = false
            val next = cur.map { p ->
                if (p.id == listId && p.tracks.any { it.uri == trackUri }) {
                    changed = true
                    p.copy(
                        tracks = p.tracks.filterNot { it.uri == trackUri },
                        lastPlayedUri = if (p.lastPlayedUri == trackUri) null else p.lastPlayedUri,
                        lastPositionMs = if (p.lastPlayedUri == trackUri) 0L else p.lastPositionMs,
                    )
                } else p
            }
            if (changed) save(next)
            return changed
        }
    }

    /**
     * ★P2.2：用 VM 的编辑快照落盘，但**进度字段以磁盘为准**。
     *
     * 场景：播放器直接 `recordProgress()` 写盘；PlaylistViewModel 随后用旧 `_lists`
     * 整份 save，会把刚写入的续播位置覆盖回旧值。这里在 IO_LOCK 内重新 load，
     * 只把磁盘上仍存在的进度合并回来（曲目被删/清空时自然清除）。
     */
    fun saveMerged(incoming: List<Playlist>): Boolean {
        if (isCorrupt) {
            Log.w(TAG, "saveMerged refused: playlists.json is corrupt; preserve corrupt file")
            return false
        }
        // 空快照永远不是合法状态（默认歌单不可删）；防止“加载完成前误保存”清空歌单。
        if (incoming.isEmpty()) {
            Log.w(TAG, "saveMerged refused: empty snapshot")
            return false
        }
        synchronized(IO_LOCK) {
            val disk = load()
            return save(mergeDiskProgress(incoming, disk))
        }
    }

    /** 纯函数，便于 JVM 单测：incoming 控制歌单/曲目；progress 从 disk 保留。 */
    internal fun mergeDiskProgress(
        incoming: List<Playlist>,
        disk: List<Playlist>,
    ): List<Playlist> = incoming.map { p ->
        val d = disk.firstOrNull { it.id == p.id } ?: return@map p
        val last = d.lastPlayedUri?.takeIf { uri -> p.tracks.any { it.uri == uri } }
        val pos = if (last != null) d.lastPositionMs else 0L
        if (p.lastPlayedUri == last && p.lastPositionMs == pos) p
        else p.copy(lastPlayedUri = last, lastPositionMs = pos)
    }

    fun save(list: List<Playlist>): Boolean {
        if (isCorrupt) {
            Log.w(TAG, "save refused: playlists.json is corrupt; preserve corrupt file")
            return false
        }
        // ★2026-11-09（P0-2）：tmp + fsync + rename 原子替换 + 进程内串行化。
        //   旧实现直接 `file.writeText`，多写者（进度落盘/歌单编辑）或被杀会截断 JSON；
        //   下次启动解析失败又会被空歌单覆盖 → 整份歌单丢失。
        synchronized(IO_LOCK) {
            return writeAtomic(list)
        }
    }

    /**
     * 用户显式确认“重建空默认歌单”后调用。
     *
     * 损坏现场已由 [backupCorrupt] 保留；这里只原子写入一份合法的默认空歌单，
     * 然后清掉 corrupt 标志，让后续导入恢复保存能力。失败时保持 corrupt。
     */
    fun resetCorruptToDefault(): Boolean {
        synchronized(IO_LOCK) {
            backupCorrupt()
            val default = ensureDefault(emptyList())
            val ok = writeAtomic(default)
            if (ok) {
                corruptFiles -= corruptKey
                Log.i(TAG, "resetCorruptToDefault: rebuilt default playlist")
            }
            return ok
        }
    }

    private fun writeAtomic(list: List<Playlist>): Boolean = runCatching {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("type", p.type.name)
                put("folderUri", p.folderUri ?: "")
                put("isDefault", p.isDefault)
                put("lastPlayedUri", p.lastPlayedUri ?: "")
                put("lastPositionMs", p.lastPositionMs)
                put("tracks", JSONArray().apply {
                    p.tracks.forEach { t ->
                        put(JSONObject().apply {
                            put("uri", t.uri)
                            put("title", t.title)
                        })
                    }
                })
            })
        }
        val text = arr.toString()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            // 极少数文件系统不支持同目录 rename → 退化为覆盖写（仍比直写安全）
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        true
    }.onFailure { Log.w(TAG, "save failed", it) }.getOrDefault(false)

    companion object {
        private const val TAG = "PlaylistStore"
        private const val PLAYLISTS_FILE = "playlists.json"

        /** 进程内串行化所有 save（多实例共享同一文件）。 */
        private val IO_LOCK = Any()

        /** P1-10：按文件路径共享 corrupt 状态，避免多 Store 实例各持一份。 */
        private val corruptFiles: MutableSet<String> = java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
        )

        /** 默认歌单的固定 id（避免"找不到默认歌单"）。 */
        const val DEFAULT_LIST_ID = "default"
        const val DEFAULT_LIST_NAME = "默认歌单"
    }
}
