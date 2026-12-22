## v0.4.25（进行中，2026-12-22）：静态 review B1 收尾（D-4–D-8）

- **D-4**：`StemMixer` 的 `AudioTrack.write == 0` 不再当成功（旧实现 framePos+=0 → 同块空转）。
  bypass 与 Sonic 两条分支都加 `zeroWriteStreak`（sleep 10ms，连续 5 次重建 sink 并 play）；
  `FakeAudioSink` 加 zero 注入；新增 2 条 JVM 测试（双方都过）。
- **D-5**：暂停态开分离开关不再强制起播。`loadMultiTrack(..., preservePaused=false)` 默认保持旧行为；
  开关路径（AppShell bridge / toggleSeparation）传 true，记录 `wasPlaying`；ACTIVE 快照后若此前
  暂停 → `userPausedDuringEdge=true` + `CMD_PAUSE`。真机：单轨 pwr=false → 开关 on → phase=ACTIVE
  后 pwr=false，并出现 `D-5: … CMD_PAUSE`。
- **D-6**：`MultiTrackController.declaredDurationMs` 加 `@Volatile`。
- **D-7**：`StemExporter.copyViaMediaStore` 检查 `IS_PENDING=0` 的 `update()` 返回行数；
  <=0 抛错走 catch 删 pending 行，不再“写入成功但文件不可见”。
- **D-8**：清理 `toggleSeparation()` / `exitMultiTrack()` 的孤儿 KDoc；同步 `UI_STATE_MAP.md`
  （phase、开关条目、单真源段）、`REMEDIATION_STATUS.md` 基线；修正 `NcmImporter` 注释里
  过时的 `sh -c` 推荐（现实现是反射 newProcess(String[]) argv）。
- JVM **554/0**（+2 D-4 测试）。D-5 真机验证；D-4/D-6/D-7 未设备级故障注入（D-4 有 JVM fake sink）。

## v0.4.24（2026-12-22）：状态统一重构（Phase 0–4）

- 从 v0.4.23 main 新建 `refactor/state-unification`，重新落下
  `isMultiTrackLoaded` 收归（上一版 hotfix 没含它）：`private val … get() = session.isMultiTrack`；
  删掉所有手写布尔赋值；`loadMultiTrack` 在 `sendMtCommand` 前先 `session.syncMode(MultiTrack)`；
  `withDerived` 里不再手写 `isMultiTrack`。
- **D-3 收口**：`PlayerViewModel` 不再引用 `SeparationRepository`。
  `toggleSeparation(false)` 不再自己 `repo.cancel()`（EDGE 的取消由 AppShell 的开关 off →
  `separationDomain.cancel()` 负责）；`clearCurrent` 同样删掉 repo.cancel，留 Domain.cancel + edgeSession.abort。
  新增 `SeparationStateOwnershipTest` 源码门禁：VM 里出现 `SeparationRepository` 即失败。
- **D-2**：`loadMultiTrack` 遇到 `alive.size != stems.size` 时**整组拒绝**：清 `lastStems`、
  发 `_userMessage`（「部分分轨文件缺失（缺 N 个）…请重新分离」）、直接 return，不再换用
  残缺的 alive 集合；`toggleSeparation(true)` 同样 return false（随后 AppShell 按“无结果”
  自动跳分离页重开 EDGE）。新增 `sep_partial_stems_missing`（zh/en）。
- **D-1**：新增 `StemResultIndex`（SharedPreferences per track uri → JSON [{id,label,path}]）：
  `loadMultiTrack` 成功后 `remember(uri)`；`toggleSeparation(true)` 在 `lastStems` 为空时
  `lookup(uri)`，内部用 `StemAvailability.allAlive` 校验文件仍在（失效即删索引）。
  `invalidateStemCacheReferences` 与 D-2 的 partial 分支会 forget。新增 `StemResultIndexCodecTest`
  （2 条）。
- JVM **544/0**。真机 BF00A（debug+testHooks）：建立索引 → force-stop 重启 → 点开关日志
  `toggleSeparation(true): 磁盘索引恢复 2 stems` → 仅 1 次 loadMultiTrack → `mode=MultiTrack`；
  **无 startEngine**。删掉索引里的一个 stem 再重启点开关 → `StemIndex: lookup: stale … removed`
  → `无分离结果 → 需先分离` → autoStart EDGE。

- **Phase 2：显式多轨阶段**（不再用 tracksJson 的 null / "[]" / 非空猜谜）：
  - `MultiTrackSession.MultiTrackPhase { INACTIVE, LOADING, ACTIVE }` + `KEY_MT_PHASE`；
  - Service 的 phase 由 `coordinator.loadPending / active` 映射；`SnapshotPublisher` **每次**写 phase
    （LOADING 也推），非 ACTIVE 不写 tracks/mix 数据；`PlayerCommandHandler` 在 loadDisk/loadStream
    受理后立刻 `onTracksChanged()` → LOADING 快照；
  - `PlayerViewModel`：`parseMultiTrackPhase` + `resolveTracksSnapshotAction(phase, tracks)`；
    LOADING / 缺键 / ACTIVE 空轨 → KEEP，INACTIVE → CLEAR；`lastSnapshotSignature` 为
    `phase|tracksJson`；旧三态判定与旧 `lastTracksJson` 删除；`TracksSnapshotActionTest` 改成
    phase 矩阵（7 条）；
  - `loadMultiTrack` / `loadEdgeMultiTrack` 在 `session.syncMode(MultiTrack)` 后立刻 `pushDerived()`
    （否则 Phase LOADING 快照先到时会看到 state.isMultiTrack 还是 false）；
  - JVM **546/0**；真机日志 `phase=LOADING → 保持现状 (tracks=0)`（该行 mt=true）→
    `phase=ACTIVE 2 轨 (inMultiTrack=true)`；OFF → `phase=INACTIVE` → Single；clear-task 仍原曲。

- **Phase 3：Domain attachment 等 Service 确认**：
  - `SeparationDomain.loadStems` 在 `bridge.loadStems` 返回 true 后**不再**发 `StemsLoaded`
    （只是 accepted）；`PlayerViewModel` 收到 `phase=ACTIVE` 的 SET_MULTI 后，才
    `onExternalPlaybackStemsLoaded(files)` → `Domain.StemsLoaded`。job 为空（D-1 索引恢复）
    走 `External.PlaybackStemsLoaded` 兼容分支。
  - `onStemsLoaded` 现在要求 `job.files.paths == e.files.paths`，过期/换 job 的确认被忽略。
  - AppShell 的 3 处直接 `loadMultiTrack` 后立即确认已删除；改为
    `separationDomain.onPlaybackStemsLoadRequested()`（`External.PlaybackStemsLoadRequested`）
    ——只标 `autoAttachAttemptedFor`、**不接 attachment**，防 coverage tick 再发 LoadStems。
    （实测这条是必需的：去掉乐观确认后，EDGE gate 后出现 2 次 loadMultiTrack；加回后为 1。）
  - JVM **548/0**（新增“载入请求只标 attempted 不 attach”“文件组不匹配的确认忽略”测试）。
  - 真机：EDGE gate → `confirm playback stems: files=2 job=1` → attachment 确认成功（after 100ms
    `attachment=true job=1 op=null`）→ OFF / Single；D-1 索引路径（job=null）同样确认后 Loaded。

- **Phase 4：glue 测试 + 收尾**：`TracksSnapshotGlueTest`（3 条纯序列：LOADING 保留乐观态、
  duplicate ACTIVE 幂等、缺 phase/ACTIVE 空轨不动 mode）；`SeparationControllerTest`
  补 `loadStems_waits_for_confirmation_and_rejects_mismatched_files`（LoadStems 后仍 None；
  文件组不符的确认忽略；匹配确认后 Loaded 且 operation=null；重复确认幂等）。
  JVM **552/0**。最终全量 A1–A7 真机回归 + 版本身份链见 v0.4.24 release。

## v0.4.23（2026-12-21）：EDGE 运行中 clearCurrent 卡「分离中 0%」hotfix

真机复测 v0.4.22 时发现（EDGE 运行中执行 `clear`）：v0.4.22 把正常 ServiceLost 误报堵掉后，
`clearCurrent()` 仍然只调 `repo.cancel()`、绕过 Domain → repo 的 Cancelled 到达时 job 仍 Running，
reducer 的 JobStopped 只接受 Stopping → 被忽略 → 分离页永远「分离中 0%」。
（v0.4.21 会误报「分离服务丢失」硬转 Failed，同样是错的。）

修：`clearCurrent()` 先 `separationDomain.cancel()`；`onJobStopped` 接受任意非终态 job
（repo 已经停的事实）；新增 `jobStopped_from_external_cancel_clears_running_job` 单测。
**不含** `refactor/session-state-single-source` 分支上的 `isMultiTrackLoaded` 收归重构，
那部分留待后续版本。

JVM **541/0**；真机 BF00A：EDGE 中 `clear` 后 SepUI idle busy=false；切歌正常回 Single。

## v0.4.22（2026-12-20）：状态同步修复（静态分析 + 真机复现）

用 `-PtestHooks=true -PdebugReleaseSigning=true` 的 debug 包（可覆盖安装 release、数据保留）
在 BF00A / Android 16 上复现并修复：

- **缺失的 tracks 快照把 mode 写成 Single**：`applyTracksSnapshot()` 对 KEEP（json==null）也
  `syncMode(Single)`，随后 `applyEqSnapshot → withDerived` 把 `state.isMultiTrack` 打回 false
  （多轨还在响，开关显示原曲）。现在只有 SET_MULTI / CLEAR 才改写 mode
  （抽出 `tracksSnapshotSessionMode()` + JVM 测试）。
- **退出多轨后 extras 残留旧 tracksJson**：`SnapshotPublisher` 只在 `d != null` 时 put、从不
  remove；Activity 重建后的新 VM 收到一次后续推送（如切 EQ）就把旧多轨当当前态。现在
  `d == null` 时清掉 tracks/original/speed/mix 的**全部**键（200ms tick 的 else 也清）。
- **EDGE 自动切轨两个 owner**：Domain 的 `CoverageUpdated/JobFinished → LoadStems` 与 AppShell
  的旧 edge effect 同时触发（真机日志两次 loadMultiTrack 相隔 230ms）。现在 AppShell 挂载后
  回报 `PlaybackStemsLoaded`，reducer 发现同 job 已 attach 不再发 LoadStems。
  同时修了 State/Gate 两条 StateFlow 的撕裂缝：新会话 state=Preparing 时旧 gate=Finished 还在
  组合里 → 立刻误切多轨；ready 现在还要求 state 处于产出态。
- **关开关取消 EDGE 却被误报「分离服务丢失」**：AppShell 的 off 直接 repo.cancel 绕过 Domain；
  Service.onDestroy 的 ServiceLost 又先于 repo 的 Cancelled 到达 → job 被标 Failed。现在
  AppShell 先 `separationDomain.cancel(edgeJob)` 再 detach；Service 正常 stop（stopped=true）
  不再报 ServiceLost；reducer 对 Stopping 的 ServiceLost 忽略（交给 JobStopped / watchdog）。
- **Activity 重建后旧 Finished gate 又把用户切回已关闭的多轨**：`switchedSessionKey` 是
  Activity 本地的，不查 Domain 的 `autoAttachSuppressedFor`。新增
  `SeparationGuards.edgeAutoAttachSuppressed()` 并在 AppShell 自动切轨前检查。

