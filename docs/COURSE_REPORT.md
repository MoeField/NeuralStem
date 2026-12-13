# NeuralStem: Offline On-Device Music Source Separation and Multi-Stem Playback on Android

**Course Project Report**

| | |
|---|---|
| Author | Ruan Likun (MoeField) |
| Student ID | 72515069 |
| Project | NeuralStem — an offline Android music player with on-device stem separation |
| Repository | <https://github.com/MoeField/NeuralStem> |
| Version covered | v0.4.11 (2026-12-10) |
| Date | December 2026 |

---

## Abstract

NeuralStem is an Android music player that splits a song into separate stems — vocals and
accompaniment, or four stems: vocals, drums, bass and other — entirely on the phone, and lets the
listener control each stem independently while the track plays. All inference runs locally on the
CPU through ONNX Runtime and sherpa-onnx; there is no server, no account and no network access
during separation or playback. The engineering problem is therefore not "how to run a separation
model once", but how to make a stateful real-time audio application behave correctly while a
resource-heavy neural network runs beside it: a single audio clock for several stems, a
separation pipeline that can be listened to before it finishes, a cache that survives a decode
happening for two purposes at once, and a playback service that must not lose the device's
media session when the process is restarted.

This report describes the system from requirements to evaluation. It presents the layered
architecture and the invariants that the implementation is built around, explains the single-clock
mixer, the streaming/edge separation pipeline, the shared PCM cache and the persistence model,
and reports the verification results: a 534-case JVM test suite, a two-hour device soak test
(6 652 operations, 27 forced restarts, zero crashes, zero ANRs), a measured end-to-end separation throughput
of approximately 7.9× realtime for the default Spleeter model on a mid-range reference device
(the steady-state benchmark the app reports is 8.5×; Section 7.3 explains the difference), and
a three-job continuous-integration pipeline that runs the same suite on both x86-64 and ARM64
hosts. It also reports what the project does not do well: there is no instrumented test in CI, the
quality ceiling is the 2019-era Spleeter model, and the AVS3-P3 decoder cannot be redistributed for
licensing reasons.

**Keywords:** music source separation; on-device machine learning; Android audio; real-time audio
mixing; software architecture; invariant-based engineering.

---

## 1. Introduction

### 1.1 Motivation

Listening to music analytically — learning a vocal line, transcribing a bass part, practising an
instrument against a backing track — is much easier when the instruments can be heard in
isolation. Professional tools for this have existed for years, but they generally assume a
desktop, a GPU, and either a cloud service or a large local model. On a phone, the constraints are
different: storage is limited, thermal budgets are tight, the application must survive being
backgrounded, and the user expects playback to start immediately and never stutter.

NeuralStem was built to explore that space: a fully offline Android player in which a song can be
separated into stems on the device, and in which those stems then become the audio sources of a
real-time mixer. The project began in September 2026 and has since gone through more than 500 commits and
85 tags, with 74 public releases (v0.2.6 to v0.4.11).

### 1.2 Problem statement

The task is to build an Android application that:

1. imports audio from the device's storage (including playlists and folder trees);
2. separates a track into 2 or 4 stems using a model that runs on the phone's CPU;
3. plays the original or the separated result, with per-stem volume, mute and solo;
4. preserves speed and pitch as separate, user-adjustable parameters;
5. keeps working when the activity is destroyed, the app is backgrounded, or the process is
   restarted;
6. never uploads audio and never requires an account.

The interesting difficulty is the interaction between (2) and (3). A separation model is a batch
computation that takes tens of seconds; playback is a real-time computation that must never
underrun. Making one run beside the other — and letting the user start listening before separation
has finished — is where most of the engineering effort went.

### 1.3 Contributions

This report makes the following contributions:

- **A single-clock multi-stem playback architecture.** All stems are read from one `AudioTrack` by
  one render thread at one frame position, after an earlier per-stem design produced 800–890 ms of
  inter-stem drift.
- **A streaming separation pipeline with an "edge" mode** that pre-allocates the full-length WAV,
  writes stems progressively, and switches playback over as soon as a gate threshold is reached.
- **A shared PCM cache with a single-decode optimisation**: one decode pass feeds both the waveform
  and the playback/separation cache, reducing first-waveform latency from more than ten seconds to
  one or two.
- **An invariant-based engineering process**: the non-obvious concurrency rules are written down as
  numbered invariants (I1–I5, J1–J4, K1–K4, L1–L2), each regression leaves either a test or a
  documented invariant, and a public remediation board tracks audit findings.
- **A product and platform study** (Sections 5.5 and 5.7): a record-deck interface in which colour
  carries meaning, a separation flow that exposes slow progress honestly, and an account of how the
  app fits Android's component, permission and background-execution models.
- **A verification story that includes negative evidence**: mutation testing of the cache code, an
  independently built ARM64 toolchain, and explicit reporting of what the test suite does *not*
  cover.

### 1.4 Report structure

Section 2 surveys the background and related work. Section 3 states requirements and design goals.
Section 4 describes the architecture. Section 5 details the implementation of the playback engine,
the separation pipeline, the PCM cache, persistence and UI. Section 6 describes the engineering
process and quality assurance. Section 7 evaluates the system. Section 8 discusses limitations and
lessons. Section 9 concludes.

---

## 2. Background and Related Work

### 2.1 Music source separation

Source separation estimates the individual instrument tracks that were mixed into a recording.
Classical approaches used spectral masking or non-negative matrix factorisation with hand-designed
priors; the modern approach is supervised deep learning on paired mixtures and stems.

**Spleeter** (Hennequin et al., 2020) popularised a U-Net operating on magnitude spectrograms with
a fixed number of output masks, and shipped pre-trained 2-, 4- and 5-stem models. Its advantage is
speed: the model is small enough that a four-minute song separates in tens of seconds on a phone
CPU. Its limitation is quality — it was trained on a limited dataset and produces audible bleed
between stems.

**Demucs** (Défossez et al., 2019) moved separation into the waveform domain with a
encoder–decoder and a bi-directional LSTM; the later *Hybrid Demucs* (Défossez, 2021) combines
spectrogram and waveform branches and served as a strong baseline in the 2021 Music Demixing
Challenge (Mitsufuji et al., 2021). Hybrid Demucs is substantially larger and slower than
Spleeter, which matters on a phone: the converted ONNX file used here is 172 MB and runs slower
than realtime on mid-range hardware.

**MDX-Net / UVR** denotes the family of models used by the open-source Ultimate Vocal Remover
application (Anjok07). UVR uses them for vocal/instrumental isolation, and they are distributed as
weights without a single quality benchmark; the application therefore labels them
*experimental* rather than ranking them. NeuralStem includes five "official" UVR models and
twelve experimental ones, all converted to ONNX by the sherpa-onnx project, and states their
provenance and licensing in the model catalogue.

A fourth family, **band-split RNN** and its successors, is not used here because the runtime this
project depends on (sherpa-onnx) does not provide a CPU-oriented implementation of it.

### 2.2 On-device inference

**ONNX Runtime** (Microsoft) provides the CPU execution provider used here; the fp16 graphs
distributed by sherpa-onnx keep model files in the 20–180 MB range, which is what makes them
practical on a phone.
**sherpa-onnx** (k2-fsa) wraps ONNX Runtime's C API and adds ready-made source-separation
pipelines, including the Spleeter-compatible front end and the UVR/MDX-Net front end used here.
The project links the sherpa-onnx C API through JNI and, for the Demucs graph, writes its own JNI
layer against the ONNX Runtime copy that sherpa-onnx bundles (1.28.2). It deliberately does not add
a second ONNX Runtime to the application, because two copies export the same symbols; a separate
benchmark module does link a newer runtime (1.29 with QNN/XNNPACK) but is packaged as its own APK.

### 2.3 Android audio playback

Android offers three relevant playback paths:

- **MediaPlayer / ExoPlayer** — high-level, handles decoding, buffering and audio focus, but owns
  the audio clock.
- **AudioTrack** — low-level, accepts PCM buffers and writes them to the mixer; the application
  owns the clock (the frame position) but must also own underrun handling, resampling and
  routing.
- **AudioEffect (Equalizer, etc.)** — platform effects attached to an audio session.

