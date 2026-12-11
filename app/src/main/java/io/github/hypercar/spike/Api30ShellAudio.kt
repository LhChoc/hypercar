package io.github.hypercar.spike

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.media.AudioRecord
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * Android 11（API 30）上 shell UserService 建录音的两处兼容。12+ 全部直通，不改变原有行为。
 *
 * 1. **录音身份**：API 30 没有 `AudioRecord.Builder.setContext`，`AudioRecord` 构造器（含
 *    `AudioPolicy.createAudioRecordSink`）用 `ActivityThread.currentOpPackageName()` 作为
 *    AppOps 包名，也就是 `mInitialApplication.getOpPackageName()`。Shizuku UserService 跑在
 *    `ActivityThread.systemMain()` 之后，这里是 `android`，与 uid 2000 不符，
 *    `startOp(RECORD_AUDIO)` 被拒，`startRecording()` 后状态停在 STOPPED（日志 "not recording"）。
 *    建录音期间临时把 `mInitialApplication` 换成 opPackageName=com.android.shell 的 Application。
 *
 * 2. **前台能力**：Android 11 对 RECORD_AUDIO 校验 uid 的「使用期间」前台能力；shell 的
 *    app_process 不在 AMS 进程表里，始终算后台。启动失败时短暂拉起 shell 自己的
 *    HeapDumpActivity 让 uid 2000 进入前台，开始录音后立即 force-stop com.android.shell
 *    （只结束 shell 包里由 AMS 管理的进程，Shizuku 服务进程不受影响）。与 scrcpy 在 Android 11
 *    上的做法一致；要求手机已解锁亮屏，期间手机屏幕会短暂闪一下。
 */
internal object Api30ShellAudio {
    private const val TAG = "HyperCar"
    private val identityLock = Any()
    @Volatile private var shellApplication: Application? = null

    val active: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S

    /** 最近一次借前台窗口启动录音的说明，拼进采集状态供 App 侧诊断日志读取；直接成功时为空。 */
    @Volatile var lastStartDetail: String = ""
        private set

    /** 在 com.android.shell 的 AppOps 身份下创建 AudioRecord；12+ 直接执行。 */
    fun <T> withShellOpPackage(context: Context, create: () -> T): T {
        if (!active) return create()
        synchronized(identityLock) {
            val swap = runCatching {
                val activityThread = Class.forName("android.app.ActivityThread")
                val thread = activityThread.getMethod("currentActivityThread").invoke(null)
                    ?: error("no current ActivityThread")
                val field = activityThread.getDeclaredField("mInitialApplication").apply { isAccessible = true }
                val app = shellApplication
                    ?: Instrumentation.newApplication(Application::class.java, PlaybackAudioContext(context))
                        .also { shellApplication = it }
                val previous = field.get(thread)
                field.set(thread, app)
                Triple(thread, field, previous)
            }.onFailure {
                Log.w(TAG, "CARUI-AUDIO: api30 shell op package unavailable: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
            try {
                return create()
            } finally {
                swap?.let { (thread, field, previous) -> runCatching { field.set(thread, previous) } }
            }
        }
    }

    /**
     * 让所有 [records] 进入录音状态。返回 null 表示成功，否则返回失败说明。
     * 12+ 只调用一次 startRecording，与原逻辑相同。
     */
    fun startRecording(records: List<AudioRecord>): String? {
        if (startAll(records)) {
            lastStartDetail = ""
            return null
        }
        if (!active) return "not recording"
        val launch = shell("am", "start", "-n", "com.android.shell/.HeapDumpActivity")
        var started = 0
        try {
            for (attempt in 1..15) {
                SystemClock.sleep(100)
                if (startAll(records)) {
                    started = attempt
                    break
                }
            }
        } finally {
            val stop = shell("am", "force-stop", "com.android.shell")
            lastStartDetail = "api30 shell foreground start=${if (started > 0) "ok attempt=$started" else "failed"}; $launch; $stop"
            Log.i(TAG, "CARUI-AUDIO: $lastStartDetail")
        }
        if (started > 0) return null
        return "not recording (api30: RECORD_AUDIO app-op still denied after shell foreground window; $launch; " +
            "phone must be unlocked with screen on)"
    }

    private fun startAll(records: List<AudioRecord>): Boolean = records.all { record ->
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) runCatching { record.startRecording() }
        record.recordingState == AudioRecord.RECORDSTATE_RECORDING
    }

    private fun shell(vararg command: String): String = runCatching {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val finished = process.waitFor(5, TimeUnit.SECONDS)
        if (!finished) {
            process.destroy()
            return@runCatching "${command.joinToString(" ")} timeout"
        }
        val output = process.inputStream.bufferedReader().readText().trim().replace('\n', ' ').take(160)
        "${command.joinToString(" ")} exit=${process.exitValue()}${if (output.isEmpty()) "" else " $output"}"
    }.getOrElse { "${command.joinToString(" ")} failed: ${it.message}" }
}
