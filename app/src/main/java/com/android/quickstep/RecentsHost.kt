package com.android.quickstep

import android.animation.LayoutTransition
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.android.desktoplauncher.Colors
import com.android.desktoplauncher.Prefs
import com.android.desktoplauncher.RTask
import com.android.desktoplauncher.Recents
import com.android.desktoplauncher.SysTasks
import com.android.desktoplauncher.UiText
import com.android.desktoplauncher.dp
import com.android.desktoplauncher.setSecondaryClick

/**
 * The Overview (Recents) screen. The name and package are the ones the ROM's config_recentsComponentName points at
 * (com.android.launcher3/com.android.quickstep.RecentsActivity). It follows the stock Quickstep carousel: a picture of each
 * task with its icon, name and a close button above it, newest on the right, swipe a card up to remove it, "Clear all" at
 * the end, tap the empty area or press Back to leave. Hovering a card outlines it; right-click or long-press on the icon
 * opens App info (and "Freeform window" when freeform windows are on). Background: a solid Material You colour, or the
 * blurred wallpaper (Settings > Recent apps). Optionally a line with the memory in use.
 */
open class RecentsHost : Activity() {
    companion object {
        const val EXTRA_RECENTS = "desktop.recents"
        /** The panel is open (it lives inside the Home activity: one screen for Home and Overview, like the stock launcher). */
        @Volatile private var current: RecentsHost? = null
        @Volatile private var host: java.lang.ref.WeakReference<RecentsHost>? = null
        private val ui = Handler(Looper.getMainLooper())

        /** The intent that brings the Home screen to the front and, when it arrives, opens the Overview on it. */
        fun homeIntent(c: Context, recents: Boolean): Intent =
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setComponent(android.content.ComponentName(c, com.android.desktoplauncher.LauncherActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .also { if (recents) it.putExtra(EXTRA_RECENTS, true) }

        /** Called when the system animation starts: the panel is made now (nothing shows yet), so the app's surface can reveal it. */
        fun prepare() {
            val h = host?.get() ?: return
            if (Looper.myLooper() === Looper.getMainLooper()) h.openPanel() else ui.post { h.openPanel() }
        }
        private const val PAGE_SPACING_DP = 16

        fun show(c: Context) {
            if (current != null) return
            try { c.startActivity(homeIntent(c, true)) } catch (_: Throwable) {}
        }
        fun hide() { current?.leave() }
        fun isShown() = current != null

        // ---- the system recents animation (RecentsAnim) moves the app's surface; this screen fades in with it
        fun focusRect(): RectF? = current?.focusRectNow()
        fun reveal(bg: Float, cards: Float) { current?.revealNow(bg, cards) }
        fun revealDone() { current?.revealEnd() }
        /** Home was chosen: this screen must not show at all, not even for the moment the system keeps it on top. */
        fun blank() { current?.closePanel() }
        /** A panel that was prepared for an animation that never came (or never ended) must not stay: it would block every later gesture. */
        fun cleanStale() { val h = current ?: return; if (!RecentsAnim.active && !h.resumedNow) h.closePanel() }
        fun freshPicture(taskId: Int, b: Bitmap) { current?.cards?.firstOrNull { it.task.id == taskId }?.setPicture(b) }
        /** The Recents button / key: with the system animation (the app rises into its card) when available, the plain screen otherwise. */
        fun toggle(c: Context) { if (current != null) hide() else if (!RecentsAnim.begin(c, true)) show(c) }

        // Alt+Tab quick switch (from SystemUI's Alt+Tab callbacks, main thread)
        private val pendingSteps = ArrayList<Int>()
        private var commitWanted = false
        fun quickStep(c: Context, dir: Int) {
            commitWanted = false
            val a = current
            if (a != null && a.built) a.quickMove(dir) else { pendingSteps.add(dir); if (a == null) show(c) }
        }
        fun quickCommit() {
            val a = current
            if (a != null && a.built) a.quickOpen() else if (a != null || pendingSteps.isNotEmpty()) commitWanted = true
        }
    }

    private val main = Handler(Looper.getMainLooper())
    /** The view of the Home screen that is hidden while the Overview covers it (set by the Home activity). */
    protected open fun behindView(): View? = null
    private var opening = false
    fun recentsOpen() = current === this
    @Volatile private var resumedNow = false
    private lateinit var scroll: HScroll
    private lateinit var rootV: FrameLayout
    private var bgFill: android.graphics.drawable.ColorDrawable? = null
    private var animMode = false          // opened by the system recents animation: it reveals this screen instead of enter()
    private var laidOut = false
    private var lastBg = 0f
    private var lastCards = 0f
    private lateinit var grid: Grid
    private var vw = 0; private var vh = 0; private var reserveB = 0
    private var selCard: TaskCard? = null
    private lateinit var empty: TextView
    private lateinit var emptyIcon: android.widget.ImageView
    private lateinit var memory: TextView
    private val cards = ArrayList<TaskCard>()
    private var clearAll: TextView? = null
    var built = false; private set
    private var tasks: List<RTask> = emptyList()
    private var leaving = false
    private var menu: PopupWindow? = null
    private var splitFirst: RTask? = null          // split screen: the first app is chosen, now the second
    private lateinit var splitHint: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        host = java.lang.ref.WeakReference(this)
    }

    /** Builds the Overview on top of the Home screen. */
    fun openPanel() {
        if (current != null || RecentsAnim.skipRecents()) return
        current = this
        built = false; leaving = false; opening = false; laidOut = false; lastBg = 0f; lastCards = 0f
        cards.clear(); selCard = null; splitFirst = null; selIdx = 0; clearAll = null; menu = null; vw = 0; vh = 0
        animMode = RecentsAnim.active
        val root = FrameLayout(this)
        rootV = root
        // Background: blurred wallpaper (tinted), or a solid Material You colour
        var blurred = false
        if (Build.VERSION.SDK_INT >= 31 && Prefs.bool(this, Prefs.K_REC_BLUR, false)) {
            try {
                if (windowManager.isCrossWindowBlurEnabled) { window.setBackgroundBlurRadius(dp(64)); blurred = true }
            } catch (_: Throwable) {}
        }
        root.setBackgroundColor(if (blurred) (bgColor() and 0x00FFFFFF) or 0x73000000 else bgColor())
        // Built after the first layout (not inside it), once the size is known
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (!built && v.width > 0 && v.height > 0) v.post { if (!built) safeRebuild(v.width, v.height) }
        }
        scroll = HScroll(this) { leave() }
        scroll.targets = { snapTargets() }
        grid = Grid(this, rtl())
        scroll.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        empty = TextView(this).also {
            it.setTextColor(Colors.text(this)); it.textSize = 20f; it.gravity = Gravity.CENTER; it.visibility = View.GONE
        }
        root.addView(empty, FrameLayout.LayoutParams(-1, -1))
        // the three panels sit just above the text, which stays in the middle of the screen
        emptyIcon = android.widget.ImageView(this).also { it.visibility = View.GONE; it.translationY = -dp(62).toFloat() }
        root.addView(emptyIcon, FrameLayout.LayoutParams(dp(86), dp(75), Gravity.CENTER))
        memory = TextView(this).also {
            it.setTextColor(Colors.text(this)); it.textSize = 14f; it.gravity = Gravity.CENTER; it.visibility = View.GONE
            it.text = memoryText()
        }
        root.addView(memory, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).also { it.bottomMargin = dp(20) })
        splitHint = TextView(this).also {
            it.setTextColor(Colors.text(this)); it.textSize = 16f; it.gravity = Gravity.CENTER; it.visibility = View.GONE
            it.text = UiText.text(this, "Choose the second app for split screen")
            it.setPadding(dp(22), dp(10), dp(22), dp(10))
            it.background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Colors.surfaceHigh(this@RecentsHost)) }
        }
        root.addView(splitHint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).also { it.topMargin = dp(12) })
        tasks = Recents.load(this)
        addContentView(root, ViewGroup.LayoutParams(-1, -1))
        paintSystemBars(blurred)
        if (animMode) { behindView()?.let { it.visibility = View.VISIBLE; it.alpha = if (resumedNow) 1f else 0f }; revealNow(0f, 0f) }
        else behindView()?.visibility = View.INVISIBLE
        com.android.desktoplauncher.TaskbarCore.instance?.recentsVisible(true)
    }

    /**
     * The status bar and the bottom bar (taskbar / gesture handle) areas are part of this window, but the window is translucent
     * and only [root] was painted, so the wallpaper showed through behind the bars. Paint the whole window in the same colour and
     * give the bar icons the matching light / dark look.
     */
    private fun paintSystemBars(blurred: Boolean) {
        val surface = bgColor()
        val fill = if (blurred) (surface and 0x00FFFFFF) or 0x73000000 else surface
        bgFill = android.graphics.drawable.ColorDrawable(fill); rootV.background = bgFill
        val r = (surface shr 16) and 0xFF; val g = (surface shr 8) and 0xFF; val b = surface and 0xFF
        val light = (r * 299 + g * 587 + b * 114) / 1000 > 150
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val m = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (light) m else 0, m)
            } else {
                var f = window.decorView.systemUiVisibility
                f = if (light) f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else f and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                if (Build.VERSION.SDK_INT >= 26) f = if (light) f or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else f and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                window.decorView.systemUiVisibility = f
            }
        } catch (_: Throwable) {}
    }

    /** The Overview's background: a middle Material You tone (the white cards stand out against it), dark in the dark theme. */
    private fun bgColor(): Int =
        if (Colors.night(this)) Colors.surfaceSolid(this)
        else if (Build.VERSION.SDK_INT >= 31) try { getColor(android.R.color.system_neutral1_300) } catch (_: Throwable) { 0xFFC6C6CA.toInt() }
        else 0xFFC6C6CA.toInt()

    /** "3.45 GB used of 6 GB" */
    private fun memoryText(): String = try {
        val mi = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        val gb = 1024.0 * 1024 * 1024
        val total = Math.round(mi.totalMem / gb).coerceAtLeast(1)   // the system reports a little less than the installed memory
        String.format(java.util.Locale.US, "%.2f GB used of %d GB", (mi.totalMem - mi.availMem) / gb, total)
    } catch (_: Throwable) { "" }

    /** Where the app's picture has to land: the picture area of the first card, in screen pixels (a middle rectangle when there are no cards). */
    private fun focusRectNow(): RectF? {
        if (!built || !laidOut) return null
        val loc = IntArray(2); grid.getLocationOnScreen(loc)
        val c = cards.firstOrNull()
        if (c != null) return RectF(loc[0] + c.left.toFloat(), loc[1] + c.top.toFloat() + c.headerH, loc[0] + c.left.toFloat() + c.cw, loc[1] + c.top.toFloat() + c.headerH + c.ch)
        val dm = resources.displayMetrics
        val w = dm.widthPixels * 0.6f; val h = dm.heightPixels * 0.6f
        return RectF((dm.widthPixels - w) / 2, (dm.heightPixels - h) / 2, (dm.widthPixels + w) / 2, (dm.heightPixels + h) / 2)
    }

    /** [p] 0..1: how far the app has gone up/into its card. The screen's colour and the other cards fade in with it; the first card's picture is the app itself. */
    private fun revealNow(bg: Float, cardsA: Float) {
        lastBg = bg; lastCards = cardsA
        val b = bg.coerceIn(0f, 1f)
        val a = cardsA.coerceIn(0f, 1f)
        // the screen's colour comes in slowly while the finger rises (solid at 100 dp); the cards only when the app lands on its card
        bgFill?.alpha = (b * 255).toInt()
        rootV.background?.alpha = (b * 255).toInt()
        scroll.alpha = a; empty.alpha = a; emptyIcon.alpha = a; memory.alpha = a
        cards.firstOrNull()?.thumbVisible(false)
        // from an app the wallpaper shows behind it (not the desktop's icons); at Home the desktop fades out with the tint
        behindView()?.let { it.alpha = if (RecentsAnim.homeModeNow) 1f - b else 0f; it.visibility = if (it.alpha <= 0f) View.INVISIBLE else View.VISIBLE }
    }

    private fun revealEnd() {
        animMode = false
        bgFill?.alpha = 255; rootV.background?.alpha = 255
        scroll.alpha = 1f; empty.alpha = 1f; emptyIcon.alpha = 1f; memory.alpha = 1f
        cards.firstOrNull()?.thumbVisible(true)
        behindView()?.visibility = View.INVISIBLE
        if (!laidOut) laidOut = true
    }

    private fun rtl() = resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

    private fun safeRebuild(w: Int, h: Int) {
        try { rebuild(w, h) } catch (t: Throwable) {
            empty.text = "Overview error:\n$t"; empty.textSize = 14f; empty.visibility = View.VISIBLE
        }
    }

    private fun rebuild(w: Int, h: Int) {
        if (built) return
        built = true
        if (tasks.isEmpty()) {
            // like the stock Launcher3: three panels and "No recent items" under them, nothing else (the diagnosis only on a long press)
            val ink = Colors.text(this)
            empty.text = UiText.text(this, "No recent items")
            empty.textSize = 16f
            empty.setTextColor(ink)
            emptyIcon.setImageDrawable(EmptyRecentsIcon(dp(86), dp(75), (ink and 0x00FFFFFF) or 0x59000000, dp(3).toFloat()))
            emptyIcon.visibility = View.VISIBLE
            empty.setOnClickListener { leave() }
            empty.setOnLongClickListener { empty.text = UiText.text(this, "No recent items") + "\n\n" + Recents.diag; true }
            pendingSteps.clear(); commitWanted = false
            empty.visibility = View.VISIBLE; laidOut = true; if (animMode) revealNow(lastBg, lastCards); return
        }
        val showMem = Prefs.bool(this, Prefs.K_REC_MEM, false)
        if (showMem) memory.visibility = View.VISIBLE
        val barRoom = if (com.android.desktoplauncher.NavMode.gesture(this)) dp(56) else 0   // the floating taskbar
        vw = w; vh = h
        reserveB = (if (showMem) dp(56) else dp(24)) + barRoom
        // newest first: tasks[0] is the focus card (the app that was open), the others follow in a two-row grid
        val btn = TextView(this).also {
            it.text = UiText.text(this, "Clear all")
            it.setTextColor(Colors.text(this)); it.textSize = 16f; it.gravity = Gravity.CENTER
            it.background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Colors.surfaceHigh(this@RecentsHost)) }
            it.setPadding(dp(22), dp(12), dp(22), dp(12))
            it.setOnClickListener { clearEverything() }
        }
        clearAll = btn
        for (t in tasks) {
            val c = TaskCard(this, t, dp(100), dp(100), dp(56), { open(t) }, { dismiss(it) }, { v -> showMenu(v, t) })
            cards.add(c)
            grid.addView(c)
        }
        grid.addView(btn)
        layoutAll()
        val steps = ArrayList(pendingSteps); pendingSteps.clear()
        if (steps.isNotEmpty()) { selIdx = 0; for (d in steps) quickMove(d) }
        if (commitWanted) { commitWanted = false; main.post { quickOpen() } }
        grid.afterLayout = { grid.post { scroll.scrollTo(if (rtl()) (grid.width - vw).coerceAtLeast(0) else 0, 0); laidOut = true; if (animMode) revealNow(lastBg, lastCards) else enter() } }
    }

    /**
     * Trebuchet's tablet overview: the focus task up to 70% of the screen, centred; the other tasks in two rows to its side,
     * each row as tall as half the free height. Margins/spacing are the stock sw720dp values.
     */
    private fun layoutAll() {
        if (cards.isEmpty()) return
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat(); val sh = dm.heightPixels.toFloat()
        val phone = resources.configuration.smallestScreenWidthDp < 600
        val side = dp(64); val top = dp(64); val rowSp = dp(36); val pageSp = if (phone) dp(24) else dp(44); val header = 0
        val gridW = (vw - 2 * (if (phone) dp(36) else side)).coerceAtLeast(dp(200)); val gridH = (vh - top - reserveB).coerceAtLeast(dp(200))
        val scale = minOf(gridW / sw, gridH / sh, if (phone) 0.78f else 0.7f)
        val fw = (sw * scale).toInt(); val fh = (sh * scale).toInt()
        val fx = (vw - fw) / 2; val fy = top + (gridH - fh) / 2
        fun put(c: TaskCard, x: Int, y: Int, w: Int, h: Int) {
            c.resize(w, h, header)
            grid.place(c, x, y - header, w, h + header)
        }
        put(cards[0], fx, fy, fw, fh)
        if (phone) {
            // a phone: every card the same size, one row, the focus card in the middle (like the stock phone overview)
            var x = fx + fw + pageSp
            for (i in 1 until cards.size) { put(cards[i], x, fy, fw, fh); x += fw + pageSp }
            val btn1 = if (cards.size > 1) clearAll else null
            clearAll?.visibility = if (cards.size > 1) View.VISIBLE else View.GONE
            var total1 = x
            if (btn1 != null) {
                btn1.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
                grid.place(btn1, total1, fy + (fh - btn1.measuredHeight) / 2, btn1.measuredWidth, btn1.measuredHeight)
                total1 += btn1.measuredWidth
            }
            grid.contentW = Math.max(total1 + (vw - fw) / 2, vw)
            grid.requestLayout()
            return
        }
        val rowH = (gridH + top - rowSp) / 2
        val th = (rowH - top).coerceAtLeast(dp(80)); val tw = (th * sw / sh).toInt()
        var topEnd = fx + fw + pageSp; var botEnd = topEnd
        for (i in 1 until cards.size) {
            val isTop = topEnd <= botEnd
            val x = if (isTop) topEnd else botEnd
            put(cards[i], x, if (isTop) top else top + th + rowSp + top, tw, th)
            if (isTop) topEnd += tw + pageSp else botEnd += tw + pageSp
        }
        val btn = if (cards.size > 1) clearAll else null
        clearAll?.visibility = if (cards.size > 1) View.VISIBLE else View.GONE
        var total = Math.max(topEnd, botEnd)
        if (btn != null) {
            btn.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val bw = btn.measuredWidth; val bh = btn.measuredHeight
            grid.place(btn, total, top + (gridH - bh) / 2, bw, bh)
            total += bw
        }
        grid.contentW = Math.max(total + side, vw)
        grid.requestLayout()
    }

    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private fun lp(w: Int, h: Int, mh: Int, mv: Int) = LinearLayout.LayoutParams(w, h).also { it.setMargins(mh, mv, mh, mv); it.gravity = Gravity.CENTER_VERTICAL }

    private fun open(t: RTask) {
        val first = splitFirst
        if (first != null) {   // the second app of a split
            splitFirst = null; splitHint.visibility = View.GONE
            if (t !== first) { com.android.desktoplauncher.SysUi.splitTasks(first.id, t.id); leave() } else cards.forEach { it.animate().alpha(1f).start() }
            return
        }
        Recents.open(this, t)
        val c = cards.firstOrNull { it.task === t }
        if (c == null || c.width == 0 || leaving) { opening = true; finishNow(); return }
        // like the stock launcher: the card grows to fill the screen while the rest fades out
        leaving = true; opening = true; menu?.dismiss()
        for (o in cards) if (o !== c) o.animate().alpha(0f).setDuration(120).start()
        clearAll?.animate()?.alpha(0f)?.setDuration(120)?.start()
        c.pivotX = c.width / 2f; c.pivotY = c.headerH + c.ch / 2f
        c.animate().scaleX(vw.toFloat() / c.cw).scaleY(vh.toFloat() / c.ch)
            .translationX(vw / 2f - (c.left - scroll.scrollX + c.width / 2f))
            .translationY(vh / 2f - (c.top + c.headerH + c.ch / 2f))
            .setDuration(230).setInterpolator(android.view.animation.DecelerateInterpolator(1.4f))
            .withEndAction { finishNow() }.start()
        main.postDelayed({ finishNow() }, 600)   // never stay if the animation is cut short
    }

    private fun appInfo(t: RTask) {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", t.pkg, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {}
        leave()
    }

    /** Right-click / long-press on the icon: App info directly, or a small menu when freeform windows are on. */
    private fun showMenu(anchor: View, t: RTask) {
        val freeform = Prefs.bool(this, Prefs.K_FREEFORM, false)
        val pinning = try { android.provider.Settings.System.getInt(contentResolver, "lock_to_app_enabled", 0) == 1 } catch (_: Throwable) { false }
        menu?.dismiss()
        val box = LinearLayout(this).also {
            it.orientation = LinearLayout.VERTICAL
            it.background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(Colors.surfaceHigh(this@RecentsHost)) }
            it.setPadding(0, dp(8), 0, dp(8))
            it.elevation = dp(8).toFloat()
        }
        fun item(label: String, run: () -> Unit) {
            box.addView(TextView(this).also {
                it.text = label; it.setTextColor(Colors.text(this)); it.textSize = 15f
                it.setPadding(dp(20), dp(12), dp(28), dp(12))
                it.setOnClickListener { menu?.dismiss(); run() }
            }, LinearLayout.LayoutParams(-2, -2))
        }
        box.minimumWidth = dp(210)
        box.addView(LinearLayout(this).also { row ->
            row.orientation = LinearLayout.HORIZONTAL; row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(14), dp(6), dp(20), dp(8))
            row.addView(ImageView(this).also { iv -> iv.setImageBitmap(iconBitmap(this, t.icon, dp(48))); iv.scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(32), dp(32)))
            row.addView(TextView(this).also {
                it.text = t.label; it.setTextColor(Colors.text(this)); it.textSize = 15f; it.typeface = android.graphics.Typeface.DEFAULT_BOLD
                it.setPadding(dp(10), 0, 0, 0); it.maxWidth = dp(220); it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, -2))
        item(UiText.text(this, "App info")) { appInfo(t) }
        if (freeform) item(UiText.text(this, "Freeform window")) {
            Thread { SysTasks.setMode(t.id, 5) }.start()
            main.postDelayed({ open(t) }, 250)
        }
        if (com.android.desktoplauncher.SysUi.splitAvailable && cards.size > 1) item(UiText.text(this, "Split screen")) {
            splitFirst = t; splitHint.visibility = View.VISIBLE
            cards.forEach { if (it.task === t) it.animate().alpha(0.45f).start() }
        }
        if (pinning) item(UiText.text(this, "Pin")) {
            Thread { SysTasks.pin(t.id) }.start()
            main.postDelayed({ leave() }, 150)
        }
        val pw = PopupWindow(box, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        pw.elevation = dp(8).toFloat()
        pw.setBackgroundDrawable(null)
        menu = pw
        pw.showAsDropDown(anchor, 0, -anchor.height)   // opens over the pill, inside the card
    }

    private fun dismiss(c: TaskCard) {
        Thread { Recents.remove(c.task.id) }.start()
        grid.removeView(c); cards.remove(c)
        if (selCard === c) selCard = null
        if (cards.isEmpty()) main.postDelayed({ leave() }, 180) else layoutAll()
    }

    private fun clearEverything() {
        val ids = cards.map { it.task.id }
        Thread { for (i in ids) Recents.remove(i) }.start()
        for (c in cards) c.animate().alpha(0f).translationY(-c.height / 2f).setDuration(160).start()
        main.postDelayed({ leave() }, 190)
    }

    fun leave() {
        if (current !== this || leaving) return
        leaving = true
        menu?.dismiss()
        if (!built || cards.isEmpty()) { finishNow(); return }
        scroll.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(130).withEndAction { finishNow() }.start()
        main.postDelayed({ finishNow() }, 500)
    }
    private fun finishNow() {
        if (current !== this) return
        // an app was opened: the panel stays until the Home screen is really covered (onStop), else the desktop would flash between
        if (opening) { main.postDelayed({ closePanel() }, 1500); return }
        closePanel()
    }

    /** Takes the Overview away: the Home screen under it is simply there (nothing is closed or started). */
    fun closePanel() {
        if (current !== this) return
        current = null
        main.removeCallbacksAndMessages(null)
        try { menu?.dismiss() } catch (_: Throwable) {}
        try { (rootV.parent as? ViewGroup)?.removeView(rootV) } catch (_: Throwable) {}
        behindView()?.let { it.alpha = 1f; it.visibility = View.VISIBLE }
        try {
            if (Build.VERSION.SDK_INT >= 31) window.setBackgroundBlurRadius(0)
            if (Build.VERSION.SDK_INT >= 30) {
                val m = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(0, m)
            }
        } catch (_: Throwable) {}
        com.android.desktoplauncher.TaskbarCore.instance?.recentsVisible(false)
    }

    /** The cards come in: the focus card grows from a little smaller, the grid slides in from the side one after another. */
    private fun enter() {
        val dec = android.view.animation.DecelerateInterpolator(1.6f)
        val dir = if (rtl()) -1 else 1
        cards.forEachIndexed { i, c ->
            c.alpha = 0f
            if (i == 0) { c.scaleX = 0.92f; c.scaleY = 0.92f }
            else c.translationX = dir * dp(90).toFloat()
            c.animate().alpha(1f).scaleX(1f).scaleY(1f).translationX(0f)
                .setStartDelay(if (i == 0) 0L else 40L + 30L * Math.min(i, 8)).setDuration(260).setInterpolator(dec).start()
        }
        clearAll?.let { it.alpha = 0f; it.animate().alpha(1f).setStartDelay(260).setDuration(200).start() }
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (current !== this) return super.onKeyDown(code, e)
        when (code) {
            KeyEvent.KEYCODE_ESCAPE -> { if (splitFirst != null) { splitFirst = null; splitHint.visibility = View.GONE; cards.forEach { it.animate().alpha(1f).start() } } else leave(); return true }
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> { (selCard ?: cards.firstOrNull())?.let { dismiss(it) }; return true }   // Delete closes the marked card
            KeyEvent.KEYCODE_DPAD_LEFT -> { moveSel(-1, 0); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { moveSel(1, 0); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { moveSel(0, -1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { moveSel(0, 1); return true }
            KeyEvent.KEYCODE_TAB -> { quickMove(if (e.isShiftPressed) -1 else 1); return true }   // Alt+Tab: Alt is held by the system, Tab cycles
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { (selCard ?: cards.firstOrNull())?.let { open(it.task) }; return true }
        }
        return super.onKeyDown(code, e)
    }

    /** Where the row comes to rest after a scroll, as the stock overview snaps to its pages: the focus card centred, grid columns at the side margin. */
    private fun snapTargets(): IntArray {
        val max = Math.max(0, grid.width - vw)
        val l = ArrayList<Int>()
        val phone = resources.configuration.smallestScreenWidthDp < 600
        cards.forEachIndexed { i, c -> l.add((if (i == 0 || phone) c.left + c.width / 2 - vw / 2 else c.left - dp(64)).coerceIn(0, max)) }
        l.add(0); l.add(max)
        return l.toIntArray()
    }

    private var selIdx = 0
    /** Alt+Tab: step through the cards in order (wrapping), the first step lands on the previous app. */
    fun quickMove(dir: Int) {
        if (cards.isEmpty()) return
        selIdx = ((if (selCard == null) 0 else cards.indexOf(selCard).coerceAtLeast(0)) + dir + cards.size) % cards.size
        select(cards[selIdx])
    }
    fun quickOpen() {
        val c = selCard ?: cards.firstOrNull()
        if (c != null) open(c.task) else leave()
    }

    /** Keyboard selection: the first arrow press marks the focus card, the next ones move to the nearest card in that direction. */
    private fun moveSel(dx: Int, dy: Int) {
        val cur = selCard
        if (cur == null) { cards.firstOrNull()?.let { select(it) }; return }
        fun cx(v: View) = v.left + v.width / 2
        fun cy(v: View) = v.top + v.height * 3 / 5
        val best = cards.filter { it !== cur && (if (dx != 0) (cx(it) - cx(cur)) * dx > 4 else (cy(it) - cy(cur)) * dy > 4) }
            .minByOrNull {
                val ax = Math.abs(cx(it) - cx(cur)); val ay = Math.abs(cy(it) - cy(cur))
                if (dx != 0) ax + 3 * ay else ay + 3 * ax
            } ?: return
        select(best)
    }
    private fun select(c: TaskCard) {
        selCard?.setSelected2(false)
        selCard = c; c.setSelected2(true)
        val m = dp(64)
        if (c.left < scroll.scrollX + m || c.right > scroll.scrollX + vw - m)
            scroll.smoothScrollTo((c.left + c.width / 2 - vw / 2).coerceIn(0, Math.max(0, grid.width - vw)), 0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (current === this) leave() else super.onBackPressed() }

    // an app (or anything else) covers the Home screen: the Overview is not needed any more
    override fun onStop() {
        if (current === this && !RecentsAnim.active) closePanel()
        super.onStop()
    }
    override fun onPause() { resumedNow = false; super.onPause() }
    override fun onResume() { super.onResume(); resumedNow = true; if (current === this) com.android.desktoplauncher.TaskbarCore.instance?.recentsVisible(true) }
    override fun onDestroy() {
        closePanel()
        if (host?.get() === this) host = null
        super.onDestroy()
    }
}

/** Scrolls sideways (the mouse wheel too); a tap on empty space leaves. */
private class HScroll(c: Context, val onEmptyTap: () -> Unit) : HorizontalScrollView(c) {
    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private var downX = 0f; private var downY = 0f

    var targets: (() -> IntArray)? = null
    private var touching = false
    private val settle = Runnable {
        val t = targets?.invoke() ?: return@Runnable
        if (touching || t.isEmpty()) return@Runnable
        val best = t.minByOrNull { Math.abs(it - scrollX) } ?: return@Runnable
        if (Math.abs(best - scrollX) > 3) smoothScrollTo(best, 0)
    }

    init { isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        removeCallbacks(settle)
        if (!touching) postDelayed(settle, 110)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y; touching = true; removeCallbacks(settle) }
            MotionEvent.ACTION_CANCEL -> { touching = false; postDelayed(settle, 110) }
            MotionEvent.ACTION_UP -> { touching = false; postDelayed(settle, 110); if (Math.abs(ev.x - downX) < slop && Math.abs(ev.y - downY) < slop) onEmptyTap() }
        }
        return super.onTouchEvent(ev)
    }

    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_SCROLL) {
            val d = ev.getAxisValue(MotionEvent.AXIS_VSCROLL) + ev.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if (d != 0f) { smoothScrollBy((-d * 160 * resources.displayMetrics.density / 2).toInt(), 0); return true }
        }
        return super.onGenericMotionEvent(ev)
    }
}

/** Places each child at an explicit spot (logical left-to-right coordinates, mirrored in right-to-left); children that move slide there. */
private class Grid(c: Context, val rtl: Boolean) : ViewGroup(c) {
    private val spots = HashMap<View, IntArray>()
    var contentW = 0
    var afterLayout: (() -> Unit)? = null

    init { clipChildren = false; clipToPadding = false }

    fun place(v: View, x: Int, y: Int, w: Int, h: Int) { spots[v] = intArrayOf(x, y, w, h) }
    override fun removeView(v: View) { spots.remove(v); super.removeView(v) }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        for (i in 0 until childCount) {
            val v = getChildAt(i); val s = spots[v]
            if (s != null) v.measure(MeasureSpec.makeMeasureSpec(s[2], MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(s[3], MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(contentW, MeasureSpec.getSize(hSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val v = getChildAt(i); val s = spots[v] ?: continue
            val nl = if (rtl) contentW - s[0] - s[2] else s[0]
            val had = v.width > 0
            val ol = v.left; val ot = v.top
            v.layout(nl, s[1], nl + s[2], s[1] + s[3])
            if (had && (ol != nl || ot != s[1])) {
                v.translationX += (ol - nl); v.translationY += (ot - s[1])
                v.animate().translationX(0f).translationY(0f).setDuration(220).start()
            }
        }
        val f = afterLayout
        if (f != null && width > 0) { afterLayout = null; f() }
    }
}

/** The icon as a bitmap of its own (a drawable shared between views would get its bounds changed by the other one). */
private fun iconBitmap(c: Context, d: Drawable, px: Int): Bitmap {
    val bm = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val cv = Canvas(bm)
    val dd = d.constantState?.newDrawable()?.mutate() ?: d
    dd.setBounds(0, 0, px, px)
    dd.draw(cv)
    return bm
}

/** Round close button with an X (Material You style). */
private class CloseButton(c: Context) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    init {
        isClickable = true
        contentDescription = UiText.text(c, "Close")
    }
    override fun onDraw(cv: Canvas) {
        val r = Math.min(width, height) / 2f
        p.style = Paint.Style.FILL
        p.color = Colors.surfaceHigh(context)
        cv.drawCircle(width / 2f, height / 2f, r, p)
        p.style = Paint.Style.STROKE
        p.color = Colors.text(context)
        p.strokeWidth = context.dp(2).toFloat()
        p.strokeCap = Paint.Cap.ROUND
        val a = r * 0.38f
        val cx = width / 2f; val cy = height / 2f
        cv.drawLine(cx - a, cy - a, cx + a, cy + a, p)
        cv.drawLine(cx - a, cy + a, cx + a, cy - a, p)
    }
}

/** A task: icon + name pill and a close button above, the task's picture below. Swipe up (or middle-click) removes it. */
private class TaskCard(c: Context, val task: RTask, var cw: Int, var ch: Int, var headerH: Int,
                       val onOpen: () -> Unit, val onClose: (TaskCard) -> Unit, val onMenu: (View) -> Unit) : FrameLayout(c) {
    private val thumb = Thumb(c, task)
    private val header = FrameLayout(c)
    private val close = CloseButton(c)
    private val title = TextView(c)
    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private var downX = 0f; private var downY = 0f; private var dragging = false
    private var vt: VelocityTracker? = null

    init {
        clipChildren = false
        val pill = LinearLayout(c).also {
            it.orientation = LinearLayout.HORIZONTAL; it.gravity = Gravity.CENTER_VERTICAL
            it.background = GradientDrawable().apply { cornerRadius = c.dp(22).toFloat(); setColor(Colors.surfaceHigh(c)) }
            it.setPadding(c.dp(6), c.dp(4), c.dp(14), c.dp(4))
            it.setOnClickListener { onMenu(it) }
            it.setOnLongClickListener { onMenu(it); true }
            it.setSecondaryClick { _, _ -> onMenu(it) }
        }
        // the icon opens the menu (name, App info ...) like the stock overview; the rest of the pill opens the app
        val icon = ImageView(c).also { it.setImageBitmap(iconBitmap(c, task.icon, c.dp(48))); it.scaleType = ImageView.ScaleType.FIT_CENTER; it.setOnClickListener { _ -> onMenu(pill) } }
        pill.addView(icon, LinearLayout.LayoutParams(c.dp(32), c.dp(32)))
        title.also {
            it.text = task.label; it.setTextColor(Colors.text(c)); it.textSize = 14f
            it.maxLines = 1; it.ellipsize = TextUtils.TruncateAt.END; it.setPadding(c.dp(8), 0, 0, 0)
            it.maxWidth = Math.max(cw - c.dp(110), c.dp(60))
        }
        pill.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        header.addView(pill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, c.dp(40), Gravity.START or Gravity.CENTER_VERTICAL))
        close.setOnClickListener { onClose(this) }
        close.visibility = View.GONE                       // only while a mouse pointer is over the card
        header.addView(close, FrameLayout.LayoutParams(c.dp(36), c.dp(36), Gravity.END or Gravity.CENTER_VERTICAL))
        // the picture fills the card; the icon + name pill and the close button sit inside it, at the top
        addView(thumb, FrameLayout.LayoutParams(cw, ch))
        addView(header, FrameLayout.LayoutParams(cw, c.dp(48), Gravity.TOP).also { it.setMargins(c.dp(8), c.dp(8), c.dp(8), 0) })
        isClickable = true
        isFocusable = true
        // pointer over the card: outline it
        setOnHoverListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> { thumb.setHover(true); close.visibility = View.VISIBLE }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    // the pointer moving onto the pill / close button also ends the card's hover: only hide when it really left the card
                    if (!(ev.x >= 0f && ev.x <= width && ev.y >= 0f && ev.y <= height)) { thumb.setHover(false); close.visibility = View.GONE }
                }
            }
            false
        }
    }

    fun resize(w: Int, h: Int, hh: Int) {
        if (w == cw && h == ch && hh == headerH) return
        cw = w; ch = h; headerH = hh
        (header.layoutParams as LayoutParams).also { it.width = w - context.dp(16); it.height = context.dp(48) }
        (thumb.layoutParams as LayoutParams).also { it.width = w; it.height = h }
        title.maxWidth = Math.max(w - context.dp(110), context.dp(60))
        requestLayout()
    }
    fun setSelected2(on: Boolean) = thumb.setSel(on)
    fun setPicture(b: Bitmap) = thumb.setPic(b)
    fun thumbVisible(v: Boolean) { thumb.alpha = if (v) 1f else 0f }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (vt == null) vt = VelocityTracker.obtain()
        vt?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (ev.buttonState and MotionEvent.BUTTON_TERTIARY != 0) { onClose(this); return true }   // middle click closes
                downX = ev.x; downY = ev.y; dragging = false; return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.y - downY
                if (!dragging && dy < -slop && Math.abs(dy) > Math.abs(ev.x - downX)) { dragging = true; parent.requestDisallowInterceptTouchEvent(true) }
                if (dragging) { translationY = Math.min(0f, dy); alpha = (1f + translationY / (ch * 1.2f)).coerceIn(0.2f, 1f) }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                vt?.computeCurrentVelocity(1000)
                val vy = vt?.yVelocity ?: 0f
                vt?.recycle(); vt = null
                if (dragging) {
                    if (ev.actionMasked == MotionEvent.ACTION_UP && (translationY < -ch * 0.25f || vy < -1400f)) {
                        animate().translationY(-height.toFloat()).alpha(0f).setDuration(140).withEndAction { onClose(this) }.start()
                    } else animate().translationY(0f).alpha(1f).setDuration(160).start()
                    dragging = false
                } else if (ev.actionMasked == MotionEvent.ACTION_UP && Math.abs(ev.x - downX) < slop && Math.abs(ev.y - downY) < slop) onOpen()
                return true
            }
        }
        return true
    }
}

