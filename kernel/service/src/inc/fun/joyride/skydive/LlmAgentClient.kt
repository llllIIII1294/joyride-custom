package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.ApiFormat
import inc.`fun`.joyride.ModelChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/** One executable phone-control command emitted by the LLM (either streamed line-by-line or batched). */
data class AgentAction(
    val op: String,
    val element: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val endX: Int? = null,
    val endY: Int? = null,
    val direction: String? = null,
    val text: String? = null,
    val app: String? = null,
    val key: String? = null,
    val clearFirst: Boolean = false,
    val submit: Boolean = false,
    val durationMs: Int? = null,
    val say: String = "",
) {
    fun isTerminal(): Boolean = op == "done" || op == "ask"
}

/** Compact step record kept in rolling history so prompts stay tiny and fast. */
data class AgentHistoryStep(
    val stepNumber: Int,
    val app: String,
    val actionsSummary: String,
    val resultSummary: String,
)

/** Result of testing a channel's endpoint, auth, and model availability. */
sealed class ConnectionTestResult {
    data class Success(val reply: String, val latencyMs: Long) : ConnectionTestResult()
    data class Failure(val message: String) : ConnectionTestResult()
}

/**
 * Incrementally extracts balanced JSON objects from streamed text so Joyride can execute
 * step 1 the millisecond its JSON line completes without waiting for the whole completion.
 */
internal class StreamingActionParser {
    private val buffer = StringBuilder()
    private var depth = 0
    private var inString = false
    private var escape = false
    private var collecting = false

    fun feed(chunk: String): List<AgentAction> {
        val actions = ArrayList<AgentAction>(2)
        for (ch in chunk) {
            if (!collecting) {
                if (ch == '{') {
                    collecting = true
                    depth = 1
                    inString = false
                    escape = false
                    buffer.setLength(0)
                    buffer.append(ch)
                }
                continue
            }
            buffer.append(ch)
            if (escape) {
                escape = false
                continue
            }
            if (ch == '\\' && inString) {
                escape = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            when (ch) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        collecting = false
                        parseActionObject(buffer.toString())?.let(actions::add)
                        buffer.setLength(0)
                    }
                }
            }
        }
        return actions
    }

    companion object {
        fun parseAll(text: String): List<AgentAction> = StreamingActionParser().feed(text)

        fun parseActionObject(raw: String): AgentAction? {
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            // Support either {"actions":[...]} wrapper or direct action object {"op":...} / {"action":...}
            val rawOp = (json.optString("op").ifBlank { json.optString("action") }).trim().lowercase()
            if (rawOp.isEmpty()) return null
            val op = when (rawOp) {
                "click", "press", "touch" -> "tap"
                "longclick", "long_click", "hold" -> "long_press"
                "scroll", "drag", "fling" -> "swipe"
                "input", "input_text", "text", "enter_text" -> "type"
                "launch", "launch_app", "open_app", "start_app" -> "open"
                "press_key", "hotkey" -> "key"
                "go_back" -> "back"
                "go_home" -> "home"
                "overview", "recent", "recent_apps" -> "recents"
                "sleep", "pause" -> "wait"
                "finish", "complete", "stop", "answer" -> "done"
                "confirm", "need_user", "takeover", "question" -> "ask"
                else -> rawOp
            }
            val el = when {
                json.has("el") && !json.isNull("el") -> json.optInt("el", -1).takeIf { it > 0 }
                json.has("element") && !json.isNull("element") -> json.optInt("element", -1).takeIf { it > 0 }
                json.has("index") && !json.isNull("index") -> json.optInt("index", -1).takeIf { it > 0 }
                else -> null
            }
            val say = json.optString("say")
                .ifBlank { json.optString("status") }
                .ifBlank { json.optString("message") }
                .ifBlank { json.optString("reason") }
                .trim()
            return AgentAction(
                op = op,
                element = el,
                x = if (json.has("x") && !json.isNull("x")) json.optInt("x") else null,
                y = if (json.has("y") && !json.isNull("y")) json.optInt("y") else null,
                endX = if (json.has("end_x") && !json.isNull("end_x")) json.optInt("end_x") else null,
                endY = if (json.has("end_y") && !json.isNull("end_y")) json.optInt("end_y") else null,
                direction = json.optString("dir").ifBlank { json.optString("direction") }.trim().lowercase().ifEmpty { null },
                text = if (json.has("text") && !json.isNull("text")) json.optString("text") else null,
                app = json.optString("app").ifBlank { json.optString("package_name") }.trim().ifEmpty { null },
                key = json.optString("key").trim().lowercase().ifEmpty { null },
                clearFirst = json.optBoolean("clear_first", false) || json.optBoolean("clear", false),
                submit = json.optBoolean("submit", false),
                durationMs = if (json.has("ms") && !json.isNull("ms")) json.optInt("ms")
                else if (json.has("duration_ms") && !json.isNull("duration_ms")) json.optInt("duration_ms") else null,
                say = say,
            )
        }
    }
}

