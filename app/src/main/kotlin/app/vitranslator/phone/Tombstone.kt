package app.vitranslator.phone

/**
 * A native crash's record as Android 12+ keeps it (ApplicationExitInfo's trace: the tombstone, in
 * protobuf, debuggerd's tombstone.proto), told in a few lines for the crash report: the signal, the
 * abort message, and the crashing thread's top frames (library and function). Only the fields named
 * here are read; anything else is skipped.
 */
object Tombstone {
    private const val FRAMES = 24

    fun describe(bytes: ByteArray): String? {
        val top = try {
            fields(bytes)
        } catch (e: RuntimeException) {
            return null
        }
        val tid = top.firstOrNull { it.n == 6 }?.v?.toInt()
        val sb = StringBuilder()
        top.firstOrNull { it.n == 10 }?.b?.let { sig ->
            val f = fields(sig)
            val name = f.firstOrNull { it.n == 2 }?.text() ?: "?"
            val code = f.firstOrNull { it.n == 4 }?.text()
            val addr = if (f.any { it.n == 8 && it.v != 0L }) f.firstOrNull { it.n == 9 }?.v else null
            sb.append("Signal: ").append(name)
            code?.takeIf { it.isNotEmpty() }?.let { sb.append(" (").append(it).append(')') }
            addr?.let { sb.append(" at 0x").append(java.lang.Long.toHexString(it)) }
            sb.append('\n')
        }
        top.firstOrNull { it.n == 14 }?.text()?.takeIf { it.isNotBlank() }?.let { sb.append("Abort: ").append(it.take(500)).append('\n') }
        // (threads: a map, tid → Thread; the crashing one is the tombstone's tid)
        val threads = top.filter { it.n == 16 }.mapNotNull { it.b }.map { fields(it) }
        val entry = threads.firstOrNull { e -> e.firstOrNull { it.n == 1 }?.v?.toInt() == tid } ?: threads.firstOrNull()
        val thread = entry?.firstOrNull { it.n == 2 }?.b?.let { fields(it) }
        if (thread != null) {
            sb.append("Thread: ").append(thread.firstOrNull { it.n == 2 }?.text() ?: "?").append('\n')
            thread.filter { it.n == 4 }.mapNotNull { it.b }.take(FRAMES).forEachIndexed { i, fb ->
                val f = fields(fb)
                val pc = f.firstOrNull { it.n == 1 }?.v ?: 0L
                val fn = f.firstOrNull { it.n == 4 }?.text().orEmpty()
                val off = f.firstOrNull { it.n == 5 }?.v ?: 0L
                val file = f.firstOrNull { it.n == 6 }?.text().orEmpty().substringAfterLast('/')
                sb.append("  #").append(i.toString().padStart(2, '0')).append(" pc ").append(java.lang.Long.toHexString(pc)).append("  ").append(file)
                if (fn.isNotEmpty()) sb.append(" (").append(fn).append('+').append(off).append(')')
                sb.append('\n')
            }
        }
        return sb.toString().ifEmpty { null }
    }

    /** One protobuf field: a number ([v]) or bytes ([b]). */
    private class Field(val n: Int, val v: Long?, val b: ByteArray?) {
        fun text() = b?.let { String(it, Charsets.UTF_8) }
    }

    private fun fields(buf: ByteArray): List<Field> {
        val out = ArrayList<Field>()
        var i = 0
        fun varint(): Long {
            var r = 0L
            var shift = 0
            while (true) {
                val x = buf[i++].toInt() and 0xff
                r = r or ((x and 0x7f).toLong() shl shift)
                if (x < 0x80) return r
                shift += 7
                if (shift > 63) throw IllegalStateException("varint")
            }
        }
        while (i < buf.size) {
            val key = varint()
            val n = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> out += Field(n, varint(), null)
                1 -> { i += 8; out += Field(n, null, null) }
                2 -> {
                    val len = varint().toInt()
                    if (len < 0 || i + len > buf.size) throw IllegalStateException("length")
                    out += Field(n, null, buf.copyOfRange(i, i + len))
                    i += len
                }
                5 -> { i += 4; out += Field(n, null, null) }
                else -> throw IllegalStateException("wire type")
            }
        }
        return out
    }
}
