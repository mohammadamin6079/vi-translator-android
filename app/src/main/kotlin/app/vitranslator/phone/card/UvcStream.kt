package app.vitranslator.phone.card

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.ui.T
import java.nio.ByteBuffer

/**
 * A capture card read with the app's own USB video driver (UvcNative: libuvc over libusb), for the
 * phones that see the card over USB but don't offer it to apps as a camera (CardStream's first
 * choice). Android's USB host API opens the card (the user allows it once per plugging in, or
 * always when the app is chosen for it), libusb reads it through that file descriptor.
 *
 * The mode: the card's own list of formats, from its USB descriptors (UvcFormats), best first; one
 * that doesn't start, or sends nothing for a few seconds, gives way to the next. Unplugged: the
 * stream waits for a card to be plugged in again (asking for the USB permission again if Android
 * needs it), for a while, then ends.
 */
class UvcStream(
    private val ctx: Context,
    private val reader: Reader,
    private val big: Boolean,
    private val listener: (CardStream.State, String?) -> Unit,
) {
    private val thread = HandlerThread("uvc").apply { start() }

    init {
        reader.livePreview = true
    }
    private val handler = Handler(thread.looper)
    private val usb = ctx.getSystemService(UsbManager::class.java)

    private var device: UsbDevice? = null
    private var conn: UsbDeviceConnection? = null
    private var handle = 0L
    private var modes: List<UvcFormats.Mode> = emptyList()
    private var modeAt = 0
    private var mode: UvcFormats.Mode? = null
    private var receiver: BroadcastReceiver? = null
    private var waitingSince = 0L

    @Volatile
    private var stopped = false

    @Volatile
    private var lastFrameAt = 0L

    /** frames the card gave (all of them, read or not) */
    @Volatile
    var frames = 0L
        private set

    /** the mode in use, once streaming ("MJPEG 1920x1080@60"), and the better ones that didn't work before it ("MJPEG 1280x720@60 (MJPEG 1920x1080@30: no frame)") */
    @Volatile
    var size: String? = null
        private set

    private val sink = object : UvcNative.Sink {
        override fun onFrame(data: ByteBuffer, format: Int, width: Int, height: Int) {
            if (stopped) return
            frames++
            val first = lastFrameAt == 0L
            lastFrameAt = SystemClock.elapsedRealtime()
            if (first) handler.post { streaming() }
            val kind = UvcFormats.Kind.entries.firstOrNull { it.code == format } ?: return
            // (MJPEG through the GPU, as the PS5's video: see UvcGpu; tried once per mode, else the bitmaps' way)
            if (kind == UvcFormats.Kind.MJPEG) {
                if (gpu == null && !gpuTried) {
                    gpuTried = true
                    val g = UvcGpu(width, height, reader) {}
                    if (g.start()) {
                        gpu = g
                        reader.livePreview = false
                        handler.post { if (size != null && !size!!.contains("·")) size = "$size · ${g.how}" }
                    } else {
                        Log.i(TAG, "MJPEG: no decoder into the GPU here, the bitmaps' way")
                    }
                }
                gpu?.let {
                    it.frame(data)
                    return
                }
            }
            try {
                val f = UvcFrame(data, kind, width, height)
                // (the preview at the card's own pace, not only the frames read, a few a second)
                reader.offerPreview { f.snapshot().let { s -> { s.preview() } } }
                reader.offer(f)
            } catch (e: RuntimeException) {
                Log.w(TAG, "frame", e)
            }
        }
    }

    /** Reads [d] (a USB video device the app may use: UsbCards.hasPermission). */
    fun start(d: UsbDevice) {
        watch()
        handler.post { open(d) }
    }

    private fun open(d: UsbDevice) {
        if (stopped) return
        if (!UvcNative.available) return fail(T("this build has no USB video driver"))
        val c = try {
            usb?.openDevice(d)
        } catch (e: SecurityException) {
            Log.w(TAG, "openDevice", e)
            null
        }
        if (c == null) return fail(T("the capture card could not be opened over USB (is another app using it?)"))
        device = d
        conn = c
        val formats = UvcFormats.parse(c.rawDescriptors ?: ByteArray(0))
        Log.i(TAG, "${UsbCards.nameOf(d)} ${UsbCards.transferOf(d) ?: ""}: ${UvcFormats.describe(formats)}")
        modes = UvcFormats.candidates(formats, big)
        modeAt = 0
        startedAny = false
        tried.clear()
        if (modes.isEmpty()) {
            val has = formats.joinToString { it.name }.ifEmpty { "-" }
            return fail(T("the capture card sends no picture the app can read (MJPEG, YUY2 or NV12; it has: {formats})", "formats" to has))
        }
        val h = UvcNative.open(c.fileDescriptor)
        Log.i(TAG, "open: ${if (uvcOpenFailed(h)) UvcNative.errorName(h.toInt()) else "ok"}; modes to try: ${modes.joinToString()}")
        if (uvcOpenFailed(h)) return fail(T("the capture card could not be opened over USB: {error}", "error" to UvcNative.errorName(h.toInt())))
        handle = h
        tryNext()
    }

    /** Starts the next mode on the list (the first, at the start). */
    private fun tryNext() {
        if (stopped || handle == 0L) return
        UvcNative.stop(handle)
        size = null
        while (modeAt < modes.size) {
            val m = modes[modeAt++]
            lastFrameAt = 0L
            val r = UvcNative.start(handle, m.kind.code, m.width, m.height, m.fps, sink)
            if (r == 0) {
                startedAny = true
                mode = m
                size = m.toString()
                Log.i(TAG, "streaming $m")
                listener(CardStream.State.WAITING, T("Waiting for the capture card's picture ({mode}, the app's USB video driver)…", "mode" to m))
                val startedAt = SystemClock.elapsedRealtime()
                handler.postDelayed({ checkFrames(m, startedAt) }, FIRST_FRAME_MS)
                return
            }
            Log.w(TAG, "$m: ${UvcNative.errorName(r)}")
            tried += "$m: ${UvcNative.errorName(r)}"
        }
        fail(
            if (startedAny) T("the app's USB video driver got no picture from the capture card ({modes}): is the console on, and its HDMI plugged into the card's HDMI in?", "modes" to tried.joinToString("; "))
            else T("the capture card didn't start in any of its modes ({modes})", "modes" to tried.joinToString("; ")),
        )
    }

    /** No frame for a while: the next mode (or the card stopped sending). */
    private fun checkFrames(m: UvcFormats.Mode, startedAt: Long) {
        if (stopped || mode != m || handle == 0L) return
        val now = SystemClock.elapsedRealtime()
        val last = lastFrameAt
        if (last == 0L) {
            Log.w(TAG, "$m: no frame in ${now - startedAt} ms")
            tried += "$m: " + T("no frame")
            tryNext()
            return
        }
        if (now - last > STALL_MS) {
            // (a card with no HDMI picture may send nothing; it's said, and kept waiting)
            Log.w(TAG, "$m: no frame for ${now - last} ms")
        }
        handler.postDelayed({ checkFrames(m, startedAt) }, CHECK_MS)
    }

    /** a mode sent its first frame: said once */
    private fun streaming() {
        val m = mode ?: return
        if (stopped || reported == m) return
        reported = m
        size = if (tried.isEmpty()) m.toString() else "$m (${tried.joinToString("; ")})"
        Log.i(TAG, "first frame: $size")
        listener(CardStream.State.STREAMING, null)
    }

    private var reported: UvcFormats.Mode? = null

    /** the MJPEG pictures through the GPU (UvcGpu), once tried for the mode in use */
    @Volatile
    private var gpu: UvcGpu? = null

    @Volatile
    private var gpuTried = false

    /** a mode started without an error (and none sent a frame: the card has no picture, not a mode it can't send) */
    private var startedAny = false

    /** the modes tried, and how each went, for the message when none works */
    private val tried = mutableListOf<String>()

    /** Lets the card go (stream, libusb, the USB connection), on the driver's thread. */
    private fun release() {
        if (handle != 0L) {
            UvcNative.close(handle)
            handle = 0L
        }
        gpu?.stop()
        gpu = null
        gpuTried = false
        reader.livePreview = true
        try {
            conn?.close()
        } catch (_: Exception) {
        }
        conn = null
        mode = null
        reported = null
        size = null
    }

    private fun fail(msg: String) {
        release()
        if (!stopped) listener(CardStream.State.FAILED, msg)
    }

    // ---- unplugged and plugged in again

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun watch() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                @Suppress("DEPRECATION")
                val d = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
                when (i.action) {
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> handler.post { unplugged(d) }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> handler.post { pluggedIn(d) }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // (the system's broadcasts reach a receiver that isn't exported)
        if (Build.VERSION.SDK_INT >= 33) ctx.applicationContext.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        else ctx.applicationContext.registerReceiver(r, filter)
        receiver = r
    }

    private fun unplugged(d: UsbDevice) {
        val ours = device ?: return
        if (stopped || d.deviceName != ours.deviceName) return
        Log.i(TAG, "unplugged: ${UsbCards.nameOf(d)}")
        release()
        device = null
        waitingSince = SystemClock.elapsedRealtime()
        listener(CardStream.State.WAITING, T("The capture card was unplugged: plug it in again to go on."))
        handler.postDelayed({
            if (!stopped && device == null && SystemClock.elapsedRealtime() - waitingSince >= REPLUG_MS) {
                listener(CardStream.State.ENDED, T("the capture card was unplugged"))
            }
        }, REPLUG_MS)
    }

    private fun pluggedIn(d: UsbDevice) {
        if (stopped || device != null || waitingSince == 0L || !UsbCards.isVideo(d)) return
        Log.i(TAG, "plugged in again: ${UsbCards.nameOf(d)}")
        waitingSince = 0L
        listener(CardStream.State.WAITING, T("Opening the capture card…"))
        // (Android forgets the permission when a card is unplugged, unless the app was chosen for it "always")
        UsbCards.requestPermission(ctx, d) { granted ->
            if (!granted) handler.post { fail(T("USB access to the capture card wasn't allowed")) }
            else handler.post { open(d) }
        }
    }

    fun stop() {
        stopped = true
        receiver?.let {
            try {
                ctx.applicationContext.unregisterReceiver(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        receiver = null
        handler.post {
            release()
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "UvcStream"

        /** how long a mode may take to send its first frame before the next is tried */
        private const val FIRST_FRAME_MS = 5000L

        private const val CHECK_MS = 2000L
        private const val STALL_MS = 5000L

        /** how long an unplugged card is waited for */
        private const val REPLUG_MS = 120_000L
    }
}
