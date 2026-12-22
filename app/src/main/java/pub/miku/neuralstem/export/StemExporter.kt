package pub.miku.neuralstem.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * 阶段 UI / U7：**导出分离结果**。
 *
 * ## 规格（用户决策）
 * - 目标：`Music/separate/<歌曲名>/<模型>/`（模型目录来自 stem cache 的 engine 后缀）
 * - **WAV**（无损优先）；**含原曲**；**英文文件名**
 *   （`vocals.wav` / `drums.wav` / `bass.wav` / `other.wav` / `original.wav`）
 * - **不带 EQ / 音量处理** —— 导出的是**纯净**分离产物。
 *
 * ## 实现
 * - API 29+：用 **MediaStore**（`Audio`）写入 `Music/separate/...`
 *   （无需存储权限；`RELATIVE_PATH` 指定子目录）。
 * - API < 29：回退到 `Environment.getExternalStoragePublicDirectory(MUSIC)`
 *   （需 WRITE_EXTERNAL_STORAGE，minSdk=23 时仍可能遇到）。
 *
 * 注：本类只做**拷贝**（分离产物已是 WAV），不做转码。
 */
object StemExporter {

    private const val TAG = "StemExporter"

    /** stem 顺序 → 英文文件名（与 [pub.miku.neuralstem.spike.Spleeter4Dsp.STEM_KINDS] 对应）。 */
    private val STEM_NAMES = mapOf(
        // 4 轨（Spleeter4 / Demucs）
        "vocals" to "vocals.wav",
        "drums" to "drums.wav",
        "bass" to "bass.wav",
        "other" to "other.wav",
        // 2 轨（Spleeter 2-stem / UVR）：产物就叫 vocals.wav + accompaniment.wav。
        // 注：不写这行也会走 [englishName] 兜底得到同名，但那是**巧合**，
        //     依赖兜底逻辑的实现细节；显式写出来才不会被未来的清洗规则变更静静破坏。
        "accompaniment" to "accompaniment.wav",
    )

    /**
     * @param songName 歌曲名（用作子目录名）
     * @param stemFiles 分离产物（WAV）；按文件名/STEM_KINDS 推断 stem 名
     * @return 人类可读的结果消息
     */
    fun export(
        context: Context,
        songName: String,
        stemFiles: List<File>,
        modelName: String? = null,
    ): String {
        val safeSong = safeDirName(songName)
        val safeModel = modelName
            ?.takeIf { it.isNotBlank() }
            ?.let(::safeDirName)
        val dirRel = "${Environment.DIRECTORY_MUSIC}/${exportRelativeDir(songName, modelName)}"
        var ok = 0
        val errors = ArrayList<String>()

        stemFiles.forEach { f ->
            val outName = outNameFor(f.name)
            val err = copyTo(context, f, dirRel, outName)
            if (err == null) ok++ else errors += "$outName: $err"
        }
        val msg = buildString {
            append("导出 $ok 个文件 → Music/separate/$safeSong/")
            if (safeModel != null) append("$safeModel/")
            if (errors.isNotEmpty()) append("；失败: ${errors.joinToString()}")
        }
        Log.i(TAG, msg)
        return msg
    }

    /** Music 下的相对目录（便于 JVM 测命名；不含 Environment 前缀）。 */
    internal fun exportRelativeDir(songName: String, modelName: String?): String {
        val safeSong = safeDirName(songName)
        val safeModel = modelName
            ?.takeIf { it.isNotBlank() }
            ?.let(::safeDirName)
        return if (safeModel != null) "separate/$safeSong/$safeModel" else "separate/$safeSong"
    }

    /**
     * 从 stem cache 目录推断模型名，作为导出子目录。
     * 目录形如 `<hash>-spleeter`、`<hash>-spleeter4`、`<hash>-demucs`、
     * `<hash>-<engine>-full`；不依赖 UI 当前选项，换曲/重建后仍可追踪。
     */
    internal fun inferModelDirName(stemFiles: List<File>): String? {
        val dir = stemFiles.firstOrNull()?.parentFile?.name ?: return null
        val base = dir.removeSuffix("-full")
        val tag = base.substringAfterLast('-', "")
        if (tag.isBlank()) return null
        return when (tag) {
            "spleeter" -> "spleeter-2stem"
            "spleeter4" -> "spleeter-4stem"
            "demucs" -> "demucs"
            else -> tag
        }
    }

