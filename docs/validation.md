# 检查、验证与本地交付状态

统一检查入口为 `bash scripts/validate.sh`。构建环境见[开发指南](development.md)，完整场景见[验收矩阵](acceptance.md)。

## 双声道语音识别、系统降噪与超级岛本地替换验证（2026-12-19）

- **合并与构建**：`main` 快进合并至 `0e9cfb1`，生成 `build/local/4.0.18-stereo.2`。macOS ad-hoc 签名、Android 签名、内嵌 APK 与独立 APK 一致、54 项资源哈希、ZIP 与 DMG 校验通过。替换时保留两端原有应用数据；安卓首次授予通知权限，Mac 应用版本为 `4.0.18-stereo.2`。
- **实际设备（REDMI Turbo 4 Pro，Android 17 / OS 4.0.2.0，USB）**：采音保持 `VOICE_RECOGNITION`、48 kHz、双声道、PCM i16。在安卓「设置与诊断 → 手机拾音」打开「系统降噪」并重新开始拾音后，界面显示「本次拾音：系统降噪已启用」；`dumpsys audio` 报告 `effects client='ns', dev='ns'`，`dumpsys media.audio_flinger` 的录音线程有 1 条 `ns` 效果链（UUID `1d97bb0b-9e2f-4403-9ae3-58c2554306f8`）。只验证 Android 原生 `NoiseSuppressor`，不宣称启用小米私有 AI 降噪。
- **焦点通知**：`dumpsys notification --noredact` 显示拾音通知 `id=10` 为 `focusType=PARAMS`，包含 `param_v2`（`linkmic_audio`、7 天有效、大小岛信息）与 `miui.focus.pics`。未逐屏目视核对岛面样式；WLAN 音频与双向供网的超级岛未单独实测。
- **自动化与范围**：工作流阶段 `assembleDebug`、Android Lint（0 errors，34 条既有 warnings）与相关单测通过；全量 Android 单测 52/53 通过，唯一失败是既有 `WifiAutoConnectTests` 基线。本次合并后完成 Release 构建与签名包校验，未推送远端。

## Android 全类静态性能排查与低占用优化（2026-12-18）

- **全量静态排查范围**：逐一排查 `android/app/src/main/java/com/zjx/usblinkmic/` 全部 17 个 Kotlin/Java 源码文件、`AndroidManifest.xml`、`build.gradle.kts` 及 `third_party/gnirehtet-android`，不改动跨平台协议字段与行为语义。
- **核心性能问题与修复（分支 `fix/cpu-and-menubar-perf`）**：
  1. **Compose 整页 5Hz 重组与后台/非麦克风页音频计量开销**：新增 `AudioMeterState` 与独立状态槽 `Runtime.audioMeter`；`MicrophoneService` 200ms 计量改为写入 `Runtime.updateAudioMeterState`；`LinkMicScreen` 通过叶节点 `LiveAudioMeterSection` 局部读取计量，并在切离麦克风页签时通过 `DisposableEffect` 更新 `Runtime.setAudioMeterTabVisible(false)` 停算 RMS/波形；`Runtime.update` / `updateAudio` 增加相等性短路去重。
  2. **`SocketWriteWatchdog` 4Hz 常驻定时轮询**：将 `250ms` 固定频率 `scheduleWithFixedDelay` 改为按写截止时间自适应单次调度（含 `scheduleToken` 防并发竞态），空闲时 0 定时器唤醒，稳定传流时由 4Hz 降至 <= 0.33Hz（每 3 秒最多 1 次）。
  3. **音频实时线程/主线程同步落盘阻塞**：将 `Runtime.persist` 与 `clearLogs` 的 256 KB 诊断文件读写及压缩迁至有界单线程守护执行器 `linkmic-diagnostics-io`（独立 `logIoLock`），避免阻塞 `THREAD_PRIORITY_AUDIO` 音频线程与主线程；`handleControl` 改用 `BufferedInputStream(512)` + `ByteArrayOutputStream(256)` 替代逐字节读与 `ArrayList<Byte>` 装箱；`LogRedactor` 增加快路径字符预检，减少常规日志的正则与 `InetAddress` 解析。
  4. **后台循环与加密/持久化热路径浪费**：`WifiAutoConnector` 调整 `soTimeout` 避开 5 秒心跳期间每 2 秒抛一次 `SocketTimeoutException` 构造堆栈，且 `streaming` 心跳仅在状态变化时刷新主线程快照；`LinkVpnService` 守护线程加入 `runningReported` 去重与 `onDestroy()` 立即 `interrupt()`；`WifiTrustStore` 增加内存缓存避免频繁解析 `SharedPreferences` JSON；`WifiCrypto` 缓存 `secp256r1` 曲线参数与 `SecureRandom`、查表法转十六进制；`LinkMicScreen` 静态缓存主题色板、`DateFormat`、`NumberFormat`、日志筛选/脱敏结果与矢量 `Path`。
