# Rotateyes

> [!NOTE]
> **当前版本：V0.8.0-beta（首个公开 GitHub Pre-release · 持续打磨中）**
> 本项目已在小米 18 Fold（澎湃 OS / Android 17）等真机上跑通核心链路，目前仍在持续打磨多机型与国产 ROM 兼容性。从 `v0.8.0-beta` 起已切换为永久正式签名密钥（后续所有版本支持直接覆盖升级）。

**100% 本地离线、零联网权限、零存储权限**的开源 Android 智能人脸朝向自动旋转工具。

无需持续开启摄像头。姿态停稳、服务启动、解锁复核、折叠切屏或手动校准等事件可触发单帧抓拍，通过端侧三模型离线推理判断面部朝向，调整屏幕方向。

---

## 核心特性

### 隐私与低功耗架构
- **零网络、零存储、零读取应用列表权限（可审计）**：`AndroidManifest.xml` 显式移除 `INTERNET` 与 `ACCESS_NETWORK_STATE`，不申请存储与 `QUERY_ALL_PACKAGES`。图像只在本机内存处理，处理结束或取消时立即清零缓冲区；诊断页在显示人脸预览图时自动启用防截屏，离开页面、退后台或点击销毁时立即清除，迟到的抓拍结果不会重新显示。
- **传感器驱动瞬时抓拍 + 5 档灵敏度**：日常完全静默在低功耗 Sensor Hub 上，融合 `TYPE_GRAVITY`、`TYPE_GAME_ROTATION_VECTOR` 四元数与 20 Hz 硬件 `TYPE_GYROSCOPE`，提供 **1 档（极简省电）~ 5 档（极速高频）**（默认 **3 档·智能均衡**），支持单手竖持微晃防卡死、大角度躺下后稳态二次复核。
- **桌面平放 & 仰躺水平旋转**：融合四元数与硬件陀螺仪重力轴偏航积分（带 `4.5°/s` 死区过滤静止零漂），手机平放桌面或仰面举持原地旋转 90° 无需抬起机身即可触发识别。
- **息屏唤醒与长时静置防假死**：5 路独立唤醒恢复（`ACTION_SCREEN_ON` + 解锁观测器、`ACTION_USER_PRESENT`、`DisplayListener`、界面恢复与无障碍事件）配合仅亮屏期运行的 3.5 秒传感器活性自愈看门狗（息屏 0 唤醒）、时钟域隔离与探测硬超时保护，避免息屏深睡或快速指纹/人脸解锁后监听停摆。

### 视觉识别与系统级连贯适配
- **三模型四向防 180° 倒置 + 半脸/暗光恢复**：
  - 端侧原生运行 **ncnn ARMv8.2 FP16 YuNet（5 点）** + **LiteRT BlazeFace（6 点）** + **LiteRT FaceMesh（478 点额头/眼/鼻/唇/下巴/双耳解剖校验）**，全 4 方向（`0°/90°/180°/270°`）联合仲裁，大幅降低 180° 上下认反。
  - **暗光自适应增强（Pass 2）** 与 **半脸/边缘残缺镜像补全（Pass 3）**：支持低屏亮卧床环境，仅露出半边脸或部分五官（额头+眼睛、眼+鼻、鼻+嘴）仍可判断正反。
  - **极暗/低置信与外部占用自动退让**：黑灯无法识别，或自拍、刷脸支付、视频通话占用前摄时，默认立即交还系统原生旋转控制并还原用户原本的自动旋转开关与锁定角度，前摄释放后自动复核接回。
