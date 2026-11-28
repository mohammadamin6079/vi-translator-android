package app.vitranslator.phone.ps

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import app.vitranslator.core.CoreException
import app.vitranslator.core.psnAccount
import app.vitranslator.core.psnCodeIn
import app.vitranslator.core.psnIsRedirect
import app.vitranslator.core.psnLoginUrl
import app.vitranslator.core.psnRefusalIn
import app.vitranslator.phone.Lang
import java.io.IOException
import app.vitranslator.phone.ui.clearOfSystemBars

/**
 * The PSN account ID, which registering with a PS5 needs: the user signs in on Sony's own page
 * (Remote Play's sign-in, as chiaki-ng does it), which sends back a code; the code gives a token,
 * and the token's details give the account's number (8 bytes, little-endian, in base64). The app
 * keeps only the account ID: no password, and the token is dropped. The sign-in's addresses and
 * requests are the shared core's (as the desktop's and the iPhone's).
 */
object Psn {
    val loginUrl: String
        get() = psnLoginUrl()

    /** Is this where Sony's page sends back to (never loaded: the code is taken from it)? */
    fun isRedirect(url: String) = psnIsRedirect(url)

    /** The account ID (base64) for the code Sony's page redirected with. Blocking. */
    fun accountId(code: String): String = try {
        psnAccount(code).accountId
    } catch (e: CoreException) {
        throw IOException((e as? CoreException.Failed)?.reason ?: e.toString())
    }
}

/** Sony's sign-in page; returns [EXTRA_ACCOUNT_ID] (or an [EXTRA_ERROR]). */
class PsnLoginActivity : Activity() {
    private lateinit var web: WebView
    private var done = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(Lang.wrap(base))
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // (Sony's page asks to sign in every time: prompt=always. The cookies are shared with the
        // Xbox player, so they aren't cleared here)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // Sony's sign-in page talks to its account servers on another domain, with their cookies
        // (blocked in a WebView by default: "can't connect to the server" at Sign In)
        android.webkit.CookieManager.getInstance().setAcceptCookie(true)
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        // (the WebView's own identity is kept: Sony's bot check compares it with the browser's other
        // signals. Its "Can't connect to the server" comes and goes: waiting a little on the page,
        // then Sign In again, gets through)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = caught(request.url)

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                caught(Uri.parse(url))
            }
        }
        web.clearOfSystemBars()
        setContentView(web)
        web.loadUrl(Psn.loginUrl)
    }

    /** Sony's page sends back to the redirect address with ?code=: take it, never load it. */
    private fun caught(u: Uri): Boolean {
        if (!Psn.isRedirect(u.toString())) return false
        if (done) return true
        done = true
        web.stopLoading()
        val code = psnCodeIn(u.toString())
        if (code == null) {
            finishWith(null, psnRefusalIn(u.toString()))
            return true
        }
        Thread {
            val r = try {
                Psn.accountId(code) to null
            } catch (e: Exception) {
                null to (e.message ?: e.toString())
            }
            runOnUiThread { finishWith(r.first, r.second) }
        }.start()
        return true
    }

    private fun finishWith(accountId: String?, error: String?) {
        val data = Intent()
        if (accountId != null) data.putExtra(EXTRA_ACCOUNT_ID, accountId) else data.putExtra(EXTRA_ERROR, error)
        setResult(if (accountId != null) RESULT_OK else RESULT_CANCELED, data)
        finish()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACCOUNT_ID = "account_id"
        const val EXTRA_ERROR = "error"
    }
}
