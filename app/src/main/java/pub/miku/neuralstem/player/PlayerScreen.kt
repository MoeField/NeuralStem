package pub.miku.neuralstem.player

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.StateFlow
import pub.miku.neuralstem.R
import pub.miku.neuralstem.settings.SettingsRepository

/**
 * 播放页（**Step 6：R 系列转盘布局**；**F5.2：横屏双栏**）。
 *
 * - **竖屏**：`歌名 / 按钮 / [左栏旋钮滑条 + 黑胶转盘] / 进度条 / 控制 / 分离开关 / 分轨混音`
 * - **横屏**：转盘（左） ‖ 控制（右） 并排 —— 避免竖向内容被压扁。
 * ★ 进度流**不在本层 collect**（否则每 100ms 重组整页）→ 传给子组件内部 collect。
 */
@Composable
fun PlayerScreen(
    modifier: Modifier = Modifier,
    vm: PlayerViewModel = viewModel(),
    onOpenSpike: () -> Unit = {},
    // ★R2：仅当选中“选择型（FILE）歌单”时可导入；文件夹歌单不提供导入。
    importEnabled: Boolean = true,
    // ★R2：导入成功后通知宿主（→ 追加进当前选中歌单）。
    onImported: (Uri, String) -> Unit = { _, _ -> },
    /** ★P1：分离开关由宿主/Domain 处理；null = 旧 PlayerVM 直连（兼容）。 */
    onToggleSeparationHost: ((Boolean) -> Boolean)? = null,
    /**
     * ★2026-11-01：**自动消失的提示条**（由宿主用 Snackbar 实现）。
     *
     * ## 为何不再用 AlertDialog
     * 旧实现点开关但无分离结果时弹一个营销式对话框（要手动关）。
     * 但这是个“告知”而不是“决策”—— 用户不需要做选择，弹窗只会多一步点击。
     * 改用提示条（4 秒自动消失），并保留一个「去分离页」快捷动作。
     *
     * @param message 提示文案
     * @param actionLabel 动作按钮文案（null = 不显示按钮）
     * @param onAction 动作回调
     */
    onHint: (message: String, actionLabel: String?, onAction: (() -> Unit)?) -> Unit =
        { _, _, _ -> },
) {
    val state by vm.state.collectAsState()
    // ★F5.4：触感反馈（分离完成在分离页；这里用于 1.0× 吸附）。
    val haptic = LocalHapticFeedback.current
    // ★⑭a/⑮-1：分离开关切换——开且无结果 → **提示条**（自动消失）；否则直接切。
    //
    // ★2026-11-01：从 AlertDialog 改为提示条。理由见 [onHint] 注释。
    val noSepHint = stringResource(R.string.sep_none_hint)
    val noSepAction = stringResource(R.string.sep_none_go)
    val onSeparationToggle: (Boolean) -> Unit = { on ->
        val ok = onToggleSeparationHost?.invoke(on) ?: vm.toggleSeparation(on)
        if (on && !ok) onHint(noSepHint, noSepAction) { onOpenSpike() }
    }
    // ★ 进度流传引用即可（子组件内部 collect）。
    val progressFlow = vm.progressFlow
    // ★F5.2：横屏判定。
    val isLandscape =
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val context = LocalContext.current
    val pickAudio = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    it, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val name = queryDisplayName(context, it)
            vm.loadAndPlay(it, name)
            // ★R2：导入同时追加进当前选中歌单（由宿主落到 PlaylistViewModel）。
            onImported(it, name)
        }
    }

    val settings = remember { SettingsRepository(context.applicationContext as Application) }
    var secPerTurn by remember { mutableIntStateOf(settings.deckSecondsPerTurn) }
    LaunchedEffect(settings.deckSecondsPerTurn) { secPerTurn = settings.deckSecondsPerTurn }
    val speedRange = settings.speedSliderMin..settings.speedSliderMax

    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // ★⑫：横屏**有曲**时曲名移入右栏顶（此处不显，避免在栏上方独占整宽）；
        //   竖屏 / 空态（无曲）仍在此显。
        if (!isLandscape || !state.hasMedia) {
            Text(
                state.fileName.ifEmpty { stringResource(R.string.player_no_media) },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                // ★2026-10-26：必须显式给 overflow。
                //   只写 maxLines 时，超出部分会被**硬切**（没有省略号），
                //   而网易云的文件名实测**最长 165 字**，切完根本看不出是哪首。
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }

        // ★v0.4.1：AVS3/NCM 首次播放要解码整曲（~30s），期间必须给可见反馈，
        //   否则用户点歌后「看起来没反应」。横竖屏都显示在顶部。
        val decoding = state.avs3Decode
        if (decoding is Avs3Decode.Running) {
            Text(
                stringResource(R.string.player_decoding, decoding.percent),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        }

        // ★⑪：删除了顶部行的「播放/暂停」（与下方控制行重复）与「Spike 分离」（与底栏 tab 重复）。
        //   保留的「导入音频」不再独占行：竖屏→入右侧转盘块顶；横屏→入右栏（控制区）顶。
        val onImport: () -> Unit = {
            pickAudio.launch(arrayOf("audio/*", "application/ogg", "application/x-flac"))
        }

        // ★空态导入入口（2026-10-17）：此前控件均在 `if (state.hasMedia)` 内，
        //   新装首次启动落在播放器页 → 只有“尚未导入音频”而**无任何导入入口**（需自行发现歌单页）。
        //   此处为“空态”补一个「导入音频」按钮（与有曲时同款，直接弹文件选择器）。
        if (!state.hasMedia && importEnabled) {
            Button(onClick = onImport) {
                Text(stringResource(R.string.player_import), maxLines = 1)
            }
        }

        if (state.hasMedia) {
            if (isLandscape) {
                // ★⑧F5.2/⑩：横屏 —— **三栏**：左(音高+速度竖条) ‖ 中(大圆盘) ‖ 右(控制/分离开关)。
                //   左栏固定窄宽（不随比例缩放，否则竖条放不下）；中/右各 weight 1f。
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PitchSpeedColumn(
                        modifier = Modifier.width(72.dp).fillMaxHeight(),
                        state = state, vm = vm, speedRange = speedRange, haptic = haptic,
                    )
                    DeckView(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        waveformProvider = { state.waveform },
                        stemWaveformProvider = { state.stemWaveforms },
                        cover = state.cover,
                        songName = state.fileName,
                        progressFlow = progressFlow,
                        anchorFlow = vm.anchorFlow,
                        speed = state.speed,
                        isPlaying = state.isPlaying,
                        secPerTurn = secPerTurn,
                        onTogglePlayPause = vm::togglePlayPause,
                        onPrev = { vm.playPrev() },
                        onNext = { vm.playNext() },
                        onSeekFraction = { f ->
                            val d = progressFlow.value.durationMs
                            val dur = if (d > 0) d else state.durationMs
                            if (dur > 0) vm.seekTo((f * dur).toLong())
                        },
                        // ★G-3 视觉引导：外环上标“分离已推进到哪”
                        separatedFraction = state.separationEdge.edgeSeparatedFraction,
                        isEdgeSeparating = state.separationEdge.edgePercent != null,
                    )
                    ControlsArea(
                        modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                        state = state, vm = vm, progressFlow = progressFlow,
                        onOpenSpike = onOpenSpike,
                        onImport = if (importEnabled) onImport else null,
                        // ★⑫：横屏曲名入右栏顶。
                        songName = state.fileName,
                        // ★⑬：横屏不显“去分离页处理”。
                        showGoSeparate = false,
                        // ★⑭a：分离开关切换（无结果→弹档位）。
                        onSeparationToggle = onSeparationToggle,
                    )
                }
            } else {
                // 竖屏 —— 转盘在上、控制在下
                DeckArea(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    state = state, vm = vm, secPerTurn = secPerTurn,
                    speedRange = speedRange, haptic = haptic, progressFlow = progressFlow,
                    // ★⑪：竖屏导入音频入右侧转盘块顶（不否独占一行）。
                    onImport = if (importEnabled) onImport else null,
                )
                ControlsArea(
                    modifier = Modifier.fillMaxWidth(),
                    state = state, vm = vm, progressFlow = progressFlow,
                    onOpenSpike = onOpenSpike,
                    onSeparationToggle = onSeparationToggle,
                )
            }
        }
        // ★方案1：「分轨混音」已移到**混音页**（转盘/速度条因此恢复大尺寸）。
    }

    // ★2026-11-01：这里原本是一个 AlertDialog（“尚无分离结果 / 去分离页 / 取消”）。
    //   已改为由宿主用 Snackbar 呈现（见参数 [onHint]）：
    //   这是个“告知”而不是“决策”，不该强制用户点一下才能继续。
    //   「去分离页」仍保留 —— 作为提示条上的一个动作（Snackbar 的 actionLabel）。
}