- **门禁与自动化**：`shasum -a 256 -c docs/requirements.sha256`、`python3 scripts/secret-scan.py`（117 个文本文件）通过；Gradle 离线验证 `:app:lintVitalRelease`（0 issues）、`:app:assembleDebug`、`:app:assembleRelease`、`:app:compileDebugAndroidTestKotlin` 全部通过；`:app:testDebugUnitTest` **44/45 通过**（含新增 3 项回归单测：`socketWriteWatchdogSchedulesZeroChecksWhileIdle`、`audioMeterUpdatesAvoidSnapshotChurnAndRespectTabVisibility`、`wifiCryptoHexAndLogRedactorFastPathsPreserveExactSemantics`；唯一失败项为改动前既有基线 `WifiAutoConnectTests.autoConnectPreparesSessionForTrustedMacOverLoopback`）。
- **未实测项**：本轮 Android 优化仅完成全量静态分析、单元测试、Release vital lint 与 Debug/Release APK 构建验证，**尚未安装到真实 Android 手机进行真机 CPU/电量采样、USB/Wi-Fi 音流与供网实测**；未推送远端或发布 Release。

## macOS 高 CPU 占用与顶部菜单栏 WindowServer 负载修复与实测（2026-12-18）

- **根因定位（静态分析 + 线上 `sample` 采样）**：
  - 修复前运行中进程 `/Applications/USB LinkMic.app`（`4.0.18-doze-fix.2`，PID 13860，USB 音频实时传输态）持续占用 **25.8%–31.5% CPU**（`0.32s CPU/s`），3 秒 `sample` 显示主线程 **93% 样本处于忙碌状态**：
    1. `MicrophoneWorkspaceView` 中 `ViewThatFits(in: .horizontal)` 在水平/竖直两个分支重复挂载含 `NSViewRepresentable`（`ConnectionSegments` ×2、`ConnectionOutputMenu` ×1）的 `transportAndOutputCard`，每次视图/约束更新都会经 `ScrollViewUtilities.sizeThatFits` → `SizeFittingLayoutComputer` 在布局阶段反复调用 `ConnectionSegments.makeNSView` / `ConnectionOutputMenu.makeNSView` 与 `intrinsicContentSize`（3 秒内占主线程 835/1404 样本）。
    2. `MenuBarLabelView` 在顶部菜单栏实时显示每秒变动的 `dB` 文本，且 `SessionController` 在 `onBatch` 和 `tick()` 中每秒多次回写 `@Published var snapshot.level/.waveform/.receivedFrames`；叠加 `USBLinkMicApp` 在 `App.body` 根层级 `@StateObject` 订阅整个 `SessionController`，导致每次遥测/日志更新都触发 `AppGraph.graphDidChange()`、`AppKitWindowController.updateRootHost` 与 `MenuBarExtraController.updateButton` → `NSStatusItem _updateReplicants` → `CALayer renderInContext:`，持续推高 `WindowServer` 负载。
    3. `AudioDelivery` 在无可见消费者（主窗口隐藏/被遮挡）时仍以 10Hz 计算 RMS/波形并派发 `Task { @MainActor }`；`TelemetryVisibilityObserver` 位于 `ObservedWaveformWell` 内部导致 10Hz 重复触发 `updateNSView`；`refresh()` 离线时每 3 秒重复执行 `ifconfig` 探测并无条件赋值 `snapshot.lanCandidates`。
