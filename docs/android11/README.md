# HyperCar Android 11（API 30）移植档案

本目录记录把上游 HyperCar 降级到 Android 11 的全部探索结论、改动清单和补丁。原作者仓库更新后，按本文流程重新移植、推送到 `android11` 分支，由 CI 编译免签名 Debug APK。

- 上游仓库：`https://github.com/fw867/hypercar`（分支 `main`）
- 自己的 fork：即仓库的 `origin` remote，移植分支 `android11`
- 当前移植基线：上游提交 `4de30c6`（`0.1.0.731`，feat(carui): 支持自定义材质和壁纸主题包，修复微信投屏 DPI）；首次移植基线为 `32f94c7`
- 实测环境：一加 7 Pro GM1910（骁龙 855，氢 OS，Android 11，系统版本 GM1910_21_210603）+ 宝马 ID8.5 无线 CarPlay，自绘车机界面模式，Shizuku 用 USB 调试激活
- 新对话里让 AI 重做移植：直接把 [AGENT_PROMPT.md](AGENT_PROMPT.md) 的内容贴给它

## 目录

| 文件 | 内容 |
|---|---|
| `README.md` | 本文：结论、改动清单、坑、验收清单、遗留问题 |
| `AGENT_PROMPT.md` | 新对话直接粘贴用的任务说明 |
| `patches/0001…0003-*.patch` | 相对上游的全部改动（`git am` 格式，作者已匿名）：0001 基础适配 + CI，0002 采音修复，0003 亮屏遮罩 + 码率上限 + 清单 |
| `export-patches.ps1` | 以后从 `android11` 分支重新导出补丁 |

## 一、重新移植流程

```powershell
# 0. 准备上游 remote（只需一次）
git remote add upstream https://github.com/fw867/hypercar.git
git fetch upstream

# 1. 先把本目录拷出来（新分支基于上游，没有这些文件）
git checkout android11
Copy-Item -Recurse docs/android11 $env:TEMP/android11-port -Force

# 2. 基于上游最新 main 建新分支
git checkout -B android11-next upstream/main

# 3. 依次套补丁；-3 让冲突走三方合并
git am -3 --whitespace=nowarn $env:TEMP/android11-port/patches/*.patch
#   补丁作者已匿名为 android11-port；想改成本机身份：
#   git rebase upstream/main --exec "git commit --amend --no-edit --reset-author"
#   冲突时：按本文「二、改动清单」理解意图后手工合并，git am --continue；
#   改动太大时 git am --abort，按 AGENT_PROMPT.md 让 AI 在新代码上重做。

# 4. 补扫上游新增代码里的 API 31+ 调用（见「四、全库扫描关键词」），把 docs/android11 拷回
Copy-Item -Recurse $env:TEMP/android11-port docs/android11 -Force

# 5. 推送触发 CI（workflow 只在 android11 分支触发）
git push origin android11-next:android11 --force-with-lease
```

`version.properties` 跟随上游即可；按项目 AGENTS.md，只有本地编译安装时才递增，CI 不递增。

## 二、改动清单（按问题分组）

### A. 构建与 CI（补丁 0001）

- `app/build.gradle.kts`
  - `minSdk` 31 → 30。
  - `lint {}`：传 `-Phypercar.lintApiOnly=true` 时只跑 `NewApi`/`InlinedApi`/`UnusedAttribute`，NewApi 漏判即失败；不拦上游已有的其它 lint 问题。
- `.github/workflows/android11-debug.yml`（新建）
  - 触发：push 到 `android11`、`workflow_dispatch`。
  - Rust：只编 `arm64-v8a`，`cargo ndk -t arm64-v8a --platform 30`。**不要写 `-p 30`**：cargo-ndk 4.x 的平台短参数是 `-P`，小写 `-p` 会被当成 cargo 的 `--package`。长参数 `--platform` 在 3.x/4.x 都正确。
  - 先 `:app:assembleDebug`，上传 `app/build/outputs/apk/debug/*.apk`（`actions/upload-artifact@v4`），再 `:app:lintDebug -Phypercar.lintApiOnly=true`。
  - 缓存 `~/.android/debug.keystore`：否则每台 runner 签名不同，手机覆盖安装报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能卸载重装丢配对记录。

### B. 权限（补丁 0001）