Media3/ExoPlayer (Google) is used as the *facade* player, because it integrates with
`MediaSession`, notifications, lock-screen controls, audio focus and background playback. The
multi-stem path, however, cannot use one ExoPlayer per stem: an experiment with four players
produced 800–890 ms of inter-stem offset and repeated underruns. NeuralStem therefore keeps
ExoPlayer for single-track playback and for the *main* stem in multi-track mode, and mixes all
stems itself through one `AudioTrack`.

**Sonic** (Cox) is used for time stretching and pitch shifting in the single-track path (through
ExoPlayer's `PlaybackParameters`) and in the multi-track path (inside the mixer's render loop);
**Rubber Band** is an optional, GPL-licensed alternative, disabled by default. The platform
`Equalizer` effect is attached to whichever audio session currently owns playback.

### 2.4 Related applications

Commercial applications such as Moises and LALAL.AI offer separation as a service, processing audio
on their servers behind a subscription; they can afford larger models and more stems, but the
user's audio leaves the device. Desktop tools such as
Ultimate Vocal Remover run state-of-the-art models locally but are not phone applications.
NeuralStem occupies the middle ground: strictly offline, phone-native, with deliberately modest
quality but immediate integration into playback, playlists and background media controls.

| | Runs offline | Separation on device | Per-stem mixing | Speed / pitch | Platform |
|---|---|---|---|---|---|
| Moises | no — service | no | yes | yes | mobile + web |
| LALAL.AI | no — service | no | limited | no | web |
| Ultimate Vocal Remover | yes | yes, desktop | no (exports stems) | no | desktop |
| **NeuralStem** | **yes** | **yes, phone CPU** | **yes** | **yes** | Android |

**Table 1.** Positioning against existing tools (approximate, late 2026; competitor features change
frequently). The column that matters for this project is the second: everything NeuralStem does
happens on the device.

---

## 3. Requirements and Design Goals

### 3.1 Functional requirements

| ID | Requirement |
|---|---|
| F1 | Import audio files (MP3, FLAC, WAV, M4A/AAC, OGG) and folder trees via the Storage Access Framework; maintain playlists with resume positions |
| F2 | Separate a track into 2 stems (vocals/accompaniment) or 4 stems (vocals/drums/bass/other) |
| F3 | Offer a catalogue of separation models of different sizes and speeds; download once, verify integrity, keep offline |
| F4 | Play the original track or the separated stems, with per-stem volume, mute and solo |
| F5 | Adjust playback speed (0.71×–1.40× by default, extendable to 0.25×–4×) and pitch (±12 semitones) independently |
| F6 | Provide a multi-band equalizer, waveform seeking, and a coloured multi-stem waveform overlay |
| F7 | Continue playing in the background with media notification and lock-screen controls |
| F8 | Export separated stems as WAV files to the shared Music collection |
| F9 | Start listening before separation has finished ("separate while playing") |

**Table 2.** Functional requirements.

### 3.2 Non-functional requirements

| ID | Requirement | Target |
|---|---|---|
| N1 | Fully offline separation and playback | No network except model download |
| N2 | Minimum Android version | API 23 (Android 6.0) |
| N3 | Separation throughput (default model, mid-range phone) | ≥ 5× realtime |
| N4 | Peak memory during separation | < 1 GB |
| N5 | Playback continuity under background execution | No audible dropouts; graceful pause when separation cannot keep up |
| N6 | Correct behaviour under process death and activity recreation | Session state restored from the service |
| N7 | Licence compliance | No redistributed decoder whose licence forbids it |

**Table 3.** Non-functional requirements.

### 3.3 Design principles

Four principles shaped the implementation, and most of the architecture follows from them.

1. **Single source of truth per subsystem.** Playback position has one owner (the mixer's frame
   counter in multi-track mode, ExoPlayer in single-track mode); separation state has one owner
   (a single-actor domain with a pure reducer); the playlist file has one writer.
2. **UI observes, it does not own.** ViewModels map state and dispatch intents; they never hold
   the authoritative copy of playback or separation state.
3. **Heavy work off the main thread, with explicit ownership.** Decoding, separation, file
   validation and network I/O run on IO dispatchers; cross-thread writes are enumerated and
   guarded rather than left to convention.
4. **Every regression leaves an artefact.** A fixed bug produces either a test or a numbered
   invariant in the architecture document; this is checked during review.

### 3.4 Technology stack

| Layer | Choice | Version |
|---|---|---|
| Language / UI | Kotlin + Jetpack Compose (Material 3) | Kotlin 2.2.10, Compose BOM 2026.02.01 |
| Build | Gradle / AGP | 9.8.2 / 9.5.2 |
| SDK | minSdk 23 · targetSdk 37 · compileSdk 37 | — |
| Native | NDK / CMake | 30.0.16248370 / 4.1.2 |
| Playback | Media3 / ExoPlayer + custom `StemMixer` | 1.11.1 |
| Time/pitch | Sonic (default), Rubber Band (optional, GPL) | — |
| Inference | sherpa-onnx + ONNX Runtime | sherpa-onnx 1.13.8 (bundles ORT 1.28.2) |
| Concurrency | Kotlin Coroutines | 1.11.0 |
| Background | `MediaSessionService` + `dataSync` foreground service | — |

**Table 4.** Technology stack (versions at v0.4.11).

---

## 4. System Architecture

### 4.1 Layered view

The application is organised in four layers (Figure 1). The UI layer contains Compose screens and
three ViewModels. The domain layer contains the separation state machine, the playback session
model and the persistence stores. The service layer owns the real audio output and the media
session. The platform layer is Android itself: audio, storage, media session and notifications.

![Figure 1. Layered architecture of NeuralStem.](figures/architecture.png)



**Figure 1.** Layered architecture of NeuralStem.

### 4.2 Data flow

A track's life has three phases (Figure 2): import, preparation and playback.

![Figure 2. Data flow from import to audible output.](figures/dataflow.png)



**Figure 2.** Data flow from import to audible output.

### 4.3 Module inventory

| Module | Files | Lines (Kotlin) | Responsibility |
|---|---:|---:|---|
| `player/` | 51 | 11 991 | playback engine, mixer, ExoPlayer facade, waveform, EQ, speed/pitch |
| `spike/` | 38 | 11 576 | separation pipeline, edge session, model inference, WAV I/O, state machine |
| `settings/` | 10 | 3 451 | model catalogue, downloader, settings UI |
| `playlist/` | 9 | 2 056 | playlist store, importer, SAF grants |
| `ui/` | 4 | 980 | shell, navigation, theme |
| `export/` | 1 | 300 | MediaStore export |
| `devtools/` | 5 | 529 | debug-only command service and probe tools |
| Native (`cpp/`) | 105 | 53 217 (C/C++) | JNI bridge, sherpa-onnx and ORT linkage, Rubber Band, AVS3 bridge (optional) |

**Table 5.** Module inventory. Line counts include comments; the native figure includes the
vendored Rubber Band sources.

### 4.4 Threading model

| Thread | Owns | Rules |
|---|---|---|
| Main | Compose, ViewModels, service lifecycle | Never blocks; commands are posted to the service |
| `StemMixer` render thread | frame position, `AudioTrack` writes, per-stem gains | Sole writer of the audio clock; never blocks on IO |
| IO (`limitedParallelism(1)`) | decode, separation, file validation, export | Serialised to keep one writer per cache directory |
| Coroutine scopes in ViewModels | UI state assembly | Cancelled with the lifecycle |
| Separation actor | state transitions | All separation events are serialised through one actor |

**Table 6.** Thread ownership. The single render thread and the single-writer IO dispatcher are the
two structural decisions that most of the concurrency rules depend on.

### 4.5 Invariants

The architecture document defines fifteen numbered invariants. They are the project's most
valuable design artefact because they encode failures that are expensive to rediscover; the table
below summarises each rule together with the failure it prevents.

