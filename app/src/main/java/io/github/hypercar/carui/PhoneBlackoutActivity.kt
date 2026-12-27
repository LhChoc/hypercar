package io.github.hypercar.carui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.hypercar.R
import io.github.hypercar.session.HyperCarRepo

/**
 * 投屏时的手机纯黑遮罩（AMOLED 近似息屏）。见 [ProjectionKeepAwake]。
 *
 * - 全屏 #000000、系统栏隐藏、窗口亮度 0.01、保持亮屏：手机不会因超时熄屏锁屏，车机地图持续渲染。
 * - 防误触：只有双击才退出；单击和返回键只短暂显示提示。
 * - 不在 onPause/onStop 中退出：Android 11 采音恢复时 shell 的 HeapDumpActivity 会短暂盖在上面，
 *   shell 被 force-stop 后遮罩应回到前台。
 */
class PhoneBlackoutActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var hint: TextView
    private val hideHint = Runnable { hint.animate().alpha(0f).setDuration(600).start() }
    private var exitReason = "user_left"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            screenBrightness = MIN_BRIGHTNESS
            @Suppress("DEPRECATION")
            buttonBrightness = 0f
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.decorView.setBackgroundColor(Color.BLACK)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        hint = TextView(this).apply {
            text = getString(R.string.phone_blackout_exit_hint)
            setTextColor(HINT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
        }
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                showHint()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                finishBlackout("double_tap")
                return true
            }
        })
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(hint, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            setOnTouchListener { view, event ->
                val handled = gestures.onTouchEvent(event)
                if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                handled
            }
        }
        setContentView(root)
        ProjectionKeepAwake.attach(this)
        showHint()
        HyperCarRepo.log("KEEP-AWAKE: 遮罩已显示 brightness=$MIN_BRIGHTNESS")
    }

    override fun onResume() {
        super.onResume()
        ProjectionKeepAwake.attach(this)
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 防误触：返回键不退出，只提示双击退出。
        showHint()
    }

    override fun onDestroy() {
        main.removeCallbacks(hideHint)
        ProjectionKeepAwake.detach(this)
        HyperCarRepo.log("KEEP-AWAKE: 遮罩已退出 reason=$exitReason")
        super.onDestroy()
    }

    internal fun finishBlackout(reason: String) {
        exitReason = reason
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun showHint() {
        main.removeCallbacks(hideHint)
        hint.animate().cancel()
        hint.alpha = 1f
        // 每次出现换一个竖直位置，长期使用也不会在同一处留下残影。
        hint.translationY = ((System.nanoTime() / 1_000_000L) % 9 - 4) * 24f
        main.postDelayed(hideHint, HINT_VISIBLE_MS)
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private companion object {
        /** 0 会被部分 ROM 解释为「关闭背光」或「跟随系统」，0.01 是安全的最低亮度。 */
        const val MIN_BRIGHTNESS = 0.01f
        const val HINT_VISIBLE_MS = 3_000L
        val HINT_COLOR = Color.rgb(0x3A, 0x3A, 0x3A)
    }
}