- **修复内容（分支 `fix/cpu-and-menubar-perf`）**：
  - `MicrophoneWorkspaceView` 以单通道自定义 `AdaptiveCardPairLayout: Layout` 替代 `ViewThatFits`，彻底消除布局阶段重复构建 `NSViewRepresentable`；为 `ConnectionSegments` / `ConnectionOutputMenu` 增加状态幂等保护与 `intrinsicContentSize.height` 缓存；将实时帧数副标题下沉为独立叶视图 `ObservedMicrophoneSubtitle`。
  - `Contracts/Models.swift`、`MenuBarConsoleView` 与 `App/main.swift` 移除顶部菜单栏实时 dB 刷新（运行中仅展示静态图标，静音时展示静态 `静音`），引入 `MenuBarBadgeState` / `MenuBarBadgeStore` 并在 `USBLinkMicApp` 拆分 `MainWindowHostView` / `MenuBarPopoverHostView` / `MenuBarLabelHostView`，解除 `App` 根场景对 `SessionController` 的全局订阅。
  - `AudioTelemetry` 新增原子可见标志 `hasActiveConsumersAtomic` 与静默帧计数更新 `updateBackgroundFrames(_:)`；`AudioDelivery` 仅在首帧或存在可见 UI 消费者时按 8Hz 测量并派发主线程（同时在 Wi-Fi 重连时重置首帧标记）；移除 `onBatch` 与 `tick()` 对 `snapshot.level/.waveform/.receivedFrames` 的周期回写；将 `TelemetryVisibilityObserver` 上移至 `LiveWaveformWell` 并为 `ZenWaveformWell` dB 标签固定最小宽度与状态去重；为离线 `lanCandidates` 探测加入 30 秒节流与变更比较，为 `wifiTicker` 增加 `WifiControlService.needsTick` 空闲短路。
- **门禁与自动化**：`shasum -a 256 -c docs/requirements.sha256`、`python3 scripts/secret-scan.py`、`swift test` 全量 **124/124 通过**（`CoreTests` 71、`SupportTests` 45、`UITests` 8，含新增菜单栏徽标静默测试、原子可见性门禁测试与 `MenuBarLabelView` 渲染断言）；`swift build -c release` 通过。
- **本地替换安装与实测（macOS 27.2.1 / 已连接 USB Android 手机，真实 USB 麦克风实时音频流）**：
  - 优雅退出原进程并确认 `owned-sessions.json` 清空为 `[]`，替换 `/Applications/USB LinkMic.app/Contents/MacOS/USBLinkMic`（标记 `4.0.18-perf-fix.1` / `40183`）并完成 `codesign --verify --deep --strict`。
  - **主窗口前台可见 + 真实 USB 麦克风实时传输**：CPU 降至 **4.1%–7.4%**，3 秒 `sample` 显示主线程 **90.3% 空闲**（1593/1765 样本处于 `mach_msg2_trap`），`ViewThatFits`、`ConnectionSegments.makeNSView`、`AppGraph.graphDidChange`、`MenuBarExtraController.updateButton`、`NSStatusItem _updateReplicants` 采样均为 **0**。
  - **主窗口隐藏（`⌘H`）+ 真实 USB 麦克风实时传输**：连续 6 秒实测 CPU 为 **0.4%–0.8%**（均值 ~0.6%，6 秒累计仅耗 `0.08s` CPU），远低于 `<= 10%` 目标；音频链路 `overflowFrames=0`、`backlogDropFrames=0`、`batchWorkMaxMs=0`。
- **未实测项**：本轮未修改 Android 代码与跨平台协议，未重跑 USB NCM 双向供网、Wi-Fi 音频流、多机切换及完整 `T01`–`T24` 验收矩阵；仅提交本地分支并替换本机安装，未推送远端或发布 Release。

## 锁屏深度 Doze 控制通道修复与真机验证（2026-12-01）

- **根因与修复**：手机锁屏进入深度 Doze 或应用退后台冻结（`cgroup.freeze=1`、`blocked=DOZE|APP_BACKGROUND`）时，Android 内核 eBPF 防火墙会丢弃发往应用 UID 的 `127.0.0.1:48125` 回环 TCP SYN，令单线程 `adbd` 同步阻塞在 `SYN-SENT` 上并拖死整条 ADB 传输通道。本轮修复包含：
  - Android 侧（`runtimeRevision=417`）在保留既有 TCP 控制端口的同时新增经 `SO_PEERCRED` UID（0/2000/应用自身）和会话令牌校验的 `localabstract:usblinkmic-control-v4-<port>` 抽象域套接字，并通过 `CapabilityProvider` 公布可选 `controlAbstractPrefix`。
  - macOS 侧优先协商并持久化 `localabstract:` 远端目标（覆盖 `launchPhone`、NCM 重枚举后的 `controlRestored`、音频自动恢复与停止/取消清理）；兼容旧版 `runtimeRevision=416` TCP 路径，在发控制请求前自动执行临时 Doze 豁免（`cmd deviceidle tempwhitelist -d 30000`）与 `CapabilityProvider` Binder 解冻。
  - `ControlClient` 区分立即 EOF（`CONTROL_CLOSED`）与接收超时（`CONTROL_TIMEOUT`），避免启动初期误触发 ADB 重连；`recoverStalledADB` 恢复窗口调至 25 秒；`pendingRecovery` 后台重试加入 15s–120s 指数退避（手动触发或真实拔插重连立即复位）。