/**
 * ★⑩：横屏左栏 —— **音高条 + 速度条左右并排**（固定窄宽）+ “重置”。
 *
 * 为何横屏把音高从旋钮换成**竖条**：竖向空间充裕、横向紧张，竖条更能利用高度且占地小。
 * 复用现有 [VerticalSlider]（支持 label / snapTargets / logScale）。
 */
@Composable
private fun PitchSpeedColumn(
    modifier: Modifier,
    state: PlayerViewModel.PlayerState,
    vm: PlayerViewModel,
    speedRange: ClosedFloatingPointRange<Float>,
    haptic: HapticFeedback,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 两根竖条并排：音高（半音）| 速度（对数，1.0× 居中）
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VerticalSlider(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                value = state.pitchSemitones,
                onValueChange = vm::setPitchSemitones,
                valueRange = -12f..12f,
                label = { "%+.0f".format(it) },
                snapTargets = listOf(0f),
                snapTolerance = 0.5f,
            )
            VerticalSlider(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                value = state.speed,
                onValueChange = { v ->
                    if (v == 1f && state.speed != 1f) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    vm.setSpeed(v)
                },
                valueRange = speedRange,
                label = { "%.2fx".format(it) },
                snapTargets = listOf(1f),
                snapTolerance = 0.06f,
                logScale = true,
            )
        }
        Text(
            stringResource(R.string.player_reset),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { vm.resetSpeedPitch() }
                .padding(vertical = 2.dp),
            textAlign = TextAlign.Center,
        )
    }
}

