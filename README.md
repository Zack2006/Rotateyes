# Rotateyes

> [!WARNING]
> **早期开发中（WIP / Experimental Prototype）**
> 本项目目前处于 **V0.1 早期原型验证阶段**，尚未完成多机型与国产 ROM 真机适配，API、权限策略与识别参数随时可能发生破坏性调整，暂未发布正式版 Release，**不建议普通用户用于日常主力机**。

**100% 离线、零联网权限**的开源 Android 智能人脸朝向自动旋转工具。

## 核心特点

- **零网络权限（可审计）**：`AndroidManifest.xml` 中显式移除 `INTERNET` 与 `ACCESS_NETWORK_STATE`。所有相机帧仅驻留内存，推理完毕立刻释放，不落盘、不上传。
- **事件驱动、日常 0 相机调用**：静默期只监听低功耗硬件重力传感器；息屏时自动注销传感器。仅在手机倾斜跨越迟滞阈值（默认 55°）并防抖稳定后，才瞬时唤醒前摄抓拍 1 帧并立刻关闭相机（单次 ~250–450ms）。
- **极致效率与准确度（ncnn ARMv8.2 FP16 + YuNet）**：
  - 核心模型为 OpenCV Zoo **YuNet**（FP16 权重仅 ~108 KB，5 点人脸关键点），在暗光、半遮挡、戴眼镜场景下召回率领先。
  - 原生 C++ 融合 `YUV_420_888 → 旋转 BGR → 暗光自适应 Gamma 拉伸 → ncnn 大核绑定推理 → 5 点解码与 NMS`，零 JVM 堆抖动。
  - 按优先级多方向探测（重力候选方向 → 当前方向 → 其余方向），解决轻量人脸模型侧躺漏检问题。
- **双模式全局方向控制**：
  - **温和模式（默认，`WRITE_SETTINGS`）**：写入 `USER_ROTATION`，兼容 B 站 / YouTube 手动全屏按钮与横屏游戏，停止服务时自动还原系统原始旋转设置。
  - **强力悬浮窗模式（可选，`SYSTEM_ALERT_WINDOW`）**：0×0 不可触摸透明悬浮窗全局接管方向，可覆盖锁死竖屏的应用。
- **内置真机诊断页**：一键触发单次抓拍，直观查看旋转后输入帧、人脸框、双眼连线、5 点关键点、Roll 角以及抓拍/推理耗时（ms）。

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

# 2. 运行核心数学与状态机 JVM 单元测试
gradle testDebugUnitTest

# 3. 编译 Debug & Release APK（需要 Android SDK 35 + NDK 27 + CMake 3.22.1）
gradle assembleDebug assembleRelease

# 4. 校验产物零网络权限
aapt2 dump permissions app/build/outputs/apk/release/app-release.apk
```

## 架构文档与开源致谢

- 完整技术架构、坐标系数学推导与状态机设计见 [`docs/architecture_design.md`](docs/architecture_design.md)。
- 端侧人脸检测模型权重基于 [OpenCV Zoo YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet)（MIT License），经 PNNX 转换为动态分辨率 FP16 格式。
- 端侧高性能推理运行时基于 [Tencent ncnn](https://github.com/Tencent/ncnn)（BSD-3-Clause License）。