- **门禁与自动化**：`shasum -a 256 -c docs/requirements.sha256`、`python3 scripts/secret-scan.py`、`python3 scripts/relay-integration.py`、`swift test` 全量 **122/122 通过**（`CoreTests` 69、`SupportTests` 45、`UITests` 8，含新增 7 项控制通道与 NCM 重枚举恢复测试）；Android Debug/Release 构建、仪器测试编译、2 项新增控制能力单测及 Release vital lint（0 issues）通过（Debug lint 0 错误、45 条既有基线警告；既有 `WifiAutoConnectTests.autoConnectPreparesSessionForTrustedMacOverLoopback` 在改动前已因协议整型/布尔断言不匹配失败，使 Android 全量单测停在 41/42，未在本轮越界修改）。
- **本地安装与真机验证（Redmi Turbo 4 Pro / Android 17 / HyperOS）**：
  - 本地构建签名包 `4.0.18-doze-fix.2`（`artifacts/local-release/4.0.18-doze-fix.2`，`verify-release.py` 54 项资源与 DMG 校验通过）并替换安装 `/Applications/USB LinkMic.app`（`codesign --verify --deep --strict` 通过）。
  - **旧版 4.0.17（`runtimeRevision=416`）兼容实测**：在不清除既有卡死恢复记录的前提下，于手机锁屏冻结状态启动新包，旧会话在 `1595ms` 内一次完成取消与清理，`owned-sessions.json` 清空为 `[]`，无 `CONTROL_TIMEOUT`、无 ADB 断连；在强制深度 Doze（`mDeviceIdleMode=true`、`effective=DOZE|APP_BACKGROUND`）下完成手机给 Mac 供网开启 → 经 USB 网卡访问公网（HTTP 200）→ 停止无残留，50 条日志 0 异常。
  - **新版配套 APK（`runtimeRevision=417`、`localabstract:`）实测**：使用原签名覆盖安装至手机（回报 `controlAbstractPrefix=usblinkmic-control-v4-`）后，在强制深度 Doze 且未申请 `tempwhitelist`（全程 `effective=DOZE|APP_BACKGROUND`）下，完成两轮完整「开启 → NCM 重枚举后维持 `localabstract:usblinkmic-control-v4-48125` 转发 → 经 USB 网卡访问公网（HTTP 200，59ms / 116ms）→ 停止清零」，停止后 `owned-sessions.json` 为 `[]`、无残留 `adb forward`、0 异常，验证结束后已执行 `cmd deviceidle unforce` 恢复系统休眠策略。
- **未实测项**：本轮未重跑真实 USB/Wi-Fi 音频流、Mac 反向供网给手机运行态、两台真机自动换机及完整 `T01`–`T24` 验收矩阵；本轮产物仅保存在本地工作区与本机安装，未推送远端或发布 GitHub Release。

## 本机宿主侧代码加固与动态验证（2026-11-26）

- **范围与边界**：本轮仅针对 `macos/` 执行并发连接安全加固、日志脱敏升级、桌面端多设备/日志工作区与无障碍精修及宿主侧动态验证；因本机无现成 JDK，严格遵守未实编译不改动原则，未修改任何 `.kt` 源码，亦未替换 `/Applications/USB LinkMic.app` 生产安装包，未修改冻结的 `docs/requirements.md`（SHA-256 校验通过）与 `docs/acceptance.md`（`T01`–`T24`）。
- **核心修复**：
  - `WifiControlListener` 以分代 `[UUID: WifiControlConnection]` 连接池取代裸计数，`stop()` 立即取消本代全部已接受连接并隔离跨代释放回调；`WifiControlConnection` 将 `serviceID` 与 `closedNotified` 收敛至自身串行队列并在 `@MainActor` 注册前后二次核验，根治早夭连接幽灵会话泄漏。
  - `SessionController` 修复 Wi-Fi 监听启动失败空转 `wifiTicker` 及非自动连接宿主模式下跳过启动边界 `listenAddress` 校验的问题；`LogRedactor` 静态缓存正则并补齐 JSON 凭据脱敏。
  - `DevicesWorkspaceView` 修复多设备默认全选与循环内重复渲染「重新扫描」按钮；`LogsWorkspaceView` 升级 5 类模块筛选胶囊（全部 / 音频 / 网络 / Wi-Fi / 系统）、关键字检索与一键「复制脱敏」；补齐 `⌘1`–`⌘4` / `⌘R` 快捷键及 `Reduce Transparency` / `Reduce Motion` 降级。