/** 转盘区：左栏（音调旋钮 + 竖向速度条 + 重置）+ 黑胶转盘。
 *  ★⑪：竖屏时右块顶部可放「导入音频」（不否独占一行）。 */
@Composable
private fun DeckArea(
    modifier: Modifier,
    state: PlayerViewModel.PlayerState,
    vm: PlayerViewModel,
    secPerTurn: Int,
    speedRange: ClosedFloatingPointRange<Float>,
    haptic: HapticFeedback,
    progressFlow: StateFlow<PlayerViewModel.Progress>,
    // ★⑪：竖屏导入音频（否 null 则不显）
    onImport: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.width(84.dp).fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            PitchKnob(
                semitones = state.pitchSemitones,
                onPitchChange = vm::setPitchSemitones,
                knobSize = 48.dp,
            )
            VerticalSlider(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                value = state.speed,
                onValueChange = { v ->
                    // ★F5.4：吸附到 1.0× 时给一次触感。
                    if (v == 1f && state.speed != 1f) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    vm.setSpeed(v)
                },
                valueRange = speedRange,
                label = { "%.2fx".format(it) },
                snapTargets = listOf(1f),
                snapTolerance = 0.06f,
                logScale = true,
            )
            Text(
                stringResource(R.string.player_reset),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { vm.resetSpeedPitch() }
                    .padding(vertical = 6.dp),
                textAlign = TextAlign.Center,
            )
        }

        // ★⑪：右块 = [导入音频]（竖屏）+ 转盘（导入键不独占整行）。
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            onImport?.let {
                Button(onClick = it) {
                    Text(stringResource(R.string.player_import), maxLines = 1)
                }
            }
            DeckView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                waveformProvider = { state.waveform },
                stemWaveformProvider = { state.stemWaveforms },
                cover = state.cover,
                songName = state.fileName,
                progressFlow = progressFlow,
                anchorFlow = vm.anchorFlow,
                speed = state.speed,
                isPlaying = state.isPlaying,
                secPerTurn = secPerTurn,
                onTogglePlayPause = vm::togglePlayPause,
                // ★R-a：横向滑动唱片 → 上/下一首（队列）
                onPrev = { vm.playPrev() },
                onNext = { vm.playNext() },
                onSeekFraction = { f ->
                    val d = progressFlow.value.durationMs
                    val dur = if (d > 0) d else state.durationMs
                    if (dur > 0) vm.seekTo((f * dur).toLong())
                },
                // ★G-3 视觉引导（竖屏路径）
                separatedFraction = state.separationEdge.edgeSeparatedFraction,
                isEdgeSeparating = state.separationEdge.edgePercent != null,
            )
        }
    }
}

