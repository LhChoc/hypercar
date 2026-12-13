package io.github.hypercar.carui

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import androidx.core.content.ContextCompat
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.SettingsStore
import java.lang.ref.WeakReference

/**
 * 自绘投屏期间的「亮屏保活 + 纯黑遮罩」。
 *
 * 为什么需要：Android 11 上地图虚拟屏只能是公开的非信任屏（ADD_TRUSTED_DISPLAY 被拒，
 * 没有 12+ 的 ALWAYS_UNLOCKED / 显示组隔离）。手机一锁屏，SystemUI 就在地图屏上放一层
 * KeyguardPresentation，地图 Activity 也随锁屏不可见；CarUiCaster 检测到 window=KEYGUARD
 * 后会暂停地图画面和触摸（防止锁屏界面投到车机上），车机地图卡片随之黑掉。
 * 所以只能让手机根本不进入锁屏：投屏期间持有亮屏锁，并用纯黑全屏遮罩代替息屏，
 * AMOLED 黑色像素不发光，耗电和烧屏都接近息屏。
 *
 * 与 Android 11 采音的关系：Api30ShellAudio 启动采音时会临时拉起 com.android.shell 的
 * HeapDumpActivity 取得前台身份，结束后 force-stop shell。遮罩只在 CarAudioCapture.start
 * 返回（采音已启动）之后才自动打开；遮罩被 HeapDumpActivity 临时盖住时也不会自行退出，
 * shell 被 force-stop 后遮罩回到前台。遮罩本身不启动、不重排任何其它任务。
 *
 * 所有状态只在主线程读写。
 */
object ProjectionKeepAwake {
    /** CarUiCaster 的恢复/重建编码器也会经过 stopLocked；宽限期内重新启动不打断遮罩和亮屏锁。 */
    private const val STOP_GRACE_MS = 8_000L
    /** 采音返回后稍等再盖遮罩，让 shell force-stop 后的任务切换先完成。 */
    private const val AUTO_OPEN_DELAY_MS = 1_500L
    private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var active = false
    private var autoOpenedThisSession = false
    private var screenLock: PowerManager.WakeLock? = null
    private var unlockReceiver: BroadcastReceiver? = null
    private var blackout: WeakReference<PhoneBlackoutActivity>? = null
    private val stopRunnable = Runnable { stopNow() }
    private val autoOpenRunnable = Runnable { autoOpen() }

    /** 自绘投屏已启动且采音启动调用已返回。可重复调用（复用会话时也会调用）。 */
    fun projectionStarted(context: Context) {
        val appContext = context.applicationContext
        main.post { startOnMain(appContext) }
    }

    /** 自绘投屏的编码器/首页已释放；宽限期后才真正结束保活。 */
    fun projectionStopped() {
        main.post {
            main.removeCallbacks(stopRunnable)
            if (active) main.postDelayed(stopRunnable, STOP_GRACE_MS)
        }
    }

    /** 设置页切换开关后立即生效。 */
    fun settingChanged(context: Context) {
        val appContext = context.applicationContext
        main.post {
            app = appContext
            if (!SettingsStore.projectionKeepAwake) {
                cancelAutoOpen()
                releaseScreenLock()
                finishBlackout("setting_off")
                log("关闭：释放亮屏锁并退出遮罩")
            } else if (active) {
                acquireScreenLock(appContext)
                log("开启：投屏进行中，已持有亮屏锁")
            }
        }
    }

    /** 手动或自动打开纯黑遮罩。返回是否已发出启动请求。 */
    fun openBlackout(context: Context, reason: String): Boolean {
        val appContext = context.applicationContext
        val intent = Intent(appContext, PhoneBlackoutActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        // 遮罩必须落在手机主屏，而不是车机首页所在的虚拟屏。
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
        return runCatching { appContext.startActivity(intent, options) }
            .onSuccess {
                log("打开遮罩 reason=$reason overlayPermission=${Settings.canDrawOverlays(appContext)}")
            }
            .onFailure { log("打开遮罩失败 reason=$reason ${it.javaClass.simpleName}: ${it.message}") }
            .isSuccess
    }

    internal fun attach(activity: PhoneBlackoutActivity) {
        blackout = WeakReference(activity)
    }

    internal fun detach(activity: PhoneBlackoutActivity) {
        if (blackout?.get() === activity) blackout = null
    }

    private fun startOnMain(context: Context) {
        app = context
        main.removeCallbacks(stopRunnable)
        val first = !active
        active = true
        if (!SettingsStore.projectionKeepAwake) {
            if (first) log("投屏开始；设置未开启，不保持亮屏")
            return
        }
        acquireScreenLock(context)
        if (!autoOpenedThisSession) {
            autoOpenedThisSession = true
            main.removeCallbacks(autoOpenRunnable)
            main.postDelayed(autoOpenRunnable, AUTO_OPEN_DELAY_MS)
        }
    }

    private fun autoOpen() {
        val context = app ?: return
        if (!active || !SettingsStore.projectionKeepAwake) return
        if (blackout?.get()?.isFinishing == false) return
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (power?.isInteractive != true || keyguard?.isKeyguardLocked == true) {
            // 会话在锁屏/息屏时建立：亮屏锁防不住已经发生的锁屏，等用户解锁一次后再盖遮罩。
            waitForUnlock(context)
            return
        }
        openBlackout(context, "auto")
    }

    private fun waitForUnlock(context: Context) {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                cancelUnlockWait()
                if (active && SettingsStore.projectionKeepAwake) {
                    main.removeCallbacks(autoOpenRunnable)
                    main.postDelayed(autoOpenRunnable, AUTO_OPEN_DELAY_MS)
                }
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        if (registered) {
            unlockReceiver = receiver
            log("手机处于锁屏/息屏，解锁后自动打开遮罩（锁屏期间车机地图会暂停）")
        }
    }

    private fun cancelUnlockWait() {
        val receiver = unlockReceiver ?: return
        unlockReceiver = null
        runCatching { app?.unregisterReceiver(receiver) }
    }

    private fun cancelAutoOpen() {
        main.removeCallbacks(autoOpenRunnable)
        cancelUnlockWait()
    }

    private fun stopNow() {
        if (!active) return
        active = false
        autoOpenedThisSession = false
        cancelAutoOpen()
        releaseScreenLock()
        finishBlackout("projection_stopped")
        log("投屏结束：释放亮屏锁并退出遮罩")
    }

    @Suppress("DEPRECATION")
    private fun acquireScreenLock(context: Context) {
        val lock = screenLock ?: runCatching {
            // SCREEN_DIM_WAKE_LOCK 已标记废弃但 Android 11 仍有效：屏幕超时后只变暗、不熄灭、不锁屏。
            // 遮罩在前台时由 FLAG_KEEP_SCREEN_ON 和最低亮度接管。
            context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "hypercar:projection-keep-awake")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull() ?: return
        screenLock = lock
        runCatching { lock.acquire(WAKE_LOCK_TIMEOUT_MS) }
            .onFailure { log("亮屏锁获取失败 ${it.message}") }
    }

    private fun releaseScreenLock() {
        val lock = screenLock ?: return
        screenLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    private fun finishBlackout(reason: String) {
        val activity = blackout?.get() ?: return
        blackout = null
        if (!activity.isFinishing) activity.finishBlackout(reason)
    }

    private fun log(message: String) = HyperCarRepo.log("KEEP-AWAKE: $message")
}