/** Result of fetching available model IDs from /models. */
sealed class ModelListResult {
    data class Success(val models: List<String>, val latencyMs: Long) : ModelListResult()
    data class Failure(val message: String) : ModelListResult()
}

/** High-speed OpenAI-compatible & Anthropic-native SSE streaming client for phone control. */
internal class LlmAgentClient(private val channel: ModelChannel) : AutoCloseable {
    @Volatile private var closed = false
    @Volatile private var activeConnection: HttpURLConnection? = null

    fun streamNextActions(
        task: String,
        tree: ScreenTree,
        screenshotBase64: String?,
        history: List<AgentHistoryStep>,
        step: Int,
        maxSteps: Int,
        onAction: (AgentAction) -> Unit,
    ): String {
        val endpoint = channel.endpointUrl()
        if (endpoint.isBlank()) throw IOException("未配置模型接口地址")
        val payload = buildRequestPayload(
            channel = channel,
            systemPrompt = SYSTEM_PROMPT,
            userPrompt = buildUserPrompt(task, tree, history, step, maxSteps),
            screenshotBase64 = if (channel.sendScreenshot) screenshotBase64 else null,
            stream = true,
        )
        return executeStreaming(endpoint, payload, onAction)
    }

    fun testConnection(): ConnectionTestResult {
        val validationError = channel.validate()
        if (validationError != null) return ConnectionTestResult.Failure(validationError)
        return when (channel.apiFormat) {
            ApiFormat.GEMINI_LIVE -> testGeminiLiveConnection()
            ApiFormat.QWEN_LIVE -> testQwenLiveConnection()
            ApiFormat.OPENAI_LIVE -> testOpenAiLiveConnection()
            ApiFormat.OPENAI, ApiFormat.ANTHROPIC -> {
                val endpoint = channel.endpointUrl()
                val started = System.nanoTime()
                try {
                    val payload = buildTestPayload(channel)
                    val reply = executeSimple(endpoint, payload)
                    val ms = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                    ConnectionTestResult.Success(reply.ifBlank { "OK" }.take(60), ms)
                } catch (e: Exception) {
                    ConnectionTestResult.Failure(e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    private fun testGeminiLiveConnection(): ConnectionTestResult {
        val started = System.nanoTime()
        val latch = java.util.concurrent.CountDownLatch(1)
        var outcome: ConnectionTestResult? = null
        var wsRef: SimpleWebSocket? = null
        return try {
            val ws = SimpleWebSocket(
                url = channel.liveWebSocketUrl(includeSecret = true),
                connectTimeoutMs = 12_000,
                readTimeoutMs = 12_000,
                onOpen = {
                    val setup = LiveProtocol.buildGeminiSetup(
                        model = channel.model,
                        systemInstruction = "Connection check.",
                        tools = PhoneToolBridge.geminiToolsJson(),
                    )
                    wsRef?.sendText(setup)
                },
                onMessage = { raw ->
                    for (ev in LiveProtocol.parseGeminiServerMessage(raw)) {
                        when (ev) {
                            is GeminiLiveEvent.SetupComplete -> {
                                val ms = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                                outcome = ConnectionTestResult.Success("Gemini Live WS 握手成功 (${channel.model})", ms)
                                latch.countDown()
                            }
                            is GeminiLiveEvent.Error -> {
                                outcome = ConnectionTestResult.Failure(ev.message)
                                latch.countDown()
                            }
                            else -> Unit
                        }
                    }
                },
                onClose = { code, reason ->
                    if (outcome == null) {
                        outcome = ConnectionTestResult.Failure("WS 已关闭 ($code${if (reason.isNotBlank()) ": $reason" else ""})")
                        latch.countDown()
                    }
                },
                onError = { err ->
                    if (outcome == null) {
                        outcome = ConnectionTestResult.Failure(err.message ?: err.javaClass.simpleName)
                        latch.countDown()
                    }
                },
            )
            wsRef = ws
            ws.connectBlocking()
            if (!latch.await(12, java.util.concurrent.TimeUnit.SECONDS)) {
                outcome = ConnectionTestResult.Failure("等待 Gemini Live setupComplete 超时")
            }
            ws.closeGracefully(1000, "test_done")
            outcome ?: ConnectionTestResult.Failure("未收到 Gemini Live 响应")
        } catch (e: Exception) {
            runCatching { wsRef?.close() }
            ConnectionTestResult.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun testQwenLiveConnection(): ConnectionTestResult {
        val started = System.nanoTime()
        val latch = java.util.concurrent.CountDownLatch(1)
        var outcome: ConnectionTestResult? = null
        var wsRef: SimpleWebSocket? = null
        val headers = buildMap {
            val key = channel.apiKey.trim()
            if (key.isNotEmpty()) put("Authorization", "Bearer $key")
        }
        return try {
            val ws = SimpleWebSocket(
                url = channel.liveWebSocketUrl(includeSecret = false),
                headers = headers,
                connectTimeoutMs = 12_000,
                readTimeoutMs = 12_000,
                onMessage = { raw ->
                    when (val ev = LiveProtocol.parseQwenServerEvent(raw)) {
                        is QwenLiveEvent.SessionCreated -> {
                            wsRef?.sendText(
                                LiveProtocol.buildQwenSessionUpdate(
                                    instructions = "Connection check.",
                                    tools = PhoneToolBridge.qwenToolsJson(),
                                )
                            )
                        }
                        is QwenLiveEvent.SessionUpdated -> {
                            val ms = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                            outcome = ConnectionTestResult.Success("通义千问实时 WS 握手成功 (${channel.model})", ms)
                            latch.countDown()
                        }
                        is QwenLiveEvent.Error -> {
                            outcome = ConnectionTestResult.Failure(ev.message)
                            latch.countDown()
                        }
                        else -> Unit
                    }
                },
                onClose = { code, reason ->
                    if (outcome == null) {
                        outcome = ConnectionTestResult.Failure("WS 已关闭 ($code${if (reason.isNotBlank()) ": $reason" else ""})")
                        latch.countDown()
                    }
                },
                onError = { err ->
                    if (outcome == null) {
                        outcome = ConnectionTestResult.Failure(err.message ?: err.javaClass.simpleName)
                        latch.countDown()
                    }
                },
            )
            wsRef = ws
            ws.connectBlocking()
            if (!latch.await(12, java.util.concurrent.TimeUnit.SECONDS)) {
                outcome = ConnectionTestResult.Failure("等待通义千问实时会话确认超时")
            }
            ws.closeGracefully(1000, "test_done")
            outcome ?: ConnectionTestResult.Failure("未收到通义千问实时响应")
        } catch (e: Exception) {
            runCatching { wsRef?.close() }
            ConnectionTestResult.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun testOpenAiLiveConnection(): ConnectionTestResult {
        // Verify API key and live model availability via GET /v1/models without triggering WebRTC session billing.
        return when (val models = fetchModels()) {
            is ModelListResult.Success -> {
                val target = channel.model.trim()
                val hasModel = models.models.any { it.equals(target, ignoreCase = true) }
                val note = if (hasModel) {
                    "鉴权通过，已检测到实时模型 $target"
                } else {
                    "鉴权通过（共 ${models.models.size} 个模型；未在列表中看到 $target，请确认账号权限）"
                }
                ConnectionTestResult.Success(note, models.latencyMs)
            }
            is ModelListResult.Failure -> ConnectionTestResult.Failure(models.message)
        }
    }

    fun fetchModels(): ModelListResult {
        val primary = channel.modelsUrl()
        if (!primary.startsWith("http://", ignoreCase = true) && !primary.startsWith("https://", ignoreCase = true)) {
            return ModelListResult.Failure("请先填写有效的接口地址")
        }
        if (channel.apiKey.trim().isEmpty() && !channel.isLocalHost()) {
            return ModelListResult.Failure("请先填写 API Key 再获取模型列表")
        }
        val first = fetchModelsOnce(primary)
        if (first is ModelListResult.Success) return first
        val fallback = channel.fallbackModelsUrl()
        if (fallback != null && fallback != primary && first is ModelListResult.Failure && first.message.startsWith("HTTP 404")) {
            val second = fetchModelsOnce(fallback)
            if (second is ModelListResult.Success) return second
        }
        return first
    }

    private fun fetchModelsOnce(endpoint: String): ModelListResult {
        val started = System.nanoTime()
        val conn = openConnection(endpoint, readTimeoutMs = 20_000, method = "GET")
        return try {
            val status = conn.responseCode
            if (status !in 200..299) {
                return ModelListResult.Failure(readErrorMessage(status, conn.errorStream))
            }
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val ids = parseModelIds(body, channel.apiFormat)
            val ms = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            if (ids.isEmpty()) ModelListResult.Failure("接口返回模型列表为空，请手动填写或点快捷标签")
            else ModelListResult.Success(ids, ms)
        } catch (e: Exception) {
            ModelListResult.Failure(e.message ?: e.javaClass.simpleName)
        } finally {
            if (activeConnection === conn) activeConnection = null
            conn.disconnect()
        }
    }

    private fun openConnection(endpoint: String, readTimeoutMs: Int, method: String = "POST"): HttpURLConnection {
        if (closed) throw IOException("会话已取消")
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            useCaches = false
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            requestMethod = method
            doOutput = method == "POST"
            if (method == "POST") {
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream, application/json")
            } else {
                setRequestProperty("Accept", "application/json")
            }
            setRequestProperty("User-Agent", "Joyride-Android/1")
            val key = channel.apiKey.trim()
            when (channel.apiFormat) {
                ApiFormat.OPENAI, ApiFormat.OPENAI_LIVE, ApiFormat.QWEN_LIVE -> {
                    if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
                }
                ApiFormat.ANTHROPIC -> {
                    if (key.isNotEmpty()) setRequestProperty("x-api-key", key)
                    setRequestProperty("anthropic-version", "2023-06-01")
                }
                ApiFormat.GEMINI_LIVE -> {
                    if (key.isNotEmpty()) setRequestProperty("x-goog-api-key", key)
                }
            }
        }
        activeConnection = conn
        return conn
    }

    private fun executeStreaming(
        endpoint: String,
        payload: JSONObject,
        onAction: (AgentAction) -> Unit,
    ): String {
        val conn = openConnection(endpoint, readTimeoutMs = if (channel.isReasoningModel()) 90_000 else 45_000)
        try {
            val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            if (status !in 200..299) {
                val err = readErrorMessage(status, conn.errorStream)
                throw IOException(err)
            }
            val contentType = conn.contentType.orEmpty().lowercase()
            val fullText = StringBuilder()
            val parser = StreamingActionParser()
            var emitted = 0

            fun handleDelta(delta: String) {
                if (delta.isEmpty()) return
                fullText.append(delta)
                val parsed = parser.feed(delta)
                for (action in parsed) {
                    emitted++
                    onAction(action)
                }
            }

            conn.inputStream.use { stream ->
                if (contentType.contains("application/json")) {
                    val body = stream.bufferedReader(StandardCharsets.UTF_8).readText()
                    handleDelta(extractNonStreamingText(channel.apiFormat, body))
                } else {
                    BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                        val nonSseBody = StringBuilder()
                        var sawSse = false
                        while (!closed) {
                            val line = reader.readLine() ?: break
                            val trimmed = line.trim()
                            if (trimmed.isEmpty()) continue
                            if (trimmed.startsWith("data:")) {
                                sawSse = true
                                val data = trimmed.removePrefix("data:").trim()
                                if (data == "[DONE]") break
                                extractSseDelta(channel.apiFormat, data)?.let(::handleDelta)
                            } else if (!sawSse && !trimmed.startsWith("event:") && !trimmed.startsWith(":")) {
                                nonSseBody.append(line).append('\n')
                            }
                        }
                        if (!sawSse && nonSseBody.isNotEmpty()) {
                            handleDelta(extractNonStreamingText(channel.apiFormat, nonSseBody.toString()))
                        }
                    }
                }
            }

            if (emitted == 0 && fullText.isNotEmpty()) {
                // Fallback: if model returned {"actions":[...]} wrapper, unpack inner objects.
                extractNestedActions(fullText.toString()).forEach(onAction)
            }
            return fullText.toString()
        } finally {
            if (activeConnection === conn) activeConnection = null
            conn.disconnect()
        }
    }

    private fun executeSimple(endpoint: String, payload: JSONObject): String {
        val conn = openConnection(endpoint, readTimeoutMs = 25_000)
        try {
            val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            if (status !in 200..299) {
                throw IOException(readErrorMessage(status, conn.errorStream))
            }
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            return extractNonStreamingText(channel.apiFormat, body).trim()
        } finally {
            if (activeConnection === conn) activeConnection = null
            conn.disconnect()
        }
    }

    override fun close() {
        closed = true
        val conn = activeConnection
        activeConnection = null
        runCatching { conn?.disconnect() }
    }

    companion object {
        val SYSTEM_PROMPT: String = """
You are Joy, an ultra-fast Android phone operator. Given the user's goal, recent steps, and current screen UI tree (and optional screenshot), output ONLY 1 to 3 compact single-line JSON actions (NDJSON, one JSON object per line, NO markdown fences, NO extra explanation).

Speed & batching rules:
- Output ONLY valid JSON lines so execution begins immediately while streaming.
- Prefer element index "el" from the UI tree whenever available (faster & exact). Use pixel "x","y" only if the target is not in the UI tree.
- Batch 2-3 deterministic actions on the SAME screen when safe (for example: tap an EditText then type+submit, or tap a button you already see). Stop the batch whenever an action navigates to a new screen.
- Keep "say" super short in Chinese (<= 12 chars) describing the action for the user.
- NEVER guess or type passwords, payment PINs, or confirm irreversible payments/deletions; emit {"op":"ask","say":"需要你确认或输入密码"} instead.

Allowed operations (one JSON object per line):
{"op":"open","app":"微信","say":"打开微信"}
{"op":"tap","el":5,"say":"点击搜索"}
{"op":"tap","x":540,"y":1200,"say":"点击图标"}
{"op":"long_press","el":5,"say":"长按菜单"}
{"op":"type","el":2,"text":"hello","clear_first":false,"submit":true,"say":"输入并搜索"}
{"op":"swipe","dir":"up","say":"向上滚动"}
{"op":"swipe","x":540,"y":1600,"end_x":540,"end_y":500,"say":"滑动列表"}
{"op":"key","key":"enter","say":"回车"}
{"op":"back","say":"返回"}
{"op":"home","say":"回到桌面"}
{"op":"recents","say":"多任务"}
{"op":"wait","ms":800,"say":"等待加载"}
{"op":"done","say":"已完成：..."}
{"op":"ask","say":"请手动处理..."}
""".trimIndent()

        fun buildUserPrompt(
            task: String,
            tree: ScreenTree,
            history: List<AgentHistoryStep>,
            step: Int,
            maxSteps: Int,
        ): String = buildString {
            append("Goal: ").append(task.trim()).append('\n')
            append("Step: ").append(step).append('/').append(maxSteps).append('\n')
            if (history.isNotEmpty()) {
                append("Recent steps:\n")
                for (item in history.takeLast(6)) {
                    append("- #").append(item.stepNumber)
                        .append(" [").append(item.app).append("] ")
                        .append(item.actionsSummary)
                        .append(" -> ").append(item.resultSummary).append('\n')
                }
            }
            append("Current screen:\n")
            append(tree.toPromptText())
        }

        fun buildRequestPayload(
            channel: ModelChannel,
            systemPrompt: String,
            userPrompt: String,
            screenshotBase64: String?,
            stream: Boolean,
        ): JSONObject {
            val reasoning = channel.isReasoningModel()
            return when (channel.apiFormat) {
                ApiFormat.ANTHROPIC -> {
                    val userContent: Any = if (!screenshotBase64.isNullOrEmpty()) {
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("type", "image")
                                    .put(
                                        "source",
                                        JSONObject()
                                            .put("type", "base64")
                                            .put("media_type", "image/jpeg")
                                            .put("data", screenshotBase64)
                                    )
                            )
                            .put(JSONObject().put("type", "text").put("text", userPrompt))
                    } else {
                        userPrompt
                    }
                    JSONObject()
                        .put("model", channel.model.trim())
                        .put("system", systemPrompt)
                        .put("max_tokens", 512)
                        .put("stream", stream)
                        .put(
                            "messages",
                            JSONArray().put(JSONObject().put("role", "user").put("content", userContent))
                        )
                        .apply {
                            if (!reasoning) {
                                put("temperature", 0.1)
                            }
                        }
                }

                ApiFormat.OPENAI, ApiFormat.GEMINI_LIVE, ApiFormat.OPENAI_LIVE, ApiFormat.QWEN_LIVE -> {
                    val messages = JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    val userContent: Any = if (!screenshotBase64.isNullOrEmpty()) {
                        JSONArray()
                            .put(JSONObject().put("type", "text").put("text", userPrompt))
                            .put(
                                JSONObject()
                                    .put("type", "image_url")
                                    .put(
                                        "image_url",
                                        JSONObject().put("url", "data:image/jpeg;base64,$screenshotBase64")
                                    )
                            )
                    } else {
                        userPrompt
                    }
                    messages.put(JSONObject().put("role", "user").put("content", userContent))
                    JSONObject()
                        .put("model", channel.model.trim())
                        .put("messages", messages)
                        .put("stream", stream)
                        .apply {
                            if (reasoning) {
                                put("max_completion_tokens", 2048)
                            } else {
                                put("temperature", 0.1)
                                put("max_tokens", 320)
                            }
                        }
                }
            }
        }

        fun buildTestPayload(channel: ModelChannel): JSONObject {
            return when (channel.apiFormat) {
                ApiFormat.ANTHROPIC -> JSONObject()
                    .put("model", channel.model.trim())
                    .put("max_tokens", 16)
                    .put(
                        "messages",
                        JSONArray().put(JSONObject().put("role", "user").put("content", "Reply OK"))
                    )

                ApiFormat.OPENAI, ApiFormat.GEMINI_LIVE, ApiFormat.OPENAI_LIVE, ApiFormat.QWEN_LIVE -> JSONObject()
                    .put("model", channel.model.trim())
                    .put("stream", false)
                    .put(
                        "messages",
                        JSONArray().put(JSONObject().put("role", "user").put("content", "Reply OK"))
                    )
                    .apply {
                        if (channel.isReasoningModel()) put("max_completion_tokens", 64)
                        else put("max_tokens", 16)
                    }
            }
        }

        fun extractSseDelta(format: ApiFormat, data: String): String? {
            val json = runCatching { JSONObject(data) }.getOrNull() ?: return null
            return when (format) {
                ApiFormat.ANTHROPIC -> {
                    val type = json.optString("type")
                    if (type == "content_block_delta") {
                        val delta = json.optJSONObject("delta")
                        if (delta?.optString("type") == "text_delta") delta.optString("text") else null
                    } else null
                }

                ApiFormat.OPENAI, ApiFormat.GEMINI_LIVE, ApiFormat.OPENAI_LIVE, ApiFormat.QWEN_LIVE -> {
                    val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return null
                    val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message") ?: return null
                    val content = delta.opt("content")
                    if (content is String) content else null
                }
            }
        }

        fun extractNonStreamingText(format: ApiFormat, body: String): String {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return body
            return when (format) {
                ApiFormat.ANTHROPIC -> {
                    val arr = json.optJSONArray("content") ?: return ""
                    buildString {
                        for (i in 0 until arr.length()) {
                            val block = arr.optJSONObject(i) ?: continue
                            if (block.optString("type") == "text") {
                                append(block.optString("text"))
                            }
                        }
                    }
                }

                ApiFormat.OPENAI, ApiFormat.GEMINI_LIVE, ApiFormat.OPENAI_LIVE, ApiFormat.QWEN_LIVE -> {
                    val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return ""
                    val msg = choice.optJSONObject("message") ?: return ""
                    val content = msg.opt("content")
                    when (content) {
                        is String -> content
                        is JSONArray -> buildString {
                            for (i in 0 until content.length()) {
                                append(content.optJSONObject(i)?.optString("text").orEmpty())
                            }
                        }
                        else -> ""
                    }
                }
            }
        }

        fun extractNestedActions(text: String): List<AgentAction> {
            val out = ArrayList<AgentAction>()
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) return out
            val root = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() ?: return out
            val arr = root.optJSONArray("actions") ?: root.optJSONArray("steps") ?: return out
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                StreamingActionParser.parseActionObject(item.toString())?.let(out::add)
            }
            return out
        }

        fun parseModelIds(body: String, format: ApiFormat = ApiFormat.OPENAI): List<String> {
            val trimmed = body.trim()
            val arr: JSONArray = if (trimmed.startsWith("[")) {
                runCatching { JSONArray(trimmed) }.getOrNull() ?: return emptyList()
            } else {
                val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
                root.optJSONArray("data")
                    ?: root.optJSONArray("models")
                    ?: root.optJSONArray("items")
                    ?: root.optJSONArray("result")
                    ?: return emptyList()
            }
            val prioritized = LinkedHashSet<String>()
            val others = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i)
                val id = when {
                    item != null -> item.optString("id")
                        .ifBlank { item.optString("name") }
                        .ifBlank { item.optString("model") }
                        .removePrefix("models/")
                        .trim()
                    else -> arr.optString(i).removePrefix("models/").trim()
                }
                if (id.isEmpty()) continue
                val low = id.lowercase()
                val isPriority = when (format) {
                    ApiFormat.GEMINI_LIVE -> {
                        val methods = item?.optJSONArray("supportedGenerationMethods")
                        var hasBidi = false
                        if (methods != null) {
                            for (m in 0 until methods.length()) {
                                if (methods.optString(m).equals("bidiGenerateContent", ignoreCase = true)) {
                                    hasBidi = true
                                    break
                                }
                            }
                        }
                        hasBidi || low.contains("live") || low.contains("native-audio")
                    }
                    ApiFormat.OPENAI_LIVE -> low.contains("live") || low.contains("realtime")
                    ApiFormat.QWEN_LIVE -> low.contains("realtime") || low.contains("omni")
                    else -> false
                }
                if (isPriority) prioritized.add(id) else others.add(id)
            }
            return prioritized.sorted() + others.filterNot { it in prioritized }.sorted()
        }

        fun readErrorMessage(status: Int, stream: InputStream?): String {
            val raw = runCatching {
                stream?.use { String(it.readNBytes(4096), StandardCharsets.UTF_8) }.orEmpty()
            }.getOrDefault("")
            val parsed = runCatching {
                val obj = JSONObject(raw)
                val err = obj.optJSONObject("error")
                err?.optString("message")?.ifBlank { err.optString("type") }
                    ?: obj.optString("message")
                    ?: obj.optString("detail")
            }.getOrNull().orEmpty().trim()
            val snippet = (parsed.ifBlank { raw.replace(Regex("\\s+"), " ").trim() }).take(160)
            return if (snippet.isNotEmpty()) "HTTP $status: $snippet" else "HTTP $status"
        }
    }
}
