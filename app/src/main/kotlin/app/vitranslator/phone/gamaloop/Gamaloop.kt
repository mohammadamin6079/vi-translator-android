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
 *  - the activation code (GAMA-…) is the key to everything: subtitles, AI and the ping
 *  - before translating starts, the game's subtitle memory is downloaded from the site ([prepare])
 *  - each line: the site's memory first, then the site's AI (through the server, with the code: the
 *    customer has no key of their own); the new translations go back to the site in the background
 *  - the PS5 account ID from just an Online ID ([psnLookup])
 *
 * The core calls [translator] for every line its own memory doesn't know (its "local" service).
 */
object Gamaloop {
    /** The GAMALOOP server. (api.gamaloop.com with HTTPS later: only this line changes.) */
    const val BASE = "http://94.184.20.71:8787"

    /** the code's shape on the server (CODE_RE) */
    private val CODE_RE = Regex("^GAMA(?:-[A-Z0-9]{4})+(?:-[A-Z0-9]{1,3})?$")

    private const val TAG = "Gamaloop"
    private lateinit var ctx: Context
    private val prefs get() = ctx.getSharedPreferences("gamaloop", Context.MODE_PRIVATE)

    fun init(context: Context) {
        ctx = context.applicationContext
        catalog() // (the AI's kind, from the kept list)
        loaded = prefs.getString("game", "") ?: ""
        if (loaded.isNotEmpty()) loadMemory(loaded)
    }

    // ------------------------------------------------------------------ the activation code

    fun code(): String = prefs.getString("code", "") ?: ""

    fun validCode(c: String) = CODE_RE.matches(c.trim().uppercase())

    fun setCode(c: String) {
        prefs.edit().putString("code", c.trim().uppercase()).remove("expires_at").remove("tokens_left").apply()
    }

    /** what the last ping said: the subscription's end (unix s, 0 = none), AI on, tokens left (-1 = no limit) */
    data class Status(val ok: Boolean, val expiresAt: Long, val ai: Boolean, val tokensLeft: Long, val message: String?, val error: String?)

    fun lastStatus() = Status(
        prefs.getBoolean("ok", false), prefs.getLong("expires_at", 0), prefs.getBoolean("ai", true),
        prefs.getLong("tokens_left", -1), prefs.getString("msg", null), prefs.getString("err", null),
    )

    /** POST /v1/ping: the code checked, and its subscription and AI tokens. Blocking. */
    fun ping(game: String = loaded): Status {
        if (code().isEmpty()) return Status(false, 0, false, -1, null, "کد فعال‌سازی وارد نشده است.")
        val (st, body) = try {
            http("POST", "/v1/ping", JSONObject().put("game", game).put("version", version()).put("platform", "android"), timeout = 8_000)
        } catch (e: Exception) {
            return lastStatus().copy(error = "سرور گامالوپ در دسترس نیست. اینترنت را بررسی کنید.")
        }
        val j = json(body)
        val s = if (st == 200) Status(
            true, j.optLong("expires_at", 0), j.optBoolean("ai", true),
            if (j.isNull("tokens_left") || !j.has("tokens_left")) -1 else j.optLong("tokens_left", -1), j.optString("msg").ifEmpty { null }, null,
        ) else Status(false, 0, false, -1, null, deny(st, j))
        prefs.edit().putBoolean("ok", s.ok).putLong("expires_at", s.expiresAt).putBoolean("ai", s.ai)
            .putLong("tokens_left", s.tokensLeft).putString("msg", s.message).putString("err", s.error).apply()
        return s
    }

