package pub.miku.neuralstem.spike.state

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import pub.miku.neuralstem.R
import pub.miku.neuralstem.spike.EdgeSeparationSession
import pub.miku.neuralstem.spike.SeparationRepository
import pub.miku.neuralstem.spike.SherpaSourceSeparation
import java.io.File

private const val DECODE_TIMEOUT_MS = 30_000L
private const val LOAD_TIMEOUT_MS = 8_000L
private const val SEPARATION_STALL_MS = 120_000L

/** 分离 UI 的派生视图；PlayerState/SeparationScreen 不再各自存这些字段。 */
data class SeparationEdgeUi(
    val separationOn: Boolean = false,
    val edgePercent: Int? = null,
    val edgeSeparatedFraction: Float? = null,
    val edgeStarved: Boolean = false,
    val edgeBeforeStart: Boolean = false,
    val edgeStartMs: Long = 0L,
    val backfillPercent: Int? = null,
    val pendingBackfillMs: Long = 0L,
)

/**
 * Android 侧的分离领域适配层（M3a）。
 *
 * - 持有 [SeparationController]；UI/VM 通过它发事件；
 * - Effect 转发到旧 [SeparationRepository]（引擎）与 [SeparationPlayerBridge]（播放侧）；
 * - 旧 repo/EdgeSession 的回调翻译成 Domain 事件；
 * - 旧 UI 尚未切换前，本类只做“影子真源”，不改现有行为。
 */
/** 取消 watchdog 是否应对这个 job 补发 JobStopped。 */
internal fun shouldForceCancelWatchdog(
    eventJobId: Long,
    currentJobId: Long?,
    currentIsStopping: Boolean,
): Boolean = currentIsStopping && currentJobId == eventJobId

class SeparationDomain private constructor(private val app: Application) {

    interface PlayerBridge {
        /** 真正把 stems 载入播放器；返回 false = 立即失败。 */
        fun loadStems(jobId: Long, files: List<File>): Boolean

        /** 退出多轨/解除 attachment。 */
        fun detachStems()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repo = SeparationRepository.get(app)
    private val edge = EdgeSeparationSession.get()

    private val controller = SeparationController(
        scope = scope,
        initial = SeparationSnapshot(),
    ) { effect -> execute(effect) }

    val snapshot: StateFlow<SeparationSnapshot> = controller.snapshot

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val notices: SharedFlow<String> = _notices

    private val _edgeUi = MutableStateFlow(SeparationEdgeUi())
    val edgeUi: StateFlow<SeparationEdgeUi> = _edgeUi

    @Volatile
    private var playerBridge: PlayerBridge? = null

    /** 自动切轨是否由 Domain 接管；AppShell 的旧 effect 据此走 fallback。 */
    @Volatile
    var autoSwitchEnabled: Boolean = false
        private set

    private var activeJobId: Long? = null
    private var activeSourcePath: String? = null
    private var sourceReady = false

    /** P1-8：只有一个 watchdog 定时器；按当前 job/operation 复核后再发事件。 */
    private var timeoutJob: kotlinx.coroutines.Job? = null

    init {
        scope.launch {
            repo.state.collect { onRepoState(it) }
        }
        scope.launch {
            while (isActive) {
                delay(200L)
                tickEdge()
                publishEdgeUi()
            }
        }
    }

    fun setPlayerBridge(bridge: PlayerBridge?) {
        playerBridge = bridge
        autoSwitchEnabled = bridge != null
    }

    // ==================== Public events ====================

    fun start(request: StartRequest): Boolean {
        val current = controller.snapshot.value.currentTrackKey
        if (!SeparationGuards.requestMatchesCurrent(request, current)) {
            _notices.tryEmit(app.getString(R.string.sep_err_track_changed))
            return false
        }
        // ★P0 #2：不能在这里清 activeJobId。若 reducer 把“运行中再 Start”转成
        // Stopping + CancelJob，旧仓库随后发出的 Cancelled/JobStopped 会被
        // onRepoState() 的 `activeJobId ?: return` 丢弃，Stopping 永久卡住。
        // activeJobId 由 StartDecode 设为新 job，旧 job 的 JobStopped 负责清场。
        sourceReady = false
        controller.start(request)
        return true
    }

