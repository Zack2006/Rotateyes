# Rotateyes

> [!WARNING]
> **早期开发中（WIP / Experimental Prototype）**
> 本项目目前处于 **V0.4 早期原型验证阶段**，尚未完成多机型与国产 ROM 真机适配，API、权限策略与识别参数随时可能发生破坏性调整，暂未发布正式版 Release，**不建议普通用户用于日常主力机**。

**100% 离线、零联网权限**的开源 Android 智能人脸朝向自动旋转工具。

## 核心特点

- **零网络与零存储权限（可审计）**：`AndroidManifest.xml` 中显式移除 `INTERNET` 与 `ACCESS_NETWORK_STATE`。所有相机帧仅驻留运行内存（RAM），推理完毕即刻释放；真机诊断预览帧在切离页面、退后台或点击销毁时执行 `ByteArray.fill(0)` 覆写清零，绝不落盘。
- **黑灯/低置信度自动交还系统原生决定（默认）**：
  - 暗光下自动动态重分配模型权重（BlazeFace 失效时不拖累 YuNet + FaceMesh），兼顾最低屏幕亮度下的可用率；
  - 若环境极暗或置信度仍不足，立即交还系统原生旋转控制（自动还原用户原本的系统自动旋转或方向锁，绝不强行干涉）。
- **折叠屏内外屏多前摄适配**：动态枚举全部 `LENS_FACING_FRONT` 前置摄像头，自动识别「展开内屏 / 外屏直板」形态，展开时自动探测并记忆内屏前摄（支持在设置中手动指定）。
- **5 档「灵敏度 / 功耗」可调档位 + 3D 姿态停稳引擎（日常 0 相机轮询）**：
  - 融合低功耗 Sensor Hub 的 `TYPE_GRAVITY` 与 `TYPE_GAME_ROTATION_VECTOR` 四元数，提供从 **1档·极简省电**（`0.85s` 停稳 / `3.5s` 冷却 / `≥52°` 大转角单次触发）到 **3档·智能均衡（默认）** 再到 **5档·极速高频**（`0.14s` 停稳 / `0.45s` 冷却 / `≥16°` 微调即检）的五档精细调校，兼容单手竖持微晃，告别躺下抢拍与竖屏久等。
  - 大角度躺下/翻身后自动做稳态二次复核；仰面平躺举手机旋转 90° 亦可识别；正面平放桌面自动忽略。
- **自拍 / 刷脸支付 / 视频通话实时避让**：通过 `AvailabilityCallback`（隔离自身抓拍窗口防误判）实时感知外部应用占用前摄，默认立刻退让并交还系统原生方向控制（也可切换为「保持最后一次识别方向」），前摄释放后自动静待 `0.45s` 复核接回。
- **控制中心总开关、可选常驻状态通知 & 多任务隐藏**：
  - 支持 Android 13+ 一键将 **「智能旋转」** 快捷开关添加到系统控制中心；
  - 可选开启 **常驻实时状态通知**（默认仅保留系统 FGS 必需的最低优先级静默占位，开启后实时展示当前状态、前摄、四向融合得分与耗时）；
  - 可选 **在后台多任务列表中隐藏任务卡片**（`setExcludeFromRecents`），保持后台整洁。
- **三模型四向防 180° 倒置离线视觉引擎**：
  - **ncnn ARMv8.2 FP16 + YuNet（5 点关键点）** + **LiteRT BlazeFace（6 点含双耳）** + **LiteRT FaceMesh（478 点额头/眉眼/鼻/嘴唇/下巴/双耳解剖校验）**。
- **双模式全局方向控制**：默认温和模式（`WRITE_SETTINGS`），可选强力悬浮窗模式（`SYSTEM_ALERT_WINDOW`）。
- **内置真机诊断页**：一键触发单次抓拍，展示前摄硬件状态、四方向三模型对比得分表，并在内存帧上叠加**额头-下巴正立轴、双耳廓、嘴唇、双眼连线**。

## 权限说明

| 权限 | 用途 | 是否必需 |
| :--- | :--- | :--- |
| `CAMERA` | 姿态变化防抖后瞬时抓拍 1 帧低分图并立刻释放 | 必需 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_CAMERA` | Android 14+ 后台按需调用前摄的前台服务声明（待机不亮小绿点） | 必需 |
| `WRITE_SETTINGS` | 温和模式修改系统 `USER_ROTATION` | 温和模式必需 |
| `SYSTEM_ALERT_WINDOW` | 强力模式挂载 0×0 透明方向悬浮窗 | 仅强力模式可选 |
| `POST_NOTIFICATIONS` | 常驻状态通知、一键校准、系统回收后点击恢复提醒 | 推荐 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 减少国产 ROM 后台杀进程概率 | 可选 |

## 构建与验证

```bash
# 1. 下载 Tencent ncnn Android 预编译库（只需执行一次）
./scripts/fetch_ncnn.sh

# 2. 运行核心数学、防 180° 仲裁与状态机 JVM 单元测试
gradle testDebugUnitTest

# 3. 编译 Debug & Release APK（需要 Android SDK 35 + NDK 27 + CMake 3.22.1）
gradle assembleDebug assembleRelease

# 4. 校验产物零网络权限
aapt2 dump permissions app/build/outputs/apk/release/app-release.apk
```

## 架构文档与开源致谢

- 完整技术架构、坐标系数学推导与状态机设计见 [`docs/architecture_design.md`](docs/architecture_design.md)。
- 端侧人脸检测主模型基于 [OpenCV Zoo YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet)（MIT License），经 PNNX 转换为动态分辨率 FP16 格式。
- 端侧正反解剖校验模型基于 [Google MediaPipe BlazeFace Short-Range & FaceMesh (478-pt)](https://github.com/google-ai-edge/mediapipe)（Apache-2.0 License），通过独立离线 [Google LiteRT](https://ai.google.dev/edge/litert) 运行，不依赖 Google Play Services。
- 端侧高性能原生推理运行时基于 [Tencent ncnn](https://github.com/Tencent/ncnn)（BSD-3-Clause License）。

