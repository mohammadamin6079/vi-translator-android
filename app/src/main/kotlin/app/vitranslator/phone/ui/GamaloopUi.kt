package app.vitranslator.phone.ui

import android.app.AlertDialog
import android.view.inputmethod.InputMethodManager
import android.view.WindowManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.text.InputType
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import app.vitranslator.phone.gamaloop.Gamaloop

/**
 * GAMALOOP's screens around the customer's account (v1.1: sign-in with the mobile number, no activation
 * codes): the sign-in (the site's own SMS login: mobile + CAPTCHA, then the code), the one-tap sign-in
 * from the shop app (gamaloop-subtitle://login?assertion=…), and the box on the Translator screen (the
 * number, the credit left, top-up, sign-out).
 */
object GamaloopUi {
    /** where credit is bought (the account's "subtitle" page on the site) */
    const val SHOP = "https://gamaloop.com/my-account/gamaloop-subtitle/"

    private const val SHOP_PKG = "com.gamaloop.app"
    @Volatile private var lastHandoff = 0L

    /** Is the shop app (where the customer is already signed in) on this phone? */
    fun shopInstalled(h: Host): Boolean = try {
        @Suppress("DEPRECATION") h.act.packageManager.getPackageInfo(SHOP_PKG, 0); true
    } catch (e: Exception) { false }

