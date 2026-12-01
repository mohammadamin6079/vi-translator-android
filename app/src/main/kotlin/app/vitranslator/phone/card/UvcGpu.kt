package app.vitranslator.phone.card

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import app.vitranslator.phone.ps.GlFrames
import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.Reader
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Android's JPEG decoder writing straight into a surface (native/jpeg/jpeg-jni.c, libvit-jpeg.so; Android 11+). */
object JpegNative {
    val available: Boolean = try {
        System.loadLibrary("vit-jpeg")
        available0()
    } catch (e: Throwable) {
        Log.i("JpegNative", "no native JPEG decoder in this build: $e")
        false
    }

    @JvmStatic
    @JvmName("available")
    private external fun available0(): Boolean

    @JvmStatic
    external fun attach(surface: Surface, width: Int, height: Int): Long

    @JvmStatic
    external fun draw(handle: Long, jpeg: ByteBuffer, len: Int): Boolean

    @JvmStatic
    external fun detach(handle: Long)
}

/**
 * A capture card's MJPEG through the GPU, as the PS5's video and a card opened as a camera are (GlFrames): each
 * picture lands in GlFrames' surface, which shows it on screen ([app.vitranslator.phone.ps.VideoOut]) and gives
 * the reading its copies. So the phone decodes each JPEG once, and nothing is drawn on the main thread (the
 * bitmaps' way showed 20-25 pictures a second full screen on a mid-range phone, whatever the card sent).
 *
 * The JPEGs go, in order of preference: to the phone's own MJPEG video decoder, where it has one (its video
 * chip: as Remote Play's video); else to Android's JPEG decoder, which writes into the surface from native code
 * (Android 11+), on its own thread, up to 30 a second. [start] false: neither (the bitmaps' way, UvcFrame).
 */
class UvcGpu(private val width: Int, private val height: Int, private val reader: Reader, private val first: () -> Unit) {
    private var gl: GlFrames? = null
    private var codec: MediaCodec? = null
    private var window = 0L
    private var frames = 0L

    // (the native way: one picture at a time on its own thread; the card's next one waits in `next`)
    private var drawThread: HandlerThread? = null
    private var drawer: Handler? = null
    private val busy = AtomicBoolean(false)
    private var next: ByteBuffer? = null
    private var lastAt = 0L

    /** how the pictures are made, for the log and the stream line */
    var how = ""
        private set

    fun start(): Boolean {
        val g = GlFrames(width, height, levels = Levels.card()) { frame ->
            if (frames++ == 0L) first()
            try {
                reader.offer(frame)
            } catch (e: RuntimeException) {
                Log.w(TAG, "frame", e)
            }
        }
        val surface = if (g.start()) g.surface else null
        if (surface == null) {
            g.stop()
            return false
        }
        gl = g
        codec = hardware(surface)
        if (codec != null) return true
        if (JpegNative.available) {
            window = JpegNative.attach(surface, width, height)
            if (window != 0L) {
                how = "JPEG → GPU"
                drawThread = HandlerThread("card-jpeg", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
                drawer = Handler(drawThread!!.looper)
                Log.i(TAG, "MJPEG ${width}x$height: Android's JPEG decoder into the GPU's surface")
                return true
            }
        }
        g.stop()
        gl = null
        return false
    }

    /** The phone's MJPEG video decoder, rendering into [surface], when it has one that starts. */
    private fun hardware(surface: Surface): MediaCodec? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (mime in listOf("video/mjpeg", "video/x-motion-jpeg")) {
            val format = MediaFormat.createVideoFormat(mime, width, height)
            val name = list.findDecoderForFormat(format) ?: continue
            try {
                val c = MediaCodec.createByCodecName(name)
                c.configure(format, surface, null, 0)
                c.start()
                how = "MJPEG decoder $name"
                Log.i(TAG, "MJPEG ${width}x$height: the phone's decoder $name")
                return c
            } catch (e: Exception) {
                Log.w(TAG, "decoder $name didn't start", e)
            }
        }
        return null
    }

    /** One JPEG from the card (on libuvc's thread; [data] valid only during the call). */
    fun frame(data: ByteBuffer) {
        val c = codec
        if (c != null) {
            hardwareFrame(c, data)
            return
        }
        val d = drawer ?: return
        // (up to 30 a second: a card's 60 would only make the phone decode twice as much for the same picture)
        val now = SystemClock.elapsedRealtime()
        if (now - lastAt < 33 || !busy.compareAndSet(false, true)) return
        lastAt = now
        val src = data.duplicate().apply { rewind() }
        val n = src.remaining()
        val buf = next?.takeIf { it.capacity() >= n } ?: ByteBuffer.allocateDirect(n + n / 4).also { next = it }
        buf.clear()
        buf.put(src)
        d.post {
            try {
                if (window != 0L) JpegNative.draw(window, buf, n)
            } finally {
                busy.set(false)
            }
        }
    }

    private fun hardwareFrame(c: MediaCodec, data: ByteBuffer) {
        try {
            val i = c.dequeueInputBuffer(0)
            if (i >= 0) {
                val inBuf = c.getInputBuffer(i)
                val src = data.duplicate().apply { rewind() }
                val n = src.remaining()
                if (inBuf != null && inBuf.capacity() >= n) {
                    inBuf.clear()
                    inBuf.put(src)
                    c.queueInputBuffer(i, 0, n, SystemClock.elapsedRealtimeNanos() / 1000, 0)
                } else {
                    c.queueInputBuffer(i, 0, 0, 0, 0)
                }
            }
            val info = MediaCodec.BufferInfo()
            while (true) {
                val o = c.dequeueOutputBuffer(info, 0)
                if (o >= 0) c.releaseOutputBuffer(o, true) else if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break
            }
        } catch (e: Exception) {
            Log.w(TAG, "MJPEG decoder", e)
        }
    }

    fun stop() {
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        val w = window
        window = 0L
        drawer?.post { if (w != 0L) JpegNative.detach(w) }
        drawThread?.quitSafely()
        drawThread = null
        drawer = null
        gl?.stop()
        gl = null
    }

    companion object {
        private const val TAG = "UvcGpu"
    }
}
