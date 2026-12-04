package com.android.quickstep

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Bundle

/**
 * Only the name the ROM's config_recentsComponentName points at. The Overview itself lives in the Home activity ([RecentsHost]): one screen for
 * Home and Overview, so going Home from the Overview never has to close and open anything. If something starts this activity anyway, it hands over
 * to the Home screen at once.
 */
class RecentsActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        try { startActivity(RecentsHost.homeIntent(this, true)) } catch (_: Throwable) {}
        finish(); overridePendingTransition(0, 0)
    }

    companion object {
        fun show(c: Context) = RecentsHost.show(c)
        fun hide() = RecentsHost.hide()
        fun isShown() = RecentsHost.isShown()
        fun focusRect(): RectF? = RecentsHost.focusRect()
        fun reveal(bg: Float, cards: Float) = RecentsHost.reveal(bg, cards)
        fun revealDone() = RecentsHost.revealDone()
        fun blank() = RecentsHost.blank()
        fun freshPicture(taskId: Int, b: Bitmap) = RecentsHost.freshPicture(taskId, b)
        fun toggle(c: Context) = RecentsHost.toggle(c)
        fun quickStep(c: Context, dir: Int) = RecentsHost.quickStep(c, dir)
        fun quickCommit() = RecentsHost.quickCommit()
    }
}