/** The task's picture, filled to the card width and cut at the bottom (as the stock launcher draws it), with rounded corners. */
private class Thumb(c: Context, val task: RTask) : View(c) {
    private var bmp: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).also { it.style = Paint.Style.STROKE }
    private val radius = c.dp(24).toFloat()
    private var hover = false
    private var sel = false
    private val icon: Drawable = task.icon.constantState?.newDrawable()?.mutate() ?: task.icon

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, radius) }
        }
        clipToOutline = true
        Thread {
            val b = Recents.snapshot(task.id)
            if (b != null) post { if (!fresh) { bmp = b; invalidate() } }
        }.start()
    }

    private var fresh = false
    fun setPic(b: Bitmap) { fresh = true; bmp = b; invalidate() }
    fun setHover(on: Boolean) { if (hover != on) { hover = on; invalidate() } }
    fun setSel(on: Boolean) { if (sel != on) { sel = on; invalidate() } }

    override fun onDraw(cv: Canvas) {
        val b = bmp
        if (b == null) {
            cv.drawColor(task.color)
            val s = Math.min(width, height) / 3
            icon.setBounds((width - s) / 2, (height - s) / 2, (width + s) / 2, (height + s) / 2)
            icon.draw(cv)
        } else {
            val sc = Math.max(width.toFloat() / b.width, height.toFloat() / b.height)
            cv.drawBitmap(b, null, RectF(0f, 0f, b.width * sc, b.height * sc), paint)
        }
        if (hover || sel) {
            val w = context.dp(4).toFloat()
            stroke.strokeWidth = w
            stroke.color = Colors.accent(context)
            cv.drawRoundRect(RectF(w / 2, w / 2, width - w / 2, height - w / 2), radius - w / 2, radius - w / 2, stroke)
        }
    }
}