| ID | Invariant | Failure it prevents |
|---|---|---|
| I1 | Multi-track playback has exactly one audio clock and one `AudioTrack` | 800–890 ms inter-stem drift measured with per-stem players |
| I2 | Rebuilding an `AudioTrack` must call `play()` and re-attach the EQ | Silent playback and lost equalizer after a write error |
| I3 | End-of-track restart must not lose the writer | UI showing "playing" with no audio |
| I4 | Fully muted is not the same as no data: still advance the clock | False end-of-track while the song is playing |
| I5 | `isPlaying` has one writer per mode | Notifications and UI disagreeing |
| J1 | Separation has a single writer (one actor) | Interleaved state transitions |
| J2 | `Stopping` must be terminable; cancellation has a watchdog | Permanently busy UI |
| J3 | Only `coverage.complete` may attach for export or full playback | Exporting half-silent files |
| J4 | Decode results must be guarded by a generation counter | Old decode overwriting the new track |
| K1 | Playlist saves merge progress inside a lock | Lost resume positions |
| K2 | A corrupted playlist file is read-only until repaired | Progress writes destroying the file |
| K3 | Cached audio is reusable only if its header and length agree | Half-written WAV treated as complete |
| K4 | SAF grants are released by their actual permission bits | Leaked grants, broken folders |
| L1 | Release builds are signed, versioned from tags, and free of UWA binaries | Broken auto-update, licence breach |
| L2 | External inputs are gated to the app's own UID and debug builds | Attack surface in release |

**Table 7.** Core invariants.

---

## 5. Implementation

### 5.1 Playback engine

#### 5.1.1 Single-clock mixing

The mixer (`StemMixer`) owns one `AudioTrack`, one render thread and one 64-bit frame position.
Each render pass reads a block of frames from every stem at the *same* frame position, applies the
per-stem gain (volume × mute/solo), sums the results, and writes the mixed block to the track.
Speed and pitch are applied by inserting a `SonicStage` between the source readers and the mixer,
so that time-stretching happens once on the summed signal rather than per stem.

The design has three consequences that shaped the rest of the code:

- **Position must come from the mixer**, not from the ExoPlayer facade. In multi-track mode the
  facade is muted and continues to report its own position, which drifts from the mixer's. The
  service publishes the mixer's position through session extras, and the UI uses that value for
  seeking and resume.
- **Underruns must be handled at the mixer level.** The render loop is a blocking write; if a stem
  is not yet available (edge separation in progress), the loop either waits at the gate or writes
  silence while advancing the clock, depending on the separation state. Invariant I4 fixes which
  of the two is correct.
- **Rebuilding the track is a compound operation.** When `AudioTrack.write` returns an error the
  track is released, recreated, `play()`ed, and the new audio session ID is propagated to the
  service so that the equalizer can be re-attached (I2).

#### 5.1.2 Speed and pitch

Single-track playback delegates speed and pitch to ExoPlayer's Sonic implementation through
`PlaybackParameters`. Multi-track playback applies the same algorithm inside `SonicStage` on the
mixed stream; this keeps the two modes perceptually consistent and avoids re-implementing
time-domain pitch shifting. The default speed range is 0.71×–1.40× because the settings screen
exposes a conservative preset; the full 0.25×–4× range is available behind a setting. Pitch is
specified in semitones and converted to a speed factor of 2^(n/12) for Sonic.

Rubber Band is an optional, GPL-licensed alternative used for offline export experiments. It is
compiled out by default and is kept behind a build flag (`-Pwith_rubberband=true`).

#### 5.1.3 Equalizer

The equalizer uses the platform `android.media.audiofx.Equalizer` attached to the audio session of
whichever track is audible. The band count is device-dependent (typically 5), and the UI adapts to
it. `EqHost` centralises attach/retry/snapshot logic, because the effect must be re-attached
whenever the audio session changes — after a track rebuild, after switching between single-track
and multi-track, and after a service restart. Failures are retried and reported but never crash
playback.

#### 5.1.4 Waveform

The waveform is a Compose `Canvas` driven by an envelope of (min, max) pairs at 50 points per
second, independent of the source sample rate. Two latency problems were addressed in v0.4.4 and
v0.4.5:

1. **First paint.** Previously the waveform waited for the full PCM decode (more than ten seconds
   for a long track). The extractor now decodes once and emits partial envelopes while decoding,
   so the waveform appears within one to two seconds and grows as data arrives.
2. **Stability.** The overview ring used the *decoded* duration as a fallback when ExoPlayer had
   not yet reported the real duration; when the real duration arrived, the whole waveform jumped
   and compressed. The fix is to draw nothing until the duration is known, to stabilise the
   duration against small fluctuations, and to keep the smoothing anchor keyed on the track name
   only — including the duration in the key caused a re-anchor on every duration update.

In multi-track mode the same envelope is drawn once per stem and coloured by stem, so the ring shows
which parts of the track exist as separated audio and which are still the original mix.

### 5.2 Separation pipeline

#### 5.2.1 State machine

Separation is a sequence of asynchronous steps with cancellation at every stage. Rather than
letting each screen manage its own flags, the project models the process as a domain: a single
actor receives events, a pure reducer computes the next snapshot, and effects (decode, infer,
write) are executed outside the actor and fed back as events. The reducer is pure, so the entire
state machine is unit-testable without a device; 63 reducer tests cover the transition table,
including cancellation races and stale-job events.

States: `Idle → Decoding → Separating → Finished | Failed | Stopped`, with `Stopping` as an
explicit state that has a watchdog (J2): if cancellation does not complete within two seconds, the
domain synthesises a `JobStopped` event so the UI cannot remain busy forever.

![Separation state machine](figures/states.png)

**Figure 3.** Separation state machine. `Stopping` exists so that cancellation is a
state the domain can observe, not an absence of state.

#### 5.2.2 Model catalogue and download

The application ships no model weights. `ModelCatalog` describes 20 model packs:

| Family | Packs | Size per pack | Notes |
|---|---:|---|---|
| Spleeter 2-stem (fp16) | 1 | 2 × 19.7 MB (≈39 MB) | default; ≈7.9× end-to-end, 8.5× steady-state |
| Spleeter 4-stem (fp16) | 1 | 4 × 19.7 MB | same generation, finer granularity |
| Demucs `htdemucs` | 1 | 172 MB | quality-first; slower than realtime on mid-range devices |
| UVR / MDX-Net (official) | 5 | 28–64 MB | vocal- and instrument-oriented; labelled "experimental" |
| UVR / MDX-Net (experimental) | 12 | 28–66 MB | stem order verified, sound quality not subjectively ranked |

**Table 8.** Model catalogue summary.

Downloads are resumable, verify SHA-256 *and* exact byte length, and are mirrored through a
configurable proxy when GitHub is unreachable. A size tolerance of ±64 KB is used only because
HTTP mirrors occasionally re-chunk archives; the expected byte counts are real measurements, not
rounded estimates — an earlier rounded constant caused downloads to be permanently reported as
"not installed".

#### 5.2.3 Segmented separation

For the 2-stem path, separation is streamed over the song in segments with overlap and
cross-fade. The reason is memory: a four-minute stereo song at 44.1 kHz is about 85 MB as fp32 PCM,
and a 4-stem model would need four such tensors. Working in segments bounds peak memory to one or
two segments plus the model. Segment boundaries are cross-faded to avoid clicks, and stem gains are
normalised so the sum of stems approximates the original mixture.

For Demucs the pipeline uses a custom STFT front end (`DemucsStft`) and a single ONNX session,
because sherpa-onnx does not support the 4-stem Demucs graph.

#### 5.2.4 Edge separation ("separate while playing")

The feature that distinguishes the application is that the user can start listening while
separation is still running. The implementation (`EdgeSeparationSession`):

1. pre-allocates a full-length WAV file per stem, so that frames can be written out of order and
   the header patched at the end;
2. separates ahead of the play head into a ring buffer sized to a fixed number of seconds;
3. raises a *gate* when enough contiguous audio exists to switch playback over;
4. keeps a *watermark* of contiguous correctly-written frames; seeking behind the watermark is
   allowed, seeking beyond it is a "grey zone" that the UI reports as not yet separated;
5. pauses playback rather than emitting silence when the separator falls behind (for slow models);
6. persists the start frame and watermark so that a restart can resume.

The design accepts partial coverage by construction, which is why invariant J3 distinguishes the
edge path (partial coverage allowed, auto-attach) from full and manual attaches (coverage must be
complete) and from export (complete coverage required).

**Design take-away.** Separation is treated as a degradable service rather than a prerequisite:
every consumer must remain correct when it is absent, partial or slower than playback, and the
partial cases — not the happy path — are what the state machine and the tests are built around.

