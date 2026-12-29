<div align="center">
  <img src="docs/assets/logo.svg" width="120" height="120" alt="Rotateyes Logo" />
  <h1>Rotateyes</h1>
  <p>A 100% offline, zero-internet-permission open-source Android app for smart face-orientation auto-rotation.</p>

  <p>
    <a href="README.md">简体中文</a> · <strong>English</strong>
  </p>

  <p>
    <a href="https://github.com/Zack2006/Rotateyes/releases/latest"><img src="https://img.shields.io/github/v/release/Zack2006/Rotateyes?style=flat-square&label=release&color=2563EB" alt="Release" /></a>
    <a href="https://github.com/Zack2006/Rotateyes/releases"><img src="https://img.shields.io/github/downloads/Zack2006/Rotateyes/total?style=flat-square&logo=github&label=downloads&color=16A34A" alt="Downloads" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-F97316?style=flat-square" alt="License: GPL-3.0" /></a>
    <a href="https://github.com/Zack2006/Rotateyes/actions/workflows/release.yml"><img src="https://img.shields.io/github/actions/workflow/status/Zack2006/Rotateyes/release.yml?branch=main&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="CI" /></a>
    <img src="https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 10+" />
  </p>

  <p>
    <a href="https://github.com/Zack2006/Rotateyes/releases/download/v1.0.2/Rotateyes-v1.0.2-arm64-v8a-release.apk">Download 64-bit APK (arm64-v8a)</a> ·
    <a href="https://github.com/Zack2006/Rotateyes/releases/download/v1.0.2/Rotateyes-v1.0.2-armeabi-v7a-release.apk">32-bit (armeabi-v7a)</a> ·
    <a href="#download">Download</a> ·
    <a href="#sensitivity-tiers">Sensitivity Tiers</a> ·
    <a href="CHANGELOG.md">Changelog</a> ·
    <a href="#build-from-source">Build from source</a>
  </p>
</div>

## Use Cases

Android's built-in auto-rotate only follows gravity — not **how you are actually looking at your screen**. Rotateyes combines offline on-device face orientation with motion fusion to solve four everyday annoyances:

- **Lie on your side without unwanted flips**: Standard gravity rotation immediately turns your screen sideways when you lie down; locking portrait fixes that, but breaks landscape videos. Rotateyes follows your **face orientation**, keeping the screen aligned whether you read vertically on your side or watch horizontally in bed.
- **Rotate flat on a desk without lifting the phone**: When your phone rests flat on a table, gravity alone cannot tell you spun it 90° — you have to pick it up and tilt it just to rotate. Rotateyes detects flat-surface horizontal spins directly, so twisting the phone on your desk rotates smoothly.
- **Fewer false turns and missed triggers**: Stock gravity-based auto-rotate often flips on slight tilts, hesitates when you actually turn, or scrambles launcher/recents transitions. Rotateyes pairs motion settlement, face verification, and native system-coherent control so everyday tilts stay rock-solid while fullscreen video and landscape photos rotate naturally — and if a read ever misses, a quick "pitch-nudge" recalibrates instantly.
- **Force any app to rotate on your terms (Dynamic & Fixed)**: Unconfigured apps stay on the zero-overlay native channel to respect their own UI; whenever you want to **force a portrait-locked or landscape-locked app (such as WeChat, video players, or games)** to strictly obey your chosen rule, configure it under **App Rules** using either **Dynamic** (`Follow Rotateyes` / `Follow Control Center` / `Follow Gravity Sensor`) or **Fixed 4-way** directions — Rotateyes overrides the app's orientation lock via a 1×1 transparent overlay (withdrawn instantly on Home/Recents) and works even with global Smart Rotation off.

