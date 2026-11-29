package app.vitranslator.phone.card

import android.util.Log
import java.nio.ByteBuffer

/**
 * The app's own USB video driver: libuvc over libusb (native/uvc/uvc-jni.c, libvit-uvc.so). It
 * works on a card Android's USB host API opened (its file descriptor); libusb never scans the bus.
 */
object UvcNative {
    /** the library is in this build (a build without the native libraries has no USB video driver) */
    val available: Boolean = try {
        System.loadLibrary("vit-uvc")
        true
    } catch (e: Throwable) {
        Log.w("UvcNative", "no USB video driver in this build: $e")
        false
    }

    /** gets each frame, on libuvc's thread; [data] is only valid during the call */
    interface Sink {
        fun onFrame(data: ByteBuffer, format: Int, width: Int, height: Int)
    }

    /** a handle, or 0 or a negative libuvc/libusb error: see [uvcOpenFailed] */
    @JvmStatic
    external fun open(fd: Int): Long

    /** 0, or a negative libuvc/libusb error; [format] is UvcFormats.Kind.code, [fps] 0 for any */
    @JvmStatic
    external fun start(handle: Long, format: Int, width: Int, height: Int, fps: Int, sink: Sink): Int

    @JvmStatic
    external fun stop(handle: Long)

    @JvmStatic
    external fun close(handle: Long)

    @JvmStatic
    external fun errorName(code: Int): String
}

/**
 * Whether what UvcNative.open returned is an error. Not "<= 0": the handle is a native pointer, and
 * a negative Long is a good handle too. On 64-bit Android 11+ the heap tags its pointers in the top
 * byte (0xb4…), and on 32-bit a pointer from 0x80000000 up is sign-extended. The errors are the
 * libuvc/libusb codes, all from -1 to -99.
 */
fun uvcOpenFailed(h: Long): Boolean = h in -255L..0L