    fun cancel(jobId: Long? = null) {
        controller.cancel(jobId)
    }

    fun attach(jobId: Long? = null) {
        controller.attach(jobId)
    }

    /** 当前 snapshot 是否真的具备可 attach 的终态结果。 */
    fun canAttach(jobId: Long? = null): Boolean {
        val s = controller.snapshot.value
        val job = s.job ?: return false
        if (!job.isTerminal) return false
        if (job.lifecycle is Lifecycle.Failed) return false
        if (job.operation is Operation.LoadingStems) return false
        if (jobId != null && jobId != job.jobId) return false
        // ★v0.4.17：用与其它守卫一致的判据（job 的 uri 为空 = 旧/自动入口，放行）。
        //   全等比较会在「start 时 currentTrackKey 还没到」的情况下永久为 false。
        if (!SeparationGuards.jobMatchesCurrent(s.currentTrackKey, job.trackKey)) return false
        if (job.files == null) return false
        val loaded = s.attachment as? AttachmentState.Loaded
        if (loaded != null && loaded.jobId == job.jobId) return false
        return true
    }

    /**
     * ★v0.4.20：完成结果是否属于当前曲（供播放侧在"自动切轨"前判定）。
     *
     * 旧判据 `PlayerViewModel.separationMatchesCurrent()` 依赖 UI 在**点分离时**记下的
     * target uri；自动路径（开关 → 跳分离页 → autoStart）在进程重启后没有这份记录，
     * 于是完成事件被当成"已切歌"丢弃 —— 真机表现就是"分离完成、开关还是原曲"。
     * 这里改用 Domain 自己的 job + 同一套守卫（job 的 uri 为空也放行）。
     */
    fun resultBelongsToCurrent(): Boolean {
        val s = controller.snapshot.value
        val job = s.job ?: return false
        if (job.files == null) return false
        if (job.lifecycle is Lifecycle.Failed) return false
        return SeparationGuards.jobMatchesCurrent(s.currentTrackKey, job.trackKey)
    }

    /** 返回 false = snapshot 里没有可 attach 的结果，宿主可走兼容旧路径。 */
    fun tryAttach(jobId: Long? = null): Boolean {
        if (!canAttach(jobId)) return false
        return controller.attach(jobId)
    }

    /**
     * v0.4.24 Phase 3：Service 已确认 `phase=ACTIVE`（播放器真的载入了 stems）后，
     * 由 PlayerViewModel.applyTracksSnapshot 调用，把事实回报成 Domain.StemsLoaded。
     * （reducer 会核对文件组与当前 job.files 一致，过期/换 job 的确认会被忽略。）
     */
    /** v0.4.24 Phase 3：宿主已发起 loadMultiTrack（未确认）→ 拦掉 EDGE 的重复 LoadStems。 */
    fun onPlaybackStemsLoadRequested() {
        val job = controller.snapshot.value.job ?: return
        controller.send(SeparationEvent.External.PlaybackStemsLoadRequested(job.jobId))
    }

    fun onExternalPlaybackStemsLoaded(files: List<File>) {
        if (files.isEmpty()) return
        val snap = controller.snapshot.value
        val job = snap.job
        Log.i(TAG, "confirm playback stems: files=${files.size} job=${job?.jobId}")
        if (job != null) {
            controller.send(
                SeparationEvent.Domain.StemsLoaded(
                    jobId = job.jobId,
                    files = StemFiles(files.map { it.absolutePath }),
                ),
            )
        } else {
            // D-1 磁盘索引恢复（冷启动后 Domain 没有 job）——使用兼容的“播放事实”事件。
            val trackKey = snap.currentTrackKey ?: return
            controller.send(
                SeparationEvent.External.PlaybackStemsLoaded(
                    trackKey = trackKey,
                    jobId = null,
                    files = StemFiles(files.map { it.absolutePath }),
                ),
            )
        }
    }

    fun detach() {
        controller.detach()
    }

    fun backfill() {
        controller.send(SeparationEvent.User.BackfillNow)
    }

    fun export() {
        controller.send(SeparationEvent.User.Export)
    }

    fun clearCache() {
        controller.send(SeparationEvent.User.ClearCache)
    }

