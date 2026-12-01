package app.vitranslator.phone.ui

import android.text.InputType
import android.view.Gravity
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * The settings menus as the shared core describes them for every app (settingsSchema: its
 * settings_schema.rs): which settings each menu has, each one's control, range, choices, default and
 * English words, and the lists the menus choose from (the translation services, a read area's
 * placements, the fonts …). The screens draw them in this app's look with [Kit.item]; what only the
 * phone does (the console, the TVs) stays in the screens. A build without the core's library has
 * none of it.
 */
object Schema {
    private val json: JSONObject by lazy {
        try {
            JSONObject(app.vitranslator.core.settingsSchema("android"))
        } catch (e: Throwable) {
            JSONObject()
        }
    }

    /** A section's items ("timing", "style", "fx", "engine_fields", "snapshot", "preview", "sharing"). */
    fun items(section: String): List<JSONObject> {
        val secs = json.optJSONArray("sections") ?: return emptyList()
        for (i in 0 until secs.length()) {
            val s = secs.getJSONObject(i)
            if (s.optString("id") == section) return objects(s.optJSONArray("items"))
        }
        return emptyList()
    }

    fun item(section: String, key: String): JSONObject? = items(section).firstOrNull { it.optString("key") == key }

    /** One of the lists ("engines", "fonts", "snap_services", "content_groups" …). */
    fun list(name: String): List<JSONObject> = objects(json.optJSONArray(name))

    /** A list of choices ("placements", "text_pos" …, or an item's own), each label in the interface's language. */
    fun options(name: String): List<Pair<String, String>> = options(json.optJSONArray(name))

    fun options(a: JSONArray?): List<Pair<String, String>> = objects(a).map { it.opt("value").toString() to T(it.optString("label")) }

    fun obj(name: String): JSONObject = json.optJSONObject(name) ?: JSONObject()

    /** Each read area's and game page's text reader: its label, choices, what's read with PaddleOCR unless chosen
     *  (null: this build has only the phone's reader). */
    val readers: JSONObject? get() = json.optJSONObject("readers")

    fun strings(name: String): List<String> = json.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()

    /** An item's conditions (`when`, `enabled_when`: each `{key, in}` holds) against the values [get] gives. */
    fun holds(conds: JSONArray?, get: (String) -> Any?): Boolean {
        if (conds == null) return true
        for (c in objects(conds)) {
            val v = get(c.optString("key")).toString()
            val any = c.optJSONArray("in") ?: continue
            if ((0 until any.length()).none { any.get(it).toString() == v }) return false
        }
        return true
    }

    /** A translation service's name as the menus show it (its id when the core doesn't know it). */
    fun engineName(id: String) = list("engines").firstOrNull { it.optString("id") == id }?.let { T(it.optString("name")) } ?: id

    private fun objects(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}

/**
 * One item of the core's settings schema as this app's control: a switch, a slider, a choice, a text
 * field or a colour, with its words and note. [get] gives its value (null: the item's default), [set]
 * takes a change (numbers whole when the slider's steps are, else to two decimals).
 */
fun Kit.item(i: JSONObject, get: (String) -> Any?, set: (String, Any) -> Unit): View {
    val key = i.optString("key")
    val label = T(i.optString("label"))
    val help = i.optString("help").takeIf { it.isNotEmpty() }?.let { T(it) }
    // (an empty choice is the item's default too: the text readers' "")
    val v = get(key)?.takeUnless { it == JSONObject.NULL || it == "" } ?: i.opt("default")
    return when (i.optString("kind")) {
        "check" -> {
            val sw = check(label, v == true) { set(key, it) }
            if (help == null) sw else column(sw, muted(help, small = true))
        }
        "range", "size" -> {
            val min = i.optDouble("min", 0.0)
            val step = i.optDouble("step", 1.0)
            val whole = step % 1.0 == 0.0 && min % 1.0 == 0.0
            val unit = i.optString("unit").let { if (it.isEmpty()) "" else " $it" }
            val fmt: (Float) -> String = { x -> if (whole) "${Math.round(x)}$unit" else String.format(Locale.ROOT, "%.2f", x) + unit }
            val now = (v as? Number)?.toFloat() ?: min.toFloat()
            field(label, slider(min.toFloat(), i.optDouble("max", 1.0).toFloat(), step.toFloat(), now, fmt) { x ->
                set(key, if (whole) Math.round(x) else Math.round(x * 100) / 100.0)
            }, help)
        }
        "select" -> {
            val raw = i.optJSONArray("options") ?: JSONArray()
            field(label, select(Schema.options(raw), v.toString()) { s ->
                // (the choice as the schema has it: a number stays a number)
                val o = (0 until raw.length()).map { raw.getJSONObject(it).opt("value") }.firstOrNull { it.toString() == s } ?: s
                set(key, o)
            }, help)
        }
        "color" -> field(label, colorPick((v as? String) ?: "#ffffff") { set(key, it) }, help)
        "textarea" -> field(label, input((v as? String).orEmpty()) { set(key, it.trim()) }.apply {
            // several lines, written in the player's own language
            isSingleLine = false
            minLines = 3
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            if (i.has("max_len")) filters = arrayOf(android.text.InputFilter.LengthFilter(i.optInt("max_len")))
        }, help)
        "text", "password" -> field(label, input((v as? String).orEmpty(), i.optString("placeholder"), password = i.optString("kind") == "password", ltr = true) {
            set(key, it.trim())
        }, help)
        else -> View(ctx)
    }
}

/** Greyed out and not to be touched (a locked profile's controls, a setting that doesn't apply now). */
fun disable(v: View) {
    v.isEnabled = false
    v.alpha = 0.5f
    if (v is android.view.ViewGroup) for (c in 0 until v.childCount) disable(v.getChildAt(c))
}

/** A config.json setting's value for [Kit.item] (null when it isn't set: the item's default). */
fun Cfg.value(k: String): Any? = if (c.has(k) && !c.isNull(k)) c.opt(k) else null

/**
 * A section's items for config.json's settings ([only] those it lets through), those whose `when` holds, each drawn and saved
 * straight to the settings; [changed] is told after each change (to redraw what depends on it).
 */
fun Panel.configItems(section: String, only: ((JSONObject) -> Boolean)? = null, changed: ((String) -> Unit)? = null) {
    for (i in Schema.items(section)) {
        if (only != null && !only(i)) continue
        if (!Schema.holds(i.optJSONArray("when")) { cfg.value(it) ?: Schema.item(section, it)?.opt("default") }) continue
        val v = k.item(i, { cfg.value(it) }) { key, x ->
            cfg.put(key, x)
            changed?.invoke(key)
        }
        if (!Schema.holds(i.optJSONArray("enabled_when")) { cfg.value(it) ?: Schema.item(section, it)?.opt("default") }) disable(v)
        add(v)
    }
}
