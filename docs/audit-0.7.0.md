# Rotateyes 0.7.0 工程审计记录

本次以 [0.6.3 源码](https://github.com/Zack2006/Rotateyes/commit/b96963b218b1ef298644199de58c56d6156f2428) 为基线。升级保留应用 ID、DataStore 文件、键名及已有规则格式。对用户可见的改动见[更新日志](../CHANGELOG.md)。

## 重点问题和验证方式

按可能影响用户的程度排序。测试类位于 [JVM 测试目录](../app/src/test/java/dev/rotateyes)，其中控制器、定时器、配置存储使用可控的替身。Android 系统服务的实际行为仍需真机验证。

| 优先级 | 故障场景及影响 | 0.7.0 的处理 | 验证入口 |
| --- | --- | --- | --- |
| 高 | 息屏、折叠、切换规则后旧识别仍可能写方向或恢复旧预览 | 取消旧任务与延迟重试，核对当前任务身份，清除过期结果 | `RotationStateMachineTest`、`ProbeImagesTest` |
| 高 | 暗光退让、进白名单或停止后，原来的锁定角度可能丢失 | 首次接管前记录两个系统设置，同一屏幕正常交还时恢复，部分写入失败时尝试回滚。切屏时丢弃旧屏延迟写入和快照 | `SystemSettingsRotationControllerTest` |
| 高 | 固定方向悬浮窗刚添加就被另一条清理路径移除，或离开应用仍受旧规则影响 | 统一智能模式、独立规则与诊断的控制权交接，先切换控制通道再应用当前策略 | 状态机测试及下文的前台切换检查 |
| 高 | Camera2 打开超时后迟到的设备或会话可能泄漏，单个镜头超时打断整轮识别 | 串行处理相机资源，关闭迟到对象，区分单镜头超时与上层取消。指定镜头繁忙时退让，ID 消失时允许重新选择 | `CameraCaptureTest`、`FoldableCameraSelectorTest`，硬件回调需实测 |
| 高 | 短图像平面、异常步长或模型输出可能导致原生越界或无效方向 | 校验 JNI 输入、有效末行、YuNet 输出形状与有限数值，清理中间预览和相机平面 | [主机像素测试](../app/src/test/cpp/yuv_preprocess_test.cpp)、图像清理单测 |
| 中 | 非重力回调掩盖传感器停摆，采样频率影响判定 | 使用有效重力样本判断活性，按采样时间处理，复用停稳参数与屏幕几何 | `MotionSettlementTrackerTest`、`DisplayGeometryTest`，另测息屏恢复 |
| 中 | 连续编辑出现旧配置回放，临时读取失败清空生效规则 | 通过 DataStore 串行编辑和单一订阅发布配置。I/O 失败保留上次有效值并退避重试，忽略错误类型与未知规则范围 | `SettingsRepositoryTest`、`DisplayGeometryTest` |
| 中 | 应用多时列表加载重，已卸载应用的旧规则难以删除 | 按需加载图标，最多缓存 32 项，按包名保留无启动入口的规则，清空前确认 | `RuleAppIndexTest` 及界面复核 |

## 构建和回归

在 Linux x86_64 上使用 JDK 17、Gradle 8.10.2、SDK 35、NDK 27.3.13750724、CMake 3.22.1。按 [README](../README.md#构建与验证) 配置后，从项目根目录执行 `./scripts/verify.sh`。首次构建需要下载依赖，应用运行时无需网络。

| 检查 | 0.6.3 | 0.7.0 |
| --- | --- | --- |
| JVM 单元测试 | 85 项通过 | 117 项通过，0 失败、0 跳过 |
| Android Lint（Debug） | 3 个错误、6 个警告 | 0 个错误、2 个警告 |
| 原生预处理 | 无独立回归用例 | 逐像素比对、AddressSanitizer 和 UndefinedBehaviorSanitizer 通过 |

根据 Lint 报告修复了 Android 11 调用 API 31 窗口接口、磁贴使用旧启动接口、相机权限隐式要求后摄的问题。Android 12 起明确排除云备份与设备迁移，Android 10 和 11 显式关闭完整备份。

保留两条提示，均未屏蔽。`ChromeOsAbiSupport` 提醒当前仅构建两种 ARM 架构，未提供 x86_64。`ObsoleteSdkInt` 建议精简启动图标目录的 `-v26` 限定，试移后增量构建出现图标资源链接失败，因此保留原目录。

### 安装包核对

`./scripts/verify.sh` 的主机像素测试、JVM 测试、Lint、Debug 和 R8 压缩的 Release 构建及产物检查均通过。Release 使用 `dev.rotateyes`，版本为 `0.7.0`，版本码为 12。Debug 使用 `dev.rotateyes.debug`，版本为 `0.7.0-debug`。Release 默认不签名。

- 两个 APK 均只请求相机、前台服务、相机类型前台服务、通知、修改系统设置和悬浮窗这六项 Android 权限。均无联网、存储、查询全部应用或直接申请电池优化豁免的权限。清单合并器提示没有来自依赖的网络权限可移除，保留显式移除声明作为保护。
- 验证脚本核对 `arm64-v8a` 和 `armeabi-v7a` 视觉库，逐字节比对两个 APK 的四份模型文件和仓库原件。R8 映射文件中 `NcnnYuNetNative` 和 `NativeProbeOutput` 均保留原类名。
- 另用 ZIP 本地文件头和 `readelf -lW` 检查了每个 APK 内的 8 个原生库。库均未压缩，起始偏移是 16 KiB 的整数倍，ELF 加载段对齐值均至少为 16 KiB。尚未在 16 KiB 页大小的设备上运行。

### 原生图像回归

像素测试覆盖奇数尺寸、行填充、末行无填充、独立和交错色度、四个方向、缩放、短平面拒绝、异常步长和单像素输入。普通路径逐像素核对 BGR、RGBA 和平均亮度，增强与补边路径检查尺寸、亮度及边界。可在 Linux 上单独运行内存检查。

```bash
mkdir -p build/host
g++ -std=c++17 -O2 -Wall -Wextra -Werror -fsanitize=address,undefined \
  -fno-omit-frame-pointer -no-pie app/src/test/cpp/yuv_preprocess_test.cpp \
  app/src/main/cpp/yuv_preprocess.cpp -o build/host/yuv-sanitized
build/host/yuv-sanitized
```

### 可选的三模型接口检查

[模型检查脚本](../scripts/check_models.py) 使用合成输入，在 CPU 上调用随项目提供的三个模型。已验证 BlazeFace 的 896 组框和分数、FaceMesh 的 478 个三维点与两个标量输出，以及 YuNet 在三种尺寸下的 12 个输出。各张量形状与解码代码一致，输出均为有限值。

以下步骤使用 Linux x86_64 和 Python 3.12，依赖放在独立的虚拟环境中。主机使用 LiteRT 1.4.0，Android 使用 LiteRT 1.4.2。此检查覆盖模型加载和接口约定，Android JNI、ARM 加速路径及真实人脸判断需另行验证。

```bash
python3 -m venv build/model-check
build/model-check/bin/python -m pip install numpy==2.3.5 ai-edge-litert==1.4.0 ncnn==1.0.20261020
build/model-check/bin/python scripts/check_models.py
```

## 性能实测与边界

预处理将坐标映射与行列偏移移出逐像素循环。使用 GCC 14.2、`-O3`，在共享 x86_64 主机上轮换运行旧版和新版。每组各执行 5 次，取进程 CPU 时间的中位数。每次处理 400 帧合成的 320×240 YUV420 输入，行跨度 336，色度像素步长 2，四个方向各 100 帧，输出长边 256，生成 RGBA，关闭增亮和补边。每次采样校验值均为 100747。

| 独立测量 | 0.6.3 每 400 帧 | 0.7.0 每 400 帧 | CPU 时间减少 |
| --- | ---: | ---: | ---: |
| 第一组 | 1154.1 ms | 750.0 ms | 35.0% |
| 第二组 | 1088.5 ms | 627.6 ms | 42.3% |

这个结果只覆盖预处理。手机上的相机启动、模型推理、识别准确率、屏幕响应延迟与整机耗电需要分别实测。系统已关闭自动旋转时，连续 100 次请求相同的新方向，模拟设置存储只收到 1 次写入。独立规则模式可延后分配约 1.9 MiB 的 LiteRT 输入缓冲区，实际进程内存变化尚未测量。

使用包含基线历史的 Git 工作区复现单组测试。

```bash
mkdir -p build/host/old
for src in yuv_preprocess.cpp yuv_preprocess.h; do
  git show "b96963b:app/src/main/cpp/$src" > "build/host/old/$src"
done
bench=app/src/test/cpp/yuv_preprocess_benchmark.cpp
g++ -std=c++17 -O3 -include cstddef "$bench" build/host/old/yuv_preprocess.cpp -o build/host/old/bench
g++ -std=c++17 -O3 -include cstddef "$bench" app/src/main/cpp/yuv_preprocess.cpp -o build/host/bench
for i in 1 2 3 4 5; do
  build/host/old/bench
  build/host/bench
done
```

## 待真机验收

本轮无连接的 Android 设备。建议记录机型、系统版本、旋转通道、权限与复现步骤，使用同签名的本地测试包核对升级与回退场景。

| 场景 | 操作与通过条件 |
| --- | --- |
| Android 10 / 11 和 14 以上 | 从磁贴冷启动，在授权、拒绝、撤权三种情况下切换通道。检查权限不足有提示，未授权时不启动相机，Android 11 创建悬浮窗不崩溃 |
| 方向还原 | 分别从系统自动旋转和锁定横屏开始，依次进入白名单、暗光退让、正常停止。比较操作前后的 `accelerometer_rotation` 和 `user_rotation` |
| 折叠与大屏 | 抓拍中反复折展，验证新屏使用对应前摄与规则。自然横屏平板检查四个固定方向，回桌面或多任务后悬浮窗应撤除 |
| 相机与唤醒 | 抓拍期间息屏，快速解锁及长时静置后解锁。视频通话占用、释放前摄各测一次，检查无残留占用，释放后能恢复 |
| 设置和隐私 | 连续编辑两条规则并旋转屏幕，模拟写入失败。检查失败提示、旧值保留和重试。诊断页禁截屏，切页、退后台后预览应消失 |
| 性能和识别 | 同一设备、亮度、动作与温度下比较两版的静置耗电、抓拍次数、端到端延迟和错误方向次数。单独记录暗光、半脸、平放和倒置样本 |

正常交还依赖进程仍在运行且仍有系统写权限。强杀进程或中途撤销权限可能阻止恢复。图像清理覆盖应用管理的缓冲区，系统、驱动及运行时内部副本的生命周期由平台控制。
