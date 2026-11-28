package app.vitranslator.phone.ps

import android.util.Log
import app.vitranslator.phone.ps.chiaki.CantDisplayEvent
import app.vitranslator.phone.ps.chiaki.Codec
import app.vitranslator.phone.ps.chiaki.ConnectInfo
import app.vitranslator.phone.ps.chiaki.ConnectVideoProfile
import app.vitranslator.phone.ps.chiaki.ConnectedEvent
import app.vitranslator.phone.ps.chiaki.CreateError
import app.vitranslator.phone.ps.chiaki.LoginPinRequestEvent
import app.vitranslator.phone.ps.chiaki.QuitEvent
import app.vitranslator.phone.ps.chiaki.RumbleEvent
import app.vitranslator.phone.ps.chiaki.Session
import app.vitranslator.phone.ps.chiaki.VideoFPSPreset
import app.vitranslator.phone.ps.chiaki.VideoResolutionPreset
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.read.StreamOptions
import app.vitranslator.phone.read.StreamStats
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * PS Remote Play from the PS5, for reading only: chiaki-ng's session decodes the video with
 * MediaCodec straight into a GPU texture (GlFrames: no screen), no sound. Every frame is taken at
 * once (so the decoder never waits); about 4 a second are copied and read.
 *
 * The stream's options (StreamOptions, the core's Streaming settings) choose the codec, the frame
 * rate, the bitrate, the decoder, the copy off the GL thread's way (threaded), a keyframe at once
 * after lost frames (fast recovery), and the numbers for the stream line.
 */
class PsStream(
    private val console: PsConsole,
    private val reader: Reader,
    private val listener: Listener,
    private val logFile: String?,
) {
    interface Listener {
        fun onState(state: State, detail: String?)

        /** The PS5 asks for the user's login passcode (the PSN account has one). */
        fun onLoginPin(incorrect: Boolean)

        /** The PS5 can't stream what it shows (true), or can again (false); the stream stays up. On chiaki's thread. */
        fun onCantDisplay(cantDisplay: Boolean) {}
    }

    enum class State { CONNECTING, STREAMING, ENDED, FAILED }

    private var gl: GlFrames? = null
    private var session: Session? = null
    private var poller: ScheduledExecutorService? = null

    /** frames the decoder gave (all of them, read or not) */
    @Volatile
    var frames = 0L
        private set

    /** The numbers for the stream line, while it's on (StreamOptions.stats). */
    var stats: StreamStats? = null
        private set

    fun start(resolution: VideoResolutionPreset = VideoResolutionPreset.RES_1080P, options: StreamOptions = StreamOptions()) {
        val profile = profile(resolution, options)
        // (through the GPU: the decoder's own buffers can't be read by the CPU on every phone, see GlFrames)
        val glFrames = GlFrames(profile.width, profile.height, options.threaded) { frame ->
            this.frames++
            try {
                reader.offer(frame)
            } catch (e: RuntimeException) {
                Log.w(TAG, "frame", e)
            }
        }
        val surface = if (glFrames.start()) glFrames.surface else null
        if (surface == null) {
            glFrames.stop()
            listener.onState(State.FAILED, "video: the phone's GPU could not be used")
            return
        }
        gl = glFrames

        val info = ConnectInfo(
            true, console.host, console.registKey, console.rpKey, profile,
            decoder = if (options.software) 1 else 0, lowLatency = options.lowLatency, fastRecovery = options.fastRecovery,
        )
        val s = try {
            Session(info, logFile, false)
        } catch (e: CreateError) {
            listener.onState(State.FAILED, e.errorCode.toString())
            return
        }
        s.eventCallback = { ev ->
            when (ev) {
                ConnectedEvent -> listener.onState(State.STREAMING, null)
                is LoginPinRequestEvent -> listener.onLoginPin(ev.pinIncorrect)
                is QuitEvent -> listener.onState(if (ev.reason.isError) State.FAILED else State.ENDED, ev.reasonString ?: ev.reason.toString())
                is RumbleEvent -> Unit
                is CantDisplayEvent -> listener.onCantDisplay(ev.cantDisplay)
            }
        }
        s.setSurface(surface)
        session = s
        if (options.stats) pollStats(s, profile)
        listener.onState(State.CONNECTING, null)
        val err = s.start()
        if (!err.isSuccess) listener.onState(State.FAILED, err.toString())
    }

    /** The stream line's numbers from chiaki's decoder, once a second. */
    private fun pollStats(s: Session, profile: ConnectVideoProfile) {
        val st = StreamStats().apply {
            width = profile.width
            height = profile.height
            codec = if (profile.codec == Codec.CODEC_H264) "H.264" else "H.265"
        }
        stats = st
        val p = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ps-stats").apply { isDaemon = true } }
        poller = p
        p.scheduleWithFixedDelay({
            try {
                val v = s.videoStats() ?: return@scheduleWithFixedDelay
                st.received = v[0]
                st.bytes = v[1]
                st.lost = v[2]
                st.bad = v[3]
                st.decoded = v[4]
                st.decodeUs = v[5]
                st.decodeCount = v[6]
                st.keyframes = v[7]
                if (st.decoder.isEmpty()) st.decoder = s.decoderName()
            } catch (e: Throwable) {
                Log.w(TAG, "stats", e)
            }
        }, 0, 1, TimeUnit.SECONDS)
    }

    fun setLoginPin(pin: String) {
        session?.setLoginPin(pin)
    }

    fun stop() {
        poller?.shutdownNow()
        poller = null
        val s = session
        session = null
        if (s != null) {
            s.stop()
            s.dispose()
        }
        gl?.stop()
        gl = null
    }

    companion object {
        private const val TAG = "PsStream"

        /**
         * The video profile chiaki asks the PS5 for: the resolution's preset, at the options' frame rate
         * (this app's 30 when not set), in H.264 or H.265, at the options' bitrate (else the preset's).
         */
        fun profile(resolution: VideoResolutionPreset, options: StreamOptions): ConnectVideoProfile {
            val fps = if ((options.fps ?: StreamOptions.PS_DEFAULT_FPS) == 60) VideoFPSPreset.FPS_60 else VideoFPSPreset.FPS_30
            val p = ConnectVideoProfile.preset(resolution, fps, if (options.h265) Codec.CODEC_H265 else Codec.CODEC_H264)
            return if (options.bitrateKbps > 0) p.copy(bitrate = options.bitrateKbps) else p
        }
    }
}