真机复测：EDGE 自动切只 load 一次；关开关后 idle 无错误提示；clear-task 重建后保持原曲；
退出后重建 + eq 不再变出假多轨。JVM **540/0**（+6）。

## v0.4.20（2026-12-13）：静态分析后的修复（判定层）

连续几版都在改"开关/attach"，但真机始终是"分离完成、开关原曲"。把状态链完整走了一遍：

UI 开关 → AppShell → Domain.attach → LoadStems → PlayerViewModel.loadMultiTrack → session.syncMode
                         ↘ 分离完成事件 → SpikeViewModel.pendingCompletion → SeparationScreen
                           → AppShell.playStems2 → **separationMatchesCurrent()** ← 这里被丢弃

`separationMatchesCurrent()` 比较的是"点击分离时记下的 target uri"；自动路径与进程重启后
target 为空 → 判定失败 → 完成事件只弹"已切歌"，永远不进多轨。前几版改的都是它**后面**的
环节，所以怎么看都"没修好"。

修复：判定改为 `separationMatchesCurrent() || SeparationDomain.resultBelongsToCurrent()`，
后者直接看 Domain 的 job（含 v0.4.15 的 key 规范化与 v0.4.17 的守卫）。另加显式的
「进入多轨播放」按钮作为兜底。

JVM **534/0**。

## v0.4.15（2026-12-13）：job 的 TrackKey 规范化（自动挂载失败的根因）

v0.4.14 的整行点击生效了：点开关会跳分离页，分离也"完成"了 —— 但完成后开关仍是原曲。
说明 `onJobFinished` 的自动 `LoadStems` 没触发。根因是 **TrackKey 不相等**：

- 生产方（`SpikeViewModel.startOption/startSeparature` 等）用 `TrackKey(ownerUri ?: "", 0L)`，
  ownerUri 缺失时是**空 uri**；
- `currentTrackKey` 是 `TrackKey(uri, 0L)`；
- reducer 用 `s.currentTrackKey == job.trackKey`（data class 全等）判断"同一首" → 永远 false
  → canAttach / 自动挂载全部静默失败。

修复：`onStart` 里若 `currentTrackKey` 已知，就把请求/job 的 TrackKey 规范成它。
JVM **534/0**（含 reducer 的"另一首"用例）。

## v0.4.14（2026-12-13）：开关交互改为整行点击 + 确定的动作

真机再复现：点了开关既不改状态、也不弹提示、连日志都没有 —— 说明点击根本没进
`onCheckedChange`（同页的播放按钮、下方的「去分离页」链接都正常）。

- **交互改到整行**：播放器页与分离页的开关 Row 加 `Modifier.clickable`，
  `Switch` 改成 `onCheckedChange = null` 只做展示。点击区域更大，也不再依赖
  Switch 自己的 pointer input。
- **开 = 去分离页并开始分离**：去掉 tryAttach/toggleSeparation 的隐式分支
  （它们可能"返回成功但状态不变"，正是之前"点了没反应"的来源）。有缓存则秒完成，
  完成后 Domain 自动 LoadStems 进多轨；无缓存就正常开始分离，进度可见。
- JVM **534/0**。

## v0.4.13（2026-12-13）：分离开关点了没反应（真正的修复）

v0.4.12 只把开关从"禁用"改成"可点"，真机仍是点了没反应。继续查下去：

- **Domain 的 attach 被静默拒绝**：AppShell 用自己那份较弱的判断（只看 uri）就调 `attach()`，
  而 Domain 的 `canAttach()` 还要求 TrackKey 全等、attachment 不是同一 job 的 Loaded 等。
  两边不一致时 `attach()` 什么都没做，也没有提示。
  → 改用 `SeparationDomain.tryAttach()`（Domain 自己的判据）。
- **冷启动没有 job**：进程重启后 job / lastStems 都是内存态，磁盘上明明有完整缓存，
  开关却只能"回分离页再跑一次"。
  → 两条都不行时，开关**直接跳分离页并自动开始**分离；缓存命中是毫秒级，
  完成后 Domain 自动 LoadStems 进多轨。用户视角：点一下开关，等一下就进多轨。

过程中踩的坑：`PlayerViewModel` 里本来想直接用 `CurrentTrackBridge.toFile` 做缓存恢复，
但它是 `suspend`，且 `lastStems` 的类型是 `List<Triple<...>>` 而非 `List<File>` ——
本地增量编译没报，CI clean build 才报。已回退该方案，改用 UI 路径复用（不新增跨层依赖）。

JVM **534/0**；真机验证。

## v0.4.12（2026-12-13）：修「分离开关点不动」

真机实报：播放页显示两个 stem 的波形，但分离开关是关的、点不动。

- **根因**：开关的 `enabled` 用「edge 进度非空且未切多轨」判断"分离进行中"。
  进程重启或边分离中断后该进度值残留，开关被**永久禁用**，点了没有任何反馈。
  分离页用 `busy` 判断，同理残留。
- **修复**：两处开关都不再按这些易残留的值禁用；点失败统一走已有的「无分离结果」
  提示条（带"去分离页"动作，页面会自动开始分离，缓存命中时可秒完成）。
- **兜底**：`domainToggleSeparation(true)` 在 Domain 无 job 可附着时（job 是内存态），
  先试 `PlayerViewModel.toggleSeparation(true)`（edge 自动切轨路径不经过 Domain.attach）。
- JVM **534/0**；真机复测：缓存结果在重启后可通过开关 → 提示 → 分离页（缓存命中）恢复多轨。

## v0.4.11（2026-12-10）：模型库下载源标签不再截断

- 英文 `HuggingFace (official)` / `hf-mirror (China mirror)` 在 720dp 宽的机型上被 chip 截断
  （显示成 `hf-mir`）。缩短为 `HuggingFace` / `hf-mirror`；中文文案不变。
- JVM **534/0**。

## v0.4.10（2026-12-10）：错误路径文案收尾

- **分离失败不再直接抛中文异常给用户**：domain 在 repo 失败时记日志、UI 显示本地化的
  `Separation failed`；域内已知原因（缺输入/播放器未就绪/载入失败）继续给具体文案。
- **AVS3/NCM 桥接**：`Prepared.Failed` 的「此构建未包含 NCM 支持 / AVS3 解码器 /
  解码失败 / 未知返回类型」等改为资源（`Application` 已在作用域内）。
- **歌单标题徽章**：`TrackTitleFormatter` 不再返回中文字串，改为 `Badge` 枚举，
  UI 用 `stringResource` 渲染（`[需解码]/[加密]/[未知]` ↔ `[needs decoding]/[encrypted]/[unknown]`）。
- **默认歌单名**：按界面语言生成（新装用户）；已有歌单在加载时规范为当前语言名。
- 分离页失败兜底文案走资源。
- JVM **534/0**；测试改为断言枚举/资源 id。

## v0.4.9（2026-12-10）：界面文案本地化（第二轮，彻底）

- 模型目录从「中文字符串字段」改为 **`@StringRes` 资源**：显示名、许可短名、许可详情全部双语；
  UI 通过 `stringResource(...)` 渲染，`ModelCatalogTest` 改为断言资源 id（比断言中文字串更稳）。
- 模型库：下载源标签（自动/HuggingFace/hf-mirror）、"本机 x×" 实测提示、分组提示全部双语。
- 通知：分离前台服务「准备中… / 分离中 x%」走资源。
- 歌单：保存失败、跳过 AVS3、导入文件夹默认名、AppShell 的"分离完成但你已切歌"提示双语。
- 分离域：`SeparationEffect.Notify` 改为携带 `@StringRes`（或纯文本），域在 `app.getString` 处解析；
  `SeparationMessages` 11 条与「分离完成」提示全部资源化。
- 下载器错误（DNS/超时/SHA/重定向/重命名等）双语。
- 英文 stem 名 `Accompaniment` → `Backing`（72dp 标签列内不再省略/折行）。
- JVM **534/0**。

## v0.4.8（2026-12-10）：英文分轨名换行

- 真机复核 v0.4.7 时发现：英文 `Accompaniment` 在混音页被挤成两行（标签列固定 72dp）。
- 修：标签改为 `widthIn(72dp..120dp)` + 单行省略；中文两字标签布局不变。
- 验证：JVM **534/0**；真机英文界面复核。

## v0.4.7（2026-12-10）：界面文案本地化

- **英文界面残留中文**（真机截图时发现）：
  - 分离页「First 19 秒 not separated」——`formatDuration` 硬编码「小时/分/秒」；
  - 混音/分离页的 stem 名「人声/伴奏/鼓/贝斯/其他」——`AppShell.stemLabel` 写死。
- 修：两者都改为 string resources（`values/` 与 `values-en/`），中文文案不变；
  `formatDuration` 改为 `@Composable` + `stringResource`。
- 验证：JVM **534/0**；CI 三 job 全绿；真机（BLUEFOX BF00A / Android 16）英文界面复核。
- 已知残留：模型目录里的模型显示名仍是中文（如「Spleeter 2 轨（人声 + 伴奏）」），
  属于数据/品牌名，另行处理。

## v0.4.6（2026-12-09）：PCM 竞态收尾 + ARM64 本机构建 + 课程报告

- **发布**：GitHub Release v0.4.6，三个 APK（arm64 / universal / x86_64）；JVM **534/0**。
- **PCM 缓存 adopt 竞态收尾**（两条同源缺陷，均带回归测试）：
  1. adopt 覆盖 `Decoding` 后，旧解码器在 `shouldPublish=false` 分支删掉了 adopt 刚登记的文件；
  2. `fail()` 从 `entries` 反查 session，entry 被 adopt 换成 `Ready` 后直接 return →
     **session 永久挂起**（`acquireLease` 裸 `await`，分离流程卡死）。
- **测试**：adopt 竞态测试的 `await` 补 2 s 超时——`fail()` 若回归，CI 会在 2 s 内红，
  而不是挂到 45 分钟 job 超时。
- **CI**：新增 `unit-test-arm64`（`ubuntu-24.04-arm`），用 `scripts/local-build-arm64.sh`
  从零搭 ARM64 工具链跑同一套单测（约 3.7 分钟）；x86-64 与 ARM64 双跑。
- **工具链**：`scripts/local-build-arm64.sh`——镜像替换、QEMU 跑 x86-64 `aapt2`、
  手写 SDK `package.xml`、固定 JDK 21。ARM64 job 首跑即暴露两个脚本缺陷（漏建 SDK 子目录、
  runner PATH 上的旧 JDK），均已修。
- **文档**：新增课程报告 `docs/COURSE_REPORT.md`（三张 TikZ/Graphviz 图）；修正
  `docs/LICENSING.md` 的许可口径（v0.4.0 起 GPL-3.0-or-later）、README 许可证徽章、
  测试基线 529 → 534；对报告引用的文献、法条与许可陈述做了一轮事实核查。

### v0.4.6 修复记录：fail() 挂起 + rename 覆盖窗口

- 审查发现（同源）：`fail()` 从 `entries` 反查 `Decoding` 拿 session；若 entry 已被
  `adopt()` 换成 `Ready`，直接 return → **session 永久挂起**（`acquireLease` 裸 `await`，
  分离流程卡死）。修：`fail(session, ...)` 直接传 session，无论 entry 状态都 `session.fail()`。
- 顺带把"entry 是否仍 Decoding"的判断提到 `rename` 之前：旧解码器不再覆盖 adopt 登记的文件
  （避免白解一遍 / 坏文件覆盖好文件）。