    /** 宿主已完成磁盘删除后调用，让 Domain 失效旧结果引用。 */
    fun onStemsCacheCleared() {
        controller.send(SeparationEvent.External.StemsCacheCleared)
    }

    fun onTrackChanged(trackKey: TrackKey?) {
        if (trackKey == null) return
        controller.send(SeparationEvent.External.TrackChanged(trackKey))
    }

    fun onPlaybackEnded() {
        controller.send(SeparationEvent.External.PlaybackEnded)
    }

    fun onPlaybackServiceLost() {
        controller.send(SeparationEvent.External.ServiceLost(ServiceKind.PLAYBACK))
    }

    fun onSeparationServiceLost() {
        controller.send(SeparationEvent.External.ServiceLost(ServiceKind.SEPARATION))
    }

    fun onProcessRestored() {
        controller.send(SeparationEvent.External.ProcessRestored)
    }

    // ==================== Effects ====================

    private fun execute(effect: SeparationEffect) {
        when (effect) {
            is SeparationEffect.StartDecode -> startEngine(effect)
            is SeparationEffect.StartSeparation -> Unit // repo.start 已负责真正启动
            is SeparationEffect.CancelJob -> {
                val jobId = effect.jobId
                repo.cancel()
                // ★P0 #2：仓库已空闲/取消回调丢失时，reducer 会永远停在 Stopping。
                // 2s 后若仍是同一个 Stopping job，补发 JobStopped；重复事件由 reducer 忽略。
                scope.launch {
                    delay(CANCEL_WATCHDOG_MS)
                    val job = controller.snapshot.value.job
                    if (shouldForceCancelWatchdog(jobId, job?.jobId, job?.lifecycle is Lifecycle.Stopping)) {
                        Log.w(TAG, "cancel watchdog: job=$jobId still Stopping → force JobStopped")
                        sendDomain(SeparationEvent.Domain.JobStopped(jobId))
                    }
                }
            }
            is SeparationEffect.LoadStems -> loadStems(effect)
            is SeparationEffect.DetachStems -> playerBridge?.detachStems()
            is SeparationEffect.Export -> _notices.tryEmit(app.getString(R.string.sep_err_export_on_page))
            SeparationEffect.ClearCache -> {
                val n = repo.clearCache()
                _notices.tryEmit(if (n >= 0) app.getString(R.string.sep_cache_cleared, n) else "分离进行中，暂不能清缓存")
            }
            is SeparationEffect.StopForeground -> Unit // SeparationService 自己观察终态后 stopSelf
            is SeparationEffect.Notify -> _notices.tryEmit(
                effect.messageRes?.let { app.getString(it) } ?: effect.text.orEmpty(),
            )
        }
    }

