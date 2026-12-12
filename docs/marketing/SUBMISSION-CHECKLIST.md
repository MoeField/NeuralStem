# Submission checklist — course requirements

The brief in the lecture slides listed two deadlines; for this cohort they were merged into a
single submission. The table maps each requirement to the file that satisfies it.

## A. Marketing presentation (originally week 13)

> "Video / Social Media posts / Poster etc., for presenting and marketing your App."

| Requirement | Delivered | File |
|---|---|---|
| Poster | ✔ A4, 300 dpi, print-ready | `NeuralStem-Poster.pdf` (PNG alongside) |
| Social media posts | ✔ 3 posts (EN launch, 中文 小红书, EN engineering) | `NeuralStem-Social-Posts.md` |
| Video | ◐ Script ready (90 s, shot-by-shot); recording is the remaining step | `NeuralStem-Video-Script.md` |
| Optional demo clip | screen recording of the flow; silent, captions in the script | record on device |

Because the brief says "Video / Social Media posts / Poster **etc.**", the poster plus the posts
already satisfy it. A recorded video is still the strongest option if one is required.

## B. Final report, APK, source code (originally week 14)

| Requirement | Delivered | File |
|---|---|---|
| Final report | ✔ 29 pages, English, figures/tables/references | `NeuralStem-Report.docx` / `.pdf` |
| APK | ✔ arm64-v8a, universal, x86_64 (v0.4.11) | `apk/` |
| Source code | ✔ full tree at tag `v0.4.11`, buildable offline | `source/NeuralStem-v0.4.11-source.zip` |
| Integrity | ✔ SHA-256 for every file | `SHA256SUMS.txt` |

## C. What a marker will look for

1. **Runs**: install `apk/app-universal-release.apk` (Android 8+), download the 39 MB Spleeter model
   from Settings → Model library, import audio, separate, mix.
2. **Complete**: 2- and 4-stem separation, edge separation, mixer with mute/solo, EQ, speed/pitch,
   playlists, export, background playback.
3. **Own work**: the report documents the architecture, invariants, tests and the two legally
   sensitive features (NCM, AVS3-P3) with their boundaries.
4. **Evidence**: 534 JVM tests, CI on two architectures, two-hour soak, measured throughput.