#### 5.2.5 Cache and manifest

Separated output lives in an app-private cache directory keyed by `sourceHash + engine`. Each
directory contains a `MANIFEST.json` with frame counts, sample rate, channel count, coverage and
timestamps, plus the stem WAVs. Cache validity is determined by parsing each WAV header and
checking that the declared data length matches the file length and the frame count (K3) — file
existence or a nonzero size is not sufficient, because a process kill during a write produces
exactly that state.

The manifest is written after the audio files are flushed and fsynced, then renamed atomically; a
cache hit is only accepted when both the audio and the manifest agree.

### 5.3 Shared PCM cache and the single-decode optimisation

#### 5.3.1 Why a PCM cache

Decoding compressed audio is expensive (seconds per song) and happens for several purposes: the
waveform needs the samples, the mixer needs them if the track is separated, and the export path
needs them if the user exports a stem. Without a shared cache, the same MP3 could be decoded three
times. `PcmStore` therefore owns a single decoded copy per source, keyed by a content descriptor
(URI, size, last-modified), and hands out leases so that the LRU cannot evict a file in use.

#### 5.3.2 One decode, two uses

The cache originally filled itself through a full decode whose output was then used by the
waveform. That made the waveform wait for the entire decode. v0.4.4 inverted the dependency: the
waveform extractor performs one streaming decode that simultaneously (a) emits a growing envelope
and (b) writes the complete WAV, and then *adopts* the WAV into `PcmStore`. The playback and
separation paths find a ready cache entry and skip decoding entirely.

Adoption is not a simple file move: the cache may already be decoding the same source for
separation, the target file may need a cross-filesystem copy, and the adopted file must never be
registered if it is truncated. The implementation therefore:

- validates the incoming WAV header before adopting and re-validates the final file afterwards;
- deletes a partially written target if a copy fallback fails;
- refuses to overwrite an in-flight decode blindly: the decoder checks, before renaming its output,
  whether the cache entry is still "decoding", and discards its result if adoption has won;
- always completes the decoder's session, even if the entry was adopted, so that waiters cannot
  hang;
- is covered by three race tests that suspend a fake decoder, adopt in the middle, and assert both
  the file and the session outcome.

This part of the system was additionally examined with mutation testing (Section 7.2): each of the
two defensive checks can be removed without failing the suite (they are redundant), but removing
both fails the race test, which is the intended end-to-end property.

**Design take-away.** The cache is a concurrency boundary rather than a speed trick: most of its
complexity exists so that one decode can serve three consumers without any of them ever observing a
partially written file.

### 5.4 Persistence and storage access

- **Playlists.** `playlists.json` is written with a temporary file, fsync and rename. Saves merge
  the in-memory snapshot with the on-disk progress under a lock (K1), so a ViewModel snapshot
  cannot overwrite the resume position the service just wrote. A corrupted file is backed up,
  marked corrupt, and refused for writes until repaired (K2).
- **SAF grants.** Folder imports take a persistable tree grant; single files take a persistable
  document grant. Grants are released with the actual permission bits that were taken (K4), and a
  lost grant marks the track as "needs re-authorisation" rather than deleting it.
- **Resume position.** Stored as the original queue URI, never as the internal temporary URI used
  by NCM/AVS3 decoding, so that a cold start can match it.
- **Export.** MediaStore inserts with `IS_PENDING=1`, writes, then clears the flag; on failure the
  pending row is deleted. Export requires complete coverage and is bound to the track it was
  produced from.

### 5.5 User experience and interface design

The application is judged not only on whether it separates audio but on whether the result feels
like a product. This section describes the interface concept, the reasoning behind it, and the
parts of it that are specific to this project rather than borrowed from an existing player.

#### 5.5.1 Design language

The visual language is a dark "DJ console": a near-black background (`#0B0F12`), a single cyan-green
accent (`#00E5C0`) for everything that is *played* or *active*, a violet secondary, and coral red for
mechanical parts such as the tonearm. A light theme is provided and follows the system setting, with
a darker accent to keep contrast on white. Dynamic colour (Material You) is deliberately **disabled**:
it would replace the accent and break the rule that colour carries meaning.

That rule is the core of the visual design:

- **cyan** = the part of the track that has been played, or the action that is currently available;
- **slate** = audio not yet played;
- **coral** = the physical metaphor (the tonearm), deliberately distinct from the data colours.

The shell has five destinations — Playlists, Player, Separate, Mix, Settings — ordered so that
listening comes first and configuration last. The interface is bilingual (English and Chinese): all
user-facing strings, including the model catalogue, licence notices and error messages, live in
Android string resources and follow the system or per-app language.

#### 5.5.2 The player as a record deck

The player screen is not a standard list-with-progress-bar layout. It is a deck: a circular groove
whose outer ring carries the waveform, whose inner ring carries the song title running along the
curve, whose arc shows progress, and a tonearm that points at the current position. Speed and pitch are rotary knobs at the sides.

Three arguments drove this design:

1. **Vertical space is the scarce resource.** A ring uses the upper half of the screen for waveform,
   title and position simultaneously, leaving the lower half free for transport controls and the
   stem mixer. A horizontal waveform would need its own band.
2. **It provides a physical model.** "Playing a record" is a mental model every user already has;
   the tonearm gives position a visible referent, which is easier to read at a glance than a
   percentage.
3. **It creates a single, large seek target.** The ring is tappable, which matters on a phone held
   in one hand.

The trade-off is precision: a ring is a poor control for frame-accurate seeking, so a conventional
progress bar remains available for that purpose. The ring is for orientation, the bar for surgery.

![The player and settings screens](figures/screens-player.png)

**Figure 4.** The player in multi-track mode with the coloured stem rings (left), the separation
policy with tiers derived from the measured device speed, the settings root, and the light theme.
The outer ticks in the first screenshot are separation progress. Screenshots taken on a BLUEFOX
BF00A (Android 16) running v0.4.11.

#### 5.5.3 Mixing stems

The mix view lists one row per stem: the stem name, a horizontal level slider with a percentage
readout, and two small buttons — mute and solo — beneath it. Horizontal sliders were chosen because
each row also carries text and the mute/solo controls; a vertical fader would need a taller row and
would push the equalizer off the screen. Solo follows console convention: it temporarily overrides
mute, so a single stem can be auditioned without losing the mute state the user had set. The
equalizer sits directly below the mixer on the same page, so tone and balance are adjusted together.

#### 5.5.4 Separation as a visible, honest process

Separation is the part of the application where the system can fail slowly, so the interface treats
it as a first-class process rather than a spinner:

- **Tiers are derived, not declared, and the user can prune them.** On first launch a short
  benchmark measures the device and groups models into speed tiers (≥2×, 0.9–2×, 0.4–0.9×, <0.4×
  realtime). The separation screen only offers tiers that are installed and enabled, so a user on a
  slow phone is never invited to pick a model that would take twenty minutes. Tiers can be disabled
  individually, and where several installed models share a tier the user chooses which one it uses.
- **Progress is shown in two places.** The separation page shows a progress ring, and the player's
  outer ring is ticked with separation progress, so the state is visible while listening.
- **Coverage is shown honestly.** Before the watermark, the waveform is drawn as "not yet
  separated" rather than silently playing silence; seeking into that region produces an explanation,
  not a broken experience.

![Separating, mixing and the model library](figures/screens-flow.png)

**Figure 5.** Separating while playing: the prefix that is not yet separated is reported explicitly
and the automatic switch to the separated stems is announced in a toast (left). The stem mixer with
solo engaged on the accompaniment (middle), and the model library grouped by download size with the
measured speed of each group (right). Stem labels, durations and the model catalogue follow the
UI language.

#### 5.5.5 The story behind the application

The name is a contraction of *neural* and *stem*. The project started from a personal use case —
learning a song by removing the vocals, transcribing a bass line by isolating it — and existing
tools either upload the audio or assume a desktop, so the brief became: **a player that happens to
separate, rather than a separation tool that happens to play**.

That inversion explains most of the product decisions: separation runs inside a normal listening
session, the player works before any model is downloaded, models are optional and swappable, and
nothing requires an account or a network. Slowness is not hidden but designed around — tier
selection, "separate while playing", honest coverage — which is where most of the effort went.

