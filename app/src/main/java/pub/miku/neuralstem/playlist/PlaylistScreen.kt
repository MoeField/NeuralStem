package pub.miku.neuralstem.playlist

import android.annotation.SuppressLint
import android.content.Intent
import android.widget.Toast
import android.content.res.Configuration
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import pub.miku.neuralstem.R

/**
 * 阶段 UI / U5：**歌单页**。
 *
 * - 多列表：新建 / 删列表；点列表展开曲目。
 * - 文件夹导入：SAF 选目录（[ActivityResultContracts.OpenDocumentTree]），递归入表。
 * - **移除只移列表**（删列表项/曲目不动磁盘文件）。
 * - 点曲目 → 交给播放器 VM 播放原曲。
 */
@SuppressLint("LocalContextGetResourceValueCall")
@Composable
fun PlaylistScreen(
    modifier: Modifier = Modifier,
    vm: PlaylistViewModel = viewModel(),
    // 点曲目 → 交给播放器：以**整个歌单为队列**、从该下标开始。
    onPlayTrack: (listId: String, trackIndex: Int) -> Unit = { _, _ -> },
    // 选中歌单（点卡片头）→ 停当前 + 播目标歌单的“上次/首曲”。
    onSelectPlaylist: (listId: String) -> Unit = {},
    // 歌单被**清空**后通知（播放器侧：若是当前歌单 → 停播+清队列，但**保留选中**）。
    onPlaylistCleared: (listId: String) -> Unit = {},
    // 歌单被**删除**后通知（若是当前歌单 → 停播+清队列+取消选中）。
    onPlaylistRemoved: (listId: String) -> Unit = {},
    // 从歌单**移除一首**后通知（若是当前歌单 → 同步队列）。
    onTrackRemoved: (listId: String, removedUri: String) -> Unit = { _, _ -> },
    // 歌单**排序**后通知（若是当前歌单 → 同步队列顺序）。
    onTrackMoved: (listId: String, from: Int, to: Int) -> Unit = { _, _, _ -> },
    // 当前正在播放的曲目下标（用于高亮）；列表选中状态由 VM 的 selectedListId 派生。
    currentTrackIndex: Int = -1,
    // ★ 当前播放曲的 uri —— **高亮按 uri（曲目身份）**，排序/删其它曲后仍正确。
    currentUri: String? = null,
    // ★B6：播放失败/需重新授权的曲目（SAF 失效）——标记但不自动删。
    brokenTrackUris: Set<String> = emptySet(),
) {
    /**
     * ★分段加载的页大小。
     *
     * 为何是 100：实测默认歌单有 **1002 首**。
     * 一次性组合 1002 个 Row（每个含 3 个 TextButton）会卡好几秒；
     * 100 个约 300 个按钮，在低端机上仍然流畅。
     */
    val PAGE = 100

    val lists by vm.lists.collectAsState()
    val corrupt by vm.corrupt.collectAsState()
    val saveError by vm.saveError.collectAsState()
    val importNotice by vm.importNotice.collectAsState()
    var showCorruptReset by rememberSaveable { mutableStateOf(false) }
    // ★R1：当前选中歌单（单一真源，来自 VM；恒存在）。
    val selectedListId by vm.selectedListId.collectAsState()
    val selectedIsFolder = lists.firstOrNull { it.id == selectedListId }?.type ==
        PlaylistStore.ListType.FOLDER
    val context = LocalContext.current
    // ★ 进入歌单页 / 当前曲目变化时**重新加载**：歌单可能被播放器侧（导入等）改过，
    //   而本 VM 的 _lists 是内存缓存 → 否则数量/曲目显示陈旧。
    LaunchedEffect(selectedListId) { vm.reload() }
    var newName by rememberSaveable { mutableStateOf("") }
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    // ★2026-10-26：每个歌单当前展示多少首（分段加载）。
    //   实测默认歌单有 1002 首，全部组合会卡好几秒 —— 先显示 100，可点「再加载」。
    val trackLimit = remember { mutableStateMapOf<String, Int>() }
    // 收起时重置该歌单的分段计数（下次展开又是前 100 首）
    LaunchedEffect(expandedId) {
        if (expandedId == null) trackLimit.clear()
    }


    /**
     * ★2026-10-26：单曲导入（之前只有文件夹导入，想加一首得建整个文件夹）。
     *
     * 为何用 `OpenMultipleDocuments` 而不是 `OpenDocument`：
     * 一次能选多首，且不改变用户已有习惯（单选也能用）。
     */
    val pickFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
        var failed = 0
        uris.forEach { u ->
            val ok = runCatching {
                context.contentResolver.takePersistableUriPermission(
                    u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }.isSuccess
            if (!ok) failed++
        }
        if (failed > 0) {
            // ★B6：授权失败不再静默（重启后会 SecurityException）。
            Toast.makeText(
                context,
                context.getString(R.string.pl_grant_failed_many, failed),
                Toast.LENGTH_LONG,
            ).show()
        }
        vm.importFilesAsync(uris, intoListId = selectedListId)
    }

    val pickFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        android.util.Log.i("PlaylistVm", "pickFolder callback uri=${uri?.redacted()}")
        if (uri == null) {
            android.util.Log.i("PlaylistVm", "pickFolder: 用户取消")
        } else {
            // ★ 持久化 tree 权限：否则 app 重启/后续访问该文件夹下的子文档时
            //   会 SecurityException → 播放报 ERROR_CODE_IO_UNSPECIFIED。
            val ok = runCatching {
                // P2-20：导入/播放文件夹只需读；固定 READ|WRITE 是过度授权。
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                true
            }.getOrElse {
                android.util.Log.w("PlaylistVm", "takePersistableUriPermission 失败", it)
                false
            }
            android.util.Log.i("PlaylistVm", "pickFolder: persist=$ok，开始 importFolder")
            if (!ok) {
                Toast.makeText(
                    context,
                    context.getString(R.string.pl_folder_grant_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
            // ★ 选文件夹导入 = **总是新建一个文件夹歌单**
            vm.importFolderAsync(uri, intoListId = null)
        }
    }

    // ★B6/#13：失效曲“重新授权”入口——重新选同一个文件后替换 uri。
    // 必须 rememberSaveable：系统文档选择器可能触发 Activity 重建，普通 remember 会丢 target。
    var reauthListId by rememberSaveable { mutableStateOf<String?>(null) }
    var reauthOldUri by rememberSaveable { mutableStateOf<String?>(null) }
    val reauthPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val listId = reauthListId
        val oldUri = reauthOldUri
        reauthListId = null
        reauthOldUri = null
        if (uri == null || listId == null || oldUri == null) {
            return@rememberLauncherForActivityResult
        }
        val granted = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.isSuccess
        if (!granted) {
            Toast.makeText(context, context.getString(R.string.pl_grant_failed), Toast.LENGTH_LONG).show()
        }
        vm.replaceTrackUri(listId, oldUri, uri.toString())
    }

    // ★⑪：横屏一行（否则下方没空间选歌单）；竖屏两行（命名单独一行，不挤）。
    val isLandscape =
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // ★⑩：去掉顶部"歌单"大标题（底栏已有"歌单"tab，避免重复）。
        val nameField: @Composable (Modifier) -> Unit = { m ->
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text(stringResource(R.string.pl_new_name)) },
                singleLine = true,
                modifier = m,
            )
        }
        val createBtn: @Composable () -> Unit = {
            Button(onClick = {
                if (newName.isNotBlank()) {
                    vm.createList(newName.trim()); newName = ""
                }
            }) { Text(stringResource(R.string.pl_create), maxLines = 1) }
        }
        val importBtn: @Composable () -> Unit = {
            // ★2026-10-26：文件夹导入（新建文件夹歌单）
            OutlinedButton(onClick = { pickFolder.launch(null) }) {
                Text(stringResource(R.string.pl_import_folder), maxLines = 1)
            }
        }
        // ★2026-10-26：单曲/多选导入（追加到**当前选中**歌单）
        val importFilesBtn: @Composable () -> Unit = {
            OutlinedButton(
                enabled = !selectedIsFolder,
                onClick = {
                // MIME 里包含 ncm：系统选择器默认不认，得显式列出
                pickFiles.launch(
                    arrayOf(
                        "audio/*",
                        "application/ogg",
                        "application/x-flac",
                        // NCM 没有标准 MIME，用通配让它可选
                        "application/octet-stream",
                    ),
                )
            }) {
                Text(stringResource(R.string.pl_import_single), maxLines = 1)
            }
        }
        if (isLandscape) {
            // 横屏：四件挤一行
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                nameField(Modifier.weight(1f))
                createBtn()
                importFilesBtn()
                importBtn()
            }
        } else {
            // 竖屏：命名单独一行；按钮分两行（三个按钮一行太挤）
            nameField(Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                createBtn()
                importFilesBtn()
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                importBtn()
            }
        }

        HorizontalDivider()

        LaunchedEffect(importNotice) {
            importNotice?.let {
                Toast.makeText(context, it, Toast.LENGTH_LONG).show()
                vm.clearImportNotice()
            }
        }

        if (saveError != null) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Text(
                    saveError.orEmpty(),
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }

        if (corrupt) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        stringResource(R.string.pl_corrupt_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        stringResource(R.string.pl_corrupt_message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    TextButton(onClick = { showCorruptReset = true }) {
                        Text(stringResource(R.string.pl_corrupt_reset))
                    }
                }
            }
        }

        if (showCorruptReset) {
            AlertDialog(
                onDismissRequest = { showCorruptReset = false },
                title = { Text(stringResource(R.string.pl_corrupt_confirm_title)) },
                text = { Text(stringResource(R.string.pl_corrupt_confirm_message)) },
                confirmButton = {
                    TextButton(onClick = {
                        showCorruptReset = false
                        vm.recoverCorruptPlaylist()
                    }) { Text(stringResource(R.string.pl_corrupt_confirm)) }
                },
                dismissButton = {
                    TextButton(onClick = { showCorruptReset = false }) {
                        Text(stringResource(R.string.pl_corrupt_cancel))
                    }
                },
            )
        }

        if (lists.isEmpty()) {
            Text(stringResource(R.string.pl_empty), style = MaterialTheme.typography.bodyMedium)
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(lists, key = { it.id }) { p ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // ★ 点左侧信息区 = 选中该歌单并播放（停当前 → 播它上次/首曲）
                            Column(
                                modifier = Modifier.weight(1f)
                                    .clickable { vm.selectList(p.id); onSelectPlaylist(p.id) },
                            ) {
                                // ★R1：高亮 = 当前**选中**歌单（恒存在）
                                val isSelected = p.id == selectedListId
                                Text(
                                    (if (isSelected) "♪ " else "") + p.name +
                                        if (p.isDefault) stringResource(R.string.pl_default_suffix) else "",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    stringResource(
                                        if (p.type == PlaylistStore.ListType.FOLDER) R.string.pl_summary_folder
                                        else R.string.pl_summary_file,
                                        p.tracks.size,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (p.isDefault) {
                                // 默认歌单：不可删；提供“清空”（清空后若正在播它 → 停播，但**保留选中**）
                                TextButton(onClick = { vm.clearList(p.id); onPlaylistCleared(p.id) }) { Text(stringResource(R.string.pl_clear)) }
                            } else {
                                TextButton(onClick = { vm.deleteList(p.id); onPlaylistRemoved(p.id) }) { Text(stringResource(R.string.pl_delete)) }
                            }
                            // ★ 展开/收起：独立箭头按钮
                            TextButton(onClick = {
                                expandedId = if (expandedId == p.id) null else p.id
                            }) { Text(if (expandedId == p.id) "▴" else "▾") }
                        }

                        /*
                         * ★2026-10-26 性能修正：以前会**一次性组合全部曲目**。
                         * 实测歌单有 **1002 首** —— 建 1002 个 Row
                         * （每个又含 3 个 TextButton）会卡好几秒。
                         *
                         * 为何不 flatten 成外层 LazyColumn 的 item：
                         * 曲目嵌在 Card→Column 里，拿不到外层的 LazyListScope
                         * （Compose 会报 “cannot be called with an implicit receiver”）；
                         * 而嵌套 LazyColumn 会同方向嵌套滚动（直接抛异常）。
                         *
                         * 所以用**分段展开**：先只渲染前 [PAGE] 首，
                         * 底部给一个「再加载」按钮。
                         */
                        if (expandedId == p.id) {
                            val shown = minOf(p.tracks.size, trackLimit[p.id] ?: PAGE)
                            p.tracks.take(shown).forEachIndexed { idx, t ->
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable { onPlayTrack(p.id, idx) }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // 高亮按"曲目身份（uri）"而非 index
                                    val isCurrent = p.id == selectedListId &&
                                        (if (currentUri != null) t.uri == currentUri
                                        else idx == currentTrackIndex)

                                    // 拆成「歌名 / 艺人 + 状态」两行（见 TrackTitleFormatter）
                                    val fmt = TrackTitleFormatter.format(t.title)
                                    val badgeText = when (fmt.badge) {
                                        TrackTitleFormatter.Badge.NEEDS_DECODE -> stringResource(R.string.title_needs_decode)
                                        TrackTitleFormatter.Badge.ENCRYPTED -> stringResource(R.string.title_encrypted)
                                        TrackTitleFormatter.Badge.UNKNOWN -> stringResource(R.string.title_unknown)
                                        TrackTitleFormatter.Badge.NONE -> ""
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            (if (isCurrent) "▶ " else "") + fmt.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (isCurrent) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (fmt.hasArtist || badgeText.isNotEmpty()) {
                                            Text(
                                                listOfNotNull(
                                                    fmt.artist.ifBlank { null },
                                                    badgeText.ifBlank { null },
                                                ).joinToString("  "),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (t.uri in brokenTrackUris) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    stringResource(R.string.pl_need_reauth),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.error,
                                                    maxLines = 1,
                                                )
                                                TextButton(onClick = {
                                                    reauthListId = p.id
                                                    reauthOldUri = t.uri
                                                    reauthPicker.launch(arrayOf("audio/*"))
                                                }) {
                                                    Text(
                                                        stringResource(R.string.pl_reauth),
                                                        style = MaterialTheme.typography.labelSmall,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    // 排序：仅**文件歌单**可排
                                    if (p.type == PlaylistStore.ListType.FILE) {
                                        TextButton(
                                            onClick = { vm.moveTrack(p.id, idx, idx - 1); onTrackMoved(p.id, idx, idx - 1) },
                                            enabled = idx > 0,
                                        ) { Text("↑") }
                                        TextButton(
                                            onClick = { vm.moveTrack(p.id, idx, idx + 1); onTrackMoved(p.id, idx, idx + 1) },
                                            enabled = idx < p.tracks.size - 1,
                                        ) { Text("↓") }
                                        TextButton(onClick = {
                                            vm.removeTrack(p.id, t.uri)
                                            onTrackRemoved(p.id, t.uri)
                                        }) {
                                            Text(stringResource(R.string.pl_remove))
                                        }
                                    }
                                }
                            }

                            if (shown < p.tracks.size) {
                                TextButton(
                                    onClick = { trackLimit[p.id] = shown + PAGE },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        stringResource(
                                            R.string.pl_load_more,
                                            minOf(PAGE, p.tracks.size - shown),
                                            p.tracks.size - shown,
                                        ),
                                    )
                                }
                            }

                            if (p.folderUri != null) {
                                TextButton(onClick = { vm.rescanFolderAsync(p.id) }) {
                                    Text(stringResource(R.string.pl_rescan))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
