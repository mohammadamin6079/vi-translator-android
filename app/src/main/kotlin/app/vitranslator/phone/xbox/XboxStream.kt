package app.vitranslator.phone.xbox

import android.content.Context
import android.util.Log
import app.vitranslator.core.XboxCandidate
import app.vitranslator.core.XboxException
import app.vitranslator.core.XboxRefusal
import app.vitranslator.core.XboxSession
import app.vitranslator.core.xboxAuthorizationRequest
import app.vitranslator.core.xboxClientMetadata
import app.vitranslator.core.xboxGamepadChanged
import app.vitranslator.core.xboxGreetings
import app.vitranslator.core.xboxHandshake
import app.vitranslator.core.xboxIsHandshakeAck
import app.vitranslator.core.xboxKeyframeRequest
import app.vitranslator.core.xboxMetadata
import app.vitranslator.core.xboxStereo
import app.vitranslator.phone.read.Levels
import app.vitranslator.phone.read.Reader
import app.vitranslator.phone.read.StreamOptions
import app.vitranslator.phone.read.StreamStats
import app.vitranslator.phone.ui.T
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.PlatformSoftwareVideoDecoderFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.IOException
import java.nio.ByteBuffer
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Xbox Remote Play, for reading only, without Microsoft's web player: the app asks Xbox's servers
 * for a session with the console chosen in Setup, then receives its picture over WebRTC (the
 * phone's video decoder; no screen, so it keeps going with the screen off, as the PS5's stream
 * does). No sound, and no controller: the player's own controller stays on the console.
 *
 * The steps are those of xbox.com's player (see the open-source XStreaming and Greenlight): start
 * the session, wait for the console, swap the WebRTC offer and answer and the network candidates
 * through the servers, then the data channels' greetings (message, control, input) and a
 * keep-alive. All of it but the peer is the shared core's (`XboxSession` and the channels'
 * messages, as the desktop's player has them); the peer is the system's libwebrtc, whose hardware
 * decoder gives the reader its frames.
 */
