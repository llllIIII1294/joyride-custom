package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Common lifecycle contract for all real-time audio-visual phone-control sessions. */
internal interface LiveSessionRunner : AutoCloseable {
    fun start()
    fun setMuted(muted: Boolean)
    fun onUiEvent()
}

internal data class LiveFunctionCall(
    val id: String,
    val name: String,
    val args: JSONObject,
)

internal sealed class GeminiLiveEvent {
    object SetupComplete : GeminiLiveEvent()
    data class AudioChunk(val base64Pcm: String) : GeminiLiveEvent()
    data class Transcript(val text: String, val isInput: Boolean) : GeminiLiveEvent()
    object Interrupted : GeminiLiveEvent()
    data class ToolCalls(val calls: List<LiveFunctionCall>) : GeminiLiveEvent()
    data class GoAway(val reason: String) : GeminiLiveEvent()
    data class Error(val message: String) : GeminiLiveEvent()
}

internal sealed class QwenLiveEvent {
    data class SessionCreated(val sessionId: String) : QwenLiveEvent()
    object SessionUpdated : QwenLiveEvent()
    object SpeechStarted : QwenLiveEvent()
    data class AudioDelta(val base64Pcm: String) : QwenLiveEvent()
    data class TranscriptDelta(val text: String) : QwenLiveEvent()
    data class FunctionCallDone(val call: LiveFunctionCall) : QwenLiveEvent()
    data class Error(val message: String) : QwenLiveEvent()
}

internal data class OpenAiLiveAnswer(
    val sessionId: String,
    val sdpAnswer: String,
)

internal sealed class OpenAiLiveEvent {
    data class SessionStarted(val sessionId: String) : OpenAiLiveEvent()
    object SessionClosed : OpenAiLiveEvent()
    data class OutputTranscriptDelta(val text: String) : OpenAiLiveEvent()
    data class FunctionCall(val call: LiveFunctionCall) : OpenAiLiveEvent()
    data class Error(val message: String) : OpenAiLiveEvent()
}

/**
 * Pure JSON protocol builders and parsers for Gemini Live (BidiGenerateContent),
 * Qwen-Omni-Realtime (DashScope WebSocket), and OpenAI GPT-Live (WebRTC + oai-events).
 */
internal object LiveProtocol {
    // -------------------- Gemini Live (BidiGenerateContent) --------------------