- **门禁与单测**：`shasum -a 256 -c docs/requirements.sha256` 通过；`python3 scripts/secret-scan.py`（114 个文本文件）通过；`nice -n 15 swift test` 全量 **114/114 通过**（`CoreTests` 62/62、`SupportTests` 45/45、`UITests` 7/7，0 失败 0 跳过 0 编译警告）。
- **macOS 宿主进程与窗口动态验收**：直接启动 `.build/debug/USBLinkMic` 核验进程稳定运行（CPU `0.3%`、RSS `148.4 MB`）、`CGWindowListCopyWindowInfo` 核验主窗口 `"USB LinkMic"`（`layer=0, 1000×690`）正常创建上屏、Wi-Fi 控制监听成功绑定本机 TCP 端口（`54044` / `54045`）；经 `NSRunningApplication.terminate()` 触发 `TerminationCoordinator` 在约 `44ms` 内完成优雅退出（退出码 `0`，日志记录 `shutdown completed`），并验证 `SIGTERM` 退出路径；退出后确认 `0` 残留窗口、`0` 残留 `USBLinkMic`/`adb`/`relay` 进程、Wi-Fi 监听端口已释放。
- **未实测项**：本轮未连接实体 Android 手机，未重跑真实 USB/Wi-Fi 音频流、手机给 Mac 供网、Mac 反向供网、USB 充电切换及 `T01`–`T24` 实体机验收矩阵；未打包或替换 `/Applications/USB LinkMic.app`。

## 本机状态（2026-11-14）

