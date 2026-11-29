package app.vitranslator.phone.read

import org.json.JSONObject
import java.util.Locale

/**
 * The Remote Play stream's options (the shared core's "Streaming" settings, config.json's `stream_*`).
 * Each one's default is the stream as it was before them.
 */
data class StreamOptions(
    /** the stream line over the preview: fps received / decoded / shown, decode time, lost frames, bitrate … */
    val stats: Boolean = false,
    /** the decoder's thread only hands a frame over (the latest; older ones dropped): copying and reading it happen elsewhere */
    val threaded: Boolean = false,
    /** at most this many frames a second turned into a picture for reading (0: as the core paces the reading) */
    val readFps: Int = 0,
    /** "hardware" (the phone's MediaCodec decoder) or "software" (MediaCodec's own software decoder) */
    val decoder: String = HARDWARE,
    /** the hardware decoder's low-latency mode (Android 11's KEY_LOW_LATENCY and the vendors' keys): this app's own switch */
    val lowLatency: Boolean = false,
    /** PS5: "h264" or "h265" */
    val codec: String = H264,
    /** PS5: 60 or 30 frames a second (the core's phone default: 30, as before the setting) */
    val fps: Int = PS_DEFAULT_FPS,
    /** the streams' heights: the PS5's (720 or 1080) and the Xbox's (its Automatic already turned into this phone's height) */
    val psResolution: Int = PS_DEFAULT_RESOLUTION,
    val xboxResolution: Int = XboxAuto.HIGH,
    /** the stream's bitrate in kbps (0: the console's default for the resolution) */
    val bitrateKbps: Int = 0,
    /** a keyframe asked for at once after lost frames or decode errors */
    val fastRecovery: Boolean = false,
) {
    val software get() = decoder == SOFTWARE
    val h265 get() = codec == H265

    /** The least time between two frames turned into pictures for reading (0: no limit of its own). */
    val readIntervalMs: Long get() = if (readFps > 0) 1000L / readFps else 0L

    companion object {
        const val HARDWARE = "hardware"
        const val SOFTWARE = "software"
        const val H264 = "h264"
        const val H265 = "h265"

        /** This phone's stream before the options (the core's phone defaults too): the PS5 at 30 fps and 720p. */
        const val PS_DEFAULT_FPS = 30
        const val PS_DEFAULT_RESOLUTION = 720
        /** The Xbox's "Automatic" in config.json (the core's XBOX_AUTO_RESOLUTION): the height [XboxAuto] picks. The default. */
        const val XBOX_AUTO = 1
        const val XBOX_DEFAULT_RESOLUTION = XBOX_AUTO

        /** A stream height from config.json (0, missing or unknown: [def], the core fills it in once the app gave it its own). */
        fun resolution(c: JSONObject, key: String, def: Int): Int = c.optInt(key, 0).takeIf { it == 720 || it == 1080 } ?: def

        /** The Xbox's setting in config.json: 1080, 720 or [XBOX_AUTO] (0, missing or unknown: Automatic). */
        fun xboxChoice(c: JSONObject): Int = c.optInt("xbox_resolution", 0).takeIf { it == 720 || it == 1080 } ?: XBOX_AUTO

        /** The Xbox's height to stream at: the player's choice, Automatic as [autoHeight] (this phone's, [XboxAuto]). */
        fun xboxHeight(c: JSONObject, autoHeight: Int): Int = xboxChoice(c).let { if (it == XBOX_AUTO) autoHeight else it }

        /**
         * From config.json (the core's), each setting missing or unknown as its default; [lowLatency] is this
         * app's own.
         */
        fun from(c: JSONObject, lowLatency: Boolean = false, xboxAutoHeight: Int = XboxAuto.HIGH): StreamOptions {
            fun int(k: String): Int? = if (c.has(k) && !c.isNull(k)) c.optInt(k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
            fun bool(k: String) = c.has(k) && !c.isNull(k) && c.optBoolean(k, false)
            return StreamOptions(
                stats = bool("stream_stats"),
                threaded = bool("stream_threaded"),
                readFps = int("stream_read_fps")?.coerceIn(0, 120) ?: 0,
                decoder = if (c.optString("stream_decoder") == SOFTWARE) SOFTWARE else HARDWARE,
                lowLatency = lowLatency,
                codec = if (c.optString("stream_codec").lowercase(Locale.ROOT) in listOf("h265", "hevc")) H265 else H264,
                fps = int("stream_fps")?.takeIf { it == 30 || it == 60 } ?: PS_DEFAULT_FPS,
                psResolution = resolution(c, "ps5_resolution", PS_DEFAULT_RESOLUTION),
                xboxResolution = xboxHeight(c, xboxAutoHeight),
                bitrateKbps = int("stream_bitrate_kbps")?.coerceIn(0, 100_000) ?: 0,
                fastRecovery = bool("stream_fast_recovery"),
            )
        }
    }
}

/**
 * The Xbox stream's "Automatic" height (issue #4): 1080p on a phone that keeps up with it, else 720p. A Huawei P30
 * read 1080p late with its screen off while 720p was fine; a Galaxy S24 Ultra is fine at 1080p. A phone that
 * declares Android's media performance class (12 or later: its decoder and processor tested by its maker, as
 * the S24 Ultra does) or, on Android 12 or later, has the memory of a recent upper-range phone gets 1080p.
 */
object XboxAuto {
    const val HIGH = 1080
    const val LOW = 720
    /** Android 12's media performance class (Build.VERSION_CODES.S) */
    const val PERFORMANCE_CLASS = 31
    /** about a 6 GB phone's memory as Android counts it (less than on the box: the system keeps some) */
    const val ENOUGH_RAM_BYTES = 5L * 1024 * 1024 * 1024

    /** The height for these numbers of a phone (pure, for tests): [sdk] Build.VERSION.SDK_INT, [performanceClass] Build.VERSION.MEDIA_PERFORMANCE_CLASS (0: none), [totalRamBytes] ActivityManager's totalMem. */
    fun height(sdk: Int, performanceClass: Int, totalRamBytes: Long): Int = when {
        performanceClass >= PERFORMANCE_CLASS -> HIGH
        sdk >= PERFORMANCE_CLASS && totalRamBytes >= ENOUGH_RAM_BYTES -> HIGH
        else -> LOW
    }

    /** This phone's. */
    fun height(ctx: android.content.Context): Int {
        val sdk = android.os.Build.VERSION.SDK_INT
        val pc = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.VERSION.MEDIA_PERFORMANCE_CLASS else 0
        val ram = try {
            val mi = android.app.ActivityManager.MemoryInfo()
            (ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
            mi.totalMem
        } catch (e: Throwable) {
            0L
        }
        return height(sdk, pc, ram)
    }
}

/**
 * The stream's numbers for the stream line over the preview, as the stream counts them (any thread),
 * turned into rates once a second by [line].
 */
class StreamStats {
    /** frames that came from the console (PS5: whole frames chiaki put together; Xbox: frames WebRTC received) */
    @Volatile var received = 0L
    @Volatile var decoded = 0L
    /** frames lost on the way, and frames the decoder couldn't take or dropped */
    @Volatile var lost = 0L
    @Volatile var bad = 0L
    @Volatile var bytes = 0L
    /** the decode time summed over decodeCount, in µs */
    @Volatile var decodeUs = 0L
    @Volatile var decodeCount = 0L
    @Volatile var keyframes = 0L
    @Volatile var width = 0
    @Volatile var height = 0
    @Volatile var codec = ""
    @Volatile var decoder = ""

    private var last: LongArray? = null
    private var lastAt = 0L

    /** The line as it shows ("" before two samples); [shown] is the frames the preview showed. */
    @Synchronized
    fun line(nowMs: Long, shown: Long): String {
        val now = longArrayOf(received, decoded, shown, bytes, decodeUs, decodeCount)
        val prev = last
        val dt = (nowMs - lastAt).coerceAtLeast(1)
        last = now
        lastAt = nowMs
        if (prev == null) return ""
        val decodeMs = if (now[5] > prev[5]) (now[4] - prev[4]) / 1000.0 / (now[5] - prev[5]) else 0.0
        val s = app.vitranslator.core.StreamStats(
            rate(now[0] - prev[0], dt), rate(now[1] - prev[1], dt), rate(now[2] - prev[2], dt), decodeMs,
            lost.coerceAtLeast(0).toULong(), bad.coerceAtLeast(0).toULong(), (now[3] - prev[3]) * 8.0 / dt,
            width.coerceAtLeast(0).toUInt(), height.coerceAtLeast(0).toUInt(), codec, decoder,
        )
        // (the core words it, the same in every app; a build without the core's library: the same words here)
        return try {
            app.vitranslator.core.streamStatsLine(s)
        } catch (e: Throwable) {
            format(s)
        }
    }

    companion object {
        private fun rate(n: Long, dtMs: Long) = n * 1000.0 / dtMs

        /** The core's line (its stream.rs): "60/60/30 fps · decode 4.1 ms · lost 0 · bad 0 · 14800 kbps · 1920×1080 H.264 MediaCodec". */
        fun format(s: app.vitranslator.core.StreamStats): String {
            val sb = StringBuilder(String.format(Locale.ROOT, "%.0f/%.0f/%.0f fps · decode %.1f ms · lost %d · bad %d · %.0f kbps",
                s.fpsReceived, s.fpsDecoded, s.fpsShown, s.decodeMs, s.lost.toLong(), s.bad.toLong(), s.kbps))
            if (s.width > 0u && s.height > 0u) sb.append(" · ").append(s.width).append('×').append(s.height)
            for (part in listOf(s.codec, s.decoder)) if (part.isNotEmpty()) sb.append(' ').append(part)
            return sb.toString()
        }
    }
}

