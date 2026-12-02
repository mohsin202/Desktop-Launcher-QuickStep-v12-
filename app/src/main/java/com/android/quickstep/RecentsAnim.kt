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

    /** A recents animation is running (started, not yet finished). The Recents screen then lets this object reveal it. */
    @Volatile var active = false; private set

    private lateinit var app: Context
    private var controller: Any? = null
    private var leash: SurfaceControl? = null
    private var taskId = -1
    private var base = Rect()          // the app's window on the screen (usually the whole screen)
    private var ready = false
    private var startedAt = 0L

    // what the finger / the code wants, applied as soon as the surface is there
    private var wantDx = 0f
    private var wantDy = 0f
    private var decision = 0           // 0 undecided, 1 recents, 2 back to the app
    private var autoOpen = false       // the button: no finger, go straight to the card
    private var animator: ValueAnimator? = null
    private var curX = 0f; private var curY = 0f; private var curS = 1f; private var curR = 0f

    // ------------------------------------------------------------------ sideways: the previous / next app

    private var sideMode = false
    private var nbOlder: RTask? = null; private var nbNewer: RTask? = null
    private var olderPic: Bitmap? = null; private var newerPic: Bitmap? = null
    private var strip: android.widget.FrameLayout? = null
    private var olderV: android.widget.ImageView? = null; private var newerV: android.widget.ImageView? = null
    private var sideDx = 0f
    private var sideRadius = 0f

    /** The finger started moving along the handle: the app follows it sideways and the neighbour app comes in beside it. */
    fun beginSide(c: Context, focusedPkg: String?): Boolean {
        if (!begin(c, false)) return false
        sideMode = true
        Thread {
            try {
                val list = Recents.load(app)
                val idx = if (focusedPkg == null) -1 else list.indexOfFirst { it.pkg == focusedPkg }
                val older = list.getOrNull(idx + 1)
                val newer = if (idx - 1 >= 0) list[idx - 1] else null
                val op = older?.let { Recents.snapshot(it.id) }
                val np = newer?.let { Recents.snapshot(it.id) }
                main.post { if (active && sideMode) { nbOlder = older; nbNewer = newer; olderPic = op; newerPic = np; applyPics(); if (ready) applySide() } }
            } catch (t: Throwable) { Log.w(TAG, "neighbours: $t") }
        }.start()
        return true
    }

    private fun buildStrip() {
        if (strip != null) return
        try {
            val w = base.width(); val h = base.height()
            val dm = app.resources.displayMetrics
            sideRadius = 28f * dm.density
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

    /** The finger moved [dx] pixels along the handle (> 0 = right: the previous app comes from the left). */
    fun sideDrag(dx: Float) {
        wantDx = dx
        if (ready && active && decision == 0) applySide()
    }

    private fun applySide() {
        val w = base.width().toFloat()
        val has = if (wantDx > 0) nbOlder != null else nbNewer != null
        val d = if (has || wantDx == 0f) wantDx else wantDx * 0.25f      // nothing on that side: the app only gives a little
        val s = 1f - 0.08f * Math.min(1f, Math.abs(d) / (w * 0.5f))
        placeSide(d, s, has)
    }

    private fun placeSide(d: Float, s: Float, has: Boolean) {
        val w = base.width().toFloat(); val h = base.height().toFloat()
        sideDx = d
        val r = sideRadius * Math.min(1f, Math.abs(d) / (w * 0.15f))
        val cx = base.left + w / 2f + d; val cy = base.top + h / 2f
        set(cx - s * w / 2f, cy - s * h / 2f, s, r)
        val older = olderV; val newer = newerV
        if (older == null || newer == null) return
        older.visibility = if (has && d > 0) android.view.View.VISIBLE else android.view.View.INVISIBLE
        newer.visibility = if (has && d < 0) android.view.View.VISIBLE else android.view.View.INVISIBLE
        val gap = w * 0.03f
        val v = if (d > 0) older else newer
        val sign = if (d > 0) 1f else -1f
        v.scaleX = s; v.scaleY = s
        v.translationX = d - sign * (w + gap)
    }

    /** Finger lifted: [vx] is its sideways speed in px/s. The neighbour app is shown if it was pulled far enough or flicked. */
    fun sideEnd(vx: Float, cancelled: Boolean) {
        if (!ready || !active) { decision = 2; return }
        val w = base.width().toFloat()
        val d0 = sideDx
        val sign = if (d0 > 0) 1f else -1f
        val task = if (d0 > 0) nbOlder else nbNewer
        val fast = Math.abs(vx) > 700f * app.resources.displayMetrics.density && (vx > 0) == (d0 > 0)
        val commit = !cancelled && task != null && strip != null && (Math.abs(d0) > w * 0.35f || fast)
        decision = if (commit) 1 else 2
        val s0 = 1f - 0.08f * Math.min(1f, Math.abs(d0) / (w * 0.5f))
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).also { a ->
            a.duration = if (commit) 230 else 200; a.interpolator = DecelerateInterpolator(1.5f)
            val gap = w * 0.03f
            a.addUpdateListener {
                val f = it.animatedValue as Float
                if (commit) placeSide(d0 + (sign * (w + gap) - d0) * f, s0 + (1f - s0) * f, true)
                else placeSide(d0 * (1f - f), s0 + (1f - s0) * f, task != null)
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animation !== animator) return
                    if (commit) {
                        // the neighbour's picture now covers the screen: bring the task itself, then take the picture away
                        finishSystem(false)
                        RecentsActivity.hide()
                        try { Recents.open(app, task!!) } catch (_: Throwable) {}
                        done(); sideMode = false
                        main.postDelayed({ removeStrip() }, 500)
                    } else {
                        finishSystem(false)
                        RecentsActivity.hide()
                        done(); sideMode = false
                        removeStrip()
                    }
                }
            })
            a.start()
        }
    }

    fun available(c: Context): Boolean =
        !disabled && android.os.Build.VERSION.SDK_INT >= 31 && com.android.desktoplauncher.Prefs.bool(c, com.android.desktoplauncher.Prefs.K_REAL_RECENTS, true)

    // ------------------------------------------------------------------ starting

    /** Starts the system animation. Returns false when it could not be started (the caller then shows Recents the old way). */
    @Synchronized
    fun begin(c: Context, auto: Boolean): Boolean {
        if (active || RecentsActivity.isShown()) return false
        if (!available(c)) return false
        app = c.applicationContext
        reset()
        autoOpen = auto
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
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_DEFAULT)
                .setComponent(ComponentName(app, "com.android.quickstep.RecentsActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val second: Any? = if (m.parameterTypes[1] == java.lang.Long.TYPE) SystemClock.uptimeMillis() else null
            active = true
            m.invoke(atm, intent, second, runner)
            main.postDelayed(watchdog, 900)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "recents animation not started: " + (t.cause ?: t))
            active = false; failed(); false
        }
    }

    private val watchdog = Runnable { if (active && !ready) { Log.w(TAG, "recents animation: no answer from the system"); giveUp() } }

    private fun reset() {
        animator?.cancel(); animator = null
        controller = null; leash = null; taskId = -1; ready = false
        wantDx = 0f; wantDy = 0f; decision = 0; autoOpen = false
        sideMode = false; nbOlder = null; nbNewer = null; olderPic = null; newerPic = null; sideDx = 0f
        removeStrip()
        curX = 0f; curY = 0f; curS = 1f; curR = 0f
    }

    private fun failed() { failures++; if (failures >= 2) { disabled = true; Log.w(TAG, "recents animation switched off") } }

    /** Anything went wrong: leave the system animation and show the plain Recents screen. */
    private fun giveUp() {
        failed()
        finishSystem(false)
        active = false
        if (sideMode) { sideMode = false; main.post { removeStrip(); RecentsActivity.revealDone(); RecentsActivity.hide() }; return }
        main.post { if (!RecentsActivity.isShown()) RecentsActivity.show(app) else RecentsActivity.revealDone() }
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
            if (apps.isEmpty()) {   // nothing to lift (the Home screen is under us): the system gets told we are done and Recents simply stays
                synchronized(this) { controller = ctl; ready = true }
                main.removeCallbacks(watchdog)
                main.post { RecentsActivity.revealDone(); finishSystem(true); done() }
                return
            }
            val cls = apps.first().javaClass
            val t = apps.firstOrNull { (cls.getField("mode").get(it) as Int) == 1 } ?: apps[0]
            val lf = cls.getField("leash").get(t) as SurfaceControl
            val tid = cls.getField("taskId").get(t) as Int
            val bounds = try { (cls.getField("screenSpaceBounds").get(t) as Rect) } catch (_: Throwable) { (cls.getField("sourceContainerBounds").get(t) as Rect) }
            val pos = try { cls.getField("position").get(t) as Point } catch (_: Throwable) { Point(bounds.left, bounds.top) }
            synchronized(this) {
                controller = ctl; leash = lf; taskId = tid
                base = Rect(bounds); if (base.isEmpty) base = Rect(0, 0, app.resources.displayMetrics.widthPixels, app.resources.displayMetrics.heightPixels)
                curX = pos.x.toFloat(); curY = pos.y.toFloat(); curS = 1f
                ready = true
            }
            main.removeCallbacks(watchdog)
            main.postDelayed(safety, 6000)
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

    private val safety = Runnable { if (active) { Log.w(TAG, "recents animation: not finished in time"); finishSystem(false); active = false; if (sideMode) { sideMode = false; removeStrip(); RecentsActivity.hide() }; RecentsActivity.revealDone() } }

    // ------------------------------------------------------------------ moving the app's surface

    private fun afterReady() {
        if (!active) return
        if (sideMode) { buildStrip(); applySide(); if (decision == 2) backNow(false); return }
        applyDrag()
        if (autoOpen) openNow()
        else if (decision == 1) openNow()
        else if (decision == 2) backNow(false)
    }

    /** The finger moved: [dx], [dy] are pixels from where it went down (dy > 0 = up). */
    fun drag(dx: Float, dy: Float) {
        wantDx = dx; wantDy = dy
        if (ready && active && decision == 0) applyDrag()
    }

    private fun applyDrag() {
        val w = base.width().toFloat(); val h = base.height().toFloat()
        val up = wantDy.coerceAtLeast(0f)
        val p = (up / (h * 0.55f)).coerceIn(0f, 1f)
        val s = 1f - 0.42f * p
        // the app follows the finger: its middle goes up with it and sideways a little
        val cx = base.left + w / 2f + wantDx * 0.6f
        val cy = base.top + h / 2f - up * 0.62f
        set(cx - s * w / 2f, cy - s * h / 2f, s, 28f * p)
        RecentsActivity.reveal(p)
    }

    private fun set(x: Float, y: Float, s: Float, radius: Float) {
        val l = leash ?: return
        curX = x; curY = y; curS = s; curR = radius
        try {
            val tx = SurfaceControl.Transaction()
            tx.setPosition(l, x, y).setScale(l, s, s)
            try { tx.javaClass.getMethod("setCornerRadius", SurfaceControl::class.java, java.lang.Float.TYPE).invoke(tx, l, radius) } catch (_: Throwable) {}
            tx.apply(); tx.close()
        } catch (t: Throwable) { Log.w(TAG, "surface: $t") }
    }

    /** Finger lifted. [toRecents] true: land on the card; false: return to the app (then [onBack] runs, e.g. to show the taskbar). */
    fun end(toRecents: Boolean, onBack: (() -> Unit)? = null) {
        backCallback = onBack
        decision = if (toRecents) 1 else 2
        if (ready && active) { if (toRecents) openNow() else backNow(false) }
    }
    private var backCallback: (() -> Unit)? = null

    /** The finger went the way of Home: give the app back at once, the caller sends the Home key. */
    fun abortToHome() {
        decision = 2
        if (ready) { animator?.cancel(); setFull(); finishSystem(false); done() } else { giveUp0() }
    }
    private fun giveUp0() { finishSystem(false); active = false; RecentsActivity.revealDone(); RecentsActivity.hide() }

    private fun setFull() { set(base.left.toFloat(), base.top.toFloat(), 1f, 0f) }

    /** The surface goes to the card (and the Recents screen fades in), then the system is told we are done and Recents stays. */
    private fun openNow() {
        val card = RecentsActivity.focusRect()
        if (card == null) { // the Recents screen is not laid out yet: ask again shortly (but not for ever)
            if (SystemClock.uptimeMillis() - startedAt < 1500) { main.postDelayed({ if (active && ready && (decision == 1 || autoOpen)) openNow() }, 40) } else giveUp()
            return
        }
        val w = base.width().toFloat()
        val toS = card.width() / w
        val fx = curX; val fy = curY; val fs = curS; val fr = curR
        val p0 = (1f - fs) / 0.42f
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).also { a ->
            a.duration = 280; a.interpolator = DecelerateInterpolator(1.5f)
            a.addUpdateListener {
                val f = it.animatedValue as Float
                set(fx + (card.left - fx) * f, fy + (card.top - fy) * f, fs + (toS - fs) * f, fr + (24f - fr) * f)
                RecentsActivity.reveal((p0 + (1f - p0) * f).coerceIn(0f, 1f))
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animation !== animator) return
                    RecentsActivity.revealDone()
                    finishSystem(true)
                    done()
                }
            })
            a.start()
        }
    }

    /** Back to full screen, then the system gets the app back. */
    private fun backNow(unused: Boolean) {
        val fx = curX; val fy = curY; val fs = curS; val fr = curR
        val p0 = ((1f - fs) / 0.42f).coerceIn(0f, 1f)
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).also { a ->
            a.duration = 200; a.interpolator = DecelerateInterpolator(1.4f)
            a.addUpdateListener {
                val f = it.animatedValue as Float
                set(fx + (base.left - fx) * f, fy + (base.top - fy) * f, fs + (1f - fs) * f, fr * (1f - f))
                RecentsActivity.reveal(p0 * (1f - f))
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animation !== animator) return
                    finishSystem(false)
                    RecentsActivity.hide()
                    done()
                    backCallback?.invoke(); backCallback = null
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
        try {
            val m2 = ctl.javaClass.methods.firstOrNull { it.name == "finish" && it.parameterTypes.size == 2 }
            if (m2 != null) m2.invoke(ctl, toRecents, false)
            else ctl.javaClass.getMethod("finish", java.lang.Boolean.TYPE).invoke(ctl, toRecents)
        } catch (t: Throwable) { Log.w(TAG, "finish: $t") }
    }
}
