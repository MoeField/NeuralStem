package pub.miku.neuralstem.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pub.miku.neuralstem.R
import pub.miku.neuralstem.player.MixScreen
import pub.miku.neuralstem.player.PlayerScreen
import pub.miku.neuralstem.player.PlayerViewModel
import pub.miku.neuralstem.playlist.PlaylistScreen
import pub.miku.neuralstem.playlist.PlaylistStore
import pub.miku.neuralstem.playlist.PlaylistViewModel
import pub.miku.neuralstem.settings.SettingsScreen
import pub.miku.neuralstem.spike.EdgeSeparationSession
import pub.miku.neuralstem.spike.SeparationRepository
import java.io.File
import pub.miku.neuralstem.spike.state.SeparationDomain
import pub.miku.neuralstem.spike.state.AttachmentState
import pub.miku.neuralstem.spike.state.SeparationGuards
import pub.miku.neuralstem.spike.state.SeparationKind
import pub.miku.neuralstem.spike.state.TrackKey
import pub.miku.neuralstem.spike.SeparationScreen
import pub.miku.neuralstem.spike.Spleeter4Dsp

/**
 * 应用导航壳。
 *
 * ## 演进
 * - v1：`MainActivity(播放器) + SpikeActivity(分离页)` 两个平级 Activity（坑 32：setResult 丢失）。
 * - v2（M2）：改为 `ModalNavigationDrawer`（☰ 唤起）同 Activity 切换。
 * - **v3（恢复计划 Step 1）**：改为**底部导航栏 5 项** —— 高频页一点即达。
 *
 * ## 导航项（用户定稿）
 * `歌单 · 播放器 · 分离 · EQ · 设置`（「关于」待并入设置页）。
 *
 * > **恢复计划说明**：本步**只改导航骨架**；歌单页 / EQ 页先用占位（后续 Step 恢复其实现）。
 *
 * 不引入 Navigation 库（页面不多，用枚举状态切换即可）；
 * 图标用**文本字形**（项目零 material-icons 依赖）。
 */