- `AndroidManifest.xml`：`BLUETOOTH`、`BLUETOOTH_ADMIN` 加 `android:maxSdkVersion="30"`；`ACCESS_FINE_LOCATION` 原本就有；保留全部 31+ 权限声明。
- `perm/AppPermissions.kt`：新增统一判断函数，**所有调用点都改用它们**：
  - `hasBluetoothConnect`（30 恒 true）、`hasBluetoothScan`（30 看精确定位）、`hasBluetoothAdvertise`（30 恒 true）、`hasNearbyWifi`（30–32 看精确定位）
  - `bluetoothConnectRequest()`/`bluetoothAdvertiseRequest()`（30 返回空数组，不弹窗）、`nearbyWifiRequest()`（<33 申请精确+粗略定位）
  - 「附近设备」组在 30 上不申请任何 31+ 权限，否则权限页永远卡在未授权。
- **核心坑**：Android 11 上 `checkSelfPermission(BLUETOOTH_CONNECT/SCAN/ADVERTISE)` 永远返回 DENIED（权限不存在）。上游多处「没有 BLUETOOTH_CONNECT 就放弃」，会让 iAP2 RFCOMM 整条链路起不来。已修位置：`Iap2Bluetooth.hasPermission`、`HyperCarRepo`（CaffAttempt.resolveTarget/start/pollId6、runConnect 预检）、`BtProfiles`（classicAudioState、CarPbapStatus）、`YadeaAp.bondedDevices`、`SettingsCarSection` 已配对列表（上游从 `SettingsScreen` 拆分）、`YadeaHomeScreen` 授权按钮、`MainActivity` 可发现确认（BLUETOOTH_ADVERTISE）。

### C. API 31+ 接口版本分支（补丁 0001 + `4de30c6` 升级新增）

| 接口 | 位置 | Android 11 做法 |
|---|---|---|
| `NetworkCallback(int flags)` 构造器 | `net/WifiJoiner.kt`、`session/HyperCarRepo.kt`（4 处，含 `onBlockedStatusChanged` 转发） | 业务体与系统回调壳分离：31+ 用带 `FLAG_INCLUDE_LOCATION_INFO` 的壳，30 用无参壳；注册/注销/`===` 身份比较一律用真正注册的壳（WifiJoiner 的 `.platform`、HyperCarRepo 的 `WifiNetworkEvents.registered`）。注意 `NetworkCallback(if (x) FLAG else 0)` 即使传 0 也是 31 构造器 |
| `TelephonyCallback` | `iap2/Iap2CallState.kt` | 30 用 `PhoneStateListener(Executor)` + `listen(LISTEN_CALL_STATE)` |
| `TelephonyCallback`（shell 侧） | `spike/ShellTelephonyRegistry.java`、`ShellCallStateMonitor.kt` | `@RequiresApi(S)`，30 不走 |
| `AudioManager.communicationDevice` | `bluetooth/BtProfiles.kt`、`spike/ShellCallAudio.kt`（`currentHandsetDevice` / `describeNonHandset`） | 加 S 判断，30 视为 null/未知（`ShellCallAudio` 走原有旧路由回退） |
| `Notification.CallStyle` / `CALL_TYPE_*` | `carui/DialerCallNotification.kt`、`carui/WechatCalls.kt` | 30 直接走旧路径；`wechatNotificationState` 标 `SuppressLint("InlinedApi")` |
| `Notification.Builder.setForegroundServiceBehavior` | `update/UpdateDownloadService.kt` | 30 跳过 |
| `TelecomManager.hasManageOngoingCallsPermission` | `iap2/Iap2InCallService.kt` | 30 返回 false |
| `AttributionSource` / `AudioRecord/AudioTrack.Builder.setContext` | `spike/PlaybackAudioContext.java`、`ShellCarWifi.kt`、`ShellBluetoothDiscovery.kt`、`ShellPlaybackAudio.kt`、`spike/WechatCallAudio.kt` | `@RequiresApi(S)`；蓝牙可发现在 30 用 `getDefaultAdapter()` + 隐藏 `setDiscoverableTimeout(int)`；`WechatCallAudio.endpoint` 用显式 `throw IllegalStateException` 便于 lint 识别仅 37+ 执行 |
| `RenderEffect.createBlurEffect` / `asComposeRenderEffect` | `ui/components/LiquidGlassNavBar.kt` | 用纯接口 `NavBackdropRenderer`/`NavBlurHandle` 彻底隔离 `android.graphics.RenderEffect` 与 `RuntimeShader`（避免 `inline remember` 的 `check-cast` 在 30 上抛 `NoClassDefFoundError`），30 返回 null 走无模糊玻璃降级 |
| `Location.isMock` / `LocationRequest.Builder` / `requestLocationUpdates(request, executor, listener)` | `carui/DesktopMotion.kt` | 30 用 `isFromMockProvider` 和 `requestLocationUpdates(PASSIVE_PROVIDER, 500L, 0f, listener, Looper.getMainLooper())` |
| `isStaConcurrencyForLocalOnlyConnectionsSupported` | `net/WifiJoinDiagnostics.kt`、`spike/ShellWifiSelection.kt` | 30 分别视为 false / null |
| `AudioTrack.setStartThresholdInFrames` | `yadea/YadeaAudio.kt`、`ShellCallAudio.kt` | 30 跳过 |
| `AudioDeviceInfo.TYPE_BLE_HEADSET` / `TYPE_BLE_SPEAKER` | `session/VoiceInputDiagnostics.kt`、`yadea/M2ProHeadset.kt`、`yadea/YadeaProjectionService.kt` | 标 `SuppressLint("InlinedApi")`，30 不会回报该类型 |
| `AudioPlaybackConfiguration.audioDeviceInfo` | `yadea/M2ProHeadset.kt` | 30 视为 null/false（无法按播放器读路由） |
| `Surface.setFrameRate` 三参版 | `spike/SpikeCaster.kt` | 30 用两参版 |
| API 33 识别 extras | `carui/CarSpeechValidation.kt` | 30 抛「需要 Android 13」 |
| `AssociationInfo` | `autowake/CarCompanionWake.appeared` | `@RequiresApi(33)` |

