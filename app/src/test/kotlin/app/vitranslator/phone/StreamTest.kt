package app.vitranslator.phone

import app.vitranslator.phone.read.StreamOptions
import app.vitranslator.phone.read.StreamStats
import app.vitranslator.phone.read.XboxAuto
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTest {
    @Test
    fun noSettingsIsTheStreamAsBefore() {
        val o = StreamOptions.from(JSONObject())
        assertEquals(StreamOptions(), o)
        assertFalse(o.stats || o.threaded || o.fastRecovery || o.software || o.h265 || o.lowLatency)
        assertEquals(0L, o.readIntervalMs)
        assertEquals(0, o.bitrateKbps)
        assertEquals(30, o.fps)
    }

    @Test
    fun theCoresSettingsAreRead() {
        val o = StreamOptions.from(
            JSONObject("""{"stream_stats":true,"stream_threaded":true,"stream_read_fps":20,"stream_decoder":"software",
                "stream_codec":"h265","stream_fps":30,"stream_bitrate_kbps":8000,"stream_fast_recovery":true}"""),
            lowLatency = true,
        )
        assertTrue(o.stats && o.threaded && o.fastRecovery && o.software && o.h265 && o.lowLatency)
        assertEquals(50L, o.readIntervalMs)
        assertEquals(30, o.fps)
        assertEquals(8000, o.bitrateKbps)
    }

    /** The phone's own defaults: the PS5 at 30 fps and 720p, the Xbox Automatic (1080p by default here; a resolution still 0: not given by the app yet). */
    @Test
    fun thePhonesDefaults() {
        val o = StreamOptions.from(JSONObject("""{"stream_fps":0,"ps5_resolution":0,"xbox_resolution":0}"""))
        assertEquals(listOf(30, 720, 1080), listOf(o.fps, o.psResolution, o.xboxResolution))
        val p = StreamOptions.from(JSONObject("""{"stream_fps":60,"ps5_resolution":1080,"xbox_resolution":720}"""))
        assertEquals(listOf(60, 1080, 720), listOf(p.fps, p.psResolution, p.xboxResolution))
    }

    /** The Xbox's Automatic (the default, also for 0 or nonsense): this phone's height; a choice of the player's is kept. */
    @Test
    fun theXboxAutomaticIsThisPhonesHeight() {
        for (v in listOf("1", "0", "4", "null")) {
            val c = JSONObject("""{"xbox_resolution":$v}""")
            assertEquals(v, StreamOptions.XBOX_AUTO, StreamOptions.xboxChoice(c))
            assertEquals(v, 720, StreamOptions.from(c, xboxAutoHeight = 720).xboxResolution)
            assertEquals(v, 1080, StreamOptions.from(c, xboxAutoHeight = 1080).xboxResolution)
        }
        assertEquals(StreamOptions.XBOX_AUTO, StreamOptions.xboxChoice(JSONObject()))
        for (h in listOf(720, 1080)) {
            val c = JSONObject("""{"xbox_resolution":$h}""")
            assertEquals(h, StreamOptions.xboxChoice(c))
            assertEquals(h, StreamOptions.from(c, xboxAutoHeight = 720).xboxResolution)
            assertEquals(h, StreamOptions.from(c, xboxAutoHeight = 1080).xboxResolution)
        }
    }

    /** Automatic's height: 1080p with a media performance class (S24 Ultra) or an Android 12+ phone with 6 GB; else 720p (P30: Android 10). */
    @Test
    fun theXboxAutomaticsRule() {
        val gb = 1024L * 1024 * 1024
        assertEquals("Galaxy S24 Ultra", 1080, XboxAuto.height(sdk = 34, performanceClass = 34, totalRamBytes = 11 * gb))
        assertEquals("Huawei P30 (Android 10, 6 GB)", 720, XboxAuto.height(sdk = 29, performanceClass = 0, totalRamBytes = 5_600_000_000L))
        assertEquals("a performance class without the memory", 1080, XboxAuto.height(sdk = 31, performanceClass = 31, totalRamBytes = 4 * gb))
        assertEquals("Android 12, 6 GB", 1080, XboxAuto.height(sdk = 31, performanceClass = 0, totalRamBytes = 5_600_000_000L))
        assertEquals("Android 13, 4 GB", 720, XboxAuto.height(sdk = 33, performanceClass = 0, totalRamBytes = 3_700_000_000L))
        assertEquals("Android 11, 12 GB", 720, XboxAuto.height(sdk = 30, performanceClass = 0, totalRamBytes = 12 * gb))
        assertEquals("memory unknown", 720, XboxAuto.height(sdk = 34, performanceClass = 0, totalRamBytes = 0))
    }

    @Test
    fun unknownValuesAreTheDefaults() {
        val o = StreamOptions.from(JSONObject("""{"stream_decoder":"gpu","stream_codec":"av1","stream_fps":45,"stream_bitrate_kbps":-5,"stream_read_fps":null}"""))
        assertEquals(StreamOptions.HARDWARE, o.decoder)
        assertEquals(StreamOptions.H264, o.codec)
        assertEquals(30, o.fps)
        assertEquals(0, o.bitrateKbps)
        assertEquals(0, o.readFps)
    }

    @Test
    fun theStreamLine() {
        val s = StreamStats().apply { width = 1280; height = 720; codec = "H.264"; decoder = "c2.qti.avc.decoder" }
        assertEquals("", s.line(0, 0))
        s.received = 60; s.decoded = 59; s.bytes = 1_250_000; s.decodeUs = 59 * 4000; s.decodeCount = 59; s.lost = 2; s.bad = 1
        assertEquals("60/59/4 fps · decode 4.0 ms · lost 2 · bad 1 · 10000 kbps · 1280×720 H.264 c2.qti.avc.decoder", s.line(1000, 4))
    }
}
