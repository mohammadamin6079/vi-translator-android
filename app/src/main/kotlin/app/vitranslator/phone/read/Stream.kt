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
    /** PS5: 60 or 30 frames a second, null for this app's own (30) */
    val fps: Int? = null,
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

        /** The PS5's frame rate on this phone before the option: 30 (the reading needs no more). */
        const val PS_DEFAULT_FPS = 30

        /** From config.json (the core's), each setting missing or unknown as its default; [lowLatency] is this app's own. */
        fun from(c: JSONObject, lowLatency: Boolean = false): StreamOptions {
            fun int(k: String): Int? = if (c.has(k) && !c.isNull(k)) c.optInt(k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
            fun bool(k: String) = c.has(k) && !c.isNull(k) && c.optBoolean(k, false)
            return StreamOptions(
                stats = bool("stream_stats"),
                threaded = bool("stream_threaded"),
                readFps = int("stream_read_fps")?.coerceIn(0, 120) ?: 0,
                decoder = if (c.optString("stream_decoder") == SOFTWARE) SOFTWARE else HARDWARE,
                lowLatency = lowLatency,
                codec = if (c.optString("stream_codec").lowercase(Locale.ROOT) in listOf("h265", "hevc")) H265 else H264,
                fps = int("stream_fps")?.takeIf { it == 30 || it == 60 },
                bitrateKbps = int("stream_bitrate_kbps")?.coerceIn(0, 100_000) ?: 0,
                fastRecovery = bool("stream_fast_recovery"),
            )
        }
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
        return format(
            rate(now[0] - prev[0], dt), rate(now[1] - prev[1], dt), rate(now[2] - prev[2], dt),
            (now[4] - prev[4]).takeIf { now[5] > prev[5] }?.let { it / 1000.0 / (now[5] - prev[5]) },
            lost, bad, (now[3] - prev[3]) * 8 / dt, width, height, codec, decoder,
        )
    }

    companion object {
        private fun rate(n: Long, dtMs: Long) = n * 1000.0 / dtMs

        /** "rx 60 · dec 60 · shown 4 fps · 3.1 ms · lost 0/0 · 12.3 Mb/s · 1280x720 H.264 (c2.qti.avc.decoder)" */
        fun format(rx: Double, dec: Double, shown: Double, decodeMs: Double?, lost: Long, bad: Long, kbps: Long, w: Int, h: Int, codec: String, decoder: String): String {
            val sb = StringBuilder()
            sb.append(String.format(Locale.ROOT, "rx %.0f · dec %.0f · shown %.0f fps", rx, dec, shown))
            if (decodeMs != null) sb.append(String.format(Locale.ROOT, " · %.1f ms", decodeMs))
            sb.append(" · lost ").append(lost).append('/').append(bad)
            sb.append(if (kbps >= 1000) String.format(Locale.ROOT, " · %.1f Mb/s", kbps / 1000.0) else " · $kbps kb/s")
            if (w > 0 && h > 0) sb.append(" · ").append(w).append('x').append(h)
            if (codec.isNotEmpty()) sb.append(' ').append(codec)
            if (decoder.isNotEmpty()) sb.append(" (").append(decoder).append(')')
            return sb.toString()
        }
    }
}

/** The WebRTC offer's changes for the stream's options (the Xbox's). */
object StreamSdp {
    /**
     * The video's most bitrate asked for in the offer (b=AS on its m-section, kbps; 0: the offer as it
     * is). The console may keep to it or not: the receiver can only ask.
     */
    fun videoBitrate(sdp: String, kbps: Int): String {
        if (kbps <= 0) return sdp
        val eol = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val out = StringBuilder()
        var inVideo = false
        var added = false
        for (line in sdp.split(eol)) {
            if (line.startsWith("m=")) {
                inVideo = line.startsWith("m=video")
                added = false
            } else if (inVideo && line.startsWith("b=AS:")) {
                continue
            }
            out.append(line).append(eol)
            // (b= comes after the m-section's c= line)
            if (inVideo && !added && line.startsWith("c=")) {
                out.append("b=AS:").append(kbps).append(eol)
                added = true
            }
        }
        // (split leaves an empty last piece after the final line break: not doubled)
        return out.toString().removeSuffix(eol).let { if (sdp.endsWith(eol)) it else it.removeSuffix(eol) }
    }
}
