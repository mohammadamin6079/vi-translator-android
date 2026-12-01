package app.vitranslator.phone.card

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.vitranslator.phone.read.Frame
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.read.Snapshot
import java.nio.ByteBuffer

/**
 * A frame from the app's USB video driver (UvcStream), as the card sent it: a JPEG (MJPEG) or
 * uncompressed YUY2 or NV12. The snapshot only copies the bytes (on libuvc's thread, and only for
 * the frames the Reader takes, about 4 a second); the picture is made on the reading thread:
 * a JPEG decoded by Android (BitmapFactory: libjpeg-turbo, or the phone's hardware JPEG decoder
 * where it has one), the YUV ones converted here.
 */
class UvcFrame(private val data: ByteBuffer, private val kind: UvcFormats.Kind, private val width: Int, private val height: Int) : Frame {
    override fun snapshot(): UvcSnapshot {
        val d = data.duplicate()
        d.rewind()
        val bytes = ByteArray(d.remaining()).also { d.get(it) }
        return UvcSnapshot(bytes, kind, width, height)
    }
}

class UvcSnapshot(private val bytes: ByteArray, private val kind: UvcFormats.Kind, override val width: Int, override val height: Int) : Snapshot {
    override fun rgba(): ByteArray = when (kind) {
        UvcFormats.Kind.YUY2 -> UvcPixels.yuy2(bytes, width, height)
        UvcFormats.Kind.NV12 -> UvcPixels.nv12(bytes, width, height)
        UvcFormats.Kind.MJPEG -> jpeg()
    }

    /**
     * The picture for the preview, at most [Reader.previewWidth] wide: a JPEG decoded at half or a
     * quarter of its size where that is still as wide (quicker), at its own size full screen.
     */
    fun preview(): Bitmap? {
        if (kind != UvcFormats.Kind.MJPEG) return Reader.small(rgba(), width, height)
        val most = Reader.previewWidth
        var sample = 1
        while (width / (sample * 2) >= most) sample *= 2
        val w = (width + sample - 1) / sample
        val h = (height + sample - 1) / sample
        fun decode(into: Bitmap?) = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inSampleSize = sample
                inMutable = true
                inBitmap = into
            },
        )
        // (a slot of its own: two pictures are made at once, never in the same bitmap)
        val (slot, reuse) = PreviewBitmaps.take(w, h)
        val b = try {
            decode(reuse)
        } catch (_: IllegalArgumentException) {
            // (the JPEG at another size than the card said: a new picture)
            decode(null)
        } ?: return null
        PreviewBitmaps.put(slot, b)
        return b
    }

    private fun jpeg(): ByteArray {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        var b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: throw IllegalStateException("a JPEG frame that doesn't decode")
        if (b.width != width || b.height != height) {
            // (the card's JPEG at another size than it said: the reading expects the size it was told)
            val s = Bitmap.createScaledBitmap(b, width, height, true)
            b.recycle()
            b = s
        }
        // (ARGB_8888 is RGBA in memory)
        val out = ByteBuffer.allocate(b.byteCount)
        b.copyPixelsToBuffer(out)
        b.recycle()
        return out.array()
    }
}

/**
 * The live preview's pictures, made again in the same few bitmaps (up to 30 a second at 1080p: a
 * new 8 MB bitmap for each would keep the garbage collector busy, and the picture stutter). One is
 * reused once [COUNT] newer ones were made: by then the screen shows a newer one (the preview skips
 * frames while one is being made).
 */
private object PreviewBitmaps {
    // (two being made, one on screen, one handed to it: a bitmap is made again only after three newer ones)
    private const val COUNT = Reader.LIVE_THREADS + 2
    private val made = arrayOfNulls<Bitmap>(COUNT)
    private var next = 0

    /** the next slot, taken (no other picture is made in it now), and its bitmap to make the picture in again, when it fits */
    @Synchronized
    fun take(w: Int, h: Int): Pair<Int, Bitmap?> {
        val slot = next
        next = (next + 1) % COUNT
        return slot to made[slot]?.takeIf { it.width == w && it.height == h && it.isMutable && !it.isRecycled }
    }

    @Synchronized
    fun put(slot: Int, b: Bitmap) {
        made[slot] = b
    }
}

/**
 * A card's uncompressed YUV to RGBA: BT.709 (an HD picture's), limited range (16-235, as HDMI sends
 * video) to full. Unlike the PS5's stream (YuvSnapshot), the card's levels are the HDMI picture's
 * own, which the game pages' colour checks are tuned on: no extra stretch.
 */
object UvcPixels {
    /** YUY2 (YUYV): Y0 U Y1 V for each two pixels */
    fun yuy2(src: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 4)
        val stride = w * 2
        for (row in 0 until h) {
            var s = row * stride
            var o = row * w * 4
            var col = 0
            while (col < w) {
                val u = src[s + 1].toInt() and 255
                val v = src[s + 3].toInt() and 255
                pixel(out, o, src[s].toInt() and 255, u, v)
                if (col + 1 < w) pixel(out, o + 4, src[s + 2].toInt() and 255, u, v)
                s += 4
                o += 8
                col += 2
            }
        }
        return out
    }

    /** NV12: the Y plane, then U and V interleaved at half size */
    fun nv12(src: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 4)
        val uv = w * h
        var o = 0
        for (row in 0 until h) {
            val c = uv + (row shr 1) * w
            for (col in 0 until w) {
                val ci = c + (col and 1.inv())
                pixel(out, o, src[row * w + col].toInt() and 255, src[ci].toInt() and 255, src[ci + 1].toInt() and 255)
                o += 4
            }
        }
        return out
    }

    /** One pixel's Y, U, V (0..255) as RGBA at out[i] (fixed point, x1024: BT.709's factors times 255/219 and 255/224). */
    @Suppress("NOTHING_TO_INLINE")
    inline fun pixel(out: ByteArray, i: Int, y: Int, u: Int, v: Int) {
        val c = 1192 * (y - 16)
        val uu = u - 128
        val vv = v - 128
        out[i] = ((c + 1836 * vv + 512) shr 10).coerceIn(0, 255).toByte()
        out[i + 1] = ((c - 218 * uu - 546 * vv + 512) shr 10).coerceIn(0, 255).toByte()
        out[i + 2] = ((c + 2163 * uu + 512) shr 10).coerceIn(0, 255).toByte()
        out[i + 3] = -1
    }
}