class XboxStream(
    private val ctx: Context,
    private val console: XboxConsole,
    private val resolution: Int,
    private val options: StreamOptions,
    private val reader: Reader,
    private val listener: Listener,
) {
    interface Listener {
        fun onState(state: State, detail: String?)
    }

    enum class State { CONNECTING, STREAMING, ENDED, FAILED }

    // (nothing scheduled runs after Stop: a delayed task would otherwise still run once the worker is shut down)
    // (a pool of one made here: newSingleThreadScheduledExecutor's is wrapped, and casting it crashed every start)
    private val worker: ScheduledExecutorService = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r -> Thread(r, "xbox-stream").apply { isDaemon = true } }.apply {
        executeExistingDelayedTasksAfterShutdownPolicy = false
        continueExistingPeriodicTasksAfterShutdownPolicy = false
    }

    @Volatile
    private var stopped = false

    @Volatile
    private var streaming = false
    @Volatile
    private var session: XboxSession? = null
    private var egl: EglBase? = null
    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoTrack? = null
    private var sink: org.webrtc.VideoSink? = null

    /** The picture's black and white, measured on its frames (not the PS5's: see Levels). */
    private val levels = Levels.xbox()
    private val channels = HashMap<String, DataChannel>()
    private var cv = 0
    private var inputSeq = 0
    private val started = System.nanoTime()
    private val gathered = CountDownLatch(1)
    private val localCandidates = ArrayList<IceCandidate>()

    /** frames the decoder gave (all of them, read or not) */
    @Volatile
    var frames = 0L
        private set
    private var framesAtCheck = 0L

    /** The numbers for the stream line, while it's on (StreamOptions.stats): from WebRTC's own statistics. */
    val stats: StreamStats? = if (options.stats) StreamStats().apply { codec = "H.264" } else null

    // (fast recovery: the losses counted at the last look at WebRTC's statistics)
    private var lossesSeen = -1L

    fun start() {
        listener.onState(State.CONNECTING, null)
        worker.execute {
            try {
                connect()
            } catch (e: Exception) {
                Log.w(TAG, "start", e)
                fail(describe(e))
            }
        }
    }

    fun stop() {
        // (once: Stop, the service ending and a failure may all come at the same time, from different threads)
        synchronized(this) {
            if (stopped) return
            stopped = true
        }
        // (a session still getting ready gives up at once: its wait is on the worker)
        session?.let { s ->
            Thread({
                try {
                    s.stop()
                } catch (e: Throwable) {
                    Log.w(TAG, "stop session", e)
                }
            }, "xbox-stop").start()
        }
        post { close() }
        worker.shutdown()
    }

    /**
     * [task] on the stream's worker; nothing once it's shut down (stopped). WebRTC's callbacks come
     * here: one that throws back into WebRTC ends the whole app (a native crash), and after Stop they
     * keep coming for a few seconds while Microsoft ends the session (the console's last messages, the
     * channels closing, statistics).
     */
    private fun post(task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (e: RejectedExecutionException) {
            // (stopped)
        }
    }

    private fun later(ms: Long, task: () -> Unit) {
        try {
            worker.schedule(task, ms, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // (stopped)
        }
    }

    // ---- the session

    private fun connect() {
        val tz = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
        val s = XboxSession(XboxAuth.account(ctx), console.serverId, resolution.toUInt(), tz)
        session = s
        if (stopped) return
        // the session, the console woken if it sleeps, and its sign-in: until it's ready for the peer
        val keepAlive = s.prepare().toLong()
        if (stopped) return

        val offer = makePeer()
        val answer = s.exchangeSdp(offer)
        awaitSdp { pc!!.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        // (this phone's candidates: all of them, gathered within 5 s)
        gathered.await(5, TimeUnit.SECONDS)
        val mine = synchronized(localCandidates) { localCandidates.toList() }.map { XboxCandidate(it.sdp, it.sdpMid ?: "0", it.sdpMLineIndex.toUShort()) }
        for (c in s.exchangeIce(mine)) pc?.addIceCandidate(IceCandidate(c.mid, c.mline.toInt(), c.candidate))

        if (stopped) return
        worker.scheduleWithFixedDelay({
            try {
                if (!stopped) s.keepAlive()
            } catch (e: Exception) {
                Log.w(TAG, "keepalive", e)
            }
        }, keepAlive, keepAlive, TimeUnit.SECONDS)
        // no picture within 30 s of connecting: tell the user rather than wait for ever
        later(30_000) { if (!stopped && frames == 0L) fail(T("The Xbox sent no picture. Check that Remote Play works on this network, then try again.")) }
    }

    /** What went wrong, for the user. */
    private fun describe(e: Exception): String = when (e) {
        is XboxException.SignedOut -> {
            // (Microsoft no longer takes the saved sign-in: it's forgotten)
            XboxAuth.signOut(ctx)
            T("Signed out of Microsoft. Sign in again in Source.")
        }
        is XboxException.SignInRefused -> T("Microsoft refused the sign-in for Remote Play. Sign in again in Source.")
        is XboxException.NotListed -> T("This Xbox isn't on your Microsoft account's list any more. Choose it again in Source.")
        is XboxException.NotReady -> T("The Xbox didn't get ready to stream. Check that it's on or asleep (not off), then try again.")
        is XboxException.Refused -> when (e.kind) {
            XboxRefusal.REMOTE_FEATURES_OFF -> T("Remote features are off on the Xbox: Settings › Devices & connections › Remote features.")
            XboxRefusal.NOT_REGISTERED -> T("The Xbox isn't connected to Xbox services. Restart the Xbox (hold its power button for 10 s), then try again.")
            XboxRefusal.STREAMING_STOPPED -> T("The Xbox's streaming stopped working. Restart the Xbox (hold its power button for 10 s), then try again.")
            XboxRefusal.OTHER -> T("The Xbox refused the stream.") + (e.detail?.let { " ($it)" } ?: "")
        }
        is XboxException.Failed -> e.reason
        else -> e.message ?: e.toString()
    }

    // ---- WebRTC

    /** The peer, its channels and its offer (set as the local description). */
    private fun makePeer(): String {
        initOnce(ctx)
        val e = EglBase.create()
        egl = e
        // (no sound: the speaker and the microphone stay muted; the console's sound isn't wanted)
        val a = JavaAudioDeviceModule.builder(ctx).setUseHardwareAcousticEchoCanceler(false).setUseHardwareNoiseSuppressor(false).createAudioDeviceModule()
        a.setSpeakerMute(true)
        a.setMicrophoneMute(true)
        adm = a
        val f = PeerConnectionFactory.builder()
            .setAudioDeviceModule(a)
            // (the software choice: MediaCodec's own software decoders, c2.android / OMX.google, through WebRTC)
            .setVideoDecoderFactory(if (options.software) PlatformSoftwareVideoDecoderFactory(e.eglBaseContext) else DefaultVideoDecoderFactory(e.eglBaseContext))
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, false, false))
            .createPeerConnectionFactory()
        factory = f
        val cfg = PeerConnection.RTCConfiguration(STUN.map { PeerConnection.IceServer.builder(it).createIceServer() }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val p = f.createPeerConnection(cfg, observer) ?: throw IOException("WebRTC: no peer connection")
        pc = p

        val videoT = p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
        p.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))
        // H.264 only, High profile first (as xbox.com's player orders them)
        try {
            val h264 = f.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
                .filter { it.name.equals("H264", true) }
                .sortedBy { c -> h264Rank(c.parameters?.get("profile-level-id")) }
            if (h264.isNotEmpty()) videoT.setCodecPreferences(h264)
        } catch (x: Exception) {
            Log.w(TAG, "codec preferences", x)
        }

        channel(p, "input", "1.0", true)
        channel(p, "chat", "chatV1", false)
        channel(p, "control", "controlV1", false)
        channel(p, "message", "messageV1", false)

        var offer: SessionDescription? = null
        val done = CountDownLatch(1)
        var error: String? = null
        p.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(d: SessionDescription) {
                offer = d
                done.countDown()
            }

            override fun onCreateFailure(s: String?) {
                error = s
                done.countDown()
            }
        }, MediaConstraints())
        done.await(10, TimeUnit.SECONDS)
        val o = offer ?: throw IOException("WebRTC offer: ${error ?: "no answer"}")
        // (the console's sound in stereo, as the web player asks)
        val sdp = xboxStereo(o.description)
        awaitSdp { p.setLocalDescription(it, SessionDescription(SessionDescription.Type.OFFER, sdp)) }
        return sdp
    }

    private fun h264Rank(profile: String?): Int = when {
        profile == null -> 3
        profile.startsWith("4d", true) -> 0
        profile.startsWith("42e", true) -> 1
        profile.startsWith("420", true) -> 2
        else -> 3
    }

    private fun channel(p: PeerConnection, label: String, protocol: String, ordered: Boolean) {
        val init = DataChannel.Init().apply {
            this.ordered = ordered
            this.protocol = protocol
        }
        val dc = p.createDataChannel(label, init) ?: return
        channels[label] = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}

            override fun onStateChange() {
                try {
                    if (!stopped && dc.state() == DataChannel.State.OPEN) post { opened(label) }
                } catch (e: Throwable) {
                    Log.w(TAG, "channel $label", e)
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (stopped || label != "message" || buffer.binary) return
                try {
                    val b = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                    val text = String(b)
                    post { message(text) }
                } catch (e: Throwable) {
                    Log.w(TAG, "message", e)
                }
            }
        })
    }

    private fun opened(label: String) {
        if (stopped) return
        when (label) {
            "message" -> sendText("message", xboxHandshake(nextCv()))
            // (who this client is: no touch screen)
            "input" -> sendInput(xboxClientMetadata(nextSeq(), ms()))
        }
    }

    /** The console's messages: after its HandshakeAck, the greetings that start the picture. */
    private fun message(text: String) {
        if (stopped || !xboxIsHandshakeAck(text)) return
        // control: allowed in, and a controller slot (as the web player does; the real controller stays on the console)
        sendText("control", xboxAuthorizationRequest())
        sendText("control", xboxGamepadChanged(0u, false))
        later(500) { if (!stopped) sendText("control", xboxGamepadChanged(0u, true)) }
        val greetings = xboxGreetings(uuid(), (cv + 1).toUInt())
        cv += greetings.size
        for (m in greetings) sendText("message", m)
        keyframe()
        // every 10 s: the input channel's sign of life, and a whole picture again if none came
        if (stopped) return
        worker.scheduleWithFixedDelay({
            if (stopped) return@scheduleWithFixedDelay
            sendInput(xboxMetadata(nextSeq(), ms(), System.currentTimeMillis().toUInt()))
            if (frames == framesAtCheck) keyframe()
            framesAtCheck = frames
        }, 2, 10, TimeUnit.SECONDS)
        if (stats != null || options.fastRecovery) {
            worker.scheduleWithFixedDelay({
                try {
                    if (!stopped) pollStats()
                } catch (e: Exception) {
                    Log.w(TAG, "stats", e)
                }
            }, 1, if (options.fastRecovery) 500L else 1000L, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * WebRTC's statistics of the video (its inbound-rtp report): the stream line's numbers, and with
     * fast recovery a keyframe asked for at once when packets were lost or frames dropped since the
     * last look (WebRTC asks the console itself too, by RTCP; this is the Xbox's own request).
     */
    private fun pollStats() {
        val p = pc ?: return
        p.getStats { report: RTCStatsReport ->
            // (WebRTC's thread: nothing may be thrown back into it)
            try {
                if (!stopped) stats(report)
            } catch (e: Throwable) {
                Log.w(TAG, "stats", e)
            }
        }
    }

    private fun stats(report: RTCStatsReport) {
        run {
            val video = report.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "video" } ?: return
            val m = video.members
            fun long(k: String) = (m[k] as? Number)?.toLong() ?: 0L
            val lost = long("packetsLost")
            val dropped = long("framesDropped")
            stats?.let { st ->
                st.received = long("framesReceived")
                st.decoded = long("framesDecoded")
                st.lost = lost
                st.bad = dropped
                st.bytes = long("bytesReceived")
                // (seconds, summed over the frames decoded)
                st.decodeUs = (((m["totalDecodeTime"] as? Number)?.toDouble() ?: 0.0) * 1e6).toLong()
                st.decodeCount = st.decoded
                st.width = long("frameWidth").toInt()
                st.height = long("frameHeight").toInt()
                (m["decoderImplementation"] as? String)?.let { st.decoder = it }
                (m["codecId"] as? String)?.let { id -> (report.statsMap[id]?.members?.get("mimeType") as? String)?.let { st.codec = it.substringAfter('/') } }
            }
            if (options.fastRecovery) {
                val losses = lost + dropped
                if (lossesSeen >= 0 && losses > lossesSeen) post {
                    if (stopped) return@post
                    keyframe()
                    stats?.let { it.keyframes++ }
                }
                lossesSeen = losses
            }
        }
    }

    private fun keyframe() {
        sendText("control", xboxKeyframeRequest())
    }

    private fun sendText(label: String, text: String) {
        val dc = channels[label] ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false))
    }

    private fun sendInput(b: ByteArray) {
        val dc = channels["input"] ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(b), true))
    }

    private fun nextCv(): UInt = (++cv).toUInt()

    private fun nextSeq(): UInt = (inputSeq++).toUInt()

    /** ms since the stream started (the input packets' clock) */
    private fun ms(): Double = (System.nanoTime() - started) / 1e6

    private fun uuid() = UUID.randomUUID().toString()

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}

        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
        }

        override fun onIceCandidate(c: IceCandidate) {
            synchronized(localCandidates) { localCandidates += c }
        }

        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) {}
        override fun onRenegotiationNeeded() {}

        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
            if (stopped) return
            try {
                when (s) {
                    PeerConnection.PeerConnectionState.FAILED ->
                        fail(T("Couldn't reach the Xbox over the network (Remote Play needs the router to allow it: UPnP, or the Xbox's ports open)."))
                    PeerConnection.PeerConnectionState.CLOSED -> end(T("The Xbox ended the stream."))
                    else -> Unit
                }
            } catch (e: Throwable) {
                Log.w(TAG, "connection", e)
            }
        }

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>?) {
            when (val t = receiver.track()) {
                is VideoTrack -> {
                    video = t
                    val k = org.webrtc.VideoSink { frame ->
                        // (stopped: the reader is closed; WebRTC's decoder thread, so nothing thrown back)
                        if (stopped) return@VideoSink
                        frames++
                        if (!streaming) {
                            streaming = true
                            listener.onState(State.STREAMING, null)
                        }
                        try {
                            reader.offer(XboxFrame(frame, levels))
                        } catch (e: Throwable) {
                            Log.w(TAG, "frame", e)
                        }
                    }
                    sink = k
                    t.addSink(k)
                }
                // (the console's sound isn't played)
                else -> t?.setEnabled(false)
            }
        }
    }

    private fun awaitSdp(call: (SdpObserver) -> Unit) {
        val done = CountDownLatch(1)
        var error: String? = null
        call(object : SdpAdapter() {
            override fun onSetSuccess() = done.countDown()
            override fun onSetFailure(s: String?) {
                error = s ?: "failed"
                done.countDown()
            }
        })
        if (!done.await(10, TimeUnit.SECONDS)) throw IOException("WebRTC: no answer")
        error?.let { throw IOException("WebRTC: $it") }
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(s: String?) {}
        override fun onSetFailure(s: String?) {}
    }

    // ---- the end

    private fun fail(detail: String) {
        if (stopped) return
        listener.onState(State.FAILED, detail)
        stop()
    }

    private fun end(detail: String?) {
        if (stopped) return
        listener.onState(State.ENDED, detail)
        stop()
    }

    private fun close() {
        // the peer first (its callbacks and frames end), then the session on Microsoft's side
        try {
            // (the frames end here: WebRTC waits for a frame being handed over, so none reaches the reader after this)
            sink?.let { k -> video?.removeSink(k) }
            sink = null
            video = null
            channels.values.forEach { it.unregisterObserver(); it.close(); it.dispose() }
            channels.clear()
            pc?.close()
            pc?.dispose()
            pc = null
            factory?.dispose()
            factory = null
            adm?.release()
            adm = null
            egl?.release()
            egl = null
        } catch (e: Throwable) {
            Log.w(TAG, "close", e)
        }
        try {
            session?.stop()
            session?.close()
        } catch (e: Throwable) {
            Log.w(TAG, "stop session", e)
        }
        session = null
        // (the reader is told there's no picture when the service closes it)
    }

    companion object {
        private const val TAG = "XboxStream"

        private val STUN = listOf("stun:worldaz.relay.teams.microsoft.com:3478", "stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")

        @Volatile
        private var initialized = false

        @Synchronized
        private fun initOnce(ctx: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions())
            initialized = true
        }
    }
}
