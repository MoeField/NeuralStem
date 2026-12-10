package pub.miku.neuralstem

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pub.miku.neuralstem.devtools.EdgeProbe
import pub.miku.neuralstem.devtools.TestCommandBus
import pub.miku.neuralstem.player.Avs3Decode
import pub.miku.neuralstem.player.PlayerViewModel
import pub.miku.neuralstem.spike.state.SeparationBackend
import pub.miku.neuralstem.spike.state.TrackKey
import pub.miku.neuralstem.spike.state.SeparationKind
import pub.miku.neuralstem.spike.state.StartRequest
import pub.miku.neuralstem.spike.state.SeparationDomain
import pub.miku.neuralstem.player.StemMixer
import pub.miku.neuralstem.player.WaveformCache
import pub.miku.neuralstem.settings.ModelCatalog
import pub.miku.neuralstem.settings.ModelDownloader
import pub.miku.neuralstem.settings.SettingsRepository
import pub.miku.neuralstem.spike.CurrentTrackBridge
import pub.miku.neuralstem.spike.separationTestSlowMs
import pub.miku.neuralstem.spike.DeviceBenchmark
import pub.miku.neuralstem.spike.SeparationRepository
import pub.miku.neuralstem.spike.StemOrderProbe
import pub.miku.neuralstem.ui.AppShell
import pub.miku.neuralstem.ui.theme.NeuralStemTheme
import java.io.File

/**
 * Task 1:主页面 = 基础播放器(guide F0.x)。
 * Spike 分离验证页保留入口(本页「Spike 分离」按钮)。
 *
 * VM 获取用 ViewModelProvider(AndroidViewModel 工厂),不用 by lazy ——
 * 后者在 Activity 重建时会创建**新** VM 实例,旧实例的 player 泄漏在后台继续播,
 * 新实例则丢失全部状态(Task 1 实测踩坑,见 critical_steps)。
 */
class MainActivity : ComponentActivity() {

    /** ★NCC 实证任务（长跑，避免重复点击时并发多份）。 */
    private var nccJob: Job? = null

    /** ★dlmodel 下载任务（长跑，避免并发多份；重发即取消旧的）。 */
    private var downloadJob: Job? = null