- 新增 `PcmStoreAdoptFailRaceTest`（解码中 adopt → 解码失败 → session 在 2s 内返回 null，
  不挂起；adopt 文件仍在）。JVM **534/0**。

### v0.4.6 修复记录：adopt 与 Decoding 时序修复

- 审查发现（真问题）：`adopt()` 会把正在 `Decoding` 的 entry 直接换成 `Ready`；
  旧解码器完成后走 `shouldPublish=false` 分支**无条件删除 finalFile**，
  删掉的正是 adopt 刚登记的文件 → Ready 指向不存在文件、白解一遍。
- 修：`shouldPublish=false` 时若当前 entry 已是 Ready 且指向**同一 finalFile** 则不删。
- 顺带：adopt 失败时调用方清理临时 WAV（此前留几十 MB）；copy 回退失败时删半截 finalFile。
- 新增 `PcmStoreAdoptRaceTest`（挂起 decoder → 解码中 adopt → 放行 → 断言 adopt 文件仍
  存在且 prepare 命中）。JVM **533/0**。

## v0.4.5：PcmStore.adopt 加固 + 测试

- 审查发现 `adopt`（波形一次解码的新缓存入口）三个缺口，已修：
  1. **copy 回退后复检**：rename 失败走 copy 时，copy 后必须再 `isCompleteWav`，
     否则部分写入会被登记为 Ready → 播放/分离读到坏 PCM。
  2. **copy/rename 失败返回 null**（不再静默吞掉）。
  3. `WaveformExtractor` 校验 adopt 返回值（失败仅日志，波形不受影响）。
- 新增 `PcmStoreAdoptTest`（3 条）：完整 WAV 登记后缓存命中、垃圾字节拒绝、
  重复 adopt 覆盖后仍可命中。JVM **532/0**。

## v0.4.5：波形流式体验重做 + 导入拦截补齐

- **加载中跳变**：`resetKey` 去掉 durationMs（duration 从 0→真实值不再重置平滑）；
  duration 加稳定化（>1s 才更新）；duration 未就绪不画波形（不再拿已解码时长兜底）。
- **切歌串台**：`PcmDecodePipeline.decode` 加 `selfJob` 取消检查——
  切歌后旧解码立即停止（此前旧歌 onProgress 继续 emit，把波形叠到新歌上）。
- **加载颗粒感**：流式 emit 节流 300ms → 100ms。
- 真机验证：切歌探针 `ready: points=5 complete=false`（取消即止，不再叠波形）。

## v0.4.5：波形流式绘制跳变修复

- 现象：波形加载过程中外环"在跳"——已解码部分先按"已解码时长"铺满整圈，
  ExoPlayer 报出真实时长后再按全曲压缩。
- 根因：`drawOverviewRing`/`drawStemOverviewRing` 在 `playerDurationMs <= 0` 时
  拿 `decodedMs` 兜底当全曲基准 → 映射基准变化 → 波形跳变。
- 修复：duration 未就绪时**不画波形**（只留轮廓），就绪后按全曲比例画；
  已解码部分随流式数据向后延伸、位置稳定。
- 真机验证：1.5s → 5.5s 截图对比，已解码弧位置不变、逐步延伸。

## v0.4.4（进行中）：波形提取「一次解码两用」

- 现象：换机（缓存空）后首次播放 MP3/FLAC，波形要等 10+ 秒才出现（0.2.x 是边播边出）。
- 根因：`extractMediaUri` 优先走 PCM 复用路径（先整曲解码成 PCM 文件），
  progress 虽有增量 envelope，但首个波形来得晚。
- 修复：**一次解码两用**——波形提取直接调 `PcmDecodePipeline`：
  同一遍解码同时 ①流式回调包络（波形 ~1-2s 出开头）②写完整 WAV；
  完成后 `PcmStore.adopt()` 登记为 PCM 缓存（播放/分离复用，避免二次解码）。
  失败回退纯流式解码。
- 真机验证：清波形缓存后播放 MP3，2s 出开头、5s 铺满（播放 0:03）。

## v0.4.3：导入拦截补齐 + 解码期播放体验

- AVS3 `.m4a` 拦截补齐三条导入路径：文件夹扫描（`scanAudio`）、播放器页导入
  （`onImported → appendTrackChecked`）；此前只有 `importFiles` 有检查。
- 解码期间暂停上一首、标题显示解码曲目、播放键锁定；切走取消解码并加载目标曲。
- F-Droid workflow 改为索引全部 release 版本（本轮首次验证）。

# 改动历史 / 里程碑（STEP_HISTORY）

> 记录“改了什么、为什么、怎么验证”，方便后来人理解代码演进。这里不记录内部设备流水号或个人环境信息。

## v0.4.2：修复 v0.3.1 重构遗留的回归（已发布）

- **回归点**：v0.3.1 Step 4（`9392742` 抽 `PlayerCommandHandler`）漏搬了 v0.3.0
  `handleSetVolume/handleToggleMute/handleToggleSolo` 里的 `pushTracksSnapshot()`。
- 现象：分离后混音页拖动音量条、点静音/solo 后 UI 无视觉反馈（值不回显）。
- 修复：`PlayerCommandHandler` 增加 `onTracksChanged` 注入，三个 handler 改完轨道状态后推快照；
  Service 传 `::pushTracksSnapshot`。
- 验证（真机 + 探针 `tracksDetail`）：`inmt` → `vocals:v1.0/mfalse/sfalse`；
  `mtvol vocals 0.3` → 收到新快照 `vocals:v0.3/mfalse/sfalse`。
- 教训：抽类时按 v0.3.0 的 `pushTracksSnapshot` 调用点（8 处）逐条核对，本次漏了 3 处。

## v0.4.1（补记 3）：多轨快照 null 竞态 → 分离开关状态不同步

- 现象：边播分离切多轨后，实际 `StemMixer` 在播（探针 `[Mixer] play`），但 UI 分离开关
  仍显示「分离 · 原曲」（`state.isMultiTrack=false`）。
- 根因：`onExtrasChanged` 在 `tracksJson` 为 **null**（Service 的 `snapshot()` 在
  `coordinator.active` 尚未置位时返回 null → extras 里根本没有该键）时，也调用了
  `applyTracksSnapshot(null)` → `inMt=false` → 把刚置位的 `isMultiTrack` 打回 false；
  之后若没有新快照推送，开关就一直错。
- 修复：`applyTracksSnapshot` 只有收到**显式空快照**（`[]`，Service 确认退出）才清状态；
  `null`（快照缺失）保持现有多轨态并记日志。
- 测试：JVM 526/0。

## v0.4.1（补记 2）：AVS3/NCM 解码进度 UI

- 现象：点击歌单里的 `.ncm` / AVS3 `.m4a` 后「看起来没反应」——首次播放要整曲解码（~30s），
  而 UI 完全没有渲染 `avs3Decode` 状态（只有测试监控代码读它）。
- 修复：播放器页顶部显示「解码中 x%（空间音频首次播放需先解码）」，横竖屏都可见；
  解码完成后自动消失并开始播放。
- 真机验证：点 NCM → 8% → 95% → 解码完成（33.5MB PCM 缓存）→ `PLAYING`。
- 备注：横向滑动切歌在解码期间会取消旧解码并切下一首；到队列末尾（顺序模式）无动作属正常设计。

## v0.4.1（补记）：非公开版（NCM）链路真机验证

- 构建：`-Pwith_ncm=true` + `tools/fetch-avs3.sh`（自编译 AVS3 解码器 `libavs3self.so`）。
- 真机（BF00A）全链路通过：启动无 Shizuku/FATAL 崩溃 → SAF 导入先「FromTF」30 首（含 12 个 `.ncm`）
  → 播放 NCM：解密（m4a 22.5MB）→ 识别 `av3a` → AVS3 解码（12ch 下混 2ch）→ PCM 缓存 38.2MB → 播放。
- **修复 1**：`Avs3AudioDecoder` init 原先**硬加载**预编译库 `VMFPlatForm/AVS3AudioDec`，自编译路径下
  加载失败会连带桥也不加载（`nativeInit` No implementation）。改为预编译库可选、`neuralstem_avs3` 必载。
- **修复 2**：`tools/fetch-avs3.sh` 的 Version.h 补丁把第二个 `#ifdef` 改成 `#elif`，而它前面没有未闭合
  的 `#if`（两个独立块）→ 编译报 `#elif without #if`。改为 `#if 0` 独立块（clang 预处理验证通过）。
- 注意：`avs3dec/` 已在 `.gitignore`，源码不入库；新增后需清 `.cxx` 缓存让 CMake 重新发现。

## v0.4.1：公开版导入拒绝不可解码的 AVS3 空间音频

- 新增 `Avs3Probe`：读 MP4 头部 `stsd` 的 codec tag（`av3a`）识别 AVS3 空间音频。
- 单曲导入（`importFiles`）：公开版（`WITH_NCM=false`）对 `.m4a` 做头部探测，命中 `av3a`
  直接拒绝加入歌单，并通过 `importNotice` Toast 提示「已跳过 N 个 AVS3 空间音频（当前版本不含解码器）」。
- NCM 构建（`WITH_NCM=true`）保留原行为（按需 AVS3 解码链）。
- 测试：`Avs3ProbeTest`（JVM 5 条）；真机 `Avs3DeviceProbeTest`（AVS3 m4a 识别 + mp3 不误判）。
- 文件夹歌单**未改**：仍按扩展名收录 `.m4a`（AVS3 播放时会失败），待定方案。
- **Release notes 流程修正**：版本化说明放 `docs/release-notes/<tag>.md`，CI 拼装 body 并由模板
  **唯一**生成许可段落（避免 v0.4.0 模板仍写 MIT 的漂移）。

## v0.4.0：Rubber Band 成为默认变调/变速引擎（GPL-3.0）

- 默认构建改用 Rubber Band（R3 相位声码器），解决 Sonic（PSOLA）的音符破碎感/音调抖动。
- 构建开关：`with_rubberband` 默认 **true**；`-Pwith_rubberband=false` 回退 Sonic（MIT 构建）。
- 许可：项目整体改为 **GPL-3.0-or-later**（RB 为 GPL-2.0-or-later/商业双许可）；
  v0.3.2 及之前仍为 MIT（`LICENSE-MIT` 保留）。
- 实测：2ch 10s +7 半音，Sonic 1472ms vs RB 1379ms；真机 `latency=2048`，
  单轨/多轨/seek/EQ/快速往复回归通过。
- 待办（v0.4.x）：RB 的 46ms 延迟对“立即出声”的体感优化、长跑 soak。

## v0.4.0（spike 记录）：Rubber Band 变调/变速 spike

- 背景：Sonic（PSOLA + 线性插值）在变调时有音符破碎感/音调抖动，RB 听感更好。
- 现状：RB 源码 vendored（`-Pwith_rubberband=true` 才编）；JNI 封装 + CMake target 已通；
  真机 instrumentation 测试通过（2s 立体声 +7 半音，0.35s 内完成）。
- 许可：RB 为 GPL-2.0-or-later/商业双许可；本项目按 GPL-3.0-or-later 口径（与 Apache-2.0 依赖兼容）。
  默认构建不含 RB，MIT 构建保持不变。
- 进展：`RenderStage` 接口 + `RubberBandStage`（与 `SonicStage` 同接口）；`StemMixer` 支持注入 stageFactory。
- 基准（BF00A，2ch 10s，+7 半音）：Sonic **1472ms**（RTF 6.79×）vs RB **1379ms**（RTF 7.25×）——
  RB 不慢反略快，移动端性能可接受。