上游没用到 `PendingIntent.FLAG_MUTABLE`（只用 `FLAG_IMMUTABLE`，API 23）和 `ForegroundServiceStartNotAllowedException`（只在注释里），无需处理。

### D. 自绘界面采音（补丁 0002）—— 实测已通过，**不要破坏**

症状：自绘模式车机无声，声音从手机扬声器出。日志 `CARUI-AUDIO: capture unavailable: capture failed: not recording`（后来是 `Cannot create AudioRecord`），AirPlay 音频流在发但全静音（`codecInputNonzero=0`）。

原因（Android 11 与 12+ 的差异）：
1. **录音身份**：12+ 用 `AudioRecord.Builder.setContext(PlaybackAudioContext)` 声明 `com.android.shell`。30 没有这个接口，`AudioRecord` 构造器（含 `AudioPolicy.createAudioRecordSink(mix)`）用 `ActivityThread.currentOpPackageName()`；Shizuku UserService 在 `systemMain()` 之后这里是 `android`，与 uid 2000 不符，RECORD_AUDIO 被拒。
2. **前台检查**：Android 11 对 RECORD_AUDIO 在**创建**和**开始**录音时各查一次 uid 是否在前台；Shizuku 的 shell 进程永远算后台。只在 `startRecording` 失败时补救不够（第一次修复就栽在这）。

做法：
- `spike/Api30ShellAudio.kt`（新建）
  - `withShellOpPackage(context) { … }`：建录音期间临时把 `ActivityThread.mInitialApplication` 换成 opPackageName=`com.android.shell` 的 Application，建完恢复。
  - `createAndStart { … }`：先直接试一次「创建 + 开始」；失败则 `am start -n com.android.shell/.HeapDumpActivity` 让 uid 2000 进前台，窗口内每 100ms 整体重试（每次重建、失败先释放），最多 15 次，最后 `am force-stop com.android.shell`（不影响 Shizuku 服务进程）。与 scrcpy 在 Android 11 的做法一致。要求手机解锁亮屏，期间手机会闪一下 shell 窗口。
  - `lastStartDetail` 拼进采集状态，诊断日志可见。
  - 12+ 全部直通，行为不变。
