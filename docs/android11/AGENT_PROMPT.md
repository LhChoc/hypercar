# 新对话用的任务说明（直接复制下面整段）

---

请在当前仓库（HyperCar，上游 https://github.com/fw867/hypercar ，我的 fork 就是 `origin` remote）上重新完成 Android 11（API 30）移植。目标设备：一加 7 Pro（arm64-v8a，氢 OS Android 11），宝马 ID8.5 无线 CarPlay，自绘车机界面模式。

**先完整阅读**：`AGENTS.md`，以及 `android11` 分支里的 `docs/android11/README.md`（之前的全部结论、改动清单、坑和验收清单）和 `docs/android11/patches/`。如果当前分支没有这些文件，用 `git show origin/android11:docs/android11/README.md` 读取，补丁用 `git show origin/android11:docs/android11/patches/<文件名>` 读取。

**步骤**：
1. 确认 `upstream` remote（没有就 `git remote add upstream https://github.com/fw867/hypercar.git`）并 fetch。基于 `upstream/main` 建分支 `android11-next`，先把 `docs/android11` 从 `origin/android11` 拷过来（`git checkout origin/android11 -- docs/android11`）。
2. 依次 `git am -3 --whitespace=nowarn docs/android11/patches/*.patch`。冲突时按 README「二、改动清单」理解每处改动的意图，在上游新代码上等价实现，不要简单丢弃任何一方。
3. 按 README「四、全库扫描关键词」扫描 `app/src/main/` 中上游新增的 API 31+ 权限与接口，全部加 `Build.VERSION.SDK_INT` 分支；蓝牙/附近设备权限判断统一用 `AppPermissions` 的函数。
4. 必须保持完整可用：Android 11 采音（`spike/Api30ShellAudio.kt`、`ShellPlaybackAudio.kt`、`SplitPlaybackAudio.kt`、`PlaybackRouteLease.kt`）和亮屏遮罩（`carui/ProjectionKeepAwake.kt`、`PhoneBlackoutActivity.kt`，遮罩必须在 `CarAudioCapture.start` 返回之后才自动打开）。Android 12+ 的行为不能改变。
5. 保留 `.github/workflows/android11-debug.yml`（push android11 / 手动触发；Rust 只编 arm64-v8a，`--platform 30`；assembleDebug + lintDebug NewApi；upload-artifact@v4 上传 debug APK）。
6. 不要改 rust-core/ 的协议逻辑；本机不跑 gradle/cargo；不改 version.properties；未经我明确同意不要 commit/push。
7. 更新 `docs/android11/README.md`（新基线提交号、新增改动、新坑），完成后列出改动文件清单和需要实车关注的兼容点。我确认后再提交，然后运行 `docs/android11/export-patches.ps1` 重新导出补丁，推送到 `android11` 分支走 CI。

---
