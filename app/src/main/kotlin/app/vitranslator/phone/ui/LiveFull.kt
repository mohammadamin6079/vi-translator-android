package app.vitranslator.phone.ui

import android.app.Activity
import android.app.Dialog
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.core.Line
import app.vitranslator.phone.run.Live

/**
 * GAMALOOP: the "subtitles only" full screen, to read the game's Persian on the phone like a second screen
 * while playing on the TV. Black, quiet, one thing at a time: the line now in large text in the middle, the
 * one before it smaller and dimmer above it; a new line fades in. Around it, small and dim: turn (↕), the
 * menu (☰: text size, the English), close (✕); ‹ › go back through the lines said (a new line, or ten seconds,
 * returns to the newest). At the bottom, one quiet status line: connected, reading, how many lines.
 *
 * [source] gives the lines to show, oldest first; [update] is called when lines change.
 */
class LiveFull(
    private val act: Activity,
    private val k: Kit,
    private val rtl: Boolean,
    private val source: () -> List<Line>,
) {
    private val prefs = Prefs(act)
    private val dialog = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    private val before = act.requestedOrientation
    private val font = k.font("Tajawal-Bold.ttf")      // (IRANYekanX in GAMALOOP: see Kit.font)
    private val fontLight = k.font("Tajawal-Regular.ttf")

    private val prev = text(0xff8c8c8c.toInt(), light = true)
    private val now = text(Color.WHITE, light = false)
    private val english = text(0xff9a9a9a.toInt(), light = true).apply { textDirection = View.TEXT_DIRECTION_LTR }
    private val status = TextView(act).apply {
        setTextColor(0xff6f6f6f.toInt())
        textSize = 11f
        typeface = fontLight
        gravity = Gravity.CENTER
    }
    private val menu = LinearLayout(act)
    private val chrome = mutableListOf<View>()

    /** the newest line's id when last drawn; -1: nothing yet */
    private var newest = -1L
    /** browsing back: how many lines back from the newest (0 = live) */
    private var back = 0
    private val toLive = Runnable { back = 0; draw(animate = true) }
    private val dim = Runnable { chrome.forEach { it.animate().alpha(0.25f).setDuration(400) } }
    private val watcher = object : Live.Watcher {
        override fun changed() = draw(animate = false)
    }

    var onClose: (() -> Unit)? = null

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val center = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(k.dp(36), 0, k.dp(36), 0)
            addView(prev, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = k.dp(18) })
            addView(now, LinearLayout.LayoutParams(-1, -2))
            addView(english, LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(10) })
        }
        val rotate = icon("↕") { turn() }
        val menuBtn = icon("☰") { toggleMenu() }
        val close = icon("✕") { dialog.dismiss() }
        val left = icon("‹") { browse(if (rtl) -1 else 1) }
        val right = icon("›") { browse(if (rtl) 1 else -1) }
        menu.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = k.round(0xcc1a1a1a.toInt(), 999)
            setPadding(k.dp(8), k.dp(4), k.dp(8), k.dp(4))
            addView(pill("A−") { resize(-SIZE_STEP) })
            addView(pill("A+") { resize(SIZE_STEP) })
            addView(pill("EN") { prefs.liveEnglish = !prefs.liveEnglish; draw(animate = false) })
        }
        chrome += listOf(rotate, menuBtn, close, left, right)
        val root = FrameLayout(act).apply {
            setBackgroundColor(Color.BLACK)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            addView(center, FrameLayout.LayoutParams(-1, -1))
            addView(rotate, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT))
            addView(menuBtn, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            addView(menu, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = k.dp(64) })
            addView(close, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT))
            addView(left, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.LEFT))
            addView(right, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.RIGHT))
            addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = k.dp(14) })
            // (a tap anywhere shows the buttons again; they dim by themselves)
            setOnClickListener { wake() }
            setPadding(k.dp(6), k.dp(6), k.dp(6), 0)
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
        }
        dialog.setOnShowListener { hideSystemBars() }
        dialog.setOnDismissListener {
            Live.unwatch(watcher)
            now.removeCallbacks(toLive)
            now.removeCallbacks(dim)
            act.requestedOrientation = before
            onClose?.invoke()
        }
    }

    fun show() {
        orient()
        Live.watch(watcher)
        draw(animate = false)
        dialog.show()
        wake()
    }

    /** New or changed lines (the Play tab calls it). */
    fun update() = draw(animate = true)

    private fun draw(animate: Boolean) {
        val ls = source().takeLast(MAX_LINES).filter { it.translated.isNotBlank() || it.original.isNotBlank() }
        val last = ls.lastOrNull()?.id ?: -1L
        if (last != newest && newest != -1L) back = 0            // (a new line: back to live)
        val fresh = last != newest
        newest = last
        val size = prefs.liveTextSize
        now.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        prev.setTextSize(TypedValue.COMPLEX_UNIT_SP, size * 0.62f)
        english.setTextSize(TypedValue.COMPLEX_UNIT_SP, (size * 0.45f).coerceAtLeast(12f))
        if (ls.isEmpty()) {
            prev.text = ""
            english.visibility = View.GONE
            val (head, body) = when (Live.state) {
                Live.State.READING -> "وصل شد ✓" to "بازی را روی تلویزیون ادامه دهید. هر وقت شخصیت‌ها حرف بزنند، زیرنویس فارسی همین‌جا می‌آید. زیرنویس (Subtitles) بازی باید روشن باشد."
                Live.State.STARTING, Live.State.CONNECTING -> "در حال وصل شدن…" to "چند لحظه صبر کنید؛ کنسول باید روشن و روی همان وای‌فای باشد."
                else -> "ترجمه خاموش است" to "این صفحه را ببندید و «شروع ترجمه» را بزنید."
            }
            prev.text = ""
            now.text = head
            now.setTextSize(TypedValue.COMPLEX_UNIT_SP, size * 0.9f)
            prev.visibility = View.GONE
            english.text = body
            english.textDirection = View.TEXT_DIRECTION_RTL
            english.setTextColor(0xffd0d0d0.toInt())
            english.setTextSize(TypedValue.COMPLEX_UNIT_SP, (size * 0.6f).coerceAtLeast(15f))
            english.visibility = View.VISIBLE
        } else {
            back = back.coerceIn(0, ls.size - 1)
            val i = ls.size - 1 - back
            val cur = ls[i]
            val before = ls.getOrNull(i - 1)
            prev.visibility = if (before != null) View.VISIBLE else View.GONE
            prev.text = speakers(before?.translated?.ifBlank { before.original }.orEmpty(), dim = true)
            now.text = speakers(cur.translated.ifBlank { "…" }, dim = false)
            english.textDirection = View.TEXT_DIRECTION_LTR
            english.setTextColor(0xff9a9a9a.toInt())
            english.text = cur.original
            english.visibility = if (prefs.liveEnglish && cur.original.isNotBlank()) View.VISIBLE else View.GONE
            if (animate && fresh && back == 0) {
                now.alpha = 0f
                now.translationY = k.dp(8).toFloat()
                now.animate().alpha(1f).translationY(0f).setDuration(180).start()
            }
        }
        status.text = statusText(ls.size)
    }

    /**
     * The speaker's name at the start of a line ("لوسیا: …", the game's Speaker Names) in its own colour, a
     * little smaller: each character always the same colour, so who is talking shows at a glance.
     */
    private fun speakers(text: String, dim: Boolean): CharSequence {
        val out = SpannableStringBuilder()
        text.split('\n').forEachIndexed { n, line ->
            if (n > 0) out.append('\n')
            val m = LABEL.find(line)
            val name = m?.groupValues?.get(1)?.trim()
            if (m == null || name.isNullOrEmpty() || name.any { it.isDigit() } || name.split(' ').size > 3) {
                out.append(line)
                return@forEachIndexed
            }
            val start = out.length
            out.append(name).append(": ")
            val color = PALETTE[Math.floorMod(name.lowercase().hashCode(), PALETTE.size)]
            out.setSpan(ForegroundColorSpan(if (dim) (color and 0x00ffffff) or 0x99000000.toInt() else color), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.setSpan(RelativeSizeSpan(0.8f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.append(line.substring(m.range.last + 1).trimStart())
        }
        return out
    }

    private fun statusText(n: Int): String {
        val st = when (Live.state) {
            Live.State.READING -> if (Live.cantDisplay) "وصل است · کنسول این صفحه را نشان نمی‌دهد" else "وصل است · در حال خواندن"
            Live.State.STARTING, Live.State.CONNECTING -> "در حال وصل شدن"
            Live.State.FAILED -> "قطع شد" + (Live.detail?.let { " ($it)" } ?: "")
            Live.State.ENDED -> "متوقف شد"
            Live.State.IDLE -> "ترجمه خاموش است"
        }
        val pos = if (back > 0) " · جمله‌ی قبلی ($back)" else ""
        return "$st · $n جمله$pos"
    }

    /** ‹ ›: one line further back (+1) or forward (−1); live again by itself after ten seconds. */
    private fun browse(by: Int) {
        back = (back + by).coerceAtLeast(0)
        draw(animate = false)
        now.removeCallbacks(toLive)
        if (back > 0) now.postDelayed(toLive, 10_000)
        wake()
    }

    private fun toggleMenu() {
        menu.visibility = if (menu.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        wake()
    }

    private fun wake() {
        chrome.forEach { it.animate().cancel(); it.alpha = 0.8f }
        now.removeCallbacks(dim)
        now.postDelayed(dim, 3500)
    }

    private fun resize(by: Float) {
        prefs.liveTextSize = (prefs.liveTextSize + by).coerceIn(MIN_SIZE, MAX_SIZE)
        draw(animate = false)
        wake()
    }

    private fun turn() {
        prefs.liveRotation = when (prefs.liveRotation) {
            "auto" -> "landscape"
            "landscape" -> "portrait"
            else -> "auto"
        }
        orient()
        wake()
    }

    private fun orient() {
        act.requestedOrientation = when (prefs.liveRotation) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
    }

    private fun hideSystemBars() {
        val w = dialog.window ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            w.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    private fun text(color: Int, light: Boolean) = TextView(act).apply {
        setTextColor(color)
        typeface = if (light) fontLight else font
        gravity = Gravity.CENTER
        setLineSpacing(0f, 1.25f)
        textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
    }

    private fun icon(s: String, click: () -> Unit) = TextView(act).apply {
        text = s
        setTextColor(0xffbdbdbd.toInt())
        textSize = 26f
        gravity = Gravity.CENTER
        minWidth = k.dp(56)
        minHeight = k.dp(56)
        alpha = 0.8f
        textDirection = View.TEXT_DIRECTION_LTR
        isClickable = true
        setOnClickListener { click() }
    }

    private fun pill(s: String, click: () -> Unit) = TextView(act).apply {
        text = s
        setTextColor(Color.WHITE)
        textSize = 15f
        typeface = font
        gravity = Gravity.CENTER
        minWidth = k.dp(52)
        minHeight = k.dp(44)
        textDirection = View.TEXT_DIRECTION_LTR
        isClickable = true
        setOnClickListener { click() }
    }

    companion object {
        const val MIN_SIZE = 16f
        const val MAX_SIZE = 72f
        const val SIZE_STEP = 4f
        /** at most this many lines kept to go back through */
        const val MAX_LINES = 30
        /** a short name and a colon at a line's start (Persian or Latin colon) */
        private val LABEL = Regex("^\\s*([^:：\\n«»\"]{1,24})\\s*[:：]")
        /** the speakers' colours: yellow, orange, sky, green, pink, lilac */
        private val PALETTE = intArrayOf(0xffffd54f.toInt(), 0xffffa94d.toInt(), 0xff6ec6ff.toInt(), 0xff8be28b.toInt(), 0xffff8fc8.toInt(), 0xffc5a3ff.toInt())
    }
}