- 切默认：`-Pwith_rubberband=true` 构建时 `StemMixer` 默认用 RB（`SonicStage` 仍可注入回退）；
  默认构建（MIT）仍用 Sonic。
- 真机（BF00A，with_rubberband 构建）：`RubberBandStage created: sr=44100 ch=2 latency=2048`
  （≈46ms）；多轨 load、`speed=1.2/pitch=+7` 命令正常，无 FATAL/ANR。
- AB 样本（真实歌曲 12s，+7 半音）：`stability-out/sonic-test/ab-sonic+7.wav` vs `ab-rb+7.wav`。
- 完整回归（BF00A，with_rubberband）：单轨 play/pause/seek/speed/pitch + 3 轮
  `inmt→mtvol→eqall→seek→exitsmt` 全通过；RB `latency=2048` 稳定；无 FATAL/ANR/播放失败。
- 待办：v0.4.0 正式启用（确定默认构建是否切 RB → LICENSE/README/F-Droid metadata）。

## v0.3.2：公开版不再把 `.ncm` 当音频格式

- `AudioFileTypes.isAudio` 按 `BuildConfig.WITH_NCM` 分流：公开版（无 NCM 解密代码）跳过 `.ncm`，
  避免文件夹歌单列出「点开无法播放」的文件；NCM 构建（`-Pwith_ncm=true`）行为不变。
- `rescanFolder` 改为**替换**语义：原实现复用 `importFolder` 的 `mergeDistinct`，导致已删除/
  已不再支持的条目（含公开版过滤掉的 `.ncm`）永远留在歌单里。
- 测试：`AudioFileTypesTest` 覆盖 `withNcm=true/false` 两分支。
- 真机：公开版刷新 Music 文件夹，`scanAudio` 跳过 15 个 `.ncm`，歌单 **66 → 51 首、ncm=0**；
  JVM 519/0、lint 通过。

## v0.3.1：拆 PlaybackService 命令/会话层（已完成）

- **Step 1 · `EqHost`（已完成）**：EQ 的挂载/重试/快照/命令从 Service 抽到 `EqHost`；
  Service 保留同名 thin delegate，调用点零改动。
  - `PlaybackService` 896 → **838 行**；JVM 514/0、lint 通过。
  - 真机验证：`attachSingle` → `enabled=true` → `setBandLevel` → 多轨 `attach(mix, session=761)` →
    `exitsmt` 后恢复 `attach(single, session=753)`，无 FATAL/ANR。
- **Step 2 · `SnapshotPublisher`（已完成）**：快照去抖 + `sessionExtras` 合并（P2-5）+ 200ms 多轨进度
  抽到独立类；`trackJson` 组装抽为纯函数 `buildTracksJson`。
  - `PlaybackService` 838 → **800 行**；JVM 519/0、lint 通过。
  - 真机：多轨进度 `0:05→0:11` 前进、EQ 快照命令、`exitsmt` 均正常。
- **Step 3a · `MultiTrackCoordinator` 字段搬家（已完成）**：`current/active/io/load*/original*/focus*`
  移入 Coordinator，Service 保留 get/set alias，调用点零改动；KDoc 写明
  「current/active 主线程专属，io 唯一跨线程执行者」。
  - `PlaybackService` 800 → **821 行**（alias 过渡期暂增，3c 回落）；JVM 519/0、lint 通过。
  - 真机：两次 `inmt→exitsmt` 快速往复 + `mtvol` + `eqall` 全正常，无 FATAL/ANR/CME。
- **Step 3b · 加载方法迁移（已完成）**：`ensure/loadDisk/loadStream/abort` 移入 Coordinator，
  用函数回调（`getOriginalMeta`/`getSpeedPitch`/`onLoaded`/`onAborted`/`onAudioSessionChanged`）
  避免与 `SnapshotPublisher`/`EqHost` 循环依赖；Service 只留解析 + 委托。
  - `PlaybackService` 821 → **769 行**；JVM 519/0、lint 通过。
  - 真机磁盘多轨 `inmt→exitsmt` 通过；流式 `loadStream` 在 Domain 接管后属 fallback 死路径。
- **Step 3c · 删 alias + exit/音量/seek 迁出（已完成）**：`exit` 状态编排、`setVolume/toggleMute/toggleSolo`、
  门面 `seekTo` 移入 Coordinator；删除全部 3a alias，引用改 `coordinator.*`，编译器兜住漏网。
  - `PlaybackService` 751 → **706 行**（累计 896 → 706，-190）；JVM 519/0、lint 通过。
  - 真机：4 轮 `inmt→mtvol→seek→exitsmt` 快速往复 + EQ 全正常；修复全局替换引入的
    字符串模板插值 bug（`$coordinator.active` 变成对象字符串）。
- **Step 4 · `PlayerCommandHandler`（已完成）**：`onCustomCommand` 分派 + 全部 `handle*`
  （load/stream/音量/exit/EQ/debugpos）迁入独立类；`ok/err` 抽到 `SessionResults.kt`；
  UID 闸保留在 Service 最外层。
  - `PlaybackService` 706 → **489 行**（累计 896 → 489，-407）；JVM 519/0、lint 通过。
  - 真机全命令 smoke 通过；`StemMixerAudioSinkTest` I3 时序抖动改为重试容忍。
- **Step 5 · 收尾（已完成）**：ARCHITECTURE 分层图更新；`PlaybackService` 累计
  **896 → 489 行（-407）**；v0.3.1 发布 + 2h 多轨固定 soak（`eq=-15`/`vol=1`）。
- 结论：Service 剩余职责为 Android 生命周期 / ExoPlayer 构建 / `SessionCallback`（含 UID 闸）/
  焦点 / 门面对齐，强耦合 Android，进一步拆分排入 v0.3.2。
- 后续 Step 2–4（SnapshotPublisher / MultiTrackCoordinator / PlayerCommandHandler）见
  [`docs/V0.3.1_PLAN.md`](V0.3.1_PLAN.md)。

## v0.3.0：AudioSink 抽象（结构重构第一刀 / P1-14 起步）

- 新增 `AudioSink` 接口 + `AudioTrackSink`：把 `AudioTrack` 的创建/play/pause/flush/release/
  write 从 `StemMixer` 搬出，生产逻辑等价（buffer 大小、session 回调、WRITE_BLOCKING 均不变）。
- `StemMixer` 构造注入 `sinkFactory`（默认 `AudioTrackSink`）；内部 `track` 全部替换为 `sink`。
- 新增 `FakeAudioSink` + `StemMixerAudioSinkTest`：
  - **I2**：write 返回负值 → release 旧 sink → 重建 → play → 继续写入；
  - **I3**：曲尾 `ended=true / isPlaying=false`；再次 `play()` 清除 ended 并从 0 重启。
- 测试：512 → **514/0**；`lintDebug` 通过。
- 真机 smoke：单曲 load/seek/speed/pitch、多轨 load/音量/EQ/退出多轨，无 FATAL/ANR/播放错误；
  日志确认 `AudioSink created: session=... cap=...`。
- 方案与后续（服务/VM 拆分）见 [`docs/V0.3.0_PLAN.md`](V0.3.0_PLAN.md)。

## v0.2.66：清理 P2-4（MultiTrackController listener 死代码）

- 删除 `MultiTrackController.listeners` / `addListener` / `removeListener`：只增不派发，
  注册的回调永远不会触发。
- 删除 `PlaybackService` 对 controller 的 listener 注册（controller 不是 ExoPlayer，
  没有事件源）。
- 多轨状态快照仍由 `progressRunnable` + `requestSnapshotPush` 推送，行为等价。
- 验证：JVM **512/0**、`lintDebug` 通过；真机 smoke（load → inmt → mtvol ×2 → exitsmt → 切歌）
  无 FATAL/ANR/播放失败/ConcurrentModification。

## v0.2.65：稳定性测试发现并修复 SeparationService 常驻前台

- **测试发现**：`SeparationService`（`dataSync` 前台）在分离完成（Done/EdgeDone）后仍 `isForeground=true` 常驻，
  4 分钟未停；系统侧已有其他 app 触发 `ForegroundServiceStartNotAllowedException: Time limit already exhausted for foreground service type dataSync` 的实证。
- **根因**：终态 `_state.value = Done/EdgeDone` 在 worker job **内部**赋值，服务收到终态时
  `repo.isRunning` 仍为 true（job 正在收尾），旧实现 `return@collectLatest` 后 job 结束但 state 不再变化 → 永不 `stopSelf`。
- **修法**：终态 + `isRunning=true` 时安排 `scheduleTerminalStopRetry()`：每 500ms 重查，最多 5s，repo idle 立即 `stopSelfCleanly()`。
- **真机验证**：`edge done complete=true` 后 **0.5s** 打印 `terminal stop retry → repo idle, stopSelf`，
  `dumpsys activity services` 不再有 `SeparationService`（只余 PlaybackService）。
- 验证：JVM 512/0、lint 通过。

## v0.2.64：补全 P2-15（backup_rules 只改了一半）

- `data_extraction_rules.xml` 已补 `avs3-pcm-cache` / `external/NCM`，但 `backup_rules.xml`
  （API ≤30 的 `fullBackupContent`）漏了同样两项 → NCM 构建在 API 23–30 仍会把这些带上云备份。
- 补上两条 exclude，使两套规则排除集一致。
- 新增 `BackupRulesConsistencyTest`：断言 `backup_rules` 与 `data_extraction_rules` 的
  `cloud-backup` / `device-transfer` 排除集完全相同，防止再出现“只改一套”。
- 验证：JVM **512/0**。

## v0.2.63：REVIEW P2 批次（attach 校验 / native / 导出 / 日志 / 权限）

- **P2-9**：`onAttach` 要求 `coverage.complete`（FULL/手动 attach）；EDGE 边播 gate attach 保持允许部分覆盖，并在 `ARCHITECTURE.md` 写清两者区别。
- **P2-10**：`sherpa_spike.c MakeResult` 逐声道判空，避免 `samples[c]==NULL` 时解引用崩溃。
- **P2-11**：`avs3_audio_bridge.c ensure_loaded` 改用 `pthread_once`，消除并发 dlopen/半更新函数指针。
- **P2-12**：AVS3 decode 前把 `lenOut` 初始化为 `outCap`（容量入参），事后越界检查保留为最后防线。
- **P2-14**：修正 `DEVELOP.md` 措辞：devtools 类在 `src/main`，release 由 `BuildConfig` 守卫 + manifest 排除。
- **P2-15**：备份规则补 `avs3-pcm-cache` 与 `external/NCM` 排除。
- **P2-17**：删除 `StemExporter.export(original)` 死参数（从不传，`original.wav` 永不导出）。
- **P2-18**：`deleteExisting` 的 MediaStore 查询加 `OWNER_PACKAGE_NAME`，避免删其它应用同名文件。
- **P2-19**：URI 日志统一脱敏（`Uri.redacted()`）：只保留 scheme+authority，覆盖文件夹导入/读取失败 4 处。
- **P2-20**：文件夹导入持久授权从 READ|WRITE 收窄为 READ。
- **P2-16 保留**：`READ_MEDIA_AUDIO` / `READ_EXTERNAL_STORAGE` 不是纯冗余——NCM 构建读 `/sdcard/Music/NCM` 需要（manifest 注释有真机 EACCES 记录）；公开版不 request 不会触发授权弹窗。严格最小权限需 flavor 拆分，收益低于成本。
- 验证：JVM **511/0**、`lintDebug` 通过；`with_ncm=true` 下 AVS3 桥编译通过。
- 真机导出/文件夹导入验证待设备重连后补。

