package app.vitranslator.phone.run

import app.vitranslator.core.DeviceTranslation
import app.vitranslator.core.DeviceTranslator
import app.vitranslator.phone.ui.T
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The free local translator: Google's on-device translation (ML Kit), English to the player's
 * language, offline once that language's model (about 30 MB) is on the phone. The core's "local"
 * translation service calls it ([device]) for the lines the reviewed memory doesn't know. The model
 * downloads on first use, or from the Translator screen ([startDownload]), which shows its state.
 */
object MlTranslate {
    enum class State { UNSUPPORTED, MISSING, DOWNLOADING, READY, FAILED }

    private var translator: Translator? = null
    private var lang: String? = null
    private val ready = ConcurrentHashMap.newKeySet<String>()
    private val downloading = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap<String, String>()
    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "mlkit-translate-download").apply { isDaemon = true } }

    /** ML Kit's code for one of the app's languages, or null when it has no model for it. */
    fun mlCode(code: String): String? {
        val base = when (code) {
            "zh-Hans" -> "zh"
            "zh-Hant" -> return null // (ML Kit's Chinese is Simplified only)
            "fil" -> "tl"
            "es-ES", "es-MX" -> "es"
            "pt-BR" -> "pt"
            else -> code
        }
        return TranslateLanguage.fromLanguageTag(base)
    }

    /** Where [code]'s model is (asks ML Kit once, then remembers). */
    fun state(code: String): State {
        val c = mlCode(code) ?: return State.UNSUPPORTED
        if (c in ready) return State.READY
        if (c in downloading) return State.DOWNLOADING
        if (failed.containsKey(c)) return State.FAILED
        return if (downloaded(c)) State.READY else State.MISSING
    }

    /** why [code]'s download failed, if it did */
    fun failure(code: String): String? = mlCode(code)?.let { failed[it] }

    private fun downloaded(c: String): Boolean {
        val yes = try {
            Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(TranslateRemoteModel.Builder(c).build()), 10, TimeUnit.SECONDS)
        } catch (e: Exception) {
            false
        }
        if (yes) ready += c
        return yes
    }

    private fun translatorFor(c: String): Translator = synchronized(this) {
        translator?.let { if (lang == c) return it }
        translator?.close()
        val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(c).build())
        translator = t
        lang = c
        t
    }

    /** Downloads [code]'s model in the background, if it isn't there or on its way (any network); [done] after, on that thread. */
    fun startDownload(code: String, done: (() -> Unit)? = null) {
        val c = mlCode(code) ?: return
        if (c in ready || !downloading.add(c)) return
        failed.remove(c)
        pool.execute {
            try {
                Tasks.await(translatorFor(c).downloadModelIfNeeded(DownloadConditions.Builder().build()), 15, TimeUnit.MINUTES)
                ready += c
            } catch (e: Exception) {
                failed[c] = (e.cause ?: e).message ?: e.javaClass.simpleName
            } finally {
                downloading.remove(c)
                done?.invoke()
            }
        }
    }

    /** Blocking (debug builds' benchmark): [code]'s model downloaded now. */
    fun download(code: String, timeoutSec: Long = 600) {
        val c = mlCode(code) ?: throw IllegalArgumentException("no on-device model for $code")
        Tasks.await(translatorFor(c).downloadModelIfNeeded(DownloadConditions.Builder().build()), timeoutSec, TimeUnit.SECONDS)
        ready += c
    }

    /** [text] in [code]'s language (its model must be downloaded). Blocking. */
    fun translate(code: String, text: String): String {
        val c = mlCode(code) ?: throw IllegalArgumentException("no on-device model for $code")
        return Tasks.await(translatorFor(c).translate(text), 30, TimeUnit.SECONDS)
    }

    /**
     * The core's "local" service on this phone: a line (or a sentence of it) translated on the device,
     * or why not. A language not downloaded yet starts downloading (its first use) and the line waits
     * for the next one.
     */
    val device = object : DeviceTranslator {
        override fun translate(text: String, lang: String): DeviceTranslation {
            val name = app.vitranslator.phone.App.core.languages().firstOrNull { it.code == lang }?.name ?: lang
            return when (state(lang)) {
                State.UNSUPPORTED -> DeviceTranslation("", T("The free local translator has no {lang}: choose another translation service.", "lang" to name))
                State.READY -> try {
                    DeviceTranslation(MlTranslate.translate(lang, text), null)
                } catch (e: Exception) {
                    DeviceTranslation("", (e.cause ?: e).message ?: e.javaClass.simpleName)
                }
                State.DOWNLOADING -> DeviceTranslation("", T("Downloading {lang} for the free local translator…", "lang" to name))
                else -> {
                    startDownload(lang)
                    DeviceTranslation("", T("The language isn't on this phone yet: open Translator to download it."))
                }
            }
        }
    }
}
