package com.example.chessoverlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager

/** All user settings, stored locally. Read live by the service on every scan. */
class Prefs(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("chess_overlay", Context.MODE_PRIVATE)

    var elo: Int
        get() = sp.getInt("elo", 1500)
        set(v) {
            sp.edit().putInt("elo", v.coerceIn(100, 3600)).apply()
        }

    /** true = "Full Strength Arrows" (no UCI_LimitStrength). */
    var fullStrength: Boolean
        get() = sp.getBoolean("full", true)
        set(v) {
            sp.edit().putBoolean("full", v).apply()
        }

    var playingWhite: Boolean
        get() = sp.getBoolean("white", true)
        set(v) {
            sp.edit().putBoolean("white", v).apply()
        }

    /** 0 = manual ("Scan Now"), otherwise auto-scan every N seconds (1..3). */
    var autoSeconds: Int
        get() = sp.getInt("auto", 0)
        set(v) {
            sp.edit().putInt("auto", v).apply()
        }

    var showArrows: Boolean
        get() = sp.getBoolean("arrows", true)
        set(v) {
            sp.edit().putBoolean("arrows", v).apply()
        }

    var showReply: Boolean
        get() = sp.getBoolean("reply", true)
        set(v) {
            sp.edit().putBoolean("reply", v).apply()
        }

    /** Calibrated board rectangle in real screen pixels. */
    var board: RectF?
        get() = if (sp.contains("bl")) {
            RectF(
                sp.getFloat("bl", 0f), sp.getFloat("bt", 0f),
                sp.getFloat("br", 0f), sp.getFloat("bb", 0f)
            )
        } else null
        set(v) {
            val e = sp.edit()
            if (v == null) {
                e.remove("bl").remove("bt").remove("br").remove("bb")
            } else {
                e.putFloat("bl", v.left).putFloat("bt", v.top)
                    .putFloat("br", v.right).putFloat("bb", v.bottom)
            }
            e.apply()
        }

    /** Serialized piece templates learned from the start position. */
    var templates: String?
        get() = sp.getString("tpl_v2", null)
        set(v) {
            sp.edit().putString("tpl_v2", v).apply()
        }
}

object OverlayUtil {

    /** Real screen size in pixels (same coordinate space as the screenshot). */
    fun screenSize(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    /**
     * Full-screen overlay window anchored at (0,0) of the real display.
     * touchable=false -> FLAG_NOT_TOUCHABLE (click-through).
     */
    fun fullScreenParams(ctx: Context, touchable: Boolean): WindowManager.LayoutParams {
        val (w, h) = screenSize(ctx)
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val p = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = 0
        p.y = 0
        if (Build.VERSION.SDK_INT >= 30) {
            p.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            p.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return p
    }
}
