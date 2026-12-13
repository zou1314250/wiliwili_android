package blbl.cat3399.core.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import blbl.cat3399.R
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.theme.ThemePresets

open class BaseActivity : AppCompatActivity() {
    private var createdUiScaleFactor: Float? = null
    private var pendingUiScaleRecreate: Boolean = false
    protected var restoredState: Bundle? = null
        private set

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(UiDensity.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // wiliwili technical-validation build is landscape-only by design.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (shouldApplyThemePreset()) {
            ThemePresets.applyTo(this)
        }
        restoredState = sanitizeSavedInstanceState(savedInstanceState)
        super.onCreate(restoredState)
        createdUiScaleFactor = UiScale.factor(this)
    }

    /**
     * 鼠标右键等价于返回：车机 / 桌面模拟器接鼠标时不必再去够返回按钮。
     * 右键可能以 ACTION_BUTTON_PRESS 或 ACTION_DOWN 上报，两种都处理。
     */
    /**
     * 部分环境把鼠标按键派发到 touch 通道，这里一并拦一层。
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (handleSecondaryButton(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun handleSecondaryButton(ev: android.view.MotionEvent): Boolean {
        val action = ev.action and android.view.MotionEvent.ACTION_MASK
        val isSecondary = ev.buttonState and android.view.MotionEvent.BUTTON_SECONDARY != 0
        if (ev.buttonState != 0) {
            AppLog.d("MouseBtn", "touch action=$action buttonState=${ev.buttonState} src=${ev.source}")
        }
        if (isSecondary &&
            (action == android.view.MotionEvent.ACTION_BUTTON_PRESS || action == android.view.MotionEvent.ACTION_DOWN)
        ) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        return false
    }

    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        if (handleSecondaryButton(ev)) return true
        val action = ev.action and android.view.MotionEvent.ACTION_MASK
        val hasButton = ev.buttonState != 0
        if (hasButton) {
            AppLog.d("MouseBtn", "action=$action buttonState=${ev.buttonState} toolType=${ev.getToolType(0)}")
        }
        val isSecondary = ev.buttonState and android.view.MotionEvent.BUTTON_SECONDARY != 0
        if (isSecondary &&
            (action == android.view.MotionEvent.ACTION_BUTTON_PRESS || action == android.view.MotionEvent.ACTION_DOWN)
        ) {
            onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_A) {
                if (dispatchDpadCenterToFocused()) return true
            }
            val direction =
                when (event.keyCode) {
                    KeyEvent.KEYCODE_BUTTON_L1,
                    KeyEvent.KEYCODE_BUTTON_L2,
                    -> -1

                    KeyEvent.KEYCODE_BUTTON_R1,
                    KeyEvent.KEYCODE_BUTTON_R2,
                    -> 1

                    else -> 0
                }
            if (direction != 0 && switchVisibleTab(direction)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    protected fun switchVisibleTab(direction: Int): Boolean {
        val tabLayout = window?.decorView?.findFirstVisibleTabLayout() ?: return false
        return tabLayout.selectRelativeTab(direction)
    }

    protected fun dispatchDpadCenterToFocused(): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 0)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, 0)
        val handledDown = super.dispatchKeyEvent(down)
        val handledUp = super.dispatchKeyEvent(up)
        return handledDown || handledUp
    }

    override fun onResume() {
        super.onResume()
        maybeRecreateOnUiScaleChanged()
    }

    fun reapplyWindowDisplayPolicy() {
        WindowDisplayPolicy.reapply(this)
    }

    protected open fun shouldRecreateOnUiScaleChange(): Boolean = true

    protected open fun shouldApplyThemePreset(): Boolean = true

    private fun sanitizeSavedInstanceState(savedInstanceState: Bundle?): Bundle? {
        val state = savedInstanceState ?: return null
        state.classLoader = javaClass.classLoader
        return try {
            // Force unparcel up front so a bad saved state degrades to cold start instead of
            // crashing inside Activity/Fragment restoration.
            state.keySet()
            state
        } catch (t: Throwable) {
            if (!isBadSavedStateThrowable(t)) throw t
            AppLog.w("SavedState", "drop corrupted savedInstanceState for ${javaClass.simpleName}", t)
            null
        }
    }

    private fun isBadSavedStateThrowable(t: Throwable): Boolean {
        var current: Throwable? = t
        while (current != null) {
            when (current) {
                is BadParcelableException,
                is ClassNotFoundException,
                -> return true
            }
            if (current.message?.contains("ClassNotFoundException when unmarshalling") == true) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun maybeRecreateOnUiScaleChanged() {
        if (!shouldRecreateOnUiScaleChange()) return
        if (isFinishing || isDestroyed) return

        val created = createdUiScaleFactor ?: UiScale.factor(this).also { createdUiScaleFactor = it }
        val now = UiScale.factor(this)
        if (created == now) return

        if (pendingUiScaleRecreate) return
        pendingUiScaleRecreate = true
        createdUiScaleFactor = now

        // Post to avoid triggering recreate while subclasses are still running their own onResume logic.
        window?.decorView?.post {
            pendingUiScaleRecreate = false
            if (!shouldRecreateOnUiScaleChange()) return@post
            if (isFinishing || isDestroyed) return@post
            recreate()
        }
    }

    protected fun applyCloseTransitionNoAnim() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    /**
     * 详情页小窗进全屏的窗口过渡：播放器放大淡入、详情页退后变暗，模拟小窗展开。
     * 用窗口动画而非共享元素：小窗在 RecyclerView header 里会被回收/滚出屏幕，
     * 共享元素在自动全屏（prepare 阶段触发、header 未必已布局）时容易映射失败或闪烁；
     * 窗口动画不依赖视图位置，也不会延迟引擎移交，焦点与 Dpad 导航不受影响。
     * 调用方在 startActivity 前（API 34+）/后（旧版）各调一次本方法即可，内部按版本分发。
     */
    protected fun applyPlayerFullscreenOpenTransition() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_OPEN,
                R.anim.player_fullscreen_enter,
                R.anim.player_fullscreen_behind_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.player_fullscreen_enter, R.anim.player_fullscreen_behind_exit)
        }
    }

    /** 退出全屏回小窗的窗口过渡：播放器缩小淡出、详情页放大恢复，模拟收回小窗。finish 后调用。 */
    protected fun applyPlayerFullscreenCloseTransition() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(
                Activity.OVERRIDE_TRANSITION_CLOSE,
                R.anim.player_fullscreen_return_enter,
                R.anim.player_fullscreen_return_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.player_fullscreen_return_enter, R.anim.player_fullscreen_return_exit)
        }
    }
}