/** The stock "no recent items" picture: a tall panel in the middle and a lower one on each side, drawn as outlines. */
private class EmptyRecentsIcon(private val w: Int, private val h: Int, color: Int, private val stroke: Float) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; this.color = color; strokeWidth = stroke
    }
    override fun getIntrinsicWidth() = w
    override fun getIntrinsicHeight() = h
    override fun draw(c: android.graphics.Canvas) {
        val r = bounds
        val half = stroke / 2f
        val cw = r.width() * 0.44f            // middle panel
        val sw = r.width() * 0.2f             // side panels
        val cx = r.exactCenterX()
        val sideH = r.height() * 0.84f
        val cy = r.exactCenterY()
        val rad = stroke * 1.6f
        c.drawRoundRect(cx - cw / 2 + half, r.top + half, cx + cw / 2 - half, r.bottom - half, rad, rad, paint)
        c.drawRoundRect(r.left + half, cy - sideH / 2, r.left + sw - half, cy + sideH / 2, rad, rad, paint)
        c.drawRoundRect(r.right - sw + half, cy - sideH / 2, r.right - half, cy + sideH / 2, rad, rad, paint)
    }
    override fun setAlpha(a: Int) { paint.alpha = a }
    override fun setColorFilter(f: android.graphics.ColorFilter?) { paint.colorFilter = f }
    @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