#### 5.5.6 Localisation

Every user-facing string lives in Android string resources rather than in Kotlin literals. That
includes the parts that are easy to forget because they look like data: the 20-entry model
catalogue (display names, licence notes, speed annotations), the separation-domain notices, and
download and decode errors. Catalogue entries therefore hold resource IDs and arguments, not text,
and the UI resolves them with `stringResource`; the same mechanism serves the notification text and
the track-title badges. The English build was verified on the device rather than in the IDE — the
screenshots in Figures 4 and 5 are from that build — and the Chinese original is preserved as the
default resource set.

### 5.6 Native layer

The native layer is deliberately thin: a JNI bridge that creates and frees sherpa-onnx and ONNX
Runtime sessions, copies input/output tensors, and exposes a small C API to Kotlin. Model files
are memory-mapped or read into sessions at start-up; inference runs on the CPU with a fixed thread count:
four threads for the sherpa-onnx paths and six for Demucs, which a device benchmark found to be the
sweet spot (eight threads was about 60% slower, because the scheduler spilled onto efficiency cores).

The AVS3-P3 decoder is **not** part of the repository. Its reference code is member-only and cannot
be redistributed, and the patent position is separate (Section 6.6.3). The project therefore ships a MIT-licensed bridge that loads an optional
`libavs3self.so` at runtime via `dlopen`, and documents a `tools/fetch-avs3.sh` script for users
who want to build it locally. Without the decoder, AVS3 tracks are rejected at import time and
nothing else breaks.

The legal reasoning behind this arrangement — and the separate question of NCM containers — is
discussed in Section 6.6.

### 5.7 Android platform integration

The preceding sections describe the system in terms of its own abstractions. This section describes
how it sits on Android, because on this platform the component model, the permission model and the
background-execution rules are not implementation details — they determine what the application is
allowed to do at all.

#### 5.7.1 Components and lifecycle

The application has a single `Activity` (`MainActivity`) hosting Compose, and no fragments;
navigation and screen state live in `AppShell` and the ViewModels. Playback lives in a
`MediaSessionService`, which the UI binds to through a `MediaController`. Custom commands are
dispatched through the session and gated to the application's own UID, so no external controller can
issue them.

Three lifecycle paths matter:

- **Configuration change.** Compose recomposes, ViewModels survive; only session state is re-read.
- **Activity recreation.** The service keeps playing and the new activity rebuilds from session
  extras and the playlist store; debug-only automation intents are consumed once and guarded by
  `rememberSaveable` so a rotation cannot replay them.
- **Process death.** The service restarts and the queue reloads from `playlists.json`. Cached stems
  are re-attached automatically only while the media session survives. After a cold start, running
  separation again from the separation page hits the cache, completes in about a second and attaches.
  If the cache was evicted, playback continues unseparated and the UI says so.

#### 5.7.2 Background execution and the media session

Playback runs in a foreground service of type `mediaPlayback`. Separation adds `dataSync` while a
job is running. Two platform behaviours influenced the design:

- **Cgroups.** A process in the background receives a low-priority CPU share. Measured separation
  throughput roughly halves without the foreground service, which is why separation is always
  promoted to the foreground while it runs.
- **Foreground-service quotas.** Android limits how long a `dataSync` service may remain in the
  foreground. A two-hour soak test found a real defect here: after the separation job reached its
  terminal state, the service stayed in the foreground, consuming the application's quota and
  eventually causing the system to refuse a new foreground promotion. The fix is to leave the
  foreground state as part of the terminal transition, which is now covered by a test and by the
  service lifecycle code.

The `MediaSession` is also the integration point for notifications, lock-screen controls and audio
focus. The session always uses the facade player, which is muted in multi-track mode, so that the
system's controls continue to work while the audible signal comes from `StemMixer`.

#### 5.7.3 Permissions and storage access

| Permission / API | Purpose | Compatibility strategy |
|---|---|---|
| `READ_MEDIA_AUDIO` | import audio from shared storage | requested on API 33+; `READ_EXTERNAL_STORAGE` on API ≤ 32 |
| `POST_NOTIFICATIONS` | media notification | runtime request on API 33+; notifications already permitted below |
| `INTERNET` | model download only | never used for audio; separation is offline |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `FOREGROUND_SERVICE_DATA_SYNC` | declare service types | required from API 34; no-op on older versions |
| Storage Access Framework | folder and file imports | `OPEN_DOCUMENT` / `OPEN_DOCUMENT_TREE`; persistable grants |
| `MediaStore` | export of separated stems | `IS_PENDING` insert, write, clear; no legacy write permission |

**Table 9.** Permissions and platform APIs.

The application deliberately does **not** request `WRITE_EXTERNAL_STORAGE`: all writes go through
`MediaStore`, which works from API 29 onwards and needs no legacy permission. Imports use SAF
persistable grants rather than broad storage access; when a playlist entry is deleted, the
corresponding grant is released, and when a grant is lost the track is marked as needing
re-authorisation instead of being removed.

#### 5.7.4 Compose state and recomposition

The UI follows unidirectional data flow: ViewModels expose `StateFlow`s, screens collect them with
`collectAsState`, and user actions are dispatched back as intents. Two Compose-specific lessons are
worth recording:

- **Effect keys must identify the track, not derived values.** The waveform smoothing effect was
  originally keyed on `(track name, duration)`. Because ExoPlayer reports the duration as 0 and then
  as the real value, every duration update restarted the effect, re-anchored the smoothing and made
  the progress indicator jump. The fix is to key the effect on the track identity only and to
  stabilise the duration separately.
- **Emission rate is a UI decision.** The waveform is drawn in a `Canvas` that invalidates every
  frame, but the data feeding it is throttled: 50 envelope points per second are enough, and the
  emitter was moved from 300 ms to 100 ms after checking the recomposition cost on a device.

#### 5.7.5 Audio APIs

The mixer configures `AudioTrack` with 16-bit PCM, stereo, the source sample rate, and a buffer of
roughly twice `getMinBufferSize`. Attributes are `USAGE_MEDIA` and `CONTENT_TYPE_MUSIC` so that the
system applies the right volume curve and effects. The equalizer attaches to the track's audio session
and must be re-attached whenever the track is rebuilt; `EqHost` owns that retry logic. Underruns are
observed through the track's statistics and through whether the frame position advanced, rather than
inferred from `isPlaying`, which is unreliable in multi-track mode.

### 5.8 Build, packaging and compatibility

| Decision | Rationale | Cost |
|---|---|---|
| ABI splits for `arm64-v8a` and `x86_64` | 15.5 MB and 16.5 MB instead of 29.3 MB universal | two artefacts to publish |
| R8 + resource shrinking on release | removes unused Kotlin/AndroidX code | keep rules for JNI entry points and reflection |
| Debug-only components in `src/debug` | test hooks never reach release | build variant wiring |
| Vendored sherpa AAR and prebuilt ORT libraries | reproducible builds without network at build time | ~70 MB in the repository |
| `minSdk 23` with runtime guards | broad device coverage | per-API branches for notifications, service types |
| `targetSdk 37` (preview at the time) | required by current AndroidX | CI must install a preview SDK |

**Table 10.** Packaging and compatibility decisions.

Release APKs are also published through a self-hosted F-Droid index with a stable signing key and
URL, so users can install and receive updates without Google Play. Two compatibility details deserve mention. First, the native sherpa-onnx libraries are not aligned
for 16 KB memory pages, which devices running Android 15+ with 16 KB pages require and which Google
Play began enforcing during 2025; the project uses
`useLegacyPackaging` and documents the limitation rather than silently shipping a package that
fails on some devices. The practical consequence is a distribution constraint rather than a runtime
one: a submission that must satisfy Google Play's 16 KB requirement would need the vendored
libraries rebuilt or replaced, so this build targets devices whose loader still accepts 4 KB-aligned
libraries and says so. Second, the release build contains no model weights: the APK is 15–29 MB,
while a single Demucs model is 172 MB. Models are downloaded once, verified by SHA-256 and byte
length, and stored in app-private storage — which also means that uninstalling the application
deletes them.

---

## 6. Engineering Process and Quality Assurance

### 6.1 Invariant-driven development

