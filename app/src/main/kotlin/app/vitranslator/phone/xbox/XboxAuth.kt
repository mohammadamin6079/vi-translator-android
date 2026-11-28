package app.vitranslator.phone.xbox

import android.content.Context
import app.vitranslator.core.XboxAccount
import app.vitranslator.core.XboxException
import app.vitranslator.core.XboxPoll
import app.vitranslator.core.XboxTokenListener
import app.vitranslator.core.xboxPollCode
import app.vitranslator.core.xboxRequestCode

/**
 * Signing in to Xbox without a password page in the app: Microsoft's device code (the user types a
 * short code at microsoft.com/link on any device), as xbox.com's own client and the open-source
 * Xbox players (XStreaming, Greenlight) do. The sign-in itself, and the Xbox tokens made from it
 * when a stream starts, are the shared core's (as the desktop's); the app keeps only Microsoft's
 * refresh token, in its private settings.
 */
object XboxAuth {
    private const val PREFS = "xbox"

    data class DeviceCode(val deviceCode: String, val userCode: String, val verificationUri: String, val intervalS: Int, val expiresAt: Long)

    /** A new code for the user to type (blocking). */
    fun requestCode(): DeviceCode {
        val c = xboxRequestCode()
        return DeviceCode(c.deviceCode, c.userCode, c.verificationUri, c.intervalS.toInt(), System.currentTimeMillis() + c.expiresInS.toLong() * 1000)
    }

    /**
     * Waits for the user to enter [dc] (blocking, polling as Microsoft asks): true once signed in,
     * false if the code expired, was declined, or [cancelled] said stop.
     */
    fun waitForSignIn(ctx: Context, dc: DeviceCode, cancelled: () -> Boolean): Boolean {
        var interval = dc.intervalS
        while (!cancelled() && System.currentTimeMillis() < dc.expiresAt) {
            Thread.sleep(interval * 1000L)
            if (cancelled()) return false
            try {
                when (val p = xboxPollCode(dc.deviceCode)) {
                    is XboxPoll.Pending -> Unit
                    is XboxPoll.SlowDown -> interval += 5
                    is XboxPoll.Done -> {
                        keep(ctx, p.refreshToken)
                        return true
                    }
                    is XboxPoll.Failed -> return false
                }
            } catch (e: XboxException) {
                // (no network for a moment: keep waiting)
            }
        }
        return false
    }

    fun signedIn(ctx: Context): Boolean = prefs(ctx).getString("refresh", null) != null

    /** Forget the sign-in (and the console chosen with it). */
    @Synchronized
    fun signOut(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        account?.close()
        account = null
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // (the access token isn't kept any more: the core makes one from the refresh token when needed)
    @Synchronized
    private fun keep(ctx: Context, refresh: String) {
        val changed = prefs(ctx).getString("refresh", null) != refresh
        prefs(ctx).edit().putString("refresh", refresh).remove("access").remove("expires").apply()
        if (changed) {
            account?.close()
            account = null
        }
    }

    private var account: XboxAccount? = null

    /** The signed-in account, as the core keeps it while the app runs; [XboxException.SignedOut] if none. */
    @Synchronized
    fun account(ctx: Context): XboxAccount {
        account?.let { return it }
        val refresh = prefs(ctx).getString("refresh", null) ?: throw XboxException.SignedOut()
        val app = ctx.applicationContext
        return XboxAccount(refresh, object : XboxTokenListener {
            // (Microsoft may give a new refresh token with each refresh: the old one then stops working)
            override fun onRefreshToken(refreshToken: String) {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("refresh", refreshToken).apply()
            }
        }).also { account = it }
    }
}