- `spike/ShellPlaybackAudio.kt`、`spike/SplitPlaybackAudio.kt`：创建和开始录音放进 `createAndStart`；30 上开始采集后立刻把媒体首选设备设成 REMOTE_SUBMIX（不等 5 秒静音检测）。
- `spike/PlaybackRouteLease.kt`：复数版 `get/setPreferredDevicesForStrategy` 是 31+；30 用单数版 `get/setPreferredDeviceForStrategy`；`AudioDeviceAttributes(int,String)` 缺失时用 `(ROLE_OUTPUT=2, TYPE_REMOTE_SUBMIX=25, "0")`。
- `carui/CarAudioCapture.kt`：仅诊断，`split unavailable` 带上 shell 侧失败原因。

实测通过的日志：`api30 shell foreground start=ok attempt=4`、`route=0x8000`、`codecInputNonzero` 持续非零。

### E. 息屏/锁屏车机地图黑屏 → 亮屏 + 纯黑遮罩（补丁 0003，尚未实车验证）

日志结论：地图虚拟屏没有随主屏熄灭（`displayState=ON`），黑屏是**锁屏**造成的：
1. `interactive=false locked=false` 时地图仍出帧；
2. `locked=true` 后地图屏最上层窗口变成 `owner=com.android.systemui type=KEYGUARD_DIALOG`；
3. `map_lock_transition paused=true window=KEYGUARD` → `CARUI-MAP: 锁屏时暂停地图显示和触摸`（上游故意的隐私保护）。

根因：地图屏创建标志 `0x404b`（PUBLIC|PRESENTATION|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|OWN_FOCUS）。Android 11 上 shell 建信任屏被拒（`Requires ADD_TRUSTED_DISPLAY`），也没有 12+ 的 `ALWAYS_UNLOCKED`/显示组隔离，锁屏界面必然盖到公开虚拟屏上。只能让手机不进入锁屏。

做法：
- `carui/ProjectionKeepAwake.kt`（新建）：投屏期间持 `SCREEN_DIM_WAKE_LOCK`（超时只变暗不锁屏）；采音启动返回后 1.5s 自动打开遮罩（每会话一次；锁屏时等 `USER_PRESENT`）；`projectionStopped` 有 8s 宽限期（编码器恢复/重建也会走 stopLocked）。
- `carui/PhoneBlackoutActivity.kt`（新建）：全屏 #000、亮度 0.01、保持亮屏、隐藏系统栏；**只有双击退出**，单击/返回键只显示提示；不在 onPause/onStop 退出（采音恢复时 HeapDumpActivity 会暂时盖住它）。Manifest 里 `exported=false`、`singleTask`、独立 `taskAffinity`、`excludeFromRecents`，主题 `Theme.HyperCar.Blackout`（themes.xml）。
- `carui/CarUiCaster.kt`：两处 `CarAudioCapture.start(...)` **之后**调用 `ProjectionKeepAwake.projectionStarted`（保证不抢在 HeapDumpActivity 之前），`stopLocked` 末尾调用 `projectionStopped`；仅 `independentFrameSink == null`（CarPlay 自绘）启用，Yadea 和浏览器投屏不启用。
- `SettingsStore.projectionKeepAwake`（Android 11 默认开，12+ 默认关）；设置页入口在 `ui/screens/SettingsDisplaySection.kt`（由 `SettingsScreen.kt` 挂入 `KeepAwakeSection()`），提供「投屏时保持亮屏并纯黑遮罩」开关 + 「立即纯黑遮罩」按钮；常驻通知加「纯黑遮罩」动作（后台自动打开被系统拦时的入口）。
- 限制：**按电源键仍会锁屏、地图仍暂停**，应用层无解。可试（未验证）：锁屏方式设为「无」，按电源键只熄屏不出锁屏界面。

### F. 老机型降载（补丁 0003）

