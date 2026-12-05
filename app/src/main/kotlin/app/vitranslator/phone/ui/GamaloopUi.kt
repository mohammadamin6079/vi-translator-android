package app.vitranslator.phone.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import app.vitranslator.phone.gamaloop.Gamaloop

/**
 * GAMALOOP's screens around the activation code: asking for it, taking it from the shop app (the
 * GAMALOOP app hands it over: gamaloop-subtitle://activate?code=GAMA-… or the "gamaloop_code" extra),
 * and the box on the Translator screen (the code, its subscription and the AI tokens left).
 */
object GamaloopUi {
    /** where a subscription is bought */
    const val SHOP = "https://gamaloop.com"

    /** The shop app's code ([intent]), saved and checked. True when the intent had one. */
    fun takeCode(h: Host, intent: Intent?): Boolean {
        val code = intent?.getStringExtra("gamaloop_code")
            ?: intent?.data?.takeIf { it.scheme == "gamaloop-subtitle" }?.getQueryParameter("code")
            ?: return false
        intent?.removeExtra("gamaloop_code")
        intent?.data = null
        if (!Gamaloop.validCode(code)) {
            Toast.makeText(h.act, "کدی که از اپ گامالوپ آمد معتبر نیست.", Toast.LENGTH_LONG).show()
            return true
        }
        if (code.trim().uppercase() == Gamaloop.code()) return true
        Gamaloop.setCode(code)
        check(h, quiet = false)
        return true
    }

    /** On the first start (no code yet): asks for one. */
    fun askIfMissing(h: Host) {
        if (Gamaloop.code().isEmpty()) ask(h)
        else check(h, quiet = true)
    }

    /** The code checked on the server; [done] on the main thread after. [quiet]: only a problem is said. */
    fun check(h: Host, quiet: Boolean, done: () -> Unit = {}) {
        h.io {
            val s = Gamaloop.ping()
            Gamaloop.refreshCatalog()
            h.ui {
                when {
                    s.ok && !quiet -> Toast.makeText(h.act, "گامالوپ فعال شد ✓", Toast.LENGTH_LONG).show()
                    !s.ok && s.error != null -> Toast.makeText(h.act, s.error, Toast.LENGTH_LONG).show()
                }
                s.message?.let { if (!quiet) Toast.makeText(h.act, it, Toast.LENGTH_LONG).show() }
                done()
            }
        }
    }

    /** The dialog for typing (or pasting) the activation code. */
    fun ask(h: Host, done: () -> Unit = {}) {
        val k = h.k
        val input = EditText(h.act).apply {
            setText(Gamaloop.code())
            hint = "GAMA-XXXX-XXXX-…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            textDirection = View.TEXT_DIRECTION_LTR
            isSingleLine = true
        }
        val box = LinearLayout(h.act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(k.dp(22), k.dp(8), k.dp(22), 0)
            addView(k.muted("کد فعال‌سازی را از سایت یا اپ فروشگاه گامالوپ بگیرید و اینجا وارد کنید. زیرنویس‌های آماده و هوش مصنوعی سایت با همین کد کار می‌کنند و کلید شخصی لازم نیست.", small = true))
            addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) })
        }
        AlertDialog.Builder(h.act)
            .setTitle("فعال‌سازی گامالوپ")
            .setView(box)
            .setPositiveButton("فعال‌سازی") { _, _ ->
                val c = input.text.toString().trim().uppercase()
                if (!Gamaloop.validCode(c)) {
                    Toast.makeText(h.act, "این کد درست نیست؛ باید با GAMA- شروع شود.", Toast.LENGTH_LONG).show()
                    ask(h, done)
                    return@setPositiveButton
                }
                Gamaloop.setCode(c)
                check(h, quiet = false, done)
            }
            .setNeutralButton("خرید اشتراک") { _, _ ->
                try {
                    h.act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SHOP)))
                } catch (e: Exception) {
                    Toast.makeText(h.act, SHOP, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("بعداً", null)
            .show()
    }

    private fun faDigits(s: String) = s.map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")

    /** The Translator screen's service part: the site's subtitles and AI, with the code's state. */
    fun servicePart(p: Panel, add: (View) -> Unit) {
        val h = p.h
        val k = h.k
        val s = Gamaloop.lastStatus()
        val code = Gamaloop.code()
        add(k.section("سرویس ترجمه‌ی گامالوپ"))
        val rows = k.column()
        rows.addView(k.text(
            if (code.isEmpty()) "کد فعال‌سازی وارد نشده است" else if (s.ok) "فعال ✓" else "بررسی نشده",
            k.base, if (code.isEmpty()) k.warn else if (s.ok) k.ok else k.text, k.bold))
        if (code.isNotEmpty()) rows.addView(k.muted(code, small = true).apply { textDirection = View.TEXT_DIRECTION_LTR; textAlignment = View.TEXT_ALIGNMENT_VIEW_START })
        if (s.ok) {
            if (s.expiresAt > 0) {
                val days = ((s.expiresAt * 1000 - System.currentTimeMillis()) / 86_400_000L).coerceAtLeast(0)
                rows.addView(k.muted("اعتبار اشتراک: ${faDigits(days.toString())} روز دیگر", small = true))
            }
            rows.addView(k.muted(when {
                !s.ai -> "هوش مصنوعی سایت برای این کد خاموش است."
                s.tokensLeft < 0 -> "توکن هوش مصنوعی: بدون سقف"
                else -> "توکن هوش مصنوعی باقی‌مانده: ${faDigits("%,d".format(s.tokensLeft))}"
            }, small = true))
        }
        s.error?.let { rows.addView(k.callout(it, k.err).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(8) } }) }
        s.message?.let { rows.addView(k.callout(it, k.warn).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(8) } }) }
        rows.addView(k.row(
            k.grow(k.button(if (code.isEmpty()) "وارد کردن کد" else "تغییر کد", primary = code.isEmpty()) { ask(h) { p.refresh() } }),
            k.grow(k.button("به‌روزرسانی") { check(h, quiet = true) { p.refresh() } }),
            gap = 10,
        ).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })
        add(k.box(14, rows).apply { layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(12) } })

        add(k.section("ترتیب ترجمه"))
        add(k.muted(
            "۱. حافظه‌ی زیرنویس سایت گامالوپ: پیش از شروع، زیرنویس‌های آماده‌ی بازی دانلود می‌شود و خط‌های آشنا فوراً نشان داده می‌شوند.\n" +
                "۲. هوش مصنوعی سایت: خط‌های تازه با کد فعال‌سازی شما از طریق سرور گامالوپ ترجمه می‌شوند (بدون کلید شخصی).\n" +
                "۳. ترجمه‌های تازه خودکار به سایت فرستاده می‌شوند تا برای همه آماده باشند.\n\n" +
                "حافظه‌ی این بازی روی گوشی: ${faDigits(Gamaloop.memorySize().toString())} خط",
            small = true,
        ))
    }
}