## v0.2.62：REVIEW P2 批次（播放边界 + 超时链路）

- **P2-2**：`StemMixer` 全静音时只读 canonical 源推进时钟；若该源先 EOF 会永久 sleep 空转。改为 `framesRead > 0` 才跳过后续源，EOF 后换下一条。
- **P2-3**：`reconcileFacadeToMixer` 增加门面 `STATE_ENDED` 对齐：mixer 仍在播但门面提前 EOF 时，`seekTo(0)+play()` 拉回时钟。
- **P2-5**：`pushTracksSnapshot` 改为基于现有 `sessionExtras` 复制，不再整体替换抹掉 `KEY_MIX_*`（≤200ms 窗口）。
- **P2-6**：EDGE 分离的 `Running` 被跳过 → 停滞超时从不臂装；EDGE 分支也 `armTimeout(SEPARATING)`。
- **P2-7**：Decoding 超时只置 Failed 不取消 repo；effects 增加 `CancelJob`。
- **P2-8**：Separating 120s 无进度只发一次告警且不 re-arm；改为 `Failed + CancelJob + StopForeground + Notify`。
- 测试：`decoding_timeout_fails_job` 补 CancelJob 断言；新增 `separating_timeout_fails_job_and_cancels`。
- 验证：JVM **511/0**、`lintDebug` 通过。

## v0.2.61：REVIEW v0.2.60 两条 P1 回归修复

- **P1-A**：`State.Done/Done4` 携带真实 `totalFrames`；正常路径用 `frameSource.totalFrames`，缓存命中从已校验完整的 WAV 头读回（`readWavTotalFrames`）。`SeparationDomain` 的 Done/Done4 改为用 `state.totalFrames` 推导 `complete`，修掉“缓存命中 → complete=false → 导出被阻断”。
- **P1-B**：`MultiTrackController.tracks` 改 `@Volatile List<Track>` 整体替换；`load/loadStream` 构建新 List 快照；`setVolume/toggleMute` 用 `firstOrNull`；`CMD_SET_VOLUME/TOGGLE_MUTE/TOGGLE_SOLO` 与 PLAY/PAUSE 对齐加 `multiLoadPending` 门控。
- **P2-1**：`mixer` 加 `@Volatile`。
- **P2-13**：release 变体不消费测试命令（`dispatchTestCommand` 消费循环加 DEBUG/TEST_HOOKS 守卫）。
- 新增 `SeparationRepositoryCacheTest`（完整 WAV 读回帧数 / 损坏文件回退 0）。
- 验证：JVM **510/0**、`lintDebug` 通过；真机缓存命中后 `loadMultiTrack` 自动触发、30 轮高频 `mtvol` 无 `ConcurrentModificationException`。
- 回应文档：`.review/REVIEW_v0.2.60_RESPONSE.md`。

## v0.2.60：AGP 9.5.2

- AGP 9.5.0 → **9.5.2**（Gradle wrapper 保持 9.8.2）。
- 验证：JVM 508/0、lintDebug、assembleRelease、lintVitalRelease 全部通过。
- 该升级不影响自建 F-Droid 源：fdroidserver 只索引预构建 APK，不参与 Gradle 构建。
- 官方 F-Droid buildserver 仍受 API 33/Gradle 工具链限制，与此补丁无关。

## v0.2.59：评审 P1-7/P1-8

- P1-8：`SeparationDomain` 增加 watchdog 定时器，实际发送 `OperationTimeout`：
  - Decoding 30s
  - LoadingStems 8s
  - Separating 120s 无进度
- P1-7：`SeparationRepository.launchSeparation` 用 `Mutex` 包住整个 worker block；
  连续启动时任意后继 worker 都等当前 worker 真正退出，不再只 join 一层。
- 真机 `sepdouble`：第二次 Start 后 job2 稳定 `Running/Separating`。
- 验证：JVM 508/0、lintDebug 通过。
- 剩余：P1-14（I1–I3 AudioSink 守护测试）留到结构性重构批次。

## v0.2.58：评审 P1 第二批

- P1-4：`StemMixer.close` join 超时后不再释放可能仍被渲染线程使用的 AudioTrack/voices，改为记录并交给进程退出。
- P1-5：`progressRunnable` 每 tick 调 `reconcileFacadeToMixer()`，通知/媒体键播放态跟真源一致。
- P1-6：FULL Done/Done4 的 `coverage.complete` 由 `totalFrames > 0` 推导，不再无条件 true。
- P1-9：`PlaylistStore.save/saveMerged` 返回 Boolean；`PlaylistViewModel` 暴露 `saveError`，歌单页显示保存失败。
- P1-10：按文件路径进程级共享 corrupt 状态；IO 失败不再误判损坏；仅 JSON 解析失败才标记 corrupt。
- P1-11：导入/替换曲目日志脱敏（不再整段 uri/标题）。
- P1-12：启动 benchmark seed / 波形缓存清理移到 IO，不阻塞首帧。
- P1-13：`PlaylistViewModel` 的 ioWorker 复用 `viewModelScope` Job，随 VM 取消。
- 验证：JVM 508/0、lintDebug 通过。

## v0.2.57：评审 3 条 P1 阻断修复

- P1-1：多轨 `load/loadStream/close` 移到独立单线程 `multiIo`，MediaSession 主线程不再做文件 IO / join；载入期间命令 accepted。
- P1-2：`StemMixer.voices` 改为 `@Volatile List<Voice>` 整体替换；`MultiTrackController` 增益改为不可变 `gainSnapshot`，消除渲染线程与主线程共享可变容器。
- P1-3：MediaStore 导出改成“先写新 pending → 成功后删旧 → 改名”；API<29 改临时文件写完再 rename；失败保留旧文件并返回原因；补 API<29 写权限声明与导出时请求。
- 验证：JVM 508/0、lintDebug 通过；`StemExporterSafetyTest` 真机 1/0；2min 多轨 soak 0 FATAL/ANR、`max_unmuted_started=1`。

## v0.2.56：恢复 UVR 默认 GitHub 代理

- `DEFAULT_GITHUB_PROXY` 恢复为 `https://api.gitproxy.dev`。
- 旧版本把空字符串写入 `model_download_proxy`：增加一次性迁移，升级后空值 → 默认代理；用户之后主动清空仍为直连。
- 代理失败保留自动回退直连；UVR SHA-256 校验不变。
- 真机：迁移后下载 `UVR_MDXNET_9482.onnx` 走 `api.gitproxy.dev`，SHA-256 ok，29MB 完成。
- `settings_models_proxy_hint` 中英文同步。

## 版本总览

| 版本 | 重点 |
|---|---|---|
| v0.2.5–v0.2.11 | 播放/多轨/分离状态机、缓存与任务隔离、edge fast path、StemMixer 线程收口 |
| v0.2.12–v0.2.20 | 共享 PCM 解码、状态模型 M0–M4、v0.2.15 路径审计修复 |
| v0.2.21–v0.2.30 | PCM 缓存设置页、清缓存/状态同步、F-Droid 自建源、补前段 |
| v0.2.31–v0.2.40 | 发布校验、补前段进度、AVS3/NCM、分离 P1 修复 |
| v0.2.41–v0.2.49 | R8、审计整改、播放/AudioTrack/导出边界 |
| v0.2.50–v0.2.54 | 稳定性、AV3A 调查/拒绝、UVR 许可口径 |
| v0.2.55 | 稳定性修复：歌单损坏 UX、Service 启动竞态、多轨退出叠音 |
| v0.2.56 | 恢复 UVR 默认 GitHub 代理（含旧空值迁移） |

> 详细逐版记录见本文件下方章节；上表只做索引，避免过期。

## 早期阶段（v0.2.5 之前）

- **播放器/波形**：Media3/ExoPlayer 单实例；Compose Canvas 自绘波形，拖动 seek。
- **变速变调**：先接 Media3 内置 Sonic（单轨），150ms 防抖。
- **本地分离**：sherpa-onnx/ONNX Runtime + Spleeter/UVR 模型，结果缓存 WAV。
- **多轨**：真实声音迁移到 `PlaybackService` 内的 `StemMixer`；门面 ExoPlayer 静音。
- **边分离边播**：预分配整曲 WAV，播放器读已写区间；Gate 按分离进度暂停/恢复。
- **模型/导航**：模型库与速度档位；EQ + 导航壳；播放/多轨/EQ 统一到 Service。

## v0.2.5：高采样率、旋转/显示、边界状态

- **192k/24bit OOM**：分离输入流式解码到临时 WAV + `ResamplingFrameSource`。
- **旋转/横屏**：页面状态与布局保持。
- **显示状态**：分离进度/完成态/自动切多轨与状态机对齐。
- **缓存/任务隔离**：任务取消 + join；缓存按 `sourceHash+engine`；校验 WAV 长度。

## v0.2.6：状态机收口 + Sonic 多轨变速

- 媒体键/通知在 Service 同步到 mixer；多轨 AudioFocus 由 Service 持有。
- `MixClock` 使用 mixer 实际位置；Service extras 恢复 Activity 重建状态。
- 分离任务 cancel+join/generation；缓存目录 `-full`；灰区提示；水位线恢复。
- 导出 owner/MediaStore pending/同名覆盖；歌单临时文件+fsync+rename。
- `lastPlayedUri` 用原始 uri；队列 remove/move；重建恢复 `currentListId`。
- SAF 失效曲保留并标记；tree grant 释放；自动化 intent 去重。
- JVM 369；发布 v0.2.6（无 UWA `.so`）。

## v0.2.7：分离任务状态收口

- 修复「取消分离 → 切歌 → 再点分离/取消」仍显示上一首进度。
- 状态机新增 `beginSeparation()`；`onSeparationPreparing` 只更新阶段，
  `startSeparation` 只允许 Preparing→Running，Done/Failed/EdgeDone 只接受当前任务；
  `resetSeparation()` 切歌清理；repo `cancel()` 立即 Cancelled。
- JVM 372（新增取消后迟到事件、切歌 reset、Idle start 三条）。

## v0.2.8：release 调试入口清理

- `SpikeActivity` / `TestCommandService` / `TestPanelActivity` 移到 `src/debug/AndroidManifest.xml`；
  release 不再导出，debug 仍保留。
- R8/资源压缩未开启，留作独立维护分支。

## v0.2.9：逻辑审查修复

三路只读审查（播放/分离/歌单）后的 P1 + 部分 P2：

- 播放：移除 `edgeSeekMs` 残留；多轨 LOOP_ONE 在 `mixEnded` 时重启；
  `clearCurrent` 清队列/currentListId/lastSaved；Service 进度/EQ retry 清理。
- 分离：VM 重建从活跃 repo 状态种子（Preparing/Running/Done）；
  supersede 旧任务终态按 generation 丢弃；边分离解码阶段取消关闭 writer/abort；
  导出/清缓存移出主线程；补齐进度 Running→Preparing 可见；edge 仅 Spleeter。
- 歌单：删除当前曲后立即切新 current；`currentListIdFlow` 同步选中态；
  `recordProgress`/`removeTrackFromList` 的 load-modify-save 整体加锁；
  损坏 JSON 备份去重/限量；文件夹歌单禁止导入单曲；SAF tree 共享 grant 引用计数；
  one-shot token 离开页面清零；旋转保留 tab/展开/设置子页。
