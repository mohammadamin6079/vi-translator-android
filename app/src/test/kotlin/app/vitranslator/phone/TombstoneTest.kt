package app.vitranslator.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class TombstoneTest {
    private fun varint(o: ByteArrayOutputStream, v: Long) {
        var x = v
        while (x >= 0x80) {
            o.write(((x and 0x7f) or 0x80).toInt())
            x = x ushr 7
        }
        o.write(x.toInt())
    }

    private fun msg(vararg parts: Pair<Int, Any>): ByteArray {
        val o = ByteArrayOutputStream()
        for ((n, v) in parts) {
            when (v) {
                is Long -> { varint(o, (n shl 3).toLong()); varint(o, v) }
                is Int -> { varint(o, (n shl 3).toLong()); varint(o, v.toLong()) }
                is String -> { val b = v.toByteArray(); varint(o, ((n shl 3) or 2).toLong()); varint(o, b.size.toLong()); o.write(b) }
                is ByteArray -> { varint(o, ((n shl 3) or 2).toLong()); varint(o, v.size.toLong()); o.write(v) }
            }
        }
        return o.toByteArray()
    }

    @Test
    fun crashingThread() {
        val frame0 = msg(1 to 0x1234L, 4 to "abort", 5 to 8L, 6 to "/apex/com.android.runtime/lib64/bionic/libc.so")
        val frame1 = msg(1 to 0x99L, 6 to "/data/app/x/lib/arm64/libjingle_peerconnection_so.so")
        val crashing = msg(1 to 42, 2 to "signaling_threa", 4 to frame0, 4 to frame1)
        val other = msg(1 to 7, 2 to "main")
        val t = msg(
            1 to 3, 6 to 42,
            10 to msg(1 to 6, 2 to "SIGABRT", 4 to "SI_TKILL"),
            14 to "Check failed: !env->ExceptionCheck()",
            16 to msg(1 to 7, 2 to other),
            16 to msg(1 to 42, 2 to crashing),
        )
        assertEquals(
            "Signal: SIGABRT (SI_TKILL)\nAbort: Check failed: !env->ExceptionCheck()\nThread: signaling_threa\n" +
                "  #00 pc 1234  libc.so (abort+8)\n  #01 pc 99  libjingle_peerconnection_so.so\n",
            Tombstone.describe(t),
        )
    }

    @Test
    fun notATombstone() {
        assertNull(Tombstone.describe(byteArrayOf(0x0a, 0x7f)))
    }
}
