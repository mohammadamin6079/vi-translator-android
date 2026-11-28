package app.vitranslator.phone.xbox

import android.content.Context

/**
 * An Xbox the account can stream from. The account's list and a stream session's steps on
 * Microsoft's servers ("xHome") are the shared core's (`XboxAccount.consoles`, `XboxSession`).
 */
data class XboxConsole(val serverId: String, val name: String, val type: String, val powerState: String) {
    val asleep get() = powerState.equals("ConnectedStandby", true) || powerState.equals("Off", true)

    companion object {
        /** A console from the core's list. */
        fun of(c: app.vitranslator.core.XboxConsoleInfo) = XboxConsole(c.id, c.name, c.kind, c.power)

        /** The console chosen in Setup (kept with the sign-in; signing out forgets it). */
        fun saved(ctx: Context): XboxConsole? {
            val p = ctx.getSharedPreferences("xbox", Context.MODE_PRIVATE)
            val id = p.getString("console_id", null) ?: return null
            return XboxConsole(id, p.getString("console_name", "") ?: "", p.getString("console_type", "") ?: "", "")
        }

        fun save(ctx: Context, c: XboxConsole) {
            ctx.getSharedPreferences("xbox", Context.MODE_PRIVATE).edit()
                .putString("console_id", c.serverId).putString("console_name", c.name).putString("console_type", c.type).apply()
        }
    }
}