- 帧率：上游已有 30/60 选项（显示与声音 → 分辨率/帧率），默认 30；首页、地图编码器和引擎 `fps` 都跟随，不需要改 rust。实测日志 `requested_fps=60` 是用户选了 60。只加了「老款手机建议 30 fps」提示。
- 码率：上游 `VideoEncodingPlan.bitrate = w*h*fps/5` 封顶 8 Mbps，无设置。新增 `SettingsStore.videoBitrateKbps`（0=自动/6000/5000/4000/3000）、`VideoEncodingPlan.cappedBitrate()`，首页（`CarUiCaster.startLocked`）和地图（`MapController.enter`）两处 `SpikeCaster` 使用；改档位走现有「rebuilding home/map encoders」路径，下次连接生效；默认行为与上游一致；单测 `bitrateCapOnlyLowersTheAutomaticBitrate`。
- 卡顿主因是负载不是码率：操作时编码延迟 p50 70→208ms、最大 551ms，而实际码率只有 0.6–3.3 Mbps；同时段音频发包 47→26–39/s 但 `udp_congestion_drops=0`，是 CPU 饿死音频线程。首选降到 30 fps。
- 分辨率缩放**未实现**：缩小画布能正确声明给车机，触摸按拉伸映射也对，但 rust 写明「接收端自己决定怎么显示」，已知 MGU-55 会居中小画布，header 强制拉伸已停用，ID8.5 无实测证据；居中会留黑边且触摸整体偏移。安全做法需改 rust-core：把拉伸/居中呈现策略扩展到自绘 `TouchSurface::Display` 路径，按车机型号选择映射。

## 三、踩过的坑

- **NewApi 但不崩溃的假象**：只包 `runCatching { }`（含 `glassOrNull { }`）运行时不崩（会吞掉 NoSuchMethodError），但 lint NewApi 仍报错，必须加显式 `Build.VERSION.SDK_INT` 判断。
- **过了 lint 却在 Android 11 启动闪退（`check-cast` 解析 API 31+ 类）**：Compose 的 `inline fun <T> remember` 会在字节码里对返回值生成 `check-cast`；哪怕加了 `if (SDK_INT >= S)` 且运行时返回 `null`，只要局部 `val` 推断类型是 API 31+ 平台类（如 `android.graphics.RenderEffect`），ART 在 Android 11 上执行 `check-cast` 仍会解析目标类并当场抛 `NoClassDefFoundError`（且 `catch (RuntimeException)` 拦不住 `Error`）。解法是把 API 31+ 平台类与方法签名彻底隔离到独立的 `@RequiresApi(S/33)` 实现类后，主调用方只持有纯接口或 Compose/AndroidX 类型。
- **Kotlin `error(...)` 与 lint 控制流**：`kotlin.PreconditionsKt.error(...)` 有时不被 Android Lint 的 `ApiDetector` 识别为终止分支，后方的 API 31+ 调用仍可能报 `NewApi`；用显式 `throw IllegalStateException(...)` 或显式 `if (Build.VERSION.SDK_INT >= ...)` 最稳妥。
- **应用内更新安装器**：上游新增的更新下载/安装指向官方 Release（`minSdk=31` 且正式签名），Android 11 debug 分支不可通过它覆盖安装（签名校验也会拦截）。
- **Kotlin 集合**：`MutableList.removeFirst()/removeLast()` 在 compileSdk 35 下解析到 Java 21 的 `List` 方法（API 35）；上游目前用的都是 `kotlin.collections.ArrayDeque`，没问题，新代码要留意。
- **Shizuku 无线调试**：手机切换 Wi-Fi（连车机热点）时 Android 11 会关闭无线调试，Shizuku 随之退出且很难再打开。用 USB 调试激活，并保持开发者选项里「USB 调试」开启。
- **画面黑了别急着重启 Shizuku**：重启会让车机画面重建，采音也要重新走前台窗口流程；先导出日志。
- **日志轮转**：App 日志只保留约 1 万行，问题发生后尽快导出。
- **行尾与 BOM**：资源 xml 是 CRLF，`core.autocrlf=true`；`SettingsStore.kt` 原本带 UTF-8 BOM，编辑后可能被去掉，不影响编译。
- **Windows 沙箱**（AI 工具环境）：shell 有时无法在新目录写文件，用 write 工具或按提示提权。

## 四、全库扫描关键词（上游更新后补扫）

