package com.android.quickstep

import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.HardwareBuffer
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceControl
import android.view.animation.DecelerateInterpolator
import java.lang.reflect.Proxy
import com.android.desktoplauncher.RTask
import com.android.desktoplauncher.Recents

/**
 * The system's own recents animation, the way the stock Quickstep launcher opens Overview: ActivityTaskManager.startRecentsActivity
 * starts our Recents screen under the running app and hands us the app's surface (a "leash"). We move and shrink that surface with the
 * finger (gesture navigation) or by ourselves (the Recents button) until it sits where its card is, then tell the system we are done.
 *
 * Everything here is reached by reflection (hidden APIs) and written so that ANY failure ends in the plain Recents screen: if the
 * system does not answer in time, throws, or sends something unexpected, [giveUp] opens the old screen and, after two failures,
 * switches this whole path off until the launcher is restarted.
 */
object RecentsAnim {
    private const val TAG = "DesktopQuickstep"
    private const val DESC_RUNNER = "android.view.IRecentsAnimationRunner"
    private const val DESC_CONTROLLER = "android.view.IRecentsAnimationController"

    private val main = Handler(Looper.getMainLooper())

    @Volatile var disabled = false
    private var failures = 0
    private var disabledAt = 0L
    @Volatile private var homeModeVal = false
    val homeModeNow: Boolean get() = homeModeVal

    private val trace = java.util.ArrayDeque<String>()
    /** What happened in the last gestures (shown in the diagnostics): the first thing to look at when the app does not follow the finger. */
    fun t(s: String) { synchronized(trace) { trace.addLast(String.format("%tT.%<tL ", System.currentTimeMillis()) + s); while (trace.size > 14) trace.removeFirst() } }
    fun traceText(): String = synchronized(trace) { if (trace.isEmpty()) "nothing yet" else trace.joinToString("\n") }

    /** A recents animation is running (started, not yet finished). The Recents screen then lets this object reveal it. */
    @Volatile var active = false; private set

    private lateinit var app: Context
    private var dens = 3f
    private var controller: Any? = null
    private var leash: SurfaceControl? = null
    private var taskId = -1
    private var base = Rect()          // the app's window on the screen (usually the whole screen)
    @Volatile private var ready = false
    private var startedAt = 0L

    // what the finger / the code wants, applied as soon as the surface is there
    private var wantDx = 0f
    private var wantDy = 0f
    private var lifted = false         // the finger has been above 50 dp: from now on the app follows it, up and down
    private var decision = 0           // 0 undecided, 1 recents, 2 back to the app / switch
    private var autoOpen = false       // the button: no finger, go straight to the card
    private var animator: ValueAnimator? = null
    private var curX = 0f; private var curY = 0f; private var curS = 1f; private var curR = 0f
    private var curTint = 0f
    private var curD = 0f; private var curUp = 0f
    @Volatile private var aborted = false       // the finger flicked towards Home: this Recents animation must end on the Home screen
    @Volatile private var abortedAt = 0L

    /** True for a moment after a flick towards Home: a Recents screen that is only now being started by the system must not stay. */
    fun skipRecents(): Boolean = aborted && SystemClock.uptimeMillis() - abortedAt < 4000

    // the Home screen is under us (no app to lift): the newest recent app is shown as a page instead
    @Volatile private var homeMode = false
    private var peekF = 0f
    private var peekAnim: ValueAnimator? = null

    // sideways: the neighbour apps
    private var wantNeighbours = false
    private var focusPkg: String? = null
    private var nbOlder: RTask? = null; private var nbNewer: RTask? = null
    private var olderPic: Bitmap? = null; private var newerPic: Bitmap? = null
    private var strip: android.widget.FrameLayout? = null
    private var olderV: android.widget.ImageView? = null; private var newerV: android.widget.ImageView? = null
    private var sideRadius = 0f

    fun available(c: Context): Boolean =
        (!disabled || (SystemClock.uptimeMillis() - disabledAt > 30000).also { if (it) { disabled = false; failures = 0 } }) && android.os.Build.VERSION.SDK_INT >= 31 && com.android.desktoplauncher.Prefs.bool(c, com.android.desktoplauncher.Prefs.K_REAL_RECENTS, true)

    // ------------------------------------------------------------------ starting

