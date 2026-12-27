package io.github.hypercar.spike

import android.app.Application
import android.app.Instrumentation
import android.content.Context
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
 * 2. **前台能力**：Android 11 对 RECORD_AUDIO 校验 uid 的「使用期间」前台能力，创建和开始录音
 *    时各查一次；shell 的 app_process 不在 AMS 进程表里，始终算后台。失败时短暂拉起 shell 自己的
 *    HeapDumpActivity 让 uid 2000 进入前台，在窗口内创建并开始录音后立即 force-stop com.android.shell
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
     * 运行一次「创建并开始录音」。12+ 只执行一次，异常原样抛出，与原逻辑相同。
     *
     * Android 11 上 RECORD_AUDIO 的 AppOps 检查在**创建**（checkOp）和**开始**（startOp）各做一次，
     * 两次都看 uid 是否在前台（实车日志：身份改对后创建即失败 "Cannot create AudioRecord"）。
     * 所以先直接试一次；失败则拉起 shell 前台窗口，在窗口内每 100ms 整体重试（每次重新创建），
     * 最后关闭窗口。[attempt] 失败时必须自行释放本次创建的录音。
     * uid 2000 属于服务 uid，录音开始后 AudioPolicy 不会因回到后台而静音。
     */
    fun <T> createAndStart(attempt: () -> T): T {
        val first = runCatching(attempt)
        if (first.isSuccess) {
            lastStartDetail = ""
            return first.getOrThrow()
        }
        if (!active) return first.getOrThrow()
        var lastError = first.exceptionOrNull()!!
        val launch = shell("am", "start", "-n", "com.android.shell/.HeapDumpActivity")
        var started = 0
        try {
            for (index in 1..15) {
                SystemClock.sleep(100)
                val result = runCatching(attempt)
                if (result.isSuccess) {
                    started = index
                    return result.getOrThrow()
                }
                lastError = result.exceptionOrNull()!!
            }
        } finally {
            val stop = shell("am", "force-stop", "com.android.shell")
            lastStartDetail = "api30 shell foreground start=${if (started > 0) "ok attempt=$started" else "failed"}; $launch; $stop"
            Log.i(TAG, "CARUI-AUDIO: $lastStartDetail")
        }
        throw IllegalStateException("${lastError.message} (api30: RECORD_AUDIO still denied inside shell foreground window; " +
            "$launch; phone must be unlocked with screen on)", lastError)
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
