package app.vitranslator.phone

import android.app.Application
import app.vitranslator.phone.core.Core
import app.vitranslator.phone.core.Cores
import app.vitranslator.phone.read.MlKitRecognizer
import app.vitranslator.phone.read.Reader

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Crashes.install(this)
        app.vitranslator.phone.gamaloop.Gamaloop.init(this)
        core = Cores.create(this, MlKitRecognizer())
        // GAMALOOP: Persian, and the site's memory + AI as the translator (the "local" service, which
        // calls Gamaloop.translator); VI Translator's own ready translations off, so the site's come first
        try {
            core.updateConfig("""{"engine":"local","target_lang":"fa","shared_translations":false}""")
            // (light, as gamaloop.com, on the first start; the player can switch to dark after)
            val p = getSharedPreferences("gamaloop", MODE_PRIVATE)
            if (!p.getBoolean("theme_set", false)) {
                core.updateConfig("""{"theme":"light"}""")
                p.edit().putBoolean("theme_set", true).apply()
            }
        } catch (e: Exception) {
            android.util.Log.w("App", "GAMALOOP settings", e)
        }
        // (the stream resolutions this app kept itself before the core had them: moved in, once)
        try {
            val prefs = Prefs(this)
            core.adoptStreamResolutions(prefs.savedPsResolution, prefs.savedXboxResolution)
        } catch (e: Exception) {
            android.util.Log.w("App", "stream resolutions", e)
        }
        // The TV page is served while the app runs (as the PC app does while open): a connected TV
        // finds the phone at once, and shows the translations when translating starts.
        Thread {
            try {
                core.startServer()
            } catch (e: Exception) {
                android.util.Log.w("App", "the TV page couldn't start", e)
            }
        }.start()
    }

    companion object {
        /** The translation core (the real one when this build has it, else the stand-in). */
        lateinit var core: Core
            private set

        /** Reading the game, while translating (TranslateService sets it). */
        @Volatile
        var reader: Reader? = null

        /** The Remote Play stream's numbers, while it runs with the stream line on (stream_stats). */
        @Volatile
        var streamStats: app.vitranslator.phone.read.StreamStats? = null
    }
}
