# NeuralStem — social media posts

Three ready-to-post variants. All claims match the report; no numbers are invented.

---

## 1. Launch post (X / Threads / Mastodon, EN)

> NeuralStem: an offline Android player that splits a song into stems **on the phone** and lets you
> remix them while it plays. 2 or 4 stems, 20 models tiered by measured speed, speed/pitch/EQ on one
> audio clock. No account, no uploads. GPL-3.0.
> → github.com/MoeField/NeuralStem
> #Android #OnDeviceAI #MusicTech #OpenSource

---

## 2. 小红书 / 微博（中文）

> 做了个完全离线的 Android 播放器：**NeuralStem**
>
> 歌可以在手机本地拆成「人声 + 伴奏」，或者鼓 / 贝斯 / 其他四轨；分离的同时就能听，音量、solo、
> EQ、变速变调都能单独调。
>
> 不上传、不登录、无广告；模型下载一次后完全离线。
> 开源 GPL-3.0，APK 和源码都在 GitHub。
>
> #Android #独立开发 #音乐制作 #开源

---

## 3. Engineering post (LinkedIn / r/androiddev, EN)

> Most on-device separation demos stop at "the model runs". The hard part is coexistence: a batch
> job that takes tens of seconds next to a real-time audio clock that must never underrun.
>
> NeuralStem handles it with one `AudioTrack` mixer for all stems, edge separation with a watermark
> and an explicit grey zone, and a PCM cache that can adopt a decode while it is still running.
> 534 JVM tests, CI on x86-64 and ARM64, and a two-hour fault-injected soak.
>
> The model is the easy part. The clock is the product.
> #Android #Kotlin #AudioEngineering #OnDeviceAI

---

## Assets

| Asset | File | Use |
|---|---|---|
| Poster, English (A4, 300 dpi) | `NeuralStem-Poster.pdf` / `.png` | print or post |
| Poster, 中文（A4, 300 dpi） | `NeuralStem-Poster-zh.pdf` / `.png` | 国内平台发布 |
| 90-second demo script | `NeuralStem-Video-Script.md` | record a screen capture + voice-over |
| Screenshots | repository `docs/figures/screens-*.png` | crop for posts |
| Demo clip (optional) | record with `adb shell screenrecord` | attach to the post |

## Notes

- Keep the "offline / no account" claim: it is the differentiator and it is true.
- Do not claim quality beats Demucs/UVR; the report says Spleeter is the fast default and larger
  models are slower than realtime on mid-range phones.
