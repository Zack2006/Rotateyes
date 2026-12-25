<div align="center">
  <img src="docs/assets/logo.svg" width="120" height="120" alt="Rotateyes Logo" />
  <h1>Rotateyes</h1>
  <p>100% 本地离线、零联网权限、零存储权限的开源 Android 智能人脸朝向自动旋转工具</p>

  <p>
    <strong>简体中文</strong> · <a href="README_EN.md">English</a>
  </p>

  <p>
    <a href="https://github.com/Zack2006/Rotateyes/releases/latest"><img src="https://img.shields.io/github/v/release/Zack2006/Rotateyes?style=flat-square&label=release&color=2563EB" alt="Release" /></a>
    <a href="https://github.com/Zack2006/Rotateyes/releases"><img src="https://img.shields.io/github/downloads/Zack2006/Rotateyes/total?style=flat-square&logo=github&label=downloads&color=16A34A" alt="Downloads" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-F97316?style=flat-square" alt="License: GPL-3.0" /></a>
    <a href="https://github.com/Zack2006/Rotateyes/actions/workflows/release.yml"><img src="https://img.shields.io/github/actions/workflow/status/Zack2006/Rotateyes/release.yml?branch=main&style=flat-square&logo=githubactions&logoColor=white&label=CI" alt="CI" /></a>
    <img src="https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 10+" />
  </p>

  <p>
    <a href="https://github.com/Zack2006/Rotateyes/releases/download/v0.8.4-beta/Rotateyes-v0.8.4-beta-release.apk">直接下载 APK</a> ·
    <a href="#下载安装">下载与安装</a> ·
    <a href="#核心特性">核心特性</a> ·
    <a href="CHANGELOG.md">更新日志</a> ·
    <a href="#从源码构建">从源码构建</a>
  </p>
</div>

## 作用场景

手机自带的「自动旋转」只认重力方向，不认**你在怎么看屏幕**。Rotateyes 通过端侧离线人脸朝向识别与姿态融合，直接解决四个日常最烦人的痛点：

- **侧躺玩手机不再乱转**：侧躺刷手机时，系统重力旋转会立刻把画面横过来；索性锁死竖屏，看视频又得手动点全屏。Rotateyes 以你的**人脸朝向**为准，侧躺竖刷、仰躺横看都能稳稳贴合你的视线。
- **平放桌面直接转，不用举起来晃**：手机平放在桌子上想横过来或竖回去时，传统重力传感器毫无反应，总得拿起来立着晃一下才肯转。Rotateyes 支持水平面旋转感知，在桌面上直接拧转手机即可自动切换方向。
- **告别原厂陀螺仪的误判与漏判**：稍微歪一下就误转、想转时迟迟不触发，或是切回桌面/多任务时界面闪乱。Rotateyes 结合姿态停稳判断、人脸校验与系统原生连贯控制，平时不乱跳、横屏看视频/看图依然顺滑自动全屏；万一认错方向，轻「顶一下」手机就能立刻重新校准。
- **按应用自定义启动方向（可当独立小工具）**：可以单独指定任意应用打开时固定左横屏、右横屏、竖屏、倒置、纯锁定或交还系统原生控制（折叠屏还支持区分内外屏）——哪怕**关闭智能旋转总开关**，也能作为零相机、零后台负担的方向管理工具独立使用。

