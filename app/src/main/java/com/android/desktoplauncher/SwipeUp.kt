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

    private fun handle(e: MotionEvent) {
        val c = ctxRef ?: return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                started = false; anim = false
                vt?.recycle(); vt = null
                cand = NavMode.gesture(c) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE &&
                    !RecentsActivity.isShown() && !RecentsAnim.active && overRegion(c, e.rawX, e.rawY)
                if (cand) { x0 = e.rawX; y0 = e.rawY; vt = VelocityTracker.obtain().also { it.addMovement(e) } }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!cand) return
                vt?.addMovement(e)
                val dx = e.rawX - x0; val up = y0 - e.rawY
                if (!started) {
                    val slop = ViewConfiguration.get(c).scaledTouchSlop
                    if (up > slop && up > Math.abs(dx) * 1.2f) {
                        started = true
                        val dm = c.resources.displayMetrics
                        RecentsAnim.setThresholds(0f, 0f, Math.min(dm.widthPixels, dm.heightPixels) / 80f * 18f)
                        anim = RecentsAnim.begin(c, false, TaskbarCore.instance?.focused)
                        RecentsAnim.t("swipe-up: started, animation=$anim")
                        if (anim) pilfer()
                    } else if (Math.abs(dx) > slop * 3 && Math.abs(dx) > Math.abs(up)) {
                        cand = false          // a sideways swipe on the bar: the taskbar's own scrolling
                    }
                }
                if (started && anim) RecentsAnim.drag(dx, up)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val t = vt; vt = null
                if (!cand || !started) { t?.recycle(); cand = false; return }
                t?.addMovement(e)
                t?.computeCurrentVelocity(1000)
                val vx = t?.xVelocity ?: 0f
                val vyUp = -(t?.yVelocity ?: 0f)
                t?.recycle()
                val up = y0 - e.rawY
                val dx = e.rawX - x0
                val cancelled = e.actionMasked == MotionEvent.ACTION_CANCEL
                cand = false; started = false
                val dm = c.resources.displayMetrics
                val dragLen = dm.heightPixels * 0.35f                    // the distance the stock launcher counts as "all the way"
                val progress = up / dragLen
                val fling = vyUp > 500f * dm.density                      // 0.5 dp/ms, the stock fling speed
                if (!anim) {
                    // the system animation did not start: do what the buttons would
                    if (!cancelled && (fling || progress >= 0.3f)) TaskbarCore.instance?.global(GlobalAct.HOME)
                    return
                }
                when {
                    cancelled -> RecentsAnim.release(vx, false, true)
                    Math.abs(dx) > 56 * dm.density && !fling -> RecentsAnim.release(vx, false, false)   // the neighbour app (sideways)
                    fling -> RecentsAnim.goHome()                                                       // a flick up = Home
                    progress >= 0.7f -> RecentsAnim.release(vx, true, false)                            // far enough and slow = Recents
                    progress >= 0.15f -> RecentsAnim.release(vx, false, false)                          // not far: back to the app
                    else -> RecentsAnim.release(vx, false, true)
                }
            }
        }
    }
}