- JVM 373。

## v0.2.10：P2 收尾批次

- A3 系统媒体 play/pause/变速：默认命令后按门面意图同步 mixer。
- 多轨加载失败：恢复门面音量/焦点并退多轨，不再“静音无 mixer”。
- 边分离 UI 按歌曲隔离；补齐后 gray 提示按 `frontCovered` 判断。
- 阶段 2 尾块只扩到 `endFrame`，小缺口不重算整曲（单测覆盖）。
- 歌单内容变化同步队列；长导入移入 VM scope。
- 多轨中再次边分离允许切新结果；流式 seek 按整曲时长 clamp。

## v0.2.11：edge 缓存快路径 + 音频线程收口

- edge 完整缓存命中只读 manifest + WAV 头，不再先解码整首源；
  真机 sep_probe 命中 **~58ms**，直接进入文件模式播放。
- `StemMixer` 增加线程代际；`stopThread` join 超时后保留旧线程引用，
  `play()` 不再启动第二个 writer。
- JVM 374；真机验证缓存命中自动切多轨 + heartbeat 推进。

## v0.2.12：R8 / 资源压缩

- 开启 release R8 + resource shrinking；arm64 release **~23MB → 14MB**。
- keep：native 方法/类、`SherpaSourceSeparation$SeparationResult` 构造器、
  `Avs3Bridge` 反射桥、可选 NCM 包、Kotlin/Compose 注解属性。
- 验证：R8 release 安装启动；4-stem native 分离完成（infer≈45s）；
  清缓存+关 edge 后 2-stem native 完成（infer≈18.7s / 7.92×）；2 轨导出；
  EQ 挂到 mixer session；旋转；媒体键 pause/play；签名、无 UWA、无 debug 组件；CI 双绿。

## v0.2.13：edge fast path 自动切轨修复

- 问题：完整 edge 缓存 fast path 可能在 <100ms 内从 Buffering 到 Finished，
  终态与上一次会话相同，AppShell 仅以 edgeState/edgeGate 为 LaunchedEffect key
  时会漏掉新会话 → 不切多轨 → lastStems 为空 → 开关报“无分离结果”。
- 修复：key 增加 repoState（fast path 的 EdgeDone 会变化）。
- 真机验证：极快（缓存命中）→ 自动切多轨、开关显示多轨、导出可用。

## v0.2.14：分离状态模型 Level 2

- 新增纯领域层 `spike/state`：Snapshot/Event/Effect/Reducer/Controller；
  分离状态单写者、事件串行、EDGE 自动 attach、FULL 手动、超时/终态栅栏。
- 新增 Android `SeparationDomain`：Controller + 旧 Repository/EdgeSession 适配；
  UI 启动/取消走 Domain；Domain 自动切轨经 PlayerBridge 落到播放器。
- `PlayerState` 删除 edgePercent/edgeStarved/edgeBeforeStart/edgeStartMs/
  edgeSeparatedFraction/backfillPercent/pendingBackfillMs/separationOn/stemsAvailable；
  统一由 `SeparationEdgeUi` + `isMultiTrack` 派生。
- `SpikeViewModel` 不再订阅 repo→UI；由 Domain snapshot 映射任务/导出/完成提示。
- 4-stem ownerTrackKey 修复，避免新任务误 detach 当前 stems；播放结束/取消/换曲
  接入 Domain 外部事件。
- JVM **433/0**（M1 reducer 52 + M2 controller 7 + 原有 374）；
  真机 edge fast path、4-stem cache/启动、开关 off/on 通过。

## v0.2.54：UVR 许可口径 + AV3A 真机验证

- UVR-MDX-NET 许可改为 `MIT（UVR 声明）`：UVR 官方 README 声明模型按 MIT 使用并要求署名。
- 保留边界：Blane187 等聚合仓库混有 Demucs/MDX23C/Kim 等第三方权重，不能整包称 MIT；本应用只用 UVR-MDX-NET 系列。
- NOTICE/README/LICENSING 增加 UVR attribution：
  `UVR / MDX-Net models © Anjok07, aufr33 and UVR contributors, MIT.`
- v0.2.53 的 AV3A 公开版拒绝已在真机验证：真实 m4a 日志 `reject AVS3/AV3A (no decoder)`，不再静默 ENDED。
- JVM 503/0；lint 0。

## v0.2.53：公开版 AV3A 明确拒绝

- 新增公开版 MP4 codec probe：`.m4a` 内部 `stsd=av3a` 时直接拒绝加载。
- 提示：该文件是 AVS3/AV3A 空间音频（网易云“全景声/环绕声”），因专利/许可限制本应用无法播放；请下载普通双声道 AAC/FLAC/MP3。
- **不提及任何非公开构建**；不再让 ExoPlayer 表现为“无音轨→STATE_ENDED”。
- 其他 m4a（AAC/ALAC）仍走原生路径。
- JVM 503/0；lint 0。

## v0.2.52：UVR 许可/来源提示修正

- UVR 弹窗不再显示 Markdown `**` 星号。
- 许可短名改为「上游未声明」；正文明确：k2-fsa 转发、上游 TRvlvr 模型仓库、无统一 license、部分 Sony MDX 研究/非商业限制、仅供个人学习研究。
- 弹窗新增「上游：TRvlvr/model_repo release」地址；下载来源仍为 k2-fsa release。
- README/LICENSING 同步补两个地址。
- `ModelCatalogTest` 增加 upstreamUrl 断言；JVM 503/0。

## v0.2.51（续）：B1 第一切口 PlaybackConnection

- 新增 `PlaybackConnection`：只负责 MediaController 构建/连接/释放与 extras 转发。
- `PlayerViewModel.connectToService()` 缩减为构造连接；ready/extras 业务逻辑仍在 VM。
- `release()` 改为释放 connection；行为不变。
- JVM 503/0；B3 androidTest 1/0；真机启动日志 `MediaController connected`。
- 未拆 QueueController/MainActivity/AppShell；B1 仍分步进行。

## v0.2.51：B3 仪器化 smoke

- 新增 `MultiTrackEngineSmokeTest`（androidTest）：合成 5s WAV → 多轨 load/play → 位置推进；全轨 volume=0 后位置仍推进（#14）；pause/close 不崩。
- 修 `MainActivity` 错误监听重挂：`MediaController.removeListener/addListener` 统一到 `Dispatchers.Main.immediate`，修复测试暴露的 wrong-thread。
- CI 新增 `assembleDebugAndroidTest` 编译门禁（不跑模拟器）。
- 真机 `connectedDebugAndroidTest` 单测通过；普通 503/0。
- 放弃 Compose UI smoke：测试环境触发无限重组 busy，引擎层测试更稳定。

## v0.2.50：B2 生产 UI i18n

- Settings 的 NCM/解码缓存/PCM 缓存二级页文案全部迁 `values/strings.xml` + `values-en`。
- 歌单页导入/授权/重新选择/再加载文案迁资源。
- SpikeViewModel 的导入/解析/取消错误文案迁资源。
- 未改逻辑/布局；普通 503/0；lint 0 error。
- 说明：分离 Domain/Reducer 内部的错误串仍为中文常量（无 Context，需后续通过消息 ID 映射）；日志/测试命令不迁。

## v0.2.50 准备：C 项测试注入（未发版）

- 新增 TEST_HOOKS `separationTestSlowMs`：edge 首块前可注入延迟。
- `sepdouble` 命令在首块前停 3s，尝试稳定复现 Running→Stopping。
- 实测仍被 `SeparationService` 启动窗口干扰：第二次 Start 前 Service 已 stopSelf，Domain 得到“分离服务丢失”，未录到稳定 Stopping。
- 未带未经证实的 Service 改动进 release；只保留测试注入，release 默认 0。

## v0.2.49：SAF 重新授权真机修复

- **#13 真机验证**：导入→grant=1；删除→grant=0 且日志 `released file grant`；revoke→重启后播放失败并显示“⚠ 需重新授权”；重新选择→标记消失、播放成功、grant=1。
- **真实 bug 修复**：系统文档选择器可能触发 Activity 重建，`remember` 的 `reauthTarget` 丢失，表现为“授权成功但曲目未替换”。改为 `rememberSaveable` 保存 `reauthListId/reauthOldUri`。
- 新增 TEST_HOOKS 命令 `grants`/`revoke`（release 不暴露）。
- 未新增 JVM 测试；普通 503/0。

## v0.2.48：验证补齐与剩余 P1/P2 收尾

- **#1** 新增 test-only `StemMixer.failNextWriteForTest` 注入；真机强制 write 失败后验证：重建 AudioTrack → 新 session 2817 → EQ 重挂 → heartbeat 继续。
- **#2** watchdog 判定抽成纯函数 + 单测；`sepdouble`/`mixfail` 测试命令（TEST_HOOKS 构建）。
- **#5** 新增损坏 playlists.json JVM 测试：`load()` 后 `recordProgress/save` 不覆盖原文件。
- **#11** `parseTracksJson()` 抽出，单测保留 `uri`；VM 重建恢复路径有回归。
- **#12** `StemMixer.close()` 主线程最多等 50ms，剩余 join/release 交后台 reaper；`load()` 失败不替换数据源。
- **#13** 启动清理孤儿 persistable grant；歌单失效曲新增「重新选择」入口 + `replaceTrackUri()`。
- **P2** `BackfillCostGateTest` 改调生产纯函数；Spleeter4 iSTFT 线程池改 daemon。
- 测试：普通 **503/0**；with_ncm 527/0。

## v0.2.47：模型下载生命周期与断点续传

- **#17** 新增进程级 `ModelDownloadManager`：每个 `ModelPack` 独立 job；离开模型库/Activity 重建不取消下载；取消 A 不影响 B。
- `.part` 不再在启动/取消/失败时删除；`downloadOne` 支持 HTTP Range（`bytes=N-`）、206 校验 `Content-Range`、200 忽略 Range 时从头重写并校正进度。
- 下满但未 rename 的 `.part` 直接校验并落地；SHA-256 失败仍删除重下。
- 取消响应：`HttpURLConnection.read` 阻塞时用 `Job.invokeOnCompletion { disconnect() }` 立即打断；取消后 UI 立即回到可重下状态。
- 真机验证：离开模型库再返回，下载仍在（0%→5%）；取消后立即恢复按钮；再次下载从 1,266,623 B 续传（`Range: bytes=1266623-`，5%）。
- 新增 `ContentRangeTest`；JVM **496/0**。
- 仍为进程内续传；进程被杀后依赖 `.part` + Range 恢复，不做前台服务/通知。

## v0.2.46：JNI 输出形状校验

- **#9 demucs**：C 侧校验 `output=[1,4,4,2048,336]`、`add_67=[1,4,2,343980]` 的 dtype/维度/元素数；错误直接 abort copy。
- **#9 spleeter4**：C 侧校验每个 stem 的 `[2,splits,512,1024]` 四维 shape/dtype/元素数；不再只比总元素。
- Kotlin 二次校验：`checkedDemucsOutputs`/`checkedSpleeter4Outputs` 拒绝 null/错长度数组。
- 新增 6 条 JVM 测试；普通 **495/0**。
- C 侧仍保留 `GetTensorMutableData` status 检查与异常清理。

## v0.2.45：架构不变量文档 + 单源测试