> [!NOTE]
> **当前公开测试版：[v0.8.4-beta](https://github.com/Zack2006/Rotateyes/releases/latest)** — 已在小米 18 Fold（澎湃 OS / Android 17）等真机跑通核心链路，持续打磨多机型与国产 ROM 兼容性。全部公开版本均使用同一永久正式签名密钥，后续更新支持直接覆盖升级。

## 工作原理

Rotateyes **不会**持续开启摄像头，日常完全静默运行在低功耗硬件 Sensor Hub 上；仅在姿态停稳、平放/仰躺水平旋转、折展切屏、解锁复核或手动校准时瞬时抓拍单帧，在端侧内存中完成三模型离线推理并立即释放相机与清零图像缓冲区。

```mermaid
flowchart LR
    A["传感器 / 折展 / 水平旋转触发"] --> B["瞬时单帧低分抓拍"]
    B --> C["三模型四向离线仲裁"]
    C --> D["系统连贯控屏 / 自动退让"]
```

## 核心特性

| 能力模块 | 核心特性说明 |
| :--- | :--- |
| **零隐私隐患 · 离线可审计** | 显式移除 `INTERNET` 与 `ACCESS_NETWORK_STATE`，零存储权限、零 `QUERY_ALL_PACKAGES`；图像仅在内存处理并用完即清零，诊断页预览人脸时自动启用防截屏。 |
| **三模型四向防倒置视觉** | 端侧原生运行 **ncnn ARMv8.2 FP16 YuNet（5 点）** + **LiteRT BlazeFace（6 点）** + **FaceMesh（478 点）**，全 4 方向联合校验大幅消除 180° 上下认反；内置 **Pass 2 暗光增强** 与 **Pass 3 半脸/局部五官镜像补全**。 |
| **全场景感知 · 息屏不假死** | 融合 `TYPE_GRAVITY`、`TYPE_GAME_ROTATION_VECTOR` 四元数与硬件 `TYPE_GYROSCOPE`（`4.5°/s` 死区），提供 **1~4 档灵敏度**（默认 3 档敏捷跟手，1 档高效省电支持 12.5 Hz 降频与立持同向零相机跳过）、**「顶一下」全姿态瞬时重识手势（默认开启，可独立开关）**、**桌面平放与仰躺原地旋转**，以及 5 路唤醒恢复 + 亮屏期 3.5 秒活性自愈看门狗与时钟域隔离。 |
| **系统连贯 · 视频自动全屏** | 默认走「系统原生连贯通道（`USER_ROTATION`，零悬浮窗）」，外屏桌面绝不横屏重叠，多任务动画自然连贯；同向自动放行原生旋转（B站/YouTube 自动全屏、微信/QQ 看图自动横屏），倾斜 `≥ 26°` 或放平时提前预锁防侧躺闪屏。 |
| **折叠屏原生自适应** | 零权限自动识别直板机 / 折叠屏 / 平板（直板机自动隐藏冗余选项）；支持多前摄动态枚举与记忆、三层折展重校准（`TYPE_HINGE_ANGLE` + `DisplayListener` + `Configuration`）及宽屏侧边栏（`NavigationRail`）/ 底部栏动态切换。 |
| **按应用自定义规则（9 种）** | 支持默认、听 Rotateyes、听系统白名单、强制陀螺仪、纯锁定以及 **4 方向固定（配开孔示意图）**；支持折叠屏内外屏生效范围，**关闭智能旋转总开关时也可作为零相机独立方向工具生效**。 |
| **系统集成 · 自启恢复与诊断** | Android 13+ 被动实时控制中心磁贴（不假亮，**长按直达应用主界面**）、重启/深度省电三层自启恢复与进 App 自动续开、可选实时状态通知、后台任务卡片隐藏、直达国产系统自启动设置，以及实时四向打分诊断页。 |

> [!TIP]
> **快捷重识手势 ·「把手机顶一下」**：若偶发方向识别错误，无需点按任何按钮——在竖屏、横屏、侧躺或仰躺等任意握姿下，将屏幕上方快速向人脸轻顶一下（俯仰轴点动，右侧视角呈逆时针轻点），**1~4 档全档位（含 1 档高效省电）均会立刻触发一次校准**；系统会结合俯仰幅度、角速度与非俯仰轴偏差按档位精确过滤普通晃动与转屏。该手势**默认开启**，也可在灵敏度卡片内随时关闭（关闭仅取消特别动作加强，保留原有的常规 3D 姿态与俯仰动态识别）。
>
> **极暗与前摄冲突避让**：黑灯环境无法识别，或自拍、刷脸支付、视频通话占用前摄时，Rotateyes 默认立即交还系统原生旋转并恢复用户原有自动旋转设置，前摄释放后自动复核接回。

## 权限说明

> 权限审计红线：**零 `INTERNET`** · **零 `ACCESS_NETWORK_STATE`** · **零存储权限** · **零 `QUERY_ALL_PACKAGES`**（每次 CI 自动校验）。

| 权限 / 系统能力 | 用途说明 | 是否必需 |
| :--- | :--- | :---: |
| `CAMERA` | 瞬时单帧人脸朝向识别与诊断抓拍 | 人脸功能必需（独立规则无需） |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_CAMERA` | Android 11+ 相机前台服务及 Android 14+ 专用类型声明 | 智能旋转必需 |
| `WRITE_SETTINGS` | 写入并还原系统自动旋转开关与锁定角度 | 原生连贯通道、大屏及同向放行必需 |
| `SYSTEM_ALERT_WINDOW` | 进阶仅应用内悬浮窗强锁（如强锁游戏左右横屏） | 可选 |
| `BIND_ACCESSIBILITY_SERVICE` | `canRetrieveWindowContent="false"`，仅监听窗口包名/类名切换，不读取视图树 | 应用规则、桌面保护必需 |
| `RECEIVE_BOOT_COMPLETED` | 开机重启或覆盖更新后触发自启恢复或发送一键恢复提醒 | 普通权限（自动恢复） |
| `POST_NOTIFICATIONS` | 可选实时状态通知与异常/重启恢复提醒 | 可选 |
| 系统电池优化 / 自启动 | 减少国产 ROM 杀后台导致的服务中断 | 可选 |

## 从源码构建

环境要求：**JDK 17**、**Android SDK 35**、**Build Tools 35.0.0**（或 34.0.0）、**NDK 27.3.13750724**、**CMake 3.22.1**（内置 Gradle Wrapper `8.10.2`）。

```bash
# 一键全量校验（C++ 像素回归 + JVM 单测 + Android Lint + 权限审计 + 16 KiB 页对齐校验）
./scripts/verify.sh

# 或分步构建
./scripts/fetch_ncnn.sh
./gradlew testDebugUnitTest lintDebug
./gradlew assembleDebug assembleRelease
```

<details>
<summary>发布签名与本地侧载说明</summary>

- 默认 `assembleRelease` 输出未签名 APK（便于开源审计）；本地快速侧载可附加 `-PsideloadWithDebugKey=true`。
- 正式签名通过环境变量（`ROTATEYES_KEYSTORE_PATH`、`ROTATEYES_KEYSTORE_PASSWORD`、`ROTATEYES_KEY_ALIAS`、`ROTATEYES_KEY_PASSWORD`）或仓库根目录未追踪的 `keystore.properties` 注入，私钥绝不进入 Git 仓库。
- 官方 GitHub Release 证书 SHA-256 指纹：
  `44:BD:CF:67:DE:AB:19:F5:4C:EC:2E:CA:DF:0C:40:47:D2:13:EF:66:94:DB:ED:AD:43:20:E2:3D:F2:68:C0:53`

</details>

## 版本演进

- **V0.8.4-beta**：为「把手机顶一下」新增默认开启的独立开关（关闭无损还原原版 3D 姿态识别）；修复关闭「实时状态通知」后前台通道切换并提供一键隐藏占位通知；彻底修复「按应用固定方向规则」在部分应用与折叠内屏下不生效（1×1 实体透明悬浮窗 + 内外屏双通道 + 热切回捕获 + 冷启动复锁 + 诊断追踪）；README 新增「作用场景」。详见 [CHANGELOG.md](CHANGELOG.md)。
- **V0.8.3-beta**：新增全姿态俯仰轴 **「把手机顶一下」瞬时重识手势**（1~4 档全档位生效，按幅度/速度/非俯仰轴偏差分档过滤误触）；灵敏度精简为实用 **4 档**（默认升为敏捷跟手的 3 档），全新重设计 **1 档高效省电**（保持 `320ms` 干脆响应不迟钝，12.5 Hz 动态降频 + 跳过立持同向无效抓拍 + 关闭二次复核与零无效重试）。
- **V0.8.2-beta**：根治 Android 14–17 冷启动相机前台服务竞态与澎湃 OS 后台拉起拦截（跳板保活至 `startForeground` 就绪、`BootRecoveryReceiver` 进程保活、无障碍特权拉起与即时重试、`RECEIVER_EXPORTED` 解锁监听、澎湃 OS「后台弹出界面」自动检测/直达及持久化「自启诊断」追踪）。
- **V0.8.1-beta**：修复重启与小米深度省电后无法自动拉起及控制中心磁贴假亮（持久化开关意愿 + `BOOT_COMPLETED` / 无障碍重连 / 进 App 三层恢复 + 磁贴改为被动实时状态）；补齐全量源码 `SPDX` 版权头与 `THIRD_PARTY_LICENSES.md`。
- **V0.8.0-beta**：启用永久正式 RSA-4096 签名密钥与 GitHub Actions 自动化验证发版；修复 `GravityMonitor` 深睡后时钟域错位隐患，优化诊断页动态防截屏与 16 KiB 自动校验。

<details>
<summary>展开早期版本演进（V0.1.0 – V0.7.0）</summary>

- **V0.7.0**：系统性工程审计与性能优化（35–42% 原生 YUV 预处理提速、117 项单测、0 Lint 错误、原生内存安全测试）。详见 [审计记录](docs/audit-0.7.0.md)。
- **V0.6.3**：根治息屏/久置假死（5 路唤醒恢复 + 亮屏期传感器活性看门狗 + Camera2 超时防泄漏）；硬件陀螺仪偏航融合修复桌面平放旋转；全面精简文案。
- **V0.6.2**：按应用规则支持折叠屏「内外屏通用 / 仅外屏 / 仅内屏」生效范围与宽屏语义映射；零权限硬件形态自动识别。
- **V0.6.1**：折叠屏导航栏按宽高比动态切换侧边/底部；首版桌面平放水平旋转识别与视频同向放行统一兼容。
- **V0.6.0**：同向原生自动旋转放行（视频自动全屏协同 + 20 Hz 早期倾角预锁）；应用规则原子保存与四向开孔示意图；Material 3 折叠屏侧边栏。
- **V0.5.0**：内外屏分层桌面/多任务连贯架构；Pass 3 半脸/局部五官镜像补全视觉恢复。
- **V0.4.x**：折叠屏多前摄动态切换与大屏 `USER_ROTATION` 桥接、三层折展重校准、5 档灵敏度、前摄占用避让、黑灯交还系统、按应用自定义规则、控制中心磁贴长按直达、新图标。
- **V0.1.0 – V0.3.0**：纯离线单帧抓拍 MVP、ncnn YuNet + LiteRT BlazeFace + 478 点 FaceMesh 三模型四向防倒置引擎、3D 姿态停稳状态机。

</details>

## 技术文档与开源致谢

- 技术架构、坐标系换算与状态机设计：[`docs/architecture_design.md`](docs/architecture_design.md)
- 端侧检测与解剖校验模型：[OpenCV Zoo YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet)（MIT）、[Google MediaPipe BlazeFace & FaceMesh](https://github.com/google-ai-edge/mediapipe)（Apache-2.0）
- 端侧离线推理运行时：[Tencent ncnn](https://github.com/Tencent/ncnn)（BSD-3-Clause）、[Google LiteRT](https://ai.google.dev/edge/litert)（Apache-2.0，零 GMS 依赖）
- 第三方许可与兼容性清单：详见 [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md)（全部打包依赖与模型均为 MIT / BSD-3-Clause / Apache-2.0，与 GPL-3.0 完全兼容）
- 开源协议：[GNU General Public License v3.0 (`GPL-3.0-only`)](LICENSE) — `Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)`。本项目为个人技术探索作品，完全免费且仅通过 GitHub 官方发布；欢迎基于 GPL-3.0 协议交流与改进，分享或引用时请注明原始仓库地址，请勿轻信任何收费或不明网盘搬运渠道。

---

## 下载安装

| 入口 | 链接 | 说明 |
| :--- | :--- | :--- |
| **最新版本页** | [GitHub Releases (Latest)](https://github.com/Zack2006/Rotateyes/releases/latest) | 始终指向最新公开发布版与完整更新说明 |
| **直接下载安装包** | [Rotateyes-v0.8.4-beta-release.apk](https://github.com/Zack2006/Rotateyes/releases/download/v0.8.4-beta/Rotateyes-v0.8.4-beta-release.apk) | Android 10+ · `arm64-v8a` / `armeabi-v7a` · 正式签名 |
| **SHA-256 校验** | [Rotateyes-v0.8.4-beta-release.apk.sha256](https://github.com/Zack2006/Rotateyes/releases/download/v0.8.4-beta/Rotateyes-v0.8.4-beta-release.apk.sha256) | 用于核对安装包完整性 |
| **历史版本** | [全部 Releases](https://github.com/Zack2006/Rotateyes/releases) · [CHANGELOG.md](CHANGELOG.md) | 历史版本归档与详细变更日志 |

> **升级说明**：全部公开发布版本均使用同一永久正式签名密钥，后续新版本可直接覆盖升级。