    /**
     * P1-8：生产代码必须真的发送 OperationTimeout，否则 Preparing/LoadingStems
     * 会永久停在 busy。定时器只发事件，状态迁移仍由 reducer 决定。
     */
    private fun armTimeout(jobId: Long, kind: OperationKind, delayMs: Long) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(delayMs)
            val job = controller.snapshot.value.job
            if (job?.jobId != jobId) return@launch
            if (operationKindOf(job.operation) != kind) return@launch
            Log.w(TAG, "operation timeout job=$jobId kind=$kind")
            controller.send(SeparationEvent.Timeout.OperationTimeout(jobId, kind))
        }
    }

    private fun operationKindOf(op: Operation?): OperationKind? = when (op) {
        is Operation.Decoding -> OperationKind.DECODING
        is Operation.Separating -> OperationKind.SEPARATING
        is Operation.Backfilling -> OperationKind.BACKFILLING
        is Operation.LoadingStems -> OperationKind.LOADING_STEMS
        is Operation.Cancelling -> OperationKind.CANCELLING
        null -> null
    }

    private fun startEngine(effect: SeparationEffect.StartDecode) {
        activeJobId = effect.jobId
        activeSourcePath = effect.request.sourcePath
        sourceReady = false
        val request = effect.request
        val file = request.sourcePath?.let(::File)
        if (file == null) {
            sendDomain(SeparationEvent.Domain.JobFailed(effect.jobId, app.getString(R.string.sep_err_missing_input)))
            return
        }
        try {
            when (request.backend) {
                SeparationBackend.EDGE ->
                    repo.startEdge(file, request.fromPositionMs)
                SeparationBackend.SPLEETER4 ->
                    repo.start4(file)
                SeparationBackend.DEMUCS ->
                    repo.startDemucs(file)
                SeparationBackend.SHERPA_2STEM ->
                    repo.start(
                        source = file,
                        engine = if (request.engineMode >= 0) request.engineMode
                        else SherpaSourceSeparation.MODE_SPLEETER,
                        uvrModelName = request.uvrModelName ?: "UVR-MDX-NET-Voc_Ft.onnx",
                        chunkOverrideFrames = request.chunkOverrideFrames,
                    )
            }
            armTimeout(effect.jobId, OperationKind.DECODING, DECODE_TIMEOUT_MS)
            Log.i(TAG, "startEngine job=${effect.jobId} backend=${request.backend}")
        } catch (t: Throwable) {
            Log.e(TAG, "startEngine failed", t)
            sendDomain(SeparationEvent.Domain.JobFailed(effect.jobId, app.getString(R.string.sep_err_start_failed, t.message)))
        }
    }

    private fun loadStems(effect: SeparationEffect.LoadStems) {
        val bridge = playerBridge
        if (bridge == null) {
            sendDomain(SeparationEvent.Domain.StemsLoadFailed(effect.jobId, app.getString(R.string.sep_err_player_not_ready)))
            return
        }
        val files = effect.files.paths.map(::File).filter { it.exists() }
        if (files.size != effect.files.paths.size) {
            sendDomain(SeparationEvent.Domain.StemsLoadFailed(effect.jobId, app.getString(R.string.sep_err_stem_missing)))
            return
        }
        armTimeout(effect.jobId, OperationKind.LOADING_STEMS, LOAD_TIMEOUT_MS)
        val ok = runCatching { bridge.loadStems(effect.jobId, files) }.getOrDefault(false)
        if (ok) {
            // ★v0.4.24 Phase 3：这里只是“已受理”。attachment=Loaded 必须等 Service 的
            //   phase=ACTIVE 快照 → PlayerViewModel.applyTracksSnapshot → onExternalPlaybackStemsLoaded
            //   → Domain.StemsLoaded（确认）。bridge 的同步 true 不能当“已载入”。
            Log.i(TAG, "loadStems accepted job=${effect.jobId}; waiting for Service ACTIVE")
        } else {
            sendDomain(SeparationEvent.Domain.StemsLoadFailed(effect.jobId, app.getString(R.string.sep_err_load_failed)))
        }
    }

    // ==================== Old repo → Domain events ====================

    private fun onRepoState(state: SeparationRepository.State) {
        val jobId = activeJobId ?: return
        val current = controller.snapshot.value.job
        if (current == null || current.jobId != jobId) return
        val stateSource = when (state) {
            is SeparationRepository.State.Done -> state.sourcePath
            is SeparationRepository.State.Done4 -> state.sourcePath
            is SeparationRepository.State.EdgeDone -> state.sourcePath
            is SeparationRepository.State.Failed -> state.sourcePath
            else -> null
        }
        if (!SeparationGuards.terminalSourceMatches(activeSourcePath, stateSource)) {
            Log.i(TAG, "ignore stale repo terminal source=$stateSource active=$activeSourcePath")
            return
        }

        when (state) {
            is SeparationRepository.State.Preparing -> Unit
            is SeparationRepository.State.Running -> {
                // EDGE 的 coverage 由 tickEdge() 单一写入：它的百分比是
                // (end-start)/total。Repo 的 Running(done/total) 是 end/total，
                // 两套公式交替会导致实时进度来回跳。
                if (current.kind == SeparationKind.EDGE) {
                    // P2-6：EDGE 跳过下面的 Running/CoverageUpdated，但停滞超时仍要臂装。
                    armTimeout(jobId, OperationKind.SEPARATING, SEPARATION_STALL_MS)
                    return
                }
                val total = state.totalFrames.toLong().coerceAtLeast(0L)
                val done = state.doneFrames.toLong().coerceAtLeast(0L)
                val coverage = Coverage(
                    totalFrames = total,
                    startFrame = 0L,
                    coveredRanges = if (done > 0) listOf(0L until done) else emptyList(),
                    watermarkFrame = done,
                    complete = false,
                )
                armTimeout(jobId, OperationKind.SEPARATING, SEPARATION_STALL_MS)
                if (!sourceReady) {
                    sourceReady = true
                    sendDomain(SeparationEvent.Domain.SourceReady(jobId, coverage, files = null))
                } else {
                    sendDomain(SeparationEvent.Domain.CoverageUpdated(jobId, coverage, gateReady = false))
                }
            }
            is SeparationRepository.State.Done -> {
                sourceReady = true
                // P1-A：用 Done 携带的真实 totalFrames（缓存命中路径无 Running，
                // 不能再读 reducer 内存里恒 0 的 current.coverage.totalFrames）。
                val total = state.totalFrames.toLong().coerceAtLeast(0L)
                val complete = total > 0L
                val coverage = Coverage(
                    totalFrames = total,
                    startFrame = 0L,
                    coveredRanges = if (complete) listOf(0L until total) else emptyList(),
                    watermarkFrame = total,
                    complete = complete,
                )
                sendDomain(
                    SeparationEvent.Domain.JobFinished(
                        jobId = jobId,
                        files = StemFiles(
                            listOf(state.vocalsFile.absolutePath, state.accompanimentFile.absolutePath),
                        ),
                        coverage = coverage,
                        complete = complete,
                        metrics = JobMetrics(
                            inferTimeMs = state.inferTimeMs,
                            audioDurationMs = state.audioDurationMs,
                            peakPssMb = state.peakPssMb,
                            modelLoadMs = state.modelLoadMs,
                            fromCache = state.fromCache,
                        ),
                    ),
                )
            }
            is SeparationRepository.State.Done4 -> {
                sourceReady = true
                val total = state.totalFrames.toLong().coerceAtLeast(0L)
                val complete = total > 0L
                val coverage = Coverage(
                    totalFrames = total,
                    startFrame = 0L,
                    coveredRanges = if (complete) listOf(0L until total) else emptyList(),
                    watermarkFrame = total,
                    complete = complete,
                )
                sendDomain(
                    SeparationEvent.Domain.JobFinished(
                        jobId = jobId,
                        files = StemFiles(state.stemFiles.map { it.absolutePath }),
                        coverage = coverage,
                        complete = complete,
                        metrics = JobMetrics(
                            inferTimeMs = state.inferTimeMs,
                            audioDurationMs = state.audioDurationMs,
                            peakPssMb = state.peakPssMb,
                            fromCache = state.fromCache,
                        ),
                    ),
                )
            }
            is SeparationRepository.State.EdgeDone -> {
                sourceReady = true
                val vf = state.vocalsFile
                val af = state.accompanimentFile
                if (vf == null || af == null) {
                    sendDomain(SeparationEvent.Domain.JobFailed(jobId, app.getString(R.string.sep_err_edge_files_missing)))
                    return
                }
                val total = edge.totalFrames.toLong().coerceAtLeast(0L)
                val coverage = Coverage(
                    totalFrames = total,
                    startFrame = edge.startFrame.toLong(),
                    coveredRanges = if (total > 0) listOf(0L until total) else emptyList(),
                    watermarkFrame = total,
                    complete = state.complete,
                )
                sendDomain(
                    SeparationEvent.Domain.JobFinished(
                        jobId = jobId,
                        files = StemFiles(listOf(vf.absolutePath, af.absolutePath)),
                        coverage = coverage,
                        complete = state.complete,
                        metrics = JobMetrics(
                            inferTimeMs = state.inferTimeMs,
                            audioDurationMs = state.audioDurationMs,
                            peakPssMb = state.peakPssMb,
                        ),
                    ),
                )
            }
            is SeparationRepository.State.Failed -> {
                Log.w(TAG, "separation failed: ${state.message}")
                sendDomain(
                    SeparationEvent.Domain.JobFailed(
                        jobId,
                        app.getString(R.string.sep_err_failed_generic),
                    ),
                )
                if (current.kind == SeparationKind.EDGE &&
                    controller.snapshot.value.attachment is AttachmentState.Loaded
                ) {
                    controller.detach()
                }
            }
            is SeparationRepository.State.Cancelled -> {
                sendDomain(SeparationEvent.Domain.JobStopped(jobId))
                if (current.kind == SeparationKind.EDGE &&
                    controller.snapshot.value.attachment is AttachmentState.Loaded
                ) {
                    controller.detach()
                }
            }
            SeparationRepository.State.Idle -> Unit
        }
    }

    private fun tickEdge() {
        val jobId = activeJobId ?: return
        val current = controller.snapshot.value.job ?: return
        if (current.jobId != jobId || current.kind != SeparationKind.EDGE) return
        if (current.isTerminal) return
        // ★P0：全局 EdgeSession 必须属于当前 job 的源，否则会把 A 的覆盖度/文件给 B。
        if (!SeparationGuards.edgeSourceMatches(activeSourcePath, edge.sourceUri)) return
        val total = edge.totalFrames.toLong()
        if (total <= 0L) return
        val start = edge.startFrame.toLong()
        val end = edge.writtenUpToFrame.toLong().coerceIn(start, total)
        val ranges = ArrayList<LongRange>(2)
        if (edge.frontCovered && start > 0L) ranges += 0L until start
        if (end > start) ranges += start until end
        val coverage = Coverage(
            totalFrames = total,
            startFrame = start,
            coveredRanges = ranges,
            watermarkFrame = end,
            complete = edge.state.value is EdgeSeparationSession.State.Done,
        )
        val files = if (edge.vocalsFile != null && edge.accompFile != null) {
            StemFiles(listOf(edge.vocalsFile!!.absolutePath, edge.accompFile!!.absolutePath))
        } else {
            null
        }
        if (!sourceReady && (files != null || coverage.hasPreview)) {
            sourceReady = true
            sendDomain(SeparationEvent.Domain.SourceReady(jobId, coverage, files))
        } else if (sourceReady) {
            val gateReady = edge.gate.value is EdgeSeparationSession.Gate.Playable ||
                edge.gate.value is EdgeSeparationSession.Gate.Finished
            sendDomain(SeparationEvent.Domain.CoverageUpdated(jobId, coverage, gateReady))
        }
    }

    private fun publishEdgeUi() {
        val snap = controller.snapshot.value
        val job = snap.job
        if (job == null || job.kind != SeparationKind.EDGE) {
            if (_edgeUi.value != SeparationEdgeUi()) _edgeUi.value = SeparationEdgeUi()
            return
        }
        if (!SeparationGuards.edgeSourceMatches(activeSourcePath, edge.sourceUri)) {
            if (_edgeUi.value != SeparationEdgeUi()) _edgeUi.value = SeparationEdgeUi()
            return
        }
        val pct = when (val st = edge.state.value) {
            is EdgeSeparationSession.State.Preparing -> 0
            is EdgeSeparationSession.State.FirstSegmentReady -> st.percent
            is EdgeSeparationSession.State.Running -> st.percent
            else -> null
        }
        val total = edge.totalFrames
        val frac = if (total > 0 && edge.gate.value !is EdgeSeparationSession.Gate.Idle) {
            (edge.writtenUpToFrame.toFloat() / total).coerceIn(0f, 1f)
        } else null
        val bf = if (edge.inBackfill.value) edge.backfillPercent.value else null
        _edgeUi.value = SeparationEdgeUi(
            separationOn = snap.separationOn,
            edgePercent = pct,
            edgeSeparatedFraction = frac,
            edgeStarved = edge.gate.value is EdgeSeparationSession.Gate.Starved,
            edgeBeforeStart = edge.seekInGrayZone,
            edgeStartMs = edge.startMs,
            backfillPercent = bf,
            pendingBackfillMs = edge.pendingBackfillHintMs(),
        )
    }

    private fun sendDomain(event: SeparationEvent.Domain) {
        controller.send(event)
    }

    companion object {
        private const val TAG = "SepDomain"
        private const val CANCEL_WATCHDOG_MS = 2_000L

        @Volatile
        private var instance: SeparationDomain? = null

        fun get(app: Application): SeparationDomain =
            instance ?: synchronized(this) {
                instance ?: SeparationDomain(app).also { instance = it }
            }

        /** 已初始化则返回，供 Service.onDestroy 上报丢失；不要为了上报去创建实例。 */
        fun peek(): SeparationDomain? = instance
    }

}