The project's approach to correctness is unusual for a student project and is, in hindsight, the
main reason it remained maintainable through more than 500 commits. Instead of relying on code review to
rediscover concurrency rules, the rules are written down as numbered invariants, each with:

- the rule itself;
- the rejected alternative design;
- the failure mode it prevents;
- the test or probe that guards it.

There are 15 invariants across playback (I1–I5), separation (J1–J4), persistence (K1–K4) and
release/safety (L1–L2). The document is updated in the same commit that changes an invariant, and
`docs/REVIEW_CONVENTIONS.md` makes this a review gate.

### 6.2 Audits and remediation

Two structured audits were run during development. The first (v0.2.42–v0.2.49) produced 6 P0 and
12 P1 findings; the second (v0.2.60) produced 2 P1 and 20 P2 findings. The remediation board (`docs/REMEDIATION_STATUS.md`) tracks each finding
with a status, the version that fixed it, and a verification level ranging from "code change, not
tested" (V0) to "fault injection plus regression test" (V3). Two findings were deliberately kept:
one NCM permission needed for the optional build, and one known limitation of the third-party
AVS3 decoder's output-bounds check.

The audits found real defects that would otherwise have shipped, including:

- an exported stem being enabled while the cache entry was incomplete (P1-A);
- a cross-thread race on the multi-stem track list (P1-B);
- the separation foreground service remaining alive after the job finished, exhausting the
  `dataSync` quota (found by a two-hour soak test).

### 6.3 Testing strategy

The suite is deliberately biased towards pure JVM tests: they run in milliseconds, need no device,
and cover the parts where the bugs actually live — state machines, caches, reducers, parsers,
mixing arithmetic, WAV validation. Device-dependent behaviour (AudioTrack, MediaSession, SAF) is
tested manually with a documented black-box probe protocol.

| Area | Tests | What it covers |
|---|---:|---|
| `spike/` (separation) | 268 | reducer table, coverage, cache validity, WAV I/O, model catalogue, streaming overlap |
| `player/` | 173 | mixer sink, ring buffers, Sonic stage, EQ, drift, playing source, waveform cache, PCM store |
| `playlist/` | 39 | store corruption, grants, import types, codec probing |
| `settings/` | 39 | model catalogue integrity, downloader, settings |
| `export/` | 13 | naming, pending-row rollback, coverage gate |
| misc | 2 | JUnit sanity tests |
| **Total (JVM)** | **534** | run in CI on x86-64 and ARM64 |
| Instrumented (`androidTest`) | 21 | compiled in CI, not executed (no device runner) |
| NCM variant (`ncmTest`) | 24 | compiled in the `with_ncm` CI step |

**Table 11.** Test distribution.

Two techniques deserve mention. First, the mixer is injectable: an `AudioSink` interface allows a
fake sink to simulate write failures, which makes invariants I2 and I3 testable on the JVM.
Second, the separation domain uses a fake repository driven by `CompletableDeferred`, so races
between "job finished" and "user cancelled" can be replayed deterministically.

### 6.4 Continuous integration

The pipeline has three jobs:

| Job | Runner | Steps | Duration | Gates release |
|---|---|---|---:|---|
| `unit-test` | `ubuntu-latest` (x86-64) | licence boundary, JVM tests, lint, `with_ncm` compile, androidTest compile, `lintVitalRelease` | ≈8 min | yes |
| `unit-test-arm64` | `ubuntu-24.04-arm` | builds the whole toolchain from scratch with `scripts/local-build-arm64.sh`, then runs the JVM suite | ≈3.7 min | no (parallel) |
| `build-apk` | `ubuntu-latest` | signed release APKs on tags, GitHub Release | ≈7 min | — |

**Table 12.** CI jobs.

The ARM64 job exists because the ARM64 build path is not officially supported: Google does not
publish an ARM64 Linux build of `aapt2`, the Android SDK download host was unreachable from the
development machine, and the SDK archives lack the `package.xml` metadata that the build system
needs. The script that compensates for all of this (mirrors, a QEMU-wrapped x86-64 `aapt2`,
hand-written SDK metadata, a pinned JDK) is itself part of the repository, and the ARM64 job exists
to keep it from rotting. It earned its place immediately: the first run failed on two problems the
script's author could not observe on a root shell (missing SDK subdirectories, and the runner's
PATH exposing an older JDK), both fixed within the hour.

It also exercises a different build topology (SDK layout, `aapt2` binary, JDK), which catches
accidental dependence on one environment.

### 6.5 Licensing as an engineering constraint

The project is licensed GPL-3.0-or-later (relicensed from MIT at v0.4.0; versions up to v0.3.2
remain MIT). Three third-party constraints shaped the architecture:

1. **AVS3-P3** cannot be redistributed (UWA policy), so the decoder is fetched by the user and
   loaded through a `dlopen` bridge; the public build rejects AVS3 input.
2. **Rubber Band** is GPL-2.0-or-later/commercial dual-licensed; it is optional and built only
   with an explicit flag.
3. **NCM container parsing** is the project's own interoperability code, MIT-licensed, and is not
   compiled into the public build.

A CI step (`scripts/check-license-boundary.sh`) fails the build if a forbidden path is tracked, and
the release workflow asserts that the APK does not contain UWA libraries.

### 6.6 Content protection, DRM, and legal boundaries

Two features sit close to legal boundaries: NCM container support and AVS3-P3 playback. They are
different problems, and the report treats them separately because the right response differs.

#### 6.6.1 Two different constraints

| | NCM containers | AVS3-P3 codec |
|---|---|---|
| What it is | proprietary encrypted container used by NetEase Cloud Music for local files | AVS3-series audio coding standard, marketed as Audio Vivid |
| The obstacle | encryption and anti-circumvention law | codec licence: the reference implementation is non-redistributable |
| What the project does | own MIT parser, opt-in build flag, not in release | no binaries; optional user-side build; `dlopen` bridge |
| What the project does not do | ship it in release; distribute keys; run a decryption service | redistribute source or binaries; bundle a decoder |
| Academic framing | format interoperability, with explicit legal caveats | dependency licensing and graceful degradation |

**Table 13.** Two different constraints.

#### 6.6.2 NCM: interoperability, not circumvention infrastructure

`.ncm` is the container that the NetEase Cloud Music client uses for locally stored tracks. The
vendor does not document it, but community analysis is public, and the project's parser is its own
implementation (`app/src/ncm/`, documented as MIT at the module level although the project as a
whole is GPL-3.0-or-later), compiled only when the build is invoked with
`-Pwith_ncm=true`. The public release does not contain it and neither does the default CI build.

The legal issue is not the container format itself but the act of circumventing a technical
protection measure. Anti-circumvention provisions exist in several jurisdictions — for example
17 U.S.C. § 1201 in the United States, Article 6 of Directive 2001/29/EC (the InfoSoc Directive), and Article 49 of the
Copyright Law of the People's Republic of China (2020 revision) — and personal-use exceptions differ between them.
A tool whose primary purpose is to remove such protection is treated differently from one that reads
a file the user already holds; the boundary is fact-specific and jurisdictional.

The project's position is therefore deliberately narrow:

- the feature is **opt-in**, absent from release builds and from the default CI configuration;
- the repository contains no service, no key distribution and no decrypted content;
- the documented use case is interoperability with files the user has already obtained lawfully;
- this report describes the architectural isolation and the risk, not the extraction algorithm.

This is a case where the honest engineering answer is to keep the capability at arm's length and say
so, rather than to pretend the question does not exist.

#### 6.6.3 AVS3-P3: a licensing constraint, not a technical one

AVS3-P3 is an audio coding standard in the AVS3 series, developed in China through the AVS working
group and marketed as Audio Vivid. Its reference code is governed by the UWA's Audio Vivid
code-sharing policy — a different instrument from the HDR Vivid policy — which is available only to
members and does not permit redistribution; the project is not a member. The patent position is
separate and, if anything, harder. An AVS3 audio patent pool was convened in 2023–24, but no rate
card or essential-claim list has been published, the AVS1/AVS2 practice of royalty-free internet
software decoders does not extend to AVS3, foreign patents may be RAND rather than free, and the
national standard cites 3GPP EVS, whose patents sit outside the AVS pool. "Audio Vivid" is also a
registered trademark whose class 9 covers music software, so the application and its marketing
material call the codec AVS3-P3 rather than using the brand, and no standard tables are reproduced
because the standard texts are not freely licensed. Sources and remaining unknowns are in `docs/AV3A_INVESTIGATION.md` §9.

