# NeuralStem — 演示视频说明（代替字幕）

**对应要求**：课程「营销展示」中的 Video 项（原第 13 周，已与期末提交合并）。

**录制环境**：BLUEFOX BF00A（Android 16）· 应用 v0.4.11 · 英文界面。
**音频**：录制时有解说；**视频未加字幕，本文件即字幕与说明**。

## 这个视频想说明什么

1. **它是一个能用的播放器，不是一个模型 demo。** 画面里先出现的是播放器、歌单和播放控制；
   分离只是它的一项能力。
2. **完整链路能走通**：导入本地音频 → 在手机上分离 → 多轨混音（音量 / mute / solo / EQ）→
   导出到 `Music/separate/`。
3. **两个设计取舍能直接被看到**：
   - 分离过程中播放不中断（"边听边分离"，水面线之前的音频先播原曲，之后自动切到分轨）；
   - 变速、变调、EQ 与多轨共用同一个音频时钟，所以调节时不会出现声画/轨间不同步。
4. **完全离线**：整个过程没有账号、没有上传；模型是首次使用时下载到本机的。

## 观看时不必期待

- 不是"音质对比"视频：默认模型是 2019 年的 Spleeter，报告里明确写了它的局限；
- 不是"跑分"视频：分离速度取决于机型，应用里按实测速度给模型分档；
- 视频里的音乐仅用于功能演示。

## 相关材料

| 材料 | 文件 |
|---|---|
| 期末报告（含架构、测试、评估） | `NeuralStem-Report.pdf` |
| 海报（EN / 中文） | `marketing/NeuralStem-Poster*.pdf` |
| 社媒文案 | `marketing/NeuralStem-Social-Posts.md` |
| 90 秒分镜脚本（若需重录） | `marketing/NeuralStem-Video-Script.md` |

---

### English summary

A short screen recording of NeuralStem v0.4.11 on a BLUEFOX BF00A (Android 16, English UI):
import → on-device separation → multi-stem mixing (volume / mute / solo / EQ) → export.
The point is that it is a working player first and a separation tool second; separation runs
alongside playback, speed/pitch/EQ share one audio clock, and nothing leaves the phone.
There are no subtitles; this file is the accompanying note.
