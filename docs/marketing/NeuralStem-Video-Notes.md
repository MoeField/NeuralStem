# NeuralStem 演示视频说明（代替字幕）

**对应要求**：课程「营销展示」中的 Video 项（原第 13 周，已与期末提交合并）。
**时长**：2 分 06 秒 · 720×1600 · **中文界面**，有解说、无字幕，本文件即字幕与章节说明。
**录制环境**：BLUEFOX BF00A（Android 16）· NeuralStem v0.4.11 · 全程离线。

## 这个视频想说明什么

1. **它是一个能用的播放器，不是模型 demo。** 开场是播放器和播放控制，分离只是它的一项能力。
2. **完整链路能走通**：先在模型库里下载一次模型，再对当前歌曲做分离，播放不中断，
   随后在多轨混音页调音量 / mute / solo / EQ，歌单里还能继续导入和管理曲目。
3. **两个设计取舍能直接被看到**：
   - *边听边分离*：分离在后台跑，播放继续；已分离的部分自动接管，前缀未分离区会明确提示；
   - *单一时钟*：多轨、变速、变调、EQ 共用一个音频时钟，所以切换与调节不会出现轨间不同步。
4. **完全离线**：除了首次下载模型，全程没有账号、没有上传。

## 时间轴（约，±3 秒）

| 时间 | 画面 |
|---|---|
| 0:00 | 播放器：多轨播放，外环刻度为分离进度 |
| 0:10 | 模型库：Spleeter 2 轨（39 MB，MIT）首次下载 |
| 0:20 | 分离页：后台分离 15%，"前 24 秒未分离"的显式提示 |
| 0:35 | 播放器：已自动切到分轨，继续播放 |
| 0:55 | 混音页：人声 / 伴奏推子、mute / solo、EQ |
| 1:15 | 歌单：新建列表、导入单曲 / 文件夹 |
| 1:40 | 换歌（`katyusha.mp3`） |
| 1:50 | 混音页：EQ 调节 |

## 观看时不必期待

- 不是音质对比：默认模型是 2019 年的 Spleeter，报告里明确写了它的局限；
- 不是跑分：分离速度取决于机型，应用按实测速度给模型分档；
- 视频中的音乐仅用于功能演示。

## 相关材料

| 材料 | 文件 |
|---|---|
| 期末报告 | `NeuralStem-Report.pdf` |
| 海报（EN / 中文） | `marketing/NeuralStem-Poster*.pdf` |
| 社媒文案 | `marketing/NeuralStem-Social-Posts.md` |
| 90 秒分镜脚本 | `marketing/NeuralStem-Video-Script.md` |

---

### English summary

A two-minute screen recording of NeuralStem v0.4.11 on a BLUEFOX BF00A (Android 16, Chinese UI):
player → one-time model download → separation running in the background while playback continues →
multi-stem mixer (volume / mute / solo / EQ) → playlists → another track.
The point is that it is a working player first and a separation tool second; nothing leaves the
phone. There are no subtitles; this file is the accompanying note and chapter list.
