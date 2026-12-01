package app.vitranslator.phone.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import app.vitranslator.phone.Prefs
import app.vitranslator.phone.R
import app.vitranslator.phone.Updater

/**
 * More: the less-used screens as tiles (Game profile, Read areas, Game pages, Snapshot), then the
 * app's own settings (its language, light or dark, the Preview switch, the version).
 */
class MorePanel(h: Host) : Panel(h) {
    override fun refresh() {
        view.removeAllViews()
        add(k.pageTitle(T("More"), T("Game and app settings")))
        val profile = cfg.activeProfile()?.optString("name").orEmpty()
        add(tiles(
            tile("profile", R.drawable.ic_profile, k.accentUi, T("Game profile"), profile),
            tile("areas", R.drawable.ic_areas, k.orange, T("Read areas"), T("Where the app reads text in the picture")),
        ))
        add(tiles(
            tile("pages", R.drawable.ic_pages, k.neon, T("Game pages"), T("Game pages with ready translations")),
            tile("snapshot", R.drawable.ic_snapshot, k.warn, T("Snapshot"), T("Translate the whole picture")),
        ).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = k.dp(12) })

        add(k.section(T("App")))
        val language = k.row(
            k.text(T.langs.firstOrNull { it.code == T.code }?.name ?: T.code, k.base - 0.5f, k.muted),
            k.chevron(),
            gap = 6,
        )
        val theme = k.segmented(listOf("dark" to T("Dark"), "light" to T("Light")), if (k.dark) "dark" else "light") { h.setDark(it == "dark") }
            .apply { layoutParams = LinearLayout.LayoutParams(k.dp(170), -2) }
        val preview = k.switch("", Prefs(h.act).preview, small = true) {
            Prefs(h.act).preview = it
            h.previewChanged()
        }.apply { contentDescription = T("Preview") }
        val version = k.text(Updater.current(h.act).let { if (it == "dev") it else "v$it" }, k.base - 0.5f, k.muted).apply {
            textDirection = View.TEXT_DIRECTION_LTR
        }
        add(k.box(
            16,
            k.settingRow(R.drawable.ic_globe, T("App language"), language) { h.pickLanguage() },
            k.divider(),
            k.settingRow(if (k.dark) R.drawable.ic_moon else R.drawable.ic_sun, T("Appearance"), theme),
            k.divider(),
            k.settingRow(R.drawable.ic_eye, T("Preview"), preview) { preview.performClick() },
            k.divider(),
            k.settingRow(R.drawable.ic_info, T("Version"), version),
        ).apply { setPadding(k.dp(16), k.dp(4), k.dp(16), k.dp(4)) })
    }

    private fun tiles(a: View, b: View) = LinearLayout(h.act).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(a, LinearLayout.LayoutParams(0, -1, 1f))
        addView(b, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = k.dp(12) })
        layoutParams = LinearLayout.LayoutParams(-1, -2)
    }

    private fun tile(screen: String, icon: Int, color: Int, title: String, sub: String): View =
        k.column(
            k.iconChip(icon, color),
            k.text(title, k.base + 2f, k.text, k.heavy).apply { setPadding(0, k.dp(14), 0, k.dp(2)) },
            k.text(sub, k.base - 1.5f, k.muted).apply { maxLines = 3 },
        ).apply {
            background = k.round(k.panel, 22, k.line)
            setPadding(k.dp(16), k.dp(16), k.dp(16), k.dp(16))
            gravity = Gravity.START
            minimumHeight = k.dp(150)
            isClickable = true
            setOnClickListener { h.go(screen) }
            k.pressFeedback(this)
        }
}