- 新增 `docs/ARCHITECTURE.md`：播放/分离/持久化不变量、被否决方案、维护规则。
- #10 抽出纯函数 `resolvePlayingUpdate()` + `PlayingSourceTest`，锁住“单轨只认门面、多轨只认 mixer”。
- #13 抽出 `grantReleaseFlags()` + `GrantReleaseFlagsTest`，锁住 READ/WRITE 位组合。
- 文档索引/README/DEVELOP 互相链接。
- JVM **489/0**。

## v0.2.44：CI 与供应链门禁

- **#15**：CI 新增 `lintVitalRelease`；不再只跑 lintDebug。
- **#16**：CI 新增 `-Pwith_ncm=true` 的 JVM 测试（24 条 NCM 测试），并移除 `app/src/ncm/**` 的 paths-ignore；APK 发布前断言不含 `libAVS3*`/`libVMF*`/`libav3a*`。
- **#6**：`DEFAULT_GITHUB_PROXY` 改为空（默认直连）；第三方代理必须用户在设置里显式填写；文案明确会暴露 IP/请求路径。
- 本地：普通 486/0；with_ncm 510/0；lintVitalRelease 通过。
- 未做：#9 JNI 输出形状校验、#17 下载任务生命周期/续传（下一批）。

## v0.2.43：P0 第二组（Stopping/缓存/状态/SAF/返回键）

- **#2 Stopping 死胡同**：`SeparationDomain.start()` 不再提前清 `activeJobId`；`CancelJob` 增加 2s watchdog，超时补发 `JobStopped`，避免 `busy` 永久 true。
- **#7 PCM 缓存**：复用/重命名前校验完整 WAV 头与 data 长度；rename→Ready 窗口把 finalFile 纳入 activeTemps，避免清缓存删掉即将发布的文件。
- **#8 分离缓存/WAV 落盘**：`readCache/readCache4/readCacheDemucs` 统一用 `isCompleteWav`；`WavWriter.close()` 补 `fd.sync()`。
- **#10 isPlaying 单入口**：新增 `PlayingSource`/`updatePlaying()`；多轨只认 mix extras，单轨只认门面，显式载入/清空可强制；消除 `_state.copy(isPlaying=...)` 的四处互相覆盖。
- **#13 SAF grant**：单文件 grant 无其他歌单引用时释放；tree grant 按实际 READ/WRITE 位释放，避免 READ|WRITE 合并异常被吞。
- **#18 BackHandler**：非播放器页按返回回播放器，不再直接退出 App。
- 新增 `WavIoStreamingTest` 截断 WAV 校验；JVM **486/0**。

## v0.2.42：P0 第一组（音频/导出/恢复/守卫）

- **#1 AudioTrack 重建**：`write<0` 重建后补 `track.play()`；`StemMixer` 新增 `onAudioSessionChanged`，Service 收到新 session 后重挂多轨 EQ。
- **#3 导出完整性**：`SeparationGuards.exportableFiles()` 要求 `coverage.complete`；半截结果不再可导出；补 guard 单测。
- **#14 全轨静音**：所有 gain=0 时仍从一条 canonical 源读取并写零，`framePos`/`ended` 继续推进；真机两轨全 mute 后位置仍走。
- **#11 B1 恢复**：`applyTracksSnapshot()` 补 `uri` 字段，VM 重建后能还原 lastStems。
- **#4 release 自动化入口**：`MainActivity` 的 `auto_play/mt_vocals/eq_test` 分支加 `BuildConfig.DEBUG` 守卫；release 包真机验证忽略 `auto_play`。
- **#5 损坏歌单**：`PlaylistStore` 置 `corrupt` 标记，期间拒绝 `save/saveMerged/recordProgress`，避免切歌覆盖损坏现场。
- JVM **485/0**；lint 0 errors。

## v0.2.41：多轨曲尾重启竞态热修

- 根因：`StemMixer.play()` 看到旧渲染线程仍 alive 就直接返回，只置 `playing=true`；旧线程曲尾退出后没有新线程 → UI 显示播放但 mixer 无 heartbeat、无声。
- 修复：旧线程 `running=false` 但线程仍存活时，短暂 `join(300)` 等其退出再启动新线程；仍失败则保持 `playing=false`，让 UI 回到暂停。
- 真机复现：2-stem 多轨 seek 到 2:26，自然到曲尾；现在日志 `mix ended → LOOP_ONE` → `StemMixer play @0frame`，后续 5s/10s heartbeat 正常，不再出现死 mixer。
- JVM **485/0**。

## v0.2.40：C 阶段工程卫生（第一批）

- **WaveformCache**：缓存文件名从 32-bit `hashCode` 改 SHA-256 截断，避免碰撞显示别的歌波形；新增 JVM 测试。
- **StemMixer**：渲染线程改用 `THREAD_PRIORITY_AUDIO`，不再 `Thread.MAX_PRIORITY`。
- **死代码**：删除无调用的 `FrameSource.toStereo/takeFirstTwoChannels/decodeToPcm`、`Media3DecodeBridge.decodeToPcm`、`PlaybackService.onPlayerReadyForEq`。
- **CI lint**：新增 `:app:lintDebug` 硬门禁；修复 `MissingClass`、`MissingTranslation`，并禁用误报 `UnsafeOptInUsageError`（代码已用 `@file:OptIn`）。
- JVM **485/0**；lint 0 errors。
- 未完成：i18n 全量迁移、`dispatchTestCommand`/probe 拆 debug 源集、权限 manifest overlay、P3 数组不可变，留 C2。

## v0.2.39：B 阶段隐私与命令边界

- **备份**：`backup_rules.xml` / `data_extraction_rules.xml` 排除模型、stems/PCM/波形缓存、`playlists.json` 和外部 UVR 目录；避免 1.2GB 备份失败与歌单路径上云。
- **MediaSession**：自定义命令只对本应用 UID 暴露；`onCustomCommand` 对非本 UID 直接返回 `ERROR_NOT_SUPPORTED`，外部 App 无法触发加载/EQ/退出。
- **NCM shell**：新增 `shArgv()`，`cat/dd/cp/stat/ls/od` 等带路径命令改 argv；静态 `find` 的目录名做单引号转义，消除引号/`$()` 注入面。
- **模型下载**：GitHub 代理 DNS/连接失败时自动回退直连；`.part` 删除后重试，仍做 SHA-256 校验。
- `with_ncm=true` Kotlin 编译通过；JVM **483/0**。

## v0.2.38：A 阶段数据完整性

- **P2.2 歌单陈旧快照**：`PlaylistStore.saveMerged()` 在 IO_LOCK 内重新 load，磁盘进度优先；VM 异步 persist；空快照/未加载完成拒绝落盘。
- **P2.1 主线程 I/O**：歌单 load/save 移到单线程 IO；新增 `PlaylistStoreMergeTest`。
- **P2.11 RangeManifest**：先 fsync tmp 再 rename，不再先 delete target；JVM 覆盖写入测试因 Android JSON stub 未纳入。
- **P2.12 fd 泄漏**：`WavReader` 构造失败 close source；`decodeToTempWav` writer 放 finally。
- **P2.4 JNI 判空**：sherpa/demucs C 层补数组/指针/异常检查；Kotlin 检查 native null。
- **P2.5 流式 PCM**：流式路径按 `KEY_PCM_ENCODING` 支持 16-bit/float，不再一律 asShortBuffer。
- **P2.3 多轨失败**：`onCustomCommand` 整体捕获，失败时 abort 多轨并回错误，不冒到 MediaSession 主线程。
- JVM **483/0**；设备 smoke：歌单异步加载正常。
- 说明：RangeManifest 文件写入单测受 Android `org.json` stub 限制，未加入 JVM；P2.4 OOM 路径未做真机注入。

## v0.2.37：模型供应链 P2.6

- `ModelFile` 增加官方 `sha256`；覆盖 20 个模型包共 24 个文件（HF LFS `lfs.oid` / GitHub Release asset digest）。
- 下载到 `.part` 后先校验 SHA-256，再原子 rename；不匹配删除临时文件并报错。
- 已有文件复用前也做大小 + SHA-256 校验；损坏文件自动删除并重下。
- 新增 `ModelCatalogIntegrityTest`、`ModelDownloaderIntegrityTest`；JVM **481/0**。
- 真实 HF 文件已复核：`vocals.fp16.onnx` = `24cef8...c7b668`，与目录一致。
- 设备侧真实 UVR 下载被 `api.gitproxy.dev` DNS 拦截，未能完成端到端下载；属于网络问题。

## v0.2.36：发布门禁 P2.7

- `versionCode` 改为 `major*10000 + minor*100 + patch`，由 tag/CI 派生；`v0.2.36` → 236。
- tag 构建强制 `-PrequireReleaseSigning=true`：缺 keystore/密钥环境变量时 Gradle 直接失败，不再回退 debug 签名。
- CI 在 tag 构建校验：
  - APK `versionName` == tag
  - APK `versionCode` == tag 派生值
  - APK 证书 SHA-256 == `EXPECTED_APK_CERT_SHA256`
- 本地无密钥构建仍可 debug 回退（仅供调试）。
- 验证：`-PversionName=0.2.36 -PversionCode=236` 产出 code 236；无密钥 + 强制签名时构建失败。
- JVM **475/0**。

## v0.2.35：StemMixer 关闭顺序

- `StemMixer.stopThread()` 改为先 `pause/flush` 解开可能阻塞的 `AudioTrack.write`，再 `interrupt/join`；避免主线程白等 800ms。
- 真机 2-stem 多轨退出：`EXIT_MT` → `StemMixer closed` 约 11ms，无回归。
- JVM **475/0**。

## v0.2.34：修复 AVS3/NCM 切歌后旧解码抢播

- `loadAndPlay` 每次请求递增 `loadGeneration`；`loadAvs3`/`loadNcm` 完成后必须同时满足 generation 与 session 目标都未变，才允许 `doLoad`。
- 切到普通曲目时调用 `cancelStaleAvs3Decode()`：取消旧 `decodeJob`、清空 `session.avs3Decode`、同步 UI；不再只依赖 URI 判断。
- 旧协程的进度回调也校验 generation，避免旧进度写入新曲的 UI。
- 当前包不是 NCM 构建，无法真机复现 AVS3 路径；静态链路和编译/JVM 回归通过。
- JVM **475/0**。

## v0.2.33：修复三个已复现的分离 P1

- **P1.2 Demucs 短音频越界**：`outInter` 从 `step*2` 扩到 `W*2`，并加 `flushLen <= W` 断言；7s 输入真机验证不再抛 `ArrayIndexOutOfBoundsException`。
- **P1.5 单声道 4-stem 时长翻倍**：4-stem 的 `WavWriter` 固定 2 声道，不再跟随 mono 输入；单声道 10s 导出现在是 `2ch / 10.000s`。
- **P1.4 FULL 分离取消无效**：`StreamingSeparator` / `Spleeter4Separator` / `DemucsSeparator` 增加块级 `isCancelled`；Repository 传入 generation，进度回调也做 generation 校验，避免把 `Cancelled` 覆盖回 `Running`。
- 新增回归：`DemucsFlushBoundsTest`、`StreamingSeparatorCancellationTest`。
- 真机：取消后当前 native 块结束即停，CPU 从 ~400% 降到 0%，不再跑完整首。
- JVM **475/0**。

## v0.2.32：实时进度单源 + 清缓存立即清完成提示

