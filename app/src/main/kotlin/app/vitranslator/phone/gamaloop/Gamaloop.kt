package app.vitranslator.phone.gamaloop

import android.content.Context
import android.util.Log
import app.vitranslator.core.DeviceTranslation
import app.vitranslator.core.DeviceTranslator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * GAMALOOP: the app's link to the GAMALOOP server (the same one the desktop app uses).
 *
 *  - v1.1: the customer's account (their mobile number) is the key to everything: subtitles, AI and the ping.
 *    Sign-in: the site's own SMS login (gamaloop.com, the shop app's API) → a signed "assertion" from the
 *    site → this device's token from the server (GLA-…). Each subtitle line uses the account's credit.
 *  - before translating starts, the game's subtitle memory is downloaded from the site ([prepare])
 *  - each line: the site's memory first, then the site's AI (through the server, with the code: the
 *    customer has no key of their own); the new translations go back to the site in the background
 *  - the PS5 account ID from just an Online ID ([psnLookup])
 *
 * The core calls [translator] for every line its own memory doesn't know (its "local" service).
 */
object Gamaloop {
    /** The GAMALOOP server. */
    const val BASE = "https://api.gamaloop.com"

    /** The site's app API (the shop app's sign-in: mobile, CAPTCHA, SMS code). */
    const val SITE_API = "https://gamaloop.com/wp-json/gamaloop-app/v1"

    private const val TAG = "Gamaloop"
    private lateinit var ctx: Context
    private val prefs get() = ctx.getSharedPreferences("gamaloop", Context.MODE_PRIVATE)

