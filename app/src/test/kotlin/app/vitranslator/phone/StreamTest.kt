package app.vitranslator.phone

import app.vitranslator.phone.read.StreamOptions
import app.vitranslator.phone.read.StreamStats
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

    /** The phone's own defaults: the PS5 at 30 fps and 720p, the Xbox at 1080p (a resolution still 0: not given by the app yet). */
    @Test
    fun thePhonesDefaults() {
        val o = StreamOptions.from(JSONObject("""{"stream_fps":0,"ps5_resolution":0,"xbox_resolution":0}"""))
        assertEquals(listOf(30, 720, 1080), listOf(o.fps, o.psResolution, o.xboxResolution))
        val p = StreamOptions.from(JSONObject("""{"stream_fps":60,"ps5_resolution":1080,"xbox_resolution":720}"""))
        assertEquals(listOf(60, 1080, 720), listOf(p.fps, p.psResolution, p.xboxResolution))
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