enum class AppDestination(@StringRes val labelRes: Int) {
    PLAYLIST(R.string.nav_playlist),
    PLAYER(R.string.nav_player),
    SEPARATE(R.string.nav_separate),
    MIX(R.string.nav_mix),
    SETTINGS(R.string.nav_settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppShell(
    playerVm: PlayerViewModel,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    initial: AppDestination = AppDestination.PLAYER,
) {
    var current by rememberSaveable { mutableStateOf(initial) }
    // 底部导航页：返回键回播放器，而不是直接退出 App。
    BackHandler(enabled = current != AppDestination.PLAYER) {
        current = AppDestination.PLAYER
    }
    // ★G-3ux：用户在播放页点开分离开关但**无缓存** → 跳分离页时**自动开始分离**，
    //   不用用户再手动点一次「快速」。传一个递增的 token 而非布尔（可重复触发）。
    var autoStartSeparate by remember { mutableStateOf(0) }
    // ★分离页“无可用模型 → 去模型库”：递增 token，既跳设置页又直接打开模型库。
    var openModelLibToken by remember { mutableStateOf(0) }
    // ★P1：one-shot token 的生命周期只到“离开目标页”；否则 SeparationScreen/SettingsScreen
    //   重新进入组合时会拿旧 token 再次触发自动分离/自动开模型库。
    LaunchedEffect(current) {
        if (current != AppDestination.SEPARATE) autoStartSeparate = 0
        if (current != AppDestination.SETTINGS) openModelLibToken = 0
    }
    // ★⑭b：用于“分离完成但已切歌”→ snackbar 提示。
    val scope = rememberCoroutineScope()
    // 歌单 VM（供歌单页显示 + 点曲时解析 uri）
    val playlistVm: PlaylistViewModel = viewModel()
    // 播放器状态（供分离页传“当前曲”）
    val playerState by playerVm.state.collectAsState()
    // ★B6：SAF 失效曲标记（保留在歌单，不自动删）
    val brokenTracks by playerVm.brokenTracks.collectAsState()
    // ★R1/R2：当前选中歌单（单一真源；恒存在）；其类型决定播放页是否可导入。
    val playlistLists by playlistVm.lists.collectAsState()
    val selectedListId by playlistVm.selectedListId.collectAsState()
    val selectedList = playlistLists.firstOrNull { it.id == selectedListId }
    val importEnabled = selectedList?.type == PlaylistStore.ListType.FILE
    // ★B9：播放队列所属歌单（PlayerViewModel 单一真源）→ 同步歌单页选中态，
    //   避免“展开 B 点歌播放，但选中/导入仍指向 A”的分叉。
    val playerListId by playerVm.currentListIdFlow.collectAsState()
    LaunchedEffect(playerListId) {
        if (playerListId != null) playlistVm.selectList(playerListId!!)
    }
    // ★P2：歌单内容变化（导入单曲/文件夹重扫/增删）→ 同步播放队列。
    LaunchedEffect(playlistLists, playerListId) {
        val id = playerListId ?: return@LaunchedEffect
        val tracks = playlistLists.firstOrNull { it.id == id }?.tracks ?: return@LaunchedEffect
        playerVm.syncQueueFromPlaylist(id, tracks.map { Uri.parse(it.uri) to it.title })
    }

    // ★⑨④：横屏时隐藏 App 顶部标题栏（太占地方）；竖屏保留。
    val isLandscape =
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    // ★G-3：边分离边播——首段就绪 → **自动切**到流式多轨（位置 carry-over）。
    //   观察进程单例会话状态；仅在首次转到“首段就绪”时触发一次。
    val edgeSession = remember { EdgeSeparationSession.get() }
    val edgeState by edgeSession.state.collectAsState()
    // ★闸门（2026-10-20）：切轨条件从“首段就绪”改为“水位线领先够”。
    //   旧逻辑在首块产出（~4s）就切轨 → 播 4s 就掉进预分配静音区（用户实报“放一小段没声”）。
    val edgeGate by edgeSession.gate.collectAsState()
    // ★2026-11-06：用 rememberSaveable —— 旋转/Activity 重建后不能丢。
    //   丢了会再次进入下面的切轨分支，把播放位置按 startPositionMs 重置
    //   （用户实报：“旋转屏幕就跳回分离起点重新播”）。
    //
    // ★2026-11-09：从**一次性布尔**改成**会话键**。原因：缓存命中时
    //   `edgeState` 从 Done 直接到 Done、不经过 Preparing，旧的“Preparing 时
    //   edgeSwitched=false”永远不触发 → 新分离不切多轨 → lastStems 为空 →
    //   用户点分离开关报“无分离结果”。会话键 = generation + source + start，
    //   换一次分离就是新键（自动切），旋转/重建后键不变（不重复切）。
    var switchedSessionKey by rememberSaveable { mutableStateOf<String?>(null) }
    fun currentEdgeSessionKey(): String =
        "${edgeSession.generation}:${edgeSession.sourceUri}:${edgeSession.startFrame}"
    // ★G-3ux：Snackbar 文案在 Composable 上下文取（协程内不能用 stringResource）。
    val edgeSwitchedMsg = stringResource(R.string.sep_edge_switched)
    val edgeAbortedMsg = stringResource(R.string.sep_edge_aborted)
    val edgeBufferingMsg = stringResource(R.string.sep_edge_buffering)

    // ★G-3fix：分离完成（EdgeDone）→ 若为旧“半段文件”模式则切到文件播放。
    //   新版（完整曲长文件）在首段就绪时就已经切过去，此处无需再动。
    val appCtx = LocalContext.current.applicationContext as Application
    val repo = remember { SeparationRepository.get(appCtx) }
    val repoState by repo.state.collectAsState()
    // ★M3a：先只把“当前曲”同步给新领域层；旧 UI/自动切轨仍由下面的旧 effect 驱动。
    val separationDomain = remember { SeparationDomain.get(appCtx) }
    val domainSnapshot by separationDomain.snapshot.collectAsState()
    LaunchedEffect(playerState.currentUri) {
        val uri = playerState.currentUri ?: return@LaunchedEffect
        separationDomain.onTrackChanged(TrackKey(uri, 0L))
    }

    // ★M3b：Domain 的 LoadStems/DetachStems 真正落到播放器。
    val domainPlayerBridge = remember(playerVm) {
        object : SeparationDomain.PlayerBridge {
            override fun loadStems(jobId: Long, files: List<File>): Boolean {
                if (files.isEmpty()) return false
                val stems = if (files.size >= 4) {
                    files.map { f ->
                        val kind = f.nameWithoutExtension.lowercase()
                        Triple(kind, stemLabel(appCtx, kind), f)
                    }
                } else {
                    listOf(
                        Triple("vocals", stemLabel(appCtx, "vocals"), files[0]),
                        Triple("accompaniment", stemLabel(appCtx, "accompaniment"), files.getOrNull(1) ?: files[0]),
                    )
                }
                // ★v0.4.25 / D-5：手动 attach 也保持开开关前的暂停/播放态。
                val wasPlaying = playerVm.state.value.playWhenReady
                playerVm.loadMultiTrack(stems, startPositionMs = playerVm.progress.positionMs, preservePaused = true)
                if (wasPlaying) playerVm.play()
                return true
            }

            override fun detachStems() {
                if (!playerVm.toggleSeparation(false)) {
                    playerVm.exitMultiTrack()
                    playerVm.play()
                }
            }
        }
    }
    DisposableEffect(separationDomain, domainPlayerBridge) {
        separationDomain.setPlayerBridge(domainPlayerBridge)
        onDispose { separationDomain.setPlayerBridge(null) }
    }

    // ★P1：分离开关改由 Domain attach/detach；Bridge 负责真正 load/exit。
    val domainToggleSeparation: (Boolean) -> Boolean = { on ->
        if (on) {
            if (playerVm.state.value.isMultiTrack) {
                true
            } else if (separationDomain.tryAttach()) {
                // ★v0.4.16：完整分离**不会**自动挂载（reducer 只发 FINISHED_AVAILABLE 提示），
                //   必须由开关显式 attach。v0.4.14 把这条路删掉后，开关变成了"只会跳分离页重跑"，
                //   永远进不了多轨。现在 TrackKey 已规范化（v0.4.15），tryAttach 能真正成功。
                Log.i("AppShell", "分离开关(on) → Domain attach")
                true
            } else if (playerVm.toggleSeparation(true)) {
                Log.i("AppShell", "分离开关(on) → 播放器内存 stems")
                separationDomain.onPlaybackStemsLoadRequested()
                true
            } else {
                Log.i("AppShell", "分离开关(on) → 无结果，跳分离页并自动开始")
                autoStartSeparate++
                current = AppDestination.SEPARATE
                true
            }
        } else {
            // Domain 的 attachment 可能为空：2/4 轨结果播放有直接
            // PlayerViewModel.loadMultiTrack 的路径，没有经过 Domain.attach。
            // 这时 separationDomain.detach() 是 no-op，旧实现会让开关停在“开”。
            // ★v0.4.22：关闭开关 = 取消正在进行的 EDGE 任务。以前这里只调
            //   playerVm.toggleSeparation(false)，它绕过 Domain 直接 repo.cancel()；
            //   Domain job 停在 Running→收到 Cancelled 时又不是 Stopping 而被忽略 →
            //   最后被 ServiceLost 误标成「分离服务丢失」。现在先经 Domain 取消。
            val edgeJob = separationDomain.snapshot.value.job
                ?.takeIf { it.kind == SeparationKind.EDGE && !it.isTerminal }
            if (edgeJob != null) {
                Log.i("AppShell", "分离开关(off) → Domain 取消进行中的 EDGE job ${edgeJob.jobId}")
                separationDomain.cancel(edgeJob.jobId)
            }
            separationDomain.detach()
            if (playerVm.state.value.isMultiTrack) {
                Log.i("AppShell", "domain detach 无播放器 attachment，兜底退出多轨")
                playerVm.toggleSeparation(false)
                playerVm.play()
            }
            true
        }
    }
    LaunchedEffect(separationDomain) {
        separationDomain.notices.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }
    LaunchedEffect(repoState) {
        val rs = repoState as? SeparationRepository.State.EdgeDone ?: return@LaunchedEffect
        val vf = rs.vocalsFile
        val af = rs.accompanimentFile
        if (vf == null || af == null || !vf.exists() || !af.exists()) {
            Log.w("AppShell", "EdgeDone 但无文件 → 保持当前播放")
            return@LaunchedEffect
        }
        // 文件模式下，首段就绪时已经切到这些文件；这里只做一次幂等刷新（水位线置满后）。
        if (playerVm.state.value.isMultiTrack) {
            Log.i("AppShell", "EdgeDone：已在多轨文件播放，水位线已置满（全曲可 seek）")
        }
    }

    // ★缓冲提示（闸门版）：分离在跑、但水位线还没领先够 → 告诉用户“在缓冲”，
    //   而不是傻等（用户不知道为何还没切到分离结果）。
    LaunchedEffect(edgeGate) {
        if (edgeGate is EdgeSeparationSession.Gate.Buffering &&
            switchedSessionKey != currentEdgeSessionKey()
        ) {
            scope.launch {
                snackbarHostState.showSnackbar(edgeBufferingMsg)
            }
        }
    }

    // ★P0（v0.2.13）：edge fast path 可能在 <100ms 内从 Buffering 直接到 Finished，
    //   edgeState/gate 的终值与上一次会话完全相同 → 只以它们为 key 会漏掉这次切换。
    //   把 repoState 也纳入 key（fast path 的 EdgeDone 会变），确保新会话仍触发切轨。
    LaunchedEffect(edgeState, edgeGate, repoState) {
        // ★M3b：**完整分离**的自动切轨/回原曲已由 SeparationDomain 的 Effect（LoadStems）驱动。
        //
        // ⚠️ 2026-11-27：这里**不能**整体 return —— Domain 的 Effect 只覆盖完整分离（Done → LoadStems），
        //   不覆盖**边播流式切轨**（gate=Playable 时切到 stem 文件/ring buffer）。
        //   此前加了 `if (autoSwitchEnabled) return`，导致 edge 分离后永不自动切多轨：
        //   用户看到「分离波形有了但开关还是原曲」，手动开开关也因 lastStems/attach 状态混乱而异常。
        //   旧 effect 内部有 switchedSessionKey 去重，不会与 Domain 的 LoadStems 重复切同一会话。
        val st = edgeState
        val gate = edgeGate
        val sessionKey = currentEdgeSessionKey()
        val edgeSwitched = switchedSessionKey == sessionKey
        // ★切轨条件 = **闸门**（不是分离进度）：
        //   Playable = 水位线已领先 startFrame 至少 LEAD_FRAMES→ 现在切过去能连续出声；
        //   Finished = 分离已跑完，整曲都有数据 → 自然也可切。
        // ★v0.4.22：State 与 Gate 是两条独立 StateFlow，Compose 收集时可能「撕裂」：
        //   旧会话的 gate=Finished 还在组合里、新的 edge 已把 state 设为 Preparing。
        //   只凭 gate 会立刻把刚开始的分离当已完成 → 重复 loadMultiTrack。
        //   gate ready 必须同时配着同一会话已经产出的 state。
        val stateReady = st is EdgeSeparationSession.State.FirstSegmentReady ||
            st is EdgeSeparationSession.State.Running ||
            st is EdgeSeparationSession.State.Done
        val ready = stateReady && (
            gate is EdgeSeparationSession.Gate.Playable ||
                gate is EdgeSeparationSession.Gate.Finished
            )

        // ★2026-10-20 切歌保护：会话必须属于**当前曲**。
        //
        // 为何必需：`gate` 是进程级单例的，用户切歌后**旧会话仍然活着并继续推进**。
        // 旧逻辑下它会达到 Playable → 把用户**切回旧歌的多轨**。
        // 用“源文件名”比对：`sourceUri` 存的是 toFile() 后的绝对路径，
        // 而当前曲可能来自 content:// → 统一只比“文件名”。
        val sessionSource = edgeSession.sourceUri?.substringAfterLast('/')
        val currentSource = playerState.currentUri?.substringAfterLast('/')
        // ★★ 2026-11-01 修“分离跑完却不切多轨、开关点不动”
        //
        // ## 旧逻辑为何错
        // 它拿 `session.sourceUri` 与 `currentUri` 的**文件名**比较。
        // 但 `content://` 的曲会被 CurrentTrackBridge 拷成
        // `cacheDir/separate_input.mp3`，而 `session.sourceUri` 记的**就是这个临时文件名**
        // → 与真实歌名永远不相等 → 必然判为“已切歌”→ **不切轨**。
        // 真机实测：`edge gate=Finished 但会话属于 separate_input.mp3（当前 Good Night.mp3）→ 不切轨`。
        //
        // 后果链：不切轨 → loadMultiTrack 未调 → lastStems 为空 →
        //         用户点分离开关时 toggleSeparation(true) 返回 false →
        //         弹出“无分离结果”—— 看起来就是“开关点不动”。
        //
        // ## 正确判据
        // 项目里已有 [PlayerViewModel.separationMatchesCurrent]：它在**点击分离时**
        // 记下**原始 uri**（markSeparationTarget），比的是 uri 而不是临时文件名。
        // 旧的文件名比较仅作兜底（两者都非空且相等时也算属于本曲）。
        // ★B3：currentUri==null（清空歌单/未载入）绝不能算“属于当前曲”；
        //   旧实现会让旧边播会话在清空后把用户切回多轨。
        val belongsToCurrent = playerVm.separationMatchesCurrent() ||
            (sessionSource != null && currentSource != null && sessionSource == currentSource)

        if (ready && !edgeSwitched && !belongsToCurrent) {
            // 静默跳过（用户正在听新歌，不弹 snackbar 打扰）；只在日志里记一笔。
            // ★2026-11-01：把判据也打出来 —— 上次这条日志没说清“为何不切”，
            //   导致排查绕了一大圈（实际是临时文件名 vs 真实歌名）。
            Log.i(
                "AppShell",
                "edge gate=$gate 但会话不属于当前曲 → 不切轨 " +
                    "(session=$sessionSource current=$currentSource " +
                    "targetUri=${playerVm.separationTargetUriOrNull()} " +
                    "currentUri=${playerState.currentUri})",
            )
            return@LaunchedEffect
        }

        // ★P2：不能只凭“已在多轨”跳过——那会把**新一次边分离**的结果也丢掉。
        //   旋转/重建由上面的 switchedSessionKey（rememberSaveable）去重；
        //   这里只有在同一个 sessionKey 已切过时才跳过（由 edgeSwitched 判）。

        if (ready && !edgeSwitched) {
            // ★v0.4.22：用户已关过这个 job（Domain 的 suppression）→ 别凭旧的
            //   EdgeSeparationSession.gate=Finished 在 Activity/VM 重建后又自动切回来。
            //   switchedSessionKey 是 rememberSaveable/Activity 本地，重建后会归零。
            if (SeparationGuards.edgeAutoAttachSuppressed(separationDomain.snapshot.value)) {
                switchedSessionKey = sessionKey
                Log.i("AppShell", "edge gate=$gate 已就绪，但用户关闭过本 job → 不自动切轨")
                return@LaunchedEffect
            }
            // ★v0.4.22：Domain 的 CoverageUpdated→LoadStems 可能已经先一步挂载
            //   （同一 gate 有两条 effect 路径）。若已 attach 当前 job，不要再 load 一次。
            val domSnap = separationDomain.snapshot.value
            val domAttached = (domSnap.attachment as? AttachmentState.Loaded)
                ?.jobId == domSnap.job?.jobId
            if (domAttached) {
                switchedSessionKey = sessionKey
                Log.i("AppShell", "edge gate=$gate → Domain 已 attach，跳过重复 loadMultiTrack")
                scope.launch { snackbarHostState.showSnackbar(edgeSwitchedMsg) }
                return@LaunchedEffect
            }
            switchedSessionKey = sessionKey
            val sr = edgeSession.sampleRate.coerceAtLeast(1)
            val startMs = edgeSession.startFrame.toLong() * 1000L / sr
            // ★2026-11-06：切轨位置 = **当前播放位置**，不是分离起点。
            //   旧实现用 startFrame（用户 4s 点分离 → 切轨就回到 4s，白听一段）。
            //   stem 文件是完整曲长（未分离区静音），只要不超过水位线就能连续播；
            //   ★2026-11-07：余量从 2s 提到 5s —— 2s 正好等于 Gate 的 SAFETY 阈值，
            //   实测切过去会立刻 Starved（停 1.7s）。5s 给分离追上留一点时间。
            val availEndMs = startMs + edgeSession.availableFrames.toLong() * 1000L / sr
            val currentMs = playerVm.progress.positionMs
            // ★B4：位置在分离起点之前（灰区）→ 保持当前位置，不要硬跳到 start。
            //   stem 这段是预分配静音，但 PlayerScreen 会显示“此段未参与本次分离”。
            //   旧实现 coerceIn(startMs,..) 会把 0:10 硬跳到 1:30，静默跳播。
            val posMs = if (currentMs < startMs) {
                currentMs
            } else {
                currentMs.coerceIn(
                    startMs,
                    (availEndMs - 5_000L).coerceAtLeast(startMs),
                )
            }
            val vf = edgeSession.vocalsFile
            val af = edgeSession.accompFile
            if (vf != null && af != null) {
                // ★G-3-重构（文件模式）：直接播**完整曲长的 stem 文件**。
                //   文件从 0 就是对的（未分离区是静音），所以不需要 seek 补偿。
                //
                // ★闸门（2026-10-20）：水位线已领先 startFrame 至少 LEAD_FRAMES，
                //   切到当前位置能连续出声，不会撞上未分离的静音区。
                Log.i(
                    "AppShell",
                    "edge gate=${edgeGate} → 文件模式播 ${vf.name} @${posMs}ms " +
                        "(current=${currentMs} start=${startMs} availEnd=${availEndMs})",
                )
                playerVm.loadMultiTrack(
                    listOf(
                        Triple("vocals", stemLabel(appCtx, "vocals"), vf),
                        Triple("accompaniment", stemLabel(appCtx, "accompaniment"), af),
                    ),
                    startPositionMs = posMs,
                )
                playerVm.play()
                // v0.4.24 Phase 3：不在这里乐观回报 Loaded。等 Service 的 phase=ACTIVE
                // 快照到达后，PlayerViewModel.applyTracksSnapshot 再确认 Domain attachment。
                // 先标 autoAttachAttemptedFor，防止 coverage tick 的 LoadStems 再 load 一次。
                separationDomain.onPlaybackStemsLoadRequested()
            } else {
                // 回退路径（旧 ring buffer 模式）：保持原有行为。
                Log.i("AppShell", "edge gate=${edgeGate} → 流式(ring buffer) @${posMs}ms")
                playerVm.loadEdgeMultiTrack(posMs)
            }
            // ★G-3ux：告知用户“已切到分离结果，可从当前位置继续”——
            //   否则声音在用户无预期的时间点“换了一个”，易误以为出错。
            scope.launch {
                snackbarHostState.showSnackbar(edgeSwitchedMsg)
            }
            return@LaunchedEffect
        }
        // ★G-3fix：取消/失败时若已切到多轨（主轨正播 stem://），
        //   必须回退到原曲——否则 buffer 已关 → 读端 EOF → 播放卡住所声。
        val aborted = st is EdgeSeparationSession.State.Cancelled ||
            st is EdgeSeparationSession.State.Failed
        if (aborted && edgeSwitched) {
            switchedSessionKey = null
            Log.i("AppShell", "edge session aborted (${st::class.simpleName}) → 回原曲")
            // ★修正：只用 exitMultiTrack() 会“退了多轨但没播”、“1 Tracks 0 active”。
            //   必须走 toggleSeparation(false) —— 它内部 exitMultiTrack + doLoad(originalUri)
            //   重载原曲并开播（且保留 lastStems，开关再开可恢复）。
            if (!playerVm.toggleSeparation(false)) {
                // 极端情况（无 originalUri）：至少退回播放态，避免卡在 0 active。
                playerVm.exitMultiTrack()
                playerVm.play()
            }
            scope.launch {
                snackbarHostState.showSnackbar(edgeAbortedMsg)
            }
        }
    }

    // ★横屏用右侧栏（2026-10-20）：横屏下底部栏会吃掉 160/720 ≈ 22% 的高度，
    //   而右侧栏只占 ~96/1600 ≈ 6% 的宽度 —— 内容区高度从 560 涨到 720（+29%）。
    //   窄屏（竖屏）继续用底部栏（拇指可达性优先）。
    //
    //   为何右侧而不是左侧：本 App 右手持机场景多（横屏看视频/听歌），
    //   右侧栏更靠近拇指；且左侧留给内容（时间轴/波形）更自然。
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (!isLandscape) {
                TopAppBar(title = { Text(stringResource(R.string.app_name)) })
            }
        },
        bottomBar = {
            if (!isLandscape) {
                NavigationBar {
                    AppDestination.entries.forEach { dest ->
                        NavigationBarItem(
                            selected = dest == current,
                            onClick = { current = dest },
                            icon = { Text(glyphFor(dest)) },
                            label = { Text(stringResource(dest.labelRes)) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        // ★v0.4.1：分离完成事件必须在**任意页面**都能自动切文件多轨。
        //   之前只在 SeparationScreen 的 LaunchedEffect 里消费；用户在播放器页操作时
        //   事件被搁置 → 「分离已完成但开关仍是原曲 / 波形异常」。
        //   分离页自身仍会消费（下方 when 分支之前执行），这里只处理“不在分离页”的情况。
        val spikeVm: pub.miku.neuralstem.spike.SpikeViewModel = viewModel()
        val playStems2: (pub.miku.neuralstem.spike.SpikeViewModel.State.Done) -> Unit = { done ->
                    // ★⑭b：若分离期间已切歌 → **不切多轨**，仅提示（防“播旧曲 stem、显新曲”错配）。
                    if (!playerVm.separationMatchesCurrent() &&
                        !separationDomain.resultBelongsToCurrent()
                    ) {
                        val t = playerVm.state.value.fileName
                        scope.launch { snackbarHostState.showSnackbar(appCtx.getString(R.string.app_sep_done_track_changed, t)) }
                    } else {
                        // ★v0.4.21（静态分析结论）：**直接载入优先**。
                        //   `tryAttach()` 在本项目的若干状态下会"返回 true 但 effect 不落地"
                        //   （Domain attachment 已 Loaded / 播放器没收到 LoadStems），
                        //   之前的写法只在 attached=false 时才直接载入 → 恰好卡死在静默态。
                        //   loadMultiTrack 是幂等的，之后再同步 Domain attachment。
                        val files = listOf(done.vocalsFile, done.accompanimentFile)
                        Log.i("AppShell", "2-stem 直接载入 stems（不依赖 attach 的返回值）")
                        playerVm.loadMultiTrack(
                            listOf(
                                Triple("vocals", stemLabel(appCtx, "vocals"), done.vocalsFile),
                                Triple("accompaniment", stemLabel(appCtx, "accompaniment"), done.accompanimentFile),
                            ),
                        )
                        playerVm.play()
                        separationDomain.onPlaybackStemsLoadRequested()
                        // ★#3：延迟 0.8s 再跳页——让用户看到“✅ 分离完成”，
                        //   而不是从 79% 直接消失（观感像“卡住后突然没了”）。
                        scope.launch {
                            delay(JUMP_DELAY_MS)
                            current = AppDestination.PLAYER
                        }
                    }
                }
        val playStems4: (List<java.io.File>) -> Unit = { files ->
                    if (!playerVm.separationMatchesCurrent() &&
                        !separationDomain.resultBelongsToCurrent()
                    ) {
                        val t = playerVm.state.value.fileName
                        scope.launch { snackbarHostState.showSnackbar(appCtx.getString(R.string.app_sep_done_track_changed, t)) }
                    } else {
                        // ★v0.4.21：同 2-stem，直接载入优先（attach 的返回值不可信）。
                        val attached = false
                        if (!attached) {
                            playerVm.loadMultiTrack(
                                files.map { f ->
                                    val kind = f.nameWithoutExtension.lowercase()
                                    Triple(kind, stemLabel(appCtx, kind), f)
                                },
                            )
                            playerVm.play()
                            separationDomain.onPlaybackStemsLoadRequested()
                        }
                        scope.launch {
                            delay(JUMP_DELAY_MS)
                            current = AppDestination.PLAYER
                        }
                    }
                }
        LaunchedEffect(spikeVm.pendingCompletion, current) {
            if (current == AppDestination.SEPARATE) return@LaunchedEffect // 分离页自己消费
            val cs = spikeVm.consumePendingCompletion() ?: return@LaunchedEffect
            when (cs.kind) {
                pub.miku.neuralstem.spike.state.SeparationKind.FULL_2 -> playStems2(
                    pub.miku.neuralstem.spike.SpikeViewModel.State.Done(
                        vocalsFile = cs.files[0],
                        accompanimentFile = cs.files[1],
                        modelLoadMs = cs.metrics.modelLoadMs,
                        inferTimeMs = cs.metrics.inferTimeMs,
                        peakPssMb = cs.metrics.peakPssMb,
                        audioDurationMs = cs.metrics.audioDurationMs,
                        fromCache = cs.metrics.fromCache,
                    ),
                )
                pub.miku.neuralstem.spike.state.SeparationKind.FULL_4 -> playStems4(cs.files)
                else -> Unit
            }
        }
        Row(modifier = Modifier.fillMaxSize()) {
            // 内容区（横屏时右侧栏占位由外层 Row 的第二个子项承担）
            Box(modifier = Modifier.weight(1f)) {
                when (current) {
            AppDestination.PLAYER -> PlayerScreen(
                modifier = Modifier.fillMaxSize().padding(padding),
                vm = playerVm,
                // ★G-3ux：无缓存点开开关 → 跳分离页 **并自动开始分离**。
                onOpenSpike = {
                    autoStartSeparate++
                    current = AppDestination.SEPARATE
                },
                // ★R2：仅选中“选择型(FILE)歌单”时可导入；导入结果追加进该歌单。
                importEnabled = importEnabled,
                onImported = { uri, title ->
                    // ★v0.4.3：走带可解码性检查的追加（公开版拒绝 AVS3 .m4a）。
                    playlistVm.appendTrackChecked(selectedListId, uri, title)
                },
                onToggleSeparationHost = domainToggleSeparation,
                // ★2026-11-01：自动消失的提示条（替代原来的 AlertDialog）。
                //   用 AppShell 现有的 snackbarHost（Scaffold 里已渲染），
                //   时长 Short ≈ 4 秒，点「去分离页」可提前关掉并跳转。
                onHint = { message, actionLabel, action ->
                    scope.launch {
                        val r = snackbarHostState.showSnackbar(
                            message = message,
                            actionLabel = actionLabel,
                            withDismissAction = false,
                            duration = SnackbarDuration.Short,
                        )
                        if (r == SnackbarResult.ActionPerformed) action?.invoke()
                    }
                },
            )

            AppDestination.SEPARATE -> SeparationScreen(
                modifier = Modifier.fillMaxSize().padding(padding),
                // 当前播放曲信息（由宿主注入, 避免平级 VM 相互引用）
                fileName = playerState.fileName,
                separationOn = playerState.isMultiTrack, // M3b：先保持真实播放器状态，M3c 再派生
                currentUri = playerState.currentUri,
                // ★2026-11-01：**必须返回 Boolean**（是否已处理）。
                //   以前这里是 `{ on -> playerVm.toggleSeparation(on) }`，
                //   签名是 Unit → 返回值被丢弃 → 无分离结果时用户看不到任何反馈。
                onToggleSeparation = domainToggleSeparation,
                // 分离页也支持提示条（与播放器页同一实现）
                onHint = { message, actionLabel, action ->
                    scope.launch {
                        val r = snackbarHostState.showSnackbar(
                            message = message,
                            actionLabel = actionLabel,
                            withDismissAction = false,
                            duration = SnackbarDuration.Short,
                        )
                        if (r == SnackbarResult.ActionPerformed) action?.invoke()
                    }
                },
                // ★⑭b：发起分离时记录“目标曲”，完成时校验。
                onSeparationStarted = { playerVm.markSeparationTarget(it) },
                // ★G-3：当前播放位置（点击时才读）；供“从当前位置起分离”。
                currentPositionMs = { playerVm.progress.positionMs },
                // ★G-3ux：分离页进度文案区分“已可播/仍在跑”。
                edgePercent = edgePercentOf(domainSnapshot),
                // ★闸门：分离跟不上播放时，分离页也说明“已暂停等待”。
                edgeStarved = playerState.separationEdge.edgeStarved,
                // ★两阶段：补前段进度
                backfillPercent = playerState.separationEdge.backfillPercent,
                // ★B4：成本门控跳过的缺口 → 分离页显示“补齐前段”入口。
                pendingBackfillMs = playerState.separationEdge.pendingBackfillMs,
                // 清缓存成功后失效 Domain 旧 job.files 与 PlayerVM.lastStems/波形。
                onCacheCleared = {
                    separationDomain.onStemsCacheCleared()
                    playerVm.invalidateStemCacheReferences()
                },
                // ★G-3ux：无缓存时跳过来 → 自动开始分离（不用用户再点一次）。
                autoStartToken = autoStartSeparate,
                // ★无可用模型时的出口：跳设置页并直接打开模型库
                onOpenModelLibrary = {
                    openModelLibToken++
                    current = AppDestination.SETTINGS
                },
                onPlayStems = playStems2,
                onPlayStems4 = playStems4,
            )

            AppDestination.SETTINGS -> SettingsScreen(
                modifier = Modifier.fillMaxSize().padding(padding),
                openModelLibraryToken = openModelLibToken,
            )

            // Step 4（范围B）：歌单页（列表管理 + 持久化）
            AppDestination.PLAYLIST -> PlaylistScreen(
                modifier = Modifier.fillMaxSize().padding(padding),
                vm = playlistVm,
                // ★R-a：点曲 → **以整个歌单为队列**、从该下标开始播（传 listId 供 T-5 进度记忆）。
                onPlayTrack = { listId, idx ->
                    playlistVm.selectList(listId)
                    playlistVm.listById(listId)?.tracks?.let { tracks ->
                        playerVm.playQueue(tracks.map { Uri.parse(it.uri) to it.title }, idx, listId)
                        current = AppDestination.PLAYER
                    }
                },
                // 选中歌单（点卡片头）→ 空歌单则清播放器（R4）；否则从“上次/首曲”开始播队列
                onSelectPlaylist = { listId ->
                    playlistVm.selectList(listId)
                    val tracks = playlistVm.listById(listId)?.tracks
                    if (tracks.isNullOrEmpty()) {
                        // ★R4：选中的歌单没曲 → 播放器清空 + 提示导入
                        playerVm.clearCurrent()
                    } else {
                        val list = playlistVm.listById(listId)
                        val last = list?.lastPlayedUri
                        val lastIdx = last?.let { u -> tracks.indexOfFirst { it.uri == u } } ?: -1
                        val idx = if (lastIdx >= 0) lastIdx else 0
                        // ★T-5：若从“上次曲”开始，则带上上次位置续播（否则从 0）。
                        val resumeMs = if (lastIdx >= 0) (list?.lastPositionMs ?: 0L) else 0L
                        playerVm.playQueue(
                            tracks.map { Uri.parse(it.uri) to it.title }, idx, listId, resumeMs,
                        )
                        current = AppDestination.PLAYER
                    }
                },
                // ★R4：清空的若是**当前选中**歌单 → 播放器清曲（非选中无影响）
                onPlaylistCleared = { listId ->
                    if (listId == selectedListId) playerVm.clearCurrent()
                },
                // ★R5：删除的若是**当前选中**歌单（非默认可删）→ VM 回落默认 + 播放器清曲
                onPlaylistRemoved = { listId ->
                    if (listId == selectedListId) playerVm.clearCurrent()
                },
                // ★B5：歌单删/排序 → 同步播放器队列。
                onTrackRemoved = { listId, uri -> playerVm.onPlaylistTrackRemoved(listId, uri) },
                onTrackMoved = { listId, from, to ->
                    playerVm.onPlaylistTrackMoved(listId, from, to)
                },
                // ★B5：高亮用队列里的原始 uri（NCM/AVS3 的 currentUri 是内部 uri，会高亮不到）。
                currentUri = playerVm.currentQueueTrackUriOrNull() ?: playerState.currentUri,
                brokenTrackUris = brokenTracks,
            )

            // Step 7 / 方案1：混音页（EQ + 分轨混音）
            AppDestination.MIX -> MixScreen(
                modifier = Modifier.fillMaxSize().padding(padding),
                vm = playerVm,
            )
                }
            }
            // ★横屏：右侧导航栏（图标 + 竖排文字）
            if (isLandscape) {
                NavigationRailBar(
                    current = current,
                    onSelect = { current = it },
                )
            }
        }
    }
}

/**
 * ★横屏的右侧导航栏（2026-10-20）。
 *
 * ## 设计意图：竖屏底部栏“转 90°”
 * 竖屏底部栏是**均分宽度**的（720px ÷ 5 = 144px 每项，中心在 66/213/360/507/654）。
 * 因此横屏就该是**均分高度**，而不是“从顶往下堆、底部留一大块空”。
 * 用 `weight(1f)` 实现均分 → 看起来就像单纯把底栏旋转了一下。
 *
 * ## 为何不直接用 NavigationRail 组件
 * 它默认靠**左**，且用 `NavigationRailItem`（带 icon 槽）——
 * 我们用文本字形不需要那个参数，直接用 Column + clickable 控制力更强。
 *
 * ## 为何图标 + 文字竖排（不是只图标）
 * 项目用**文本字形**做图标（`☰ ▶ ✂ ☷ ⚙`），语义并不直观。
 * 只放图标 = 常驻猜谜游戏；要修就得上 material-icons-extended（~1.5MB），
 * 违背项目既定取舍。⇒ 图标 + 两字标签竖排，宽 88dp 足够。
 */
@Composable
private fun NavigationRailBar(
    current: AppDestination,
    onSelect: (AppDestination) -> Unit,
) {
    // ★底部额外避让：横屏下 navigationBars 的 inset 实测为 **0**
    //   （frame=[0,720][1600,720]，手势条不占位），于是最后一项会紧贴屏幕下边。
    //   而顶部状态栏有 96px 真实避让 → 视觉上不对称。
    //   按用户要求补“上边的 1/3”（96/3 = 32px）作基准留白。
    //   与 navigationBarsInset 取 max：将来若设备真占位（三键导航），不会重叠。
    val navBarInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val railBottomPad = maxOf(navBarInset, RAIL_BOTTOM_PAD)

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxHeight().width(RAIL_WIDTH),
    ) {
        Column(
            // ★C：避开状态栏/刘海。`statusBarsPadding()` 只在横屏竖屏都生效，
            //   但现在只有横屏会走这里（竖屏用底部栏）。
            //   没有它，第一项“歌单”会被推到 y=56（压在状态栏下方边缘）。
            modifier = Modifier
                .fillMaxHeight()
                .statusBarsPadding()
                .padding(top = 4.dp, bottom = railBottomPad),
            horizontalAlignment = Alignment.CenterHorizontally,
            // ★B：均分高度（与竖屏底部栏的均分宽度对称）
        ) {
            AppDestination.entries.forEach { dest ->
                val selected = dest == current
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)          // ★均分：5 项各占 1/5 高度
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            // ★选中态背景：对齐 M3 NavigationBarItem 的“胶囊高亮”，
                            //   让右侧栅更像“把底部栅旋转了 90°”。
                            .background(
                                color = if (selected) MaterialTheme.colorScheme.secondaryContainer
                                else Color.Transparent,
                                shape = RoundedCornerShape(16.dp),
                            )
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onSelect(dest) }
                            .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            glyphFor(dest),
                            style = MaterialTheme.typography.titleMedium,
                            color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            stringResource(dest.labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/** 右侧导航栏宽度（88dp —— 够放两个汉字且不挤压内容）。 */
private val RAIL_WIDTH = 88.dp

/**
 * 右侧导航栏**底部**额外留白。
 *
 * ## 为何需要
 * 横屏下 `navigationBars` 的 inset 实测为 **0**（手势条不占位），
 * 于是最后一项紧贴屏幕下边；而顶部状态栏有 48dp 真实避让 → 视觉不对称。
 *
 * ## 数值取值
 * 顶部视觉留白（状态栏 96px → 文字顶 162px）= 66px。
 * 要求“底部约为顶部 1/3” → 22px。实测 16dp 时底部已到 50px
 * （因为 item 本身在 1/5 区域内居中还有余量），降到 6dp ≈ 22px 正好。
 */
private val RAIL_BOTTOM_PAD = 6.dp

/** 导航图标：用**文本字形**代替 material-icons（项目既定：零新增图标依赖）。 */
/**
 * stem 文件名 → 显示标签。
 *
 * ★为何按文件名而不是索引：两个分离引擎的 STEM_KINDS 顺序不同
 * （Spleeter4 是 vocals 在前，Demucs 是 drums 在前），
 * 用索引贴标签会把 id/label 全部弄错位。
 */
private fun edgePercentOf(snapshot: pub.miku.neuralstem.spike.state.SeparationSnapshot): Int? {
    val job = snapshot.job ?: return null
    if (job.kind != pub.miku.neuralstem.spike.state.SeparationKind.EDGE || job.isTerminal) return null
    val total = job.coverage.totalFrames
    if (total <= 0L) return null
    return ((job.coverage.coveredFrames.coerceIn(0L, total) * 100L) / total).toInt()
}

private fun stemLabel(context: Context, kind: String): String = when (kind) {
    "vocals" -> context.getString(R.string.stem_vocals)
    "accompaniment" -> context.getString(R.string.stem_accompaniment)
    "drums" -> context.getString(R.string.stem_drums)
    "bass" -> context.getString(R.string.stem_bass)
    "other" -> context.getString(R.string.stem_other)
    else -> kind
}

private fun glyphFor(dest: AppDestination): String = when (dest) {
    AppDestination.PLAYLIST -> "\u2630"   // ☰
    AppDestination.PLAYER -> "\u25B6"     // ▶
    AppDestination.SEPARATE -> "\u2702"   // ✂
    AppDestination.MIX -> "\u2637"        // ☷
    AppDestination.SETTINGS -> "\u2699"   // ⚙
}

/**
 * ★#3：分离完成后延迟跳页的时长（ms）。
 * 目的：让分离页上的“✅ 分离完成”与进度条收尾能被看到，
 * 而不是从 79% 直接消失（用户会以为“卡住后突然没了”）。
 */
private const val JUMP_DELAY_MS = 800L