- EDGE 阶段 1 不再同时接受 Repo `Running` coverage 与 `tickEdge` coverage；两套百分比公式交替会导致实时进度回跳/乱跳。
- 清缓存成功后直接清空旧 job（不是保留 files=null 的 Finished job），Domain 不会再重新点亮「✓ 分离完成 · 全曲可播」。
- 完成提示按 jobId 去重；清缓存触发的 snapshot 不会再次显示。
- 真机：实时进度 `17→37→45→55→78→95` 单调；清缓存后绿色完成提示立即消失。
- JVM **472/0**。

## v0.2.31：补前段文案也保持总进度

- 补前段期间文案从「正在补前段 X%」改为「总进度 Y% · 补前段 X%」，数字不再从 83% 跳到 0%。
- 进度条与文案统一使用整体覆盖率；v0.2.29 只修了进度条，文案仍会跳。
- JVM **472/0**。

## v0.2.30：清缓存后旧 stem 引用失效

- 清缓存成功后通知 Domain：旧 `job.files` / `lastFinished` 置空；PlayerVM 同步清 `lastStems` 和波形。
- 领域新增 `StemsCacheCleared` 事件与回归测试；避免清完缓存后开关还能用旧文件 attach。
- JVM **472/0**。

## v0.2.29：补前段进度不再假跳

- 进度条从“阶段 1 覆盖率”切到补前段时，不再重置为 0；改为按剩余缺口合成整体覆盖率。
- 保留「正在补前段 X%」文字，但进度条不会出现 85% → 0% 的假跳变。
- F-Droid workflow 增加 release tag/versionName 与 APK 签名证书校验。
- JVM **471/0**。

## v0.2.28：前段提示稳定 + 清缓存清完成提示

- 前段缺口提示/「补齐前段」按钮改用 EdgeSeparationSession 的稳定 startFrame，不再因新 job coverage=0 闪一下。
- 清缓存成功后立即取消 `lastEdgeDone` 的 5 秒 flash，不再残留「✓ 分离完成 · 全曲可播」。
- 发布链路：F-Droid 自建源改为 Release published 后由 GitHub Actions 自动签名发布。
- JVM **471/0**。

## v0.2.27：自动 attach 后覆盖率继续更新

- 修复 edge 自动 attach 后 `job.operation` 变为 null，`onCoverageUpdated` 仍要求 Separating/Backfilling → 覆盖率冻结在 15%/17%。
- 运行中已 attach（operation=null）也接受 coverage 更新；播放器/波形/分离页进度保持同步。
- 新增 reducer 回归测试；JVM **471/0**。

## v0.2.26：补前段进度显示

- 快速模式阶段 2（补前段）时，分离页 RUNNING 分支仍显示阶段 1 覆盖率（如 15%），看起来进度卡死。
- RUNNING 且 `backfillPercent != null` 时改用补前段进度条和「已可完整播放 · 正在补前段 X%」文案。
- 播放器/波形继续正常更新；JVM **470/0**。

## v0.2.25：快速模式补前段波形

- 修复 edge/快速模式阶段 2（补前段缺口）漏传 `onEnvelope`：音频/manifest 已补齐，但外环前段包络一直为 0。
- 补前段现在与阶段 1 一样写入 `session.appendEnvelope`，波形随补齐进度更新。
- JVM **470/0**。

## v0.2.24：多轨/缓存状态收口

- 2/4 轨结果播放优先走 `SeparationDomain.tryAttach`；兼容旧直接载入路径会同步 attachment。
- 清缓存按钮在多轨播放/分离中禁用，避免删除正在读取的 stem。
- stem 波形增加 session token；旧的 2 轨/旧会话回调不能覆盖新 4 轨。
- Reducer 增加 external PlaybackStemsLoaded / clear cache guard 测试。
- JVM **470/0**。

## v0.2.23：2→4 轨波形/开关修复

- 修复 2 轨 edge 实时包络采集器把 4 轨 `stemWaveforms` 覆盖成 2 项的问题。
- 分离开关关闭时兜底退出多轨：4 轨/2 轨结果直接 `loadMultiTrack` 的路径可能没有 Domain attachment，旧 detach 为 no-op。
- 真机：2 轨→4 轨→清缓存→关开关，回到「当前：原曲」。
- JVM **467/0**。

## v0.2.22：缓存提示布局 + F-Droid 自建源

- 分离页「清理缓存」结果提示移到按钮下一行，横屏/窄屏不再被压成竖排。
- 包名/版本规则：`0.2.22 (42)`。
- F-Droid 自建源正式地址：`https://neuralstem.miku.pub/fdroid/repo/`。
- repo 分类改为 `Local Media Player`；保留原包名与 release 签名。
- JVM **467/0**；无新增业务逻辑。

## v0.2.21：PCM 缓存设置页

- 设置页新增「PCM 缓存」：占用、文件数、12GB 上限、清理未使用。
- 当前播放曲 pin / 正在解码的 active tmp 不会被清理；修复清理后残留 tmp。
- 长跑后设置页验证：当前曲保护、清理计数正确。
- JVM **467/0**。
- 遗留：上限暂不可调；NCM release 未启用，仍未验证。

## v0.2.20：共享 PCM 解码缓存

- 新增 `PcmStore`：单飞解码、`PcmLease` 引用计数、pin、LRU、原子落盘。
- `PcmDecodePipeline`：MediaExtractor/MediaCodec 解一次，写 WAV + 渐进包络。
- 波形优先读 PcmStore；包络缓存命中时仍后台预解码。
- 分离/edge 输入优先 `PcmStore.acquire`，分离期间持有 lease。
- 当前曲 pin；`clearCache` 同步清理未使用 PCM。
- 真机：分离日志 `PCM cache HIT pcm-*.wav`，不再二次 `decodeToTempWav`。
- JVM **461/0**；PCM cache 默认上限 12GB。
- 遗留：设置页未显示 PCM 占用；PCM WAV 保持解码器原始采样率（大文件更占盘）。

## v0.2.19：移除 SpikeVM 分离双适配

- 导出：`SeparationScreen` 改读 Domain snapshot；新增 `SeparationGuards.exportableFiles`。
- 显示：新增 `SeparationUiMapper`（Preparing/Decoding/Running/Done/Failed/Cancelling）。
- 完成副作用：FULL 完成改为 Domain 派生的一次性 `CompletedStems` 事件，按 jobId 去重；
  EDGE 仍由 Domain 自动 attach，保留 `lastEdgeDone` 短提示。
- 删除：`_separationTask` / `separationTask` / `lastExportable` / `exportableOwnerUri` /
  `lastMapped*` / `consumeSeparationDone` 的 VM-UI 适配；`SpikeViewModel` 不再持有
  `SessionStateMachine.separation` 镜像。
- `SeparationScreen` 的进度/文案/取消全部直接读 Domain snapshot。
- JVM **452/0**；真机 4-stem 完成自动切多轨、进度、导出、取消通过。
- `SessionStateMachine.separation` API 仍作为播放器侧历史状态保留，不再被 UI/VM 使用。

## v0.2.18：WAV fd 随机访问

- `WavIo`/`WavReader` 改为 `FileChannel` positioned read：
  - File 仍走本地文件；
  - content URI WAV 走 `ParceFileDescriptor` + `FileChannel`，不再复制原文件；
- `CurrentTrackBridge` 对 WAV content URI 也只写 `.sepmeta`，`SeparationInput`
  优先 `WavReader.fromUri`；仅 fd 不可 seek 时才回退解码临时 WAV；
- 真机：
  - WAV content：`wav content fd: bullet_44k.wav sr=44100 frames=6528376`，无原始副本；
  - file WAV：仍 `wav @44.1k → 流式直读(零解码)`；
  - 压缩源直解码路径不受影响；
- JVM **446/0**；`WavIoStreamingTest` 的 FileChannel 读写往返通过。

## v0.2.17：压缩源直解码（P2-2）

- `CurrentTrackBridge` 对压缩 `content://` 只写 `.sepmeta` 元数据（原始 URI/显示名/扩展/内容 hash），
  不再整首复制 `separate_input_<hash>.<ext>`；
- `SeparationInput` 识别桥接元数据后用 `MediaExtractor.setDataSource(context, contentUri)` 直接解码；
  WAV 仍保留一份本地副本（WavReader 需要随机访问 File）；
- `SeparationRepository.contentHash` 优先读取桥接元数据 hash，保持旧缓存键不变；
- 真机验证：
  - 首次 edge：`TrackBridge: bridged uri ... .sepmeta` → `SepInput decoded bridged uri`，无原始副本；
  - 二次 edge：`edge 缓存命中（fast path，未解码源）`；
  - 4-stem：同样直解码并正常完成；
- JVM **446/0**；新增 `CurrentTrackBridgeMetaTest`。

## v0.2.16：验收修复

- 验收补测：A1/A2/A3/B1/C1/C2/D1/D4/E1/E2/F1/F2 通过；
- 修复验收发现：旧曲 FULL 后台完成时，当前曲分离页残留旧 `Preparing`。
  `SpikeViewModel` 在 job 不属于当前曲时 `resetSeparation()` + `State.Idle`。
- 新增纯函数测试：`CurrentTrackBridge.tempSourceName`、`SeparationGuards.jobMatchesCurrent`、
  `StemExporter.exportRelativeDir`；JVM **443/0**。
- B2（返回原曲恢复）、D2（播放自然结束）已补测通过；
- D3（真正 kill Service）受平台限制，`am stop-service` 无法停 foreground media service，
  待 root/异常进程路径；详见验收文档。
- 详见 `docs/archive/ACCEPTANCE_V0.2.15.md`。

## v0.2.15：路径审计后的 P0/P1/P2 修复

- 审计文档：`docs/archive/PATH_AUDIT.md`、`docs/archive/REPAIR_PLAN.md`（BUG-01..BUG-10）。
- P0 错曲结果修复：
  - 临时源唯一化 `separate_input_<uriHash>.<ext>`；
  - repo 终态携带 `sourcePath`；Domain 丢弃不匹配的迟到终态；
  - EdgeSession source 不匹配时 `tickEdge`/`publishEdgeUi` 不发事件；
  - `Domain.start` 校验 request/current TrackKey；
  - Finished 任务按 currentTrackKey 过滤（FULL 后台完成不推当前曲 UI）。
- P1：
  - 分离开关走 Domain attach/detach + PlayerBridge；
  - PlaybackService/SeparationService onDestroy 上报 ServiceLost；
  - 旧临时源清理（>1h）。
- P2：
  - 导出加模型目录：`Music/separate/<song>/<model>/`；
  - `inferModelDirName` 从 cache 后缀推断 spleeter-2stem/spleeter-4stem/demucs。
- JVM **438/0**；真机 A（who edge 多轨）→ B（bullet）极快：B 命中自己的 cache/source；
  开关 off/on、导出模型目录通过；R8 release 构建通过。

## 已知限制 / 后续可做

- AVS3/NCM 参考解码器不入库；没有它时相关格式跳过，不能随 release 分发。
- 真实来电的音频焦点丢失没有真实通话环境验证（焦点请求/丢失逻辑已自动测）。
- 非 1× 速度的后台长播：门面 ExoPlayer 可能先 ENDED，mixer 还在收尾；前台正常。
- release 暂未开 R8；debug 测试入口已移入 `src/debug`；R8/体积优化需单独分支。
- `PlaylistStore` 的 VM 整份快照在极端时序下仍可能写回旧进度（已有锁避免数据丢失，只剩自愈式回退）。
