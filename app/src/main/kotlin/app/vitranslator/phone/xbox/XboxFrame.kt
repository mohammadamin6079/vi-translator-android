package app.vitranslator.phone.xbox

import android.graphics.Rect
import app.vitranslator.phone.read.Frame
import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.Snapshot
import app.vitranslator.phone.read.YuvSnapshot
import org.webrtc.VideoFrame

/**
 * A frame of the Xbox stream, as WebRTC decoded it (a GPU texture with the phone's decoder). The
 * planes are made (I420) and copied only when the reader takes the frame; the colours are
 * converted later, on the reading thread, as the PS5's are (YuvSnapshot), with the stream's own
 * [levels] (measured on its frames: the Xbox's picture isn't the PS5's).
 */
class XboxFrame(private val frame: VideoFrame, private val levels: Levels) : Frame {
    override fun snapshot(): Snapshot {
        val i420 = i420() ?: throw IllegalStateException("no I420 picture")
        try {
            val w = i420.width
            val h = i420.height
            return YuvSnapshot(
                Rect(0, 0, w, h),
                bytes(i420.dataY, i420.strideY * h), i420.strideY, 1,
                bytes(i420.dataU, i420.strideU * ((h + 1) / 2)), bytes(i420.dataV, i420.strideV * ((h + 1) / 2)), i420.strideU, 1,
                levels,
            )
        } finally {
            i420.release()
        }
    }

    /**
     * The threaded stream option: only the I420 picture is made here (the texture must be let go on
     * WebRTC's thread); the planes aren't copied, they're converted straight from it on the reading
     * thread ([I420Snapshot]).
     */
    override fun snapshotLater(done: (Snapshot?) -> Unit) {
        val i420 = try {
            i420()
        } catch (e: RuntimeException) {
            null
        }
        done(i420?.let { I420Snapshot(it, levels) })
    }

    /**
     * The picture as I420, at most [MAX_HEIGHT] lines: the Xbox streams at the console's own video
     * setting (1440p when it's set to 4K, even with 1080p chosen here), and every line more is copied
     * from the GPU and converted on the CPU for each frame read, for no better reading (the game's
     * text is read at 1080p, as the PS5's). A bigger picture is scaled down on the GPU, in the copy.
     */
    private fun i420(): VideoFrame.I420Buffer? {
        val b = frame.buffer
        if (b.height <= MAX_HEIGHT) return b.toI420()
        val w = (b.width.toLong() * MAX_HEIGHT / b.height).toInt() and 1.inv()
        val scaled = b.cropAndScale(0, 0, b.width, b.height, w, MAX_HEIGHT)
        try {
            return scaled.toI420()
        } finally {
            scaled.release()
        }
    }

    companion object {
        /** the tallest picture the reader is given */
        const val MAX_HEIGHT = 1080
    }

    private fun bytes(b: java.nio.ByteBuffer, size: Int): ByteArray {
        val d = b.duplicate()
        d.rewind()
        return ByteArray(minOf(size, d.remaining())).also { d.get(it) }
    }
}

/** WebRTC's I420 picture to RGBA, row by row from its own buffers (released once converted). */
class I420Snapshot(private val i420: VideoFrame.I420Buffer, private val levels: Levels) : Snapshot {
    override val width: Int = i420.width
    override val height: Int = i420.height

    override fun rgba(): ByteArray {
        try {
            val w = width
            val h = height
            val out = ByteArray(w * h * 4)
            val cw = (w + 1) / 2
            val yRow = ByteArray(w)
            val uRow = ByteArray(cw)
            val vRow = ByteArray(cw)
            val dy = i420.dataY.duplicate()
            val du = i420.dataU.duplicate()
            val dv = i420.dataV.duplicate()
            var i = 0
            for (row in 0 until h) {
                dy.position(row * i420.strideY)
                dy.get(yRow)
                if (row and 1 == 0) {
                    du.position((row shr 1) * i420.strideU)
                    du.get(uRow)
                    dv.position((row shr 1) * i420.strideV)
                    dv.get(vRow)
                }
                for (col in 0 until w) {
                    YuvSnapshot.pixel(out, i, yRow[col].toInt() and 255, uRow[col shr 1].toInt() and 255, vRow[col shr 1].toInt() and 255)
                    i += 4
                }
            }
            levels.apply(out, w, h)
            return out
        } finally {
            i420.release()
        }
    }

    override fun levels() = levels.shown
}