    /**
     * Starts the system animation. Returns false when it could not be started (the caller then shows Recents the old way).
     * [auto]: the Recents button (no finger). [focusedPkg]: the app that is open now, to find its neighbours for the sideways swipe.
     */
    @Synchronized
    fun begin(c: Context, auto: Boolean, focusedPkg: String? = null): Boolean {
        RecentsHost.cleanStale()
        if (active || RecentsActivity.isShown()) { t("begin refused: active=$active shown=${RecentsActivity.isShown()}"); return false }
        if (!available(c)) { t("begin refused: not available (disabled=$disabled)"); return false }
        app = c.applicationContext
        dens = app.resources.displayMetrics.density
        reset()
        autoOpen = auto
        wantNeighbours = !auto
        focusPkg = focusedPkg
        sideRadius = 28f * dens
        startedAt = SystemClock.uptimeMillis()
        return try {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
            val m = atm.javaClass.methods.firstOrNull { it.name == "startRecentsActivity" && it.parameterTypes.size == 3 }
                ?: throw NoSuchMethodException("startRecentsActivity")
            val runnerType = m.parameterTypes[2]
            val binder = Runner()
            val runner = Proxy.newProxyInstance(runnerType.classLoader, arrayOf(runnerType)) { _, method, _ ->
                when (method.name) { "asBinder" -> binder; "toString" -> "RecentsAnimRunner"; "hashCode" -> 7; "equals" -> false; else -> null }
            }
            val intent = RecentsHost.homeIntent(app, true)   // the Home screen is the Overview: the system brings it up behind the app
            val second: Any? = if (m.parameterTypes[1] == java.lang.Long.TYPE) SystemClock.uptimeMillis() else null
            active = true
            RecentsHost.prepare()
            m.invoke(atm, intent, second, runner)
            t("begin: started")
            main.postDelayed(watchdog, 900)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "recents animation not started: " + (t.cause ?: t))
            t("begin failed: " + (t.cause ?: t))
            active = false; failed(); RecentsHost.blank(); false
        }
    }

    private val watchdog = Runnable { if (active && !ready) { Log.w(TAG, "recents animation: no answer from the system"); giveUp() } }

    private fun reset() {
        animator?.cancel(); animator = null; peekAnim?.cancel(); peekAnim = null
        controller = null; leash = null; taskId = -1; ready = false
        wantDx = 0f; wantDy = 0f; decision = 0; autoOpen = false; lifted = false
        pauseAnim?.cancel(); pauseAnim = null; pauseF = 0f
        curX = 0f; curY = 0f; curS = 1f; curR = 0f; curTint = 0f; curD = 0f; curUp = 0f
        homeMode = false; homeModeVal = false; peekF = 0f; aborted = false
        nbOlder = null; nbNewer = null; olderPic = null; newerPic = null
        removeStrip()
    }

    private fun failed() { failures++; if (failures >= 3) { disabled = true; disabledAt = SystemClock.uptimeMillis(); t("switched off for 30 s"); Log.w(TAG, "recents animation switched off") } }

    /** Anything went wrong: leave the system animation. A gesture that was only sideways just goes on without it; the rest shows the plain Recents screen. */
    private fun giveUp() {
        t("give up (aborted=$aborted ready=$ready)")
        if (aborted) { finishSystem(true); active = false; main.post { removeStrip(); RecentsActivity.revealDone(); RecentsActivity.hide(); startHome() }; return }
        failed()
        finishSystem(false)
        active = false
        val quiet = wantNeighbours && !autoOpen && wantDy < tintLen()
        main.post {
            removeStrip()
            if (quiet) { RecentsActivity.revealDone(); RecentsActivity.hide() }
            else { RecentsHost.blank(); RecentsActivity.show(app) }
        }
    }

    // ------------------------------------------------------------------ the system calls us

    private class Runner : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(DESC_RUNNER); return true }
            if (code > 3 || code < 1) return super.onTransact(code, data, reply, flags)
            try {
                data.enforceInterface(DESC_RUNNER)
                val start = data.dataPosition()
                val b = data.readStrongBinder()
                val isController = try { b != null && b.interfaceDescriptor == DESC_CONTROLLER } catch (_: Throwable) { false }
                if (isController) {
                    val targetCls = Class.forName("android.view.RemoteAnimationTarget")
                    val creator = targetCls.getField("CREATOR").get(null) as android.os.Parcelable.Creator<*>
                    @Suppress("UNCHECKED_CAST")
                    val apps = data.createTypedArray(creator as android.os.Parcelable.Creator<Any>)
                    onStart(b!!, apps ?: emptyArray())
                } else {
                    data.setDataPosition(start)
                    main.post { if (active && !ready) { Log.w(TAG, "recents animation cancelled by the system (code $code)"); giveUp() } }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "recents animation callback $code: $t")
                main.post { if (active) giveUp() }
            }
            return true
        }
    }

    private fun onStart(b: IBinder, apps: Array<Any>) {
        try {
            val ctl = Class.forName("android.view.IRecentsAnimationController\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)
            val dm = app.resources.displayMetrics
            if (!active) {   // nobody wants this animation any more: give the app straight back and take the Recents screen away
                finishCtl(ctl, false)
                main.post { active = false; removeStrip(); RecentsActivity.revealDone(); RecentsActivity.hide(); done() }
                return
            }
            if (apps.isEmpty()) {
                t("onStart: no app (Home screen)")
                // nothing to lift (the Home screen is under us). The button: Recents simply stays. A finger: we keep the system waiting and show the newest app as a page.
                if (autoOpen) {
                    synchronized(this) { controller = ctl; ready = true }
                    main.removeCallbacks(watchdog)
                    main.post { RecentsActivity.revealDone(); finishSystem(true); done() }
                    return
                }
                synchronized(this) {
                    controller = ctl; homeMode = true; homeModeVal = true
                    base = Rect(0, 0, dm.widthPixels, dm.heightPixels)
                    ready = true
                }
                main.removeCallbacks(watchdog)
                main.postDelayed(safety, 8000)
                main.post { afterReady() }
                return
            }
            t("onStart: ${apps.size} app(s)")
            val cls = apps.first().javaClass
            val t = apps.firstOrNull { (cls.getField("mode").get(it) as Int) == 1 } ?: apps[0]
            val lf = cls.getField("leash").get(t) as SurfaceControl
            val tid = cls.getField("taskId").get(t) as Int
            val bounds = try { (cls.getField("screenSpaceBounds").get(t) as Rect) } catch (_: Throwable) { (cls.getField("sourceContainerBounds").get(t) as Rect) }
            val pos = try { cls.getField("position").get(t) as Point } catch (_: Throwable) { Point(bounds.left, bounds.top) }
            synchronized(this) {
                controller = ctl; leash = lf; taskId = tid
                base = Rect(bounds); if (base.isEmpty) base = Rect(0, 0, dm.widthPixels, dm.heightPixels)
                curX = pos.x.toFloat(); curY = pos.y.toFloat(); curS = 1f
                ready = true
            }
            main.removeCallbacks(watchdog)
            main.postDelayed(safety, 8000)
            Thread { freshPicture(ctl, tid) }.start()
            main.post { afterReady() }
        } catch (t: Throwable) {
            Log.w(TAG, "recents animation start: $t")
            main.post { giveUp() }
        }
    }

    /** The app's picture as it is now (taken by the system for this animation), for the card that takes its place. */
    private fun freshPicture(ctl: Any, tid: Int) {
        try {
            val snap = ctl.javaClass.getMethod("screenshotTask", Int::class.javaPrimitiveType).invoke(ctl, tid) ?: return
            val hb = snap.javaClass.getMethod("getHardwareBuffer").invoke(snap) as? HardwareBuffer ?: return
            val cs = snap.javaClass.getMethod("getColorSpace").invoke(snap) as? ColorSpace
            val hw = Bitmap.wrapHardwareBuffer(hb, cs) ?: return
            val soft = hw.copy(Bitmap.Config.ARGB_8888, false); hw.recycle()
            if (soft != null) {
                val b = if (soft.width > 900) Bitmap.createScaledBitmap(soft, 900, (soft.height * 900f / soft.width).toInt().coerceAtLeast(1), true) else soft
                main.post { RecentsActivity.freshPicture(tid, b) }
            }
        } catch (t: Throwable) { Log.w(TAG, "screenshotTask: $t") }
    }

    private val safety = Runnable {
        if (active) {
            Log.w(TAG, "recents animation: not finished in time")
            finishSystem(false); active = false; removeStrip()
            RecentsActivity.revealDone(); RecentsActivity.hide()
        }
    }

    private fun afterReady() {
        if (!active) return
        if (decision == 3) { homeNow(); return }
        if (autoOpen) { applyAll(); openNow(); return }
        if (wantNeighbours) { buildStrip(); loadNeighbours() }
        applyAll()
        when (decision) {
            1 -> if (homeMode) openHome() else openNow()
            2 -> settle(0f, true)
        }
    }

    // ------------------------------------------------------------------ the neighbours (previous / next app)

    private fun loadNeighbours() {
        val pkg = focusPkg
        Thread {
            try {
                val list = Recents.load(app)
                val idx = if (homeMode || pkg == null) -1 else list.indexOfFirst { it.pkg == pkg }
                val older = list.getOrNull(idx + 1)
                val newer = if (!homeMode && idx - 1 >= 0) list[idx - 1] else null
                val op = older?.let { Recents.snapshot(it.id) }
                val np = newer?.let { Recents.snapshot(it.id) }
                main.post { if (active) { nbOlder = older; nbNewer = newer; olderPic = op; newerPic = np; applyPics(); if (ready && decision == 0) applyAll() } }
            } catch (t: Throwable) { Log.w(TAG, "neighbours: $t") }
        }.start()
    }

    private fun buildStrip() {
        if (strip != null) return
        try {
            val w = base.width(); val h = base.height()
            val outline = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, sideRadius) }
            }
            fun iv() = android.widget.ImageView(app).also {
                it.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                it.setBackgroundColor(0xFF000000.toInt()); it.visibility = android.view.View.INVISIBLE
                it.outlineProvider = outline; it.clipToOutline = true
            }
            val root = android.widget.FrameLayout(app)
            olderV = iv(); newerV = iv()
            root.addView(olderV, android.widget.FrameLayout.LayoutParams(w, h)); root.addView(newerV, android.widget.FrameLayout.LayoutParams(w, h))
            val lp = android.view.WindowManager.LayoutParams(-1, -1, 2038,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                android.graphics.PixelFormat.TRANSLUCENT)
            lp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            (app.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).addView(root, lp)
            strip = root
            applyPics()
        } catch (t: Throwable) { Log.w(TAG, "strip: $t"); strip = null; olderV = null; newerV = null }
    }

    private fun applyPics() {
        olderV?.let { v -> olderPic?.let { v.setImageBitmap(it) } ?: nbOlder?.let { v.setBackgroundColor(it.color) } }
        newerV?.let { v -> newerPic?.let { v.setImageBitmap(it) } ?: nbNewer?.let { v.setBackgroundColor(it.color) } }
    }

    private fun removeStrip() {
        val s = strip ?: return
        strip = null; olderV = null; newerV = null
        try { (app.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).removeViewImmediate(s) } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------------ moving the app's surface

    /**
     * The finger moved: [dx], [dy] are pixels from where it went down (dx > 0 = right, dy > 0 = up).
     * Under 50 dp the app stays; from 51 dp on it follows the finger (also back down). Sideways, the neighbour page comes in beside it.
     */
    fun drag(dx: Float, dy: Float) {
        wantDx = dx; wantDy = dy
        if (ready && active && decision == 0) applyAll()
    }

    // the stock launcher's transient-taskbar thresholds (px): the app stays until [appPx], then catches up with the finger by [catchPx]
    private var appPx = 0f; private var catchPx = 0f; private var tintPx = 0f
    fun setThresholds(app: Float, catch: Float, tint: Float) { appPx = app; catchPx = catch; tintPx = tint }
    private fun mapUp(dy: Float): Float {
        if (appPx <= 0f) return Math.max(0f, dy)
        if (dy < appPx) return 0f
        if (dy < catchPx) { val t = (dy - appPx) / (catchPx - appPx); return catchPx * (Math.cos((t + 1.0) * Math.PI) / 2.0 + 0.5).toFloat() }   // ACCELERATE_DECELERATE
        return dy
    }
    private fun tintLen() = if (tintPx > 0f) tintPx else 100f * dens

    // the finger paused above the threshold: the Overview is armed (the screen's colour is solid), moving on again takes it back
    private var pauseF = 0f
    private var pauseAnim: ValueAnimator? = null
    fun setPaused(p: Boolean) {
        pauseAnim?.cancel()
        pauseAnim = ValueAnimator.ofFloat(pauseF, if (p) 1f else 0f).also { a ->
            a.duration = 160
            a.addUpdateListener { pauseF = it.animatedValue as Float; if (ready && active && decision == 0) applyAll() }
            a.start()
        }
    }

    private fun applyAll() {
        val w = base.width().toFloat()
        val hasSide = if (wantDx > 0) nbOlder != null else (nbNewer != null && !homeMode)
        val d = if (hasSide || wantDx == 0f) wantDx else wantDx * 0.25f      // nothing on that side: the app only gives a little
        val up = if (!homeMode) mapUp(wantDy) else 0f
        val tint = Math.max(pauseF, ((if (homeMode) wantDy else up) / tintLen()).coerceIn(0f, 1f))
        if (homeMode) {
            val want = nbOlder != null && (wantDy >= tintLen() || pauseF > 0.5f)
            peekTo(if (want) 1f else 0f)
        }
        placeAt(d, up, hasSide, tint)
    }

    private fun peekTo(t: Float) {
        if (Math.abs(t - (peekAnim?.animatedValue as? Float ?: peekF)) < 0.01f && peekAnim?.isRunning == true) return
        if (peekAnim == null && peekF == t) return
        peekAnim?.cancel()
        val from = peekF
        peekAnim = ValueAnimator.ofFloat(from, t).also { a ->
            a.duration = 180; a.interpolator = DecelerateInterpolator(1.5f)
            a.addUpdateListener { peekF = it.animatedValue as Float; if (active && decision == 0) placeAt(curD, curUp, curD != 0f, curTint) }
            a.start()
        }
    }

    private fun placeAt(d: Float, up: Float, has: Boolean, tint: Float) {
        val w = base.width().toFloat(); val h = base.height().toFloat()
        curD = d; curUp = up; curTint = tint
        val p = (up / (h * 0.55f)).coerceIn(0f, 1f)
        val sUp = 1f - 0.42f * p
        val sSide = 1f - 0.08f * Math.min(1f, Math.abs(d) / (w * 0.5f))
        val s = sUp * sSide
        val r = sideRadius * Math.min(1f, up / (60f * dens) + Math.abs(d) / (w * 0.15f))
        val cx = base.left + w / 2f + d
        val cy = base.top + h / 2f - up * 0.62f
        if (!homeMode) set(cx - s * w / 2f, cy - s * h / 2f, s, r)
        val older = olderV; val newer = newerV
        if (older != null && newer != null) {
            val gap = w * 0.03f
            newer.visibility = android.view.View.INVISIBLE
            if (homeMode && peekF > 0f && nbOlder != null) {
                older.visibility = android.view.View.VISIBLE
                older.scaleX = 0.92f; older.scaleY = 0.92f; older.translationY = 0f
                older.translationX = -(w + gap) + peekF * (0.62f * w + gap)
            } else if (has && d > 0) {
                older.visibility = android.view.View.VISIBLE; older.scaleX = s; older.scaleY = s
                older.translationX = d - (w + gap); older.translationY = -up * 0.62f
            } else older.visibility = android.view.View.INVISIBLE
            if (!homeMode && has && d < 0) {
                newer.visibility = android.view.View.VISIBLE; newer.scaleX = s; newer.scaleY = s
                newer.translationX = d + (w + gap); newer.translationY = -up * 0.62f
            }
        }
        RecentsActivity.reveal(tint, 0f)
    }

    private var pend: FloatArray? = null
    private var frameCb = false
    private val frame = android.view.Choreographer.FrameCallback { frameCb = false; flush() }

    /** Like the stock launcher the surface is moved once per screen frame (the latest wanted place), not once per touch event. */
    private fun set(x: Float, y: Float, s: Float, radius: Float) {
        if (leash == null) return
        curX = x; curY = y; curS = s; curR = radius
        pend = floatArrayOf(x, y, s, radius)
        if (Looper.myLooper() == null) { flush(); return }
        if (!frameCb) { frameCb = true; android.view.Choreographer.getInstance().postFrameCallback(frame) }
    }

    private fun flush() {
        val l = leash ?: return
        val p = pend ?: return
        pend = null
        val x = p[0]; val y = p[1]; val s = p[2]; val radius = p[3]
        try {
            val tx = SurfaceControl.Transaction()
            tx.setPosition(l, x, y).setScale(l, s, s)
            try { tx.javaClass.getMethod("setCornerRadius", SurfaceControl::class.java, java.lang.Float.TYPE).invoke(tx, l, radius) } catch (_: Throwable) {}
            tx.apply(); tx.close()
        } catch (t: Throwable) { Log.w(TAG, "surface: $t") }
    }

    // ------------------------------------------------------------------ the finger lifts

    /**
     * [toRecents]: the finger was at 100 dp or more: the app becomes a card and Recents stays. Otherwise the neighbour app is brought if the page was
     * pulled far enough (or flicked: [vx] px/s), else everything goes back to the app. [cancelled]: the touch was cancelled.
     */
    fun release(vx: Float, toRecents: Boolean, cancelled: Boolean) {
        peekAnim?.cancel()
        if (!active) return
        if (!ready) { decision = if (toRecents && !cancelled) 1 else 2; return }
        if (toRecents && !cancelled) { decision = 1; if (homeMode) openHome() else openNow() } else settle(vx, cancelled)
    }

    /**
     * The finger flicked up: go Home the way the stock launcher does. The app shrinks away, the system is told the Recents screen stays on top
     * (finish(true)), then that screen is closed and the Home screen shows. Pressing the Home key during the animation would only cancel it and give the
     * app back, so nothing else must send Home.
     */
    fun goHome() {
        decision = 3; aborted = true; abortedAt = SystemClock.uptimeMillis()
        peekAnim?.cancel(); animator?.cancel()
        RecentsActivity.blank()
        // whatever the system does: shortly after, the Recents screen must be gone and Home must show
        main.postDelayed({ if (RecentsActivity.isShown() && skipRecents()) { RecentsActivity.revealDone(); RecentsActivity.hide(); startHome() } }, 1200)
        if (ready) homeNow()
        else main.postDelayed({ if (aborted && active && !ready) { active = false; RecentsActivity.revealDone(); RecentsActivity.hide(); startHome() } }, 1500)
    }

    private fun homeNow() {
        olderV?.visibility = android.view.View.INVISIBLE; newerV?.visibility = android.view.View.INVISIBLE
        fun end() {
            RecentsActivity.blank()
            finishSystem(true)
            RecentsActivity.revealDone(); RecentsActivity.hide()
            startHome()
            removeStrip(); done()
        }
        if (homeMode || leash == null) { end(); return }
        val fx = curX; val fy = curY; val fs = curS; val fr = curR
        val h = base.height().toFloat(); val w = base.width().toFloat()
        val ts = 0.55f
        val tx = base.left + w / 2f - ts * w / 2f; val ty = base.top + h * 0.12f
        animator = ValueAnimator.ofFloat(0f, 1f).also { a ->
            a.duration = 160; a.interpolator = android.view.animation.AccelerateInterpolator(1.2f)
            a.addUpdateListener {
                val f = it.animatedValue as Float
                set(fx + (tx - fx) * f, fy + (ty - fy) * f, fs + (ts - fs) * f, fr + (36f - fr) * f)
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { if (animation === animator) end() }
            })
            a.start()
        }
    }

    private fun startHome() {
        try { app.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Throwable) {}
    }

    /** The surface goes to the card (and the Recents screen fades in), then the system is told we are done and Recents stays. */
    private fun openNow() {
        val card = RecentsActivity.focusRect()
        if (card == null) { // the Recents screen is not laid out yet: ask again shortly (but not for ever)
            if (SystemClock.uptimeMillis() - startedAt < 1500) { main.postDelayed({ if (active && ready && (decision == 1 || autoOpen)) openNow() }, 40) } else giveUp()
            return
        }
        olderV?.visibility = android.view.View.INVISIBLE; newerV?.visibility = android.view.View.INVISIBLE
        val w = base.width().toFloat()
        val toS = card.width() / w
        val fx = curX; val fy = curY; val fs = curS; val fr = curR; val t0 = curTint
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).also { a ->
            a.duration = 280; a.interpolator = DecelerateInterpolator(1.5f)
            a.addUpdateListener {
                val f = it.animatedValue as Float
                set(fx + (card.left - fx) * f, fy + (card.top - fy) * f, fs + (toS - fs) * f, fr + (24f - fr) * f)
                RecentsActivity.reveal(t0 + (1f - t0) * f, f)
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animation !== animator) return
                    RecentsActivity.revealDone()
                    finishSystem(true)
                    removeStrip()
                    done()
                }
            })
            a.start()
        }
    }

    /** Home screen: the newest app's page rises into its card and Recents stays. */
    private fun openHome() {
        val v = olderV; val card = RecentsActivity.focusRect()
        if (v == null || nbOlder == null || strip == null || v.visibility != android.view.View.VISIBLE) {
            RecentsActivity.revealDone(); finishSystem(true); removeStrip(); done(); return
        }
        if (card == null) {
            if (SystemClock.uptimeMillis() - startedAt < 1500) main.postDelayed({ if (active && ready && decision == 1) openHome() }, 40) else giveUp()
            return
        }
        val w = base.width().toFloat(); val h = base.height().toFloat()
        val c0x = w / 2f + v.translationX; val c0y = h / 2f + v.translationY; val s0 = v.scaleX
        val c1x = card.centerX(); val c1y = card.centerY(); val s1 = card.width() / w
        val t0 = curTint
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).also { a ->
            a.duration = 280; a.interpolator = DecelerateInterpolator(1.5f)
            a.addUpdateListener {
                val f = it.animatedValue as Float
                val s = s0 + (s1 - s0) * f
                v.scaleX = s; v.scaleY = s
                v.translationX = (c0x + (c1x - c0x) * f) - w / 2f; v.translationY = (c0y + (c1y - c0y) * f) - h / 2f
                RecentsActivity.reveal(t0 + (1f - t0) * f, f)
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animation !== animator) return
                    RecentsActivity.revealDone()
                    finishSystem(true)
                    removeStrip()
                    done()
                }
            })
            a.start()
        }
    }

    /** Back to the app, or on to the neighbour app when it was pulled far enough (or flicked); then the system gets the app back. */
    private fun settle(vx: Float, cancelled: Boolean) {
        val w = base.width().toFloat()
        val d0 = curD; val up0 = curUp; val t0 = curTint
        val sign = if (d0 > 0) 1f else -1f
        val task = if (d0 > 0) nbOlder else if (!homeMode) nbNewer else null
        val fast = Math.abs(vx) > 700f * dens && (vx > 0) == (d0 > 0)
        val commit = !cancelled && task != null && strip != null && (Math.abs(d0) > w * 0.35f || fast) && curUp < tintLen()
        decision = if (commit) 1 else 2
        val gap = w * 0.03f
        val peek0 = peekF
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).also { a ->
            a.duration = if (commit) 230 else 200; a.interpolator = DecelerateInterpolator(1.5f)
            a.addUpdateListener {
                val f = it.animatedValue as Float
                peekF = peek0 * (1f - f)
                if (commit) placeAt(d0 + (sign * (w + gap) - d0) * f, up0 * (1f - f), true, t0 * (1f - f))
                else placeAt(d0 * (1f - f), up0 * (1f - f), task != null && d0 != 0f, t0 * (1f - f))
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animation !== animator) return
                    // with the neighbour's picture covering the screen, the task itself is brought and the picture goes a moment later
                    finishSystem(false)
                    RecentsActivity.hide()
                    if (commit) { try { Recents.open(app, task!!) } catch (_: Throwable) {}; main.postDelayed({ removeStrip() }, 500) } else removeStrip()
                    done()
                }
            })
            a.start()
        }
    }

    private fun done() { main.removeCallbacks(safety); main.removeCallbacks(watchdog); active = false; failures = 0 }

    /** IRecentsAnimationController.finish(moveHomeToTop, sendUserLeaveHint): true = the Recents screen stays on top, false = the app comes back. */
    private fun finishSystem(toRecents: Boolean) {
        val ctl = controller ?: return
        controller = null
        finishCtl(ctl, toRecents)
    }

    private fun finishCtl(ctl: Any, toRecents: Boolean) {
        flush()
        try {
            val m2 = ctl.javaClass.methods.firstOrNull { it.name == "finish" && it.parameterTypes.size == 2 }
            if (m2 != null) m2.invoke(ctl, toRecents, false)
            else ctl.javaClass.getMethod("finish", java.lang.Boolean.TYPE).invoke(ctl, toRecents)
        } catch (t: Throwable) { Log.w(TAG, "finish: $t") }
    }
}
