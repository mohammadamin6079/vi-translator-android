package app.vitranslator.phone.card

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log

/**
 * The capture card's sound, played on the phone (its speaker or headphones). Most cards also give
 * the HDMI sound as a USB sound device (USB Audio Class), which Android lists as an audio input:
 * read like a microphone (hence the microphone permission) and played back as it comes.
 *
 * It waits for that input (the card may be plugged in after the start, or again later) and plays
 * only from it: a recording that Android routes anywhere else (the phone's own microphone) is
 * stopped at once, never played (it would only echo the room).
 */
class CardAudio(private val ctx: Context) {
    private val audio = ctx.getSystemService(AudioManager::class.java)

    @Volatile
    private var stopped = false
    private var thread: Thread? = null

    /** the card's sound is playing */
    @Volatile
    var playing = false
        private set

    fun start() {
        if (!allowed(ctx)) {
            Log.i(TAG, "no microphone permission: the card's sound isn't played")
            return
        }
        thread = Thread({ run() }, "card-audio").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped = true
        thread?.interrupt()
        thread = null
    }

    private fun run() {
        while (!stopped) {
            val dev = usbInput()
            if (dev == null) {
                if (!pause(WAIT_MS)) return
                continue
            }
            try {
                play(dev)
            } catch (e: Exception) {
                Log.w(TAG, "card sound", e)
            }
            playing = false
            if (!pause(WAIT_MS)) return
        }
    }

    private fun pause(ms: Long): Boolean = try {
        Thread.sleep(ms)
        !stopped
    } catch (_: InterruptedException) {
        false
    }

    /** the card's sound input: a USB audio input (the card, when it has one) */
    private fun usbInput(): AudioDeviceInfo? = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { isUsb(it) }

    @SuppressLint("MissingPermission")
    private fun play(dev: AudioDeviceInfo) {
        val rate = pickRate(dev.sampleRates)
        val stereo = dev.channelCounts.isEmpty() || dev.channelCounts.any { it >= 2 }
        val inMask = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val outMask = if (stereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val enc = AudioFormat.ENCODING_PCM_16BIT
        val inMin = AudioRecord.getMinBufferSize(rate, inMask, enc)
        val outMin = AudioTrack.getMinBufferSize(rate, outMask, enc)
        if (inMin <= 0 || outMin <= 0) {
            Log.w(TAG, "${dev.productName}: no buffer for ${rate} Hz ($inMin, $outMin)")
            return
        }
        // (the game's sound as it is: no voice processing, where the phone offers that)
        val unprocessed = audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val rec = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(inMask).setEncoding(enc).build())
            .setBufferSizeInBytes(inMin * 2)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(outMask).setEncoding(enc).build())
            .setBufferSizeInBytes(outMin * 2)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED || track.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "${dev.productName}: couldn't set up the sound (${rec.state}, ${track.state})")
                return
            }
            rec.setPreferredDevice(dev)
            rec.startRecording()
            // (10 ms at a time: little delay)
            val buf = ShortArray(rate / 100 * (if (stereo) 2 else 1))
            var checked = false
            track.play()
            Log.i(TAG, "${dev.productName}: ${rate} Hz, ${if (stereo) "stereo" else "mono"}, ${if (unprocessed) "unprocessed" else "voice recognition"}")
            while (!stopped) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) {
                    Log.i(TAG, "the card's sound ended ($n)")
                    return
                }
                if (!checked && n > 0) {
                    // (only the card: never the phone's own microphone)
                    val routed = rec.routedDevice
                    if (routed == null || !isUsb(routed)) {
                        Log.w(TAG, "the recording went to ${routed?.productName} (${routed?.type}), not the card: not played")
                        return
                    }
                    checked = true
                    playing = true
                }
                if (n > 0 && checked) track.write(buf, 0, n)
            }
        } finally {
            playing = false
            try {
                rec.stop()
            } catch (_: IllegalStateException) {
            }
            try {
                track.stop()
            } catch (_: IllegalStateException) {
            }
            rec.release()
            track.release()
        }
    }

    companion object {
        private const val TAG = "CardAudio"
        private const val WAIT_MS = 2000L

        /** the microphone permission: what Android asks for to read a USB sound device */
        fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        // (a USB headset's microphone is the player's voice, not the game: not a card)
        fun isUsb(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_USB_DEVICE

        /** the card's rate: 48 kHz (HDMI's own) when it has it, else the nearest it has; any: 48 kHz */
        fun pickRate(rates: IntArray): Int = when {
            rates.isEmpty() || 48000 in rates -> 48000
            else -> rates.minBy { kotlin.math.abs(it - 48000) }
        }
    }
}
