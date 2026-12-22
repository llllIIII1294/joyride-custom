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
 * Real-time audio-visual phone operator powered by Google Gemini Live API (BidiGenerateContent WS).
 * Streams 16kHz PCM microphone audio + ~1 FPS silent screen JPEG frames and executes phone
 * control tools asynchronously while conversing in full-duplex 24kHz voice.
 */
internal class GeminiLiveRunner(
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
    private val shotPool = Executors.newSingleThreadExecutor { Thread(it, "Joyride-GeminiLiveShot") }
    private val historyStore = TaskHistoryStore(owner)
    private val startedWallMs = System.currentTimeMillis()
    private val startedMonoMs = SystemClock.elapsedRealtime()
    private val traceLines = CopyOnWriteArrayList<String>()
    private val persisted = AtomicBoolean(false)
    private val uiSeq = AtomicInteger(0)
    private val lastUiMs = AtomicLong(0L)
    private val toolMutex = Mutex()
    private val setupDone = AtomicBoolean(false)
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
                main.post { if (!closed) controls.announce("正在连接 Gemini Live…") }
                val url = channel.liveWebSocketUrl(includeSecret = true)
                val socket = SimpleWebSocket(
                    url = url,
                    onOpen = {
                        val setupJson = LiveProtocol.buildGeminiSetup(
                            model = channel.model,
                            systemInstruction = PhoneToolBridge.LIVE_SYSTEM_PROMPT,
                            tools = PhoneToolBridge.geminiToolsJson(),
                        )
                        ws?.sendText(setupJson)
                    },
                    onMessage = ::handleServerMessage,
                    onClose = { code, reason ->
                        if (!closed) {
                            val note = if (code == 1000) "Gemini Live 通话已结束"
                            else "Gemini Live 已断开 ($code${if (reason.isNotBlank()) ": $reason" else ""})"
                            finishSession(note, completed = code == 1000)
                        }
                    },
                    onError = { err ->
                        Log.w("Joyride", "Gemini Live WS error: ${err.message}", err)
                        if (!closed) {
                            finishSession("Gemini Live 连接异常：${err.message ?: err.javaClass.simpleName}", completed = false)
                        }
                    },
                )
                ws = socket
                socket.connectBlocking()
            } catch (_: CancellationException) {
                // Cancelled on shutdown.
            } catch (e: Exception) {
                Log.w("Joyride", "Gemini Live connect failed: ${e.message}", e)
                if (!closed) {
                    finishSession("Gemini Live 连接失败：${e.message ?: e.javaClass.simpleName}", completed = false)
                }
            }
        }
    }

    private fun handleServerMessage(raw: String) {
        if (closed) return
        for (event in LiveProtocol.parseGeminiServerMessage(raw)) {
            when (event) {
                is GeminiLiveEvent.SetupComplete -> {
                    if (setupDone.compareAndSet(false, true)) {
                        onSessionReady()
                    }
                }
                is GeminiLiveEvent.AudioChunk -> {
                    val bytes = runCatching { Base64.decode(event.base64Pcm, Base64.DEFAULT) }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        audio?.enqueuePcm(bytes)
                    }
                }
                is GeminiLiveEvent.Interrupted -> {
                    audio?.flushPlayback()
                    synchronized(transcriptBuf) { transcriptBuf.setLength(0) }
                }
                is GeminiLiveEvent.Transcript -> {
                    if (!event.isInput) {
                        val caption = synchronized(transcriptBuf) {
                            transcriptBuf.append(event.text)
                            if (transcriptBuf.length > 60) transcriptBuf.delete(0, transcriptBuf.length - 60)
                            transcriptBuf.toString().trim()
                        }
                        if (caption.isNotEmpty()) {
                            main.post { if (!closed) controls.announce(caption.takeLast(36)) }
                        }
                    }
                }
                is GeminiLiveEvent.ToolCalls -> {
                    scope.launch {
                        toolMutex.withLock {
                            for (call in event.calls) {
                                if (closed) break
                                val res = tools.executeTool(call.name, call.args)
                                ws?.sendText(LiveProtocol.buildGeminiToolResponse(call.id, call.name, res))
                            }
                        }
                    }
                }
                is GeminiLiveEvent.GoAway -> {
                    traceLines.add("[live] server GoAway ${event.reason}")
                }
                is GeminiLiveEvent.Error -> {
                    traceLines.add("[error] ${event.message}")
                    finishSession("Gemini Live 错误：${event.message}", completed = false)
                }
            }
        }
    }

    private fun onSessionReady() {
        traceLines.add("[live] connected ${channel.model}")
        main.post {
            if (closed) return@post
            owner.connected(voice = true)
            controls.announce("Gemini Live 实时视频流已接通，直接说话即可")
        }

        val audioIo = LiveAudioIO(
            inputSampleRate = 16_000,
            outputSampleRate = 24_000,
            onMicChunk = { pcm ->
                if (!closed && ws?.isOpen == true) {
                    val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
                    ws?.sendText(LiveProtocol.buildGeminiAudioChunk(b64))
                }
            },
        )
        audio = audioIo
        if (!audioIo.start()) {
            traceLines.add("[warn] microphone unavailable; running in text/video-only mode")
            main.post { if (!closed) controls.announce("麦克风未就绪，继续推送屏幕画面") }
        }

        // Send initial screen context + optional typed goal immediately after setupComplete.
        scope.launch {
            val tree = runCatching { tools.captureScreenTree() }.getOrNull()
            val intro = buildString {
                if (initialTask.isNotBlank()) {
                    append("用户初始指令：").append(initialTask).append('\n')
                } else {
                    append("实时视频流已连接，请用一句话简短打个招呼并等待用户说话。\n")
                }
                if (tree != null) {
                    append("当前屏幕控件：\n").append(tree.toPromptText(maxElements = 30))
                }
            }
            ws?.sendText(LiveProtocol.buildGeminiText(intro))
        }

        // 1 FPS silent screen video stream loop.
        scope.launch {
            var lastTreeSeq = -1
            while (!closed && ws?.isOpen == true) {
                if (channel.sendScreenshot) {
                    val b64 = runCatching { ScreenCapture.captureScreenshotBase64(ax, shotPool) }.getOrNull()
                    if (!closed && b64 != null) {
                        ws?.sendText(LiveProtocol.buildGeminiVideoFrame(b64))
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