    private val playerVm: PlayerViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                PlayerViewModel(application) as T
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // ★P1-12：启动扫盘/缓存清理不能在主线程；放 IO，不阻塞首帧。
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // G-2a/G-1b：精确命中内置表 → 免跑填 benchmark 缓存。
            runCatching { DeviceBenchmark(application).seedFromBuiltinIfExact() }
            // ⑭c：启动清理损坏/半截的波形缓存。
            runCatching { WaveformCache.cleanCorrupt(application) }
        }
        // ★仅 debug：边播 Gate/混音器取证文件（vivo 吞 logcat → 写 files/edge_probe.txt）
        EdgeProbe.init(application)

        setContent {
            NeuralStemTheme {
                // 播放错误上浮到 Snackbar(F0.x 的兜底,避免静默失败)
                val errorMsg = remember { mutableStateOf<String?>(null) }
                val snackbar = remember { SnackbarHostState() }
                // ★B6：自动化 intent 只消费一次；旋转/重建后 rememberSaveable 恢复 → 不重复 load。
                val autoIntentConsumed = rememberSaveable { mutableStateOf(false) }
                val mtIntentConsumed = rememberSaveable { mutableStateOf(false) }

                // V2(N4):player 由 PlaybackService 持有,经 MediaController 异步连接。
                // 开始时 player 可能还是 null —— 用 state 的变化驱动重挂,
                // 一旦 controller 就绪就把错误监听挂上(避免坑 34:注册时机扑空)。
                val errorListener = remember {
                    object : Player.Listener {
                        override fun onPlayerError(error: PlaybackException) {
                            errorMsg.value = "播放失败: ${error.errorCodeName}"
                        }
                    }
                }
                LaunchedEffect(Unit) {
                    playerVm.state.collect {
                        // MediaController 必须在应用主线程调用；Compose 测试/某些重建路径
                        // 的 collect 可能不在主线程。
                        withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                            playerVm.player?.let { p ->
                                p.removeListener(errorListener)
                                p.addListener(errorListener)
                            }
                        }
                    }
                }

                // 自动化入口(Task 0c 精神延续):SAF 选择器无法用坐标点击驱动,
                // 改为 intent data 直传 Uri —— 验收走非 UI 通道:
                //   adb shell am start -n pub.miku.neuralstem/.MainActivity \
                //     -d "<content or file uri>" --ez auto_play true
                if (BuildConfig.DEBUG) {
                intent?.data?.let { uri ->
                    // ★互斥：若同时给了 mt_vocals/mt_accomp（多轨入口），则本单曲入口**不载入**，
                    //   否则两个入口会同时 loadAndPlay + loadMultiTrack → **两首同时出声**。
                    val hasMt = intent.getStringExtra("mt_vocals") != null &&
                        intent.getStringExtra("mt_accomp") != null
                    if (intent.getBooleanExtra("auto_play", false) && !hasMt &&
                        !autoIntentConsumed.value
                    ) {
                        LaunchedEffect(uri) {
                            autoIntentConsumed.value = true
                            playerVm.loadAndPlay(uri, uri.lastPathSegment ?: "auto")
                            // M3.5/T4 自动化：可选“N ms 后再载入第二首”（验证切歌时 EQ 重挂）
                            //   --es second_file <path> --ei second_after 5000
                            val second = intent.getStringExtra("second_file")
                            val after = intent.getIntExtra("second_after", 0)
                            if (second != null && after > 0) {
                                delay(after.toLong())
                                Log.i("EqReload", "loading second file (切歌): $second")
                                playerVm.loadAndPlay(
                                    Uri.fromFile(File(second)),
                                    File(second).name,
                                )
                            }
                        }
                    }
                }

                }
                // V1 自动化入口:直接载入两条 stem 文件进多轨模式,不依赖坐标点击。
                //   adb shell am start -n pub.miku.neuralstem/.MainActivity \
                //     --es mt_vocals <abs path> --es mt_accomp <abs path> --ez auto_play true
                if (BuildConfig.DEBUG) {
                val mtVocals = intent?.getStringExtra("mt_vocals")
                val mtAccomp = intent?.getStringExtra("mt_accomp")
                if (mtVocals != null && mtAccomp != null && !mtIntentConsumed.value) {
                    LaunchedEffect(mtVocals, mtAccomp) {
                        mtIntentConsumed.value = true
                        playerVm.loadMultiTrack(
                            listOf(
                                Triple("vocals", "人声", File(mtVocals)),
                                Triple("accompaniment", "伴奏", File(mtAccomp)),
                            ),
                        )
                        playerVm.togglePlayPause()

                        // M4/S1：多轨位置采样（验证 seek 前后对齐）
                        //   --ez mt_pos_probe true  → seek(若有) 后每 500ms 打一次，共 ~12s
                        val posProbe = intent.getBooleanExtra("mt_pos_probe", false)
                        val seekTo = intent.getIntExtra("mt_seek_to", 0)

                        if (posProbe) {
                            // 先采几次“seek 前”
                            repeat(3) { delay(500); playerVm.debugPositions() }
                        }
                        if (seekTo > 0) {
                            delay(500)
                            Log.i("MtSync", "seekTo($seekTo)")
                            playerVm.seekTo(seekTo.toLong())
                        }
                        if (posProbe) {
                            // 再采“seek 后”一段时间
                            repeat(16) { delay(500); playerVm.debugPositions() }
                        }
                        intent.getFloatExtra("mt_speed", 0f).takeIf { it > 0f }?.let { sp ->
                            delay(4500)
                            Log.i("MtSync", "setSpeed($sp)")
                            playerVm.setSpeed(sp)
                        }
                        // M3.5/T2 自动化：可选“N ms 后退出多轨”（验证单↔多轨切换）
                        //   --ei mt_exit_after 6000
                        val exitAfter = intent.getIntExtra("mt_exit_after", 0)
                        if (exitAfter > 0) {
                            delay(exitAfter.toLong())
                            Log.i("MtSwitch", "triggering exitMultiTrack after ${exitAfter}ms")
                            playerVm.exitMultiTrack()
                        }
                        // ★I1 验证：**多轨下**再载入另一首 → 应先退出多轨（不应两首同时响）。
                        //   --es second_file <path> --ei second_after 3000
                        val secondFile = intent.getStringExtra("second_file")
                        val secondAfter = intent.getIntExtra("second_after", 0)
                        if (secondFile != null && secondAfter > 0) {
                            delay(secondAfter.toLong())
                            Log.i("I1Test", "load second file while multi-track: $secondFile")
                            playerVm.loadAndPlay(Uri.fromFile(File(secondFile)), File(secondFile).name)
                        }
                    }
                }
                }
                // M2-D 自动化入口:载入音频后应用 EQ 测试曲线并打印诊断
                //   adb shell am start -n pub.miku.neuralstem/.MainActivity \
                //     -d "file:///...wav" --ez auto_play true --ez eq_test true
                if (BuildConfig.DEBUG && intent?.getBooleanExtra("eq_test", false) == true) {
                    LaunchedEffect(Unit) {
                        // 等待音频就绪/会话建立后再挂 EQ
                        delay(4000)
                        val info = playerVm.applyEqTestCurve()
                        Log.i("EqDemo", "EQ_TEST $info")
                        Log.i("EqDemo", "EQ_SUMMARY ${playerVm.eqSummary()}")
                    }
                }

                LaunchedEffect(errorMsg.value) {
                    errorMsg.value?.let {
                        snackbar.showSnackbar(it)
                        errorMsg.value = null
                    }
                }
                LaunchedEffect(Unit) {
                    playerVm.userMessage.collect { msg ->
                        if (msg != null) {
                            snackbar.showSnackbar(msg)
                            playerVm.consumeUserMessage()
                        }
                    }
                }

                // ★T0：测试命令总线消费循环（adb broadcast → 动作级驱动；见 devtools/）。
                //   执行点调用**与 UI 点击相同**的 VM 方法（测试路径 = 用户路径）。
                LaunchedEffect(Unit) {
                    // P2-13：release 变体里不消费测试命令（双保险；TestCommandService
                    // 本身也不在 release manifest，但 dispatch 曾无条件编译进去）。
                    if (!BuildConfig.DEBUG && !BuildConfig.TEST_HOOKS) return@LaunchedEffect
                    TestCommandBus.pending.collect { cmd ->
                        if (cmd == null) return@collect
                        TestCommandBus.consume()
                        if (cmd.delayMs > 0) delay(cmd.delayMs)
                        dispatchTestCommand(cmd)
                    }
                }

                // M2-C:AppShell 取代原先「直接显示 PlayerScreen」;分离页现为其一导航项，
                // 分离结果直接回调 playerVm，不再走跨 Activity 的 setResult（消除坑 32）。
                AppShell(playerVm = playerVm, snackbarHostState = snackbar)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // VM 随 ViewModelStore 在旋转/重建间存活;仅真正退出(finish)时释放 player。
        // 重建场景若释放,重建后拿到的是已 release 的 player(实测踩坑)。
        if (isFinishing) playerVm.release()
    }

    /**
     * ★T0：执行一条测试命令。
     *
     * **原则**：每条命令调用与 UI 点击**完全相同**的 [PlayerViewModel] 方法，
     * 保证“测试路径 = 用户路径”，避免测试与真实行为分叉。
     */
    private fun dispatchTestCommand(cmd: TestCommandBus.Command) {
        val a0 = cmd.args.getOrNull(0)
        val a1 = cmd.args.getOrNull(1)
        when (cmd.name) {
            "help" -> Log.i("TestCmd", TestCommandBus.helpText)
            "load" -> if (a0 != null) {
                playerVm.loadAndPlay(Uri.parse(a0), a1 ?: a0.substringAfterLast('/'))
            }
            "play" -> playerVm.play()
            // 无独立 pause 方法（UI 只有 toggle）；pause 作为 toggle 别名。
            "pause", "toggle" -> playerVm.togglePlayPause()
            "seek" -> a0?.toLongOrNull()?.let { playerVm.seekTo(it) }
            "clear" -> playerVm.clearCurrent()
            "next" -> playerVm.playNext()
            "prev" -> playerVm.playPrev()
            // repeat: a0 ∈ {seq, all, one} —— 与 UI 选同一模式（“测试路径=用户路径”），T-4 验收用
            "repeat" -> when (a0?.lowercase()) {
                "seq", "sequential" -> playerVm.setRepeatMode(SettingsRepository.RepeatMode.SEQUENTIAL)
                "all", "loop_all" -> playerVm.setRepeatMode(SettingsRepository.RepeatMode.LOOP_ALL)
                "one", "loop_one" -> playerVm.setRepeatMode(SettingsRepository.RepeatMode.LOOP_ONE)
                else -> Log.w("TestCmd", "repeat: a0 需为 seq/all/one，收到 $a0")
            }
            // cyclerepeat: 同循环按钮点击（顺序→循环歌单→单曲循环→顺序）
            "cyclerepeat" -> playerVm.cycleRepeatMode()
            // toggleSep: a0 = true/false（分离开关；验证“关→再开恢复”）
            "dumpstate" -> playerVm.dumpState("cmd")
            "togglesep" -> {
                val on = a0?.toBooleanStrictOrNull() ?: true
                val ok = playerVm.toggleSeparation(on)
                Log.i("TestCmd", "toggleSeparation($on) → $ok")
            }
            // queue: args = 交替的 uri,title（最多 2 首）；测试用
            "queue" -> {
                val pairs = cmd.args.chunked(2).mapNotNull { (u, t) ->
                    if (u.isBlank()) null else Uri.parse(u) to t
                }
                if (pairs.isNotEmpty()) playerVm.playQueue(pairs, 0)
            }
            "eq" -> playerVm.setEqEnabled(a0?.toBooleanStrictOrNull() ?: false)
            // EQ 全段压到指定 dB（如 --es a0 -15）；用于稳定性/失真测试
            "eqall" -> {
                val db = (a0?.toFloatOrNull() ?: -15f).coerceIn(-15f, 15f)
                val mb = (db * 100).toInt().toShort()
                val n = playerVm.state.value.eqFreqsHz.size
                if (n <= 0) {
                    Log.w("TestCmd", "eqall: EQ 未就绪/无频段")
                } else {
                    playerVm.setEqEnabled(true)
                    for (b in 0 until n) playerVm.setEqBandLevel(b, mb)
                    Log.i("TestCmd", "eqall: bands=$n level=${db}dB (${mb}mB)")
                }
            }
            // ★speed / pitch：变速变调（多轨与单轨走同一 UI 方法；测试用）
            "edgecancel" -> {
                // ★B3 自动化：等价于分离页「取消分离」的 repo.cancel()，
                //   用于验证 AppShell 的 aborted 分支（切过多轨后取消要回原曲）。
                Log.i("TestCmd", "edgecancel: repo.cancel()")
                SeparationRepository.get(application).cancel()
            }
            "speed" -> a0?.toFloatOrNull()?.let { playerVm.setSpeed(it) }
            "pitch" -> a0?.toFloatOrNull()?.let { playerVm.setPitchSemitones(it) }
            "resetsp" -> playerVm.resetSpeedPitch()
            // 测试：多轨单轨音量（0f 用于全静音稳定性验证）
            "mtvol" -> if (a0 != null) {
                val v = a1?.toFloatOrNull() ?: 0f
                playerVm.setTrackVolume(a0, v)
                Log.i("TestCmd", "mtvol $a0=$v")
            }
            "inmt" -> if (a0 != null && a1 != null) {
                playerVm.loadMultiTrack(
                    listOf(
                        Triple("vocals", "人声", File(a0)),
                        Triple("accompaniment", "伴奏", File(a1)),
                    ),
                )
                playerVm.play()
            }
            "exitsmt" -> playerVm.exitMultiTrack()
            // ★edge：a0 = 起始毫秒（默认当前位置）—— 启动「边播分离」。
            //
            // 为什么需要：边播 Gate 只能从 UI 点“开始分离”触发，自动化无法驱动。
            // 这里直接走与分离页相同的两条底层路径（CurrentTrackBridge → repo.startEdge），
            // 并 markSeparationTarget，保证 AppShell 的“会话属于当前曲”判断能通过。
            // 取证：files/edge_probe.txt（vivo 吞 logcat）。
            "edge" -> {
                val uri = playerVm.state.value.currentUri
                if (uri.isNullOrBlank()) {
                    Log.w("TestCmd", "edge: 当前没有曲目")
                    EdgeProbe.log("Edge", "no current track")
                } else {
                    playerVm.markSeparationTarget(uri)
                    val fromMs = a0?.toLongOrNull() ?: playerVm.progress.positionMs
                    lifecycleScope.launch {
                        val src = CurrentTrackBridge.toFile(application, uri)
                        if (src == null) {
                            Log.e("TestCmd", "edge: CurrentTrackBridge.toFile 失败 uri=$uri")
                            EdgeProbe.log("Edge", "toFile failed uri=$uri")
                        } else {
                            EdgeProbe.log("Edge", "start ${src.name} from=${fromMs}ms")
                            SeparationRepository.get(application).startEdge(src, fromMs)
                        }
                    }
                }
            }
            // ★TEST_HOOKS：列出/释放 persistable grants，验证 SAF 生命周期。
            // 测试：把真实 playlists.json 写坏；启动后应保留 .corrupt-* 副本且不覆盖
            "corruptplaylist" -> {
                val f = java.io.File(filesDir, "playlists.json")
                if (f.exists()) f.copyTo(java.io.File(filesDir, "playlists.json.corrupt-test"), overwrite = true)
                f.writeText("{ this is not valid json")
                Log.i("TestCmd", "corruptplaylist: wrote invalid JSON (backup .corrupt-test)")
            }
            "grants" -> {
                val perms = contentResolver.persistedUriPermissions
                perms.forEach {
                    Log.i(
                        "TestCmd",
                        "GRANT $it read=${it.isReadPermission} write=${it.isWritePermission}",
                    )
                }
                Log.i("TestCmd", "GRANTS count=${perms.size}")
            }
            "revoke" -> {
                val u = a0?.let(Uri::parse)
                val perm = u?.let { uri ->
                    contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
                }
                if (u == null || perm == null) {
                    Log.w("TestCmd", "revoke: no grant for $a0")
                } else {
                    var flags = 0
                    if (perm.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
                    if (perm.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    runCatching { contentResolver.releasePersistableUriPermission(u, flags) }
                        .onSuccess { Log.i("TestCmd", "revoke: released $u flags=$flags") }
                        .onFailure { Log.e("TestCmd", "revoke failed: $u", it) }
                }
            }
            // ★TEST_HOOKS：强制下一次 AudioTrack.write 失败，验证重建后 play + EQ 重挂。
            "mixfail" -> {
                StemMixer.failNextWriteForTest = true
                Log.i("TestCmd", "mixfail: armed")
            }
            // ★TEST_HOOKS：连续两次 Start，验证 Stopping/看门狗能回到非 busy。
            "sepdouble" -> {
                val uri = playerVm.state.value.currentUri
                if (uri.isNullOrBlank()) {
                    Log.w("TestCmd", "sepdouble: 当前没有曲目")
                } else {
                    lifecycleScope.launch {
                        val domain = SeparationDomain.get(application)
                        val src = CurrentTrackBridge.toFile(application, uri)
                        if (src == null) {
                            Log.e("TestCmd", "sepdouble: toFile failed")
                            return@launch
                        }
                        val key = domain.snapshot.value.currentTrackKey ?: TrackKey(uri, 0L)
                        val req = StartRequest(
                            kind = SeparationKind.EDGE,
                            trackKey = key,
                            fromPositionMs = playerVm.progress.positionMs,
                            sourcePath = src.absolutePath,
                            backend = SeparationBackend.EDGE,
                        )
                        // ★TEST_HOOKS：即使缓存命中，也让首块前停 3s，保证第二次 Start 看到 Running。
                        separationTestSlowMs = 3_000L
                        Log.i("TestCmd", "sepdouble: first start (slow=${separationTestSlowMs}ms)")
                        domain.start(req)
                        delay(500)
                        Log.i("TestCmd", "sepdouble: second start")
                        domain.start(req)
                        delay(5_000)
                        separationTestSlowMs = 0L
                        val s = domain.snapshot.value
                        val j = s.job
                        Log.i(
                            "TestCmd",
                            "sepdouble state: job=${j?.jobId} lc=${j?.lifecycle} op=${j?.operation} " +
                                "lastError=${s.lastError}",
                        )
                    }
                }
            }
            // ★clearcache：清分离缓存（测试用；返回删除的目录数，-1=分离进行中拒绝）
            "clearcache" -> {
                val n = SeparationRepository.get(application).clearCache()
                Log.i("TestCmd", "clearCache -> $n")
                EdgeProbe.log("Cache", "clearCache -> $n")
            }
            // ★mtpos：让 Service 打印**每条轨**的 currentPosition（验证多轨对齐）。
            //
            // 为何需要：多轨对齐（2026-11-01「音轨错位」）用听感很难判定分寸，
            // 必须看真实位置差。正常 4 轨位置应几乎相等（差个位数 ms）；
            // 旧实现会看到跟随轨停在 0 而主轨已几千 ms。
            "mtpos" -> playerVm.debugPositions()
            // ★ncmtest：NCM 解码验证（仅在 -Pwith_ncm=true 构建中存在）。
            //   a0 = .ncm 绝对路径。结果写 TAG=NcmVerify。
            //
            // ## 为何用反射而不是直接引用
            // `NcmVerifier` 位于 `src/ncm/` 源集，只有 `-Pwith_ncm=true` 时才被加进
            // `main` 源集。若直接 import，默认构建（with_ncm=false）会**编译失败**。
            // 反射让 main 源集零编译期依赖，两种构建都能编译。
            "ncmtest" -> {
                if (a0 == null) {
                    Log.w("TestCmd", "ncmtest 需要 a0=.ncm 文件路径")
                } else if (!BuildConfig.WITH_NCM) {
                    Log.w(
                        "TestCmd",
                        "ncmtest 不可用：本 APK 未启用 NCM 模块（需 -Pwith_ncm=true 构建）",
                    )
                } else {
                    val t0 = SystemClock.elapsedRealtime()
                    runCatching {
                        val cls = Class.forName("pub.miku.neuralstem.experimental.ncm.NcmVerifier")
                        val inst = cls.getField("INSTANCE").get(null)
                        // verifyAndReport(path, outDir)：结果写 filesDir，adb run-as 直接读。
                        // 为何不用 logcat：vivo/Android16 吞 app 日志（坑 52）。
                        val m = cls.getMethod(
                            "verifyAndReport",
                            String::class.java,
                            String::class.java,
                        )
                        val result = m.invoke(inst, a0, filesDir.absolutePath)
                        Log.i("TestCmd", "NCM_RESULT $result")
                        // ★可选：a1="bench" → 额外跑性能基准（实测解密耗时）
                        if (a1 == "bench") {
                            val bm = cls.getMethod("benchmark", String::class.java, Int::class.javaPrimitiveType)
                                .invoke(inst, a0, 3)
                            android.util.Log.i("TestCmd", "NCM_BENCH $bm")
                            File(filesDir, "ncmtest_result.txt")
                                .appendText("\n\n--- benchmark ---\n$bm\n")
                        }
                    }.onFailure { Log.e("TestCmd", "ncmtest 失败", it) }
                    Log.i("TestCmd", "ncmtest done in ${SystemClock.elapsedRealtime() - t0}ms")
                }
            }
            // ★dlmodel：批量下载模型（自动化用，避免 UI 逐个点击 19 次）。
            //   a0 = "all" 或逗号分隔的 ModelPack.id（如 "uvr-9482,uvr-kara"）。
            //   结果写 TAG=ModelDl，并同步进 TestLog（屏上可见）。
            "dlmodel" -> {
                val sel = a0?.trim().orEmpty()
                if (sel.isBlank()) {
                    Log.w("TestCmd", "dlmodel 需要 a0=all|<packId,...>")
                } else {
                    val packs = if (sel.equals("all", true)) {
                        ModelCatalog.ALL.map { it.pack }
                    } else {
                        sel.split(',').mapNotNull { id ->
                            ModelCatalog.ALL.firstOrNull { it.pack.id == id.trim() }?.pack
                                ?: run {
                                    Log.w("TestCmd", "dlmodel: 未知 pack id '$id'")
                                    null
                                }
                        }
                    }
                    if (packs.isEmpty()) {
                        Log.w("TestCmd", "dlmodel: 没有可下载的包")
                    } else {
                        Log.i("TestCmd", "dlmodel: ${packs.size} 个包 → ${packs.map { it.id }}")
                        downloadJob = lifecycleScope.launch {
                            val dl = ModelDownloader(filesDir, applicationContext).apply {
                                proxyProvider = { SettingsRepository(application).downloadProxy }
                            }
                            val pref = SettingsRepository(application).modelSourcePreference
                            val t0 = SystemClock.elapsedRealtime()
                            packs.forEachIndexed { i, p ->
                                Log.i("TestCmd", "dlmodel [${i + 1}/${packs.size}] start ${p.id}")
                                runCatching { dl.download(p, pref) }
                                    .onFailure { Log.e("TestCmd", "dlmodel ${p.id} failed", it) }
                                Log.i(
                                    "TestCmd",
                                    "dlmodel [${i + 1}/${packs.size}] done ${p.id} " +
                                        "installed=${ModelCatalog.installed(filesDir).size}",
                                )
                            }
                            val ids = ModelCatalog.installed(filesDir)
                            Log.i(
                                "TestCmd",
                                "DLMODEL_DONE total=${packs.size} installed=${ids.size}/${ModelCatalog.ALL.size} " +
                                    "elapsed=${SystemClock.elapsedRealtime() - t0}ms",
                            )
                        }
                    }
                }
            }
            "dlstatus" -> {
                val ids = ModelCatalog.installed(filesDir)
                Log.i(
                    "TestCmd",
                    "DLSTATUS installed=${ids.size}/${ModelCatalog.ALL.size} ids=$ids",
                )
            }
            // ★ncmimport：用 Shizuku 把网易云私有目录的 .ncm 复制到 /sdcard/Music/NCM。
            //   无参数 = 先报状态 + 列源目录 + 列文件（不复制）
            //   a0="copy" a1=<文件名或 all> = 真正复制
            //   结果同样写 filesDir/ncmtest_result.txt（vivo 吞 logcat）
            "ncmimport" -> {
                if (!BuildConfig.WITH_NCM) {
                    Log.w("TestCmd", "ncmimport 不可用：未启用 NCM 模块")
                } else if (a0 == "request") {
                    // 主动弹 Shizuku 授权框（需主线程）
                    runCatching {
                        val icls = Class.forName("pub.miku.neuralstem.experimental.ncm.NcmImporter")
                        val inst = icls.getField("INSTANCE").get(null)
                        val ok = icls.getMethod("requestPermission").invoke(inst) as Boolean
                        Log.i("TestCmd", "NCM requestPermission -> $ok")
                    }.onFailure { Log.e("TestCmd", "request failed", it) }
                } else {
                    lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val sb = StringBuilder()
                        runCatching {
                            val icls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmImporter",
                            )
                            val inst = icls.getField("INSTANCE").get(null)

                            // ★分步记录：每一步都写文件，卡在哪一步一目了然
                            fun step(s: String) {
                                sb.append(s).append('\n')
                                runCatching {
                                    File(filesDir, "ncmtest_result.txt").writeText(sb.toString())
                                }
                            }

                            step("1. start")
                            val st = icls.getMethod("status", android.content.Context::class.java)
                                .invoke(inst, application)
                            step("2. status = $st")

                            // 单独测 sh()（这是最可能卡住的一步）
                            step("3. calling findSourceDirs...")
                            val dirs = icls.getMethod("findSourceDirs").invoke(inst) as List<*>
                            step("4. sourceDirs = $dirs")

                            // 列文件
                            val listM = icls.getMethod("listNcm", String::class.java)
                            val all = mutableListOf<String>()
                            for (d in dirs) {
                                val entries = listM.invoke(inst, d) as List<*>
                                step("5. $d -> ${entries.size} 个 .ncm")
                                entries.take(3).forEach { e ->
                                    step("     ${e?.toString()}")
                                }
                                all += entries.filterNotNull().mapNotNull { ent ->
                                    ent.javaClass.getMethod("getAbsolutePath")
                                        .invoke(ent) as? String
                                }
                            }

                            // 复制指定文件（a1=文件名）或全部（a1=all → 取前 3 个）
                            if (a0 == "copy" && all.isNotEmpty()) {
                                val toCopy = if (a1 == null || a1 == "all") all.take(3) else {
                                    all.filter { it.endsWith("/$a1") }
                                }
                                step("6. pull ${toCopy.size} 个（stdout 传字节）...")
                                val ir = icls.getMethod(
                                    "importByPull",
                                    android.content.Context::class.java,
                                    List::class.java,
                                    String::class.java,
                                ).invoke(inst, application, toCopy, "NCM")
                                step("7. result = $ir")
                                // 打印最近一次 pull 的错误
                                runCatching {
                                    val err = icls.getMethod("getLastError").invoke(inst) as? String
                                    if (err != null) step("   lastError = $err")
                                }
                                // 核对：App 能否读这些文件
                                val outDir = icls.getMethod(
                                    "destDir", android.content.Context::class.java, String::class.java,
                                ).invoke(inst, application, "NCM") as File
                                step("8. destDir=${outDir.absolutePath} exists=${outDir.exists()}")
                                outDir.listFiles()?.forEach { f ->
                                    step("   readable: ${f.name} canRead=${f.canRead()} len=${f.length()}")
                                }
                                // 核对：App 能否读这些文件
                                val destDir = icls.getMethod("destDir", String::class.java)
                                    .invoke(inst, "NCM") as File
                                destDir.listFiles()?.forEach { f ->
                                    step("   app-readable: ${f.name} canRead=${f.canRead()} len=${f.length()}")
                                }
                            }

                            val d = icls.getMethod("drainDiagnostics").invoke(inst) as String
                            if (d.isNotBlank()) step("--- diag ---\n$d")
                        }.onFailure { sb.append("ERR: ").append(it).append('\n') }

                        Log.i("TestCmd", "NCMIMPORT\n$sb")
                        runCatching { File(filesDir, "ncmtest_result.txt").writeText(sb.toString()) }
                    }
                }
            }
            // ★ncmplay：端到端验证 —— 解密 .ncm 后直接交给播放器。
            //   a0 = .ncm 路径。解密到内存 → 存 NcmPlaybackStore → ncm://<key> → ExoPlayer
            "ncmplay" -> {
                if (!BuildConfig.WITH_NCM) {
                    Log.w("TestCmd", "ncmplay 不可用：未启用 NCM 模块")
                } else if (a0 == null) {
                    Log.w("TestCmd", "ncmplay 需要 a0=.ncm 路径")
                } else {
                    // ★a0 = "auto" → 自动取 App 导入目录的第一个文件
                    //   （命令行传带空格的路径会被 am 拆参，auto 避开这个坑）
                    val realPath = if (a0 == "auto") {
                        runCatching {
                            val icls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmImporter",
                            )
                            val inst = icls.getField("INSTANCE").get(null)
                            val dir = icls.getMethod(
                                "destDir", android.content.Context::class.java, String::class.java,
                            ).invoke(inst, application, "NCM") as File
                            dir.listFiles { f -> f.name.endsWith(".ncm", true) }
                                ?.firstOrNull()?.absolutePath
                        }.getOrNull()
                    } else {
                        a0
                    }
                    if (realPath == null) {
                        Log.w("TestCmd", "ncmplay: 找不到可用文件")
                        runCatching {
                            File(filesDir, "ncmtest_result.txt")
                                .writeText("ERR: auto 模式找不到 .ncm（先跑 ncmimport copy）")
                        }
                    } else lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val sb = StringBuilder()
                        fun step(s: String) {
                            sb.append(s).append('\n')
                            runCatching {
                                File(filesDir, "ncmtest_result.txt").writeText(sb.toString())
                            }
                        }
                        runCatching {
                            step("1. start a0=$realPath")
                            val f = File(realPath)
                            step("2. exists=${f.exists()} size=${f.length()} canRead=${f.canRead()}")

                            val dcls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmDecoder",
                            )
                            val dst = dcls.getField("INSTANCE").get(null)
                            step("3. decoder class ok")
                            val t0 = SystemClock.elapsedRealtime()
                            val decoded = dcls.getMethod("decode", java.io.InputStream::class.java)
                                .invoke(dst, f.inputStream())
                            val ms = SystemClock.elapsedRealtime() - t0
                            val audio = decoded.javaClass.getMethod("getAudioBytes")
                                .invoke(decoded) as ByteArray
                            val fmt = decoded.javaClass.getMethod("getFormat")
                                .invoke(decoded) as String
                            step("4. decoded fmt=$fmt bytes=${audio.size} in ${ms}ms")

                            val scls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmPlaybackStore",
                            )
                            val sinst = scls.getField("INSTANCE").get(null)
                            val key = f.name
                            scls.getMethod("put", String::class.java, ByteArray::class.java)
                                .invoke(sinst, key, audio)
                            step("5. stored key=$key")

                            val uri = android.net.Uri.parse("ncm://$key")
                            step("6. loading $uri ...")
                            withContext(kotlinx.coroutines.Dispatchers.Main) {
                                playerVm.loadAndPlay(uri, "NCM: $key")
                            }
                            step("7. loadAndPlay called")
                        }.onFailure { step("ERR: $it") }
                        Log.i("TestCmd", "NCMPLAY\n$sb")
                    }
                }
            }
            // ★ncmstat：统计源目录的文件构成（扩展名分布 + 总字节）
            //   用途：确认「不加密的那批」（m4a/flac/mp3）到底有多少、多大，
            //   而不是凭印象。比 ncmscan 快得多（不解密，只列目录）。
            //   a0 = 源目录（缺省自动发现）
            "ncmstat" -> {
                if (!BuildConfig.WITH_NCM) {
                    Log.w("TestCmd", "ncmstat 不可用：未启用 NCM 模块")
                } else {
                    lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val sb = StringBuilder()
                        runCatching {
                            val icls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmImporter",
                            )
                            val iinst = icls.getField("INSTANCE").get(null)
                            val dir = a0 ?: run {
                                val dirs = icls.getMethod("findSourceDirs").invoke(iinst) as List<*>
                                dirs.firstOrNull() as? String
                            }
                            sb.append("dir = ").append(dir).append('\n')
                            if (dir == null) {
                                sb.append("找不到源目录\n")
                            } else {
                                @Suppress("UNCHECKED_CAST")
                                val entries = icls.getMethod(
                                    "listNcm", String::class.java, Boolean::class.javaPrimitiveType,
                                ).invoke(iinst, dir, true) as List<Any>
                                sb.append("总计 ").append(entries.size).append(" 个文件\n\n")

                                // 按扩展名分组（getExt / getSizeBytes / isEncrypted 是 Kotlin 属性→ getter）
                                val byExt = LinkedHashMap<String, Pair<Int, Long>>()
                                var enc = 0
                                var plain = 0
                                for (e in entries) {
                                    val c = e.javaClass
                                    val ext = c.getMethod("getExt").invoke(e) as String
                                    val size = c.getMethod("getSizeBytes").invoke(e) as Long
                                    val isEnc = c.getMethod("isEncrypted").invoke(e) as Boolean
                                    if (isEnc) enc++ else plain++
                                    val cur = byExt[ext] ?: (0 to 0L)
                                    byExt[ext] = (cur.first + 1) to (cur.second + size)
                                }
                                byExt.entries.sortedByDescending { it.value.first }.forEach {
                                    (ext, v) ->
                                    sb.append("  .").append(ext.padEnd(5))
                                        .append(" ").append(v.first.toString().padStart(4))
                                        .append(" 个   ")
                                        .append("%6.1f".format(v.second / 1048576.0)).append(" MB\n")
                                }
                                sb.append("\n加密 .ncm = ").append(enc)
                                    .append("，不加密 = ").append(plain)
                                    .append("（不加密的这批可以直接交给播放器）\n")
                                // 抽样看 m4a 里的 codec（区分 av3a 与 mp4a）
                                // ★改用 Mp4CodecProbe 按 box 结构真解析，不再看头字节
                                sb.append("\n非 ncm 文件的 codec 分布：\n")
                                val pcls = Class.forName(
                                    "pub.miku.neuralstem.experimental.ncm.Mp4CodecProbe",
                                )
                                val pinst = pcls.getField("INSTANCE").get(null)
                                val probe = pcls.getMethod(
                                    "probeCodec", ByteArray::class.java,
                                )
                                val readFn = icls.getMethod(
                                    "readHead", String::class.java, Int::class.javaPrimitiveType,
                                )
                                val codecCount = LinkedHashMap<String, Int>()
                                val codecSample = LinkedHashMap<String, String>()
                                var probed = 0
                                entries.filter {
                                    !(it.javaClass.getMethod("isEncrypted").invoke(it) as Boolean)
                                }.forEach { e ->
                                    val c = e.javaClass
                                    val name = c.getMethod("getName").invoke(e) as String
                                    val path = c.getMethod("getAbsolutePath").invoke(e) as String
                                    val head = runCatching {
                                        readFn.invoke(iinst, path, 256 * 1024) as ByteArray
                                    }.getOrNull()
                                    val codec = if (head == null) {
                                        "read-fail"
                                    } else {
                                        runCatching {
                                            probe.invoke(pinst, head) as String?
                                        }.getOrNull() ?: "unknown"
                                    }
                                    probed++
                                    codecCount[codec] = (codecCount[codec] ?: 0) + 1
                                    if (!codecSample.containsKey(codec)) {
                                        codecSample[codec] = name
                                    }
                                }
                                codecCount.entries.sortedByDescending { it.value }.forEach {
                                    (codec, n) ->
                                    sb.append("  ").append(codec.padEnd(10))
                                        .append(" ").append(n.toString().padStart(4)).append(" 个")
                                        .append("   例：").append(codecSample[codec]?.take(45))
                                        .append('\n')
                                }
                                sb.append("  （共扫了 ").append(probed).append(" 个非 ncm 文件）\n")
                            }
                        }.onFailure { sb.append("ERR: ").append(it).append('\n') }
                        Log.i("TestCmd", "NCMSTAT\n$sb")
                        runCatching { File(filesDir, "ncmtest_result.txt").writeText(sb.toString()) }
                    }
                }
            }
            // ★ncmscan：批量统计 NCM 的容器/编码分布（a0 = 源目录，缺省用自动发现的第一个）
            //   用途：先搞清楚“有多少能播、多少是 AVS3”再决定要不要做解码器
            "ncmscan" -> {
                if (!BuildConfig.WITH_NCM) {
                    Log.w("TestCmd", "ncmscan 不可用：未启用 NCM 模块")
                } else {
                    lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val sb = StringBuilder()
                        runCatching {
                            val vcls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmVerifier",
                            )
                            val vinst = vcls.getField("INSTANCE").get(null)
                            val icls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmImporter",
                            )
                            val iinst = icls.getField("INSTANCE").get(null)

                            // a0 = 源目录（缺省自动发现）；a1 = limit（缺省 500）
                            val limit = a1?.toIntOrNull() ?: 500
                            val dir = a0 ?: run {
                                val dirs = icls.getMethod("findSourceDirs").invoke(iinst) as List<*>
                                dirs.firstOrNull() as? String
                            }
                            sb.append("dir = ").append(dir).append(" limit=").append(limit).append('\n')
                            if (dir != null) {
                                val r = vcls.getMethod("scanCodecs", String::class.java, Int::class.javaPrimitiveType)
                                    .invoke(vinst, dir, limit) as String
                                sb.append(r)
                            } else {
                                sb.append("找不到源目录\n")
                            }
                        }.onFailure { sb.append("ERR: ").append(it).append('\n') }
                        Log.i("TestCmd", "NCMSCAN\n$sb")
                        runCatching { File(filesDir, "ncmtest_result.txt").writeText(sb.toString()) }
                    }
                }
            }
            // ★★selftest：一键回归（不依赖人工点选，写 pass/fail 文件）。
            //
            // ## 为何需要（2026-10-27）
            // 历史上真正崩的地方**全在 Media3 / SAF / 分块边界上**，JVM 单测盖不到：
            //   • SAF 导入后 EACCES（content:// 被转成 file:// 绝对路径）
            //   • 分离闪退 std::length_error（312 帧尾块 → sherpa 切出 0 频谱帧）
            //   • 公开版启动闪退（Shizuku Provider 无类）
            // 这三类都只能真机发现。本命令把其中**可编程判定**的部分固定成序列，
            // 下次改动后一行命令就能确认没复发。
            //
            // ## 不测什么
            // 需要真实交互/监听的（听声音、点选 SAF 选择器、看 UI）不在这里 ——
            // 那类仍然只能人工验，但会输出提示提醒去验。
            //
            // 结果同时写到 files/selftest_result.txt（方便 adb 拉取 + CI/脚本判定）。
            "selftest" -> {
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val sb = StringBuilder()
                    var pass = 0
                    var fail = 0
                    var skip = 0

                    fun line(s: String) {
                        sb.append(s).append('\n')
                        runCatching { File(filesDir, "selftest_result.txt").writeText(sb.toString()) }
                    }

                    fun check(name: String, ok: Boolean, detail: String = "") {
                        if (ok) pass++ else fail++
                        line((if (ok) "[PASS] " else "[FAIL] ") + name +
                            (if (detail.isNotEmpty()) "  —  $detail" else ""))
                    }

                    fun skipped(name: String, why: String) {
                        skip++
                        line("[SKIP] $name  —  $why")
                    }

                    line("SELFTEST  ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}")
                    line("build     v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})  WITH_NCM=${BuildConfig.WITH_NCM}  DEBUG=${BuildConfig.DEBUG}")
                    line("")

                    // ---------- 1) 歌单 uri 卫生（EACCES 回归）----------
                    //
                    // Android 14+ 分区存储下，SAF 的 tree 授权只对 content:// 通道有效；
                    // 把 SAF 文件转成 file:///storage/... 后必然 EACCES（“能看到但放不了”）。
                    // 所以歌单里出现 file:///storage/ 就是回归信号。
                    val plFile = File(filesDir, "playlists.json")
                    if (!plFile.exists()) {
                        skipped("歌单 uri 卫生", "playlists.json 不存在（还没导入过）")
                    } else {
                        runCatching {
                            val arr = org.json.JSONArray(plFile.readText())
                            var total = 0
                            var bad = 0
                            val examples = ArrayList<String>()
                            for (i in 0 until arr.length()) {
                                val tracks = arr.getJSONObject(i).optJSONArray("tracks") ?: continue
                                for (j in 0 until tracks.length()) {
                                    total++
                                    val u = tracks.getJSONObject(j).optString("uri")
                                    if (u.startsWith("file:///storage/")) {
                                        bad++
                                        if (examples.size < 2) examples += u.take(70)
                                    }
                                }
                            }
                            check(
                                "歌单 uri 无 file:///storage/（EACCES 回归）",
                                bad == 0,
                                if (bad == 0) "$total 首均为 content:///netease:///ncm:///私有 file://"
                                else "$total 首里 $bad 个会 EACCES，例：${examples.joinToString(" | ")}",
                            )
                        }.onFailure { check("歌单可解析", false, it.message ?: "") }
                    }

                    // ---------- 2) 波形缓存自洽 ----------
                    //
                    // 格式：magic4 + ver4 + sr4 + frames8 + n4 + min[n]4 + max[n]4 = 24 + n*8。
                    // 半截/损坏的文件会让 UI 画出“只显示一小段”的波形（真实 bug）。
                    runCatching {
                        val d = File(filesDir, "waveform-cache")
                        val files = d.listFiles()?.filter { it.name.endsWith(".bin") } ?: emptyList()
                        if (files.isEmpty()) {
                            skipped("波形缓存自洽", "无缓存文件")
                        } else {
                            var bad = 0
                            for (f in files) {
                                val ok = runCatching {
                                    java.io.DataInputStream(f.inputStream().buffered()).use { ins ->
                                        ins.readInt()  // magic
                                        ins.readInt()  // version
                                        ins.readInt()  // sampleRate
                                        ins.readLong() // totalFrames
                                        val n = ins.readInt()
                                        n in 1..10_000_000 && f.length() == 24L + n.toLong() * 8L
                                    }
                                }.getOrDefault(false)
                                if (!ok) bad++
                            }
                            check("波形缓存自洽（24+n*8）", bad == 0, "${files.size} 个，损坏 $bad")
                        }
                    }.onFailure { check("波形缓存可检查", false, it.message ?: "") }

                    // ---------- 3) AVS3 解码缓存 ----------
                    runCatching {
                        val d = File(filesDir, "avs3-pcm-cache")
                        if (!d.exists()) {
                            skipped("AVS3 缓存", "目录不存在（没播过 AVS3 曲目）")
                        } else {
                            val files = d.listFiles() ?: emptyArray()
                            val empty = files.count { it.length() <= 44L }  // 只有 WAV 头
                            check("AVS3 缓存无空文件（<=44B）", empty == 0, "${files.size} 个，空 $empty")
                        }
                    }.onFailure { check("AVS3 缓存可检查", false, it.message ?: "") }

                    // ---------- 4) 模型 ----------
                    runCatching {
                        var n = 0
                        for (sub in listOf("sherpa", "uvr", "spleeter4", "demucs")) {
                            n += File(filesDir, sub).listFiles()?.count { it.name.endsWith(".onnx") } ?: 0
                        }
                        check("至少一个分离模型已安装", n > 0, "$n 个 .onnx")
                    }.onFailure { check("模型可检查", false, it.message ?: "") }

                    // ---------- 5) 合规（AVS3 是否漏进非 NCM 构建）----------
                    if (BuildConfig.WITH_NCM) {
                        skipped("公开版不含 AVS3", "当前是 WITH_NCM 构建（含解码器，不可分发）")
                    } else {
                        // 非 NCM 构建根本不该带解码器；带了说明 CMake/packaging 门控失效。
                        val leaked = listOf(
                            "libAVS3AudioDec.so", "libVMFPlatForm.so",
                            "libavs3self.so", "libneuralstem_avs3.so",
                        ).count { name ->
                            runCatching {
                                java.io.File(applicationInfo.nativeLibraryDir, name).exists()
                            }.getOrDefault(false)
                        }
                        check("公开版不含 AVS3 解码器（UWA 合规）", leaked == 0, "泄漏 $leaked 个")
                    }

                    // ---------- 6) 需要人工验的提醒 ----------
                    line("")
                    line("以下需人工验（无法编程判定）：")
                    line("  • 点播一首 NCM 能否出声：dumpsys media.audio_flinger | grep 'Tracks of which'")
                    line("  • 拖到曲尾跑完分离：应 complete=true 且不闪退（尾块<1s 历史 bug）")
                    line("  • 公开版启动不闪退")

                    line("")
                    val verdict = if (fail == 0) "PASS" else "FAIL"
                    line("RESULT: $verdict  ($pass passed / $fail failed / $skip skipped)")
                    Log.i("TestCmd", "SELFTEST\n$sb")
                }
            }
            // ★importtest：验证导入逻辑（不依赖 SAF 人工点选）。
            //   a0 = 目录路径。会调用真实的 scanAudio/isAudio/SafPathResolver 逻辑。
            "importtest" -> {
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val sb = StringBuilder()
                    fun step(s: String) {
                        sb.append(s).append('\n')
                        runCatching { File(filesDir, "ncmtest_result.txt").writeText(sb.toString()) }
                    }
                    runCatching {
                        val dir = a0 ?: "/sdcard/Download/NSImportTest"
                        step("1. 目标目录：$dir")
                        val d = File(dir)
                        // ★注意：Android 11+ 分区存储下，App 用 File API 看不到
                        //   Download 里的非媒体文件（权限 rw-rw---- media_rw）。
                        //   所以这里 listFiles 可能为 null —— 这是预期行为，
                        //   真实导入必须走 SAF（DocumentFile）。
                        val files = d.listFiles()
                        step("2. File API 看到文件数：${files?.size ?: -1}（-1 = 无权限，正常）")

                        // ★SAF 视角：从**已持久化的授权**里拿 tree uri（真实场景）
                        //   ★只能处理 tree/ 类型的授权：`document/`（单文件）传进
                        //   fromTreeUri 会抛 IllegalArgumentException，
                        //   而且**会中断整个循环**（之前就栽在这）。
                        val treeUris = contentResolver.persistedUriPermissions
                            .filter { it.isReadPermission }
                            .map { it.uri.toString() }
                            .filter { it.contains("/tree/") }
                        step("\n=== tree 授权 (" + treeUris.size + " 个) ===")
                        treeUris.forEach { step("   " + it) }

                        for (treeStr in treeUris) {
                            val treeUri = android.net.Uri.parse(treeStr)
                            val docDir = runCatching {
                                androidx.documentfile.provider.DocumentFile
                                    .fromTreeUri(application, treeUri)
                            }.getOrNull()
                            step("\n--- " + (docDir?.name ?: "null") + "  (" + treeStr.take(55) + ")")
                            val kids = docDir?.listFiles() ?: emptyArray()
                            step("    子项数=" + kids.size)
                            kids.forEach { f ->
                                val name = f.name ?: "?"
                                val kind = if (pub.miku.neuralstem.playlist.AudioFileTypes
                                        .isAudio(name)) "收录" else "跳过"
                                val real = runCatching {
                                    pub.miku.neuralstem.playlist.SafPathResolver
                                        .resolve(application, f.uri)
                                }.getOrNull()
                                step("      [" + kind + "] " + name)
                                step("          real=" + (real ?: "null"))
                            }
                        }

                        // 直接调顶层对象（不再是 private 方法 → 不用反射）
                        step("\n3. 白名单判定（AudioFileTypes）：")
                        for (n in listOf("a.ncm", "b.m4a", "c.mp3", "d.flac", "e.txt", "f.ogg")) {
                            val ok = pub.miku.neuralstem.playlist.AudioFileTypes.isAudio(n)
                            val mark = if (ok) "收录" else "跳过"
                            step("   " + n + " -> " + mark)
                        }

                        // ★2026-10-26：旧的「转真实路径」策略已废弃。
                        //   本包 targetSdk=37（Android 14+ 强制分区存储），SAF 的 tree 授权
                        //   只对 content:// 通道有效，转成 file:// 绝对路径后必然 EACCES。
                        //   现在一律保留 content://，读取走 MediaSourceReader。
                        step("\n4. uri 策略（一律 content://）：")
                        for (n in listOf("a.ncm", "b.m4a", "c.mp3")) {
                            step("   " + n + " -> 保留 content://（读走 MediaSourceReader）")
                        }

                        // 验证 SafPathResolver.toContentUri 的逆运算（仅用于旧数据迁移）
                        step("\n5. 旧数据迁移（file:// -> content://）：")
                        for (p in listOf(
                            "/storage/emulated/0/Download/a.ncm",
                            "/storage/1A2B-3C4D/Music/b.m4a",
                        )) {
                            val u = pub.miku.neuralstem.playlist.SafPathResolver.toContentUri(p)
                            step("   " + p + "\n     -> " + (u?.toString() ?: "null"))
                        }
                    }.onFailure { step("ERR: " + it.javaClass.simpleName + ": " + it.message) }
                    Log.i("TestCmd", "IMPORTTEST\n" + sb)
                }
            }
            // ★neteaseimport：扫网易云目录并写入歌单（a1 = 限制数量）。
            //   不复制文件，只存 netease:// 逻辑引用。
            "neteaseimport" -> {
                if (!BuildConfig.WITH_NCM) {
                    Log.w("TestCmd", "neteaseimport 不可用：未启用 NCM 模块")
                } else {
                    lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val sb = StringBuilder()
                        fun step(s: String) {
                            sb.append(s).append('\n')
                            runCatching {
                                File(filesDir, "ncmtest_result.txt").writeText(sb.toString())
                            }
                        }
                        runCatching {
                            val icls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NeteasePlaylistImporter",
                            )
                            val inst = icls.getField("INSTANCE").get(null)
                            val limit = a1?.toIntOrNull() ?: Int.MAX_VALUE
                            step("1. 开始扫描（limit=$limit）…")
                            val t0 = System.currentTimeMillis()

                            @Suppress("UNCHECKED_CAST")
                            val scanned = icls.getMethod(
                                "scan",
                                android.content.Context::class.java,
                                Int::class.javaPrimitiveType,
                                kotlin.jvm.functions.Function3::class.java,
                            ).invoke(
                                inst, application, limit,
                                object : kotlin.jvm.functions.Function3<Int, Int, String, Unit> {
                                    override fun invoke(d: Int, t: Int, n: String) {
                                        if (d % 50 == 0) step("   扫描 $d/$t")
                                    }
                                },
                            ) as List<Any>

                            step("2. 扫描完成 ${scanned.size} 首，耗时 ${System.currentTimeMillis() - t0}ms")

                            val sumCls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NeteasePlaylistImporter",
                            )
                            val result = sumCls.getMethod("summarize", List::class.java)
                                .invoke(inst, scanned)
                            step("3. ${result.javaClass.getMethod("summary").invoke(result)}")

                            val added = icls.getMethod(
                                "importToPlaylist",
                                android.content.Context::class.java,
                                List::class.java,
                            ).invoke(inst, application, scanned) as Int
                            step("4. 写入歌单 $added 首（已去重）")

                            // 验证：读回歌单看前 5 条
                            val store = pub.miku.neuralstem.playlist.PlaylistStore(application)
                            val lists = store.load()
                            val def = lists.firstOrNull { it.id == store.defaultListId }
                            step("5. 歌单现在共 ${def?.tracks?.size ?: 0} 首")
                            def?.tracks?.takeLast(5)?.forEach { tr ->
                                step("   ${tr.title}  ←  ${tr.uri.take(60)}")
                            }
                        }.onFailure { step("ERR: $it") }
                        Log.i("TestCmd", "NETEASEIMPORT\n$sb")
                    }
                }
            }
            // ★avs3load：走**完整播放路径**（loadAndPlay → 状态机 → 解码 → doLoad）。
            //   这是验证「点歌能播」的端到端命令，与 avs3play 的区别：
            //   avs3play 只验证解码；avs3load 验证整条播放链路（含状态机转移）。
            //   a0 = 文件路径（支持 b64: 前缀）
            "avs3load" -> {
                if (a0 == null) {
                    Log.w("TestCmd", "avs3load 需要 a0=文件路径（或 b64:...）")
                } else {
                    val p = if (a0.startsWith("b64:")) {
                        runCatching {
                            String(
                                android.util.Base64.decode(
                                    a0.removePrefix("b64:"),
                                    android.util.Base64.DEFAULT,
                                ),
                                Charsets.UTF_8,
                            )
                        }.getOrNull()
                    } else a0
                    if (p == null) {
                        Log.w("TestCmd", "avs3load: 路径解码失败")
                    } else {
                        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                            // ★如果已经是带 scheme 的 uri（如 netease://、file://），
                            //   直接 parse；否则当成文件路径。
                            //   之前一律 Uri.fromFile(File(p)) 会把 "netease://..." 当**文件名**，
                            //   导致整条链路走错（实测踩到）。
                            val uri = if (p.contains("://")) {
                                Uri.parse(p)
                            } else {
                                Uri.fromFile(File(p))
                            }
                            Log.i("TestCmd", "AVS3LOAD start: $uri")
                            playerVm.loadAndPlay(uri, File(p).name)
                            // 监控状态机 60 秒，把转移过程写文件
                            val sb = StringBuilder()
                            var lastDesc = ""
                            val t0 = System.currentTimeMillis()
                            while (System.currentTimeMillis() - t0 < 90_000) {
                                val st = playerVm.state.value
                                val d = st.avs3Decode
                                val desc = when (d) {
                                    is Avs3Decode.Idle -> "Idle"
                                    is Avs3Decode.Running ->
                                        "Running(${d.percent}%${if (d.finishing) " 收尾" else ""})"
                                    is Avs3Decode.Failed -> "Failed(${d.message})"
                                }
                                if (desc != lastDesc) {
                                    sb.append("${(System.currentTimeMillis() - t0) / 1000}s  $desc")
                                        .append('\n')
                                    lastDesc = desc
                                    runCatching {
                                        File(filesDir, "ncmtest_result.txt")
                                            .writeText(sb.toString())
                                    }
                                }
                                // 已经播起来且解码态归零 → 提前结束
                                if (st.hasMedia && d is Avs3Decode.Idle && sb.isNotEmpty()) {
                                    sb.append("\n✓ 已交给播放器：file=${st.fileName}")
                                    sb.append("\n  uri=${st.currentUri}")
                                    sb.append("\n  isPlaying=${st.isPlaying} dur=${st.durationMs}ms")
                                    runCatching {
                                        File(filesDir, "ncmtest_result.txt")
                                            .writeText(sb.toString())
                                    }
                                    break
                                }
                                kotlinx.coroutines.delay(500)
                            }
                            Log.i("TestCmd", "AVS3LOAD done\n$sb")
                        }
                    }
                }
            }
            // ★avs3play：端到端验证「AVS3 → 解码 → 12ch 下混 → 立体声 WAV」
            //   与 avs3test 的区别：avs3test 只验证「能解出 PCM」，
            //   avs3play 验证「下混逻辑对不对」（输出立体声、能用 ffmpeg 验电平）。
            //   a0 = "auto"（自动取第一个 m4a）或具体路径
            //   a1 = 帧数限制（缺省全曲）
            "avs3play" -> {
                if (!BuildConfig.WITH_NCM) {
                    Log.w("TestCmd", "avs3play 不可用：未启用 NCM 模块")
                } else {
                    lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val sb = StringBuilder()
                        fun step(s: String) {
                            sb.append(s).append('\n')
                            runCatching {
                                File(filesDir, "ncmtest_result.txt").writeText(sb.toString())
                            }
                        }
                        runCatching {
                            // 1) 找文件：优先 a0，否则自动找第一个 m4a
                            // ★a0 支持 "b64:<base64>" 形式：文件名含空格/括号时,
                            //   `am start-service --es` 会把路径拆成多个参数。
                            //   先用 base64 编码再传，端内解回来。
                            val a0Decoded = if (a0 != null && a0.startsWith("b64:")) {
                                runCatching {
                                    String(
                                        android.util.Base64.decode(
                                            a0.removePrefix("b64:"),
                                            android.util.Base64.DEFAULT,
                                        ),
                                        Charsets.UTF_8,
                                    )
                                }.getOrNull()
                            } else {
                                a0
                            }
                            val path = when {
                                a0Decoded != null && a0Decoded != "auto" -> a0Decoded
                                else -> runCatching {
                                    val icls = Class.forName(
                                        "pub.miku.neuralstem.experimental.ncm.NcmImporter",
                                    )
                                    val inst = icls.getField("INSTANCE").get(null)
                                    val dirs = icls.getMethod("findSourceDirs").invoke(inst) as List<*>
                                    val d = dirs.firstOrNull() as? String
                                    val list = d?.let {
                                        icls.getMethod(
                                            "listNcm", String::class.java,
                                            Boolean::class.javaPrimitiveType,
                                        ).invoke(inst, it, true) as? List<*>
                                    }
                                    list?.firstOrNull { e ->
                                        (e!!.javaClass.getMethod("getExt").invoke(e) as String) == "m4a"
                                    }?.let { e ->
                                        e.javaClass.getMethod("getAbsolutePath").invoke(e) as String
                                    }
                                }.getOrNull()
                            }
                            if (path == null) {
                                step("❌ 找不到 m4a 文件")
                                return@launch
                            }
                            val srcName = File(path).name
                            step("1. 源文件：$srcName")

                            // ---- 缓存命中检查 ----
                            // 用 Shizuku 拿 size+mtime（App 无权限直读私有目录）
                            val importerCls = runCatching {
                                Class.forName("pub.miku.neuralstem.experimental.ncm.NcmImporter")
                            }.getOrNull()
                            val importerInst = importerCls?.getField("INSTANCE")?.get(null)
                            val stat = importerCls?.let {
                                runCatching {
                                    it.getMethod("statFor", String::class.java)
                                        .invoke(importerInst, path) as? LongArray
                                }.getOrNull()
                            }
                            val cacheCls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.Avs3PcmCache",
                            )
                            val cacheInst = cacheCls.getField("INSTANCE").get(null)
                            var cacheKey: String? = null
                            if (stat != null && stat.size >= 2) {
                                cacheKey = cacheCls.getMethod(
                                    "keyFor", String::class.java,
                                    Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                                ).invoke(cacheInst, path, stat[0], stat[1]) as String
                                val hit = cacheCls.getMethod(
                                    "get", android.content.Context::class.java, String::class.java,
                                ).invoke(cacheInst, application, cacheKey) as? File
                                if (hit != null) {
                                    step("2. ✅ 缓存命中：${hit.name}（${hit.length() / 1_048_576.0}MB）—— 跳过解码")
                                    step("   ⏱ 省下约 ${hit.length() / 1_048_576.0 / 46.0 * 42}秒 解码时间")
                                    // 直接存 Store，模拟点播
                                    step("3. uri = avs3pcm://$cacheKey（下次可直接播）")
                                    step("\n—— 缓存直接用原 WAV 文件，无需重新解码 ——")
                                    return@launch
                                }
                                step("2. 缓存未命中（key=${cacheKey}），开始解码")
                            } else {
                                step("2. 拿不到 size/mtime（Shizuku？），跳过缓存，直接解码")
                            }

                            // 2) 通过 Shizuku 拉回来（私有目录不能直读）
                            val bytes = runCatching {
                                val icls = Class.forName(
                                    "pub.miku.neuralstem.experimental.ncm.NcmImporter",
                                )
                                val inst = icls.getField("INSTANCE").get(null)
                                icls.getMethod(
                                    "readBytesViaShizuku", String::class.java,
                                ).invoke(inst, path) as? ByteArray
                            }.getOrNull()
                            if (bytes == null) {
                                step("❌ 读取失败（Shizuku 未授权？）")
                                return@launch
                            }
                            step("2. 已读取 ${bytes.size / 1_048_576.0}MB")

                            // 3) MP4 提取音频样本
                            val ecls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.Mp4TrackExtractor",
                            )
                            val einst = ecls.getField("INSTANCE").get(null)
                            val res = ecls.getMethod("extractSamples", ByteArray::class.java)
                                .invoke(einst, bytes)
                            if (res == null) {
                                step("❌ MP4 提取失败")
                                return@launch
                            }
                            @Suppress("UNCHECKED_CAST")
                            val samples = res.javaClass.getMethod("getSamples").invoke(res)
                                as List<ByteArray>
                            val durMs = res.javaClass.getMethod("durationMs").invoke(res) as Long
                            step("3. 提取 ${samples.size} 帧，${durMs}ms")

                            // 4) 解码 + 下混
                            val acls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.Avs3AudioDecoder",
                            )
                            acls.getConstructor().newInstance().let { dec ->
                                val opened = acls.getMethod("open").invoke(dec) as Boolean
                                if (!opened) {
                                    step("❌ 解码器不可用（没跑 tools/fetch-avs3.sh？）")
                                    return@launch
                                }
                                val initRc = acls.getMethod("initSequence", ByteArray::class.java)
                                    .invoke(dec, samples[0]) as Int
                                step("4. initSequence rc=$initRc")
                                if (initRc != 0) {
                                    step("❌ 初始化失败")
                                    return@launch
                                }

                                val limit = a1?.toIntOrNull() ?: samples.size
                                val use = samples.take(limit)
                                val t0 = System.currentTimeMillis()

                                val dcls = Class.forName(
                                    "pub.miku.neuralstem.experimental.ncm.Avs3PcmDecoder",
                                )
                                val dinst = dcls.getField("INSTANCE").get(null)
                                // 参数：(decoder, frames, headerBytes, sampleRate,
                                //        sourceChannels, downmix, onProgress, isCancelled)
                                val bs775 = Class.forName(
                                    "pub.miku.neuralstem.experimental.ncm.Avs3PcmDecoder\$Downmix",
                                ).enumConstants.first { it.toString() == "BS775" }
                                val result = dcls.getMethod(
                                    "decodeAll",
                                    acls, List::class.java, Int::class.javaPrimitiveType,
                                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                                    bs775.javaClass, Class.forName(
                                        "pub.miku.neuralstem.experimental.ncm.Avs3PcmDecoder\$ProgressListener",
                                    ), Function0::class.java,
                                ).invoke(
                                    dinst, dec, use, 7, 44100, 12, bs775, null,
                                    // isCancelled: () -> Boolean
                                    object : Function0<Boolean> {
                                        override fun invoke(): Boolean = false
                                    },
                                )
                                val ms = System.currentTimeMillis() - t0
                                if (result == null) {
                                    step("❌ 解码返回 null")
                                    return@launch
                                }
                                val rc = result.javaClass
                                val pcm = rc.getMethod("getPcm").invoke(result) as ByteArray
                                val ch = rc.getMethod("getChannels").invoke(result) as Int
                                val srcCh = rc.getMethod("getSourceChannels").invoke(result) as Int
                                val frames = rc.getMethod("getFrames").invoke(result) as Int
                                val skipped = rc.getMethod("getSkippedFrames").invoke(result) as Int
                                val outDur = rc.getMethod("getDurationMs").invoke(result) as Long
                                step("5. 解码完成：${ms}ms，源 ${srcCh}ch → 输出 ${ch}ch")
                                step("   pcm=${pcm.size / 1_048_576.0}MB frames=$frames dur=${outDur}ms skipped=$skipped")

                                // 6) 拼 WAV（同时用于：磁盘缓存 + Mac 侧听感验证）
                                //   走 Avs3WavWriter：头拼接只写一份，避免三处各写一套算错
                                val wavBytes = runCatching {
                                    val wcls = Class.forName(
                                        "pub.miku.neuralstem.experimental.ncm.Avs3WavWriter",
                                    )
                                    val winst = wcls.getField("INSTANCE").get(null)
                                    wcls.getMethod(
                                        "toWavBytes", ByteArray::class.java,
                                        Int::class.javaPrimitiveType,
                                        Int::class.javaPrimitiveType,
                                    ).invoke(winst, pcm, 44100, ch) as ByteArray
                                }.getOrNull()
                                if (wavBytes == null) {
                                    step("❌ WAV 拼接失败")
                                    return@launch
                                }
                                val wav = File(filesDir, "avs3_stereo.wav")
                                wav.writeBytes(wavBytes)
                                step("6. WAV → ${wav.name}（${wavBytes.size / 1_048_576.0}MB）")

                                // 6b) 写入磁盘缓存
                                if (cacheKey != null) {
                                    val limitBytes = SettingsRepository(application)
                                        .decodeCacheLimitBytes()
                                    val cached = runCatching {
                                        cacheCls.getMethod(
                                            "put",
                                            android.content.Context::class.java,
                                            String::class.java, ByteArray::class.java,
                                            Long::class.javaPrimitiveType,
                                        ).invoke(cacheInst, application, cacheKey, wavBytes, limitBytes)
                                            as? File
                                    }.getOrNull()
                                    if (cached != null) {
                                        val used = cacheCls.getMethod(
                                            "usedBytes", android.content.Context::class.java,
                                        ).invoke(cacheInst, application) as Long
                                        step(
                                            "6b. 已写入缓存（总占用 ${used / 1_048_576.0}MB / " +
                                                "上限 ${limitBytes / 1_073_741_824}GB）",
                                        )
                                    } else {
                                        step("6b. ⚠ 缓存写入失败")
                                    }
                                }

                                // 7) 存入 Store，拿 uri（下一步接播放器用）
                                val scls = Class.forName(
                                    "pub.miku.neuralstem.experimental.ncm.Avs3PcmStore",
                                )
                                val sinst = scls.getField("INSTANCE").get(null)
                                val ecls2 = Class.forName(
                                    "pub.miku.neuralstem.experimental.ncm.Avs3PcmStore\$Entry",
                                )
                                val key = "demo_${frames}"
                                val entry = ecls2.getConstructor(
                                    ByteArray::class.java, Int::class.javaPrimitiveType,
                                    Int::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                                ).newInstance(pcm, 44100, ch, outDur)
                                scls.getMethod(
                                    "put", String::class.java, ecls2,
                                ).invoke(sinst, key, entry)
                                step("7. Store key=$key，占用 ${scls.getMethod("usedMb").invoke(sinst)}MB")
                                step("8. uri = avs3pcm://$key")
                                runCatching { acls.getMethod("close").invoke(dec) }
                            }
                        }.onFailure {
                            step("ERR: ${it.javaClass.simpleName}: ${it.message}")
                            Log.e("TestCmd", "avs3play 失败", it)
                        }
                        Log.i("TestCmd", "AVS3PLAY\n$sb")
                    }
                }
            }
            // ★avs3test：端到端验证 AVS3 解码（ncm → m4a → 裸流 → PCM）
            //   a0 = .ncm 路径
            "avs3test" -> {
                if (!BuildConfig.WITH_NCM) {
                    Log.w("TestCmd", "avs3test 不可用：未启用 NCM 模块")
                } else if (a0 == null) {
                    Log.w("TestCmd", "avs3test 需要 a0=.ncm 路径")
                } else {
                    // ★a0 = "auto" → 自动取导入目录第一个 .ncm（避命令行空格）
                    val realPath = if (a0 == "auto") {
                        runCatching {
                            val icls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmImporter",
                            )
                            val inst = icls.getField("INSTANCE").get(null)
                            val dir = icls.getMethod(
                                "destDir", android.content.Context::class.java, String::class.java,
                            ).invoke(inst, application, "NCM") as File
                            dir.listFiles { f -> f.name.endsWith(".ncm", true) }
                                ?.firstOrNull()?.absolutePath
                        }.getOrNull()
                    } else a0
                    if (realPath == null) {
                        runCatching {
                            File(filesDir, "ncmtest_result.txt")
                                .writeText("ERR: auto 模式找不到 .ncm")
                        }
                    } else lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val sb = StringBuilder()
                        fun step(s: String) {
                            sb.append(s).append('\n')
                            runCatching {
                                File(filesDir, "ncmtest_result.txt").writeText(sb.toString())
                            }
                        }
                        runCatching {
                            val f = File(realPath)
                            step("1. file=${f.name} size=${f.length()} exists=${f.exists()}")

                            // --- 解密 NCM ---
                            val dcls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.NcmDecoder",
                            )
                            val dst = dcls.getField("INSTANCE").get(null)
                            val decoded = dcls.getMethod("decode", java.io.InputStream::class.java)
                                .invoke(dst, f.inputStream())
                            val audio = decoded.javaClass.getMethod("getAudioBytes")
                                .invoke(decoded) as ByteArray
                            val fmt = decoded.javaClass.getMethod("getFormat")
                                .invoke(decoded) as String
                            step("2. ncm decoded: fmt=$fmt bytes=${audio.size}")

                            // --- 提取 MP4 音频轨 ---
                            val ecls = Class.forName(
                                "pub.miku.neuralstem.experimental.ncm.Mp4TrackExtractor",
                            )
                            val einst = ecls.getField("INSTANCE").get(null)
                            val res = ecls.getMethod("extractSamples", ByteArray::class.java)
                                .invoke(einst, audio)
                            if (res == null) {
                                step("3. ❌ MP4 提取失败（无音频轨？）")
                            } else {
                                val codec = res.javaClass.getMethod("getCodecTag").invoke(res) as String
                                @Suppress("UNCHECKED_CAST")
                                val samples = res.javaClass.getMethod("getSamples").invoke(res) as List<ByteArray>
                                val durMs = res.javaClass.getMethod("durationMs").invoke(res) as Long
                                step("3. MP4 提取: codec=$codec samples=${samples.size} dur=${durMs}ms")
                                // ★诊断：打印前几帧的头字节与大小（判断是不是 sequence header）
                                samples.take(5).forEachIndexed { i, s ->
                                    step(
                                        "   frame[$i] ${s.size}B head=${
                                            s.take(12).joinToString(" ") { "%02x".format(it) }
                                        }",
                                    )
                                }

                                // --- AVS3 解码 ---
                                val acls = Class.forName(
                                    "pub.miku.neuralstem.experimental.ncm.Avs3AudioDecoder",
                                )
                                val dec = acls.getConstructor().newInstance()
                                // ★无论走到哪个分支，都要保证 native 句柄被释放（否则泄露 + 下次跑干扰）
                                try {
                                    // Kotlin 的 `val available` 编译后是 `getAvailable()`
                                    val avail = acls.getMethod("getAvailable").invoke(dec) as Boolean
                                    step("4. decoder available=$avail")
                                    if (!avail) {
                                        step("   ❌ AVS3 库不可用（仅 arm64-v8a）")
                                    } else {
                                        val opened = acls.getMethod("open").invoke(dec) as Boolean
                                        step("5. open=$opened")
                                        if (!opened) {
                                            step("   ❌ open 失败（nativeCreate 返回 0）")
                                        } else {
                                            // ★按官方顺序初始化：parse_header(1) → parse_header(0)
                                            //   返回值：0 = 成功，负数 = 失败（内部已按 rc==1 才算成功判定）
                                            val ph = acls.getMethod(
                                                "initSequence", ByteArray::class.java,
                                            ).invoke(dec, samples[0]) as Int
                                            step("5b. initSequence rc=$ph (0=成功)")
                                            if (ph != 0) {
                                                step("   ⚠ init 失败，解码已跳过")
                                            } else {
                                                decodeAndReport(acls, dec, samples, durMs, a1, sb)
                                                Log.i("TestCmd", "AVS3TEST\n$sb")
                                            }
                                        }
                                    }
                                } finally {
                                    // ★资源释放放在 finally：available=false / open=false /
                                    //   init 失败 / 中途抛异常 四种路径都会执行到这里。
                                    runCatching { acls.getMethod("close").invoke(dec) }
                                }
                            }
                        }.onFailure { step("ERR: $it") }
                        Log.i("TestCmd", "AVS3TEST\n$sb")
                    }
                }
            }
            // ★stem 顺序实证（NCC）：a0 = 测试音频绝对路径
            //   结果写日志 TAG=StemOrderProbe，并用 adb logcat -s StemOrderProbe 读。
            "ncccheck" -> if (a0 != null) {
                nccJob = lifecycleScope.launch {
                    val probe = StemOrderProbe(application)
                    Log.i("TestCmd", "ncccheck 开始：$a0（13 个实验模型，每个约需 5-20s）")
                    val results = probe.run(File(a0)) { done, total, id ->
                        Log.i("TestCmd", "ncccheck 进度 $done/$total $id")
                    }
                    // 汇总表（便于一眼看完）
                    Log.i("TestCmd", "===== NCC 实证结果 =====")
                    results.forEach { r ->
                        val flag = when {
                            r.error != null -> "ERR(${r.error})"
                            !r.confident -> "UNCERTAIN(margin=%.3f)".format(r.margin)
                            else -> "OK"
                        }
                        Log.i(
                            "TestCmd",
                            "${r.modelId}: same=%.3f swap=%.3f → ${r.verdict} [$flag]"
                                .format(r.nccSame, r.nccSwap),
                        )
                    }
                    Log.i("TestCmd", "===== NCC 实证完毕 =====")
                }
            } else Log.w("TestCmd", "ncccheck 需要 a0=音频路径")
            else -> Log.w("TestCmd", "未知命令: ${cmd.name}（--es cmd help 查看清单）")
        }
    }

    /**
     * ★AVS3 解码 + 统计 + 存证（`avs3test` 分支的实体部分）。
     *
     * 拆成独立方法而不是放在分支里，是因为那里已经是 3 层 lambda 嵌套，
     * 再塞逻辑会根本看不清括号归属。参数全用反射对象（Class/Method），
     * 保持 main 源集零编译期依赖。
     *
     * ## 两个不可变的约束
     * 1. **必须从 `samples[0]` 开始连续喂** —— AVS3 是有状态解码器，跳过前几帧
     *    会直接搞坏它内部参考帧/熵上下文，后面全是噪音。
     * 2. **只跑一轮** —— 之前 bug：先跑 `samples.take(60)` 再跑 `samples`，
     *    同一批数据被喂两遍，解码器状态被搞环 → 第 61 帧 native 崩溃。
     *
     * @param a1 帧数限制（`--es a1 200`），缺省 200
     */
    private fun decodeAndReport(
        acls: Class<*>,
        dec: Any,
        samples: List<ByteArray>,
        durMs: Long,
        a1: String?,
        sb: StringBuilder,
    ) {
        fun step(s: String) {
            sb.append(s).append('\n')
            runCatching { File(filesDir, "ncmtest_result.txt").writeText(sb.toString()) }
        }

        val decodeAll = acls.getMethod("decodeFrame", ByteArray::class.java)
        val limit = a1?.toIntOrNull() ?: 200
        val frames = samples.take(limit)
        val t0 = System.currentTimeMillis()
        var ok = 0
        var empty = 0
        var fail = 0
        var pcmBytes = 0L
        var firstChunk: ByteArray? = null
        var emptyHeadLogged = false
        val consumedList = ArrayList<Int>()
        val inLenList = ArrayList<Int>()

        /*
         * ★★ 关键修正（2026-10-26，实测坐实）：
         * `avs3_decode` 吃的是**纯帧载荷**，不包括帧头。
         *
         * 实测证据：MP4 每个样本 = 2415B（= 7B 帧头 + 2408B 载荷），
         * 而库返回 `lenConsumed = 2408` —— **恰好是去掉 7B 帧头后的长度**。
         * 之前我们把整份 2415B 喂进去，库只读前 2408B，
         * 于是每一帧都从「错位 7 字节」的位置开始解，自然全部是垃圾
         * （表现为满幅削波噪声，96.9% 样本贴 ±32767）。
         *
         * 另外根据官方 decoder.c，`Avs3InitDecoder` 里的 `bitsPerFrame`
         * **也不含** `NBITS_FRAME_HEADER_MC`，两边口径一致。
         */
        var headerBytes = -1
        for ((i, s) in frames.withIndex()) {
            // 首次调用时用库返回的 consumed 反推帧头长度，之后复用。
            val payload = if (headerBytes > 0 && s.size > headerBytes) {
                s.copyOfRange(headerBytes, s.size)
            } else {
                s
            }
            val pcm = decodeAll.invoke(dec, payload) as ByteArray?
            // ★把库实际消费的字节数也收下来（诊断帧边界用）。
            //   avs3_decode 不校验码流，bytesPerFrame 完全由帧头比特率决定，
            //   consumed 与 inLen 不相等就说明「帧头推出的帧长」与「实际样本切分」不自洽。
            inLenList.add(s.size)
            val consumed = runCatching {
                acls.getMethod("getLastConsumed").invoke(dec) as Int
            }.getOrDefault(-1)
            consumedList.add(consumed)
            // 首帧：拿 consumed 反推帧头长度（样本大小 - 库期望的载荷大小）
            if (headerBytes < 0 && consumed > 0 && s.size > consumed) {
                headerBytes = s.size - consumed
            }
            when {
                pcm == null -> fail++
                pcm.isEmpty() -> {
                    empty++
                    // ★前几帧空是正常的（含 sequence header），但若一开始就大量空
                    //   就要怀疑 access unit 切错了 —— 记一行头信息供人判断。
                    if (!emptyHeadLogged && i < 3) {
                        emptyHeadLogged = true
                        step(
                            "   frame[" + i + "] EMPTY（native 返回 0=无输出/DATA_NOT_ENOUGH）" +
                                " inLen=" + s.size + "B head=" +
                                s.take(9).joinToString(" ") { "%02x".format(it) },
                        )
                    }
                }
                else -> {
                    ok++
                    pcmBytes += pcm.size
                    if (firstChunk == null) firstChunk = pcm
                }
            }
        }
        val costMs = System.currentTimeMillis() - t0
        val audioSec = durMs / 1000.0
        val rtf = if (costMs > 0) audioSec / (costMs / 1000.0) else 0.0

        step("6. 解码: frames=${frames.size} ok=$ok empty=$empty fail=$fail")
        step("   pcmBytes=$pcmBytes")
        step("   cost=${costMs}ms audio=${durMs}ms RTF=${"%.2f".format(rtf)}×")

        // ★帧边界诊断：avs3_decode 不校验码流，bytesPerFrame 完全由帧头比特率决定。
        //   consumed == inLen == 2422 ⇒ 切分正确；否则帧头与样本切分不自洽，
        //   会导致 decoder 把垃圾当码流解 → 输出满幅削波噪声。
        if (consumedList.isNotEmpty()) {
            val firstC = consumedList.first()
            val firstIn = inLenList.first()
            val allSame = consumedList.distinct().size == 1
            step(
                "7. 帧边界: consumed=${firstC}B 样本=${firstIn}B 推断帧头=${headerBytes}B 全部相同=$allSame",
            )
            if (headerBytes > 0) {
                step("   ✓ 已按 ${headerBytes}B 帧头切离：喂给库的载荷 = ${firstIn - headerBytes}B = 库期望的 $firstC B")
            }
        }

        // ★推断声道数：pcmBytes / 帧数 / frameLength。
        //   包一层非空判断，否则全空帧时会除零（且 Kotlin 里 Int 除零是抛异常）。
        val outFrames = if (ok > 0) ok else 0
        if (outFrames > 0 && pcmBytes > 0) {
            val avgBytes = pcmBytes.toDouble() / outFrames
            step("   avgFramePCM=${avgBytes.toInt()}B")
            for (fl in intArrayOf(1024, 2048)) {
                step(
                    "   若 frameLength=$fl → 反推声道 = ${
                        "%.2f".format(avgBytes / (fl * 2))
                    }（12ch 应为 ${12 * fl * 2}B/帧）",
                )
            }
            // 首帧按各声道数假设的采样点数（b/2/声道数）
            firstChunk?.let { f ->
                step(
                    "   首帧 ${f.size}B → samples: 2ch=${
                        f.size / 4
                    } 6ch=${f.size / 12} 8ch=${f.size / 16} 10ch=${f.size / 20} 12ch=${f.size / 24}",
                )
                val nz = f.count { it != 0.toByte() }
                step(
                    "   首帧 head=${f.take(16).joinToString(" ") { "%02x".format(it) }}",
                )
                step(
                    "   首帧 nonZero=$nz/${f.size} = ${
                        "%.1f".format(nz * 100.0 / f.size)
                    }%${if (nz == 0) "（全零：解码器未真正出音）" else ""}",
                )
            }
        } else if (pcmBytes > 0) {
            // ok==0 但 pcmBytes>0 不可能，这里只是防御；写上便于发现异常。
            step("   ⚠ ok=$ok 但 pcmBytes=$pcmBytes，计数异常")
        }

        // ★写一个可播的 probe wav：固定按 48kHz 假设 + 声道数按每帧字节数反推。
        //   目的是能 `adb pull` 出来直接在 Mac 上听，而不是只看数字。
        if (pcmBytes > 0) {
            val chBytes = (pcmBytes / frames.size).toInt()
            val framesInPcm = (pcmBytes / (2 * maxOf(1, guessChannels(chBytes)))).toInt()
            step("   probe: 按 48kHz 输出前 $framesInPcm 帧（约 ${framesInPcm / 48000.0}s）")
            runCatching {
                writeProbeWav(pcmBytes, frames, decodeAll, dec, headerBytes)
                step("   probe wav → filesDir/avs3_probe.wav")
            }.onFailure { step("   probe wav 失败: $it") }
        }
    }

    /**
     * 把 PCM 写成 `files/avs3_probe.wav`，方便直接 `adb pull` 到 Mac 上播。
     *
     * ★声道数是**猜**的：官方库没导出声道信息（`Avs3DecoderLibGetConfig` 不在 ABI 里），
     *   只能从「每帧字节数 / 2 / frameLength」反推。这里取 1024 作为 frameLength 假设，
     *   因为 AVS3-P3 主流是 1024。猜错的话听感会是变速/变调，但能立刻听出「有没有声音」。
     */
    private fun writeProbeWav(
        pcmBytes: Long,
        frames: List<ByteArray>,
        decodeAll: java.lang.reflect.Method,
        dec: Any,
        headerBytes: Int,
    ) {
        /*
         * ★采样率必须是 44100（2026-10-26 实测）：
         * `avs3SamplingRateTable` = {192000, 96000, 48000, 44100, 32000, ...}，
         * 本文件的 samplingRateIdx=3 → **44100**。
         * 之前硬编码 48000 → 导出时长被拉长 8.8%（音高偏低）。
         */
        val sampleRate = 44100
        val chGuess = guessChannels((pcmBytes / frames.size).toInt())
        // ★整首导出（之前只取 2 秒，不够判断是不是这首歌）。
        //   一首 2分10秒 的 12ch/44100 约 **138MB**。
        //   ⚠ 不能用 ByteArrayOutputStream 累加：它扩容要 copy + 翻倍，
        //   130MB 峰值翻倍很容易 OOM。改为「先按已知帧数算好精确大小，
        //   再一次性分配 + 用 System.arraycopy 填」。
        val perFrame = (pcmBytes / frames.size).toInt()   // 每帧 PCM 字节
        if (perFrame <= 0) return
        val total = perFrame * frames.size
        if (total <= 0) return
        val buf = ByteArray(total)
        var off = 0
        for (s in frames) {
            // ★同样要跳帧头（见 decodeAndReport 里的说明）
            val payload = if (headerBytes > 0 && s.size > headerBytes) {
                s.copyOfRange(headerBytes, s.size)
            } else {
                s
            }
            val chunk = decodeAll.invoke(dec, payload) as ByteArray?
            if (chunk == null || chunk.isEmpty()) continue
            val n = minOf(chunk.size, total - off)
            if (n <= 0) break
            System.arraycopy(chunk, 0, buf, off, n)
            off += n
        }
        if (off == 0) return
        File(filesDir, "avs3_probe.wav").outputStream().use { out ->
            val dataLen = off
            val hdr = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
            hdr.putInt(36 + dataLen)
            hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
            hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
            hdr.putInt(16)                                   // PCM 格式块大小
            hdr.putShort(1)                                  // PCM
            hdr.putShort(chGuess.toShort())                  // 声道数
            hdr.putInt(sampleRate)
            hdr.putInt(sampleRate * chGuess * 2)             // 字节率
            hdr.putShort((chGuess * 2).toShort())            // 块对齐
            hdr.putShort(16)                                 // 位深
            hdr.put("data".toByteArray(Charsets.US_ASCII))
            hdr.putInt(dataLen)
            out.write(hdr.array())
            out.write(buf, 0, off)
        }
        Log.i("TestCmd", "avs3_probe.wav: $off bytes, ${chGuess}ch@$sampleRate")
    }

    /**
     * 从「每帧 PCM 字节数」反推声道数（在最接近的候选里选）。
     *
     * 每帧字节 = 声道数 × frameLength × 2。frameLength 取 1024（AVS3-P3 主流），
     * 即 frameLenHint = 2048 B/声道/帧。候选声道用规范里的 2/6/8/10/12/24 几档，
     * 取相对误差最小的那个 —— 只能猜，不能保证（库没暴露 config）。
     */
    private fun guessChannels(bytesPerFrame: Int): Int {
        if (bytesPerFrame <= 0) return 2
        val frameLenHint = 1024 * 2
        val chans = intArrayOf(2, 6, 8, 10, 12, 24)
        var best = 2
        var bestErr = Double.MAX_VALUE
        for (ch in chans) {
            val expected = ch * frameLenHint
            val err = kotlin.math.abs(expected - bytesPerFrame).toDouble() / expected
            if (err < bestErr) {
                bestErr = err
                best = ch
            }
        }
        return best
    }
}