The engineering response keeps the boundary outside the repository, in the arrangement described
in Section 5.6: no decoder sources or binaries are committed, the MIT-licensed bridge loads a
user-built `libavs3self.so` at runtime, and the public build rejects `av3a` tracks at import.

This is unrelated to content protection: nothing is decrypted or circumvented. The constraint is
copyright and patent licensing, and the correct response is graceful degradation rather than
shipping a binary the project has no right to distribute.

#### 6.6.4 How this report discusses them

The report stops at the architectural level: it names the formats, explains why they are
constrained, and describes how the software isolates itself. It reproduces no keys, algorithms or
extraction procedures, and claims nothing about legality beyond the narrow position above; where
the project's own analysis is uncertain, the report says so.

---

## 7. Evaluation

### 7.1 Functional verification

Functional behaviour was verified through three channels: JVM unit tests (534 cases,
Section 7.2); black-box device probes driven by a debug-only command service (documented in
`docs/DEVELOP.md`), covering load, play, seek, separate, enter/exit multi-track, speed, pitch and
export and asserting through `logcat`, `dumpsys media_session` and the app's own probe log; and
soak testing (Section 7.4).

The functional requirements listed in Section 3.1 are implemented as follows; the last column names the
evidence, which is either a test class or a device probe protocol.

| ID | Implementation | Evidence |
|---|---|---|
| F1 | SAF importer, playlist store, resume positions | playlist tests (39), device probes |
| F2 | Spleeter / UVR / Demucs pipelines, 2- and 4-stem | separation tests (268), measured runs |
| F3 | 20-pack catalogue, SHA-256, resumable download | catalogue tests, downloader tests |
| F4 | single-clock mixer with per-stem gain, mute, solo | mixer tests (173), soak `max_unmuted_started=1` |
| F5 | Sonic time-stretch and pitch shift | `SonicStageTest`, `SpeedPitchTest` |
| F6 | platform `Equalizer`, waveform seek, stem overlay | EQ tests, waveform cache tests |
| F7 | `MediaSessionService`, notification, lock screen | two-hour soak, `dumpsys media_session` probes |
| F8 | MediaStore export with `IS_PENDING` rollback | 13 export tests, device export probes |
| F9 | edge separation with gate, watermark and grey zone | edge tests, device probes |

**Table 14.** Functional requirements against implementation and evidence.

A device smoke checklist covers import and playback, 2- and 4-stem separation with the automatic
switch, per-stem controls, edge separation with grey-zone seeks, rotation and process death,
playlist editing and cold-start resume, export without pending rows, and the release-tag checks.

### 7.2 Test suite results

The suite was executed on the development machine (ARM64, JDK 21) and in both CI jobs:

```text
suites=84  tests=534  failures=0  errors=0  skipped=0   (JVM wall time ≈ 6.7 s)
```

The 534 cases run in under seven seconds of test time; the dominant cost of a verification cycle is
compilation (≈45 s for a clean build on the ARM64 board), not testing. This ratio is the reason the
project could afford to add regression tests quickly: the marginal cost of a test is negligible.

Because the cache code (Section 5.3) had been changed four times for the same race, it was
subjected to **mutation testing**: the two defensive checks were reverted independently and
together.

| Mutant | Change | Result |
|---|---|---|
| M1 | remove "do not delete a file that was adopted" | 17/17 cache tests pass (redundant with M3) |
| M2 | faithfully revert "always complete the session" | race test fails at the 2 s timeout (good) |
| M3 | remove the "still decoding?" check before rename | 17/17 pass (redundant with M1) |
| M4 | remove both M1 and M3 | the adopt-race test fails (the intended end-to-end property) |

**Table 15.** Mutation testing of the PCM cache.

The conclusion is that the tests pin the *behaviour* (an adopted file survives a concurrent decode,
and a failed decode never hangs), not either individual implementation detail — which is the
desired property for redundant defences.

### 7.3 Separation performance

Performance was measured by the project on a reference device (BF00A, Android 16, arm64) with the
default Spleeter 2-stem fp16 model and a four-minute track:

| Metric | Result |
|---|---|
| Separation time, MP3 input | 30.2 s |
| Separation time, WAV input | 30.7 s |
| Throughput, end-to-end | ≈7.9× realtime |
| Throughput, steady-state (benchmark RTF) | 8.5× realtime |
| Peak memory | 710–740 MB |
| Cache hit latency | < 100 ms |
| Background execution | ≈2× slower (low-priority cgroup), mitigated by the foreground service |

These numbers describe this device with these models; a slower SoC can be two to three times slower,
which is why the speed tiers are derived from a per-device benchmark rather than from a fixed table.

**Table 16.** Separation performance on the reference device (project measurements). The end-to-end
figure divides the four-minute track by wall-clock time and therefore includes decoding and cache
writes; the steady-state figure is the real-time factor the device benchmark reports and the model
library displays (8.54× on this device, ±0.3× between runs).

The speed tiers used by the UI are derived from these measurements and from device benchmarks:
Spleeter 2-stem falls in the "fastest" tier (≥2× realtime), the larger UVR models in "slow" to
"very slow", and Demucs below realtime. The user-visible consequence is that the default model is
the only one that comfortably supports "separate while playing" on mid-range hardware; the UI says
so by grouping tiers by measured speed rather than by an abstract quality ranking.

### 7.4 Stability

A two-hour soak test was run on the same device with a fixed multi-track baseline, injecting
play/pause/seek/repeat/speed/pitch operations and forcing a process restart every 240 operations:

| Metric | Value |
|---|---:|
| Duration | 7 200 s |
| Operations | 6 652 |
| Forced restarts | 27 |
| Fatal exceptions | 0 |
| ANRs | 0 |
| Playback errors | 0 |
| Concurrent modification exceptions | 0 |
| Simultaneously started unmuted players (`max_unmuted_started`) | 1 |

**Table 17.** Two-hour multi-track soak test (v0.3.1, after the service refactor).

The `max_unmuted_started` metric is a direct check of invariant I1: at most one playback engine may
be audible at a time. It stayed at 1 across 27 restarts, which is the strongest evidence that the
single-clock design holds under process churn. The soak predates the v0.4.x cache, edge-separation
and localisation changes; it was not re-run on v0.4.11, so the table characterises the service
refactor rather than the current build — later changes are covered by the regression suite but not
by a second two-hour run.

### 7.5 Build and CI performance

| Measurement | Value |
|---|---|
| Clean JVM build + full suite (ARM64 board) | 47 s |
| Test-only incremental run | < 2 s |
| ARM64 CI job, from an empty SDK to 534 passing tests | 3 min 40 s |
| x86-64 CI job (tests + lint + NCM + androidTest compile + lintVital) | ≈8 min |
| Release APK sizes (arm64 / universal / x86-64) | 15.5 MB / 29.3 MB / 16.5 MB |

**Table 18.** Build and CI measurements (this report, December 2026).

### 7.6 Threats to validity

- **Single reference device.** The performance numbers come from one mid-range phone; they are
  indicative rather than representative. The UI exposes speed tiers precisely because the
  variance across devices is large.
- **No instrumented tests in CI.** AudioTrack, MediaSession and SAF behaviour is verified manually.
  This is the largest gap in the verification story and is documented as such.
- **No perceptual quality study.** Model quality is discussed qualitatively (Spleeter is a 2019
  model; UVR models overlap), not measured with a listening test.
- **Mutation testing is limited to the cache code.** It was applied where the same bug had recurred
  repeatedly, not across the whole suite.

---

## 8. Discussion

### 8.1 What worked

**Writing invariants down.** The single most valuable artefact was not code but the architecture
document's numbered rules. They made review tractable ("does this change violate I2?"), they made
regressions cheaper to fix, and they gave new contributors a way to understand why the code looks
the way it does.

**Owning the audio clock.** Mixing all stems in one `AudioTrack` was forced by a measured failure
(800–890 ms drift) and simplified everything downstream: seeking, speed, pitch, EQ and resume all
operate on one position instead of four.

