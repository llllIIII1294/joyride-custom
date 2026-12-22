package inc.`fun`.joyride.skydive

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.ModelChannel
import inc.`fun`.joyride.TaskHistoryStore
import inc.`fun`.joyride.TaskRunRecord
import inc.`fun`.joyride.TaskRunStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Real-time audio-visual phone operator powered by Alibaba Cloud Qwen-Omni-Realtime WebSocket API.
 * Streams 16kHz PCM audio + ~1 FPS JPEG screen frames (after the first audio chunk per API spec),
 * plays 24kHz PCM replies with server-VAD barge-in, and executes Android control tools.
 */
internal class QwenLiveRunner(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val screen: Rect,
    private val controls: SkydiveOverlays,
    private val gesture: SkydiveGesture,
    private val channel: ModelChannel,
    private val initialTask: String,
) : LiveSessionRunner {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val shotPool = Executors.newSingleThreadExecutor { Thread(it, "Joyride-QwenLiveShot") }
    private val historyStore = TaskHistoryStore(owner)
    private val startedWallMs = System.currentTimeMillis()
    private val startedMonoMs = SystemClock.elapsedRealtime()
    private val traceLines = CopyOnWriteArrayList<String>()
    private val persisted = AtomicBoolean(false)
    private val uiSeq = AtomicInteger(0)
    private val lastUiMs = AtomicLong(0L)
    private val toolMutex = Mutex()
    private val sessionReady = AtomicBoolean(false)
    private val sentFirstAudio = AtomicBoolean(false)
    @Volatile private var closed = false
    @Volatile private var ws: SimpleWebSocket? = null
    @Volatile private var audio: LiveAudioIO? = null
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
        audio?.setMuted(muted)
    }

    override fun start() {
        scope.launch {
            try {
                main.post { if (!closed) controls.announce("正在连接通义千问 Omni Live…") }
                val url = channel.liveWebSocketUrl(includeSecret = false)
                val headers = buildMap {
                    val key = channel.apiKey.trim()
                    if (key.isNotEmpty()) put("Authorization", "Bearer $key")
                }
                val socket = SimpleWebSocket(
                    url = url,
                    headers = headers,
                    onMessage = ::handleServerMessage,
                    onClose = { code, reason ->
                        if (!closed) {
                            val note = if (code == 1000) "通义千问实时通话已结束"
                            else "通义千问实时连接已断开 ($code${if (reason.isNotBlank()) ": $reason" else ""})"
                            finishSession(note, completed = code == 1000)
                        }
                    },
                    onError = { err ->
                        Log.w("Joyride", "Qwen Live WS error: ${err.message}", err)
                        if (!closed) {
                            finishSession("通义千问连接异常：${err.message ?: err.javaClass.simpleName}", completed = false)
                        }
                    },
                )
                ws = socket
                socket.connectBlocking()
            } catch (_: CancellationException) {
                // Cancelled on shutdown.
            } catch (e: Exception) {
                Log.w("Joyride", "Qwen Live connect failed: ${e.message}", e)
                if (!closed) {
                    finishSession("通义千问实时连接失败：${e.message ?: e.javaClass.simpleName}", completed = false)
                }
            }
        }
    }

    private fun handleServerMessage(raw: String) {
        if (closed) return
        when (val event = LiveProtocol.parseQwenServerEvent(raw)) {
            is QwenLiveEvent.SessionCreated -> {
                traceLines.add("[live] session.created ${event.sessionId}")
                val update = LiveProtocol.buildQwenSessionUpdate(
                    instructions = PhoneToolBridge.LIVE_SYSTEM_PROMPT,
                    tools = PhoneToolBridge.qwenToolsJson(),
                )
                ws?.sendText(update)
            }
            is QwenLiveEvent.SessionUpdated -> {
                if (sessionReady.compareAndSet(false, true)) {
                    onSessionReady()
                }
            }
            is QwenLiveEvent.SpeechStarted -> {
                audio?.flushPlayback()
                synchronized(transcriptBuf) { transcriptBuf.setLength(0) }
                ws?.sendText(LiveProtocol.buildQwenResponseCancel())
            }
            is QwenLiveEvent.AudioDelta -> {
                val bytes = runCatching { Base64.decode(event.base64Pcm, Base64.DEFAULT) }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    audio?.enqueuePcm(bytes)
                }
            }
            is QwenLiveEvent.TranscriptDelta -> {
                val caption = synchronized(transcriptBuf) {
                    transcriptBuf.append(event.text)
                    if (transcriptBuf.length > 60) transcriptBuf.delete(0, transcriptBuf.length - 60)
                    transcriptBuf.toString().trim()
                }
                if (caption.isNotEmpty()) {
                    main.post { if (!closed) controls.announce(caption.takeLast(36)) }
                }
            }
            is QwenLiveEvent.FunctionCallDone -> {
                val call = event.call
                scope.launch {
                    toolMutex.withLock {
                        if (closed) return@withLock
                        val res = tools.executeTool(call.name, call.args)
                        ws?.sendText(LiveProtocol.buildQwenToolOutput(call.id, res.toString()))
                        ws?.sendText(LiveProtocol.buildQwenResponseCreate())
                    }
                }
            }
            is QwenLiveEvent.Error -> {
                traceLines.add("[error] ${event.message}")
                finishSession("通义千问实时错误：${event.message}", completed = false)
            }
            null -> Unit
        }
    }

    private fun onSessionReady() {
        traceLines.add("[live] ready ${channel.model}")
        main.post {
            if (closed) return@post
            owner.connected(voice = true)
            controls.announce("通义千问 Omni 实时流已接通，直接说话即可")
        }

        val audioIo = LiveAudioIO(
            inputSampleRate = 16_000,
            outputSampleRate = 24_000,
            onMicChunk = { pcm ->
                if (!closed && ws?.isOpen == true) {
                    val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
                    if (ws?.sendText(LiveProtocol.buildQwenAudioAppend(b64)) == true) {
                        sentFirstAudio.set(true)
                    }
                }
            },
        )
        audio = audioIo
        if (!audioIo.start()) {
            // Qwen requires at least one audio frame before image frames; send 100ms silence fallback.
            val silence = Base64.encodeToString(ByteArray(3200), Base64.NO_WRAP)
            if (ws?.sendText(LiveProtocol.buildQwenAudioAppend(silence)) == true) {
                sentFirstAudio.set(true)
            }
            main.post { if (!closed) controls.announce("麦克风未就绪，继续推送屏幕画面") }
        }

        if (initialTask.isNotBlank()) {
            scope.launch {
                val tree = runCatching { tools.captureScreenTree() }.getOrNull()
                val prompt = buildString {
                    append(initialTask)
                    if (tree != null) {
                        append("\n当前屏幕：\n").append(tree.toPromptText(maxElements = 28))
                    }
                }
                ws?.sendText(LiveProtocol.buildQwenUserText(prompt))
                ws?.sendText(LiveProtocol.buildQwenResponseCreate())
            }
        }

        // 1 FPS silent screen frame loop (starts after first audio chunk per Qwen spec).
        scope.launch {
            var lastTreeSeq = -1
            while (!closed && ws?.isOpen == true) {
                if (channel.sendScreenshot && sentFirstAudio.get()) {
                    val b64 = runCatching { ScreenCapture.captureScreenshotBase64(ax, shotPool) }.getOrNull()
                    if (!closed && b64 != null && b64.length <= 250_000) {
                        ws?.sendText(LiveProtocol.buildQwenImageAppend(b64))
                    }
                }
                val seqNow = uiSeq.get()
                if (seqNow != lastTreeSeq) {
                    lastTreeSeq = seqNow
                    runCatching { tools.captureScreenTree() }
                }
                delay(1000L)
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
                    task = initialTask.ifBlank { "实时音视频会话 (${channel.name})" },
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
        closed = true
        runCatching { audio?.close() }
        audio = null
        runCatching { ws?.closeGracefully(1000, "user_stop") }
        ws = null
        scope.cancel()
        shotPool.shutdownNow()
    }
}