> [!NOTE]
> **[Latest Stable Release v1.0.2](https://github.com/Zack2006/Rotateyes/releases/tag/v1.0.2)** (Dual-ABI Split APKs · Full Chinese & English UI) · [Changelog](CHANGELOG.md)

## How It Works

With global Smart Rotation off, select **Dynamic → Follow Rotateyes** to enforce face-driven rotation for a specific app via overlay. **Fixed**, **Follow Control Center**, and **Follow Gravity Sensor** rules also enforce independently without keeping the camera service active.

Entering a configured app, a new settled posture, horizontal rotation, folding, unlocking or manual calibration can trigger a check. Rotateyes combines posture cues and foreground window context to decide whether a check is needed, overlaps cold model initialization with Camera2 startup, copies a single low-res frame for offline inference while closing the camera asynchronously, and zeroes every image buffer immediately after inference.

```mermaid
flowchart LR
    A["L0/L1/L2 Sensors / Fold / Flat"] --> B["Scene & Tier Trigger Policy"]
    B --> C["Fast Single Frame + Model Init"]
    C --> D["Opposite-Pair Shortcut / 4-Way 3-Model"]
    D --> E["Coherent Rotation / Per-App Force"]
```

## Sensitivity Tiers

Choose from **5 sensitivity tiers** on the main screen (default: **Tier 3 · Smart**). All 5 tiers share the fast capture/inference pipeline, automatic outer-screen landscape-only game coarse mode, and the toggleable "Pitch-Nudge" instant recalibration gesture. **System Battery Saver sync** is also built in (zero extra permissions): defaults to temporarily switching to **Tier 1 · Eco** while Android Battery Saver is active (or optionally pausing global rotation / keeping unchanged), always restoring your exact original settings after Battery Saver turns off, reboot, or deep sleep, while leaving per-app custom rules unaffected:

| Tier | Name | Settle Window | Sensor Rate | Motion & Scene Filtering | Confirmation & Dark Backoff | Best For |
| :---: | :--- | :---: | :---: | :--- | :--- | :--- |
| **1** | **Eco** | `240 ms` | `12.5 Hz + L1 Sleep` | Upright same-gravity skip · Bounce filter · Portrait-app same-bucket filter · Flat yaw `50°` | Borderline only (`\|roll\| ≥ 18°`) · `30s` dark backoff | Maximum battery life & minimal camera wakes |
| **2** | **Balanced** | `210 ms` | `20 Hz + L1 Sleep` | Upright same-gravity skip · Bounce filter · Portrait-app same-bucket filter · Flat yaw `38°` | High-risk only (bed/side-lying/tilted) · `20s` dark backoff | Crisp daily turns with virtually zero false triggers |
| **3** | **Smart (Default)** | `190 ms` | `20 Hz + L1 Sleep` | Pure upright pitch filter · Bounce filter · Portrait-app same-bucket filter · Flat yaw `30°` | High-risk only (0 redundant 2nd frame upright) · `15s` dark backoff | Recommended all-around default |
| **4** | **Ultra** | `160 ms` | `20 Hz + L1 Sleep` | Free-rotate bounce/pitch filters off · Keeps portrait same-bucket filter · Flat yaw `24°` | High-risk only · `10s` dark backoff | Snappiest smart response while keeping portrait & dark guards |
| **5** | **Max** | `140 ms` | `20 Hz Always-Awake` | All motion & portrait filters off · Immediate unlock capture · Flat yaw `18°` | Full confirmation · Dark backoff off | Unconditional full-throttle triggers regardless of battery |

> [!TIP]
> **Safety boundaries for manifest scene filtering**: Portrait same-bucket filtering and landscape-only coarse mode apply only on bar/cover displays under the native coherent engine when the foreground activity explicitly declares portrait (`0°` live) or landscape (`90°/270°` live). Unfolded inner screens, tablets, free-rotating pages (photo viewers, fullscreen video), and explicit `Follow Rotateyes` app rules bypass manifest filtering automatically.

## Features

| Area | Highlights |
| :--- | :--- |
| **Auditable Offline Privacy** | Explicitly removes `INTERNET` and `ACCESS_NETWORK_STATE`, with zero storage permissions and zero `QUERY_ALL_PACKAGES`. Image frames and ncnn intermediate tensors stay strictly in memory and are zeroed on release via a lock-free scrubbing allocator; the diagnostics screen allows screenshots by default for issue reporting and offers an opt-in top-bar `FLAG_SECURE` toggle. |
| **3-Model Anti-Inversion & Fast Pipeline** | Runs **ncnn FP16 YuNet (5-pt)** + **LiteRT BlazeFace (6-pt)** + **FaceMesh (478-pt)** with parallel cold model init, cached camera metadata & 30 fps AE, exact-timestamp hardware AE convergence, Android 12+ explicit `SCALER_ROTATE_AND_CROP_NONE` & live physical-camera `SENSOR_ORIENTATION` compensation, dark-room first-frame exposure boost & pitch-black fast short-circuit, async serialized camera close off the inference critical path, dual-model opposite checks, 90°-adjacent tilt-conflict hysteresis, EAS mid-core-friendly inference scheduling with per-model thread caps (BlazeFace ≤2 / FaceMesh ≤3 / `openmp_blocktime=1`), **two-stage Pass 3 partial-face recovery**, and a unified 3-mode **Dark Recognition Enhancement** (Deep Rescue / Light Boost Only / Off — fallback-only high-res pre-downsampling, residual-noise-adaptive denoising, concave shadow lifting, and up to 4 aligned exposures in low light within a shared 850 ms budget). |
| **Idle sensing & zero-wakeup sleep** | Levels 1–4 power down the MEMS gyroscope after `2–5 s` of non-flat stillness into `12.5 Hz` accelerometer cruise (`240 ms` FIFO on Level 1, `160 ms` on Levels 2–3, `0 ms` unbatched on Level 4; Level 5 stays hot in 6DoF). While the screen is off, Rotateyes unregisters all sensors (including foldable `TYPE_HINGE_ANGLE`) and `DisplayListener` (zero AoD callbacks), with zero `WakeLock`s and zero `AlarmManager` wakeups. |
| **Window events & idle models** | Rotateyes reduces window events while the screen is off or rotation control is idle, keeping only the events needed to restore per-app rules from Recents. Screen-off model keep-alive scales by tier (`10–120 s`, or `20–180 s` on rapid lock/unlock cycles; capped at `≤ 15 s` on low-RAM devices), and idle models also unload on critical memory pressure. |
| **Coherent System & Video Fullscreen** | Defaults to the zero-overlay native `USER_ROTATION` channel so cover-screen launchers never overlap and recents animations stay seamless. Automatically enables native auto-rotate when face and gravity agree at `< 20°` tilt (smooth fullscreen in Bilibili/YouTube & landscape photos in WeChat/QQ), while pre-locking early at `≥ 26°` tilt or flat placement to prevent 45° side-lying flicker. |
| **4-State Foldable Material 3 Adaptation** | Zero-permission form-factor detection (phone / foldable / tablet — foldable controls stay hidden on bar phones); dynamic multi-front-camera discovery, 3-layer fold recalibration (`TYPE_HINGE_ANGLE` + `DisplayListener` + `Configuration`), and full 4-state Material 3 layouts (tonal Left `NavigationRail` on BOTH unfolded landscape and outer cover landscape with compact `48 dp` landscape top bar, 2-column control dashboard, 1/2/3-column App Rules grid, and a zero-jitter 3×3 / 2-pane diagnostic cockpit). |
| **Force-Enforced Per-App Rules** | Choose **Unconfigured**, **Dynamic**, or **Fixed**. Only unconfigured apps follow the global coherent channel; every configured **Dynamic** (`Follow Control Center`, `Follow Rotateyes`, `Follow Gravity Sensor`) and **Fixed** rule uses a 1×1 transparent overlay to strictly override app orientation locks (instantly withdrawn on Home, Recents, or screen off; non-Rotateyes rules also fully suspend posture sensors & face probes while foregrounded). Foldables support independent cover and inner screen rules. |
| **System Integration, Battery Saver Sync & Auto-Recovery** | Zero-permission live Android Battery Saver sync (non-destructive runtime overlay: switch to Eco tier by default, pause global rotation, or keep unchanged — guaranteed restoration across reboots/kills, per-app rules preserved); passive real-time Android 13+ Quick Settings tile (never falsely lit after reboot/kill, **long-press opens the app directly**), 3-layer post-reboot & post-power-saver auto-recovery, off-by-default notifications with strict alert gating and 1-tap system FGS channel hiding, hide-from-recents toggle, OEM auto-start shortcuts, and a live power-efficiency & 4-way model diagnostics cockpit. |

> [!TIP]
> **Pitch-nudge recalibration.** In Smart Rotation, briefly flick the top of the screen toward your face to recalibrate. The gesture works on all five sensitivity tiers and has its own switch. It cannot override an active fixed, Control Center, or gravity-sensor rule.
>
> **Camera access and low light.** Face mode yields to Android by default when the image is too dark or the front camera is busy. The main screen offers alternative fallback policies.

## Permissions

> Privacy guarantee (verified automatically in CI): **0 `INTERNET`** · **0 `ACCESS_NETWORK_STATE`** · **0 Storage** · **0 `QUERY_ALL_PACKAGES`**.

| Permission / Capability | Purpose | Required |
| :--- | :--- | :---: |
| `CAMERA` | One-shot face orientation detection & manual diagnostics | Smart Rotation only (not needed for standalone rules) |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_CAMERA` | Camera foreground service on Android 11+ (typed on Android 14+) | Smart Rotation |
| `WRITE_SETTINGS` | Read, write, and restore system auto-rotate & `USER_ROTATION` | Native channel, large screens & video pass-through |
| `SYSTEM_ALERT_WINDOW` | Forces per-app custom rules (both Dynamic and Fixed) to override app locks; auto-withdrawn on Home/Recents | Required for forced per-app rules (optional globally) |
| `BIND_ACCESSIBILITY_SERVICE` | Uses `flagRetrieveInteractiveWindows` strictly for top-level window bounds (`AccessibilityWindowInfo`), package/class names, and launcher/SystemUI announcements to separate fullscreen apps from floating mini-windows, PiP, split-screen, and Recents — **zero child view-tree traversal and zero text/password reads** | Per-app rules, multi-window isolation & launcher protection |
| `RECEIVE_BOOT_COMPLETED` | Triggers auto-recovery or a 1-tap resume notification after reboot or self-update | Normal permission (auto-recovery) |
| `POST_NOTIFICATIONS` | Only used when "Live Status Notification" is enabled; foreground service runs normally with zero notification clutter when not granted | Optional |
| Battery optimization / Auto-start | Prevents aggressive OEM ROMs from killing the background service | Optional |

## Build from Source

Requires **JDK 17**, **Android SDK 35**, **Build Tools 35.0.0** (or 34.0.0), **NDK 27.3.13750724**, and **CMake 3.22.1** (Gradle Wrapper `8.10.2` included). Full verification also uses Python 3, a C++17 compiler and unzip.

```bash
# Full verification suite (C++ pixel regression + JVM tests + Android Lint + permission & 16 KiB page-alignment audit)
./scripts/verify.sh

# Or run step by step
./scripts/fetch_ncnn.sh
./gradlew testDebugUnitTest lintDebug
./gradlew assembleDebug assembleRelease
```

<details>
<summary>Release signing & local sideloading notes</summary>

- `assembleRelease` outputs an unsigned APK by default for clean open-source auditing; pass `-PsideloadWithDebugKey=true` for quick local sideloading.
- Production signing uses environment variables (`ROTATEYES_KEYSTORE_PATH`, `ROTATEYES_KEYSTORE_PASSWORD`, `ROTATEYES_KEY_ALIAS`, `ROTATEYES_KEY_PASSWORD`) or an untracked `keystore.properties` file. Private keys are never committed to Git.
- Official GitHub Release signing certificate SHA-256 fingerprint:
  `44:BD:CF:67:DE:AB:19:F5:4C:EC:2E:CA:DF:0C:40:47:D2:13:EF:66:94:DB:ED:AD:43:20:E2:3D:F2:68:C0:53`

</details>

## Architecture & Acknowledgements

- Architecture, coordinate transforms & state machine: [`docs/architecture_design.md`](docs/architecture_design.md) · [`docs/audit-0.7.0.md`](docs/audit-0.7.0.md) · [`CHANGELOG.md`](CHANGELOG.md)
- On-device models: [OpenCV Zoo YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) (MIT), [Google MediaPipe BlazeFace & FaceMesh](https://github.com/google-ai-edge/mediapipe) (Apache-2.0)
- Offline inference runtimes: [Tencent ncnn](https://github.com/Tencent/ncnn) (BSD-3-Clause), [Google LiteRT](https://ai.google.dev/edge/litert) (Apache-2.0, zero GMS dependency)
- Third-party notices & compatibility: see [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md) (all shipped libraries and models are MIT / BSD-3-Clause / Apache-2.0, fully compatible with GPL-3.0)
- License: [GNU General Public License v3.0 (`GPL-3.0-only`)](LICENSE) — `Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)`. Rotateyes is a free personal project officially released only via GitHub Releases; forks and improvements are welcome under GPL-3.0 with proper attribution. Please avoid paid or unofficial mirror downloads.

---

## Download

| Resource | Link | Details |
| :--- | :--- | :--- |
| **Latest Release Page** | [GitHub Releases (Latest)](https://github.com/Zack2006/Rotateyes/releases/latest) | Always points to the newest release & release notes |
| **64-bit APK (Recommended)** | [Rotateyes-v1.0.2-arm64-v8a-release.apk](https://github.com/Zack2006/Rotateyes/releases/download/v1.0.2/Rotateyes-v1.0.2-arm64-v8a-release.apk) · [SHA-256](https://github.com/Zack2006/Rotateyes/releases/download/v1.0.2/Rotateyes-v1.0.2-arm64-v8a-release.apk.sha256) | Modern 64-bit Android 10+ devices (slim single-ABI APK) |
| **32-bit APK** | [Rotateyes-v1.0.2-armeabi-v7a-release.apk](https://github.com/Zack2006/Rotateyes/releases/download/v1.0.2/Rotateyes-v1.0.2-armeabi-v7a-release.apk) · [SHA-256](https://github.com/Zack2006/Rotateyes/releases/download/v1.0.2/Rotateyes-v1.0.2-armeabi-v7a-release.apk.sha256) | Legacy 32-bit ARM devices |
| **All Releases** | [Releases Archive](https://github.com/Zack2006/Rotateyes/releases) · [CHANGELOG.md](CHANGELOG.md) | Previous versions & full changelog |

> **Upgrade Note**: Both split APKs share the same permanent RSA-4096 signing key and unified `versionCode` for seamless in-place upgrades over previous universal builds without uninstalling or losing rules.