```
BLUETOOTH_CONNECT|BLUETOOTH_SCAN|BLUETOOTH_ADVERTISE|NEARBY_WIFI_DEVICES|POST_NOTIFICATIONS
FLAG_MUTABLE|ForegroundServiceStartNotAllowedException
setCommunicationDevice|clearCommunicationDevice|communicationDevice|availableCommunicationDevices
TelephonyCallback|registerTelephonyCallback
NetworkCallback\(|FLAG_INCLUDE_LOCATION_INFO|setIncludeOtherUidNetworks
isStaConcurrencyForLocalOnlyConnectionsSupported|currentSecurityType
startObservingDevicePresence|AssociationInfo|getMyAssociations
AttributionSource|setContext\(|createAttributionContext
setStartThresholdInFrames|setFrameRate\(|CallStyle|hasManageOngoingCallsPermission
createBlurEffect|asComposeRenderEffect|setForegroundServiceBehavior|LocationRequest|isMock\b|TYPE_BLE_|audioDeviceInfo
getParcelable\(.*::class|getParcelableExtra\(.*::class|PackageInfoFlags|ApplicationInfoFlags
removeFirst\(|removeLast\(|HexFormat|readAllBytes|\.toList\(\)   # 后两项只在 Java 源里有问题
```

另外检查新出现的 `checkSelfPermission(...BLUETOOTH_...)`、`launch(Manifest.permission.BLUETOOTH_CONNECT)`，统一改用 `AppPermissions` 的判断函数。CI 的 lintDebug（NewApi）会兜底大部分漏网。

## 五、实车验收清单

1. 首启权限页能走完（Android 11 申请定位，不申请附近设备）。
2. 蓝牙配对 → iAP2 RFCOMM 建立（日志 `IAP2`/`BT-ACCEPT`）→ 自动连上车机热点 → 车机出画面。
3. 自绘模式有声：`api30 shell foreground start=ok`、`legacy system mix active` 或 `split active`、`route=0x8000`、`codecInputNonzero` > 0。
4. 遮罩：`KEEP-AWAKE: 打开遮罩 reason=auto` → `遮罩已显示`；放置超过自动锁屏时间不出现 `locked=true`、不出现 `锁屏时暂停地图显示和触摸`；双击后 `遮罩已退出 reason=double_tap`；断开约 8s 后 `投屏结束：释放亮屏锁并退出遮罩`。
5. 降载：30 fps + 4 Mbps 重连后 `CARUI: requested=2736x800@30 … bitrate_kbps=4000 bitrate_cap_kbps=4000`，两路 `SPIKE … 编码器启动：…@30 4000kbps`；快速切页看 lat 的 p50/max（p90 是 2048 帧窗口，会粘住），音频发包稳定 46–48/s。
6. Shizuku 掉线时立刻抓：`adb logcat -b crash -d`、`adb logcat -d | findstr /i shizuku`。

## 六、遗留问题

- **Wi-Fi 绑定失败**：首测有多次 `会话异常: 已连接车机热点，但 Android 拒绝为 HyperCar 绑定此网络`，重试后才成功；上游已加入 `WifiBindRecovery` 退避重试与 VPN 冲突识别，待实车复测。
- **shell 命令输出格式**：`am stack list` 在 11 输出 `Stack id=`，`MediaTaskWindow.parseStacks` 只认 `RootTask id=`，媒体/微信/短视频投屏窗口可能失败；`wm set-ignore-orientation-request` 在 11 不存在；`dumpsys` 正则未核对。
- **隐藏 API 差异**（失败走已有降级）：`setDisplayImePolicy`（31+）；自绘 UI 仪表地图在上游已改为纯 EGL/GLES20 GPU 共享（`CodecSurfaceBridge`），不再依赖 `SurfaceControl$LayerCaptureArgs`（31+），Android 11 上有望直接出仪表地图（待实车验证；CarWith/CarLife+ 仪表地图仍依赖 `LayerCaptureArgs`）；虚拟屏 `OWN_DISPLAY_GROUP`/`ALWAYS_UNLOCKED` 在 11 上因 `TRUSTED` 被拒自动降级，`hasHomeDisplayIsolation` 为 false，沉浸式桌面会回退到带虚拟屏的桌面而非直绘。
- **通话音频**：PSTN 通话音频截取依赖 31+ 接口，11 不可用；SCO 路由读不到，用过一次 SCO 后 AirPlay 通话音频可能不再提供。
- **通话后媒体恢复**：`PlaybackMediaRecorder` 的替换录音没有走 `createAndStart`，11 上在后台可能创建失败（会记日志、保留旧录音）。
- **SpecifierPermissions**：API 31–32 只申请精确定位（应成对申请精确+粗略），11 不受影响。
