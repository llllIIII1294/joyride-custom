package inc.`fun`.joyride.skydive

import android.content.Intent
import android.graphics.Rect
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.ModelChannel
import inc.`fun`.joyride.TaskHistoryStore
import inc.`fun`.joyride.TaskRunRecord
import inc.`fun`.joyride.TaskRunStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Native WebRTC screen-video + full-duplex voice phone operator powered by
 * OpenAI GPT-Live (`POST /v1/live/sessions`, e.g. `gpt-live-1.2`) with Responses delegation
 * for phone control tools over the `oai-events` DataChannel.
 */
internal class OpenAiLivePeer(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val screen: Rect,
    private val controls: SkydiveOverlays,
    private val gesture: SkydiveGesture,
    private val channel: ModelChannel,
    private val permission: Intent,
    private val captureSize: Pair<Int, Int>,
    private val initialTask: String,
) : LiveSessionRunner {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Joyride-OpenAiLive") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val historyStore = TaskHistoryStore(owner)
    private val startedWallMs = System.currentTimeMillis()
    private val startedMonoMs = SystemClock.elapsedRealtime()
    private val traceLines = CopyOnWriteArrayList<String>()
    private val persisted = AtomicBoolean(false)
    private val uiSeq = AtomicInteger(0)
    private val lastUiMs = AtomicLong(0L)
    private val toolMutex = Mutex()
    private val startedMedia = AtomicBoolean(false)

    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var texture: SurfaceTextureHelper? = null
    private var capture: ScreenCapturerAndroid? = null
    @Volatile private var eventsChannel: DataChannel? = null
    @Volatile private var closed = false
    private val transcriptBuf = StringBuilder()

    private val tools = PhoneToolBridge(
        owner = owner,
        ax = ax,
        screen = screen,
        controls = controls,
        gesture = gesture,
        main = main,
        uiSeq = uiSeq,
        lastUiMs = lastUiMs,
        isClosed = { closed },
        onTrace = { traceLines.add(it) },
        onSensitivePause = { msg -> main.post { if (!closed) controls.announce(msg) } },
    )

    override fun onUiEvent() {
        uiSeq.incrementAndGet()
        lastUiMs.set(SystemClock.elapsedRealtime())
    }

    override fun setMuted(muted: Boolean) {
        scope.launch {
            if (closed) return@launch
            runCatching {
                micTrack?.setEnabled(!muted)
                pc?.setAudioRecording(!muted)
            }
        }
    }

    private fun sendEvent(json: String) {
        if (closed) return
        scope.launch {
            val dc = eventsChannel ?: return@launch
            if (!closed && dc.state() == DataChannel.State.OPEN) {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(json.toByteArray(Charsets.UTF_8)), false))
            }
        }
    }

    private val peerEvents = object : PeerEvents() {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (!closed && (state == PeerConnection.PeerConnectionState.FAILED ||
                    state == PeerConnection.PeerConnectionState.DISCONNECTED ||
                    state == PeerConnection.PeerConnectionState.CLOSED)
            ) {
                finishSession("GPT-Live WebRTC 连接已断开", completed = false)
            }
        }
    }

    private val dcObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            if (!closed && eventsChannel?.state() == DataChannel.State.CLOSED) {
                finishSession("GPT-Live 数据通道已关闭", completed = false)
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (closed || buffer.binary) return
            val raw = Charsets.UTF_8.decode(buffer.data).toString()
            handleDataChannelMessage(raw)
        }
    }

    override fun start() {
        scope.launch {
            var stage = "WebRTC"
            try {
                main.post { if (!closed) controls.announce("正在建立 OpenAI GPT-Live WebRTC 连接…") }
                SkydivePeer.initialize(owner)
                val context = EglBase.create().also { egl = it }.eglBaseContext
                val encoder = DefaultVideoEncoderFactory(context, true, true)
                val decoder = DefaultVideoDecoderFactory(context)
                val device = JavaAudioDeviceModule.builder(owner.applicationContext).createAudioDeviceModule()
                val f = try {
                    PeerConnectionFactory.builder()
                        .setVideoEncoderFactory(encoder)
                        .setVideoDecoderFactory(decoder)
                        .setAudioDeviceModule(device)
                        .createPeerConnectionFactory()
                } finally {
                    device.release()
                }
                factory = f

                val peer = checkNotNull(
                    f.createPeerConnection(
                        PeerConnection.RTCConfiguration(emptyList()).apply {
                            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                        },
                        peerEvents,
                    )
                )
                pc = peer

                // Bidirectional voice track + send-only H.264 screen video track.
                val aSrc = f.createAudioSource(MediaConstraints()).also { audioSource = it }
                val aTrack = f.createAudioTrack("gptlive_mic", aSrc).also { micTrack = it }
                peer.addTransceiver(aTrack, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))

                val vSrc = f.createVideoSource(true).also { videoSource = it }
                vSrc.adaptOutputFormat(captureSize.first, captureSize.second, LIVE_FPS)
                val vTrack = f.createVideoTrack("gptlive_screen", vSrc).also { videoTrack = it }
                peer.addTransceiver(vTrack, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))

                val dc = checkNotNull(peer.createDataChannel("oai-events", DataChannel.Init()))
                dc.registerObserver(dcObserver)
                eventsChannel = dc

                stage = "SDP Offer"
                val offer = Description().also { peer.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { peer.setLocalDescription(it, offer) }.await()
                withTimeout(6000L) { peerEvents.gathered.await() }
                val localSdp = peer.localDescription.description
                if (closed) return@launch

                stage = "Live Session HTTP"
                val answer = withContext(Dispatchers.IO) { createLiveSession(localSdp) }
                if (closed) return@launch

                stage = "SDP Answer"
                traceLines.add("[live] session ${answer.sessionId} (${channel.model} -> ${channel.effectiveBackendModel()})")
                Description().also {
                    peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer.sdpAnswer))
                }.await()
            } catch (_: CancellationException) {
                // Stopped.
            } catch (e: Exception) {
                Log.w("Joyride", "GPT-Live $stage failed: ${e.message}", e)
                if (!closed) {
                    finishSession("GPT-Live $stage 失败：${e.message ?: e.javaClass.simpleName}", completed = false)
                }
            }
        }
    }

    private fun createLiveSession(sdpOffer: String): OpenAiLiveAnswer {
        val endpoint = channel.liveSessionsUrl()
        val body = LiveProtocol.buildOpenAiLiveSessionRequest(
            liveModel = channel.model,
            backendModel = channel.effectiveBackendModel(),
            liveInstructions = LIVE_VOICE_INSTRUCTIONS,
            backendInstructions = PhoneToolBridge.LIVE_SYSTEM_PROMPT,
            tools = PhoneToolBridge.openAiResponsesToolsJson(),
            sdpOffer = sdpOffer,
            initialTask = initialTask,
        )
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 25_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            val key = channel.apiKey.trim()
            if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException(LlmAgentClient.readErrorMessage(code, conn.errorStream))
            }
            val resp = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            LiveProtocol.parseOpenAiLiveSessionResponse(resp)
                ?: throw IOException("服务端未返回有效 WebRTC SDP Answer")
        } finally {
            conn.disconnect()
        }
    }

    private fun handleDataChannelMessage(raw: String) {
        when (val event = LiveProtocol.parseOpenAiDataChannelEvent(raw)) {
            is OpenAiLiveEvent.SessionStarted -> {
                if (startedMedia.compareAndSet(false, true)) {
                    startScreenCapture()
                }
            }
            is OpenAiLiveEvent.SessionClosed -> {
                finishSession("GPT-Live 通话已结束", completed = true)
            }
            is OpenAiLiveEvent.OutputTranscriptDelta -> {
                val caption = synchronized(transcriptBuf) {
                    transcriptBuf.append(event.text)
                    if (transcriptBuf.length > 60) transcriptBuf.delete(0, transcriptBuf.length - 60)
                    transcriptBuf.toString().trim()
                }
                if (caption.isNotEmpty()) {
                    main.post { if (!closed) controls.announce(caption.takeLast(36)) }
                }
            }
            is OpenAiLiveEvent.FunctionCall -> {
                val call = event.call
                ioScope.launch {
                    toolMutex.withLock {
                        if (closed) return@withLock
                        val res = tools.executeTool(call.name, call.args)
                        sendEvent(LiveProtocol.buildOpenAiToolOutput(call.id, res.toString()))
                        sendEvent(LiveProtocol.buildOpenAiResponseCreate())
                    }
                }
            }
            is OpenAiLiveEvent.Error -> {
                traceLines.add("[error] ${event.message}")
                finishSession("GPT-Live 错误：${event.message}", completed = false)
            }
            null -> Unit
        }
    }

    private fun startScreenCapture() {
        scope.launch {
            try {
                if (closed) return@launch
                val capturer = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (!closed) finishSession("屏幕共享已停止", completed = true)
                    }
                })
                val helper = SurfaceTextureHelper.create("GPTLive-Screen", egl!!.eglBaseContext)
                texture = helper
                capturer.initialize(helper, owner, videoSource!!.capturerObserver)
                capture = capturer
                capturer.startCapture(captureSize.first, captureSize.second, LIVE_FPS)

                main.post {
                    if (closed) return@post
                    owner.connected(voice = true)
                    controls.announce("OpenAI GPT-Live 视频流已接通，直接说话即可")
                }

                // Feed compact UI tree context into GPT-Live whenever the screen changes.
                ioScope.launch {
                    var lastSeq = -1
                    while (!closed) {
                        val seqNow = uiSeq.get()
                        if (seqNow != lastSeq) {
                            lastSeq = seqNow
                            val tree = runCatching { tools.captureScreenTree() }.getOrNull()
                            if (!closed && tree != null) {
                                sendEvent(LiveProtocol.buildOpenAiThinkingAppend(tree.toPromptText(maxElements = 24)))
                            }
                        }
                        delay(2000L)
                    }
                }
            } catch (e: Exception) {
                Log.w("Joyride", "GPT-Live screen capture failed: ${e.message}", e)
                if (!closed) finishSession("录屏启动失败：${e.message ?: e.javaClass.simpleName}", completed = false)
            }
        }
    }

    private fun persistOnce(status: TaskRunStatus, finalMessage: String) {
        if (!persisted.compareAndSet(false, true)) return
        val elapsed = (SystemClock.elapsedRealtime() - startedMonoMs).coerceAtLeast(0L)
        runCatching {
            historyStore.record(
                TaskRunRecord(
                    id = startedWallMs,
                    timestampMs = startedWallMs,
                    task = initialTask.ifBlank { "WebRTC 实时会话 (${channel.name})" },
                    modelSummary = channel.displaySummary(),
                    status = status,
                    finalMessage = finalMessage,
                    durationMs = elapsed,
                    steps = traceLines.toList(),
                )
            )
        }
    }

    private fun finishSession(reason: String, completed: Boolean) {
        persistOnce(if (completed) TaskRunStatus.COMPLETED else TaskRunStatus.FAILED, reason)
        main.post {
            if (!closed) {
                owner.end(reason = reason, timedOut = true, customCompleted = completed)
            }
        }
    }

    override fun close() {
        persistOnce(TaskRunStatus.STOPPED, "实时会话已结束")
        if (closed) return
        closed = true
        ioScope.cancel()
        scope.launch {
            runCatching {
                val dc = eventsChannel
                if (dc != null && dc.state() == DataChannel.State.OPEN) {
                    dc.send(DataChannel.Buffer(ByteBuffer.wrap(LiveProtocol.buildOpenAiSessionClose().toByteArray()), false))
                }
            }
            runCatching { micTrack?.setEnabled(false) }
            runCatching { pc?.setAudioRecording(false) }
            runCatching { capture?.stopCapture() }
            runCatching { capture?.dispose() }
            runCatching { eventsChannel?.unregisterObserver() }
            runCatching { eventsChannel?.dispose() }
            eventsChannel = null
            runCatching { pc?.dispose() }
            runCatching { videoTrack?.dispose() }
            runCatching { micTrack?.dispose() }
            runCatching { videoSource?.dispose() }
            runCatching { audioSource?.dispose() }
            runCatching { texture?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { egl?.release() }
            worker.close()
        }
    }

    companion object {
        private const val LIVE_FPS = 10
        private const val LIVE_VOICE_INSTRUCTIONS =
            "你是用户的实时手机控屏语音助手。你能实时看到用户手机屏幕画面。回复保持简短自然的中文口语。凡是需要点击、滑动、打开应用、输入文字或读取控件编号的操作，立即委派给后台工具执行，并在执行时简短告知用户正在做什么。"
    }
}