- **视频自动全屏协同（同向原生放行）**：获得修改系统设置权限后，当视觉确认人脸与重力同向（如正常坐姿横持/竖持）时自动放行系统原生自动旋转（`ACCELEROMETER_ROTATION=1`），让 B站、YouTube 等视频 App 顺畅自动全屏/退全屏，同时不影响微信/QQ 等竖屏主界面点开图片自动横屏；一旦检测到机身倾斜 `≥ 26°` 或放平，在系统陀螺仪反应前抢先预锁防侧躺闪屏。
- **桌面与多任务连贯防错乱**：默认使用「系统原生连贯通道（`USER_ROTATION`，零悬浮窗）」，外屏桌面绝不横屏重叠，横屏应用切多任务与回桌面动画连贯自然；进阶可选「仅普通应用内悬浮窗强锁」。
- **折叠屏 & 多形态自适应**：
  - 零权限自动识别 **直板手机 / 折叠屏 / 平板**——直板机自动隐藏全部折叠屏内外屏选项，界面清爽无多余入口。
  - 折叠屏支持动态多前摄枚举与自动记忆、三层折展状态重校准（硬件 `TYPE_HINGE_ANGLE` + `DisplayListener` + `Configuration`）、展开大屏（`sw ≥ 600dp`）自然横屏适配与按屏幕宽高比自动切换侧边栏（`NavigationRail`）/ 底部栏（`NavigationBar`）。

### 按应用自定义规则 & 独立小工具
- 在「应用规则」页可为有启动入口的应用设置 **9 种规则**：
  - 智能控制：`默认（跟随总开关）`、`听 Rotateyes`
  - 白名单与锁定：`听系统原生（白名单）`、`强制听陀螺仪`、`纯锁定当前方向`
  - 固定方向（配 4 张摄像头开孔朝向示意图）：`固定竖屏 0°`、`固定左横屏 90°`、`固定倒置 180°`、`固定右横屏 270°`
- **关闭智能旋转总开关时仍可作为零相机独立方向工具生效**，退出目标应用自动还原。已保存但没有启动入口的规则仍可按包名搜索和删除。
- 折叠屏额外支持 **方案 A 生效范围**（`内外屏通用 / 仅外屏生效 / 仅内屏生效`），并在宽屏自然横屏内屏上自动映射语义横/竖屏方向。

### 系统集成与真机诊断
- **控制中心快捷开关**：Android 13+ 一键添加「智能旋转」磁贴，**长按磁贴直达应用主界面**。
- **可选状态通知、隐藏后台卡片 & 国产系统保活**：默认极简静默占位（可按需开启实时状态通知）、支持后台多任务隐藏卡片，内置系统电池优化与直达澎湃 OS 等系统自启动设置入口。
- **真机诊断页**：支持实时查看设备形态、姿态传感器状态（四元数 / 陀螺仪 / 平放与转角）、`Display.rotation` 与系统旋转状态，一键直测 `0°/90°/180°/270°` 通道，一键抓拍查看四向三模型得分表与内存叠加标注图。

---

## 权限说明

