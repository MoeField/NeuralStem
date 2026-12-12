# NeuralStem — demo video script and submission assets

This file is a shooting script for the course deliverable "Video / social media posts" and a
capture checklist for the report. It is written so that it can be filmed in one take on a phone,
with no editing beyond trimming.

---

## 1. What to capture (before recording)

| Asset | Where | Notes |
|---|---|---|
| 5 screenshots | phone | Player (dark), Separate running, Mix with one stem soloed, Model library, Settings → Separation strategy |
| 1 light-theme screenshot | phone | Player with system light mode (proves the theme switch) |
| Screen recording | phone | Android's built-in recorder; 1080p, 30 fps is enough |
| One song | your own file | Use audio you have the right to publish; a Creative Commons track or your own recording |
| One model installed | app | Spleeter 2-stem is enough; it separates in ~30 s for a 4-minute song |

Screenshot tips: hide notification content, use a clean wallpaper, keep the status bar visible
(it shows this is a real device), and capture in portrait.

---

## 2. The 90-second video

Target: 90 s, one continuous screen recording with voice-over added in editing (or recorded live).

| Time | Shot | Voice-over | On-screen caption |
|---|---|---|---|
| 0:00–0:08 | Home screen → tap NeuralStem icon | "This is NeuralStem: a music player that splits a song into stems — on the phone, with no network." | **NeuralStem — offline stem player** |
| 0:08–0:20 | Player tab → tap Import → pick a track | "Import a song like any other player. Nothing is uploaded." | **No upload. No account.** |
| 0:20–0:35 | Separate tab → show tiers → tap Start | "It benchmarks the phone once, then offers only the models this device can actually run. Spleeter takes about thirty seconds for a four-minute song." | **Models ranked by *measured* speed** |
| 0:35–0:45 | Progress ring → player auto-switches to multi-track | "You don't have to wait: playback starts as soon as the first segment is separated." | **Listen while it separates** |
| 0:45–1:05 | Mix tab → mute vocals, solo bass, drag a fader | "Every stem has its own fader, mute and solo — so you can sing over the backing track, or hear just the bass." | **Per-stem volume · mute · solo** |
| 1:05–1:15 | Player → speed knob 0.71× → pitch −2 | "Slow it down without changing the pitch, or drop the key without changing the tempo." | **Speed and pitch, independent** |
| 1:15–1:25 | Press Home → notification shade → lock screen | "It keeps playing in the background, with lock-screen controls." | **Background playback** |
| 1:25–1:30 | Back to player, waveform running | "NeuralStem — separation that lives inside a player." | **github.com/MoeField/NeuralStem** |

Recording notes:

- Do the import **before** recording, or trim the wait; the separation start is the interesting part.
- Say numbers only if they are true on your device (the 30 s figure is for Spleeter on a mid-range
  phone; adjust).
- If the separation finishes before the take ends, cut to the Mix tab rather than waiting.

---

## 3. Social media posts (three lengths)

**X / Mastodon (short)**

> Built an offline Android player that splits a song into vocals / drums / bass / other **on the
> phone** — no server, no account. Each stem gets its own fader, and you can start listening before
> separation finishes. Kotlin + Compose + ONNX Runtime. Code: github.com/MoeField/NeuralStem

**LinkedIn (medium)**

> Most stem-separation tools assume a desktop or a cloud. NeuralStem is a small experiment in the
> opposite direction: a fully offline Android player that separates a track into 2 or 4 stems on the
> phone's CPU, then mixes them live.
>
> What was interesting to build: a single-clock audio mixer (one AudioTrack, one render thread), a
> separation pipeline you can listen to before it finishes, and a shared PCM cache that feeds both
> the waveform and playback from a single decode.
>
> 534 JVM tests, CI on x86-64 and ARM64, GPL-3.0. Source and APKs:
> github.com/MoeField/NeuralStem

**Reddit r/androidapps (long, read the subreddit rules first)**

> **NeuralStem — open-source offline stem player for Android (no account, no upload)**
>
> I built a player that separates a song into vocals/accompaniment (or 4 stems) on-device with
> ONNX Runtime, then lets you mix them: per-stem volume, mute, solo, speed and pitch, background
> playback.
>
> - Separation runs on the phone CPU; nothing is uploaded.
> - Models are downloaded once (28–172 MB) and verified by SHA-256.
> - You can start listening before separation finishes.
> - Android 6+, arm64 APK ~15 MB.
>
> It is a course project, so the separation quality is the 2019-era Spleeter/Demucs family —
> good enough for practice, not studio work. Feedback on the mixer UX is especially welcome.
> Source: github.com/MoeField/NeuralStem

Posting notes: put the video or a GIF in the first post, mention the licence (GPL-3.0) and that no
audio leaves the device, and do not use copyrighted music in the demo.

---

## 4. What still has to come from a device

- The five screenshots listed in §1 (needed for the report's UI section).
- The screen recording in §2.
- A short screen-capture of the separation progress (5 s is enough) for the social post.
