package app.vitranslator.phone

import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.YuvSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class LevelsTest {
    /** Y (U = V = 128) as the video range gives it, before any stretch. */
    private fun grey(y: Int): Int {
        val out = ByteArray(4)
        YuvSnapshot.pixel(out, 0, y, 128, 128)
        assertEquals("grey stays grey", out[0], out[1])
        assertEquals("grey stays grey", out[1], out[2])
        return out[0].toInt() and 255
    }

    /** A 320x180 picture: [shade] all over, with [bits] (fraction of the pixels, shade) in its first rows. */
    private fun frame(shade: Int, vararg bits: Pair<Double, Int>): ByteArray {
        val w = 320
        val h = 180
        val px = ByteArray(w * h * 4)
        val shades = IntArray(w * h) { shade }
        var at = 0
        for ((part, s) in bits) {
            val n = (w * h * part).roundToInt()
            for (i in at until at + n) shades[i] = s
            at += n
        }
        for (i in 0 until w * h) {
            px[4 * i] = shades[i].toByte()
            px[4 * i + 1] = shades[i].toByte()
            px[4 * i + 2] = shades[i].toByte()
            px[4 * i + 3] = -1
        }
        return px
    }

    private fun at(px: ByteArray, i: Int) = px[4 * i].toInt() and 255

    private class Clock(var ms: Long = 0) : () -> Long {
        override fun invoke() = ms
    }

    @Test
    fun theVideoRangeToFull() {
        assertEquals(0, grey(16))
        assertEquals(255, grey(235))
        assertTrue(abs(grey(126) - 128) <= 1)
        assertTrue((0..255).zipWithNext().all { (a, b) -> grey(a) <= grey(b) })
    }

    @Test
    fun thePs5sLevelsAreStretchedAsTheyWereTunedOn() {
        // the old fixed stretch (16-235 once more, after the video range), which the PS5's pages were tuned with
        val old = { v: Int -> ((v - 16) * 255.0 / 219).roundToInt().coerceIn(0, 255) }
        val t = Levels.ps5().table(16, 235)!!
        for (v in 0..255) assertTrue("$v", abs((t[v].toInt() and 255) - old(v)) <= 1)
        // (the stream's black and white measured at Y ~ 44 and ~ 212: the pause menu's checks want white >= 226)
        assertTrue((t[grey(44)].toInt() and 255) <= 20)
        assertTrue((t[grey(212)].toInt() and 255) >= 240)
    }

    @Test
    fun aStreamAsWideAsTheGamesIsLeftAsIs() {
        // (the Xbox's WebRTC picture, if its levels are the video range's own: black 0, white 255 once converted)
        val clock = Clock()
        val l = Levels(Levels.TARGET_BLACK, Levels.TARGET_WHITE, clock = clock)
        for (ms in listOf(0L, 20_000L, 200_000L)) {
            clock.ms = ms
            val px = frame(90, 0.05 to 0, 0.05 to 255, 0.2 to 244)
            val before = px.copyOf()
            l.apply(px, 320, 180)
            assertArrayEquals("at $ms ms", before, px)
        }
        assertNull(l.table(0, 255))
    }

    @Test
    fun aNarrowerStreamIsWidenedOnceItsOwnLevelsAreSeen() {
        // (a PS5 with HDR on, which tone-maps the stream itself: say blacks at 48, whites at 205)
        val clock = Clock()
        val l = Levels(16, 235, clock = clock)
        val px = { frame(120, 0.05 to 48, 0.05 to 205) }
        // while the console's usual levels count, its black is no darker than theirs
        clock.ms = 1_000
        var p = px().also { l.apply(it, 320, 180) }
        assertTrue(at(p, 0) > Levels.TARGET_BLACK)
        // after that, its own: black and white where the colour checks want them
        clock.ms = Levels.SEED_MS + 1_000
        p = px().also { l.apply(it, 320, 180) }
        assertTrue("black ${at(p, 0)}", abs(at(p, 0) - Levels.TARGET_BLACK) <= 1)
        val white = at(p, (320 * 180 * 0.05).toInt() + 1)
        assertTrue("white $white", abs(white - Levels.TARGET_WHITE) <= 1)
        assertEquals("48-205", l.shown)
    }

    @Test
    fun aDimSceneKeepsTheWhiteSeenBeforeForAWhile() {
        val clock = Clock()
        val l = Levels(Levels.TARGET_BLACK, Levels.TARGET_WHITE, clock = clock)
        clock.ms = Levels.SEED_MS + 1
        // (white words over the game)
        assertEquals(0 to 250, l.measure(frame(100, 0.02 to 0, 0.02 to 250), 320, 180))
        // a night drive: its brightest is 140, the white seen before still counts
        clock.ms += 30_000
        assertEquals(0 to 250, l.measure(frame(60, 0.02 to 0, 0.02 to 140), 320, 180))
        // long after: the dim scene's own, but never stretched beyond the limits
        clock.ms += Levels.WINDOW_MS + 1_000
        val (_, white) = l.measure(frame(60, 0.02 to 0, 0.02 to 140), 320, 180)
        assertTrue(white >= 176)
    }

    @Test
    fun aFrameAllOneShadeSaysNothing() {
        val clock = Clock()
        val l = Levels(16, 235, clock = clock)
        clock.ms = Levels.SEED_MS + 1
        assertEquals(16 to 235, l.measure(frame(0), 320, 180))
    }

    @Test
    fun aCaptureCardThroughTheCameraIsStretchedOnceAsBefore() {
        val t = Levels.card().table(16, 235)!!
        for (v in 0..255) assertTrue("$v", abs((t[v].toInt() and 255) - ((v - 16) * 255.0 / 219).roundToInt().coerceIn(0, 255)) <= 1)
        // (and its own levels aren't measured: a dark scene stays dark)
        val px = frame(40, 0.5 to 100)
        Levels.card().apply(px, 320, 180)
        assertEquals(((100 - 16) * 255.0 / 219).roundToInt(), at(px, 0))
    }
}
