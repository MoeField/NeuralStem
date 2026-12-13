# 许可边界（Licensing Boundary）

> 本文件说明哪些内容属于本项目原创 MIT、哪些是第三方、哪些**绝不能**进仓库。

## 1. 本项目原创

仓库根目录 `LICENSE` 为 **GPL-3.0-or-later**（v0.4.0 起）；`v0.3.2` 及更早的 tag
仍按 MIT 提供（`LICENSE-MIT`）。以下均为本项目原创代码：

- Kotlin/Compose 应用层：播放器、多轨、EQ、波形、分离档位、边分离边播、歌单/导出等。
- 分离与流式播放实现：`StreamingSeparator`、`SegmentedSeparator`、`StemPcmRingBuffer`、`StemPcmDataSource` 等。
- JNI 胶水层：`app/src/main/cpp/sherpa_spike.c`、`avs3_audio_bridge.c` 等。
- NCM 模块 `app/src/ncm/`：NCM 容器解析/解密/导入/播放的**自写格式互操作实现**，默认不编译。
- `app/src/main/java/.../player/Avs3Bridge.kt`：main 源集到可选 NCM 源集的反射桥，原创 MIT。

## 2. AVS3-P3 参考实现（不在仓库）

AVS3-P3（`av3a`）的 UWA 参考实现受 **UWA Audio Vivid 代码共享政策**限制，**不随本仓库分发**。
UWA 官方 FAQ 说明：Audio Vivid 参考代码适用与 HDR Vivid（UWA Code Sharing Policy）**不同的另一份政策**，
且下载技术资料需要 UWA 会员账号。相关专利池、商标与标准文本边界见
[`AV3A_INVESTIGATION.md`](AV3A_INVESTIGATION.md) 第 9 节：

- `app/src/main/cpp/avs3dec/`（参考源码）
- `app/src/main/jniLibs/arm64-v8a/libAVS3AudioDec.so`
- `app/src/main/jniLibs/arm64-v8a/libVMFPlatForm.so`
- 自编译产物 `libavs3self.so` / `libneuralstem_avs3.so`

这些路径已被 `.gitignore` 挡住。本地调试需要时，用 `tools/fetch-avs3.sh` 自行获取，**不要提交**。

`app/src/ncm/.../Avs3AudioDecoder.kt` 等 AVS3 封装是**本项目原创的接口/封装代码**，不是 UWA 参考实现源码；它只在 `-Pwith_ncm=true` 且本地有参考库时才可用。

### AV3A 的“能解封装”不等于“能解码”

- FFmpeg 上游没有 AV3A decoder；只有 AVS3-P2 视频的 `libuavs3d`。
- OpenHarmony 的 FFmpeg patch 包含 AV3A parser/demux/mux，但**不含 decoder**。
- 带 AV3A 解码的 FFmpeg/Media3 fork 仍依赖央视频 SO、`libav3adec`、`libarcdav3a` 等外部/非自由库，不能因为 fork 代码是 Apache/LGPL 就当作可再分发。
- 详细调查、许可矩阵与建议见 [`AV3A_INVESTIGATION.md`](AV3A_INVESTIGATION.md)。

## 3. 第三方运行时/模型

- sherpa-onnx：Apache-2.0
- ONNX Runtime：MIT
- AndroidX / Media3 / Kotlin：Apache-2.0
- 分离模型权重：各自许可，**不入库**，用户在 App 内下载；商用/分发前需逐个核对。
- UVR/MDX-Net：转发来源 <https://github.com/k2-fsa/sherpa-onnx/releases/tag/source-separation-models>，
  权重上游 <https://github.com/TRvlvr/model_repo/releases/tag/all_public_uvr_models>。
  UVR 官方 README 声明其模型按 MIT 使用并要求署名 UVR 及其开发者：
  <https://github.com/Anjok07/ultimatevocalremovergui#license>。
  该声明只适用于 UVR 核心 UVR-MDX-NET 系列；Blane187 等聚合仓库混有 Demucs/MDX23C/Kim
  等第三方权重，不能把整个仓库统称 MIT。

详见根目录 [`NOTICE`](../NOTICE)。

## 4. 严禁提交

- UWA AVS3 参考源码/预编译库（路径见上）
- `cleanroom/`、`report/`、`HANDOFF.md`、`doc/` 等内部资料（公开仓库不需要）
- `keystore.properties`、`*.jks`、`local.properties`
- 测试音频/模型文件
- 任何没有明确 MIT/兼容许可的第三方实现

仓库已提供 `scripts/check-license-boundary.sh`，CI 会在构建前检查 tracked 文件是否包含上述禁止路径。

---

## Rubber Band（可选组件，v0.4.0 spike）

- 代码：`app/src/main/cpp/third_party/rubberband/`（vendored，含 `COPYING`）。
- 许可：**GPL-2.0-or-later 或商业双许可**（[官方说明](https://breakfastquay.com/rubberband/license.html)）。
- 本项目选择 **GPL-3.0-or-later** 口径（“or later” 允许；GPL-3.0 与现有 Apache-2.0 依赖兼容，GPL-2.0-only 不兼容）。
- **默认不打包**：只有显式 `-Pwith_rubberband=true` 构建才编入 `librubberband_jni.so`；
  默认构建（MIT）不含该组件。
- **含 RB 的构建产物整体为 GPL-3.0-or-later**，分发时须提供完整源码；
  若需闭源/商业分发，须另购 RB 商业授权。
- 官方明确：未购商业授权时**不能通过 Apple App Store 分发**（Android 不受此限）。

---

## v0.4.0 许可变更

- 自 **v0.4.0** 起，项目整体改为 **GPL-3.0-or-later**（因默认集成 Rubber Band）。
- **v0.3.2 及之前**的 tag 仍为 MIT，`LICENSE-MIT` 保留原文；这些版本可继续按 MIT 使用/fork。
- 需要 MIT 构建：`-Pwith_rubberband=false`（回退 Sonic）。