- Mac 已安装并运行 USB LinkMic 4.0.17（构建 40174），深层签名校验通过。内置 ADB 为 37.0.1，本机 ADB 服务使用原生 USB 后端。配套 APK 为 4.0.17，连接中的手机回报 4.0.17（40017），协议 v4、运行时修订 416。
- 在当前连接的 Redmi Turbo 4 Pro 上，恢复 USB 调试授权后，应用自动清除了旧会话。已实测手机给 Mac 开启供网、停止、再开启。停止后会话记录为空，重新开启后经 USB 网卡直连公网返回 HTTP 200。收尾时再次确认供网仍在运行，公网请求返回 HTTP 200。
- macOS Release 构建及 10 项相关测试通过，覆盖 ADB 超时、模拟重连、旧会话恢复及换机。自动换机尚未用两台真机验收，本次也未重跑反向供网、USB 充电、音频及完整验收矩阵。此前 Core 全量测试的 Wi-Fi 监听地址用例曾在修改前的基线上复现失败。
- 40174 来自包含未提交改动的本地工作区。仅核对了本机安装和运行状态，公开发布与合并状态请分别查看 [GitHub Releases](https://github.com/xxkingstuggle/usblinkmic/releases) 和 [PR 列表](https://github.com/xxkingstuggle/usblinkmic/pulls)。

## 早期交付记录（2026-11-01）

### 本地安装、包版本与发布事实

- **Mac 本地已安装版本**：`/Applications/USB LinkMic.app` 已安装 `4.0.16 (40016)`，Bundle ID `com.zjx.usblinkmic.mac`，深层代码签名（`codesign --verify --deep --strict`）通过。启动后主窗口正常显示协议 v4、版本 `4.0.16`。
- **内嵌兼容 Android APK**：Mac 安装包内嵌配套 APK 版本为 `4.0.15 (40015)`，包名 `com.zjx.usblinkmic`，SHA-256 散列值为 `2643069518c0d84916890887cbdb9aee0dcc25ea58dc53e43f455fc089d9b4bb`。两端协议（protocol 4）与运行时能力（runtimeRevision 415）配套一致。
- **Android 设备端版本**：当前连接的真实 Android 手机上实际安装的应用版本未在本轮查询，不将安装包版本冒充设备端实际状态。
- **远端状态入口**：本地构建、打包与安装只证明本机状态。Pull Request 的实时状态以 [GitHub PR 列表](https://github.com/xxkingstuggle/usblinkmic/pulls) 为准；v4.0.16 的发布状态及可下载资产以 [GitHub v4.0.16 Release 页面](https://github.com/xxkingstuggle/usblinkmic/releases/tag/v4.0.16) 为准。该页面不存在或未发布时，不应将本地包表述成公网发布。
- **早期本地打包清单（manifest.json）事实**：本机 4.0.16 发布目录 `manifest.json` 中的 `status` 是打包时快照（`review-build-pending-device-and-install-acceptance`），没有随 Mac 安装完成而回写；该清单中的 `sourceCommit` 仅记录 `d90c35a` 基线，而打包时工作区有未提交源码修改且未记录 dirty-tree 摘要，因此它只描述这份早期本地包，不能作为完整可复现源码指纹或本次远端发布的来源证明。本次远端发布如已生成，必须以 `v4.0.16` tag 指向的提交和该 tag 构建的清单为准；保留旧本地包和清单作为历史记录。

### 当时的 UI 状态

- **设置收归页内**：已取消历史统一偏好设置弹窗（`⌘,` 设置面板）；麦克风传输通道（USB / Wi-Fi）、Wi-Fi 局域网监听与目标地址、输出声卡以及反向供网高级选项均收归各自工作区页内，高级选项默认折叠。
- **共用控制端口只读**：麦克风页内的 USB 控制端口为只读展示项「手机控制端口（应用管理）」，标明为麦克风与网络共用、本页不修改；麦克风草稿、合并、修改标记及差异摘要均不写回该字段。
- **历史视觉存档**：`docs/design-proposals/` 下的 Section 10 设计稿与实现离屏渲染均为 2026-10-27 归档历史；本地 `artifacts/` 目录下的三张布局截图（16:34）早于最终只读文案修改（16:45:50），仅作为布局结构参考，不代表最终文案的视觉验收。

### 当时的验证范围

- **历史自动化记录**：4.0.15 / 前序源码阶段拥有 Swift 59 项测试全通过（`artifacts/swift-latest.log`：UITests 6、SupportTests 13、CoreTests 40）及 Android 21 项单元测试全通过（`artifacts/android-rework.log`）的记录。说明：`artifacts/` 属于本地构建与测试产物，不随源码发布。
- **4.0.16 验证范围**：在完成 4.0.16 最后的只读控制端口文案修改后，仅重新执行了 macOS Release 编译（`artifacts/release-build.log`）及打包与签名校验（`artifacts/package-4.0.16.log`），**未重新运行自动化测试套件**。不能将历史 4.0.15 测试记录或 Release 构建成功表述为 4.0.16 全套测试或真机验收通过。
- **验收矩阵状态**：[docs/acceptance.md](acceptance.md) 中 T24 的下层证据已更新为本地 4.0.16 打包、代码签名、SHA256 散列、DMG 校验及 Mac 本地安装/主窗口启动确认已完成；但普通用户非公证环境安装、真实 Android 设备安装及实际功能仍待验收。T01—T24 基线场景全部保持「待批准后实机验收；尚未pass」，未删减场景，未放宽原断言。

### 当时的退出与运行观察

- **退出异常尚未完成修复确认/验收**：4.0.15 确包含会话停止与资源恢复相关修复，但不能据此宣称用户报告的异常退出根因已确认；4.0.16 页内设置改版及本轮文档收尾未改退出机制。
- **升级退出性质**：4.0.16 覆盖安装前对 4.0.15 正在进行的麦克风会话执行的「停止拾音」以及 AppKit 有序退出，是升级所需的常规操作，不代表退出 bug 已验收。
- **待正常使用观察**：真实 USB/Wi-Fi 音频流、手机给 Mac 供网、Mac 反向供网给手机及长期效果继续待验（pending）。拟定的本机 CPU 目标为「默认音频参数，主窗口隐藏且菜单栏收起，连续 5 分钟平均 CPU <= 10%，100% 表示一核满载」，该指标尚未验证，不是所有桌面或音频参数场景的保证，整体质量仍待用户正常使用观察。不为弥补文档证据而在当前会话中操作或测试正在运行的应用。
