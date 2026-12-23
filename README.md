# Rotateyes

> [!WARNING]
> **早期开发中（WIP / Experimental Prototype）**
> 本项目目前处于 **V0.3 早期原型验证阶段**，尚未完成多机型与国产 ROM 真机适配，API、权限策略与识别参数随时可能发生破坏性调整，暂未发布正式版 Release，**不建议普通用户用于日常主力机**。

**100% 离线、零联网权限**的开源 Android 智能人脸朝向自动旋转工具。

## 核心特点

- **零网络权限（可审计）**：`AndroidManifest.xml` 中显式移除 `INTERNET` 与 `ACCESS_NETWORK_STATE`。所有相机帧仅驻留内存，推理完毕立刻释放，不落盘、不上传。
- **3D 姿态停稳触发 + 躺卧稳态二次复核（日常 0 相机轮询）**：
  - 融合低功耗 Sensor Hub 的 `TYPE_GRAVITY` 与 `TYPE_GAME_ROTATION_VECTOR` 四元数，**持续等待移动完全停稳（默认 450ms 静默窗）** 后才抓拍，彻底杜绝躺下中途抢拍。
  - **躺卧稳态二次复核**：大角度躺下/翻身后约 2 秒自动复核一次，首拍遮挡或无人脸时最多补检 2 次，避免头还没靠稳枕头导致屏幕一直卡错方向；静止后彻底休眠（0 次相机调用）。
  - **任意 3D 微调重检 & 仰躺支持**：同一重力区间内微调角度 `≥ 28°`、轻转手腕或仰面平躺举手机旋转 90° 均可停稳重检；正面朝上平放桌面自动忽略不误触；息屏自动注销传感器。
- **三模型四向防 180° 倒置离线视觉引擎**：
  - **ncnn ARMv8.2 FP16 + YuNet（5 点关键点）**：暗光、半遮挡、戴眼镜召回率领先；原生 C++ 单遍融合 `YUV_420_888 → 0°/90°/180°/270° 旋转 → 暗光 Gamma 拉伸 → 大核绑定推理`。
  - **LiteRT + MediaPipe BlazeFace Short-Range（6 点含双耳）**：针对手机近距自拍特化，拉大 `0°` 与 `180°` 正反分差。
  - **LiteRT + MediaPipe FaceMesh（478 点 3D 解剖校验）**：直接验证**额头 → 眉眼 → 鼻尖 → 嘴唇 → 下巴**从上到下的解剖顺序与正立置信度，全 4 方向打分对比并配备正反差值防抖保护，杜绝近脸 180° 倒置误判。
- **双模式全局方向控制**：
  - **温和模式（默认，`WRITE_SETTINGS`）**：写入 `USER_ROTATION`，兼容 B 站 / YouTube 手动全屏按钮与横屏游戏，停止服务时自动还原系统原始旋转设置。
  - **强力悬浮窗模式（可选，`SYSTEM_ALERT_WINDOW`）**：0×0 不可触摸透明悬浮窗全局接管方向，可覆盖锁死竖屏的应用。
- **内置真机诊断页**：一键触发单次抓拍，直观展示**四方向三模型对比得分表**，并在帧上叠加绘制**额头-下巴正立轴、双耳廓、嘴唇、双眼连线**与抓拍/推理耗时（ms）。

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

