@file:OptIn(UnstableApi::class)

package pub.miku.neuralstem.player

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import pub.miku.neuralstem.player.pcm.PcmSourceFactory
import pub.miku.neuralstem.player.pcm.PcmStoreProvider
import pub.miku.neuralstem.player.pcm.SourceDescriptor
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import pub.miku.neuralstem.devtools.EdgeProbe
import pub.miku.neuralstem.playlist.PlaylistStore
import pub.miku.neuralstem.settings.SettingsRepository
import pub.miku.neuralstem.spike.EdgeSeparationSession
import pub.miku.neuralstem.spike.state.SeparationDomain
import pub.miku.neuralstem.spike.state.SeparationEdgeUi

/**
 * Task 1 基础播放器(guide F0.1–F0.4, N3)。
 *
 * 设计说明:
 * - V2(N4)起:单轨 player 由 [PlaybackService] 持有,本类经 [MediaController] 下发命令;
 *   多轨仍为 [MultiTrackController](方案 A:每 stem 一个实例)。
 * - 进度轮询:100ms 间隔 [androidx.media3.common.Player.Listener] 之外的 polling,
 *   因为 ExoPlayer 没有进度推送 API;100ms 是 SeekBar 流畅度与 CPU 的平衡点。
 * - 音频焦点(N3):`handleAudioFocus=true` 让 ExoPlayer 代管 —— 抢占时自动暂停,
 *   焦点归还时按 `playWhenReady` 恢复。Task 1 用最简方案,后续需要自定义行为再换手动管理。
 */
/** isPlaying 输入源：多轨只认 mixer，单轨只认门面，显式载入/清空可强制。 */
internal enum class PlayingSource { FACADE, MIX, EXPLICIT }

/** 返回 null = 该来源在当前模式下不允许写 isPlaying。纯函数，便于 JVM 单测。 */
internal fun resolvePlayingUpdate(
    isMultiTrackLoaded: Boolean,
    source: PlayingSource,
    incoming: Boolean,
): Boolean? = when {
    source == PlayingSource.EXPLICIT -> incoming
    isMultiTrackLoaded && source == PlayingSource.MIX -> incoming
    !isMultiTrackLoaded && source == PlayingSource.FACADE -> incoming
    else -> null
}

/** 解析 Service 的多轨快照；URI 必须保留（B1 的 VM 重建恢复依赖它）。 */
internal fun parseTracksJson(json: String?): List<PlayerViewModel.TrackUiState> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            PlayerViewModel.TrackUiState(
                id = o.getString("id"),
                label = o.getString("label"),
                volume = o.optDouble("volume", 1.0).toFloat(),
                muted = o.optBoolean("muted", false),
                solo = o.optBoolean("solo", false),
                uri = o.optString("uri").takeIf { it.isNotBlank() },
            )
        }
    }.getOrDefault(emptyList())
}

/** 快照处理动作（按显式阶段判定）。 */
internal enum class TracksSnapshotAction { SET_MULTI, CLEAR, KEEP }

/** 解析 extras 里的 phase 字符串；缺键 / 非法 → null（= 不动，兼容旧快照）。 */
internal fun parseMultiTrackPhase(raw: String?): MultiTrackPhase? =
    MultiTrackPhase.entries.firstOrNull { it.name == raw }

/**
 * ★v0.4.24 Phase 2：显式 MULTI-TRACK 阶段 → 动作（纯函数）。
 *
 * - [MultiTrackPhase.ACTIVE] 且 tracks 非空 → SET_MULTI；
 * - [MultiTrackPhase.INACTIVE] → CLEAR（session.mode 回 Single）；
 * - [MultiTrackPhase.LOADING] / 缺键 / ACTIVE 但空轨 → KEEP（不动）。
 *
 * LOADING 必须 KEEP：`loadMultiTrack` 刚乐观置了 MultiTrack，如果这时看到
 * 「还没数据」就清回 Single → 开关闪回“原曲”。缺键（旧快照/过渡态）同理。
 * ACTIVE 空轨也当协议异常，绝不能被当成“退出”。
 */
internal fun resolveTracksSnapshotAction(
    phase: MultiTrackPhase?,
    tracks: List<PlayerViewModel.TrackUiState>,
): TracksSnapshotAction = when {
    phase == MultiTrackPhase.ACTIVE && tracks.isNotEmpty() -> TracksSnapshotAction.SET_MULTI
    phase == MultiTrackPhase.INACTIVE -> TracksSnapshotAction.CLEAR
    else -> TracksSnapshotAction.KEEP
}

/** 快照动作 → 要写进 [SessionStateMachine] 的会话模式；null = 不改。 */
internal fun tracksSnapshotSessionMode(
    action: TracksSnapshotAction,
    tracks: List<PlayerViewModel.TrackUiState>,
): SessionMode? = when (action) {
    TracksSnapshotAction.SET_MULTI ->
        SessionMode.MultiTrack("primary", tracks.map { it.id })
    TracksSnapshotAction.CLEAR -> SessionMode.Single
    TracksSnapshotAction.KEEP -> null
}

class PlayerViewModel(app: Application) : AndroidViewModel(app) {

    private val separationDomain = SeparationDomain.get(app)

    /** UI 观察的单一状态。用 data class 避免 N 个碎片 StateFlow 的组合样板。 */
    data class PlayerState(
        val fileName: String = "",
        val isPlaying: Boolean = false,
        /**
         * ★播放/暂停按钮的**显示意图**（`playWhenReady`）：用户“想播/想停”。
         * 为何不用 isPlaying：seek 时 ExoPlayer 会短暂 `isPlaying=false`（缓冲中），
         * 若按钮文字用 isPlaying → 松手时文字会“暂停↔播放”闪一下。playWhenReady 不受影响。
         */
        val playWhenReady: Boolean = false,
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        val isReady: Boolean = false,
        /**
         * ★UI 门控用：是否已**载入**媒体（doLoad 后即 true，**不随缓冲抖动**）。
         * 为何不用 isReady：isReady 是“真正可播”的瞬时状态；seek 时 ExoPlayer 会
         * `READY→BUFFERING→READY`，isReady 随之翻转 → 若用它门控 UI，整块
         * 波形/控件会被**移除重建 → 闪**。（与历史 R1++ 一致）
         */
        val hasMedia: Boolean = false,
        /** 波形包络(Task 2);null = 还没提取完 */
        val waveform: WaveformData? = null,
        /**
         * ★F5.1：多轨模式下**各轨**波形包络（顺序=混音顺序；未就绪的为 null）。
         * 单轨时为空列表。用于转盘外环叠加显示各轨波形（不同颜色）。
         */
        val stemWaveforms: List<WaveformData?> = emptyList(),
        /** Task 3:速度倍率 0.5–2.0 */
        val speed: Float = 1f,
        /** Task 3:音高,半音 -12..12 */
        val pitchSemitones: Float = 0f,
        /** Task 4.4:是否处于多轨模式 */
        val isMultiTrack: Boolean = false,
        /** Task 4.4:各轨 UI 状态(多轨模式下非空) */
        val tracks: List<TrackUiState> = emptyList(),
        /** M2-D:EQ 是否已开启 */
        val eqEnabled: Boolean = false,
        /** M2-D:硬件是否支持 EQ(不支持时 UI 应置灰) */
        val eqAvailable: Boolean = false,
        /** ★Step7:EQ 各段中心频率(Hz) */
        val eqFreqsHz: IntArray = IntArray(0),
        /** ★Step7:EQ 各段当前增益(mB) */
        val eqLevelsMb: ShortArray = ShortArray(0),
        /** ★Step3：播放模式（循环按钮显示）。 */
        val repeatMode: SettingsRepository.RepeatMode = SettingsRepository.RepeatMode.SEQUENTIAL,
        /** ★R3：内嵌封面（黑胶内圈）；null = 无。 */
        val cover: ImageBitmap? = null,
        /** ★Step10：当前播放曲的 uri（分离页用它作输入）。 */
        val currentUri: String? = null,
        /** ★M3c：分离 UI 统一派生视图（由 SeparationDomain 更新）。 */
        val separationEdge: SeparationEdgeUi = SeparationEdgeUi(),

    /**
     * ★AVS3 解码会话（2026-10-26）。
     *
     * 与状态机里的 `session.avs3Decode` **同步**（后者是单一真源，这里只是搬到 UI）。
     * UI 据此显示「解码中 35%」而不白屏。
     */
    val avs3Decode: Avs3Decode = Avs3Decode.Idle,
    )

    /** Task 4.4:单条轨的 UI 状态(F4.2/F4.3) */
    data class TrackUiState(
        val id: String,
        val label: String,
        val volume: Float = 1f,
        val muted: Boolean = false,
        val solo: Boolean = false,
        /** ★B1：stem 文件 uri（VM 重建时还原 lastStems 用）。 */
        val uri: String? = null,
    )

    private val _state = MutableStateFlow(PlayerState())

    private fun updatePlaying(value: Boolean, source: PlayingSource) {
        val resolved = resolvePlayingUpdate(isMultiTrackLoaded, source, value) ?: return
        if (_state.value.isPlaying != resolved) {
            _state.value = _state.value.copy(isPlaying = resolved)
            Log.i(TAG, "isPlaying=$resolved source=$source multi=$isMultiTrackLoaded")
        }
    }

    /** ★B6：播放失败过的曲目（SAF 权限失效等）——保留在歌单里并标记，不自动删除。 */
    private val _brokenTracks = MutableStateFlow<Set<String>>(emptySet())
    val brokenTracks: StateFlow<Set<String>> = _brokenTracks.asStateFlow()

    /** 一次性用户提示（Snackbar）；公开版 AVS3 拒绝等。 */
    private val _userMessage = MutableStateFlow<String?>(null)
    val userMessage: StateFlow<String?> = _userMessage.asStateFlow()
    fun consumeUserMessage() { _userMessage.value = null }

    /** ★B1：上一次应用的 (phase, tracksJson) 签名；progress extras 每 200ms 触发，避免重复解析/刷日志。 */
    private var lastSnapshotSignature: String? = null
    /** ★B6：队列恢复每个 currentUri 只尝试一次，避免 progress extras 反复读歌单文件。 */
    private var queueRestoreForUri: String? = null
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    /**
     * ★AVS3 解码协程。切歌时取消旧的，保证不会同时跑两个解码。
     *
     * 为何需要单独持有：解码是异步的（最长几十秒），
     * 而 `doLoad()` 是同步的。必须在发起新解码前把它取消，
     * 否则多个解码并行会互相抢 CPU，让**当前**这首反而解得更慢。
     */
    private var decodeJob: Job? = null

    /**
     * ★P1.1：每次 loadAndPlay 递增。AVS3/NCM 解码完成时必须同时满足
     * 「session 目标仍是本曲」且「generation 未变」，否则丢弃结果。
     * 只校验 URI 不够：普通曲目路径不会改写 session.avs3Decode。
     */
    private var loadGeneration = 0L

    // ============================ ★3b：派生字段化（状态机收敛收尾）============================
    /**
     * ★3b：把**状态机派生量**注入 [PlayerState]（唯一注入点；“能派生就不存储”）。
     *
     * `session` 是唯一真源；本方法保证 `isMultiTrack/eqAvailable/eqEnabled` 这三个字段
     * **永远与状态机一致**（取代此前散落 ~8 处的手动 copy——任一漏写即 UI 与实际分叉）。
     *
     * 范围（A 方案，保守）：仅此三者（状态机已是精确真源）；
     * `isMultiTrack` 由播放侧会话派生；分离结果文件由 `lastStems` 管理。
     */
    private fun withDerived(s: PlayerState): PlayerState = s.copy(
        isMultiTrack = session.isMultiTrack,
        eqAvailable = session.eqAvailable,
        eqEnabled = session.eqEnabled,
    )

    /** [withDerived] 的就地版：把派生镜像同步进 [_state]（在状态机转移点后调用）。 */
    private fun pushDerived() {
        _state.value = withDerived(_state.value)
    }

    /**
     * ★R4：**高频进度独立流**（避免每 100ms 整体换 PlayerState → 整页重组/闪）。
     * 只有进度条/转盘订阅它。
     */
    data class Progress(val positionMs: Long = 0L, val durationMs: Long = 0L)
    private val _progress = MutableStateFlow(Progress())
    val progressFlow: StateFlow<Progress> = _progress.asStateFlow()
    val progress: Progress get() = _progress.value

    /** ★R4：UI 时钟锚点（用本地单调时钟外推平滑时间轴，不随 10Hz 轮询跳动）。 */
    data class UiClock(
        val positionMs: Long,
        val realtimeMs: Long,
        val speed: Float,
        val isPlaying: Boolean,
        val durationMs: Long,
    ) {
        fun extrapolate(nowRealtimeMs: Long): Long {
            if (!isPlaying) return positionMs
            val dt = nowRealtimeMs - realtimeMs
            return positionMs + (dt * speed).toLong()
        }
    }
    private val _anchor = MutableStateFlow<UiClock?>(null)
    val anchorFlow: StateFlow<UiClock?> = _anchor.asStateFlow()

    /** ★R4：上次显示进度（单调化）；seek 锁定目标。 */
    @Volatile
    private var lastShownMs: Long = -1L
    @Volatile
    private var pendingSeekMs: Long? = null

    // ==================== ★多轨位置镜像（2026-11-01 单 AudioTrack 重构）====================
    //
    // 多轨时真实声音来自 StemMixer（自己的 AudioTrack），而 mediaController 指向的
    // singlePlayer 只是静音门面，它的 currentPosition **不可用**（实测与 mixer 差 1.3s）。
    // Service 每 200ms 把 mixer 位置写进 session extras，这里缓存并在轮询时本地插值。
    @Volatile private var mixPosMs: Long = 0L
    @Volatile private var mixDurationMs: Long = 0L
    /** 收到 mixPosMs 时刻的 elapsedRealtime；0 = 尚未收到。 */
    @Volatile private var mixPosAtClock: Long = 0L

    /** 混音器是否已到曲尾（Service 经 extras 推来）。 */
    @Volatile private var mixEnded = false
    /** 本次曲尾是否已处理（避免每 100ms 重复触发自动下一首）。 */
    @Volatile private var mixEndedHandled = false

    /**
     * ★闸门（2026-10-20）：边播闸门的本地镜像。
     *
     * ## 为何 VM 自己存一份
     * [EdgeSeparationSession] 在 `spike` 包，PlaybackService 在 `player` 包，
     * 两边都能拿到（同进程单例），但**媒体控制只能从 VM 发**
     * （`mediaController` 在 VM 里）。所以闸门的“暂停/恢复”动作放 VM，
     * 由 100ms 进度轮询驱动（见 [edgeGateTick]）。
     */
    private val edgeSession get() = EdgeSeparationSession.get()

    /**
     * ★闸门：用户是否在“被闸门暂停/等待”期间**主动**点了暂停。
     *
     * ## 为何必需
     * 水位线追上后闸门会自动 `play()`。但若用户在这期间手动暂停了，
     * 自动恢复就成了“我按了暂停它自己又响了” —— 典型幽灵 bug，且极难复现。
     * ⇒ 用户主动暂停会置位本标志；任何“用户意图播放”的操作（点播放/seek）清除它。
     */
    @Volatile
    private var userPausedDuringEdge: Boolean = false

    /** 上一次由**闸门**发出的暂停（避免重复下发 pause → 与用户操作打架）。 */
    @Volatile
    private var gatePausedPlayer: Boolean = false

    /**
     * ★seek 到未分离区后的**恢复抑制期**（2026-11-06 真机观测）。
     *
     * 现象：seek 到水位线之外时，Gate 立即暂停；但下一 tick（~100ms）读到的
     * 还是**旧的多轨位置**（mixPos 每 200ms 才从 extras 更新），被误判为 Playable
     * → 短暂恢复 0.1s 再暂停（真机 probe：pause → play → hb → pause）。
     * 听感上是一次很短的“漏音”。
     *
     * 修法：Starved 的 seek 之后 1s 内不允许自动恢复（足够覆盖 extras 的 200ms 延迟，
     * 又不影响正常追赶；正常追赶本来就要 15s LEAD）。
     */
    @Volatile
    private var gateResumeHoldUntilMs: Long = 0L

    // ============================ ★T-5：进度记忆（歌单“回到上次位置继续播”）============================
    /** 当前队列所属歌单 id（null = 非歌单来源，如单曲导入 → 不记进度）。playQueue 设置。 */
    private val _currentListId = MutableStateFlow<String?>(null)