    fun init(context: Context) {
        ctx = context.applicationContext
        // (the site's anti-bot clearance is a cookie: kept for the sign-in requests)
        if (java.net.CookieHandler.getDefault() == null) java.net.CookieHandler.setDefault(java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL))
        prefs.edit().remove("code").apply() // (v1.0's activation codes are gone)
        catalog() // (the AI's kind, from the kept list)
        loaded = prefs.getString("game", "") ?: ""
        if (loaded.isNotEmpty()) loadMemory(loaded)
    }

    // ------------------------------------------------------------------ the account (mobile number)

    /** this device's token on the server (GLA-…), "" when not signed in */
    fun code(): String = prefs.getString("token", "") ?: ""

    /** the signed-in mobile (09…) */
    fun phone(): String = prefs.getString("phone", "") ?: ""

    fun loggedIn() = code().startsWith("GLA-")

    private fun deviceId(): String = prefs.getString("device_id", null) ?: java.util.UUID.randomUUID().toString().also {
        prefs.edit().putString("device_id", it).apply()
    }

    /** Signs out here (and tells the server, if it can). Blocking. */
    fun logout() {
        if (loggedIn()) try {
            http("POST", "/v1/auth/logout", JSONObject(), timeout = 5_000)
        } catch (e: Exception) {
            Log.w(TAG, "logout", e)
        }
        clearAccount()
    }

    private fun clearAccount() {
        prefs.edit().remove("token").remove("phone").remove("ok").remove("balance").remove("err").remove("msg").apply()
        stopped = null
    }

    /** what the server last said about the account */
    data class Status(
        val ok: Boolean, val balance: Long, val low: Boolean, val noCredit: Boolean, val blocked: Boolean,
        val activeHere: Boolean, val message: String?, val error: String?, val loggedOut: Boolean = false,
    )

    fun lastStatus() = Status(
        prefs.getBoolean("ok", false), prefs.getLong("balance", 0), prefs.getBoolean("low", false),
        prefs.getBoolean("no_credit", false), prefs.getBoolean("blocked", false), true,
        prefs.getString("msg", null), prefs.getString("err", null),
    )

    private fun statusOf(st: Int, j: JSONObject): Status {
        val err = j.optString("error")
        if (st == 401 && err in setOf("logged_out_elsewhere", "logged_out", "bad_token", "codes_disabled", "invalid_or_inactive_code")) {
            clearAccount()
            return Status(false, 0, false, false, false, true, null, deny(st, j), loggedOut = true)
        }
        val s = if (st == 200) Status(
            true, j.optLong("balance", 0), j.optBoolean("low"), j.optBoolean("no_credit"), j.optBoolean("blocked"),
            j.optBoolean("active_here", true), j.optString("msg").ifEmpty { null }, null,
        ) else Status(false, prefs.getLong("balance", 0), false, st == 402, st == 403, st != 409, null, deny(st, j))
        prefs.edit().putBoolean("ok", s.ok).putLong("balance", s.balance).putBoolean("low", s.low)
            .putBoolean("no_credit", s.noCredit).putBoolean("blocked", s.blocked)
            .putString("msg", s.message).putString("err", s.error).apply()
        stopped = when {
            s.blocked -> deny(403, JSONObject().put("error", "account_blocked"))
            s.noCredit -> deny(402, JSONObject().put("error", "no_credit"))
            st == 409 -> s.error
            else -> null
        }
        return s
    }

    /** POST /v1/ping: the account's credit and state. Blocking. */
    fun ping(game: String = loaded): Status {
        if (!loggedIn()) return Status(false, 0, false, false, false, true, null, "وارد حساب نشده‌اید.", loggedOut = true)
        val (st, body) = try {
            http("POST", "/v1/ping", JSONObject().put("game", game).put("version", version()).put("platform", "android")
                .put("translating", app.vitranslator.phone.App.reader != null), timeout = 8_000)
        } catch (e: Exception) {
            return lastStatus().copy(error = "سرور گامالوپ در دسترس نیست. اینترنت را بررسی کنید.")
        }
        return statusOf(st, json(body))
    }

    /** POST /v1/session/start: translating on this device (another of the account's devices stops). Blocking. */
    fun startHere(game: String = loaded): Status = try {
        val (st, body) = http("POST", "/v1/session/start", JSONObject().put("game", game), timeout = 8_000)
        statusOf(st, json(body))
    } catch (e: Exception) {
        lastStatus().copy(error = "سرور گامالوپ در دسترس نیست. اینترنت را بررسی کنید.")
    }

    /** POST /v1/topup-link: a one-time link that signs the browser into the site's top-up page (no SMS again). */
    fun topupLink(): String? = try {
        val (st, body) = http("POST", "/v1/topup-link", JSONObject(), timeout = 8_000)
        json(body).optString("url").takeIf { st == 200 && it.startsWith("https://") }
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------ signing in (the site's SMS login)

    /** a step of the sign-in: next = "otp" (the SMS code was sent), "done", or an [error] */
    data class Step(val next: String = "", val purpose: String = "login", val resendAfter: Int = 0, val error: String? = null)

    @Volatile
    private var loginSession = ""

    /** POST /auth/captcha: (data: URI of the CAPTCHA image or "" when the site asks none, error). Blocking. */
    fun siteCaptcha(): Pair<String?, String?> = try {
        loginSession = ""
        val (st, j) = site("POST", "/auth/captcha", JSONObject())
        if (st == 200) (if (j.optBoolean("enabled")) j.optString("image") else "") to null else null to siteError(st, j)
    } catch (e: Exception) {
        null to "سایت گامالوپ در دسترس نیست. اینترنت را بررسی کنید."
    }

    /** POST /auth/start {mobile, captcha}: the site sends the SMS code (or wants the password). Blocking. */
    fun siteStart(mobile: String, captcha: String): Step = try {
        val (st, j) = site("POST", "/auth/start", JSONObject().put("mobile", mobile).put("captcha", captcha))
        when {
            st != 200 -> Step(error = siteError(st, j))
            j.optString("next") == "password" -> siteRequestOtp(mobile) // (an account with a password: a code instead)
            else -> Step(j.optString("next"), j.optString("purpose", "login"), j.optInt("resend_after"))
        }
    } catch (e: Exception) {
        Step(error = "سایت گامالوپ در دسترس نیست. اینترنت را بررسی کنید.")
    }

    fun siteRequestOtp(mobile: String): Step = try {
        val (st, j) = site("POST", "/auth/otp/request", JSONObject().put("mobile", mobile))
        if (st == 200) Step(j.optString("next"), "login", j.optInt("resend_after")) else Step(error = siteError(st, j))
    } catch (e: Exception) {
        Step(error = "سایت گامالوپ در دسترس نیست. اینترنت را بررسی کنید.")
    }

    fun siteResend(mobile: String, purpose: String): Step = try {
        val (st, j) = site("POST", "/auth/otp/resend", JSONObject().put("mobile", mobile).put("purpose", purpose))
        if (st == 200) Step(j.optString("next"), purpose, j.optInt("resend_after")) else Step(error = siteError(st, j))
    } catch (e: Exception) {
        Step(error = "سایت گامالوپ در دسترس نیست. اینترنت را بررسی کنید.")
    }

    /**
     * POST /auth/otp/verify: the SMS code. A new mobile is registered on the site right away (with a random
     * password: the customer always signs in with a code). Then the site's assertion → this device's token.
     * Step("done") when signed in. Blocking.
     */
    fun siteVerify(mobile: String, code: String, purpose: String): Step = try {
        var (st, j) = site("POST", "/auth/otp/verify", JSONObject().put("mobile", mobile).put("code", code).put("purpose", purpose))
        if (st == 200 && j.optString("next") == "register") {
            val pw = java.util.UUID.randomUUID().toString().replace("-", "").take(20) + "Aa1"
            val r = site("POST", "/auth/register", JSONObject().put("mobile", mobile).put("password", pw))
            st = r.first
            j = r.second
        }
        val access = j.optString("access_token")
        when {
            st != 200 -> Step(error = siteError(st, j))
            access.isEmpty() -> Step(error = "ورود کامل نشد. دوباره امتحان کنید.")
            else -> {
                val (st2, a) = site("POST", "/me/subtitle/assertion", JSONObject(), appToken = access)
                // (the site session isn't needed after this: only the server's device token)
                try { site("POST", "/auth/logout", JSONObject(), appToken = access) } catch (e: Exception) { }
                if (st2 != 200) Step(error = siteError(st2, a))
                else serverLogin(a.optString("assertion"))?.let { Step(error = it) } ?: Step("done")
            }
        }
    } catch (e: Exception) {
        Step(error = "سایت گامالوپ در دسترس نیست. اینترنت را بررسی کنید.")
    }

    /** POST /v1/auth/login {assertion}: this device's token. null when signed in, else why not. Blocking. */
    fun serverLogin(assertion: String): String? = try {
        val (st, body) = http("POST", "/v1/auth/login", JSONObject().put("assertion", assertion).put("kind", "phone")
            .put("device_id", deviceId()).put("device_name", (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim()),
            timeout = 12_000, auth = false)
        val j = json(body)
        if (st == 200 && j.optString("token").startsWith("GLA-")) {
            prefs.edit().putString("token", j.optString("token")).putString("phone", j.optString("phone")).apply()
            statusOf(200, j)
            null
        } else deny(st, j)
    } catch (e: Exception) {
        "سرور گامالوپ در دسترس نیست. اینترنت را بررسی کنید."
    }

    private fun siteError(st: Int, j: JSONObject): String =
        j.optString("message").replace(Regex("<[^>]*>"), "").trim().ifEmpty { "پاسخ سایت: $st" }

    /** One request to the site's app API. (status, JSON) */
    private fun site(method: String, path: String, body: JSONObject?, appToken: String? = null): Pair<Int, JSONObject> {
        val c = URL(SITE_API + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.setRequestProperty("X-App-Platform", "android")
            c.setRequestProperty("X-App-Version", version())
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("User-Agent", "GAMALOOP-Subtitle-Android")
            if (loginSession.isNotEmpty()) c.setRequestProperty("X-Login-Session", loginSession)
            appToken?.let { c.setRequestProperty("X-App-Token", it) }
            if (body != null) {
                body.put("device", JSONObject().put("platform", "android").put("app_version", version()).put("app", "subtitle"))
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val st = c.responseCode
            val text = (if (st >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            val j = json(text)
            j.optString("session").takeIf { it.isNotEmpty() }?.let { loginSession = it }
            return st to j
        } finally {
            c.disconnect()
        }
    }

    // ------------------------------------------------------------------ credit used by lines from the memory

    /** why subtitles stop now (no credit, account blocked, another device): null = they don't */
    @Volatile
    var stopped: String? = null
        private set

    private val used = LinkedBlockingQueue<String>()

    @Volatile
    private var usageOn = false

    /** a line shown from the memory (or a term): reported to the server, which takes its credit */
    private fun used(text: String) {
        if (!loggedIn()) return
        used.offer(text.trim())
        if (usageOn) return
        synchronized(this) {
            if (usageOn) return
            usageOn = true
        }
        Thread({
            while (true) {
                val first = used.poll(30, TimeUnit.SECONDS) ?: continue
                Thread.sleep(3_000)
                val batch = mutableListOf(first)
                used.drainTo(batch, 299)
                try {
                    val (st, body) = http("POST", "/v1/usage", JSONObject().put("game", loaded).put("lines", JSONArray(batch)), timeout = 10_000)
                    if (st >= 500) batch.forEach { used.offer(it) } else statusOf(st, json(body))
                } catch (e: Exception) {
                    batch.forEach { used.offer(it) }
                    Thread.sleep(20_000)
                }
            }
        }, "gamaloop-usage").apply { isDaemon = true }.start()
    }

    /** the server's refusal, in Persian */
    private fun deny(st: Int, j: JSONObject): String = j.optString("message").ifEmpty {
        when (j.optString("error")) {
            "no_credit" -> "اعتبار حساب شما تمام شده است. برای ادامه، حساب را شارژ کنید."
            "busy_elsewhere" -> "زیرنویس الان روی دستگاه دیگری از حساب شما فعال است."
            "account_blocked" -> "این حساب مسدود شده است. با پشتیبانی تماس بگیرید."
            "ai_disabled" -> "دسترسی هوش مصنوعی این کد قطع شده است."
            "ai_tokens" -> "توکن هوش مصنوعی شما تمام شده است."
            "ai_quota" -> "سهمیه‌ی روزانه‌ی هوش مصنوعی تمام شد."
            "ai_rate" -> "تعداد درخواست در دقیقه زیاد است."
            "ai_not_configured" -> "هوش مصنوعی سایت هنوز تنظیم نشده است."
            "game_not_listed" -> "این بازی در فهرست گامالوپ نیست."
            else -> "پاسخ سرور: $st"
        }
    }

    // ------------------------------------------------------------------ the games (from the site's panel)

    data class SiteGame(val slug: String, val title: String, val lines: Int)

    /** the site's game list, as last downloaded (empty: not downloaded yet) */
    fun catalog(): List<SiteGame> = parseCatalog(prefs.getString("catalog", "") ?: "")

    /** GET /v1/catalog (with its ETag): the list the admin panel controls. Blocking; the kept one on failure. */
    fun refreshCatalog(): List<SiteGame> {
        if (code().isEmpty()) return catalog()
        try {
            val (st, body) = http("GET", "/v1/catalog", etag = prefs.getString("catalog_etag", null), timeout = 8_000)
            if (st == 200) prefs.edit().putString("catalog", body).putString("catalog_etag", lastEtag).apply()
        } catch (e: Exception) {
            Log.w(TAG, "catalog", e)
        }
        return catalog()
    }

    private fun parseCatalog(body: String): List<SiteGame> = try {
        val j = JSONObject(body)
        aiFormat = j.optJSONObject("ai")?.optString("format")?.takeIf { it == "claude" } ?: "openai"
        val a = j.optJSONArray("games") ?: JSONArray()
        (0 until a.length()).map { a.getJSONObject(it) }.map { SiteGame(it.optString("slug"), it.optString("title"), it.optInt("lines")) }
    } catch (e: Exception) {
        emptyList()
    }

    /** the server's rule (slugify): the same on both sides */
    fun slugify(s: String): String = s.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').ifEmpty { "default" }

    private fun bare(s: String) = slugify(s).replace(Regex("[-_]"), "")

    /** the site's game for one of the app's games (its id "gta6", its name "GTA VI"), or null when the site doesn't list it */
    fun siteGame(id: String, name: String): SiteGame? {
        val keys = setOf(bare(id), bare(name))
        return catalog().firstOrNull { bare(it.slug) in keys || bare(it.title) in keys }
    }

    /** the slug the lines of the app's game [id] go under on the site */
    fun slugFor(id: String, name: String = id): String = siteGame(id, name)?.slug ?: slugify(id)

    // ------------------------------------------------------------------ the subtitle memory

    /** the game whose memory is loaded (a site slug) */
    @Volatile
    private var loaded = ""
    private val memory = ConcurrentHashMap<String, String>()

    /** the memory's keys by length, for [nearest]: only lines of about the same length are compared (each list locked by itself) */
    private val byLen = ConcurrentHashMap<Int, ArrayList<String>>()

    /** lines [nearest] found nothing for, since the memory last grew: not searched again (OCR reads a line several times a second) */
    private val noNear = object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 512
    }

    /** a line into the memory (and its length's list, when new) */
    private fun remember(key: String, fa: String) {
        if (memory.put(key, fa) == null) {
            val l = byLen.getOrPut(key.length) { ArrayList() }
            synchronized(l) { l.add(key) }
            synchronized(noNear) { noNear.clear() }
        }
    }

    private fun forgetAll() {
        memory.clear()
        byLen.clear()
        synchronized(noNear) { noNear.clear() }
    }

    /** the server's normalize(): what a line is looked up by */
    fun normalize(s: String) = s.trim().lowercase().replace(Regex("\\s+"), " ")

    fun memorySize() = memory.size

    /** the old memory file (one big JSON: slow to read and write, the whole file in memory at once) */
    private fun oldMemFile(slug: String) = File(ctx.filesDir, "gamaloop/$slug.json")

    /** the memory file: a line per entry, "src<TAB>dst" (tabs, newlines and backslashes escaped), read and written as a stream */
    private fun memFile(slug: String) = File(ctx.filesDir, "gamaloop/$slug.tsv")

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "")

    private fun unesc(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val b = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) { 't' -> b.append('\t'); 'n' -> b.append('\n'); else -> b.append(s[i + 1]) }
                i += 2
            } else { b.append(c); i++ }
        }
        return b.toString()
    }

    private fun loadMemory(slug: String) {
        forgetAll()
        try {
            val f = memFile(slug)
            if (f.exists()) {
                f.bufferedReader(Charsets.UTF_8, 1 shl 16).useLines { lines ->
                    for (line in lines) {
                        val t = line.indexOf('\t')
                        if (t > 0) remember(unesc(line.substring(0, t)), unesc(line.substring(t + 1)))
                    }
                }
                return
            }
            // (an older version's JSON file: read once, written again in the new form, then removed)
            val old = oldMemFile(slug)
            if (old.exists()) {
                val j = JSONObject(old.readText())
                val m = j.optJSONObject("entries") ?: JSONObject()
                for (k in m.keys()) remember(k, m.getString(k))
                val cursor = j.optDouble("cursor", 0.0)
                if (saveMemory(slug, cursor)) old.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "memory file", e)
        }
    }

    /** The memory written to its file, then the download's cursor (so a cursor is never ahead of the file). */
    private fun saveMemory(slug: String, cursor: Double): Boolean = try {
        val f = memFile(slug)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.bufferedWriter(Charsets.UTF_8, 1 shl 16).use { w ->
            for ((k, v) in memory) {
                w.write(esc(k)); w.write('\t'.code); w.write(esc(v)); w.write('\n'.code)
            }
        }
        if (!tmp.renameTo(f)) throw java.io.IOException("rename")
        prefs.edit().putString("cursor_$slug", cursor.toString()).apply()
        true
    } catch (e: Exception) {
        Log.w(TAG, "memory save", e)
        false
    }

    private fun cursorOf(slug: String): Double =
        if (!memFile(slug).exists()) 0.0 else prefs.getString("cursor_$slug", null)?.toDoubleOrNull() ?: 0.0

    /**
     * Before translating starts: the game's subtitles downloaded from the site (only what is new since
     * the last time), the catalog and the code checked. Blocking, at most about [budgetMs]; [status]
     * says what it does. Called by the core wrapper before the engine starts.
     */
    fun prepare(appGameId: String, appGameName: String, budgetMs: Long = 25_000, status: (String) -> Unit = {}) {
        if (!loggedIn()) {
            status("وارد حساب گامالوپ نشده‌اید: زیرنویسی نشان داده نمی‌شود (تب مترجم › ورود با شماره).")
            return
        }
        refreshCatalog()
        val slug = slugFor(appGameId, appGameName)
        if (slug != loaded) {
            loadMemory(slug)
            loaded = slug
            prefs.edit().putString("game", slug).apply()
        }
        status("دریافت زیرنویس‌های $slug از سایت گامالوپ…")
        // One-time repair: older servers cut a page inside a group of lines saved at the same moment, so the rest of
        // that group was never sent. Once per game the download restarts from the beginning (the memory file is kept).
        val repairKey = "fullfix19_$slug"
        val repair = !prefs.getBoolean(repairKey, false)
        val end = System.currentTimeMillis() + (if (repair) maxOf(budgetMs, 90_000L) else budgetMs)
        var since = if (repair) 0.0 else cursorOf(slug)
        var got = 0
        try {
            while (System.currentTimeMillis() < end) {
                val (st, body) = http("GET", "/v1/games/${URLEncoder.encode(slug, "UTF-8")}/entries?since=$since&limit=2000", timeout = 15_000)
                if (st != 200) {
                    status(deny(st, json(body)))
                    break
                }
                val j = JSONObject(body)
                val a = j.optJSONArray("entries") ?: JSONArray()
                for (i in 0 until a.length()) {
                    val e = a.getJSONObject(i)
                    val src = e.optString("src")
                    val dst = e.optString("dst")
                    if (src.isNotEmpty() && dst.isNotEmpty()) remember(normalize(src), dst)
                }
                got += a.length()
                since = j.optDouble("cursor", since)
                if (!j.optBoolean("has_more")) break
            }
        } catch (e: Exception) {
            Log.w(TAG, "pull", e)
            status("زیرنویس‌های سایت دریافت نشد (اینترنت؟): از نسخه‌ی قبلی روی گوشی استفاده می‌شود.")
        }
        if (got > 0) {
            saveMemory(slug, since)
            if (repair) prefs.edit().putBoolean(repairKey, true).apply()   // later launches continue from the saved cursor
        }
        status("حافظه‌ی زیرنویس گامالوپ: ${memory.size} خط" + (if (got > 0) " ($got خط تازه)" else ""))
        // (translating here: another device of the account steps aside)
        startHere(slug).let { st -> if (st.error != null) status(st.error) }
        startPing()
    }

    // ------------------------------------------------------------------ translating a line

    /** "openai" or "claude": the kind of API the site's AI is (the catalog says) */
    @Volatile
    private var aiFormat = "openai"

    /** the last few lines, for the AI's context */
    private val recent = ArrayDeque<Pair<String, String>>()

    /** why the AI can't be used now (tokens out, code cut): not asked again for a while */
    @Volatile
    private var aiBlocked: Pair<Long, String>? = null

    /** The core's "local" service: the site's memory, else the site's AI; new lines go to the site. */
    val translator = object : DeviceTranslator {
        override fun translate(text: String, lang: String): DeviceTranslation {
            val key = normalize(text)
            if (key.isEmpty()) return DeviceTranslation("", null)
            if (!loggedIn()) return DeviceTranslation("", "وارد حساب گامالوپ نشده‌اید (تب مترجم › ورود با شماره).")
            stopped?.let { return DeviceTranslation("", it) }
            // (each line shown uses the account's credit: reported to the server, which counts a repeat once)
            memory[key]?.let { used(text); return DeviceTranslation(it, null) }
            // (0 ms, no AI: a line that is one game term, or a line the memory has under a slightly different OCR read)
            term(text)?.let { used(text); return DeviceTranslation(it, null) }
            nearest(key)?.let { used(text); return DeviceTranslation(it, null) }
            aiBlocked?.let { (until, why) -> if (System.currentTimeMillis() < until) return DeviceTranslation("", why) }
            return try {
                val fa = ai(text)
                if (fa.isEmpty()) DeviceTranslation("", "هوش مصنوعی پاسخی نداد.")
                else {
                    remember(key, fa)
                    synchronized(recent) {
                        recent.addLast(text to fa)
                        while (recent.size > 3) recent.removeFirst()
                    }
                    push(text, fa)
                    DeviceTranslation(fa, null)
                }
            } catch (e: AiRefused) {
                // (tokens, quota or a cut code: the line waits, and the AI isn't asked for a minute)
                if (e.status in setOf(401, 402, 403, 409)) statusOf(e.status, JSONObject().put("error", e.code).put("message", e.message))
                if (e.status == 401 || e.status == 403 || e.status == 429 || e.status == 503) aiBlocked = System.currentTimeMillis() + 60_000 to e.message.orEmpty()
                DeviceTranslation("", e.message)
            } catch (e: Exception) {
                DeviceTranslation("", "اتصال به هوش مصنوعی سایت نشد: ${e.javaClass.simpleName}")
            }
        }
    }

    // ------------------------------------------------------------------ instant answers (no AI, no delay)

    /** Whole-line game terms (the desktop app's gta_terms.TERMS_FA): "Easter Eggs", "WASTED", "Let's go!"… */
    private val terms: Map<String, String> = listOf(
        "easter egg" to "ایستر اِگ", "easter eggs" to "ایستر اِگ‌ها", "wasted" to "مُردی", "busted" to "دستگیر شدی",
        "mission passed" to "مأموریت انجام شد", "mission failed" to "مأموریت شکست خورد", "wanted level" to "سطح تحت تعقیب",
        "lose the cops" to "پلیس‌ها رو گم کن", "get in the car" to "سوار ماشین شو", "checkpoint" to "ایست بازرسی",
        "destination" to "مقصد", "waypoint" to "نقطه‌ی مسیر", "objective" to "هدف",
        "come on" to "یالا", "let's go" to "بریم", "hurry up" to "عجله کن", "watch out" to "مواظب باش", "shut up" to "خفه شو",
        "calm down" to "آروم باش", "take it easy" to "آروم باش", "get down" to "بخواب رو زمین", "freeze" to "تکون نخور",
        "copy that" to "دریافت شد", "you got it" to "حله", "see ya" to "می‌بینمت", "follow me" to "دنبالم بیا",
        "dude" to "داداش", "man" to "داداش", "bro" to "داداش", "homie" to "رفیق", "buddy" to "رفیق", "sir" to "قربان",
        "boss" to "رئیس", "honey" to "عزیزم", "baby" to "عزیزم", "partner" to "شریک",
    ).toMap()
    private val termNorm = Regex("""[^a-z0-9' ]+""")

    private fun term(text: String): String? {
        val k = termNorm.replace(text.lowercase(), " ").replace(Regex("\\s+"), " ").trim()
        val fa = terms[k] ?: return null
        val end = text.trimEnd().lastOrNull()
        return when (end) { '!' -> "$fa!"; '?' -> "$fa؟"; else -> fa }
    }

    /** The memory's line that is this one read with an OCR slip or two (≥ 90 % the same); null if none. */
    private fun nearest(key: String): String? {
        val n = key.length
        if (n < 10) return null
        synchronized(noNear) { if (noNear[key] != null) return null }
        val slack = maxOf(2, n / 10)
        var bestKey: String? = null
        var bestD = Int.MAX_VALUE
        // (only the lists of lengths n±slack, the nearest lengths first: a close match found early narrows the rest)
        for (dl in 0..slack) for (len in if (dl == 0) intArrayOf(n) else intArrayOf(n - dl, n + dl)) {
            if (dl >= bestD) break
            val l = byLen[len] ?: continue
            synchronized(l) {
                for (k in l) {
                    val d = distance(key, k, minOf(bestD - 1, slack))
                    if (d < bestD) { bestD = d; bestKey = k; if (d <= 1) break }
                }
            }
            if (bestD <= 1) break
        }
        val found = bestKey?.takeIf { 1.0 - bestD.toDouble() / n >= 0.9 }?.let { memory[it] }
        if (found == null) synchronized(noNear) { noNear[key] = true }
        return found
    }

    /**
     * Levenshtein distance, given up (returns max+1) once it is over [max]. Only the band of cells
     * within [max] of the diagonal is worked out: the others can't give a distance of [max] or less.
     */
    private fun distance(a: String, b: String, max: Int): Int {
        if (max < 0) return Int.MAX_VALUE
        val n = a.length
        val m = b.length
        if (kotlin.math.abs(n - m) > max) return max + 1
        val big = max + 1
        var prev = IntArray(m + 2) { if (it <= m && it <= max) it else big }
        var cur = IntArray(m + 2)
        for (i in 1..n) {
            val lo = maxOf(1, i - max)
            val hi = minOf(m, i + max)
            cur[0] = i
            if (lo > 1) cur[lo - 1] = big
            var rowMin = if (lo == 1) i else big
            val ac = a[i - 1]
            for (j in lo..hi) {
                val c = if (ac == b[j - 1]) 0 else 1
                var v = prev[j - 1] + c
                val up = prev[j] + 1
                if (up < v) v = up
                val left = cur[j - 1] + 1
                if (left < v) v = left
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            cur[hi + 1] = big
            if (rowMin > max) return max + 1
            val t = prev; prev = cur; cur = t
        }
        return minOf(prev[m], big)
    }

    private class AiRefused(val status: Int, message: String, val code: String = "") : Exception(message)

    /** one line through the site's AI (/ai/…, the code as the key; the model is chosen by the server) */
    private fun ai(text: String): String {
        val context = synchronized(recent) { recent.toList() }
        val user = Prompt.user(text, context)
        val (st, body) = if (aiFormat == "claude") {
            http("POST", "/ai/v1/messages", JSONObject()
                .put("model", "auto").put("max_tokens", 300).put("system", Prompt.SYSTEM_FA)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user))),
                headers = mapOf("anthropic-version" to "2023-06-01"), timeout = 30_000)
        } else {
            http("POST", "/ai/v1/chat/completions", JSONObject()
                .put("model", "auto").put("temperature", 0.3).put("max_tokens", 300).put("stream", false)
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", Prompt.SYSTEM_FA))
                    .put(JSONObject().put("role", "user").put("content", user))),
                timeout = 30_000)
        }
        val j = json(body)
        if (st != 200) throw AiRefused(st, deny(st, j), j.optString("error"))
        aiBlocked = null
        val out = if (aiFormat == "claude") {
            val c = j.optJSONArray("content") ?: JSONArray()
            (0 until c.length()).map { c.getJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
        } else {
            j.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
        }
        return out.replace(Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("</?text>"), "").trim()
    }

    // ------------------------------------------------------------------ sending new lines to the site

    private data class Pending(val game: String, val src: String, val dst: String)

    private val outbox = LinkedBlockingQueue<Pending>()
    private val sent = ConcurrentHashMap.newKeySet<String>()

    private val junkTime = Regex("""\d+:\d\d""")
    private val junkSym = Regex("""[<>{}\[\]|_=~^*#@\\]""")
    private val junkMix = Regex("""[A-Za-z]\d[A-Za-z]|\b\d[A-Z]{3,}\b""")
    private val junkWord = Regex("""[A-Za-z']+""")
    private val vowel = Regex("""[aeiouyAEIOUY]""")

    /** Same rules as the server's ocr_junk: player times (0:40/28:26), stray symbols, words glued to digits
     *  (4ROFF, Frank1in), or a short line with a vowel-less word. */
    internal fun ocrJunk(src: String): Boolean {
        if (junkTime.containsMatchIn(src) || junkSym.containsMatchIn(src) || junkMix.containsMatchIn(src)) return true
        val words = junkWord.findAll(src).map { it.value }.toList()
        val bad = words.count { it.length > 2 && !vowel.containsMatchIn(it) }
        return bad > 0 && words.size <= 3
    }

    /** score 3: an AI translation (MODEL_SCORE "openai"/"gpt"); the server keeps the better one */
    private fun push(src: String, dst: String) {
        val game = loaded.ifEmpty { return }
        if (src.trim().length < 4) return // (single words and pieces of names: not worth the site's memory)
        if (ocrJunk(src)) return // (half-read OCR lines must not reach the site's memory; the server checks too)
        if (!sent.add("$game\u0000${normalize(src)}")) return
        outbox.offer(Pending(game, src.trim(), dst))
        startPusher()
    }

    @Volatile
    private var pusherOn = false

    private fun startPusher() {
        if (pusherOn) return
        synchronized(this) {
            if (pusherOn) return
            pusherOn = true
        }
        Thread({
            while (true) {
                val first = outbox.poll(30, TimeUnit.SECONDS) ?: continue
                Thread.sleep(4_000) // (a few seconds of lines together, as the desktop app sends them)
                val batch = mutableListOf(first)
                outbox.drainTo(batch, 199)
                for ((game, items) in batch.groupBy { it.game }) {
                    val a = JSONArray()
                    items.forEach { a.put(JSONObject().put("src", it.src).put("dst", it.dst).put("model", "openai").put("score", 3)) }
                    try {
                        val (st, _) = http("POST", "/v1/games/${URLEncoder.encode(game, "UTF-8")}/entries", JSONObject().put("entries", a), timeout = 15_000)
                        if (st >= 500) items.forEach { outbox.offer(it) } // (the server is down: again later)
                    } catch (e: Exception) {
                        items.forEach { outbox.offer(it) }
                        Thread.sleep(30_000)
                    }
                }
            }
        }, "gamaloop-push").apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------------ "I'm online" for the panel

    private var pinger: java.util.concurrent.ScheduledExecutorService? = null

    private fun startPing() {
        if (pinger != null) return
        pinger = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "gamaloop-ping").apply { isDaemon = true } }.also {
            it.scheduleWithFixedDelay({ if (app.vitranslator.phone.App.reader != null) ping() }, 60, 60, TimeUnit.SECONDS)
        }
    }

    // ------------------------------------------------------------------ PSN Online ID → account ID

    /** GET /v1/psn/lookup: the Remote Play account ID (base64 of 8 bytes) for an Online ID; Pair(id, null) or Pair(null, why). Blocking. */
    fun psnLookup(onlineId: String): Pair<String?, String?> = try {
        val (st, body) = http("GET", "/v1/psn/lookup?id=" + URLEncoder.encode(onlineId.trim(), "UTF-8"), timeout = 25_000)
        val j = json(body)
        val id = j.optString("chiaki")
        if (st == 200 && id.isNotEmpty()) id to null else null to (j.optString("message").ifEmpty { "پاسخ سرور: $st" })
    } catch (e: Exception) {
        null to "سرور گامالوپ در دسترس نیست. اینترنت را بررسی کنید."
    }

    // ------------------------------------------------------------------ HTTP

    @Volatile
    private var lastEtag: String? = null

    private fun json(body: String) = try {
        JSONObject(body)
    } catch (e: Exception) {
        JSONObject()
    }

    private fun version(): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    /**
     * One request to the server (always direct: a VPN's proxy only slows down a server in Iran).
     * This device's token goes as the Bearer key. Returns the status and the body (304: an empty body).
     */
    private fun http(method: String, path: String, body: JSONObject? = null, etag: String? = null, headers: Map<String, String> = emptyMap(), timeout: Int = 12_000, auth: Boolean = true): Pair<Int, String> {
        val c = URL(BASE + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = minOf(timeout, 8_000)
            c.readTimeout = timeout
            if (auth && loggedIn()) c.setRequestProperty("Authorization", "Bearer " + code())
            if (loaded.isNotEmpty()) c.setRequestProperty("X-Game", loaded)
            c.setRequestProperty("X-App-Version", "android-" + version())
            c.setRequestProperty("User-Agent", "GAMALOOP-Android")
            c.setRequestProperty("Accept", "application/json")
            etag?.let { c.setRequestProperty("If-None-Match", it) }
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val st = c.responseCode
            lastEtag = c.getHeaderField("ETag")
            val stream = if (st >= 400) c.errorStream else c.inputStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            // no disconnect(): the body is read to the end, so the socket goes back to the keep-alive pool and the
            // next request (AI, push, ping) skips the TCP handshake — about one round trip faster each time
            return st to text
        } catch (e: Exception) {
            c.disconnect()
            throw e
        }
    }
}