**Testing pure logic, isolating the platform.** Treating AudioTrack and the separation repository
as injectable interfaces turned two of the hardest subsystems into deterministic JVM tests.

**Letting the build system be part of the project.** The ARM64 script and CI job encode knowledge
that would otherwise be lost — and caught real breakage within their first hour.

### 8.2 What was hard

**Asynchronous state with cancellation.** Most of the complex bugs lived at the boundary between
"a job finished", "the user changed track", and "the UI was recreated". The reducer plus generation
counters pattern eventually made these tractable.

**The shared cache.** Optimising "one decode for two consumers" introduced a new class of race
between adoption and in-flight decoding. It took four iterations to get right, and the final
solution is defensible only because it is covered by race tests and mutation testing.

**Scope control.** The project repeatedly resisted adding features (cloud, accounts, more stems,
stem-specific effects) in favour of making the existing behaviour predictable.

### 8.3 Limitations

| Limitation | Impact | Mitigation |
|---|---|---|
| Spleeter is a 2019 model | Audible bleed between stems | Better models selectable (UVR/Demucs), tiered by speed |
| Multichannel input | Only the first two channels are used | Documented |
| Models are app-private | Uninstalling the app removes them | Re-download; documented |
| No instrumented tests in CI | Platform paths verified manually | Documented; device checklist |
| AVS3-P3 unsupported in release | Those tracks cannot play | Import is rejected with an explanation; bridge available for local builds |
| MP3 seek stutter on some ROMs | Brief audio glitch on seek | Automatic recovery, documented |
| Native libraries not 16 KB aligned | Loader may reject them on 16 KB-page devices | `useLegacyPackaging`; documented; would need rebuilt libraries for Play's 16 KB requirement |
| Separation toggle can be unreachable in some states | After a cold start or an interrupted edge run the toggle may refuse to turn on | Documented workaround: start separation from the Separate page; a redesign (persisted stem paths + a local toggle) is planned rather than another patch |

**Table 19.** Known limitations.

---

## 9. Conclusion and Future Work

NeuralStem shows that a fully offline, phone-native stem separation player is feasible in a
course-project timeframe if the architecture is built around the constraints instead of around the
model. The central result is architectural rather than algorithmic — one audio clock for all stems,
a pipeline honest about partial coverage, and a cache designed for concurrent adoption — and it
produced a system that survived a two-hour fault-injected soak, passes 534 regression tests on two
architectures, and separates a four-minute song roughly eight times faster than realtime.

The work also has clear limits. The quality ceiling is set by the models available for CPU
inference, the platform-facing paths are not covered by automated tests, and the licensing
constraints around AVS3-P3 mean that a class of real-world files cannot be supported in a
redistributable build. These are honest boundaries rather than hidden defects.

Future work falls into three groups:

1. **Verification.** Add instrumented tests for AudioTrack rebuild, MediaSession round-trips and
   SAF grant lifetimes — the three areas currently covered only by manual probes.
2. **Quality.** Evaluate newer CPU-friendly separation models (band-split RNN variants, distilled
   Demucs) and add a subjective listening protocol so that "quality" is not just a label in the
   catalogue.
3. **Product.** Offline model import from local files (for users behind restricted networks),
   per-stem effects, and a proper recovery UI for corrupted playlists.

Taken together, the project is a study in making an expensive, asynchronous capability coexist with
a hard real-time one: separation may fail, lag or be absent, while playback may not. Most of the
architecture follows from that asymmetry, and the contribution described here is the set of
invariants, tests and honest interfaces that keep the boundary between the two observable.

The project is not finished at submission. The separation toggle still has state-machine edge cases
(Table 19); the intended response is a redesign rather than another patch, and the repository, issue
tracker and release channel will remain active after the course ends. That commitment is deliberate:
a practising tool is only useful if it keeps working on new Android releases, and the invariants,
tests and CI described here exist to make that maintenance tractable rather than heroic.

---

## References

Listed alphabetically; in-text citations are author–year.

- Android Developers. *AudioTrack*, *MediaSessionService*, *Storage Access Framework*,
  *android.media.audiofx.Equalizer.* <https://developer.android.com>
- Anjok07. *Ultimate Vocal Remover (UVR).* <https://github.com/Anjok07/ultimatevocalremovergui>
- Breakfast Quay. *Rubber Band Library.* <https://breakfastquay.com/rubberband/>
- Cox, B. *Sonic: a fast, lightweight library for time stretching and pitch shifting.*
  <https://github.com/waywardgeek/sonic>
- Défossez, A. *Hybrid Spectrogram and Waveform Source Separation.* arXiv:2111.03600, 2021.
- Défossez, A., Usunier, N., Bottou, L., Bach, F. *Music Source Separation in the Waveform Domain.*
  arXiv:1911.13254, 2019. <https://github.com/facebookresearch/demucs>
- Google. *Media3 / ExoPlayer.* <https://developer.android.com/media/media3>
- Hennequin, R., Khlif, A., Voituret, F., Moussallam, M. *Spleeter: a fast and efficient music source
  separation tool with pre-trained models.* Journal of Open Source Software, 5(50), 2154, 2020.
  <https://github.com/deezer/spleeter>
- k2-fsa. *sherpa-onnx: speech and audio processing with ONNX Runtime.*
  <https://github.com/k2-fsa/sherpa-onnx>
- Microsoft. *ONNX Runtime.* <https://onnxruntime.ai>
- Mitsufuji, Y., Fabbro, G., Uhlich, S., Stöter, F.-R., Défossez, A., Kim, M., Choi, W., Yu, C.-Y.,
  Cheuk, K.-W. *Music Demixing Challenge 2021.* arXiv:2108.13559, 2021; Frontiers in Signal
  Processing 1:808395, 2022.
- NeuralStem project repository, architecture and remediation documents.
  <https://github.com/MoeField/NeuralStem>
- UWA. *Audio Vivid reference code and the UWA code-sharing policy.*
  <http://theuwa.com/tech/faq.html>

---

## Appendix A. Repository map

```text
app/src/main/java/pub/miku/neuralstem/
├── player/      PlayerViewModel, PlaybackService, StemMixer, SonicStage, Eq*, Waveform*
├── spike/       SeparationDomain (state/), Repository, EdgeSeparation, Separators, WavIo
├── playlist/    PlaylistStore, PlaylistViewModel, importer, SAF grants
├── settings/    ModelCatalog, ModelDownloader, SettingsRepository, model UI
├── export/      StemExporter (MediaStore)
├── devtools/    debug-only TestCommandService and probes
└── ui/          AppShell, theme
app/src/main/cpp/          JNI bridge, sherpa-onnx/ORT linkage, Rubber Band (vendored)
app/src/test/              534 JVM tests (84 suites)
app/src/androidTest/       21 instrumented tests (compiled, not run in CI)
docs/                      architecture, invariants, step history, remediation, reviews
scripts/                   licence boundary check, device gates, ARM64 local build
```

## Appendix B. Release history (selected)

| Version | Date | Highlight |
|---|---|---|
| v0.2.0–v0.2.66 | 2026-10/11 | separation engine integration; audit remediation and the foreground-quota fix |
| v0.3.0–v0.3.1 | 2026-11-26 | `AudioSink` abstraction, fault-injection tests; service refactor and two-hour soak |
| v0.4.0–v0.4.5 | 2026-11/12 | licence change to GPL-3.0; F-Droid index; AVS3 rejection; streaming rework and cache adoption |
| v0.4.6–v0.4.11 | 2026-12-10 | cache-adoption fixes; English UI; thorough localisation (catalogue, notices, errors) |

## Appendix C. Build and verification commands

```bash
# JVM tests (SDK on PATH)
unset ANDROID_PREFS_ROOT; ./gradlew :app:testDebugUnitTest
# ARM64 from scratch: mirrors, QEMU aapt2, full suite
./scripts/local-build-arm64.sh
# Release: signed APKs, then check the licence boundary
./gradlew :app:assembleRelease
unzip -l app/build/outputs/apk/release/app-arm64-v8a-release.apk | grep -E 'libAVS3|libVMF'  # empty
apksigner verify --print-certs app/build/outputs/apk/release/app-arm64-v8a-release.apk
```