    /** 拷贝 [src] 到 Music 下的 [dirRel]/[outName]。返回 null = 成功，否则为失败原因。 */
    private fun copyTo(context: Context, src: File, dirRel: String, outName: String): String? {
        if (!src.exists()) return "源文件不存在"
        return try {
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                copyViaMediaStore(context, src, dirRel, outName)
            } else {
                copyViaPublicDir(src, dirRel, outName)
            }
            if (ok) null else "写入失败"
        } catch (t: Throwable) {
            Log.w(TAG, "copyTo($outName) failed", t)
            "写入失败: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun copyViaMediaStore(context: Context, src: File, dirRel: String, outName: String): Boolean {
        val resolver = context.contentResolver
        // ★P1-3：先插入 pending 新行并写完，再删旧同名行。
        //   旧实现先 delete 再 insert：拷贝失败时旧导出已消失，新行又是 0 字节。
        //   MediaStore 可能因旧行存在把 DISPLAY_NAME 自动改成 "name (1).wav"；
        //   写入成功后删旧行，再把新行改回最终名；改不回也保留新内容而不是丢旧。
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, outName)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, dirRel)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        try {
            val out = resolver.openOutputStream(uri)
                ?: run {
                    runCatching { resolver.delete(uri, null, null) }
                    return false
                }
            out.use { o -> src.inputStream().use { it.copyTo(o) } }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            val cleared = resolver.update(uri, values, null, null)
            if (cleared <= 0) {
                // ★v0.4.25 / D-7：update 失败（返回 0）时文件会永久停在 pending（不可见），
                //   旧实现仍 return true → 用户看到“导出成功”但相册/播放器找不到文件。
                //   走下面的 catch：删掉 pending 行并把失败原因冒给 copyTo。
                throw IllegalStateException("IS_PENDING clear failed (rows=$cleared)")
            }
        } catch (t: Throwable) {
            // 新文件没写成：删掉 pending 新行，旧文件仍未动。
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }

        // 新内容已完整落盘，才允许删旧同名。
        val keepId = runCatching { android.content.ContentUris.parseId(uri) }.getOrNull()
        deleteExisting(resolver, dirRel, outName, keepId, context.packageName)
        // 若旧行存在导致新行被自动改名，尝试恢复最终名；失败不影响新内容。
        if (keepId != null) {
            runCatching {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Audio.Media.DISPLAY_NAME, outName) },
                    null,
                    null,
                )
            }.onFailure { Log.w(TAG, "restore display name failed: $outName", it) }
        }
        return true
    }

    /** 删除同 `RELATIVE_PATH + DISPLAY_NAME` 的旧导出（同名覆盖）。 */
    private fun deleteExisting(
        resolver: android.content.ContentResolver,
        dirRel: String,
        outName: String,
        keepId: Long? = null,
        packageName: String? = null,
    ) {
        runCatching {
            // P2-18：限定本 app 拥有的行，避免删掉其它应用同名导出。
            // P2-18：owner 条件**不能放 selection**——部分 MediaProvider 上会把
            // owner 为 NULL 的旧行一起过滤掉，导致旧导出删不掉、退化成 (2)(3) 重复。
            // 改成 projection 读 owner、在代码里过滤：owner 为空（旧系统/旧版本）仍可删，
            // owner 明确是别的 app 才跳过。
            val sel = "${MediaStore.Audio.Media.RELATIVE_PATH}=? AND " +
                "${MediaStore.Audio.Media.DISPLAY_NAME}=?"
            val args = arrayOf("$dirRel/", outName)
            val ids = ArrayList<Long>()
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.OWNER_PACKAGE_NAME,
                ),
                sel,
                args,
                null,
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val ownerCol = c.getColumnIndex(MediaStore.Audio.Media.OWNER_PACKAGE_NAME)
                while (c.moveToNext()) {
                    val owner = if (ownerCol >= 0) c.getString(ownerCol) else null
                    if (packageName != null && owner != null && owner != packageName) continue
                    ids += c.getLong(idCol)
                }
            }
            ids.filter { it != keepId }.forEach { id ->
                runCatching {
                    resolver.delete(
                        android.content.ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            id,
                        ),
                        null,
                        null,
                    )
                }
            }
        }.onFailure { Log.w(TAG, "deleteExisting($outName) failed", it) }
    }

    @Suppress("DEPRECATION")
    private fun copyViaPublicDir(src: File, dirRel: String, outName: String): Boolean {
        val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val dir = File(root, dirRel.substringAfter("Music/"))
        if (!dir.exists() && !dir.mkdirs()) return false
        val out = File(dir, outName)
        // ★P1-3：先写临时文件，成功后再 rename 覆盖；失败时旧 out 保持原样。
        val tmp = File(dir, ".$outName.${System.nanoTime()}.tmp")
        return try {
            src.inputStream().use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
            if (!tmp.renameTo(out)) {
                Log.w(TAG, "rename tmp failed: ${tmp.name} → $outName（旧文件保留）")
                tmp.delete()
                false
            } else {
                true
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            Log.w(TAG, "copyViaPublicDir($outName) failed（旧文件保留）", t)
            false
        }
    }

    /**
     * 推导导出文件名。
     *
     * ## ★ 2026-11-01 修了一个死代码 bug
     * 旧实现是 `STEM_NAMES[f.name.lowercase()]` —— 但 `STEM_NAMES` 的**键是不带
     * 扩展名的 stem 名**（`"vocals"`），而 `f.name` 是 `"vocals.wav"`。
     * 两者永远不可能相等 ⇒ **整张表从未命中过**，所有文件都走了 [englishName] 兜底。
     *
     * 它一直“看起来是对的”，因为兜底凑巧把 `vocals.wav` 原样返回了。
     * 但兜底保留了原始大小写：`VOCALS.WAV` → `VOCALS.WAV`，与预期的
     * 小写规范名不一致。
     *
     * 现改为：**按 stem 名（去扩展名）查表**，查不到再兜底。
     * （回归测试：[pub.miku.neuralstem.export.StemExportNamingTest]）
     */
    internal fun outNameFor(fileName: String): String {
        val stem = fileName.substringBeforeLast('.').lowercase()
        return STEM_NAMES[stem] ?: englishName(fileName)
    }

    /**
     * 把歌曲名变成**安全的目录名**。
     *
     * ## ★ 2026-11-01 真机修正
     * 旧实现是 `replace(Regex("[^A-Za-z0-9_-]"), "_")` —— 把所有非 ASCII 都变下划线。
     * 实测效果：`colate ななひら - Good Night.mp3` → `colate______-_Good_Night_mp3`
     * （中文/日文全变下划线，且**扩展名也进了目录名**）。
     *
     * ## 为何当时写错了
     * 那段逻辑原本用于 **stem 文件名**（确实需要纯 ASCII，见 [englishName]），
     * 被直接复用到**歌曲目录名**上。但两者要求不同：
     * - stem 文件名：规范化的英文（算法/测试依赖它们）
     * - 歌曲目录名：只是给人看的，**中文日文在 FAT/exFAT 上完全合法**
     *
     * ## 现在的做法
     * 只剔除**真正非法**的字符（`/ \ : * ? " < > |` 与控制字符），
     * 保留 Unicode 与空格；另外去掉扩展名（目录名不该带 `.mp3`）。
     */
    internal fun safeDirName(songName: String): String {
        val base = songName.substringBeforeLast('.', songName)
        val cleaned = base
            .replace(Regex("[/\\\\:*?\"<>|\\x00-\\x1F]"), "_")
            .trim()
            .trimEnd('.')          // Windows/FAT 不允许目录名以点结尾
            .ifBlank { "song" }
        // 避免过长（FAT 单段上限 255；留余量给后续可能的子文件）
        return if (cleaned.length <= 80) cleaned else cleaned.take(80).trimEnd()
    }

    /** 非已知 stem 的文件名 → 英文清洗（保底）。 */
    private fun englishName(name: String): String {
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "wav").lowercase()
        val safe = base.replace(Regex("[^A-Za-z0-9_\\-]"), "_").ifBlank { "stem" }
        return "$safe.$ext"
    }
}
