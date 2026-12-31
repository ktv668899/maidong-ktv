package com.local.ktv

import android.content.Context
import android.content.res.Configuration
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * 触摸交互支持（触屏设备 / 触摸一体机 / 平板）。
 *
 * 应用原先以电视遥控器（方向键 + 确认键）为唯一输入方式：可交互 View 靠「焦点 + 确认键」
 * 触发点击，全屏播放页靠方向键显隐控制层。触屏设备没有方向键，因此这里补齐触摸输入
 * 所需的公共能力，供 Activity / Adapter / 自绘控件共用：
 *
 * 1. [isTouchDevice] / [isTouchMode]：判断设备是否带触摸屏、当前是否处于触摸模式，
 *    界面据此在触摸时跳过「抢焦点 / 画焦点环」这类只对遥控器有意义的动作；
 * 2. [movedBeyondSlop] / [isHorizontalDrag] / [isDoubleTap]：基于系统
 *    [ViewConfiguration] 阈值的点按 / 拖动 / 双击判断，让自定义手势与系统滚动阈值保持一致；
 * 3. [installPressScale]：统一的按下缩放反馈（按下略缩、抬起回弹），返回 false 不拦截事件，
 *    后续的 click / 长按 / 列表滚动仍按系统默认流程走。
 */
object TouchSupport {

    /** 双击判定的时间窗口（ms），与系统 ViewConfiguration.getDoubleTapTimeout 一致。 */
    const val DOUBLE_TAP_TIMEOUT_MS = 300L

    /** 设备配置里是否声明了触摸屏（纯遥控器电视盒子返回 false）。 */
    fun isTouchDevice(context: Context): Boolean {
        val touchscreen = context.resources.configuration.touchscreen
        return touchscreen != Configuration.TOUCHSCREEN_NOTOUCH
    }

    /** 当前窗口是否处于触摸模式（最近一次交互来自触摸）。 */
    fun isTouchMode(view: View?): Boolean = view?.isInTouchMode == true

    /** 系统触摸滑动阈值（px）：超过它才算拖动，否则算点按。 */
    fun touchSlop(context: Context): Int = ViewConfiguration.get(context).scaledTouchSlop

    /** 手指位移是否已超过系统滑动阈值（超过就不应当再当成一次点按）。 */
    fun movedBeyondSlop(context: Context, downX: Float, downY: Float, x: Float, y: Float): Boolean {
        val slop = touchSlop(context)
        return abs(x - downX) > slop || abs(y - downY) > slop
    }

    /** 是否为横向拖动：水平位移超过阈值，且明显大于垂直位移（避免斜滑误判）。 */
    fun isHorizontalDrag(context: Context, dx: Float, dy: Float): Boolean {
        val slop = touchSlop(context)
        return abs(dx) > slop && abs(dx) > abs(dy)
    }

    /** 两次点按是否构成双击（时间窗口 + 位置容差，容差取 2 倍滑动阈值）。 */
    fun isDoubleTap(
        context: Context,
        firstAt: Long,
        firstX: Float,
        firstY: Float,
        at: Long,
        x: Float,
        y: Float,
    ): Boolean {
        if (firstAt <= 0L) return false
        if (at - firstAt > DOUBLE_TAP_TIMEOUT_MS) return false
        val tolerance = touchSlop(context) * 2f
        return abs(x - firstX) <= tolerance && abs(y - firstY) <= tolerance
    }

    /**
     * 统一的按下缩放反馈：按下缩小到 [pressedScale] 并略降透明度，抬起/取消回弹。
     * 监听器返回 false，不拦截事件 —— 点击、长按、列表滑动仍由系统默认流程处理。
     */
    fun installPressScale(
        view: View,
        pressedScale: Float = 0.96f,
        pressedAlpha: Float = 0.84f,
    ) {
        view.setOnTouchListener { target, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    target.animate()
                        .scaleX(pressedScale).scaleY(pressedScale).alpha(pressedAlpha)
                        .setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    target.animate()
                        .scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(120L).start()
            }
            false
        }
    }
}