/** 控制区：进度条 + 控制行（±10s/播放/循环）+ 循环模式名 + 分离开关 + 指引。 */
@Composable
private fun ControlsArea(
    modifier: Modifier,
    state: PlayerViewModel.PlayerState,
    vm: PlayerViewModel,
    progressFlow: StateFlow<PlayerViewModel.Progress>,
    onOpenSpike: () -> Unit,
    // ★⑪：横屏时把「导入音频」放本区（否 null 则不显）。
    onImport: (() -> Unit)? = null,
    // ★⑫：横屏时曲名放本区顶部（非空才显）。
    songName: String? = null,
    // ★⑬：是否显“去「分离」页处理 →”链接（横屏不显；竖屏显）。
    showGoSeparate: Boolean = true,
    // ★⑭a：分离开关切换（由 PlayerScreen 处理“无结果→弹档位”）。
    onSeparationToggle: (Boolean) -> Unit = {},
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // ★⑫：横屏——曲名置右栏顶。
        songName?.let {
            Text(
                it,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                // 同上方：必须显式 overflow，否则长文件名被硬切无省略号
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }

        // ★2026-11-01 排版重做（横屏右栏 / 竖屏下部共用）：
        //   顺序改为 **歌名 → 导入音频 → 进度条 → 控制（3 个）→ 循环 → 分离开关**。
        //
        // ## 为何“导入音频”提到进度条上方
        //   与**竖屏一致**（竖屏本来就在歌名下方、转盘上方）。之前横屏把它
        //   塞在底部与分离开关同一行，两边体验不一样。
        //
        // ## 为何控制行只剩 3 个按钮
        //   实测横屏右栏容器只有 536px，而 ⏪/播放/⏩/循环 四个按钮总宽 590px
        //   → **循环按钮右边被裁掉 30px**（实测 bounds 右边界 1422 > 容器 1392），
        //   这就是“循环按钮字被挤没”的真因。3 个按钮 422px，余量 114px。
        //
        // ## 为何循环按钮自带文字
        //   旧版按钮在控制行、文字“顺序”孤零零挂在下一行居中，
        //   看起来像“按钮字掉了”。合并成一个控件后语义完整：`[↻ 顺序]`。
        onImport?.let {
            Button(onClick = it) {
                Text(
                    stringResource(R.string.player_import),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        ProgressBar(
            progressFlow = progressFlow,
            anchorFlow = vm.anchorFlow,
            onSeek = vm::seekTo,
            modifier = Modifier.fillMaxWidth(),
        )
        // ★R-a：控制行**不设**上/下一首按钮 —— 切歌交给「横向滑动唱片」（DeckView）。
        // 快退/快进用 ⏪/⏩ 符号（语义 = ±10s 跳转），比文字更紧凑。
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(onClick = { vm.seekTo((vm.progress.positionMs - 10_000).coerceAtLeast(0)) }) {
                Text("⏪", style = MaterialTheme.typography.titleMedium)
            }
            Button(onClick = vm::togglePlayPause) { Text(stringResource(if (state.playWhenReady) R.string.player_pause else R.string.player_play)) }
            Button(onClick = { vm.seekTo(vm.progress.positionMs + 10_000) }) {
                Text("⏩", style = MaterialTheme.typography.titleMedium)
            }
        }

        // 循环模式：图标 + 文字在**同一个按钮内**（点即切换模式）。
        Button(
            onClick = vm::cycleRepeatMode,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // maxLines=1 + softWrap=false：防止 "↻₁" 两个码点被逼成两行
                Text(
                    state.repeatMode.glyph,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    stringResource(state.repeatMode.labelRes),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                )
            }
        }

        // ---- ★2026-11-01：分离开关**独占一行** ----
        //   标签从「分离开关：多轨」缩为「分离 · 多轨」：
        //   • 保留“分离”两字（而非只留“多轨”）—— 单独一个“多轨”看不出
        //     它控制什么；“分离”相当于标题，成本约 50px 但消除歧义。
        //   • 状态用 `·` 分隔，比全角冒号更紧凑。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(
                        if (state.isMultiTrack) R.string.player_sep_on
                        else R.string.player_sep_off,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    // 同文件其它单行文本：显式 overflow，否则被硬切无省略号（英文/大字号会撞）。
                    overflow = TextOverflow.Ellipsis,
                )
                // ★G-3ux：边分离边播进行中 → 明确告知“已可听，但后台还在分离”。
                //   没有这一行，用户会看到“多轨”却没意识到分离尚未完成。
                //
                // ★闸门（2026-10-20）：分离跟不上播放时优先显示 **Starved** 文案
                //   （“已暂停等待”），否则用户只看到“暂停”而不知道是⾃在等分离。
                //   慢模型（0.34×）会反复进这个态，必须解释清楚。
                val pct = state.separationEdge.edgePercent
                when {
                    // ★灰区优先：位置在分离起点之前 —— 那段永远不会填，需特别说明。
                    state.separationEdge.edgeBeforeStart -> Text(
                        stringResource(R.string.sep_edge_before_start, PlayerViewModel.formatTime(state.separationEdge.edgeStartMs)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    state.separationEdge.edgeStarved && pct != null -> Text(
                        stringResource(R.string.sep_edge_starved_paused, pct),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    state.separationEdge.edgeStarved -> Text(
                        stringResource(R.string.sep_edge_starved),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    pct != null -> Text(
                        // ★2026-11-07：切过去之前不要说“已可播放”（gate 可能还在 Buffering）。
                        stringResource(
                            if (state.isMultiTrack) R.string.sep_running_playable
                            else R.string.sep_running_waiting,
                            pct,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Switch(
                checked = state.isMultiTrack,
                onCheckedChange = { onSeparationToggle(it) },
                // ★v0.4.12：**不再**按「edge 进度非空且未切多轨」禁用开关。
                //   该判据在进程重启 / 边分离中断后会残留（进度值还在，任务已停），
                //   开关被永久禁用且点了毫无反馈 —— 真机实报「怎么点也开不开」。
                //   现在失败路径统一走 onHint（提示 + 去分离页），至少是可操作的。
                enabled = true,
            )
        }
        // ★⑬：横屏不显“去「分离」页处理 →”（底栏已有“分离”tab）；竖屏保留。
        if (showGoSeparate) {
            Text(
                stringResource(R.string.player_go_separate),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenSpike() }
                    .padding(vertical = 4.dp),
            )
        }
    }
}

/** SAF Uri → 显示名(content resolver 查 OpenableColumns.DISPLAY_NAME) */
private fun queryDisplayName(context: Context, uri: Uri): String =
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "unknown"