    /** the server's refusal, in Persian */
    private fun deny(st: Int, j: JSONObject): String = j.optString("message").ifEmpty {
        when (j.optString("error")) {
            "license_expired" -> "اشتراک شما تمام شده است؛ برای تمدید به سایت گامالوپ بروید."
            "invalid_or_inactive_code" -> "کد فعال‌سازی معتبر نیست یا غیرفعال شده است."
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

    /** the server's normalize(): what a line is looked up by */
    fun normalize(s: String) = s.trim().lowercase().replace(Regex("\\s+"), " ")

    fun memorySize() = memory.size

    private fun memFile(slug: String) = File(ctx.filesDir, "gamaloop/$slug.json")

    private fun loadMemory(slug: String) {
        memory.clear()
        try {
            val f = memFile(slug)
            if (f.exists()) {
                val j = JSONObject(f.readText())
                val m = j.optJSONObject("entries") ?: JSONObject()
                for (k in m.keys()) memory[k] = m.getString(k)
            }
        } catch (e: Exception) {
            Log.w(TAG, "memory file", e)
        }
    }

    private fun saveMemory(slug: String, cursor: Double) {
        try {
            val f = memFile(slug)
            f.parentFile?.mkdirs()
            val m = JSONObject()
            for ((k, v) in memory) m.put(k, v)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(JSONObject().put("cursor", cursor).put("entries", m).toString())
            tmp.renameTo(f)
        } catch (e: Exception) {
            Log.w(TAG, "memory save", e)
        }
    }

    private fun cursorOf(slug: String): Double = try {
        val f = memFile(slug)
        if (f.exists()) JSONObject(f.readText()).optDouble("cursor", 0.0) else 0.0
    } catch (e: Exception) {
        0.0
    }

    /**
     * Before translating starts: the game's subtitles downloaded from the site (only what is new since
     * the last time), the catalog and the code checked. Blocking, at most about [budgetMs]; [status]
     * says what it does. Called by the core wrapper before the engine starts.
     */
    fun prepare(appGameId: String, appGameName: String, budgetMs: Long = 25_000, status: (String) -> Unit = {}) {
        if (code().isEmpty()) {
            status("کد فعال‌سازی گامالوپ وارد نشده است: ترجمه فقط از حافظه‌ی گوشی می‌آید.")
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
        val end = System.currentTimeMillis() + budgetMs
        var since = cursorOf(slug)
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
                    if (src.isNotEmpty() && dst.isNotEmpty()) memory[normalize(src)] = dst
                }
                got += a.length()
                since = j.optDouble("cursor", since)
                if (!j.optBoolean("has_more")) break
            }
        } catch (e: Exception) {
            Log.w(TAG, "pull", e)
            status("زیرنویس‌های سایت دریافت نشد (اینترنت؟): از نسخه‌ی قبلی روی گوشی استفاده می‌شود.")
        }
        if (got > 0) saveMemory(slug, since)
        status("حافظه‌ی زیرنویس گامالوپ: ${memory.size} خط" + (if (got > 0) " ($got خط تازه)" else ""))
        startPing()
        Thread { ping(slug) }.start()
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
            memory[key]?.let { return DeviceTranslation(it, null) }
            // (0 ms, no AI: a line that is one game term, or a line the memory has under a slightly different OCR read)
            term(text)?.let { return DeviceTranslation(it, null) }
            nearest(key)?.let { return DeviceTranslation(it, null) }
            if (code().isEmpty()) return DeviceTranslation("", "کد فعال‌سازی گامالوپ وارد نشده است (مترجم › سرویس).")
            aiBlocked?.let { (until, why) -> if (System.currentTimeMillis() < until) return DeviceTranslation("", why) }
            return try {
                val fa = ai(text)
                if (fa.isEmpty()) DeviceTranslation("", "هوش مصنوعی پاسخی نداد.")
                else {
                    memory[key] = fa
                    synchronized(recent) {
                        recent.addLast(text to fa)
                        while (recent.size > 3) recent.removeFirst()
                    }
                    push(text, fa)
                    DeviceTranslation(fa, null)
                }
            } catch (e: AiRefused) {
                // (tokens, quota or a cut code: the line waits, and the AI isn't asked for a minute)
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
        val slack = maxOf(2, n / 10)
        var best: String? = null
        var bestD = Int.MAX_VALUE
        for ((k, v) in memory) {
            if (kotlin.math.abs(k.length - n) > slack) continue
            val d = distance(key, k, minOf(bestD - 1, slack))
            if (d < bestD) { bestD = d; best = v }
        }
        return best?.takeIf { 1.0 - bestD.toDouble() / n >= 0.9 }
    }

    /** Levenshtein distance, given up (returns max+1) once it is over [max]. */
    private fun distance(a: String, b: String, max: Int): Int {
        if (max < 0) return Int.MAX_VALUE
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val c = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + c)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > max) return max + 1
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    private class AiRefused(val status: Int, message: String) : Exception(message)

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
        if (st != 200) throw AiRefused(st, deny(st, j))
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
     * The code goes as the Bearer key. Returns the status and the body (304: an empty body).
     */
    private fun http(method: String, path: String, body: JSONObject? = null, etag: String? = null, headers: Map<String, String> = emptyMap(), timeout: Int = 12_000): Pair<Int, String> {
        val c = URL(BASE + path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = minOf(timeout, 8_000)
            c.readTimeout = timeout
            c.setRequestProperty("Authorization", "Bearer " + code())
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
