package com.android.desktoplauncher

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputChannel
import android.view.InputEvent
import android.view.InputEventReceiver
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import com.android.quickstep.RecentsAnim
import com.android.quickstep.RecentsActivity

/**
 * The swipe-up gesture, done the way the stock launcher (TouchInteractionService + OtherActivityInputConsumer) does it:
 * one input monitor over the whole screen sees every touch; a touch that starts in the navigation-bar region (the region SystemUI
 * reports, which is the taskbar) and moves up starts the system's recents animation and pilfers the pointers, so the app below and
 * the taskbar get a cancel. The app is then lifted and follows the finger; letting go decides Home / Recents / back to the app
 * (the same decision as AbsSwipeUpHandler.calculateEndTarget).
 *
 * The taskbar's own gesture code (TaskbarView) stays off while this is running.
 */
object SwipeUp {
    private const val TAG = "DesktopQuickstep"
    @Volatile var running = false; private set
    @Volatile var status = "off"; private set

    private var monitor: Any? = null
    private var receiver: InputEventReceiver? = null
    private val main = Handler(Looper.getMainLooper())

    // one gesture
    private var cand = false          // the touch began where a gesture may begin
    private var started = false       // the system animation was asked for
    private var anim = false          // ...and it began
    private var x0 = 0f; private var y0 = 0f
    private var vt: VelocityTracker? = null
    private var ctxRef: Context? = null

    fun start(c: Context) {
        if (receiver != null) return
        val app = c.applicationContext
        ctxRef = app
        try {
            val im = app.getSystemService(InputManager::class.java)
            val m = im.javaClass.getMethod("monitorGestureInput", String::class.java, Int::class.javaPrimitiveType)
                .invoke(im, "swipe-up", 0) ?: run { status = "no monitor"; return }
            val ch = m.javaClass.getMethod("getInputChannel").invoke(m) as InputChannel
            monitor = m
            receiver = Recv(ch, Looper.getMainLooper())
            running = true
            status = "running"
            RecentsAnim.t("swipe-up monitor running")
        } catch (e: Throwable) {
            status = "failed: " + (e.cause ?: e).toString().take(120)
            RecentsAnim.t("swipe-up monitor failed: $status")
            Log.w(TAG, "swipe-up: $e")
            stop()
        }
    }

    fun stop() {
        running = false
        try { receiver?.dispose() } catch (_: Throwable) {}
        receiver = null
        try { monitor?.let { it.javaClass.getMethod("dispose").invoke(it) } } catch (_: Throwable) {}
        monitor = null
        vt?.recycle(); vt = null
        if (status == "running") status = "off"
    }

    private fun pilfer() {
        try { monitor?.let { it.javaClass.getMethod("pilferPointers").invoke(it) } } catch (t: Throwable) {
            RecentsAnim.t("pilfer failed: " + (t.cause ?: t))
        }
    }

    private class Recv(ch: InputChannel, looper: Looper) : InputEventReceiver(ch, looper) {
        override fun onInputEvent(event: InputEvent) {
            try { if (event is MotionEvent) handle(event) } catch (t: Throwable) { RecentsAnim.t("swipe-up error: $t") }
            finally { finishInputEvent(event, false) }
        }
    }

    private fun overRegion(c: Context, x: Float, y: Float): Boolean {
        val r = SysUi.navRegion
        if (r != null && !r.isEmpty) return r.contains(x.toInt(), y.toInt())
        val dm = c.resources.displayMetrics
        return y >= dm.heightPixels - 32 * dm.density     // no region from SystemUI yet: the bottom strip
    }

    private var pilfered = false
    private var reveal = false

    /**
     * Like the stock launcher: the touch is only taken when SystemUI says gestures are allowed (the navigation bar is visible, the notification
     * shade is closed, the phone is unlocked). With the bars hidden (fullscreen / video) the first swipe is left to the system, which shows the
     * bars; the second one reaches us and goes Home.
     * What the swipe then does (the taskbar comes, the app follows the finger, Home, Recents, the neighbour app) is the taskbar's own gesture
     * logic (TaskbarView); this object only hands it the touches.
     */
    private fun handle(e: MotionEvent) {
        val c = ctxRef ?: return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pilfered = false
                val km = c.getSystemService(android.app.KeyguardManager::class.java)
                cand = NavMode.gesture(c) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE &&
                    !RecentsAnim.active && overRegion(c, e.rawX, e.rawY) &&
                    (!SysUi.has(SysUiState.NAV_BAR_HIDDEN) || TaskbarCore.instance?.revealedByTouch() == true) &&
                    !SysUi.has(SysUiState.NOTIFICATION_PANEL_EXPANDED) &&
                    !(km?.isKeyguardLocked ?: false) && TaskbarCore.instance?.gestureBar() != null
                // full-screen app, bars hidden: a swipe up from the bottom edge brings the taskbar (the system brings its own bars)
                reveal = !cand && NavMode.gesture(c) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE &&
                    SysUi.has(SysUiState.NAV_BAR_HIDDEN) && !(km?.isKeyguardLocked ?: false) &&
                    e.rawY >= c.resources.displayMetrics.heightPixels - 40 * c.resources.displayMetrics.density
                if (reveal) { x0 = e.rawX; y0 = e.rawY }
                if (cand) TaskbarCore.instance?.gestureBar()?.feed(e)
            }
            MotionEvent.ACTION_MOVE -> {
                if (reveal) {
                    val up = y0 - e.rawY
                    if (up > ViewConfiguration.get(c).scaledTouchSlop * 1.5f && up > Math.abs(e.rawX - x0)) {
                        reveal = false
                        TaskbarCore.instance?.revealByTouch()
                    }
                    return
                }
                if (!cand) return
                val bar = TaskbarCore.instance?.gestureBar() ?: run { cand = false; return }
                bar.feed(e)
                // the bar decided this is a gesture: take the touch from the app (and from the system's own handling)
                if (!pilfered && bar.gestureActive()) { pilfered = true; pilfer() }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                reveal = false
                if (!cand) return
                cand = false
                TaskbarCore.instance?.gestureBar()?.feed(e)
            }
        }
    }
}