    fun buildGeminiSetup(
        model: String,
        systemInstruction: String,
        tools: JSONArray,
    ): String {
        val cleanModel = model.trim().removePrefix("models/")
        val setup = JSONObject()
            .put("model", "models/$cleanModel")
            .put(
                "generationConfig",
                JSONObject().put("responseModalities", JSONArray().put("AUDIO")),
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemInstruction)),
                ),
            )
            .put("tools", tools)
        return JSONObject().put("setup", setup).toString()
    }

    fun buildGeminiAudioChunk(pcmBase64: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("data", pcmBase64)
                    .put("mimeType", "audio/pcm;rate=16000"),
            ),
        ).toString()

    fun buildGeminiVideoFrame(jpegBase64: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("data", jpegBase64)
                    .put("mimeType", "image/jpeg"),
            ),
        ).toString()

    fun buildGeminiText(text: String): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put("text", text),
        ).toString()

    fun buildGeminiToolResponse(
        callId: String,
        name: String,
        result: JSONObject,
    ): String {
        val resp = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", JSONObject().put("result", result))
        return JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", JSONArray().put(resp)),
        ).toString()
    }

    fun parseGeminiServerMessage(raw: String): List<GeminiLiveEvent> {
        val out = ArrayList<GeminiLiveEvent>(2)
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return out
        if (root.has("error")) {
            val errObj = root.optJSONObject("error")
            val msg = errObj?.optString("message")?.ifBlank { errObj.optString("status") }
                ?: root.optString("error")
            out.add(GeminiLiveEvent.Error(msg.ifBlank { "Gemini Live error" }))
            return out
        }
        if (root.has("setupComplete")) {
            out.add(GeminiLiveEvent.SetupComplete)
        }
        if (root.has("goAway")) {
            val go = root.optJSONObject("goAway")
            out.add(GeminiLiveEvent.GoAway(go?.optString("timeLeft").orEmpty()))
        }
        val sc = root.optJSONObject("serverContent")
        if (sc != null) {
            if (sc.optBoolean("interrupted", false)) {
                out.add(GeminiLiveEvent.Interrupted)
            }
            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    val b64 = inline?.optString("data").orEmpty()
                    val mime = inline?.optString("mimeType").orEmpty()
                    if (b64.isNotEmpty() && (mime.isEmpty() || mime.startsWith("audio/", ignoreCase = true))) {
                        out.add(GeminiLiveEvent.AudioChunk(b64))
                    }
                    val txt = part.optString("text").trim()
                    if (txt.isNotEmpty()) {
                        out.add(GeminiLiveEvent.Transcript(txt, isInput = false))
                    }
                }
            }
            val outTrans = sc.optJSONObject("outputTranscription")?.optString("text").orEmpty()
            if (outTrans.isNotEmpty()) {
                out.add(GeminiLiveEvent.Transcript(outTrans, isInput = false))
            }
            val inTrans = sc.optJSONObject("inputTranscription")?.optString("text").orEmpty()
            if (inTrans.isNotEmpty()) {
                out.add(GeminiLiveEvent.Transcript(inTrans, isInput = true))
            }
        }
        val tc = root.optJSONObject("toolCall")
        val fcs = tc?.optJSONArray("functionCalls")
        if (fcs != null && fcs.length() > 0) {
            val calls = ArrayList<LiveFunctionCall>(fcs.length())
            for (i in 0 until fcs.length()) {
                val fc = fcs.optJSONObject(i) ?: continue
                val id = fc.optString("id").ifBlank { "call_$i" }
                val name = fc.optString("name").trim()
                val args = fc.optJSONObject("args") ?: JSONObject()
                if (name.isNotEmpty()) calls.add(LiveFunctionCall(id, name, args))
            }
            if (calls.isNotEmpty()) out.add(GeminiLiveEvent.ToolCalls(calls))
        }
        return out
    }

    // -------------------- Qwen-Omni-Realtime (DashScope WS) --------------------

    fun buildQwenSessionUpdate(
        instructions: String,
        tools: JSONArray,
        voice: String = "Tina",
    ): String {
        val session = JSONObject()
            .put("modalities", JSONArray().put("text").put("audio"))
            .put("voice", voice)
            .put("input_audio_format", "pcm")
            .put("output_audio_format", "pcm")
            .put(
                "audio",
                JSONObject()
                    .put(
                        "input",
                        JSONObject().put(
                            "format",
                            JSONObject().put("type", "pcm").put("sample_rate", 16000),
                        ),
                    )
                    .put(
                        "output",
                        JSONObject()
                            .put("voice", voice)
                            .put(
                                "format",
                                JSONObject().put("type", "pcm").put("sample_rate", 24000),
                            ),
                    ),
            )
            .put("instructions", instructions)
            .put(
                "input_audio_transcription",
                JSONObject().put("model", "qwen3-asr-flash-realtime"),
            )
            .put(
                "turn_detection",
                JSONObject()
                    .put("type", "server_vad")
                    .put("threshold", 0.5)
                    .put("silence_duration_ms", 800),
            )
            .put("tools", tools)
        return JSONObject()
            .put("event_id", nextEventId("sess"))
            .put("type", "session.update")
            .put("session", session)
            .toString()
    }

    fun buildQwenAudioAppend(pcmBase64: String): String =
        JSONObject()
            .put("event_id", nextEventId("aud"))
            .put("type", "input_audio_buffer.append")
            .put("audio", pcmBase64)
            .toString()

    fun buildQwenImageAppend(jpegBase64: String): String =
        JSONObject()
            .put("event_id", nextEventId("img"))
            .put("type", "input_image_buffer.append")
            .put("image", jpegBase64)
            .toString()

    fun buildQwenUserText(text: String): String =
        JSONObject()
            .put("event_id", nextEventId("txt"))
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject()
                    .put("type", "message")
                    .put("role", "user")
                    .put(
                        "content",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "input_text")
                                .put("text", text),
                        ),
                    ),
            )
            .toString()

    fun buildQwenToolOutput(callId: String, outputJson: String): String =
        JSONObject()
            .put("event_id", nextEventId("tool"))
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject()
                    .put("type", "function_call_output")
                    .put("call_id", callId)
                    .put("output", outputJson),
            )
            .toString()

    fun buildQwenResponseCreate(): String =
        JSONObject()
            .put("event_id", nextEventId("resp"))
            .put("type", "response.create")
            .toString()

    fun buildQwenResponseCancel(): String =
        JSONObject()
            .put("event_id", nextEventId("cncl"))
            .put("type", "response.cancel")
            .toString()

    fun parseQwenServerEvent(raw: String): QwenLiveEvent? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return when (root.optString("type")) {
            "session.created" -> QwenLiveEvent.SessionCreated(
                root.optJSONObject("session")?.optString("id").orEmpty(),
            )
            "session.updated" -> QwenLiveEvent.SessionUpdated
            "input_audio_buffer.speech_started" -> QwenLiveEvent.SpeechStarted
            "response.audio.delta" -> {
                val delta = root.optString("delta")
                if (delta.isNotEmpty()) QwenLiveEvent.AudioDelta(delta) else null
            }
            "response.audio_transcript.delta", "response.text.delta" -> {
                val delta = root.optString("delta")
                if (delta.isNotEmpty()) QwenLiveEvent.TranscriptDelta(delta) else null
            }
            "response.function_call_arguments.done" -> {
                val callId = root.optString("call_id").ifBlank { root.optString("item_id") }
                val name = root.optString("name").trim()
                val argsRaw = root.optString("arguments", "{}")
                val args = runCatching { JSONObject(argsRaw) }.getOrElse { JSONObject() }
                if (name.isNotEmpty() && callId.isNotEmpty()) {
                    QwenLiveEvent.FunctionCallDone(LiveFunctionCall(callId, name, args))
                } else null
            }
            "response.output_item.done" -> {
                val item = root.optJSONObject("item") ?: return null
                if (item.optString("type") == "function_call") {
                    val callId = item.optString("call_id").ifBlank { item.optString("id") }
                    val name = item.optString("name").trim()
                    val args = runCatching { JSONObject(item.optString("arguments", "{}")) }.getOrElse { JSONObject() }
                    if (name.isNotEmpty() && callId.isNotEmpty()) {
                        QwenLiveEvent.FunctionCallDone(LiveFunctionCall(callId, name, args))
                    } else null
                } else null
            }
            "error" -> {
                val err = root.optJSONObject("error")
                val msg = err?.optString("message")?.ifBlank { err.optString("code") }
                    ?: root.optString("message")
                QwenLiveEvent.Error(msg.ifBlank { "Qwen Live error" })
            }
            else -> null
        }
    }

    // -------------------- OpenAI GPT-Live (WebRTC + oai-events) --------------------

    fun buildOpenAiLiveSessionRequest(
        liveModel: String,
        backendModel: String,
        liveInstructions: String,
        backendInstructions: String,
        tools: JSONArray,
        sdpOffer: String,
        initialTask: String = "",
    ): String {
        val responsesCfg = JSONObject()
            .put("model", backendModel.trim().ifEmpty { "gpt-4.1-mini" })
            .put("instructions", backendInstructions)
            .put("tools", tools)
            .put("tool_choice", "auto")
        val session = JSONObject()
            .put("model", liveModel.trim().ifEmpty { "gpt-live-1.2" })
            .put("instructions", liveInstructions)
            .put(
                "delegation",
                JSONObject()
                    .put("type", "responses")
                    .put("responses", responsesCfg),
            )
        if (initialTask.isNotBlank()) {
            session.put(
                "input",
                JSONArray().put(
                    JSONObject()
                        .put("type", "message")
                        .put("role", "developer")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "input_text")
                                    .put("text", "用户开启会话时指定的初始目标：$initialTask。请立刻通过后台工具开始操作并简短口头回应。"),
                            ),
                        ),
                ),
            )
        }
        return JSONObject()
            .put("session", session)
            .put(
                "transport",
                JSONObject()
                    .put("type", "webrtc")
                    .put("sdp", sdpOffer),
            )
            .toString()
    }

    fun parseOpenAiLiveSessionResponse(raw: String): OpenAiLiveAnswer? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val id = root.optJSONObject("session")?.optString("id").orEmpty()
        val sdp = root.optJSONObject("transport")?.optString("sdp").orEmpty()
        if (sdp.isBlank()) return null
        return OpenAiLiveAnswer(sessionId = id, sdpAnswer = sdp)
    }

    fun buildOpenAiThinkingAppend(content: String): String =
        JSONObject()
            .put("type", "session.thinking.append")
            .put("event_id", nextEventId("think"))
            .put("delegation_id", JSONObject.NULL)
            .put("content", content.take(1400))
            .toString()

    fun buildOpenAiToolOutput(callId: String, outputJson: String): String =
        JSONObject()
            .put("type", "response.item.create")
            .put("event_id", nextEventId("item"))
            .put(
                "item",
                JSONObject()
                    .put("type", "function_call_output")
                    .put("call_id", callId)
                    .put("output", outputJson),
            )
            .toString()

    fun buildOpenAiResponseCreate(): String =
        JSONObject()
            .put("type", "response.create")
            .put("event_id", nextEventId("cont"))
            .toString()

    fun buildOpenAiSessionClose(): String =
        JSONObject().put("type", "session.close").toString()

    fun parseOpenAiDataChannelEvent(raw: String): OpenAiLiveEvent? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return when (root.optString("type")) {
            "session.started" -> OpenAiLiveEvent.SessionStarted(
                root.optJSONObject("session")?.optString("id").orEmpty(),
            )
            "session.closed" -> OpenAiLiveEvent.SessionClosed
            "session.output_transcript.delta" -> {
                val delta = root.optString("delta")
                if (delta.isNotEmpty()) OpenAiLiveEvent.OutputTranscriptDelta(delta) else null
            }
            "response.event" -> {
                val inner = root.optJSONObject("event") ?: return null
                if (inner.optString("type") == "response.output_item.done") {
                    val item = inner.optJSONObject("item") ?: return null
                    if (item.optString("type") == "function_call") {
                        val callId = item.optString("call_id").ifBlank { item.optString("id") }
                        val name = item.optString("name").trim()
                        val args = runCatching { JSONObject(item.optString("arguments", "{}")) }.getOrElse { JSONObject() }
                        if (name.isNotEmpty() && callId.isNotEmpty()) {
                            return OpenAiLiveEvent.FunctionCall(LiveFunctionCall(callId, name, args))
                        }
                    }
                }
                null
            }
            "error" -> {
                val err = root.optJSONObject("error")
                val msg = err?.optString("message")?.ifBlank { err.optString("code") }
                    ?: root.optString("message")
                OpenAiLiveEvent.Error(msg.ifBlank { "OpenAI GPT-Live error" })
            }
            else -> null
        }
    }

    private fun nextEventId(prefix: String): String =
        "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
}