    /** 供 UI 同步“播放队列所属歌单”；null = 非队列/单曲。 */
    val currentListIdFlow: StateFlow<String?> = _currentListId.asStateFlow()

    private var currentListId: String?
        get() = _currentListId.value
        set(value) {
            _currentListId.value = value
        }
    /** 上次落库的时间戳（单调时钟）+ 曲目 uri，用于**节流写盘**。 */
    @Volatile
    private var lastSavedAtMs: Long = 0L
    @Volatile
    private var lastSavedUri: String? = null

    /** ★T-5：待恢复的续播位置（ms）。因 `prepare()` 后立刻 seek 会被丢弃（尚非 READY），
     *  改为在 `STATE_READY` 时消费（见 `onPlaybackStateChanged`）。 */
    @Volatile
    private var pendingResumeMs: Long = 0L

    // ============================ ★⑭b：分离“目标曲”追踪（防切歌后错配）============================
    /** 发起分离时的曲目 uri。完成时与当前曲对比：不等则不切多轨（防“播旧曲 stem、显新曲”）。 */
    @Volatile
    private var separationTargetUri: String? = null

    /** ★⑭b：记录“本次分离针对的曲”（由宿主在发起分离时调用）。 */
    fun markSeparationTarget(uri: String?) { separationTargetUri = uri }

    /** ★⑭b：本次分离是否仍针对“当前曲”（否则不应强行切多轨）。 */
    fun separationMatchesCurrent(): Boolean = separationTargetUri == _state.value.currentUri

    /** 诊断用：当前记录的分离目标 uri（null = 未记录）。 */
    fun separationTargetUriOrNull(): String? = separationTargetUri

    /** 进度记忆落库器（直接写文件——与 [PlaylistStore.recordProgress] 注释一致：播放器直调）。 */
    private val playlistStore by lazy { PlaylistStore(getApplication()) }

    /** 波形提取器(Task 2);scope 用 VM 的,切歌自动取消上次 */
    /** 当前播放曲的 PCM 缓存 pin，切换曲目时释放旧 pin。 */
    private var pinnedPcm: SourceDescriptor? = null

    private val waveformExtractor = WaveformExtractor(viewModelScope).apply {
        contextProvider = { getApplication<Application>() }
    }

    /** ★R3：封面提取器（黑胶内圈）。 */
    private val coverExtractor = CoverExtractor(viewModelScope).apply {
        contextProvider = { getApplication<Application>() }
    }

    /**
     * ★F5.1：各 stem 波形提取（多轨叠加显示用）。
     *
     * 按轨各建一个 [WaveformExtractor]（每个只负责自己的文件），汇入 `stemWaveforms`。
     * stem 是本地 WAV → 走 [AudioSource.WavFile]（直读，不解码容器）并被 [WaveformCache] 缓存。
     */
    private var stemExtractors: List<WaveformExtractor> = emptyList()
    private var stemWaveformJobs: List<Job> = emptyList()
    private val _stemWaveforms = MutableStateFlow<List<WaveformData?>>(emptyList())
    /** 每次重建 stem 波形递增；旧提取器的回调必须丢弃。 */
    private var stemWaveformToken = 0L

    /**
     * Task 3:变速变调(guide F2.x)。
     * ExoPlayer 内部(DefaultAudioSink)自带 SonicAudioProcessor:
     * `setPlaybackParameters(speed, pitch)` 播放中调用即实时生效,不中断(F2.3),
     * 无需手动挂 AudioProcessor 链。速度与音高独立(F2.1/F2.2)。
     *
     * V2(guide N4):player 不再由本 VM 创建,而是连接 [PlaybackService] 的
     * MediaSession 得到的 [MediaController] —— 播放器生命周期属于 Service,
     * 因此切后台/锁屏仍继续播放,并有系统媒体通知。
     */
    @Volatile
    private var mediaController: MediaController? = null

    /**
     * M3-P3:EQ 已搬进 [PlaybackService]（多轨 player 在那里，能拿到会话）。
     * 本 VM 不再持 EqController。
     */

    /**
     * 待执行的载入请求:若 [loadAndPlay] 在 [mediaController] 连接完成前被调用,
     * 先存起来,连接就绪后重放。
     *
     * ⚠️ 为何需要它:MediaController 是**异步**连接的(实测连接耗时 ~120ms),
     * 而 SAF 导入/自动化入口可能在 onCreate 里就立即调 [loadAndPlay]。
     * 早期实现里这个窗口内的请求会被静默丢弃(“controller not connected yet”)
     * —— 现象就是「点导入没反应」。除靠 state 变化驱动的调用点外,
     * 这里用一次性 pending 保证不丢。
     */
    private var pendingLoad: (Player) -> Unit = {}

    /** 连接前收到的多轨命令（坑 40：异步连接），连上后重放。 */
    private val pendingMtCommands = mutableListOf<Pair<String, Bundle>>()

    /** ★防抖：只保留最后一次待下发的变速变调参数（见 [applyPlaybackParameters]）。 */
    @Volatile
    private var pendingParams: PlaybackParameters? = null
    private var paramDebounceJob: Job? = null

    /**
     * ★状态机（骨架接入 · **I1**）：**换队列前先退多轨**的**单一判定点**。
     * - `mode` 由 Service 快照同步（见 [applyTracksSnapshot]）；
     * - 副作用 [SessionStateMachine.Effects.closeFollowers] **只能**调 [bareExitMultiTrack]：
     *   它只关跟随轨、**不重载原曲**。因为 [doLoad] 开头就调 `session.beforeSetQueue()`，
     *   若走“退多轨 + 重载原曲”的 [exitMultiTrack]，`doLoad` 里再 setMediaItem 会**无限递归**。
     * - EQ 仍由 Service 管，故 attach/detach 暂为 no-op（I2 后续接入）。
     */
    private val session = SessionStateMachine(object : SessionStateMachine.Effects {
        override fun closeFollowers() = bareExitMultiTrack()
        override fun attachEq(sessionIds: List<Int>, enabled: Boolean) { /* EQ 由 Service 管 */ }
        override fun detachEq() { /* EQ 由 Service 管 */ }
    })

    /** 设置持久化（Step3：循环按钮的播放模式）。 */
    private val settingsRepo = SettingsRepository(getApplication())

    // ---- ★U3：分离开关（原曲 ↔ 多轨）----
    /** 原曲（供“关开关”时重载）。 */
    private var originalUri: Uri? = null
    private var originalName: String = ""
    /**
     * v0.4.23：不再维护平行的多轨布尔 —— 唯一真源是 [SessionStateMachine.mode]。
     * 旧字段与 session.mode 是两份手工同步的镜像，漏同步就出现「在播多轨、开关原曲」
     * 或「不在多轨却走混音命令」。现在所有读点都从 session 派生。
     */
    private val isMultiTrackLoaded: Boolean get() = session.isMultiTrack

    /**
     * ★R-b：**记住最近一次分离结果**（上次 loadMultiTrack 的 stems）。
     * 让「分离开关」关掉后**再打开能恢复**（而非丢失结果、被迫重新分离）。
     * 仅在“换曲 / 清空”时清除。
     */
    private var lastStems: List<Triple<String, String, File>>? = null

    /** v0.4.24 / D-1：lastStems 的磁盘索引；冷启动 / 进程被杀后仍可找回已有结果。 */
    private val stemIndex = StemResultIndex(getApplication<Application>())

    /** v0.4.25 / D-5：手动开开关前是暂停态 → 新多轨 ACTIVE 后立即补一条 CMD_PAUSE。 */
    private var pauseAfterNextMulti = false

    /**
     * 对外暴露的 player(单轨)。连接完成前为 null。
     * 类型为 [Player] —— [MediaController] 与 ExoPlayer 均实现它,
     * 所以既有调用点无需改动。
     */
    val player: Player? get() = mediaController

    /** 连接 Service 的 session（真正的构建/释放由 PlaybackConnection 负责）。 */
    private var connection: PlaybackConnection? = null

    private fun connectToService() {
        connection = PlaybackConnection(
            context = getApplication(),
            onControllerReady = ::onControllerReady,
            onExtrasChanged = ::onExtrasChanged,
        ).also { it.connect() }
    }

    private fun onControllerReady(c: MediaController) {
        mediaController = c
        attachPlayerListeners(c)
        Log.i(TAG, "MediaController connected to PlaybackService")
        // ★P3：先从 Session 回填 VM 本地状态（治“VM 重建后显示‘尚未导入音频’却有声音”）。
        //   置于重放 pendingLoad **之前**：若本次确实有待载入请求，replay 的 doLoad
        //   会覆盖回填值（以新曲为准）；无待载入请求时回填值保留（=重建场景）。
        restoreFromSession(c)
        // ★B1：循环模式从 SettingsRepository 回填（多轨/重建都不丢）。
        val savedRepeat = settingsRepo.repeatMode
        _state.value = _state.value.copy(repeatMode = savedRepeat)
        c.repeatMode = savedRepeat.toPlayerRepeatMode()
        Log.i(TAG, "B1 restore repeatMode=$savedRepeat")
        // 重放连接前收到的载入请求
        val replay = pendingLoad
        pendingLoad = {}
        replay(c)
        // ★⑧：冷启动续播——若仍无当前曲（Service 被冷杀后重建）→ 从落盘歌单进度恢复。
        //   置于 replay 之后；若本次确实有待载入请求，已由 replay 处理，此处因“已有曲”跳过。
        restoreLastSessionIfIdle()
        // M3/P2:重放连接前收到的多轨命令
        flushMtCommands(c)
    }

    /** MediaController extras 变化（多轨快照/EQ/位置）。 */
    private fun onExtrasChanged(extras: Bundle) {
        val phase = parseMultiTrackPhase(extras.getString(MultiTrackSession.KEY_MT_PHASE))
        val tracksJson = extras.getString(MultiTrackSession.KEY_TRACKS_JSON)
        // v0.4.24 Phase 2：阶段变化也要处理（LOADING / INACTIVE 都可能没有 tracksJson）。
        val signature = "${phase?.name ?: "?"}|${tracksJson.orEmpty()}"
        if (signature != lastSnapshotSignature) {
        lastSnapshotSignature = signature
        applyTracksSnapshot(phase, tracksJson)
        // ★B1：VM/Activity 重建后恢复 originalUri/lastStems/变速变调。
        val isMt = phase == MultiTrackPhase.ACTIVE && !tracksJson.isNullOrBlank()
        if (isMt) {
            val ou = extras.getString(MultiTrackSession.KEY_ORIGINAL_URI)
            if (!ou.isNullOrBlank()) {
                originalUri = Uri.parse(ou)
                val title = extras.getString(MultiTrackSession.KEY_ORIGINAL_TITLE).orEmpty()
                if (title.isNotBlank()) originalName = title
                _state.value = _state.value.copy(
                    hasMedia = true,
                    fileName = if (title.isNotBlank()) title else _state.value.fileName,
                    currentUri = ou,
                )
            }
            val sp = extras.getFloat(MultiTrackSession.KEY_SPEED, 1f)
            val pr = extras.getFloat(MultiTrackSession.KEY_PITCH_RATE, 1f)
            val semis = if (pr > 0f) {
                (12.0 * kotlin.math.log2(pr.toDouble())).toFloat()
            } else {
                0f
            }
            _state.value = _state.value.copy(speed = sp, pitchSemitones = semis)
            Log.i(TAG, "B1 extras: originalUri=$ou speed=$sp pitchRate=$pr")
        }
        restoreQueueFromPlaylistIfIdle()
        }   // phase / tracks 变化时才应用
        applyEqSnapshot(extras.getString(MultiTrackSession.KEY_EQ_JSON))
        // ★2026-11-01：多轨真实位置来自 StemMixer（单 AudioTrack），
        //   主轨 ExoPlayer 只是静音门面，它的 currentPosition 不可用。
        //   这里只**缓存**，不直接写 _progress ——
        //   否则它会与 100ms 轮询的门面位置交替覆盖 → 时间显示来回跳。
        if (extras.containsKey(MultiTrackSession.KEY_MIX_POS_MS)) {
            mixPosMs = extras.getLong(MultiTrackSession.KEY_MIX_POS_MS, 0L)
            mixDurationMs = extras.getLong(MultiTrackSession.KEY_MIX_DUR_MS, 0L)
            mixEnded = extras.getBoolean(MultiTrackSession.KEY_MIX_ENDED, false)
            mixPosAtClock = android.os.SystemClock.elapsedRealtime()
            val playing = extras.getBoolean(MultiTrackSession.KEY_MIX_PLAYING, false)
            updatePlaying(playing, PlayingSource.MIX)
        }
    }

    /**
     * ★P3：从已连接的 MediaController 回填 VM 本地状态。
     *
     * 场景：Service 仍存活且已在播，但 VM 被重建（新实例，`_state` 归默认）→
     * 会出现“显示‘尚未导入音频’却有声音”。本方法从当前 `mediaItem` 回填
     * `fileName / hasMedia / currentUri`，让 UI 与实际一致。
     *
     * 无当前媒体项时（正常冷启动）为 no-op。
     *
     * 局限（已知，不在 P3 范围）：多轨场景下当前 mediaItem 是**主轨(vocals stem)**，
     * 故这里**不**设置 [originalUri]/[originalName]（避免把 stem 当成“原曲”）；
     * 多轨的轨迹状态由快照 [applyTracksSnapshot] 另行同步。
     */
    private fun restoreFromSession(c: MediaController) {
        // ★B1：多轨快照已先到时，currentMediaItem 可能是 stem；优先用 Service 给的原始 uri。
        if (isMultiTrackLoaded && originalUri != null) {
            _state.value = _state.value.copy(
                fileName = originalName.ifBlank { _state.value.fileName },
                hasMedia = true,
                currentUri = originalUri?.toString(),
            )
            Log.i(TAG, "P3: restoreFromSession(multi) → original=$originalName uri=$originalUri")
            restoreQueueFromPlaylistIfIdle()
            return
        }
        val item = c.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri
        val title = item.mediaMetadata.title?.toString()
        if (uri == null && title == null) return
        _state.value = _state.value.copy(
            fileName = title ?: _state.value.fileName,
            hasMedia = true,
            currentUri = uri?.toString() ?: _state.value.currentUri,
        )
        Log.i(TAG, "P3: restoreFromSession → fileName=$title, uri=$uri")
        restoreQueueFromPlaylistIfIdle()
    }

    /**
     * ★⑧：**冷启动续播**——若 Service 被彻底杀掉后重建（player 无当前曲），
     * 则从持久化的歌单进度（[PlaylistStore] 的 `lastPlayedUri/lastPositionMs`）回填并续播。
     *
     * 与 [restoreFromSession] 的分工：
     * - [restoreFromSession]：**Service 存活**、VM 重建 → 从 `currentMediaItem` 回填（本次不适用）。
     * - 本方法：**Service 被冷杀** → `currentMediaItem == null` → 从**落盘歌单**回填并续播。
     *
     * 仅当**尚无当前曲**时动作（不干扰已有播放态）；无 lastPlayed 记录则 no-op。
     */
    private fun restoreLastSessionIfIdle() {
        val c = mediaController ?: return
        if (c.currentMediaItem != null) return   // 已有曲（含 P3 回填）→ 不干预
        val lists = runCatching { playlistStore.load() }.getOrDefault(emptyList())
        val target = pickRestoreTarget(lists, playlistStore.defaultListId) ?: run {
            Log.i(TAG, "⑧: 无 lastPlayed 记录，冷启动保持空态")
            return
        }
        Log.i(TAG, "⑧: 冷启动续播 → ${target.title} @ ${target.positionMs}ms (list=${target.listId}, idx=${target.index})")
        playQueue(target.tracks, target.index, target.listId, target.positionMs)
    }

    /** 恢复目标（冷启动续播用）。 */
    internal data class RestoreTarget(
        val listId: String,
        val index: Int,
        val positionMs: Long,
        val title: String,
        val tracks: List<Pair<Uri, String>>,
    )

