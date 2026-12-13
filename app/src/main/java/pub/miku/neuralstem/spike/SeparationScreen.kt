package pub.miku.neuralstem.spike

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pub.miku.neuralstem.R
import pub.miku.neuralstem.devtools.EdgeProbe
import pub.miku.neuralstem.export.StemExporter
import pub.miku.neuralstem.spike.state.SeparationUi
import pub.miku.neuralstem.spike.state.SeparationUiMapper
import pub.miku.neuralstem.settings.SettingsRepository
import java.io.File

/** ★D-4：分离页档位按钮的“实时档”门槛（纯推理 RTF）。与 SettingsViewModel 保持一致。 */
private const val REALTIME_RTF = 2f

/**
 * 分离页（**Step 10 重构**）：**直接作用于当前播放曲**（不再手动导入）。
 *
 * - 顶部显示当前曲目（歌单名 + 曲名 + n/N）；无曲时空态。
 * - **档位按钮**（★D-3）：按轨数 2 行（2 轨：快速/均衡/质量；4 轨：快速/质量），
 *   点即跑；每档的**具体模型**在设置里选（[SettingsRepository.tierOption]）。
 * - **分离开关**与播放页同一状态（[onToggleSeparation]）。
 * - 完成 → **自动切多轨**（[onPlayStems]/[onPlayStems4]，**只对转换响应**，避免遗留 Done 误触发）。
 * - 布局用 [FlowRow]/全宽，避免 720px 宽屏挤压。
 *
 * ## 架构约束
 * [SpikeViewModel]（分离）与播放 VM 是**平级 VM，互不引用**；当前曲信息与播放器动作由宿主
 * （AppShell）以**参数 + 回调**注入。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SeparationScreen(
    modifier: Modifier = Modifier,
    vm: SpikeViewModel = viewModel(),
    fileName: String = "",
    playlistName: String = "",
    trackIndex: Int = -1,
    trackCount: Int = 0,
    separationOn: Boolean = false,
    currentUri: String? = null,
    /**
     * 分离开关切换。
     *
     * ★2026-11-01：签名从 `(Boolean) -> Unit` 改为返回 `Boolean`（是否已处理）。
     * 原来只回传 boolean 而不接收结果 → “无分离结果”时**无法告知用户**
     * （回调里 `playerVm.toggleSeparation(on)` 的返回值被直接丢弃）。
     * 现在与播放器页行为对齐：返回 false 就弹提示条。
     *
     * @return true = 已处理；false = 尚无分离结果
     */
    onToggleSeparation: (Boolean) -> Boolean = { false },
    onPlayStems: (SpikeViewModel.State.Done) -> Unit = {},
    onPlayStems4: (List<File>) -> Unit = {},
    // ★⑭b：发起分离时通知宿主“本次针对哪首曲”（uri），供完成时校验。
    onSeparationStarted: (String?) -> Unit = {},
    // ★G-3：当前播放位置(ms)，供“从当前位置起分离”；由宿主注入 lambda（点击时才读）。
    currentPositionMs: () -> Long = { 0L },
    // ★G-3ux：边分离边播进行中的百分比（null=无活动会话）——用于进度文案区分。
    edgePercent: Int? = null,
    /**
     * ★闸门（2026-10-20）：分离跟不上播放，播放已被闸门自动暂停。
     *
     * 仅用于**解释现状**（“为什么没声”），不参与任何门控逻辑。
     */
    edgeStarved: Boolean = false,
    /**
     * ★两阶段（2026-10-20）：阶段 1 已完成、正在回头补前段（0..100）；null = 没在补。
     *
     * 补前段期间 Domain 仍是 Preparing/Decoding，但**正向那段已可完整播放** →
     * UI 要显示“已可完整播放 · 正在补前段”而不是“准备中”（误导）。
     */
    backfillPercent: Int? = null,
    /**
     * ★成本门控（2026-10-20）：本次会话没自动补的前段缺口（毫秒）；0 = 无缺口。
     */
    pendingBackfillMs: Long = 0L,
    /**
     * ★用户点「补齐前段」时调用。null = 不提供入口（仅显示提示）。
     *
     * ★实现约定（2026-10-20）：宿主只需用 `fromPositionMs = 0` 重新发起边播分离。
     *   `startEdge` 会读到已有 manifest（resumable），自动跳过已分离区间，
     *   只补缺口 → 不需要另写一条“续算”代码路径。
     */
    onBackfillNow: (() -> Unit)? = null,
    /**
     * 磁盘缓存清理成功后回调（参数 = 删除目录数）。
     * 宿主据此让 Domain/PlayerVM 失效旧 stem 引用。
     */
    onCacheCleared: ((Int) -> Unit)? = null,
    /**
     * ★G-3ux：自动开始分离的触发 token。
     *
     * 使用递增整数而非布尔：同一值不重复触发，新值（+1）才触发 →
     * 用户每次从播放页“无缓存点开关”都能重新触发，而重组不会误触。
     */
    autoStartToken: Int = 0,
    /**
     * ★跳转到「设置 › 模型库」（无可用模型时给用户一个出口）。
     *
     * null = 不提供跳转（仅显示文案）。由宿主 AppShell 注入。
     */
    onOpenModelLibrary: (() -> Unit)? = null,
    /**
     * ★2026-11-01：**自动消失的提示条**（由宿主用 Snackbar 实现）。
     *
     * ## 为何分离页也需要它
     * 分离页也有一个分离开关，而它的回调以前是直接
     * `onToggleSeparation(it)` —— **返回 false（无分离结果）时没有任何反馈**，
     * 用户点下去就是“没反应”，和修复前的播放器页是一模一样的问题。
     * 现在两个页面的开关行为对齐：都会给提示条。
     */
    onHint: (message: String, actionLabel: String?, onAction: (() -> Unit)?) -> Unit =
        { _, _, _ -> },
) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as Application
    val scope = rememberCoroutineScope()
    // ★全局共用：设置仓库（档位选择/边播开关/下载代理等）。
    //   原先定义在后面（仅档位区用），现上移——因为 startTwoTier/startTier 也要读它。
    val settingsRepo = remember { SettingsRepository(app) }
    // benchmark 缓存（本机实测/内置免跑）→ 速度簇归属 + 实时标记
    val benchRtfAll = DeviceBenchmark(app).cached()
    val benchRtf: Map<String, Float> = benchRtfAll.mapValues { it.value.rtf }
    // ★G-1b：首启**强制**检测完成才能用分离——未检测(无缓存)则门控。
    val benchmarked = benchRtfAll.isNotEmpty()
    // ★P2-3 第 2/3 步：显示态和完成副作用都由 Domain 驱动。
    val domainSnapshot by vm.domainSnapshot.collectAsState()
    val pendingCompletion by vm.pendingCompletion.collectAsState()
    val cancelledNotice by vm.cancelledNotice.collectAsState()
    val domainUi = remember(domainSnapshot, edgePercent) {
        SeparationUiMapper.map(domainSnapshot, edgePercent)
    }
    val domainPhase = domainUi?.phase
    val domainKind = domainUi?.kind
    val fromCache = domainSnapshot.job?.metrics?.fromCache == true
    // ★2026-11-07：边播完成后的短时完成态（5s 后自动消失）。
    val lastEdgeDone by vm.lastEdgeDone.collectAsState()
    // ★F5.4：分离完成时的触感反馈。
    val haptic = LocalHapticFeedback.current
    var cacheMsg by remember { mutableStateOf<String?>(null) }
    var exportMsg by remember { mutableStateOf<String?>(null) }
    var pendingExportFiles by remember { mutableStateOf<List<File>?>(null) }

    fun doExport(files: List<File>) {
        val song = fileName.ifBlank { "song" }
        scope.launch(Dispatchers.IO) {
            val msg = StemExporter.export(
                app,
                song,
                files,
                modelName = StemExporter.inferModelDirName(files),
            )
            withContext(Dispatchers.Main) { exportMsg = msg }
        }
    }

    // ★P1-3：API<29 写公共 Music 需要 WRITE_EXTERNAL_STORAGE；API29+ 走 MediaStore。
    val exportPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val files = pendingExportFiles
        pendingExportFiles = null
        if (granted && files != null) {
            doExport(files)
        } else {
            exportMsg = app.getString(R.string.sep_export_need_permission)
        }
    }
    fun requestExport(files: List<File>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingExportFiles = files
            exportPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            doExport(files)
        }
    }

    val hasSong = fileName.isNotBlank() && !currentUri.isNullOrBlank()
    val busy = domainUi?.busy == true

    val uiStatus = when (domainPhase) {
        null -> if (cancelledNotice) "cancelled" else "idle"
        SeparationUi.Phase.PREPARING -> "preparing"
        SeparationUi.Phase.DECODING ->
            if (backfillPercent != null) "backfilling($backfillPercent%)" else "decoding"
        SeparationUi.Phase.RUNNING ->
            if (backfillPercent != null) {
                "playable·backfilling($backfillPercent%)"
            } else if (edgePercent != null) {
                (if (separationOn) "playable" else "waiting") + "·separating(${domainUi?.percent ?: 0}%)"
            } else {
                "separating(${domainUi?.percent ?: 0}%)"
            }
        SeparationUi.Phase.DONE -> "done(${domainKind})"
        SeparationUi.Phase.FAILED -> "failed"
        SeparationUi.Phase.CANCELLING -> "cancelling"
    }
    LaunchedEffect(uiStatus, edgeStarved, busy) {
        EdgeProbe.log("SepUI", "text=$uiStatus starved=$edgeStarved busy=$busy")
    }

    // ★2026-11-07：解码阶段没有真实进度回调 → 至少显示“已解码 x 秒”。
    var decodingSeconds by remember { mutableIntStateOf(0) }
    val decoding = domainPhase == SeparationUi.Phase.DECODING
    LaunchedEffect(decoding) {
        decodingSeconds = 0
        if (decoding) {
            while (true) {
                delay(1_000)
                decodingSeconds++
            }
        }
    }

    // ---- 完成 → 自动切多轨（Domain 一次性事件，按 jobId 去重）----
    LaunchedEffect(pendingCompletion) {
        val done = vm.consumePendingCompletion() ?: return@LaunchedEffect
        when (done.kind) {
            pub.miku.neuralstem.spike.state.SeparationKind.FULL_2 -> onPlayStems(
                SpikeViewModel.State.Done(
                    vocalsFile = done.files[0],
                    accompanimentFile = done.files[1],
                    modelLoadMs = done.metrics.modelLoadMs,
                    inferTimeMs = done.metrics.inferTimeMs,
                    peakPssMb = done.metrics.peakPssMb,
                    audioDurationMs = done.metrics.audioDurationMs,
                    fromCache = done.metrics.fromCache,
                ),
            )
            pub.miku.neuralstem.spike.state.SeparationKind.FULL_4 -> onPlayStems4(done.files)
            else -> Unit
        }
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    /** 统一入口：sherpa 引擎（Spleeter 2-stem / UVR）。 */
    fun startSherpaOption(uri: String, opt: SepOption.Sherpa, isTwoFast: Boolean) {
        // ★⑭b：记录本次分离针对的曲（供完成时校验是否已切歌）。
        onSeparationStarted(uri)
        scope.launch {
            val src = CurrentTrackBridge.toFile(app, uri)
            if (src == null) {
                cacheMsg = app.getString(R.string.sep_uri_unreadable)
                return@launch
            }
            Log.i("SepScreen", "startOption: ${opt.id} (${opt.displayName})")
            // ★G-3：边分离边播（仅 2-stem + 极快簇 + 开关开）→ 从当前位置起。
            val useEdge = settingsRepo.edgeSeparationEnabled && isTwoFast &&
                opt.spec.engine == SherpaSourceSeparation.MODE_SPLEETER
            if (useEdge) {
                val posMs = currentPositionMs()
                Log.i("SepScreen", "startOption: EDGE from=${posMs}ms")
                vm.startEdgeOption(src, posMs, currentUri)
            } else {
                vm.startOption(src, opt, currentUri)
            }
        }
    }

    /**
     * ★成本门控（2026-10-20）：用户点「补齐前段」→ 从头重新发起一次边播分离。
     *
     * ## 为何简单重跑即可
     * `SeparationRepository.startEdge` 会读已有 manifest（resumable = true）：
     * - 复用文件（不 setLength 抹掉数据）
     * - 阶段 1 若 startFrame 已覆盖 → 跳过
     * - 阶段 2 补 [0, startFrame)
     * 所以传 `fromPositionMs = 0` 就等价于“把没分离的都补上”。
     *
     * 传 0 而不是当前位置：用户此刻可能已听到曲尾，用当前位置会漏掉中间。
     */
    fun backfillNow() {
        val uri = currentUri ?: return
        onSeparationStarted(uri)
        scope.launch {
            val src = CurrentTrackBridge.toFile(app, uri)
            if (src == null) {
                cacheMsg = app.getString(R.string.sep_uri_unreadable)
                return@launch
            }
            Log.i("SepScreen", "backfillNow: 从头发起，让 startEdge 自动跳过已完成区间")
            vm.startEdgeOption(src, 0L, currentUri)
        }
    }

    /** 统一入口：非 sherpa（Spleeter4 / Demucs）。 */
    fun startNonSherpaOption(uri: String, opt: SepOption) {
        onSeparationStarted(uri)
        scope.launch {
            val src = CurrentTrackBridge.toFile(app, uri)
            if (src == null) {
                cacheMsg = app.getString(R.string.sep_uri_unreadable)
                return@launch
            }
            Log.i("SepScreen", "startOption: ${opt.id}")
            vm.startOption(src, opt, currentUri)
        }
    }

    /**
     * ★2026-10-20：启动一次 **2 轨·速度簇** 分离。
     *
     * 选哪个模型由设置决定（`twoTierModelId`）；只用已安装的候选。
     */
    fun startTwoTier(tc: TierChoices2) {
        val uri = currentUri ?: return
        val installed = tc.candidates.filter { it.spec.isInstalled(app) }
        val savedId = settingsRepo.twoTierModelId(tc.speedTier, null)
        val chosen = installed.firstOrNull { it.id == savedId } ?: installed.firstOrNull() ?: return
        startSherpaOption(uri, chosen, isTwoFast = tc.speedTier == SpeedTier.ULTRA)
    }

    /** ★D-3（4 轨仍用）：点「档位」→ 用设置里该档选的模型启动分离。 */
    fun startTier(tc: TierChoices) {
        val uri = currentUri ?: return
        val opt = settingsRepo.tierOption(tc.stem, tc.tier) ?: tc.default()
        if (opt is SepOption.Sherpa) {
            startSherpaOption(uri, opt, isTwoFast = false)
        } else {
            startNonSherpaOption(uri, opt)
        }
    }

    // ★G-3ux：从播放页“无缓存点开关”跳过来 → **自动开始分离**（2 轨·快速档）。
    //   用 token 而非布尔：重组不触发；每次新 token（+1）才触发一次。
    var handledAutoToken by remember { mutableStateOf(0) }
    LaunchedEffect(autoStartToken) {
        if (autoStartToken <= 0 || autoStartToken == handledAutoToken) return@LaunchedEffect
        handledAutoToken = autoStartToken
        if (!hasSong || busy || !benchmarked) {
            Log.i("SepScreen", "autoStart 跳过：hasSong=$hasSong busy=$busy benched=$benchmarked")
            return@LaunchedEffect
        }
        val ultra = TierRegistry.twoStemTiers(benchRtf)
            .firstOrNull { it.speedTier == SpeedTier.ULTRA }
            ?.takeIf { tc -> tc.candidates.any { it.spec.isInstalled(app) } }
        if (ultra != null) {
            Log.i("SepScreen", "autoStart：自动开始 2 轨·极快分离")
            startTwoTier(ultra)
        }
    }

    // ★⑬：横屏左右分栏（右栏=档位；左栏=其余）；竖屏保持单列。
    val isLandscape =
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    // ★⑬：当前可导出的 stem 文件。
    //
    // ★2026-11-01 真机发现：旧实现是 `separationTask as? Done4`，但
    // `consumeSeparationDone()` 会把状态置回 Idle，而 UI 在完成时**立即消费**它
    // → 分离一结束，separationTask 就不再是 Done2/Done4 → **导出按钮永远置灰**。
    // 实测：完成分离后按钮 `enabled=false`，`/sdcard/Music/separate` 从未被创建。
    //
    // ★P2-3 第一步：导出改为直接从 Domain snapshot 派生（不再读并行 lastExportable）。
    //   job 必须是 Finished 且 trackKey 属于当前曲；文件存在性由 VM 兜底。
    val exportableFiles = remember(domainSnapshot, currentUri) {
        vm.exportableFiles(currentUri)
    }
    LaunchedEffect(currentUri, domainSnapshot) {
        EdgeProbe.log(
            "SepUI",
            "domain export files=${exportableFiles?.size ?: 0}",
        )
    }

    // ★⑬：档位区（横屏在右栏 / 竖屏在中间）—— 抽成 lambda 复用。
    val tierSection: @Composable () -> Unit = {
        //   ★D-3：按轨数 2 行；每行 = 档位按钮（点即跑）。
        //   ★D-4：按 benchmark 结果在按钮标“⚡ 实时档”。
        //   ★G-1b：未检测（无 benchmark 缓存）→ 门控：按钮禁用 + 提示先检测。
        Text(stringResource(R.string.sep_title), style = MaterialTheme.typography.titleMedium)
        if (!benchmarked) {
            Text(
                stringResource(R.string.sep_gate_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        // ==================== 2 轨：4 个速度簇（动态）====================
        // 只显示：① 设置里启用 且 ② 至少有一个候选已安装。
        //
        // ★2026-10-20：用 `app` 作 remember key —— 之前 `remember(benchRtf, settingsRepo)`
        //   在“下载完模型返回本页”时不会重算（benchRtf/settingsRepo 都没变，
        //   但磁盘上多了文件），导致按钮不出现。改为**每帧现算**（几次文件 stat，廉价）。
        val twoTiers = TierRegistry.twoStemTiers(benchRtf)
            .filter { settingsRepo.twoTierEnabled(it.speedTier) }
            .filter { tc -> tc.candidates.any { it.spec.isInstalled(app) } }
        if (twoTiers.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.sep_stem_two),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // ★用户要求：4 档 → 2×2；≤3 档 → 一排
                if (twoTiers.size == 4) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            twoTiers.take(2).forEach { tc ->
                                TwoTierButton(tc, hasSong && !busy && benchmarked) { startTwoTier(tc) }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            twoTiers.drop(2).forEach { tc ->
                                TwoTierButton(tc, hasSong && !busy && benchmarked) { startTwoTier(tc) }
                            }
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        twoTiers.forEach { tc ->
                            TwoTierButton(tc, hasSong && !busy && benchmarked) { startTwoTier(tc) }
                        }
                    }
                }
            }
        }

        // ==================== 4 轨：两档（可禁用，2026-10-20）====================
        //
        // ★标题**恒显示**（即使用户把两档都关了）——否则用户会以为“4 轨功能没了”。
        //   两档全关 → 一行灰字指路去设置；灰字而非红字：用户自己的选择，不是错误。
        //
        // ★2026-10-20 修复：**同时按“已安装”过滤** —— 之前只看开关，
        //   没装 Spleeter 4-stem / Demucs 时按钮照样显示，点了跑不了（`tierOption`
        //   返回未装的候选）。现在未安装的档不显示按钮，并汇总提示“去模型库下载”。
        val fourEnabled = TierRegistry.FOUR_TIERS.filter { settingsRepo.fourTierEnabled(it.tier) }
        val fourTiers = fourEnabled.filter { tc ->
            // ★用 SepOption.isInstalled（2026-10-20 修）：
            //   之前写 `(opt as? SepOption.Sherpa)?.spec?.isInstalled(app) == true`，
            //   而 Spleeter4 / Demucs 不是 Sherpa → 恒 false → 装好了也不出按钮。
            val opt = settingsRepo.tierOption(tc.stem, tc.tier) ?: tc.default()
            opt.isInstalled(app)
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.sep_stem_four),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                fourEnabled.isEmpty() -> Text(
                    stringResource(R.string.sep_four_all_disabled),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                fourTiers.isEmpty() -> Text(
                    stringResource(R.string.sep_four_none_installed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                else -> FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    fourTiers.forEach { tc ->
                        val opt = settingsRepo.tierOption(tc.stem, tc.tier) ?: tc.default()
                        val rtf = benchRtf[opt.id]
                        val realtime = rtf != null && rtf >= REALTIME_RTF
                        Button(
                            onClick = { startTier(tc) },
                            enabled = hasSong && !busy && benchmarked,
                        ) {
                            val tierName = stringResource(tc.tier.labelRes)
                            Text(if (realtime) "⚡ $tierName" else tierName)
                        }
                    }
                }
            }
        }

        // ==================== 全局空态（两轨与四轨都无可用模型）====================
        //
        // ★2026-10-20 新增：之前若无任何模型，两区都不渲染任何内容 → 屏幕上只剩
        //   “分离”标题和一片空白，用户不知道是出错还是没配置。
        //   现在给一个明确的出口：“去模型库下载”。
        if (twoTiers.isEmpty() && fourTiers.isEmpty()) {
            HorizontalDivider()
            Text(
                stringResource(R.string.sep_no_models_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                stringResource(R.string.sep_no_models_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (onOpenModelLibrary != null) {
                Button(onClick = onOpenModelLibrary) {
                    Text(stringResource(R.string.sep_no_models_go))
                }
            }
        }
    }

    // ★⑬：主体内容（不含档位）—— 横屏放左栏 / 竖屏整列。
    val body: @Composable () -> Unit = {
        // ★⑨③：去掉顶部页面大标题"分离"（页上方已有 App 标题栏 + 底栏 tab；留档位区小节标题）。

        // ---- 当前曲目 ----
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(R.string.sep_current),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (hasSong) {
                Text(fileName, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                // ★2026-11-07：没有歌单序号时不再渲染一行孤零零的「—」。
                val subtitle = buildString {
                    if (playlistName.isNotBlank()) { append(playlistName); append(" · ") }
                    if (trackIndex >= 0 && trackCount > 0) append("${trackIndex + 1}/$trackCount")
                }
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Text(
                    stringResource(R.string.sep_no_song),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        // ---- 分离开关（与播放页同一状态）----
        //
        // ★2026-11-01：以前这里是直接 `onToggleSeparation(it)` —— 回调是
        //   `{ on -> playerVm.toggleSeparation(on) }`，**丢弃了返回值**。
        //   于是“无分离结果”时点下去**没有任何反馈**，看着就是开关坏了。
        //   现在与播放器页一致：失败给提示条。
        val noSepHint = stringResource(R.string.sep_none_hint)
        val toggleRow: () -> Unit = {
            val on = !separationOn
            val ok = onToggleSeparation(on)
            if (on && !ok) onHint(noSepHint, null, null)
        }
        Row(
            // ★v0.4.14：整行可点，Switch 只做展示（与播放器页一致）。
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = toggleRow),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.sep_switch_title), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(if (separationOn) R.string.sep_state_multi else R.string.sep_state_orig),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = separationOn,
                onCheckedChange = null,
                enabled = hasSong,
            )
        }

        // ★v0.4.20：显式的「进入多轨播放」。
        //   完成态（缓存命中或刚跑完）有时不会走自动切轨，开关也可能因状态分叉点不动；
        //   这里给一条确定的路：直接复用 onPlayStems（内部会先 Domain attach，
        //   失败则 loadMultiTrack + 同步会话状态）。隐藏条件：已有结果、当前不在多轨。
        val cached = exportableFiles
        if (!separationOn && cached != null && cached.size >= 2) {
            androidx.compose.material3.Button(
                onClick = {
                    onPlayStems(
                        SpikeViewModel.State.Done(
                            vocalsFile = cached[0],
                            accompanimentFile = cached[1],
                            modelLoadMs = 0L,
                            inferTimeMs = 0L,
                            peakPssMb = 0f,
                            audioDurationMs = 0L,
                            fromCache = true,
                        ),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("进入多轨播放") }
        }

        // ---- 档位区（先抽为 tierSection，便于横屏放右栏）----
        // ★⑬：竖屏在此（档位跟分离开关之后）；横屏会挪到右栏。
        if (!isLandscape) tierSection()

        // ---- ★成本门控（2026-10-20）：前段未分离，给用户一个手动补齐入口 ----
        //
        // 场景：一小时演唱会从 55 分开始分离 —— 自动补要 55 分钟，不值得
        // （用户大概率听完就切歌）。这里明确告知并提供按钮。
        if (pendingBackfillMs > 0L) {
            HorizontalDivider()
            Text(
                stringResource(R.string.sep_pending_backfill, formatDuration(pendingBackfillMs)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 宿主可覆盖；默认用内置的 backfillNow()（复用 startEdge 的续算逻辑）。
            Button(
                onClick = { onBackfillNow?.invoke() ?: backfillNow() },
                enabled = hasSong && !busy,
            ) {
                Text(stringResource(R.string.sep_backfill_now))
            }
        }

        // ---- 进度 / 结果（Domain snapshot 单一真源）----
        when (domainPhase) {
            SeparationUi.Phase.PREPARING, SeparationUi.Phase.DECODING -> {
                if (backfillPercent != null) {
                    // 补前段不是从 0 重新开始：阶段 1 已覆盖的部分要继续保留。
                    val base = edgePercent ?: domainUi?.percent ?: 0
                    LinearProgressIndicator(
                        progress = { combinedBackfillProgress(base, backfillPercent) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(
                            R.string.sep_backfilling,
                            combinedBackfillPercent(base, backfillPercent),
                            backfillPercent,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    Text(
                        if (domainPhase == SeparationUi.Phase.DECODING) {
                            stringResource(R.string.sep_prep_decoding_elapsed, decodingSeconds)
                        } else {
                            stringResource(R.string.sep_preparing)
                        },
                    )
                }
            }
            SeparationUi.Phase.RUNNING -> {
                val percent = domainUi?.percent ?: 0
                if (backfillPercent != null) {
                    // ★快速模式阶段 2：保留阶段 1 已覆盖部分，只把剩余缺口
                    //   按 backfillPercent 补进去，避免 85% → 0% 的假跳变。
                    LinearProgressIndicator(
                        progress = { combinedBackfillProgress(percent, backfillPercent) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(
                            R.string.sep_backfilling,
                            combinedBackfillPercent(percent, backfillPercent),
                            backfillPercent,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { percent / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (edgePercent != null) {
                        Text(
                            stringResource(
                                if (separationOn) R.string.sep_running_playable
                                else R.string.sep_running_waiting,
                                percent,
                            ),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (edgeStarved) {
                            Text(
                                stringResource(R.string.sep_edge_starved_paused, percent),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    } else {
                        Text(stringResource(R.string.sep_running_pct, percent))
                    }
                }
            }
            SeparationUi.Phase.DONE -> {
                when (domainKind) {
                    pub.miku.neuralstem.spike.state.SeparationKind.FULL_2 -> Text(
                        stringResource(if (fromCache) R.string.sep_done_cache else R.string.sep_done),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    pub.miku.neuralstem.spike.state.SeparationKind.FULL_4 -> Text(
                        stringResource(if (fromCache) R.string.sep_done4_cache else R.string.sep_done4),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    else -> Unit // EDGE 由 lastEdgeDone 短提示负责
                }
            }
            SeparationUi.Phase.FAILED -> Text(
                stringResource(R.string.sep_failed, domainUi?.failedMessage ?: stringResource(R.string.sep_failed_unknown)),
                color = MaterialTheme.colorScheme.error,
            )
            SeparationUi.Phase.CANCELLING -> Text(
                stringResource(R.string.sep_preparing),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            null -> Unit
        }
        if (domainUi == null && cancelledNotice) {
            Text(
                stringResource(R.string.sep_cancelled),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // ★2026-11-07：边播完成的短时提示（5s）——否则完成后页面立刻回到初始态，
        //   看起来像“什么都没发生”。
        lastEdgeDone?.let { d ->
            Text(
                stringResource(
                    if (d.complete) R.string.sep_edge_done else R.string.sep_edge_done_partial,
                ),
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (busy) {
            Button(onClick = { vm.cancelSeparation() }) { Text(stringResource(R.string.sep_cancel)) }
        }

        HorizontalDivider()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // ★⑬：导出——常在位；有 4 轨**或 2 轨**结果时可用（否则禁用置灰）。
            Button(
                onClick = {
                    exportableFiles?.let { files -> requestExport(files) }
                },
                enabled = exportableFiles != null,
            ) { Text(stringResource(R.string.sep_export)) }
            Button(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        val n = vm.clearCache()
                        withContext(Dispatchers.Main) {
                            cacheMsg = if (n < 0) app.getString(R.string.sep_cache_busy)
                            else app.getString(R.string.sep_cache_cleared, n)
                            if (n >= 0) onCacheCleared?.invoke(n)
                        }
                    }
                },
                // 多轨播放时正在读 stem WAV；先关开关再清，避免删掉在用文件。
                enabled = !separationOn && !busy,
            ) { Text(stringResource(R.string.sep_clear_cache)) }
        }
        // 清理结果放到按钮下一行：窄屏/横屏双栏时原来会被 Row 压成竖排。
        cacheMsg?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (separationOn && cacheMsg == null) {
            Text(
                stringResource(R.string.sep_cache_disable_in_multitrack),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        exportMsg?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // ★⑬：横屏 = 左右两栏（左=body；右=档位）；竖屏 = 单列（body 内含档位）。
    if (isLandscape) {
        Row(
            modifier = modifier.fillMaxSize().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { body() }
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { tierSection() }
        }
    } else {
        Column(
            modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { body() }
    }
}

/**
 * 把毫秒格式化成「55 分钟」/「1 小时 5 分钟」/「3 分 20 秒」。
 *
 * 用于成本门控的提示文案 —— 「前 3300 秒」没人看得懂。
 */
@Composable
private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return when {
        h > 0 && m > 0 -> stringResource(R.string.duration_hours_minutes, h, m)
        h > 0 -> stringResource(R.string.duration_hours, h)
        m > 0 && s > 0 -> stringResource(R.string.duration_minutes_seconds, m, s)
        m > 0 -> stringResource(R.string.duration_minutes, m)
        else -> stringResource(R.string.duration_seconds, s)
    }
}

/**
 * ★2 轨速度簇按钮。
 *
 * 显示**只显示档位名**（不显示 RTF 数字 —— 「慢」档实测 0.41–0.61×，单个数字不准）。
 * 若候选里恰好只有一个已装模型，就额外标 ⚡（实时簇 _ULTRA_ 才有意义）。
 */
@Composable
private fun TwoTierButton(tc: TierChoices2, enabled: Boolean, onClick: () -> Unit) {
    val isFast = tc.speedTier == SpeedTier.ULTRA
    Button(onClick = onClick, enabled = enabled) {
        val name = stringResource(tc.speedTier.labelRes)
        Text(if (isFast) "⚡ $name" else name, maxLines = 1)
    }
}

/**
 * 补前段期间的整体覆盖率。
 *
 * base = 阶段 1 已经覆盖的百分比；backfill = 剩余缺口里已补的比例。
 * 直接画 backfill 会让进度条从 85% 跳回 0%，看起来像分离重置。
 */
private fun combinedBackfillPercent(base: Int, backfill: Int): Int {
    val b = base.coerceIn(0, 100)
    val f = backfill.coerceIn(0, 100)
    return (b + (100 - b) * f / 100).coerceIn(0, 100)
}

private fun combinedBackfillProgress(base: Int, backfill: Int): Float =
    combinedBackfillPercent(base, backfill) / 100f