| 权限 / 能力 | 用途 | 是否必需 |
| :--- | :--- | :--- |
| `CAMERA` | 单帧人脸识别与手动诊断 | 人脸功能必需，独立规则无需 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_CAMERA` | Android 11 起使用相机类型前台服务，Android 14 起声明对应专用权限 | 智能旋转必需 |
| `WRITE_SETTINGS` | 写入并恢复系统自动旋转与锁定角度 | 原生通道、大屏及同向放行必需 |
| `SYSTEM_ALERT_WINDOW` | 进阶应用内悬浮窗强锁、强锁游戏固定左右横屏 | 可选 |
| `BIND_ACCESSIBILITY_SERVICE`（`canRetrieveWindowContent="false"`） | 使用窗口包名与类名，仅对桌面和系统界面使用事件提示文字，不请求视图树 | 应用规则、桌面保护必需 |
| `POST_NOTIFICATIONS` | 可选实时状态通知与异常恢复提醒 | 可选 |
| 系统电池优化设置 | 若后台服务频繁中断，可手动为 Rotateyes 调整优化策略 | 可选 |

---

## 版本演进

- **V0.8.0-beta**：首个公开 GitHub Pre-release，启用永久正式 RSA-4096 发布签名（SHA-256 `44:BD:CF:67:...`）与 GitHub Actions 自动化验证/发版；修复 `GravityMonitor` 深睡后时钟域错位隐患，优化诊断页动态防截屏与 `verify.sh` 16 KiB 自动校验。详见 [更新日志](CHANGELOG.md)。
- **V0.7.0**：系统性工程审计与性能优化（35–42% 原生 YUV 预处理提速、117 项单测、0 Lint 错误、切屏/息屏/规则交接加固、原生内存安全测试）。详见 [更新日志](CHANGELOG.md) 和 [审计记录](docs/audit-0.7.0.md)。
- **V0.6.3**：根治息屏/久置假死（5 路唤醒恢复 + 亮屏期传感器活性看门狗 + Camera2 超时防泄漏 + 探测硬超时）；新增硬件陀螺仪偏航融合修复桌面平放旋转；全面精简应用内文案。
- **V0.6.2**：按应用规则支持折叠屏「内外屏通用 / 仅外屏 / 仅内屏」生效范围与宽屏语义方向映射；零权限硬件形态自动识别，直板机自动隐藏折叠屏专属项。
- **V0.6.1**：折叠屏导航栏按屏幕宽高比动态切换侧边/底部；首版桌面平放水平旋转识别与视频同向放行统一兼容。
- **V0.6.0**：同向原生自动旋转放行（视频自动全屏协同 + 20 Hz 早期倾角预锁）；应用规则原子保存与四向手机开孔示意图；Material 3 折叠屏侧边栏。
- **V0.5.0**：内外屏分层桌面/多任务连贯架构；Pass 3 半脸/局部边缘镜像补全视觉恢复。
- **V0.4.x**：折叠屏多前摄动态切换与大屏 `USER_ROTATION` 桥接、三层折展重校准、5 档灵敏度、前摄占用避让、黑灯交还系统、按应用自定义规则（独立无相机模式）、控制中心磁贴长按直达、新图标。
- **V0.1.0 – V0.3.0**：纯离线单次抓拍 MVP、ncnn YuNet + LiteRT BlazeFace + 478 点 FaceMesh 三模型四向防倒置引擎、3D 姿态停稳状态机。

---

## 构建与验证

使用 JDK 17、Android SDK 35、Build Tools 35.0.0（或 34.0.0）、NDK 27.3.13750724、CMake 3.22.1。仓库内的 Gradle Wrapper 固定为 8.10.2。

```bash
# 完整检查（C++ 像素回归 + JVM 单测 + Android Lint + Debug/Release 权限与 16 KiB 对齐校验）
./scripts/verify.sh

# 也可分步运行
./scripts/fetch_ncnn.sh
./gradlew testDebugUnitTest lintDebug
./gradlew assembleDebug assembleRelease
```

### 发布签名说明
- 默认构建 Release 输出未签名 APK（方便外部开源审计与校验）；本地快速侧载调试压缩版可传 `-PsideloadWithDebugKey=true`。
- 正式签名通过环境变量（`ROTATEYES_KEYSTORE_PATH`、`ROTATEYES_KEYSTORE_PASSWORD`、`ROTATEYES_KEY_ALIAS`、`ROTATEYES_KEY_PASSWORD`）或仓库根目录未追踪的 `keystore.properties` 注入，私钥绝不进入 Git 仓库。
- 官方 GitHub Release 证书 SHA-256 指纹：`44:BD:CF:67:DE:AB:19:F5:4C:EC:2E:CA:DF:0C:40:47:D2:13:EF:66:94:DB:ED:AD:43:20:E2:3D:F2:68:C0:53`。

---

## 架构文档与开源致谢

- 技术架构、坐标系换算与状态机设计见 [`docs/architecture_design.md`](docs/architecture_design.md)。
- 端侧主检测模型基于 [OpenCV Zoo YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet)（MIT License），经 PNNX 转换为动态分辨率 FP16 格式。
- 端侧正反解剖校验模型基于 [Google MediaPipe BlazeFace Short-Range & FaceMesh (478-pt)](https://github.com/google-ai-edge/mediapipe)（Apache-2.0 License），运行于独立离线 [Google LiteRT](https://ai.google.dev/edge/litert)（零 GMS 依赖）。
- 端侧原生推理运行时基于 [Tencent ncnn](https://github.com/Tencent/ncnn)（BSD-3-Clause License）。
- 本项目采用 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 开源。