    /** 把所有 UI 监听挂到 session 的 player 上(波形、播放态、错误)。 */
    private fun attachPlayerListeners(p: Player) {
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // ★v2：session 的 player = singlePlayer，多轨时它**就是主轨**，其 isPlaying 即整组
                //   播放态（跟随轨由 Service 镜像）。故**单/多轨均由此驱动**——旧代码多轨时
                //   跳过更新，导致“多轨时播放/暂停按钮卡在旧态”。
                updatePlaying(isPlaying, PlayingSource.FACADE)
                // ★健康播放后重置 AudioSink 恢复额度，避免“早一次偶发超时”把上限吃光
                if (isPlaying) audioSinkRecoveryCount = 0
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // ★按钮“文字”来源：不受 seek 缓冲抖动影响（seek 时 isPlaying 会短暂 false）。
                //
                // ★G-3fix：**多轨时也必须更新**。历史上这里有 `!isMultiTrack` 门控，
                //   导致多轨下点播放/暂停后按钮文字永远不变（真机实报：
                //   “点播放键，显示还是播放键”，而实际 2 Tracks active + PLAYING）。
                //   playWhenReady 是“用户意图”，与轨数无关 —— 多轨的跟随轨同步由 Service 负责。
                if (_state.value.playWhenReady != playWhenReady) {
                    _state.value = _state.value.copy(playWhenReady = playWhenReady)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                _state.value = _state.value.copy(
                    isReady = playbackState == Player.STATE_READY,
                    durationMs = p.duration.coerceAtLeast(0L),
                )
                if (playbackState == Player.STATE_READY) {
                    // ★B6：能播成功 → 从“需重新授权”集合移除。
                    val okUri = currentQueueTrackUriOrNull() ?: _state.value.currentUri
                    if (okUri != null && okUri in _brokenTracks.value) {
                        _brokenTracks.value = _brokenTracks.value - okUri
                    }
                }
                // ★T-5：READY 后消费待恢复的续播位置（此处 seek 才有效；prepare 后立即 seek 会被丢弃）。
                if (playbackState == Player.STATE_READY) {
                    val resume = pendingResumeMs
                    if (resume > 0L) {
                        pendingResumeMs = 0L
                        p.seekTo(resume)
                        pendingSeekMs = resume
                        lastShownMs = resume
                        _progress.value = _progress.value.copy(positionMs = resume)
                        Log.i(TAG, "T-5: resume seek → ${resume}ms")
                    }
                }
                // ★R-a：曲目自然播完 → 自动下一首（顺序到尾停/循环绕回；见 playNext）。
                if (playbackState == Player.STATE_ENDED) {
                    if (isMultiTrackLoaded) {
                        // ★2026-11-06：多轨下门面只是静音时钟，变速后它与混音器的
                        //   结束时刻**不一致**（0.5× 时门面先结束）。真源是 mixEnded，
                        //   在这里切歌会提前把还在播的混音器换掉。
                        Log.i(TAG, "STATE_ENDED(门面) 在多轨下忽略 → 等 mixEnded")
                    } else {
                        Log.i(TAG, "STATE_ENDED → autoAdvanceOnEnded")
                        separationDomain.onPlaybackEnded()
                        autoAdvanceOnEnded()
                    }
                }
                // M2-D:AudioTrack 会话在准备好后才有效。注意 VM 持有的是
                // MediaController(不是真实 ExoPlayer) —— 会话 id 在 Service 里，
                // EQ 由 Service 的 attachSingleEq/attachMultiTrackEq 在会话就绪时挂载。
                if (playbackState == Player.STATE_READY && !_state.value.isMultiTrack) {
                    Log.i(TAG, "controller READY (session=${p.audioSessionId})")
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                // ★R4：播放头**不连续**（seek / 重播到头）→ 重置单调化基准 + 锚点/进度。
                lastShownMs = newPosition.positionMs
                pendingSeekMs = null
                _anchor.value = null
                _progress.value = Progress(newPosition.positionMs, _progress.value.durationMs)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // ★R3：切歌清理：波形/封面重提取；进度/锚点重置（避免旧状态残留）。
                lastShownMs = -1L
                // 切换 media item（单曲/新歌）时清掉旧位置。
                pendingSeekMs = null
                _progress.value = Progress(0L, _progress.value.durationMs)
                _anchor.value = null
                // ★P2：多轨载入时，Service 会给主轨 setMediaItem(vocals) → 本回调触发。
                //   但多轨时转盘外环应显示**原曲波形**（外环=装饰化进度条），而非 stem 波形。
                //   故多轨下**不**把 waveform/cover 置空、**不**提取当前( stem)媒体项，
                //   而是保证显示原曲波形/封面。
                if (isMultiTrackLoaded) {
                    ensureOriginalWaveformForMultiTrack()
                    return
                }
                _state.value = _state.value.copy(waveform = null, cover = null)
                mediaItem?.localConfiguration?.uri?.let { uri ->
                    waveformExtractor.extractAsync(waveformSourceFor(uri))
                    coverExtractor.extractAsync(uri)
                }
            }

            /**
             * ★选择波形来源（2026-10-26）。
             *
             * ## 为何不能直接用 uri
             * `MediaExtractor` 不认识 `ncm://`（真机实测 16ms 就挂
             * `IOException: Failed to instantiate extractor`）→ 波形**完全空白**。
             * 而 NCM 解密后的字节就在 `NcmPlaybackStore` 里，拿来即可。
             *
             * ## 其余源照旧
             * - AVS3 `.m4a` → `doLoad` 收到的是**缓存 WAV**，`MediaExtractor` 原生支持（实测 OK）
             * - 普通 mp3/flac → `content://`，直接解
             */
            private fun waveformSourceFor(uri: Uri): AudioSource {
                pinPcmFor(uri)
                return if (uri.scheme == "ncm") {
                    AudioSource.RawBytes(
                        bytesProvider = { Avs3Bridge.ncmBytesOf(uri) },
                        cacheKey = uri.toString(),
                    )
                } else {
                    AudioSource.MediaUri(uri)
                }
            }

            /** 当前曲 pin 住 PCM；换曲时释放旧 pin（PcmStore 单例）。 */
            private fun pinPcmFor(uri: Uri) {
                if (uri.scheme == "ncm") return
                val app = getApplication<Application>()
                val desc = when (uri.scheme) {
                    "content" -> PcmSourceFactory.fromMediaUri(app, uri)
                    "file" -> uri.path?.let { PcmSourceFactory.fromFile(File(it)) }
                    else -> null
                } ?: return
                if (!desc.pcmCacheable) return
                viewModelScope.launch {
                    val store = PcmStoreProvider.get(app)
                    val old = pinnedPcm
                    if (old?.cacheKey != desc.cacheKey) {
                        old?.let { store.unpin(it) }
                        pinnedPcm = desc
                        store.pin(desc)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // ★bug C 傅底 —— 致命错误（ERROR_CODE_TIMEOUT）自动重建 pipeline。
                //   ERROR_CODE_TIMEOUT 实为 media3 StuckPlayerDetector 发出（主链路已用方案3
                //   AudioTrack 原生，本恢复作为傅底：重设同一 mediaItem + seek 回原位）。
                Log.e(TAG, "播放失败: ${error.errorCodeName}", error)
                if (error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT) {
                    recoverFromAudioSinkTimeout()
                } else {
                    // ★T-6（R-e）：非超时的“源不可播”错误（文件丢失/SAF uri 失效/解码不可用等）
                    //   → 从队列移除该曲 + 清出歌单 + 自动下一首（队列容错）。
                    handleUnplayableTrack(error)
                }
            }
        })
    }

    /** 过久未恢复的连续错误计数，避免无限重建风暴。 */
    @Volatile
    private var audioSinkRecoveryCount = 0

    /**
     * 致命播放错误后的恢复：重置参数归零 + 重设 mediaItem + seek 回原位。
     *
     * 折中：先重置到 1.0x/0 半音（最稳配置）把声先恢复出来，
     * 同步把 UI 状态也回到 1.0x/0 —— 避免“UI 显示仍变调但实际已复位”的不一致。
     */
    private fun recoverFromAudioSinkTimeout() {
        if (audioSinkRecoveryCount >= MAX_AUDIO_SINK_RECOVERIES) {
            Log.w(TAG, "致命播放错误恢复已达上限($MAX_AUDIO_SINK_RECOVERIES)，放弃自动重建")
            return
        }
        val p = mediaController ?: return
        // 9-24 未存 originalUri，直接从 player 取当前 mediaItem
        val item = p.currentMediaItem ?: return
        val resumeMs = p.currentPosition.coerceAtLeast(0L)
        audioSinkRecoveryCount++
        Log.w(TAG, "★ 致命播放错误 → 重建 pipeline（第${audioSinkRecoveryCount}次），resume@${resumeMs}ms")

        // 1) 取消未下发的防抖任务 + 参数归零（用最稳配置重建 sink）
        paramDebounceJob?.cancel()
        pendingParams = null
        runCatching { p.playbackParameters = PlaybackParameters.DEFAULT }
        _state.value = _state.value.copy(speed = 1f, pitchSemitones = 0f)

        // 2) 重设同一 mediaItem（触发 decoder/audioSink 重建）+ prepare + seek + play
        p.stop()
        p.setMediaItem(item)
        p.prepare()
        p.seekTo(resumeMs)
        p.play()
    }

    /**
     * ★T-6（R-e）：当前曲**不可播**（文件丢失 / SAF uri 失效 / 解码不可用等）→ 队列容错：
     * 1. 从状态机队列移除该曲（`session.removeFromQueue`）；
     * 2. 从歌单持久层移除该失效曲（[PlaylistStore.recordProgress] 同源的直写，避免用另一 VM 的内存缓存）；
     * 3. 若有下一首 → 自动续播；否则清空播放器。
     *
     * 仅当处于**队列播放**（[currentListId] != null 且队列 Active）时生效；
     * 单曲导入（无歌单）不可播时仅清当前曲（不做“下一首”）。
     */
    private fun handleUnplayableTrack(error: PlaybackException) {
        // ★B6：优先用队列里的原始 uri（NCM/AVS3 的 currentUri 是内部 uri，队列里找不到）。
        val failedUri = currentQueueTrackUriOrNull() ?: _state.value.currentUri
        if (failedUri == null) return
        Log.w(TAG, "T-6: 当前曲不可播（${error.errorCodeName}），标记+跳过")
        // ★B6：保留在歌单里并标记“需重新授权”，**不自动删除**（SAF 失效/临时拔卡很常见）。
        _brokenTracks.value = _brokenTracks.value + failedUri

        val inQueue = session.queue is QueueState.Active
        if (!inQueue) {
            // 非队列：清当前曲即可（无“下一首”可跳）。
            Log.w(TAG, "T-6: 非队列播放，仅清当前曲")
            clearCurrent()
            return
        }

        // 1) 队列移除该曲（歌单持久层保留，UI 用 brokenTracks 标记）
        session.removeFromQueue(failedUri)

        // 3) 续播下一首（若有），否则清空
        val cur = (session.queue as? QueueState.Active)?.current
        if (cur != null && cur.uri != failedUri) {
            Log.w(TAG, "T-6: 跳到下一首 ${cur.title}")
            loadAndPlay(Uri.parse(cur.uri), cur.title, clearQueue = false)
        } else {
            Log.w(TAG, "T-6: 队列已无有效曲，清空播放器")
            clearCurrent()
        }
    }

    init {
        Log.i(TAG, "VM init (instance=${hashCode()})")
        // V2(guide N4):连接 PlaybackService 的 session 拿 MediaController
        connectToService()
        // ★M3c：分离 UI 统一从 Domain 派生，不再由 PlayerVM 各自轮询 edge session。
        viewModelScope.launch {
            separationDomain.edgeUi.collect { ui ->
                if (_state.value.separationEdge != ui) {
                    _state.value = _state.value.copy(separationEdge = ui)
                }
            }
        }

// ★G-3-ux2：边分离边播时，**实时**把分离器算出的包络接到 stemWaveforms。
        //   否则波形只会在 loadMultiTrack 那一刻提取一次（那时文件几乎全是 0）。
        viewModelScope.launch {
            val session = EdgeSeparationSession.get()
            while (isActive) {
                delay(500)
                if (!_state.value.isMultiTrack) continue
                // ★只服务 2 轨 edge：4 轨 full 时如果继续把列表覆盖成 2 项，
                //   外环就只剩两条 stem 波形。full 4 由 extractStemWaveforms(4) 负责。
                if (_stemWaveforms.value.size != 2) continue
                val v = session.snapshotEnvelope(0) ?: continue
                val a = session.snapshotEnvelope(1) ?: continue
                if (v.first.isEmpty()) continue
                val sr = session.sampleRate.coerceAtLeast(1)
                // ★关键：包络只覆盖“已分离到”的部分，所以 totalFrames 必须按**实际点数**算
                //   （每点 20ms），否则 durationMs 会假装有整曲长 —— 绘制时会把
                //   已分离的 60s 波形拉伸铺满整首，表现为“波形铺满但后半是直线”。
                val fpp = (sr / session.envelopePointsPerSecond).coerceAtLeast(1)
                val vFrames = (v.first.size.toLong() * fpp)
                val aFrames = (a.first.size.toLong() * fpp)
                val vWf = WaveformData(v.first, v.second, sr, vFrames)
                val aWf = WaveformData(a.first, a.second, sr, aFrames)
                if (_stemWaveforms.value.getOrNull(0) !== vWf || _stemWaveforms.value.getOrNull(1) !== aWf) {
                    val cur = listOf<WaveformData?>(vWf, aWf)
                    _stemWaveforms.value = cur
                    _state.value = _state.value.copy(stemWaveforms = cur)
                }
            }
        }
        // Task 2 / R3：把波形与封面流镜像到 UI state
        // （★ 9-24 之前**未收集** → 波形/封面永不显示，即历史“坑 55”）。
        viewModelScope.launch {
            waveformExtractor.waveform.collect { wf ->
                _state.value = _state.value.copy(waveform = wf)
            }
        }
        viewModelScope.launch {
            coverExtractor.cover.collect { c ->
                _state.value = _state.value.copy(cover = c)
            }
        }
        // 进度轮询（★R4：写入独立 [progressFlow] + 锚点；不再整体换 state）。
        // M3/P2(v2):session 的 player = Service 的 singlePlayer（多轨时它是主轨），
        // 因此 controller 的 currentPosition/duration 在两种模式下都有意义。
        viewModelScope.launch {
            // 上一次采样（用于“离群点”判定）
            var prevPos = -1L
            var prevReal = 0L
            var overDriftStreak = 0
            while (isActive) {
                val p = mediaController
                if (p != null) {
                    // ★★ 2026-11-01 多轨位置修正（修「时间显示前后一秒持续跳」）
                    //
                    // ## 问题
                    // 多轨重构后，真实声音来自 StemMixer（自己的 AudioTrack），
                    // 而 `p`（mediaController = singlePlayer）只是一个**静音门面**，
                    // 它仍在从自己那个位置推进（实测与 mixer 差 1.3 秒）。
                    // 而 extras 每 200ms 才推一次 mixer 位置，
                    // → 100ms 轮询读到门面位置、200ms 收到 mixer 位置 → **两者来回跳**。
                    //
                    // ## 修法
                    // 多轨时**完全不读门面位置**，改用“最后一次 mixer 位置 + 本地插值”。
                    // 插值保证 100ms 粒度平滑且单调（不会倒退）。
                    val multi = isMultiTrackLoaded && mixPosAtClock > 0L
                    val dur = if (multi) mixDurationMs
                    else p.duration.coerceAtLeast(0L)
                    var pos = if (multi) {
                        // ★2026-11-06：多轨变速后**媒体位置按 speed 推进**（2× 时 1 秒走 2 秒），
                        //   插值也必须乘 speed，否则每 200ms 会“追一次”，进度条呈锯齿。
                        val spd = _state.value.speed.coerceIn(0.05f, 8f)
                        val elapsed = if (p.isPlaying) {
                            ((android.os.SystemClock.elapsedRealtime() - mixPosAtClock)
                                .coerceAtLeast(0L) * spd).toLong()
                        } else {
                            0L
                        }
                        (mixPosMs + elapsed).coerceIn(0L, dur.coerceAtLeast(0L))
                    } else {
                        p.currentPosition
                    }
                    val isPlaying = p.isPlaying
                    // ★ seek 锁定：seek 后 currentPosition 可能短暂回退到旧值 → 防回跳。
                    //
                    // ★G-3fix（层次1）：`pendingResumeMs` **也要锁定**。
                    //   场景：关多轨回原曲时 doLoad(startPositionMs=T) → 新 MediaItem
                    //   prepare 期间 currentPosition 是 0，若不管就会“进度条跳回 0 再弹回来”。
                    //   锁定期内一律显示 T，等真正追上了再解锁。
                    //   （duration 为 0 = 还没 READY，此时 duration 也不可信，同理不改。）
                    val target = pendingSeekMs
                        ?: pendingResumeMs.takeIf { it > 0L }
                    if (target != null) {
                        if (pos >= target - SEEK_LOCK_TOLERANCE_MS) {
                            if (pendingSeekMs != null) pendingSeekMs = null
                            if (pendingResumeMs in 1..(pos + SEEK_LOCK_TOLERANCE_MS)) pendingResumeMs = 0L
                            lastShownMs = pos
                        } else {
                            pos = target
                            lastShownMs = pos
                        }
                    } else {
                        // 单调化：仅压制小回退（抖动），大回退（重播/跳转）必接受。
                        val back = lastShownMs - pos
                        if (back > 0 && back < MONOTONIC_TOLERANCE_MS) {
                            pos = lastShownMs
                        } else {
                            lastShownMs = pos
                        }
                    }
                    // ★G-3fix（层次1）：新 MediaItem prepare 期间 duration=0，
                    //   若直接把 0 写进 progressFlow，进度条的“总长”会瞬间变 0 → 视觉抖动。
                    //   此时沿用旧的 duration。
                    val shownDur = if (dur > 0) dur else _progress.value.durationMs
                    _progress.value = Progress(pos, shownDur)
                    // ★闸门（2026-10-20）：边播期间每 tick 报告播放位置，由 Gate 决定暂停/恢复。
                    edgeGateTick(pos)

                    // ★2026-11-06：多轨曲尾。变速后混音器的媒体时钟与门面 ExoPlayer
                    //   不同步（2× 时混音器先结束），不能只等门面 STATE_ENDED —— 否则
                    //   会白等半首歌。Service 每 200ms 把 mixEnded 推来，这里触发队列前进。
                    if (isMultiTrackLoaded && mixEnded && !mixEndedHandled) {
                        mixEndedHandled = true
                        if (_state.value.repeatMode == SettingsRepository.RepeatMode.LOOP_ONE) {
                            // ★单曲循环：多轨的真实终点在 mixer，media3 的 REPEAT_MODE_ONE
                            //   只循环静音门面，必须自己重启 mixer。
                            Log.i(TAG, "mix ended → LOOP_ONE 重启当前曲")
                            play()
                        } else {
                            Log.i(TAG, "mix ended → autoAdvanceOnEnded（不再等门面 STATE_ENDED）")
                            separationDomain.onPlaybackEnded()
                            autoAdvanceOnEnded()
                        }
                    }
                    // ★T-5：进度记忆——**节流落库**（每 ≥PROGRESS_SAVE_INTERVAL_MS 或曲目变化）。
                    //   仅在队列来自歌单（currentListId!=null）且有当前曲时记。
                    recordProgressThrottled(pos)
                    if (dur > 0 && _state.value.durationMs != dur) {
                        _state.value = _state.value.copy(durationMs = dur)
                    }
                    // ★ 锚点（鲁棒）：离群点不重锚；需连续两次漂移超阈才重锚。
                    val nowReal = SystemClock.elapsedRealtime()
                    val a = _anchor.value
                    val forceAnchor = a == null || !isPlaying || !a.isPlaying ||
                        a.speed != _state.value.speed || dur != a.durationMs
                    val outlier = if (prevPos >= 0 && isPlaying) {
                        val dPos = pos - prevPos
                        val dReal = (nowReal - prevReal).coerceAtLeast(1L)
                        val expected = dReal * _state.value.speed
                        dPos < 0 || dPos > expected * 2.5f + 50f
                    } else {
                        false
                    }
                    val drift = if (a != null) abs(a.extrapolate(nowReal) - pos) else 0L
                    if (forceAnchor) {
                        _anchor.value = UiClock(pos, nowReal, _state.value.speed, isPlaying, dur)
                        overDriftStreak = 0
                    } else if (!outlier && drift > ANCHOR_DRIFT_TOLERANCE_MS) {
                        overDriftStreak++
                        if (overDriftStreak >= 2) {
                            _anchor.value = UiClock(pos, nowReal, _state.value.speed, isPlaying, dur)
                            overDriftStreak = 0
                        }
                    } else {
                        overDriftStreak = 0
                    }
                    prevPos = pos
                    prevReal = nowReal
                }
                delay(PROGRESS_POLL_MS)
            }
        }
    }

    /** F0.1 导入音频:SAF Uri 直接喂给 session 的 player(Media3 内置 Handler 支持 content://) */
    /** F0.1 导入音频:SAF Uri 直接喂给 session 的 player(Media3 内置 Handler 支持 content://)
     * @param startPositionMs ★T-5：载入后起始位置（>0 则 seek）；用于“续播”。 */
    fun loadAndPlay(
        uri: Uri,
        displayName: String,
        startPositionMs: Long = 0L,
        /**
         * ★B5：单曲载入（导入/直接点播）默认清空“当前歌单队列”与 currentListId，
         * 否则进度会写进上一个歌单、那个歌单的原续播位置被覆盖。
         * 队列内部换曲（playQueue/next/T-6）传 false。
         */
        clearQueue: Boolean = true,
    ) {
        val generation = ++loadGeneration
        if (clearQueue) {
            currentListId = null
            session.clearQueue()
        }
        Log.i(TAG, "loadAndPlay: $displayName ($uri) start=$startPositionMs")

        // ★公开版：AVS3/AV3A（av3a）没有解码器，且 MediaExtractor 会表现为“无音轨”。
        //   不暴露内部构建，只给用户明确原因；m4a 之外不探测。
        if (!Avs3Bridge.available && uri.scheme != "netease") {
            if (Av3aGuard.isUnsupportedAv3a(getApplication(), uri)) {
                Log.w(TAG, "reject AVS3/AV3A (no decoder): $displayName")
                _userMessage.value = getApplication<Application>().getString(
                    pub.miku.neuralstem.R.string.play_av3a_unsupported,
                )
                return
            }
        }

        // ★AVS3（av3a）：先转换成「能播的 uri」再走原路径。
        //
        // 为何在这里而不是 doLoad 里：
        //   doLoad 是**同步**的（立即 setMediaItem+prepare+play），且含 I1 不变量
        //   （换曲前先退多轨）。若在它内部插异步解码，会出现
        //   「解码完成时用户已切走」的竞态，直接污染状态机。
        //   放在前面 → doLoad 收到的一定是已经就绪的 uri，状态机完全无感。
        //
        // ★netease:// 逻辑引用：歌单里存的就是它（App 读不了私有目录）。
        //   先解回真实路径，再根据扩展名/内容分流：
        //   - .ncm → 需解密（可能解出 flac/mp3/av3a，要再分流）
        //   - .m4a(av3a) → 直接解码
        //   - 其他 → 原生播（但私有目录需权限，暂不支持）
        if (Avs3Bridge.isNeteaseUri(uri)) {
            val realPath = Avs3Bridge.resolvePath(uri)
            if (realPath == null) {
                Log.w(TAG, "netease:// 解析失败：$uri")
            } else if (realPath.endsWith(".ncm", ignoreCase = true)) {
                loadNcm(Uri.fromFile(java.io.File(realPath)), displayName, startPositionMs, generation)
                return
            } else {
                val realUri = Uri.fromFile(java.io.File(realPath))
                if (Avs3Bridge.shouldIntercept(getApplication(), realUri)) {
                    loadAvs3(realUri, displayName, startPositionMs, generation)
                    return
                }
                Log.i(TAG, "netease:// 非 AVS3：$realPath（原生播需权限，暂不支持）")
            }
        }

        // ★SAF 导入的文件：uri 是 `content://`，**不能**转成 file:// 绝对路径。
        //   本包 targetSdk=37（Android 14+ 强制分区存储），SAF 的 tree 授权
        //   只对 content:// 通道有效，转绝对路径后必然 EACCES。
        //   真机实测："能看到但放不了"（ERROR_CODE_IO_NO_PERMISSION）。
        //   读取统一走 MediaSourceReader（ContentResolver.openInputStream）。
        if (uri.scheme == "content") {
            val lower = displayName.lowercase()
            if (lower.endsWith(".ncm")) {
                loadNcm(uri, displayName, startPositionMs, generation)
                return
            }
            if (lower.endsWith(".m4a") && Avs3Bridge.shouldIntercept(getApplication(), uri)) {
                loadAvs3(uri, displayName, startPositionMs, generation)
                return
            }
            // 其余内容（mp3/flac 等）：ExoPlayer 原生支持 content://，直接放行。
        }

        if (Avs3Bridge.shouldIntercept(getApplication(), uri)) {
            loadAvs3(uri, displayName, startPositionMs, generation)
            return
        }

        // ★P1.1：切到普通曲目（或无法拦截的 uri）时，旧 AVS3 解码必须停止，
        // 否则它完成后会凭旧的 session 目标把播放器抢回去。
        cancelStaleAvs3Decode("native track: $displayName")

        val p = mediaController
        if (p == null) {
            // 连接未就绪:暂存,连接后重放(见 pendingLoad 注释)
            Log.i(TAG, "loadAndPlay queued (controller connecting): $displayName")
            pendingLoad = { p2 -> doLoad(p2, uri, displayName, startPositionMs = startPositionMs) }
            _state.value = _state.value.copy(fileName = displayName)
            return
        }
        doLoad(p, uri, displayName, startPositionMs = startPositionMs)
    }

    /**
     * AVS3 专用路径：缓存命中则立即播；否则解码（带进度）后播。
     *
     * ## 状态机时序（关键，别乱序）
     * ```
     * requestAvs3Decode()  ← 先决策旧任务：返回 true = 让它收尾（不取消）
     *                       （调用方据返回值决定要不要 cancel 旧 job）
     * beginAvs3Decode()    ← 再建立新任务状态
     * ... 解码中，onAvs3Progress ...
     * onAvs3Done()         ← 完成
     * doLoad()             ← 最后才交给播放器
     * ```
     * 若反过来（先 begin 再 request），request 会把刚建的新任务当成旧的。
     */
    /**
     * 普通曲目开始载入时，取消可能还在跑的 AVS3/NCM 解码。
     *
     * 只 cancel Job 不够：session.avs3Decode 仍可能停在 Running，
     * 旧协程完成时 `isDecodingFor(oldUri)` 仍为 true，于是 doLoad(old) 把新曲抢掉。
     */
    private fun cancelStaleAvs3Decode(reason: String) {
        val hadJob = decodeJob != null
        decodeJob?.cancel()
        decodeJob = null
        if (hadJob || session.avs3Decode !is Avs3Decode.Idle) {
            Log.i(TAG, "AVS3: cancel stale decode ($reason)")
            session.cancelAvs3Decode()
            syncAvs3ToUi()
        }
    }

    private fun loadAvs3(uri: Uri, displayName: String, startPositionMs: Long, generation: Long) {
        decodeJob?.cancel()
        decodeJob = viewModelScope.launch {
            val app = getApplication<Application>()
            if (generation != loadGeneration) return@launch

            // 1) 先决策旧任务（收尾 vs 立即取消）
            //    ★顺序不能反：request 必须在 begin 之前，
            //      否则它会把刚建的新任务当成“旧任务”去收尾。
            // ★v0.4.3：解码期间**先暂停上一首**——标题已经是新曲目，声音不能还是旧的。
            //   解码完成 doLoad 会自动播新曲；期间播放键由 togglePlayPause 锁定；
            //   用户 prev/next 切走会取消解码并加载目标曲（自然恢复播放）。
            mediaController?.pause()
            updatePlaying(false, PlayingSource.EXPLICIT)
            val letOldFinish = session.requestAvs3Decode()
            session.beginAvs3Decode(uri.toString(), displayName)
            syncAvs3ToUi()
            // ★v0.4.3：解码期间标题就该是新曲名（doLoad 在解码完成后才设）。
            //   否则 UI 仍显示上一首标题 + 解码提示，滑回后标题跳变，看起来"标题不对"。
            _state.value = _state.value.copy(fileName = displayName)
            if (letOldFinish) {
                // 旧任务已过 80%，让它在自己的协程里跑完（能落缓存）。
                // 这里不等待它 —— 新任务照常开始（两个解码并行会抢 CPU，
                // 但旧任务只剩几秒，影响可控）。
                Log.i(TAG, "AVS3: 旧任务进入收尾，新任务继续")
            }

            // 2) 解码（阻塞调用，必须在 IO 线程）
            val result = withContext(Dispatchers.IO) {
                Avs3Bridge.prepare(
                    app = app,
                    srcUri = uri,
                    onProgress = { id, pct ->
                        if (generation == loadGeneration) {
                            session.onAvs3Progress(id, pct)
                            syncAvs3ToUi()
                        }
                    },
                    shouldCancel = { !isActive },
                )
            }

            // 3) 解码期间用户可能已经切走了 —— generation 与目标都必须没变
            if (!isActive || generation != loadGeneration) {
                Log.i(TAG, "AVS3 解码完成但 load generation 已变，丢弃 $displayName")
                return@launch
            }
            if (!session.isDecodingFor(uri.toString())) {
                Log.i(TAG, "AVS3 解码完成但目标已切走，丢弃 $displayName")
                return@launch
            }

            when (result) {
                is Avs3Bridge.Prepared.Ready -> {
                    session.onAvs3Done(uri.toString())
                    syncAvs3ToUi()
                    // 4) 交给原路径（此时 uri 是缓存 WAV，ExoPlayer 直接能播）
                    val p = mediaController
                    if (p == null) {
                        pendingLoad = { p2 ->
                            doLoad(p2, result.uri, displayName, startPositionMs = startPositionMs)
                        }
                    } else {
                        doLoad(p, result.uri, displayName, startPositionMs = startPositionMs)
                    }
                }

                is Avs3Bridge.Prepared.Failed -> {
                    session.onAvs3Failed(uri.toString(), result.message)
                    syncAvs3ToUi()
                    Log.w(TAG, "AVS3 不可播：$displayName（${result.message}）")
                    // 降级：仍把原 uri 交给播放器 —— 它会失败，但用户至少看到"这首歌存在"
                    // （静默什么都不做会更让人困惑）
                }
            }
        }
    }

    /**
     * NCM 专用路径：解密 → 分流 → 得到可播 uri。
     *
     * ## 与 [loadAvs3] 的关系
     * 两者共用同一个解码状态机（`Avs3Decode`）—— 因为 NCM 也可能解出 AVS3，
     * 那时就是“解密 + 解码”，进度条画的是解码那段。
     * 解出 flac/mp3 时几乎瞬完（100–200ms 解密），进度条一闪而过。
     */
    private fun loadNcm(srcUri: Uri, displayName: String, startPositionMs: Long, generation: Long) {
        decodeJob?.cancel()
        decodeJob = viewModelScope.launch {
            val app = getApplication<Application>()
            if (generation != loadGeneration) return@launch
            val fakeUri = "ncm:$srcUri"   // 仅用作状态机里的标识

            // ★v0.4.3：解码期间先暂停上一首（标题已是新曲目，声音不能还是旧的）。
            mediaController?.pause()
            updatePlaying(false, PlayingSource.EXPLICIT)
            val letOldFinish = session.requestAvs3Decode()
            session.beginAvs3Decode(fakeUri, displayName)
            syncAvs3ToUi()
            // ★v0.4.3：解码期间标题即新曲名，避免沿用上一首标题导致"标题不对"。
            _state.value = _state.value.copy(fileName = displayName)
            if (letOldFinish) Log.i(TAG, "NCM: 旧任务进入收尾")

            val result = withContext(Dispatchers.IO) {
                Avs3Bridge.prepareNcm(
                    app = app,
                    srcUri = srcUri,
                    onProgress = { pct ->
                        if (generation == loadGeneration) {
                            session.onAvs3Progress(fakeUri, pct)
                            syncAvs3ToUi()
                        }
                    },
                    shouldCancel = { !isActive },
                )
            }

            if (!isActive || generation != loadGeneration) {
                Log.i(TAG, "NCM 处理完成但 load generation 已变，丢弃 $displayName")
                return@launch
            }
            if (!session.isDecodingFor(fakeUri)) {
                Log.i(TAG, "NCM 处理完成但目标已切走，丢弃 $displayName")
                return@launch
            }

            when (result) {
                is Avs3Bridge.Prepared.Ready -> {
                    session.onAvs3Done(fakeUri)
                    syncAvs3ToUi()
                    val p = mediaController
                    if (p == null) {
                        pendingLoad = { p2 ->
                            doLoad(p2, result.uri, displayName, startPositionMs = startPositionMs)
                        }
                    } else {
                        doLoad(p, result.uri, displayName, startPositionMs = startPositionMs)
                    }
                }

                is Avs3Bridge.Prepared.Failed -> {
                    session.onAvs3Failed(fakeUri, result.message)
                    syncAvs3ToUi()
                    Log.w(TAG, "NCM 不可播：$displayName（${result.message}）")
                }
            }
        }
    }

    /** 把状态机里的解码态搬到 UI state。 */
    private fun syncAvs3ToUi() {
        _state.value = _state.value.copy(avs3Decode = session.avs3Decode)
    }

    /**
     * 真正的载入逻辑(连接就绪后调用)。
     * @param resetStems true（默认）= 这是一次“**换新曲**” → 旧分离结果作废（清 lastStems）。
     *   false = “**回原曲**”（分离开关闭）→ **保留** lastStems，便于开关再开恢复。
     * @param startPositionMs ★T-5：prepare() 后 seek 到此位置（>0）；避免在 prepare 前 seek 被钳到 0。
     */
    private fun doLoad(
        p: Player,
        uri: Uri,
        displayName: String,
        resetStems: Boolean = true,
        startPositionMs: Long = 0L,
    ) {
        // ★I1（状态机不变量）：换曲前若处于多轨 → 先退多轨（关跟随轨）。
        //   否则跟随轨 ExoPlayer 不会被停 → 新曲（主轨）+ 旧 stems（跟随轨）**两首同时响**。
        session.beforeSetQueue()
        Log.i(TAG, "doLoad: $displayName ($uri)")
        // V2(N4):把曲目名放进 MediaMetadata,供系统媒体通知显示
        val item = MediaItem.Builder()
            .setUri(uri)
            // ★NCM：`ncm://<key>` 没有扩展名，DefaultMediaSourceFactory 无法猜格式
            //   → 实测读完立即 STATE_ENDED（0 字节音频）。
            //
            //   ★★2026-10-26 修正：以前硬编码 AUDIO_MP4，以为“解密结果统一是 m4a”。
            //   实际上 NCM 只是容器壳 —— 实测 60 个样本里 59 个是 av3a，**1 个是 flac**。
            //   硬编码 AUDIO_MP4 会让 flac/mp3 那批根本播不了。
            //   现在从 NcmPlaybackStore 读出实际格式再选 MIME。
            .apply {
                if (Avs3Bridge.isNcmUri(uri)) {
                    val fmt = Avs3Bridge.ncmFormatOf(uri)
                    val mime = when (fmt) {
                        "flac" -> androidx.media3.common.MimeTypes.AUDIO_FLAC
                        "mp3" -> androidx.media3.common.MimeTypes.AUDIO_MPEG
                        "m4a" -> androidx.media3.common.MimeTypes.AUDIO_MP4
                        // 拿不到格式（store 被 LRU 淘汰了）→ 回退到 MP4
                        // （那是最常见的，且失败后用户会重试重新解密）
                        else -> androidx.media3.common.MimeTypes.AUDIO_MP4
                    }
                    Log.i(TAG, "doLoad: ncm 格式=$fmt → MIME=$mime")
                    setMimeType(mime)
                }
            }
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(displayName)
                    .setArtist("NeuralStem")
                    .build(),
            )
            .build()
        p.setMediaItem(item)   // 触发 onMediaItemTransition → 波形提取
        p.prepare()
        // ★T-5：续播位置**不**在此处 seek（`prepare()` 后尚未 READY，seek 会被丢弃，实测从 0 起）→
        //   记录待恢复位置，待 `STATE_READY` 时消费（见 onPlaybackStateChanged）。
        pendingResumeMs = if (startPositionMs > 0L) startPositionMs else 0L
        if (startPositionMs > 0L) {
            // 立刻把 UI 进度预置到续播位置（避免 READY 前显示 0）。
            _progress.value = _progress.value.copy(positionMs = startPositionMs)
        }
        // ★Step3：应用当前播放模式（循环按钮）
        p.repeatMode = _state.value.repeatMode.toPlayerRepeatMode()
        p.play()
        // ★U3：记住原曲（供分离开关“回原曲”）；载入原曲 = 关分离。
        originalUri = uri
        originalName = displayName
        clearMixMirror()
        // ★R-b：仅“换新曲”时作废分离结果；“回原曲”保留（否则开关关→开就丢结果）。
        if (resetStems) {
            lastStems = null
        }
        // ★3b：换曲必然单轨（beforeSetQueue 已把状态机转回 Single）——立即派生，
        //   不等 Service 的快照回来（否则 UI 的 isMultiTrack 短暂停留旧值）。
        _state.value = withDerived(
            _state.value.copy(
                fileName = displayName, hasMedia = true, playWhenReady = true,
                currentUri = uri.toString(),
            ),
        )
        // ★2026-11-06：把 UI 当前的变速变调重新下发给单轨播放器。
        //   多轨期间参数只作用于 StemMixer，门面 ExoPlayer 保持旧值；
        //   退出多轨/换曲后必须同步，否则“UI 显示 2×、声音还是 1×”。
        applyPlaybackParameters(_state.value.speed, _state.value.pitchSemitones)
    }