    /**
     * Sign-in without typing the number again: the shop app is opened at gamaloop://subtitle?handoff=1,
     * fetches a fresh assertion and opens this app with gamaloop-subtitle://login?assertion=….
     * Falls back to the SMS sign-in when the shop app is missing, or it was just tried and came back empty.
     */
    fun signIn(h: Host, done: () -> Unit = {}) {
        val now = System.currentTimeMillis()
        if (shopInstalled(h) && now - lastHandoff > 45_000) {
            lastHandoff = now
            try {
                h.act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("gamaloop://subtitle?handoff=1")).setPackage(SHOP_PKG)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Toast.makeText(h.act, "ورود با حساب اپ گامالوپ…", Toast.LENGTH_SHORT).show()
                return
            } catch (e: Exception) { /* fall through */ }
        }
        login(h, done)
    }

    /** The shop app's hand-over ([intent]). True when the intent had one. */
    fun takeCode(h: Host, intent: Intent?): Boolean {
        val data = intent?.data?.takeIf { it.scheme == "gamaloop-subtitle" }
        val hadCode = intent?.getStringExtra("gamaloop_code") != null || data?.host == "activate"
        val assertion = data?.takeIf { it.host == "login" }?.getQueryParameter("assertion")
        intent?.removeExtra("gamaloop_code")
        if (data != null) intent?.data = null
        if (assertion != null) {
            h.io {
                val err = Gamaloop.serverLogin(assertion)
                h.ui {
                    if (err == null) {
                        Toast.makeText(h.act, "وارد حساب ${Gamaloop.phone()} شدید ✓", Toast.LENGTH_LONG).show()
                        check(h, quiet = true)
                    } else {
                        Toast.makeText(h.act, err, Toast.LENGTH_LONG).show()
                        login(h)
                    }
                }
            }
            return true
        }
        if (hadCode) {
            Toast.makeText(h.act, "کد فعال‌سازی دیگر لازم نیست؛ با شماره‌ی موبایل وارد شوید.", Toast.LENGTH_LONG).show()
            if (!Gamaloop.loggedIn()) signIn(h)
            return true
        }
        return false
    }

    /** On start: the sign-in when not signed in, else the account checked quietly. */
    fun askIfMissing(h: Host) {
        if (!Gamaloop.loggedIn()) signIn(h)
        else check(h, quiet = true)
    }

    /** The account checked on the server; [done] on the main thread after. [quiet]: only a problem is said. */
    fun check(h: Host, quiet: Boolean, done: () -> Unit = {}) {
        h.io {
            val s = Gamaloop.ping()
            Gamaloop.refreshCatalog()
            h.ui {
                when {
                    s.loggedOut -> {
                        s.error?.let { Toast.makeText(h.act, it, Toast.LENGTH_LONG).show() }
                        signIn(h, done)
                        return@ui
                    }
                    s.ok && !quiet -> Toast.makeText(h.act, "حساب گامالوپ فعال است ✓", Toast.LENGTH_LONG).show()
                    !s.ok && s.error != null -> Toast.makeText(h.act, s.error, Toast.LENGTH_LONG).show()
                    s.noCredit -> Toast.makeText(h.act, "اعتبار حساب شما تمام شده است. حساب را شارژ کنید.", Toast.LENGTH_LONG).show()
                }
                s.message?.let { if (!quiet) Toast.makeText(h.act, it, Toast.LENGTH_LONG).show() }
                done()
            }
        }
    }

    // ------------------------------------------------------------------ the sign-in

    /** The sign-in: mobile (+ CAPTCHA) → SMS code → signed in. [done] after signing in. */
    fun login(h: Host, done: () -> Unit = {}) {
        val k = h.k
        val body = LinearLayout(h.act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(k.dp(22), k.dp(8), k.dp(22), k.dp(4))
        }
        val dlg = AlertDialog.Builder(h.act)
            .setTitle("ورود به گامالوپ")
            .setView(body)
            .setNegativeButton("بعداً", null)
            .create()
        dlg.show()
        // AlertDialog هنگام ساخت، چون کادر متنی هنوز در body نبود، کیبورد را برای این پنجره خاموش کرده بود
        // (FLAG_ALT_FOCUSABLE_IM). این پرچم‌ها برداشته می‌شوند تا کیبورد بیاید.
        dlg.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        mobileStep(h, dlg, body, "", done)
    }

    /** فوکوس روی کادر و باز کردن کیبورد. */
    private fun focusKeyboard(v: EditText) {
        v.post {
            v.requestFocus()
            (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun ltrInput(h: Host, hint: String, digits: Boolean) = EditText(h.act).apply {
        this.hint = hint
        inputType = if (digits) InputType.TYPE_CLASS_PHONE else InputType.TYPE_CLASS_TEXT
        textDirection = View.TEXT_DIRECTION_LTR
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        isSingleLine = true
        textSize = h.k.base + 2f
    }

    private fun lp(h: Host, top: Int = 12) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = h.k.dp(top) }

    private fun mobileStep(h: Host, dlg: AlertDialog, body: LinearLayout, mobile0: String, done: () -> Unit) {
        val k = h.k
        body.removeAllViews()
        body.addView(k.muted("با شماره‌ی موبایل خود وارد شوید (همان حساب سایت و اپ فروشگاه گامالوپ). اگر حساب ندارید، با همین کار ساخته می‌شود.", small = true))
        val mobile = ltrInput(h, "09xxxxxxxxx", true).apply { setText(mobile0) }
        body.addView(mobile, lp(h))
        focusKeyboard(mobile)
        val cap = ImageView(h.act).apply { adjustViewBounds = true; visibility = View.GONE }
        val capIn = ltrInput(h, "عدد داخل تصویر", true).apply { visibility = View.GONE }
        body.addView(cap, LinearLayout.LayoutParams(-1, k.dp(70)).apply { topMargin = k.dp(12) })
        body.addView(capIn, lp(h, 8))
        val msg = k.callout("", k.err).apply { visibility = View.GONE }
        body.addView(msg, lp(h, 8))
        val go = k.button("ارسال کد تأیید", primary = true) {}
        body.addView(go, lp(h, 14))

        fun showErr(e: String?) {
            msg.text = e ?: ""
            msg.visibility = if (e.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        fun loadCaptcha() {
            h.io {
                val (img, err) = Gamaloop.siteCaptcha()
                h.ui {
                    if (img == null) { showErr(err); return@ui }
                    if (img.isEmpty()) { cap.visibility = View.GONE; capIn.visibility = View.GONE; return@ui }
                    try {
                        val b = Base64.decode(img.substringAfter("base64,"), Base64.DEFAULT)
                        cap.setImageBitmap(BitmapFactory.decodeByteArray(b, 0, b.size))
                        cap.visibility = View.VISIBLE
                        capIn.visibility = View.VISIBLE
                        capIn.setText("")
                    } catch (e: Exception) {
                        showErr("تصویر امنیتی باز نشد؛ دوباره امتحان کنید.")
                    }
                }
            }
        }
        cap.setOnClickListener { loadCaptcha() }
        loadCaptcha()
        go.setOnClickListener {
            val m = faToEn(mobile.text.toString()).replace(Regex("\\D"), "")
            if (!Regex("^09\\d{9}$").matches(m)) { showErr("شماره‌ی موبایل را درست وارد کنید (مثل 09121234567)."); return@setOnClickListener }
            go.isEnabled = false
            showErr(null)
            h.io {
                val st = Gamaloop.siteStart(m, faToEn(capIn.text.toString()))
                h.ui {
                    go.isEnabled = true
                    if (st.error != null) {
                        showErr(st.error)
                        loadCaptcha()
                    } else codeStep(h, dlg, body, m, st, done)
                }
            }
        }
    }

    private fun codeStep(h: Host, dlg: AlertDialog, body: LinearLayout, mobile: String, step: Gamaloop.Step, done: () -> Unit) {
        val k = h.k
        body.removeAllViews()
        body.addView(k.muted("کد تأیید به $mobile پیامک شد. آن را وارد کنید.", small = true))
        val code = ltrInput(h, "کد تأیید", true)
        body.addView(code, lp(h))
        focusKeyboard(code)
        val msg = k.callout("", k.err).apply { visibility = View.GONE }
        body.addView(msg, lp(h, 8))
        val go = k.button("ورود", primary = true) {}
        body.addView(go, lp(h, 14))
        val purpose = step.purpose
        val row = k.row(
            k.grow(k.button("ارسال دوباره‌ی کد") {
                h.io {
                    val st = Gamaloop.siteResend(mobile, purpose)
                    h.ui {
                        if (st.error != null) { msg.text = st.error; msg.visibility = View.VISIBLE }
                        else Toast.makeText(h.act, "کد دوباره فرستاده شد.", Toast.LENGTH_SHORT).show()
                    }
                }
            }),
            k.grow(k.button("تغییر شماره") { mobileStep(h, dlg, body, mobile, done) }),
            gap = 10,
        )
        body.addView(row, lp(h, 10))
        go.setOnClickListener {
            val c = faToEn(code.text.toString()).replace(Regex("\\D"), "")
            if (c.length < 4) { msg.text = "کد تأیید را کامل وارد کنید."; msg.visibility = View.VISIBLE; return@setOnClickListener }
            go.isEnabled = false
            msg.visibility = View.GONE
            h.io {
                val st = Gamaloop.siteVerify(mobile, c, purpose)
                h.ui {
                    go.isEnabled = true
                    if (st.next == "done") {
                        dlg.dismiss()
                        Toast.makeText(h.act, "وارد حساب ${Gamaloop.phone()} شدید ✓", Toast.LENGTH_LONG).show()
                        check(h, quiet = true, done)
                    } else {
                        msg.text = st.error ?: "ورود کامل نشد."
                        msg.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun faToEn(s: String) = s.map {
        when (it) {
            in '۰'..'۹' -> '0' + (it - '۰')
            in '٠'..'٩' -> '0' + (it - '٠')
            else -> it
        }
    }.joinToString("")

    private fun faDigits(s: String) = s.map { if (it in '0'..'9') '۰' + (it - '0') else it }.joinToString("")

    private fun open(h: Host, url: String) {
        try {
            h.act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(h.act, url, Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ the Translator screen's box

    /** The Translator screen's service part: the account, its credit, top-up and sign-out. */
    fun servicePart(p: Panel, add: (View) -> Unit) {
        val h = p.h
        val k = h.k
        val s = Gamaloop.lastStatus()
        val signed = Gamaloop.loggedIn()
        add(k.section("حساب گامالوپ"))
        val rows = k.column()
        if (!signed) {
            rows.addView(k.text("وارد حساب نشده‌اید", k.base, k.warn, k.bold))
            rows.addView(k.muted("برای زیرنویس، با شماره‌ی موبایل وارد شوید. هر جمله‌ی زیرنویس از اعتبار حساب کم می‌کند؛ اعتبار را از سایت یا اپ فروشگاه گامالوپ بخرید.", small = true))
            rows.addView(k.row(
                k.grow(k.button(if (shopInstalled(h)) "ورود با اپ گامالوپ" else "ورود با شماره‌ی موبایل", primary = true) {
                    lastHandoff = 0L; signIn(h) { p.refresh() }
                }),
                gap = 10,
            ).apply { layoutParams = lp(h) })
        } else {
            rows.addView(k.text(Gamaloop.phone(), k.base + 1f, k.text, k.bold).apply { textDirection = View.TEXT_DIRECTION_LTR; textAlignment = View.TEXT_ALIGNMENT_VIEW_START })
            rows.addView(k.text("اعتبار: ${faDigits("%,d".format(s.balance))}", k.base + 3f,
                if (s.noCredit || s.balance < 0) k.err else if (s.low) k.warn else k.ok, k.bold).apply { layoutParams = lp(h, 6) })
            if (s.low && !s.noCredit) rows.addView(k.muted("اعتبار رو به اتمام است.", small = true))
            Gamaloop.stopped?.let { rows.addView(k.callout(it, k.err).apply { layoutParams = lp(h, 8) }) }
            s.error?.takeIf { it != Gamaloop.stopped }?.let { rows.addView(k.callout(it, k.err).apply { layoutParams = lp(h, 8) }) }
            s.message?.let { rows.addView(k.callout(it, k.warn).apply { layoutParams = lp(h, 8) }) }
            if (!s.activeHere || Gamaloop.stopped?.contains("دستگاه دیگری") == true) {
                rows.addView(k.button("ادامه‌ی زیرنویس روی همین گوشی", primary = true) {
                    h.io { Gamaloop.startHere(); h.ui { p.refresh() } }
                }.apply { layoutParams = lp(h) })
            }
            rows.addView(k.row(
                k.grow(k.button("شارژ حساب", primary = s.low || s.noCredit) {
                    // (one tap: the browser is signed into the same account, no SMS again)
                    h.io { val u = Gamaloop.topupLink() ?: SHOP; h.ui { open(h, u) } }
                }),
                k.grow(k.button("به‌روزرسانی") { check(h, quiet = true) { p.refresh() } }),
                gap = 10,
            ).apply { layoutParams = lp(h) })
            rows.addView(k.button("خروج از حساب") {
                AlertDialog.Builder(h.act).setMessage("از حساب ${Gamaloop.phone()} روی این گوشی خارج می‌شوید.")
                    .setPositiveButton("خروج") { _, _ -> h.io { Gamaloop.logout(); h.ui { p.refresh() } } }
                    .setNegativeButton("انصراف", null).show()
            }.apply { layoutParams = lp(h, 8) })
        }
        add(k.box(14, rows).apply { layoutParams = lp(h) })

        add(k.section("ترتیب ترجمه"))
        add(k.muted(
            "۱. حافظه‌ی زیرنویس سایت گامالوپ: پیش از شروع، زیرنویس‌های آماده‌ی بازی دانلود می‌شود و خط‌های آشنا فوراً نشان داده می‌شوند.\n" +
                "۲. هوش مصنوعی سایت: خط‌های تازه از طریق سرور گامالوپ ترجمه می‌شوند.\n" +
                "۳. هر جمله‌ی نشان‌داده‌شده از اعتبار حساب کم می‌کند (تکرار همان جمله در چند دقیقه رایگان است).\n\n" +
                "حافظه‌ی این بازی روی گوشی: ${faDigits(Gamaloop.memorySize().toString())} خط",
            small = true,
        ))
    }
}