    // ============================ ★R-a：播放队列（歌单=队列）============================

    /**
     * 把整个歌单作为**播放队列**载入，并从 [startIndex] 开始播。
     * ★单一真源：队列存状态机 [session]；本方法只负责“把队列当前曲 load 出来”。
     * @param listId 队列所属歌单（用于 ★T-5 进度记忆）；null = 非歌单来源（不记进度）。
     * @param startPositionMs ★T-5：起始播放位置（>0 则续播）；仅当从“上次曲”开始时用。
     */
    fun playQueue(
        tracks: List<Pair<Uri, String>>,
        startIndex: Int = 0,
        listId: String? = null,
        startPositionMs: Long = 0L,
    ) {
        currentListId = listId
        lastSavedUri = null
        lastSavedAtMs = 0L
        val q = tracks.map { QueueTrack(it.first.toString(), it.second) }
        session.setQueue(q, startIndex)
        val cur = (session.queue as? QueueState.Active)?.current ?: return
        Log.i(TAG, "playQueue: ${q.size} 首, start=$startIndex → ${cur.title} resume=$startPositionMs")
        loadAndPlay(Uri.parse(cur.uri), cur.title, startPositionMs = startPositionMs, clearQueue = false)
    }

    /**
     * ★T-5：进度记忆——节流落库。
     *
     * 节流原因：[PlaylistStore.recordProgress] 会 `load()`+`save()` 整份 JSON；
     * 而进度轮询是 100ms/次，若每次都写会疯狂写盘。故：
     * - **曲目变化**（换曲）→ 立即落库（不丢边界）；
     * - 否则每 ≥[PROGRESS_SAVE_INTERVAL_MS] 才写一次。
     * 仅队列来自歌单（[currentListId] != null）且有当前曲时记。
     * 写文件在 IO 线程（避免主线程磁盘 IO）。
     */
    private fun recordProgressThrottled(posMs: Long) {
        val listId = currentListId ?: return
        // ★B5：NCM/AVS3 的 currentUri 是 ncm:// / avs3-pcm-cache 内部 uri，
        //   写进歌单后冷启动匹配不到。队列来源优先用队列里的**原始** uri。
        val uri = (session.queue as? QueueState.Active)?.current?.uri
            ?: _state.value.currentUri
            ?: return
        val now = SystemClock.elapsedRealtime()
        val uriChanged = uri != lastSavedUri
        if (!uriChanged && now - lastSavedAtMs < PROGRESS_SAVE_INTERVAL_MS) return
        lastSavedAtMs = now
        lastSavedUri = uri
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { playlistStore.recordProgress(listId, uri, posMs) }
                .onFailure { Log.w(TAG, "recordProgress failed", it) }
        }
    }

    /**
     * ★B6：Activity/VM 重建后，若当前曲在某个歌单里 → 恢复播放队列与 currentListId。
     * 否则 next/prev 在重建后是空的（B5 只修了进度 uri）。
     */
    private fun restoreQueueFromPlaylistIfIdle() {
        val uri = _state.value.currentUri ?: return
        if (queueRestoreForUri == uri) return
        queueRestoreForUri = uri
        if (currentListId != null) return
        if (session.queue is QueueState.Active) return
        val lists = runCatching { playlistStore.load() }.getOrDefault(emptyList())
        val list = lists.firstOrNull { p -> p.tracks.any { it.uri == uri } } ?: return
        val idx = list.tracks.indexOfFirst { it.uri == uri }
        if (idx < 0) return
        currentListId = list.id
        session.setQueue(list.tracks.map { QueueTrack(it.uri, it.title) }, idx)
        Log.i(TAG, "B6 restore queue: list=${list.id} idx=$idx uri=$uri")
    }

    /** ★B5：当前队列曲的原始 uri（高亮/进度用）；非队列返回 null。 */
    fun currentQueueTrackUriOrNull(): String? =
        (session.queue as? QueueState.Active)?.current?.uri

    /** ★B5：歌单删除一首 → 若正是当前队列，同步。 */
    fun onPlaylistTrackRemoved(listId: String, uri: String) {
        if (currentListId != listId) return
        val wasCurrent = currentQueueTrackUriOrNull() == uri
        session.removeFromQueue(uri)
        Log.i(TAG, "B5 queue remove: $uri (list=$listId, current=$wasCurrent, queue=${session.queue})")
        if (wasCurrent) {
            // 删掉的正是正在播的曲：音频还停在已删除条目上，队列 current 已变成下一条。
            // 与 T-6 一致，立刻切到新的 current；队列空则彻底清空。
            val cur = (session.queue as? QueueState.Active)?.current
            if (cur != null) {
                Log.i(TAG, "B5 removed current → load ${cur.title}")
                loadCurrentQueueTrack()
            } else {
                Log.i(TAG, "B5 removed current → queue empty, clearCurrent")
                clearCurrent()
            }
        }
    }

    /**
     * ★P2：歌单内容变化（导入/重扫/增删）→ 按当前曲 uri 重建播放队列。
     * 与 onPlaylistTrackRemoved/Moved 不同，这个覆盖“新增曲目”和整表重扫。
     */
    fun syncQueueFromPlaylist(listId: String, tracks: List<Pair<Uri, String>>) {
        if (currentListId != listId) return
        if (tracks.isEmpty()) return
        val q = tracks.map { QueueTrack(it.first.toString(), it.second) }
        val cur = currentQueueTrackUriOrNull() ?: _state.value.currentUri ?: return
        val idx = q.indexOfFirst { it.uri == cur }
        if (idx < 0) return
        if (session.queue == QueueState.Active(q, idx)) return
        session.setQueue(q, idx)
        Log.i(TAG, "P2 sync queue: list=$listId tracks=${q.size} current=$idx")
    }

    /** ★B5：歌单排序 → 同步队列顺序，保持当前曲不变。 */
    fun onPlaylistTrackMoved(listId: String, from: Int, to: Int) {
        if (currentListId != listId) return
        if (session.moveQueue(from, to)) {
            Log.i(TAG, "B5 queue move: $from→$to (list=$listId)")
        }
    }

    /** 下一首（手动/自动共用）。按 repeatMode 决定尾部行为。返回是否切了歌。 */
    fun playNext(): Boolean {
        val advanced = session.advanceQueue()
        if (advanced) {
            loadCurrentQueueTrack()
            return true
        }
        // 到尾部：循环歌单 → 绕回开头；否则不动。
        if (_state.value.repeatMode == SettingsRepository.RepeatMode.LOOP_ALL) {
            if (session.wrapQueueToStart()) {
                loadCurrentQueueTrack()
                return true
            }
        }
        Log.i(TAG, "playNext: 无下一首（mode=${_state.value.repeatMode}）")
        return false
    }

    /** 上一首。头部则不动。返回是否切了歌。 */
    fun playPrev(): Boolean {
        if (session.retreatQueue()) {
            loadCurrentQueueTrack()
            return true
        }
        Log.i(TAG, "playPrev: 已是第一首")
        return false
    }

    /** 载入队列当前曲（不改变队列下标）。 */
    private fun loadCurrentQueueTrack() {
        val cur = (session.queue as? QueueState.Active)?.current ?: return
        loadAndPlay(Uri.parse(cur.uri), cur.title, clearQueue = false)
    }

    /** 自动下一首（单轨 STATE_ENDED / 多轨 mixEnded，且非 LOOP_ONE 时）。 */
    private fun autoAdvanceOnEnded() {
        // 单曲循环：单轨由 media3 REPEAT_MODE_ONE 处理；多轨在 mixEnded 分支单独走 play()。
        if (session.queue is QueueState.Active) {
            playNext()
        }
    }

    fun togglePlayPause() {
        // ★v0.4.3：解码中锁定播放/暂停——此时没有"当前可播曲目"（上一首已暂停，
        //   新曲还没解出来）。切走（prev/next）会取消解码，锁定自然解除。
        if (_state.value.avs3Decode is Avs3Decode.Running) {
            Log.i(TAG, "toggle: 解码中，忽略播放/暂停")
            return
        }
        val p = mediaController ?: return
        // ★2026-11-01：多轨时真实声音在 StemMixer，必须显式下发命令。
        //   不能再依赖“主轨 isPlaying 镜像到 mixer” —— 主轨是静音门面，
        //   自身状态会抖动（会在 mixer 刚启动时就把它暂停）。
        if (isMultiTrackLoaded) {
            // ★交给 Service 自己 toggle：状态真源在 mixer，VM 的 isPlaying 有滞后
            userPausedDuringEdge = _state.value.isPlaying
            Log.i(TAG, "toggle(多轨) → CMD_TOGGLE (wasPlaying=${_state.value.isPlaying})")
            sendMtCommand(MultiTrackSession.CMD_TOGGLE)
            return
        }
        Log.i(TAG, "toggle(单轨) → p.pause/play (mediaController=${p != null})")
        if (p.isPlaying || p.playWhenReady) {
            // ★闸门：用户**主动**暂停 → 记下来，水位线追上后也不自动恢复。
            userPausedDuringEdge = true
            gatePausedPlayer = false
            p.pause()
        } else {
            userPausedDuringEdge = false
            p.play()
        }
    }

    /** 显式播放（幂等）。用于“切多轨后确保在播”。 */
    fun play() {
        userPausedDuringEdge = false
        if (isMultiTrackLoaded) {
            // ★2026-11-06：曲尾按播放 → 先把**门面与混音器一起**拉回 0。
            //   只让 mixer 自己重启会导致 MediaSession 停在 STOPPED（通知与声音不一致）。
            if (mixEnded || (mixDurationMs > 0 && mixPosMs >= mixDurationMs - 500)) {
                Log.i(TAG, "play at mix end → seek 0 (facade + mixer)")
                seekTo(0L)
            }
            sendMtCommand(MultiTrackSession.CMD_PLAY)
            return
        }
        mediaController?.play()
    }

    /** ★Step3：循环按钮 —— 依次切换播放模式（顺序 → 循环歌单 → 单曲循环 → 顺序）。 */
    fun cycleRepeatMode() {
        setRepeatMode(_state.value.repeatMode.next())
    }

    /** ★Step3：设置播放模式（持久化 + 应用到 player + 更新 UI）。 */
    fun setRepeatMode(mode: SettingsRepository.RepeatMode) {
        settingsRepo.repeatMode = mode
        mediaController?.repeatMode = mode.toPlayerRepeatMode()
        _state.value = _state.value.copy(repeatMode = mode)
        Log.i(TAG, "setRepeatMode: $mode")
    }

    /** F0.3 进度跳转;Task 4.4:多轨模式下全轨同步 seek(F4.4,由 router 广播) */
    fun seekTo(positionMs: Long) {
        val p = mediaController ?: return
        val clamped = positionMs.coerceIn(0L, p.duration.coerceAtLeast(0L))
        // ★R4：seek 后立刻用锚点外推（UI 立即到新位置），并锁定防“回跳 1-2s”。
        pendingSeekMs = clamped
        lastShownMs = clamped
        _anchor.value = UiClock(
            clamped, SystemClock.elapsedRealtime(),
            _state.value.speed, _state.value.isPlaying, p.duration.coerceAtLeast(0L),
        )
        _progress.value = _progress.value.copy(positionMs = clamped)
        // seek 离开曲尾 → 允许下一次曲尾再次触发自动下一首（混音器侧也会把 ended 清掉）。
        mixEnded = false
        mixEndedHandled = false
        p.seekTo(clamped)
        // ★闸门：seek 是**位置跳变**，不能等到下个 100ms tick 才反应（那会漏一段静音）。
        onSeekGate(clamped)
    }

    // ==================== ★闸门（2026-10-20）：边播期间“播到哪 vs 分离到哪” ====================

    /**
     * 每 ~100ms 由进度轮询调用：报告当前位置，根据 [EdgeSeparationSession.Gate] 暂停/恢复。
     *
     * ## 为何放 VM 而不是 Service
     * 闸门需要“当前播放位置 + 水位线”两方数据。水位线在进程单例（两边都能读），
     * 但**控播放（pause/play）只能通过 `mediaController`** —— 它属于 VM。
     * 放进 Service 要额外开一条双向通道，收益不抵复杂度。
     *
     * ## 代价
     * 最多 100ms 的滞后。但 SAFETY_FRAMES 是 2s，余量充足，不会漏出静音。
     */
    private fun edgeGateTick(positionMs: Long) {
        val s = edgeSession
        // ★B3：旧会话的 gate 不能暂停/恢复新歌。目标已记录且不匹配当前曲 → 跳过。
        //   目标为 null（旧调用方/未标记）时保持旧行为。
        val target = separationTargetUriOrNull()
        if (target != null && !separationMatchesCurrent()) return
        val gate = s.gate.value
        if (gate is EdgeSeparationSession.Gate.Idle ||
            gate is EdgeSeparationSession.Gate.Buffering ||
            gate is EdgeSeparationSession.Gate.Finished
        ) {
            return
        }
        val sr = s.sampleRate.coerceAtLeast(1)
        val startMs = s.startFrame.toLong() * 1000L / sr
        val playedFrames = ((positionMs - startMs) * sr / 1000L).toInt()
        s.onPlaybackTick(playedFrames)

        val p = mediaController ?: return
        when (s.gate.value) {
            is EdgeSeparationSession.Gate.Starved -> {
                if (!gatePausedPlayer && p.playWhenReady) {
                    gatePausedPlayer = true
                    gateSetPaused(true, p)
                    Log.i(TAG, "gate: 播放追上分离 → 暂停 @${positionMs}ms " +
                        "(played=${playedFrames}f avail=${s.availableFrames}f)")
                }
            }
            is EdgeSeparationSession.Gate.Playable -> {
                if (gatePausedPlayer && SystemClock.elapsedRealtime() >= gateResumeHoldUntilMs) {
                    gatePausedPlayer = false
                    // ★只在不处于“用户主动暂停”时才恢复（否则是幽灵播放）。
                    if (!userPausedDuringEdge) {
                        gateSetPaused(false, p)
                        Log.i(TAG, "gate: 水位线追上来 → 恢复播放 @${positionMs}ms")
                    } else {
                        Log.i(TAG, "gate: 可恢复了，但用户已手动暂停 → 不自动播放")
                    }
                }
            }
            else -> Unit
        }
    }

    /**
     * ★Gate 控播放的唯一出口（2026-11-06）。
     *
     * ## 为什么不能直接 `mediaController.pause()`
     * 多轨下真正发声的是 Service 里的 `StemMixer`；`mediaController` 指向的
     * `singlePlayer` 只是**静音门面**，而 `PlaybackService` 在多轨下**刻意忽略**
     * 门面的 `isPlaying` 变化（真源是 mixer —— 见其 `onIsPlayingChanged` 注释）。
     * ⇒ 门面 pause 只停 UI 时钟，混音器照播，Gate 形同虚设。
     *
     * 所以多轨必须走和用户点暂停**同一条**命令（`CMD_PAUSE` / `CMD_PLAY`）。
     * 单轨没有这个问题，仍走 `player.pause()/play()`。
     */
    private fun gateSetPaused(paused: Boolean, p: Player?) {
        // 取证（仅 debug，写 files/edge_probe.txt）：vivo 吞 logcat，看不到这条。
        EdgeProbe.log("Gate", "paused=$paused multi=$isMultiTrackLoaded")
        if (isMultiTrackLoaded) {
            sendMtCommand(
                if (paused) MultiTrackSession.CMD_PAUSE else MultiTrackSession.CMD_PLAY,
            )
            Log.i(TAG, "gate: mixer ${if (paused) "PAUSE" else "PLAY"}")
        } else if (paused) {
            p?.pause()
        } else {
            p?.play()
        }
    }

    /** seek 后的闸门重算（同步，不等 tick）。 */
    private fun onSeekGate(positionMs: Long) {
        val s = edgeSession
        val target = separationTargetUriOrNull()
        if (target != null && !separationMatchesCurrent()) return
        val gate = s.gate.value
        if (gate is EdgeSeparationSession.Gate.Idle) return
        val sr = s.sampleRate.coerceAtLeast(1)
        val startMs = s.startFrame.toLong() * 1000L / sr
        val playedFrames = ((positionMs - startMs) * sr / 1000L).toInt()
        s.onSeekTo(playedFrames)
        // ★B4：Finished 也要走到 onSeekTo（灰区提示）；只是不再做 Gate 暂停/恢复。
        if (gate is EdgeSeparationSession.Gate.Finished) return
        // 用户 seek = 明确的“我要听这里”意图 → 清除手动暂停标记。
        userPausedDuringEdge = false
        if (s.gate.value is EdgeSeparationSession.Gate.Starved) {
            gatePausedPlayer = true
            // 抑制 1s：等 extras 把新的 mixPos 推上来，避免“旧位置被判 Playable”而漏音。
            gateResumeHoldUntilMs = SystemClock.elapsedRealtime() + 1_000L
            gateSetPaused(true, mediaController)
            Log.i(TAG, "gate: seek 到未分离区 → 暂停 @${positionMs}ms")
        }
    }

    // ---------------- Task 4.4 / M3-P2:多轨播放（控制权在 PlaybackService） ----------------

    /**
     * 多轨模式已**搬进 [PlaybackService]**（M3/P2）。
     * VM 不再持 `MultiTrackController`，而是：
     * - 控制：经 `MediaController.sendCustomCommand(...)` 下发
     * - 状态：监听 `MediaController.Listener.onExtrasChanged` 取快照（事件驱动）
     */

    /** 把 Service 回传的多轨快照镜像到 UI state。 */
    private fun applyTracksSnapshot(phase: MultiTrackPhase?, json: String?) {
        val tracks = parseTracksJson(json)
        val action = resolveTracksSnapshotAction(phase, tracks)
        val inMt = action == TracksSnapshotAction.SET_MULTI
        // ★状态机：只在快照**明确**说明多轨/退出时同步；KEEP（无该键）保持现状。
        //   v0.4.22：旧写法把 KEEP 也写成 Single —— 随后 applyEqSnapshot 的
        //   withDerived() 就把 state.isMultiTrack 打回 false（播放着 stems 开关却是原曲）。
        tracksSnapshotSessionMode(action, tracks)?.let(session::syncMode)
        if (action == TracksSnapshotAction.SET_MULTI) {
            // ★B1：VM/Activity 重建 → 直接从快照恢复“已在多轨”的本地态，
            //   否则 separationOn/lastStems=false，开关显示“原曲”、关不掉。
            val stems = tracks.mapNotNull { t ->
                val u = t.uri ?: return@mapNotNull null
                if (!u.startsWith("file://")) return@mapNotNull null
                val path = runCatching { Uri.parse(u).path }.getOrNull() ?: return@mapNotNull null
                val f = File(path)
                if (f.exists()) Triple(t.id, t.label, f) else null
            }
            if (stems.size >= 2) lastStems = stems
            _state.value = withDerived(
                _state.value.copy(
                    tracks = tracks,
                    isReady = _state.value.isReady || inMt,
                ),
            )
            // ★v0.4.24 Phase 3：这一刻才拿到 Service 的 phase=ACTIVE 确认（真的载入了）。
            //   回报 Domain.StemsLoaded → attachment=Loaded；AppShell / bridge 不再乐观回报。
            if (stems.isNotEmpty()) {
                separationDomain.onExternalPlaybackStemsLoaded(stems.map { it.third })
            }
            if (pauseAfterNextMulti) {
                pauseAfterNextMulti = false
                userPausedDuringEdge = true
                Log.i(TAG, "D-5: 新多轨 ACTIVE，但进入前是暂停态 → CMD_PAUSE")
                sendMtCommand(MultiTrackSession.CMD_PAUSE)
            }
        } else if (action == TracksSnapshotAction.CLEAR) {
            // ★2026-11-27（2026-11-30 修正注释）：只有**显式空快照**（`[]`）才清状态。
            //   `[]` 的真实来源是 Service 给出了空轨列表（加载/过渡态），**不是**退出信号
            //   （退出由 exitMultiTrack()/doLoad() 本地清态）。
            //   `null` 表示这次 extras 里根本没有 tracksJson（快照缺失）——典型场景：
            //   边播分离刚调 CMD_LOAD_STREAM、`coordinator.active` 尚未置位，
            //   Service 的 snapshot() 返回 null。若此时也清，会把刚置位的
            //   isMultiTrack 打回 false，而之后没有新快照 → 开关一直显示“原曲”。
            _state.value = withDerived(
                _state.value.copy(
                    tracks = emptyList(),
                ),
            )
        } else {
            // LOADING（保持刚下发的乐观多轨态）/ 缺 phase / ACTIVE 空轨 → 不动。
            Log.i(TAG, "tracks snapshot: phase=$phase → 保持现状 (tracks=${tracks.size})")
            dumpState("snapshot(keep phase=$phase)")
        }
        Log.i(TAG, "tracks snapshot: phase=$phase ${tracks.size} 轨 (inMultiTrack=$inMt, lastStems=$lastStems)")
        dumpState("snapshot(phase=$phase action=$action)")
    }

    /** 把 Service 回传的 EQ 状态快照镜像到 UI state（M3-P3）。 */
    private fun applyEqSnapshot(json: String?) {
        if (json.isNullOrBlank()) return
        runCatching {
            val o = JSONObject(json)
            val freqs = o.optJSONArray("bands")?.let { a -> IntArray(a.length()) { a.optInt(it) } } ?: IntArray(0)
            val lv = o.optJSONArray("levels")?.let { a -> ShortArray(a.length()) { a.optInt(it).toShort() } } ?: ShortArray(0)
            // ★I2：把 EQ 状态同步进状态机 → eqAvailable/eqEnabled 由状态机派生（单一真源）。
            session.syncEq(o.optBoolean("available", false), o.optBoolean("enabled", false))
            // ★3b：`eqAvailable/eqEnabled` **不在此手动 copy** —— 由 [withDerived] 派生。
            _state.value = withDerived(
                _state.value.copy(
                    eqFreqsHz = freqs,
                    eqLevelsMb = lv,
                ),
            )
        }.onFailure { Log.w(TAG, "eq snapshot parse failed", it) }
    }

    /**
     * 发送多轨自定义命令。
     *
     * ⚠️ 与坑 40 同源：MediaController 异步连接，早期命令会扑空。
     * 连接未就绪时**暂存**，连上后按序重放（与 [pendingLoad] 同一思路）。
     */
    private fun sendMtCommand(name: String, args: Bundle = Bundle.EMPTY) {
        val mc = mediaController
        if (mc == null) {
            Log.i(TAG, "sendMtCommand queued (controller connecting): $name")
            pendingMtCommands += name to args
            return
        }
        // ★必须检查 future：未在白名单（MultiTrackSession.ALL_COMMANDS）里的命令，
        //   media3 会**静默失败** → 表现为“点了没反应、日志也没有”。
        //   实测踩过：新增 CMD_TOGGLE 忘了加白名单，暂停按钮完全无效。
        runCatching {
            val future = mc.sendCustomCommand(MultiTrackSession.cmd(name), args)
            future.addListener(
                {
                    runCatching { future.get() }.onFailure { e ->
                        Log.e(TAG, "sendMtCommand 失败: $name（是否漏入 ALL_COMMANDS？）", e)
                    }
                },
                { runnable -> runnable.run() },
            )
        }.onFailure { Log.e(TAG, "sendCustomCommand 抛异常: $name", it) }
    }

    /** 连接就绪后重放暂存的多轨命令。 */
    private fun flushMtCommands(c: MediaController) {
        if (pendingMtCommands.isEmpty()) return
        val queued = pendingMtCommands.toList()
        pendingMtCommands.clear()
        queued.forEach { (name, args) ->
            Log.i(TAG, "replay mt command: $name")
            c.sendCustomCommand(MultiTrackSession.cmd(name), args)
        }
    }

    /**
     * 载入分离结果的双轨/多轨，进入多轨模式（委托给 Service）。
     *
     * @param stems 每条轨的 (id, 显示名, 文件) —— 顺序即混音顺序
     */
    fun loadMultiTrack(stems: List<Triple<String, String, File>>, startPositionMs: Long = 0L, preservePaused: Boolean = false) {
        if (stems.isEmpty()) return
        // ★★ 2026-11-01：**统一在这里校验文件存在**（所有入口的汇合点：
        //   toggleSeparation / AppShell 的 edge 完成 / 4 轨完成）。
        //
        // ## 为何必须在入口处筛
        // 缓存可能被三种方式清掉：①「清理缓存」按钮；②`Avs3PcmCache.evict` 的 LRU；
        // ③系统清理。**没有一种会通知到这里**，而旧实现直接 `lastStems = stems`，
        // 于是“缓存清了但 lastStems 还在”→ 开关看着能开、实际发不出声。
        // 判据统一放在 [StemAvailability]（可 JVM 单测）。
        val alive = StemAvailability.alive(stems)
        if (alive.size != stems.size) {
            Log.w(
                TAG,
                "loadMultiTrack: ${stems.size - alive.size}/${stems.size} 个 stem 文件不存在 → 拒绝（不完整分轨不能进多轨）",
            )
            lastStems = null
            stemIndex.forget(_state.value.currentUri)
            // ★v0.4.24 / D-2：以前这里只清 lastStems 却继续用残缺的 alive 载入，
            //   下一次 loadMultiTrack 又把 lastStems 写回残缺集合 → 缺轨混音、无提示。
            //   现在整组拒绝 + 明确提示；用户再开开关时按“无结果”重新分离。
            _userMessage.value = getApplication<Application>().getString(
                pub.miku.neuralstem.R.string.sep_partial_stems_missing,
                stems.size - alive.size,
            )
            return
        }
        // ★v0.4.25 / D-5：手动开开关前是暂停态 → 不强制起播（ACTIVE 后补 CMD_PAUSE）。
        //   preservePaused 只有开关路径传 true；未传（edge 自动切/完成直载）保持旧行为。
        pauseAfterNextMulti = preservePaused && !_state.value.playWhenReady
        // ★G-3fix：优先带位置的多轨载入（edge 完成后切文件播放入口）；
        //   seek 在 READY 时消费（prepare 后立即 seek 会被丢弃）。
        if (startPositionMs > 0L) {
            // Service 已按 KEY_START_MS 对齐混音器；静音门面不再做 edge seek，
            // 否则这个位置会残留到下一次单曲 load 的 READY。
            pendingSeekMs = startPositionMs
        }
        // ★R-b：记住本次 stems（供分离开关“关→再开”恢复）；并标记可用。
        lastStems = alive
        // D-1：落一条“本曲上一条成功载入的 stems”索引（冷启动开关恢复用）。
        _state.value.currentUri?.let { stemIndex.remember(it, alive) }
        // ★P2 修复：多轨时转盘外环应显示**原曲波形**（外环=装饰化进度条）。
        //   Service 会给主轨(=session player) setMediaItem → onMediaItemTransition 触发，
        //   默认会把波形重提取为**主轨(vocals)的波形**。故：
        //   ① 先把 session.mode 置为多轨（唯一真源）—— **必须在 sendMtCommand 之前**！
        //      controller 已连接时命令会立即执行，setMediaItem→onMediaItemTransition
        //      可能同步发生；若标志晚设，skip 就会落空（真机实测踩过）。
        //   ② ensureOriginalWaveformForMultiTrack()：原曲波形缺失时从 originalUri 补提取。
        session.syncMode(SessionMode.MultiTrack(stems.first().first, stems.map { it.first }))
        // ★v0.4.24：状态机 mode 已切，UI 镜像立刻派生 —— 否则 CMD_LOAD 的 phase=LOADING
        //   快照可能先到、这一刻 state.isMultiTrack 还是 false（闪一帧原曲）。
        pushDerived()
        ensureOriginalWaveformForMultiTrack()
        // ★F5.1：为各 stem 提取波形（转盘外环叠加显示）
        extractStemWaveforms(stems)
        // 多轨状态经 MediaController.Listener.onExtrasChanged 回传（构建时已注册）
        // ★2026-11-06：**不要**在这里 `mediaController.pause()`。
        //   它是异步标准命令，可能晚于 CMD_LOAD/CMD_PLAY 到达，
        //   把刚被 Service 拉起的门面又暂停 → MediaSession 停在 PAUSED、
        //   UI 按钮显示「播放」而混音器在响。Service 会在 load 时把门面静音并 play。
        val items = JSONArray().apply {
            stems.forEach { (id, label, file) ->
                put(JSONObject().apply {
                    put("id", id); put("label", label); put("uri", Uri.fromFile(file).toString())
                })
            }
        }
        sendMtCommand(
            MultiTrackSession.CMD_LOAD,
            Bundle().apply {
                putString(MultiTrackSession.KEY_ITEMS, items.toString())
                // 通知标题 = 主轨曲目名（取自当前文件名）
                putString(MultiTrackSession.KEY_TITLE, _state.value.fileName)
                // ★对齐起播位置：Service 会对**所有轨**下同一位置
                //   （不能只靠 VM 的 seek —— 那只会 seek 主轨，跟随轨留在 0）
                putLong(MultiTrackSession.KEY_START_MS, startPositionMs.coerceAtLeast(0L))
            },
        )
        // ★2026-11-06：变速变调由 Service 在 CMD_LOAD 时从 lastSpeed/lastPitchRate
        //   交给 StemMixer。这里**不能**再写 mediaController.playbackParameters ——
        //   那是静音门面，会触发 AudioSink 重配（坑 48），且混音器收不到。
        mixEnded = false
        mixEndedHandled = false
        Log.i(TAG, "loadMultiTrack → Service: ${stems.size} stems")
        // ★一致性修复：多轨“已载入 = 有媒体”，否则 UI 会显示“尚未导入音频”而实际在响。
        //   fileName 若为空（如自动化直接载 stems）给一个回退名，避免标题空白。
        _state.value = withDerived(
            _state.value.copy(
                hasMedia = true,
                fileName = _state.value.fileName.ifBlank { "分离结果" },
            ),
        )
        dumpState("loadMT(${stems.size}) 发出")
    }

    /**
     * ★G-3：边分离边播——首段就绪后切到**流式多轨**（stem://vocals / stem://accompaniment）。
     *
     * - 不写文件/不读文件：Service 用 `StemStreamFactory` 从 ring buffer 读。
     * - **位置 carry-over**：载入后 seek 到 [startPositionMs]（= 发起分离时的位置）。
     *
     * @param startPositionMs 切轨后应继续的位置（ms）
     */
    fun loadEdgeMultiTrack(startPositionMs: Long) {
        // 同上：流式多轨也必须同步会话状态机。
        session.syncMode(SessionMode.MultiTrack("vocals", listOf("vocals", "accompaniment")))
        pushDerived()
        ensureOriginalWaveformForMultiTrack()
        // 同上：这里不能 pause 门面（异步命令可能晚到，把 Service 的 play 覆盖掉）。
        val items = JSONArray().apply {
            put(JSONObject().apply { put("id", "vocals"); put("label", "人声"); put("host", "vocals") })
            put(JSONObject().apply { put("id", "accompaniment"); put("label", "伴奏"); put("host", "accompaniment") })
        }
        sendMtCommand(
            MultiTrackSession.CMD_LOAD_STREAM,
            Bundle().apply {
                putString(MultiTrackSession.KEY_ITEMS, items.toString())
                putString(MultiTrackSession.KEY_TITLE, _state.value.fileName)
                // ★对齐起播：carry-over 位置交给 Service 对所有轨统一下发
                putLong(MultiTrackSession.KEY_START_MS, startPositionMs.coerceAtLeast(0L))
            },
        )
        // 变速变调由 Service 在 CMD_LOAD_STREAM 时传给 StemMixer（不写门面，理由同上）。
        mixEnded = false
        mixEndedHandled = false
        // 位置 carry-over 由 Service 按 KEY_START_MS 对齐；门面只保留 UI 位置。
        pendingSeekMs = startPositionMs
        Log.i(TAG, "loadEdgeMultiTrack → Service: streaming stems, seek→${startPositionMs}ms")
        dumpState("loadEdgeMT(seek=${startPositionMs})")
        // playWhenReady=true：多轨下 onPlayWhenReadyChanged 不更新 UI（由主轨驱动），
        // 故这里显式置位，避免按钮停在“播放”。
        _state.value = withDerived(
            _state.value.copy(
                hasMedia = true,
                playWhenReady = true,
                fileName = _state.value.fileName.ifBlank { "分离结果" },
            ),
        )
        updatePlaying(true, PlayingSource.EXPLICIT)
    }

    /**
     * ★P2：多轨状态下保证转盘外环显示**原曲波形/封面**。
     * 原曲波形已存在时不动（避免多余重提取）；否则从 [originalUri] 补提取。
     */
    private fun ensureOriginalWaveformForMultiTrack() {
        val u = originalUri
        if (_state.value.waveform == null && u != null) {
            Log.i(TAG, "P2: 多轨缺原曲波形 → 从 originalUri 补提取: $u")
            waveformExtractor.extractAsync(AudioSource.MediaUri(u))
        }
        if (_state.value.cover == null && u != null) {
            coverExtractor.extractAsync(u)
        }
    }

    /**
     * ★F5.1：为多轨的各 stem 提取波形包络（叠加显示用）。
     * 每个 stem 一个 [WaveformExtractor]（本地 WAV → [AudioSource.WavFile]）；
     * 任一个就绪都更新 `stemWaveforms`；转盘外环据此画多色叠加。
     */
    /** 取消上一次 stem 波形提取及其 collector，避免旧歌/旧多轨继续解码并写回 idx。 */
    private fun cancelStemWaveforms() {
        stemWaveformToken++
        stemExtractors.forEach { it.cancel() }
        stemExtractors = emptyList()
        stemWaveformJobs.forEach { it.cancel() }
        stemWaveformJobs = emptyList()
    }

    private fun extractStemWaveforms(stems: List<Triple<String, String, File>>) {
        cancelStemWaveforms()
        val token = stemWaveformToken
        _stemWaveforms.value = List(stems.size) { null }
        _state.value = _state.value.copy(stemWaveforms = _stemWaveforms.value)
        val jobs = ArrayList<Job>(stems.size)
        stemExtractors = stems.mapIndexed { idx, (_, _, file) ->
            val ex = WaveformExtractor(viewModelScope).apply {
                contextProvider = { getApplication<Application>() }
            }
            // 收集：任一轨就绪即刷新列表（只重绘，不重组——由 DeckView 在 draw 阶段读）
            jobs += viewModelScope.launch {
                ex.waveform.collect { wf ->
                    if (token != stemWaveformToken) return@collect
                    val cur = _stemWaveforms.value.toMutableList()
                    if (idx < cur.size && cur[idx] !== wf) {
                        cur[idx] = wf
                        _stemWaveforms.value = cur
                        _state.value = _state.value.copy(stemWaveforms = cur)
                    }
                }
            }
            ex.extractAsync(AudioSource.WavFile(file))
            ex
        }
        stemWaveformJobs = jobs
    }

    /**
     * 宿主清空 stem 磁盘缓存后调用：旧 File 引用/波形必须立即失效。
     *
     * 正常路径清缓存前已经禁止重新 attach，所以这里不改变当前播放；
     * 只防止关掉开关后再开时拿已删除的文件。
     */
    fun invalidateStemCacheReferences() {
        if (isMultiTrackLoaded) return
        lastStems = null
        stemIndex.forget(_state.value.currentUri)
        cancelStemWaveforms()
        _stemWaveforms.value = emptyList()
        _state.value = _state.value.copy(stemWaveforms = emptyList())
    }

    /**
     * ★诊断探针（2026-11-27）：把多轨/分离相关状态写进 `files/edge_probe.txt`。
     *
     * vivo 会吞 App logcat，这是唯一可靠通道；由关键事件与 `dumpstate` 测试命令调用。
     */
    fun dumpState(tag: String) {
        val s = _state.value
        EdgeProbe.log(
            "VM",
            "$tag mt=${s.isMultiTrack} mtLoaded=$isMultiTrackLoaded tracks=${s.tracks.size} " +
                "mode=${session.mode} hasMedia=${s.hasMedia} pwr=${s.playWhenReady} " +
                "tracksDetail=${s.tracks.joinToString(",") { "${it.id}:v${it.volume}/m${it.muted}/s${it.solo}" }} " +
                "edgePct=${s.separationEdge.edgePercent} starved=${s.separationEdge.edgeStarved} " +
                "edgeStart=${s.separationEdge.edgeStartMs} sepFrac=${s.separationEdge.edgeSeparatedFraction} " +
                "file=${s.fileName}",
        )
    }

    /**
     * ★U3/★R-b：切换“分离开关”。
     * - on=true：若已有分离结果（[lastStems]）→ **`loadMultiTrack` 恢复多轨**
     *   （不再要求“当前正载入多轨”，修复“关掉后必须重跑分离”的 bug）；
     *   没有结果 → 返回 false（宿主需先分离）。
     * - on=false：退多轨 + 重载原曲（**保留** [lastStems]，可再开）。
     *
     * @return true = 已处理；false = 宿主需先分离
     */
    fun toggleSeparation(on: Boolean): Boolean {
        dumpState("toggleSep($on) 入口")
        if (on) {
            var stems = lastStems
            if (stems.isNullOrEmpty()) {
                // D-1：内存里没有（冷启动 / 进程被杀）→ 查磁盘索引，lookup 会校验文件仍在。
                stems = stemIndex.lookup(_state.value.currentUri)
                if (stems != null) {
                    lastStems = stems
                    Log.i(TAG, "toggleSeparation(true): 磁盘索引恢复 ${stems.size} stems")
                }
            }
            if (stems.isNullOrEmpty()) {
                Log.i(TAG, "toggleSeparation(true): 无分离结果 → 需先分离")
                return false
            }
            // ★★ 2026-11-01：必须校验文件**还在磁盘上**。
            //
            // ## 为何不能只信 lastStems 非空（用户实报）
            // `lastStems` 是**内存里的 File 引用**，而分离缓存的清理
            // 只删磁盘目录、**不通知 VM** → 清完缓存后 lastStems 仍非空：
            //   开关放行 → loadMultiTrack → 文件不存在 → 无声音，
            //   但 UI 已经显示「分离 · 多轨」—— 看着就是“清了缓存开关还能开”。
            //
            // 也不能靠“清缓存时通知”：缓存还可能被 LRU 淘汰（Avs3PcmCache.evict）、
            // 或被系统清理。**在使用处校验才是唯一可靠的点**，判据统一放在
            // [StemAvailability]（可 JVM 单测）。
            val alive = StemAvailability.alive(stems)
            if (alive.size != stems.size) {
                Log.w(
                    TAG,
                    "toggleSeparation(true): ${stems.size - alive.size}/${stems.size} 个 stem 已不存在" +
                        "（缓存被清理？）→ 作废分离结果",
                )
                lastStems = null
                stemIndex.forget(_state.value.currentUri)
                _userMessage.value = getApplication<Application>().getString(
                    pub.miku.neuralstem.R.string.sep_partial_stems_missing,
                    stems.size - alive.size,
                )
                return false
            }

            // ★R-b：已有结果 → 直接恢复多轨（不必重跑分离）
            //
            // ★G-3fix（用户实报）：必须带上**当前位置**。loadMultiTrack 会给主轨换
            //   MediaItem（mp3 → vocals stem）→ 从 0 开始 → 进度条跳回 0。
            val resumeMs = currentMixPositionMs()
            val wasPlaying = _state.value.playWhenReady
            Log.i(TAG, "toggleSeparation(true): 用 lastStems(${alive.size}) 恢复多轨 @${resumeMs}ms (wasPlaying=$wasPlaying)")
            loadMultiTrack(stems, startPositionMs = resumeMs, preservePaused = true)
            // D-5：暂停态开开关不再强制 play（ACTIVE 快照会补 CMD_PAUSE）。
            if (wasPlaying) mediaController?.play()
            return true
        } else {
            // 回原曲：退出多轨 → 重载原曲（单曲）；**保留 lastStems**
            //
            // ★v0.4.24：EDGE 任务的取消只由 Domain 负责——AppShell 的开关 off 会先
            //   separationDomain.cancel() 再 detach。这里不再直接 repo.cancel()
            //   （那会绕过 Domain 的单写者，J1）。VM 不再引用分离仓库。
            // ★G-3fix（用户实报）：必须捕获多轨时的当前位置再重载原曲，否则从头开播。
            //   捕获 + 重载已收敛到 [exitMultiTrack]（「退出多轨」按钮/命令共用同一语义）。
            Log.i(TAG, "toggleSeparation(false): 回原曲")
            exitMultiTrack()
        }
        return true
    }

    /** 清除多轨位置镜像（退出多轨 / 清空当前曲时调）。 */
    private fun clearMixMirror() {
        mixPosMs = 0L
        mixDurationMs = 0L
        mixPosAtClock = 0L
        mixEnded = false
        mixEndedHandled = false
    }

    /**
     * ★2026-11-10（B2）：当前真实播放位置。
     *
     * 多轨用 mixer 位置 + 单调时钟外推（[MixClock]）；单轨/无 mixer 样本时用门面。
     * 退出多轨/重开必须用它——门面是 1× 静音时钟，1.4× 下会越差越多。
     */
    private fun currentMixPositionMs(): Long {
        val p = mediaController
        val facade = runCatching { p?.currentPosition ?: 0L }.getOrDefault(0L)
        if (!isMultiTrackLoaded || mixPosAtClock <= 0L) return facade
        val dur = mixDurationMs.takeIf { it > 0L } ?: (p?.duration ?: 0L)
        val pos = MixClock.positionMs(
            baseMs = mixPosMs,
            atRealtimeMs = mixPosAtClock,
            nowRealtimeMs = android.os.SystemClock.elapsedRealtime(),
            speed = _state.value.speed,
            playing = _state.value.isPlaying,
            durationMs = dur,
        )
        Log.i(
            TAG,
            "B2 position: mix=${mixPosMs}@${mixPosAtClock} " +
                "speed=${_state.value.speed} playing=${_state.value.isPlaying} " +
                "facade=$facade → $pos",
        )
        return pos
    }

    /**
     * 退出多轨（用户语义）：关跟随轨后**回到原曲**并从当前位置继续播。
     *
     * ★「退出多轨」按钮 / `exitsmt` 命令与「分离开关关」是同一语义：
     *   只发 `CMD_EXIT` 会让主轨 mediaItem 停留在当前 stem（听感 = 某一轨独响），
     *   必须重载 [originalUri]（保留 [lastStems]，开关再开可恢复）。
     */
    fun exitMultiTrack() {
        if (!_state.value.isMultiTrack) return   // 幂等：非多轨时点「退出多轨」/发 exitsmt 不做任何事
        val facadeMs = runCatching { mediaController?.currentPosition ?: 0L }.getOrDefault(0L)
        val resumeMs = currentMixPositionMs()
        bareExitMultiTrack()
        val u = originalUri
        val p = mediaController
        Log.i(
            TAG,
            "exitMultiTrack: 回原曲 @${resumeMs}ms " +
                "(facade=$facadeMs originalUri=${u ?: "无"})",
        )
        if (u != null && p != null) {
            runCatching {
                doLoad(p, u, originalName, resetStems = false, startPositionMs = resumeMs)
            }
        }
    }

    /**
     * **只**退出多轨：发 `CMD_EXIT` + 清本地多轨态，**不重载原曲**。
     *
     * 供两处调用：
     * - [exitMultiTrack]：在其后重载原曲；
     * - 状态机 [SessionStateMachine.Effects.closeFollowers]（`session.beforeSetQueue()`）：
     *   换曲路径会由 `doLoad` 自己 setMediaItem，此处重载会递归。
     */
    private fun bareExitMultiTrack() {
        sendMtCommand(MultiTrackSession.CMD_EXIT)
        clearMixMirror()
        // ★闸门：退出多轨/回原曲 → 播放侧不再受闸门管（原曲是文件，不是 stem）。
        gatePausedPlayer = false
        userPausedDuringEdge = false
        // ★3b：状态机同步回单轨（无副作用）——`isMultiTrack` 由 [withDerived] 派生，
        //   不再手动 copy（原写法：状态机仍停在 MultiTrack，仅 UI 布尔变了 → 双源分叉）。
        session.syncMode(SessionMode.Single)
        cancelStemWaveforms()
        _stemWaveforms.value = emptyList()
        pinnedPcm?.let { old ->
            pinnedPcm = null
            viewModelScope.launch { runCatching { PcmStoreProvider.get(getApplication()).unpin(old) } }
        }
        _state.value = withDerived(
            _state.value.copy(
                tracks = emptyList(),
                stemWaveforms = emptyList(),
                durationMs = mediaController?.duration?.coerceAtLeast(0L) ?: 0L,
            ),
        )
    }

    /**
     * ★R4：清空当前播放（当前歌单被清空时调）。
     *
     * 停播 + 清 mediaItem + 重置为“尚未导入音频”的初态；并清空原曲记忆
     * （[originalUri]/[originalName]）以防分离开关“回原曲”回一个已不存在的曲。
     */
    fun clearCurrent() {
        // 若在多轨，先退回单轨（关跟随轨）
        if (_state.value.isMultiTrack) {
            sendMtCommand(MultiTrackSession.CMD_EXIT)
            clearMixMirror()
        }
        // ★3b：状态机同步回单轨（clearCurrent 后必为单轨）。
        session.syncMode(SessionMode.Single)
        val p = mediaController
        p?.stop()
        p?.clearMediaItems()
        // ★清空当前曲/歌单：队列与 currentListId 必须一起清，否则 next 会播已删除曲，
        //   且进度轮询会把旧队列 uri 的进度写成 0，覆盖该歌单的续播点。
        currentListId = null
        lastSavedUri = null
        lastSavedAtMs = 0L
        session.clearQueue()
        originalUri = null
        originalName = ""
        lastStems = null
        // ★B3：清空当前曲/歌单 → 旧 edge 会话必须停，分离目标也要清；
        //   否则 AppShell 仍可能把旧会话当“属于当前曲”自动切回多轨。
        separationTargetUri = null
        // v0.4.23：先经 Domain 的 cancel 转移（Stopping → JobStopped）。只调 repo.cancel()
        //   的话 Domain job 会停在 Running —— 清空后分离页一直显示「分离中 0%」。
        separationDomain.cancel()
        runCatching { edgeSession.abort() }
        cancelStemWaveforms()
        _stemWaveforms.value = emptyList()
        // ★3b：`isMultiTrack` 由 [withDerived] 派生（不再手动 copy）。
        _state.value = withDerived(
            _state.value.copy(
                fileName = "",
                hasMedia = false,
                playWhenReady = false,
                isReady = false,
                durationMs = 0L,
                tracks = emptyList(),
                stemWaveforms = emptyList(),
                currentUri = null,
                waveform = null,
                cover = null,
            ),
        )
        updatePlaying(false, PlayingSource.EXPLICIT)
        _progress.value = Progress(0L, 0L)
        _anchor.value = null
        lastShownMs = -1L
        pendingSeekMs = null
        Log.i(TAG, "clearCurrent: 当前播放已清空")
    }

    /** F4.2 设某轨音量 */
    fun setTrackVolume(trackId: String, volume: Float) {
        sendMtCommand(
            MultiTrackSession.CMD_SET_VOLUME,
            Bundle().apply {
                putString(MultiTrackSession.KEY_TRACK_ID, trackId)
                putFloat(MultiTrackSession.KEY_VOLUME, volume)
            },
        )
    }

    /** F4.3 静音切换 */
    fun toggleMute(trackId: String) {
        sendMtCommand(
            MultiTrackSession.CMD_TOGGLE_MUTE,
            Bundle().apply { putString(MultiTrackSession.KEY_TRACK_ID, trackId) },
        )
    }

    /** F4.3 独奏切换（再次点击取消） */
    fun toggleSolo(trackId: String) {
        sendMtCommand(
            MultiTrackSession.CMD_TOGGLE_SOLO,
            Bundle().apply { putString(MultiTrackSession.KEY_TRACK_ID, trackId) },
        )
    }

    // ---------------- Task 3:变速变调(guide F2.x) ----------------

    /**
     * F2.1/F2.3:设速度,0.5–2.0x,播放中实时生效。
     * 只改 speed,音高保持(变速不变调)。
     *
     * Task 4.4:多轨模式下改经 [MultiTrackController] 下发,**全轨联动**(F4.4)。
     */
    fun setSpeed(speed: Float) {
        // ★Step5：夹紧到设置项 X 派生的范围 [1/X, X]（UI 已限制，此为防御层）。
        val lo = settingsRepo.speedSliderMin
        val hi = settingsRepo.speedSliderMax
        val s = if (speed.isFinite()) speed.coerceIn(lo, hi) else 1f
        applyPlaybackParameters(speed = s)
        _state.value = _state.value.copy(speed = s)
        Log.i(TAG, "setSpeed: $s (range [$lo, $hi])")
    }

    /**
     * F2.2/F2.3:设音高,±12 半音,播放中实时生效。
     * 只改 pitch,速度保持(变调不变速)。
     *
     * Task 4.4:多轨模式下全轨联动(F4.4)。
     */
    fun setPitchSemitones(semitones: Float) {
        val st = semitones.coerceIn(MIN_PITCH_SEMITONES, MAX_PITCH_SEMITONES)
        applyPlaybackParameters(pitchSemitones = st)
        _state.value = _state.value.copy(pitchSemitones = st)
        Log.i(TAG, "setPitchSemitones: $st (rate=${semitonesToRate(st)})")
    }

    /**
     * 统一下发变速变调:单轨给 session player,多轨给 controller(全轨同步)。
     * 两个入参为 null 时沿用当前值。
     */
    private fun applyPlaybackParameters(speed: Float? = null, pitchSemitones: Float? = null) {
        val cur = _state.value
        val s = speed ?: cur.speed
        val st = pitchSemitones ?: cur.pitchSemitones
        val params = PlaybackParameters(s, semitonesToRate(st))
        // ★★防抖（bug C）：短时间多次改参会让 DefaultAudioSink 频繁重配底层 AudioTrack
        //   （Sonic 改变输出采样率 → 重建）→ 撞上过渡中间态 → StuckPlayerDetector 判卡死。
        //   现象：拖速度/音调滑块 → 毫秒内几十次改参 → 不动、没声、ERROR_CODE_TIMEOUT。
        //   故：只保留「最后一次」请求，等待静默期后再下发。
        pendingParams = params
        paramDebounceJob?.cancel()
        paramDebounceJob = viewModelScope.launch {
            delay(PARAM_DEBOUNCE_MS)
            val p = pendingParams ?: return@launch
            pendingParams = null
            if (isMultiTrackLoaded) {
                // ★2026-11-06：多轨只发命令给 StemMixer，**不碰门面 ExoPlayer**
                //   （写门面会触发它的 AudioSink 重配 = 坑 48，且混音器收不到）。
                sendMtCommand(
                    MultiTrackSession.CMD_SET_SPEED_PITCH,
                    Bundle().apply {
                        putFloat(MultiTrackSession.KEY_SPEED, p.speed)
                        putFloat(MultiTrackSession.KEY_PITCH_RATE, p.pitch)
                    },
                )
                Log.i(TAG, "applyPlaybackParameters(多轨): speed=${p.speed} pitchRate=${p.pitch}")
                return@launch
            }
            // 下发前再校验：仅当与 player 当前值确有差异才下发（避免无谓重配）
            val ctrl = mediaController ?: return@launch
            if (ctrl.playbackParameters == p) return@launch
            Log.i(TAG, "applyPlaybackParameters（防抖后）: speed=${p.speed} pitch=${p.pitch}")
            ctrl.playbackParameters = p
        }
    }

    /** 一键回到 1.0x / 0 半音 */
    fun resetSpeedPitch() {
        _state.value = _state.value.copy(speed = 1f, pitchSemitones = 0f)
        // ★走统一下发（多轨走 CMD，单轨写 player）——不要直接写 mediaController，
        //   否则多轨下只会改门面（坑 48 + 混音器收不到）。
        applyPlaybackParameters(speed = 1f, pitchSemitones = 0f)
        Log.i(TAG, "resetSpeedPitch")
    }

    // ---------------- M2-D / M3-P3:EQ(多段均衡，控制权在 Service) ----------------

    // M3-P3：EQ 已**搬进 PlaybackService**（多轨 player 在那里，能拿到会话）。
    // VM 不再持 EqController —— 控制经自定义命令下发，状态从快照读。

    /** EQ 开关（下发到 Service）。
     *  ★Step7：**首次开启**且当前曲线全零（用户未调过）时，先下发默认微笑曲线（低+3/高+3）。 */
    fun setEqEnabled(on: Boolean) {
        if (on && _state.value.eqLevelsMb.all { it == 0.toShort() }) {
            sendMtCommand(MultiTrackSession.CMD_APPLY_EQ_DEFAULT_CURVE)
            Log.i(TAG, "setEqEnabled(true): 曲线全零 → 先应用默认微笑曲线")
        }
        sendMtCommand(
            MultiTrackSession.CMD_SET_EQ_ENABLED,
            Bundle().apply { putBoolean(MultiTrackSession.KEY_EQ_ENABLED, on) },
        )
        // 乐观更新（快照回来后会被校正）；同时同步状态机。
        // ★3b：`eqEnabled` 由 [withDerived] 从状态机派生（不再手动 copy）。
        session.syncEq(_state.value.eqAvailable, on)
        pushDerived()
        Log.i(TAG, "setEqEnabled → Service: $on")
    }

    fun toggleEq() = setEqEnabled(!_state.value.eqEnabled)

    /** 设某段增益(mB)。 */
    fun setEqBandLevel(band: Int, levelMb: Short) {
        sendMtCommand(
            MultiTrackSession.CMD_SET_EQ_BAND,
            Bundle().apply {
                putInt(MultiTrackSession.KEY_EQ_BAND, band)
                putShort(MultiTrackSession.KEY_EQ_LEVEL_MB, levelMb)
            },
        )
    }

    /** 全部置零。 */
    fun resetEq() {
        sendMtCommand(MultiTrackSession.CMD_RESET_EQ)
    }

    /**
     * Spike/自动化专用：让 Service 应用测试曲线（低+6 / 中-6 / 高+6 dB）并开启。
     * 返回字符串仅用于日志（真实数据在 Service 日志与快照里）。
     */
    fun applyEqTestCurve(): String {
        sendMtCommand(MultiTrackSession.CMD_APPLY_EQ_TEST_CURVE)
        return "EQ test curve 已下发到 Service"
    }

    /** EQ 摘要（本地已知部分；真实数据以 Service 日志为准）。 */
    fun eqSummary(): String =
        "enabled=${_state.value.eqEnabled} available=${_state.value.eqAvailable} (Service 侧)"

    /** M4/S1 诊断：让 Service 打印每条轨的 currentPosition（验证多轨 seek 后对齐）。 */
    fun debugPositions() {
        sendMtCommand(MultiTrackSession.CMD_DEBUG_POS)
    }

    /**
     * Activity onDestroy 调用。
     *
     * V2(N4):不断开与 [PlaybackService] 的连接,也不 release 播放器 ——
     * 播放器生命周期归 Service。仅断开本 VM 的 MediaController 引用,
     * 让 Activity 重建后再连(见 [connectToService])。
     */
    fun release() {
        connection?.release()
        connection = null
        mediaController = null
    }

    companion object {
        private const val TAG = "PlayerVm"

        /**
         * ★⑧：**纯逻辑**——从歌单列表选冷启动续播目标（无副作用 → 可 JVM 单测）。
         *
         * 规则：
         * 1. 优先**默认歌单**（冷启动时选中态 = 默认歌单）；
         * 2. 默认歌单无 lastPlayed → 扫**其它**歌单，取第一个有 lastPlayed 的；
         * 3. `lastPlayedUri` 在曲目里能定位 → 用它作 index；找不到 → 0；
         * 4. 无任何 lastPlayed / 歌单空 → null。
         *
         * @param lists 全部歌单（[PlaylistStore.Playlist]）
         * @param defaultListId 默认歌单 id
         */
        internal fun pickRestoreTarget(
            lists: List<PlaylistStore.Playlist>,
            defaultListId: String,
        ): RestoreTarget? {
            if (lists.isEmpty()) return null
            val ordered = lists.sortedByDescending { it.id == defaultListId }   // 默认歌单优先
            val pick = ordered.firstOrNull { !it.lastPlayedUri.isNullOrBlank() && it.tracks.isNotEmpty() }
                ?: return null
            val idx = pick.lastPlayedUri
                ?.let { u -> pick.tracks.indexOfFirst { it.uri == u } }
                ?.takeIf { it >= 0 } ?: 0
            val pos = pick.lastPositionMs.coerceAtLeast(0L)
            return RestoreTarget(
                listId = pick.id,
                index = idx,
                positionMs = pos,
                title = pick.tracks[idx].title,
                tracks = pick.tracks.map { Uri.parse(it.uri) to it.title },
            )
        }

        /** ★防抖窗口（ms）：变速变调只保留最后一次下发（见 [applyPlaybackParameters]）。 */
        private const val PARAM_DEBOUNCE_MS = 150L

        /** ★R4：进度轮询间隔（ms）。 */
        private const val PROGRESS_POLL_MS = 100L

        /** ★T-5：进度记忆落库节流间隔（ms）——避免每次轮询都写盘。 */
        private const val PROGRESS_SAVE_INTERVAL_MS = 4000L

        /** ★R4：seek 锁定容忍（ms）。 */
        private const val SEEK_LOCK_TOLERANCE_MS = 300L

        /** ★R4：进度单调化容忍（ms）——仅压制小于此值的回退抖动，大回退必接受。 */
        private const val MONOTONIC_TOLERANCE_MS = 1_000L

        /** ★R4：锚点漂移阈值（ms）——超过则（连续两次后）重锚。 */
        private const val ANCHOR_DRIFT_TOLERANCE_MS = 1_800L

        /** ★bug C 傅底：致命播放错误自动重建 pipeline 的最大次数。 */
        private const val MAX_AUDIO_SINK_RECOVERIES = 3

        /** F2.1 速度范围 */
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 2.0f

        /** F2.2 音高范围(半音) */
        const val MIN_PITCH_SEMITONES = -12f
        const val MAX_PITCH_SEMITONES = 12f

        /** 半音 → 线性倍率:Sonic 的 pitch 单位是倍率,2^(n/12)。伴 public 供单测 */
        fun semitonesToRate(semitones: Float): Float =
            Math.pow(2.0, semitones / 12.0).toFloat()

        /** 纯函数:毫秒 → m:ss,供 UI 与单测共用 */
        fun formatTime(ms: Long): String {
            val totalSec = ms / 1000
            return "%d:%02d".format(totalSec / 60, totalSec % 60)
        }
    }
}

/** ★Step3：设置层的 [SettingsRepository.RepeatMode] → media3 [Player.repeatMode]。
 *
 * ★T-4 修复：**LOOP_ALL 也映射 REPEAT_MODE_OFF**。
 * 原因：player 每次只持 1 首 media item（队列在应用层 SessionState）。若传 `REPEAT_MODE_ALL`，
 * player 会把“单曲”视为全部而**无限循环** → **永不 `STATE_ENDED`** → 应用层的
 * `playNext`/`autoAdvanceOnEnded` 的“到尾绕回”**永不触发**（真机实测：LOOP_ALL 卡死在首曲）。
 * 队列循环应由应用层负责：player 播完发 `STATE_ENDED` → `playNext()` 到尾部
 * 且 mode==LOOP_ALL 时 `wrapQueueToStart()` 绕回。故 LOOP_ALL 与 SEQUENTIAL 都传 OFF。
 */
private fun SettingsRepository.RepeatMode.toPlayerRepeatMode(): Int = when (this) {
    SettingsRepository.RepeatMode.SEQUENTIAL -> Player.REPEAT_MODE_OFF
    SettingsRepository.RepeatMode.LOOP_ALL -> Player.REPEAT_MODE_OFF
    SettingsRepository.RepeatMode.LOOP_ONE -> Player.REPEAT_MODE_ONE
}
