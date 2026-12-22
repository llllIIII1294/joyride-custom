package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

enum class EngineMode(val wire: String) {
    LIVE_STREAM("live_stream"),
    CUSTOM("custom"),
    SKYDIVE("skydive");

    companion object {
        fun fromWire(value: String?): EngineMode =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: CUSTOM
    }
}

/** High-level capability groupings shown on the Models screen. */
enum class ProviderCategory(val title: String, val subtitle: String) {
    REALTIME_STREAM("实时音视频流", "持续画面 + 实时双向语音，类 Skydive 体验"),
    MULTIMODAL_VISION("多模态视觉操控", "静默截屏 + 控件树双识别，看图精准操作"),
    FAST_TEXT_PLAN("高效文本与套餐 API", "纯控件树极速操控，低延迟高性价比"),
}

enum class ApiFormat(val wire: String, val label: String, val shortLabel: String) {
    OPENAI("openai", "OpenAI 兼容 (/chat/completions)", "OpenAI 兼容"),
    ANTHROPIC("anthropic", "Anthropic 原生 (/messages)", "Anthropic"),
    GEMINI_LIVE("gemini_live", "Gemini Live (实时音视频 WS)", "Gemini Live"),
    OPENAI_LIVE("openai_live", "OpenAI GPT-Live (WebRTC)", "GPT-Live"),
    QWEN_LIVE("qwen_live", "通义千问 Omni (实时音视频 WS)", "Qwen Live");

    fun isLiveStream(): Boolean =
        this == GEMINI_LIVE || this == OPENAI_LIVE || this == QWEN_LIVE

    /** True when live streaming uses Android MediaProjection + WebRTC video track. */
    fun needsScreenProjection(): Boolean = this == OPENAI_LIVE

    companion object {
        fun fromWire(value: String?): ApiFormat =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: OPENAI
    }
}

data class EndpointPreset(
    val label: String,
    val baseUrl: String,
    val suggestedModel: String,
    val apiFormat: ApiFormat = ApiFormat.OPENAI,
    val backendModel: String = "",
)

enum class OfficialProvider(
    val channelId: String,
    val category: ProviderCategory,
    val badge: String,
    val title: String,
    val subtitle: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val suggestedModels: List<String>,
    val apiFormat: ApiFormat,
    val defaultVision: Boolean,
    val consoleUrl: String,
    val endpointPresets: List<EndpointPreset> = emptyList(),
    val supportsBrowserOAuth: Boolean = false,
    val defaultBackendModel: String = "",
) {
    // ---- 1. 实时音视频流 (Real-time Video + Voice + Phone Tool Calling) ----
    GEMINI_LIVE(
        channelId = "official_gemini_live",
        category = ProviderCategory.REALTIME_STREAM,
        badge = "G",
        title = "Gemini Live",
        subtitle = "Google Live API · 1 FPS 实时画面 + 全双工语音（含免费额度）",
        defaultBaseUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
        defaultModel = "gemini-live-1",
        suggestedModels = listOf(
            "gemini-live-1",
            "gemini-4-live",
            "gemini-3.8-live",
            "gemini-2.5-flash-native-audio-preview-12-2025",
        ),
        apiFormat = ApiFormat.GEMINI_LIVE,
        defaultVision = true,
        consoleUrl = "https://aistudio.google.com/apikey",
    ),
    OPENAI_LIVE(
        channelId = "official_openai_live",
        category = ProviderCategory.REALTIME_STREAM,
        badge = "O",
        title = "OpenAI GPT-Live",
        subtitle = "原生 WebRTC 实时屏幕视频流 + 全双工语音 + 工具控屏",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-live-1.2",
        suggestedModels = listOf("gpt-live-1.2", "gpt-live-1.1"),
        apiFormat = ApiFormat.OPENAI_LIVE,
        defaultVision = true,
        consoleUrl = "https://platform.openai.com/api-keys",
        defaultBackendModel = "gpt-4.1-mini",
    ),
    QWEN_LIVE(
        channelId = "official_qwen_live",
        category = ProviderCategory.REALTIME_STREAM,
        badge = "Q",
        title = "通义千问 Omni Live",
        subtitle = "阿里云百炼 · 国内直连实时画面 + 语音边看边控",
        defaultBaseUrl = "wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
        defaultModel = "qwen3.5-omni-plus-realtime",
        suggestedModels = listOf(
            "qwen3.5-omni-plus-realtime",
            "qwen3.5-omni-flash-realtime",
            "qwen3.8-omni-flash-realtime",
        ),
        apiFormat = ApiFormat.QWEN_LIVE,
        defaultVision = true,
        consoleUrl = "https://bailian.console.aliyun.com/?tab=model#/api-key",
        endpointPresets = listOf(
            EndpointPreset(
                "北京标准域 (3.5)",
                "wss://dashscope.aliyuncs.com/api-ws/v1/realtime",
                "qwen3.5-omni-plus-realtime",
                ApiFormat.QWEN_LIVE,
            ),
            EndpointPreset(
                "北京专属域 (3.8)",
                "wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime",
                "qwen3.8-omni-flash-realtime",
                ApiFormat.QWEN_LIVE,
            ),
            EndpointPreset(
                "新加坡标准域",
                "wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime",
                "qwen3.5-omni-plus-realtime",
                ApiFormat.QWEN_LIVE,
            ),
            EndpointPreset(
                "新加坡专属域 (3.8)",
                "wss://{WorkspaceId}.ap-southeast-1.maas.aliyuncs.com/api-ws/v1/realtime",
                "qwen3.8-omni-flash-realtime",
                ApiFormat.QWEN_LIVE,
            ),
        ),
    ),

    // ---- 2. 多模态视觉操控 (Screenshot + Accessibility Tree Agent) ----
    OPENROUTER(
        channelId = "official_openrouter",
        category = ProviderCategory.MULTIMODAL_VISION,
        badge = "R",
        title = "OpenRouter",
        subtitle = "官方浏览器一键登录 · 聚合全网视觉与文本模型",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.5-flash",
        suggestedModels = listOf(
            "google/gemini-2.5-flash",
            "deepseek/deepseek-chat-v3-0324",
            "openai/gpt-4o-mini",
            "anthropic/claude-sonnet-4",
            "bytedance/ui-tars-1.5-7b",
        ),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://openrouter.ai/keys",
        supportsBrowserOAuth = true,
    ),
    DOUBAO(
        channelId = "official_doubao",
        category = ProviderCategory.MULTIMODAL_VISION,
        badge = "豆",
        title = "豆包 (火山方舟)",
        subtitle = "支持 Coding Plan 套餐 & 按量 API · 视觉高速控屏",
        defaultBaseUrl = "https://ark.cn-beijing.volces.com/api/v3",
        defaultModel = "doubao-seed-2.0-lite",
        suggestedModels = listOf(
            "doubao-seed-2.0-lite",
            "doubao-seed-2.0-mini",
            "doubao-seed-2.0-pro",
            "doubao-seed-evolving",
            "ark-code-latest",
            "doubao-seed-2.1-pro",
        ),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://console.volcengine.com/ark/region:ark+cn-beijing/apiKey",
        endpointPresets = listOf(
            EndpointPreset("按量 API (v3)", "https://ark.cn-beijing.volces.com/api/v3", "doubao-seed-2.0-lite"),
            EndpointPreset("Coding Plan 套餐", "https://ark.cn-beijing.volces.com/api/coding/v3", "ark-code-latest"),
        ),
    ),
    OPENAI(
        channelId = "official_openai",
        category = ProviderCategory.MULTIMODAL_VISION,
        badge = "O",
        title = "OpenAI (GPT)",
        subtitle = "官方 API · 视觉 + 控件树步进控屏",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4.1-mini",
        suggestedModels = listOf("gpt-4.1-mini", "gpt-4o", "gpt-4.1", "o4-mini"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://platform.openai.com/api-keys",
    ),
    GEMINI(
        channelId = "official_gemini",
        category = ProviderCategory.MULTIMODAL_VISION,
        badge = "G",
        title = "Gemini",
        subtitle = "Google AI · OpenAI 兼容视觉控屏",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        defaultModel = "gemini-2.5-flash",
        suggestedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://aistudio.google.com/apikey",
    ),
    CLAUDE(
        channelId = "official_claude",
        category = ProviderCategory.MULTIMODAL_VISION,
        badge = "C",
        title = "Claude",
        subtitle = "Anthropic 官方原生协议 · 视觉 + 控件树",
        defaultBaseUrl = "https://api.anthropic.com/v1",
        defaultModel = "claude-sonnet-4-5",
        suggestedModels = listOf("claude-sonnet-4-5", "claude-opus-4-1", "claude-3-7-sonnet-latest"),
        apiFormat = ApiFormat.ANTHROPIC,
        defaultVision = true,
        consoleUrl = "https://console.anthropic.com/settings/keys",
    ),
    QWEN(
        channelId = "official_qwen",
        category = ProviderCategory.MULTIMODAL_VISION,
        badge = "Q",
        title = "通义千问 (百炼 API)",
        subtitle = "阿里云百炼 · 支持视觉模型与 Qwen4",
        defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        defaultModel = "qwen-vl-max",
        suggestedModels = listOf("qwen-vl-max", "qwen-vl-plus", "qwen-plus", "qwen4-max"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://bailian.console.aliyun.com/?tab=model#/api-key",
        endpointPresets = listOf(
            EndpointPreset("北京站 (国内)", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-vl-max"),
            EndpointPreset("新加坡站 (国际)", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen-vl-max"),
        ),
    ),

    // ---- 3. 高效文本与套餐 API (Fast Accessibility-Tree / Token Plan) ----
    DEEPSEEK(
        channelId = "official_deepseek",
        category = ProviderCategory.FAST_TEXT_PLAN,
        badge = "D",
        title = "DeepSeek",
        subtitle = "官方 API · deepseek-chat 极速控件树 / deepseek-flash 视觉",
        defaultBaseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        suggestedModels = listOf("deepseek-chat", "deepseek-flash", "deepseek-reasoner"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = false,
        consoleUrl = "https://platform.deepseek.com/api_keys",
    ),
    WORKBUDDY_TOKENHUB(
        channelId = "official_workbuddy_tokenhub",
        category = ProviderCategory.FAST_TEXT_PLAN,
        badge = "W",
        title = "WorkBuddy / 腾讯 TokenHub",
        subtitle = "腾讯云 Token Plan 套餐 · 混元 / DeepSeek 等",
        defaultBaseUrl = "https://tokenhub.tencentmaas.com/v1",
        defaultModel = "deepseek-v3",
        suggestedModels = listOf("deepseek-v3", "deepseek-r1", "hunyuan-turbos-latest", "hunyuan-t1-latest"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = false,
        consoleUrl = "https://console.cloud.tencent.com/tokenhub",
        endpointPresets = listOf(
            EndpointPreset("国内 TokenHub", "https://tokenhub.tencentmaas.com/v1", "deepseek-v3"),
            EndpointPreset("国际版 TokenHub", "https://tokenhub-intl.tencentcloudmaas.com/v1", "deepseek-v3"),
        ),
    ),
    ZHIPU(
        channelId = "official_zhipu",
        category = ProviderCategory.FAST_TEXT_PLAN,
        badge = "智",
        title = "智谱 GLM",
        subtitle = "BigModel 官方 API · 免费 Flash 与视觉 GLM-V",
        defaultBaseUrl = "https://open.bigmodel.cn/api/paas/v4",
        defaultModel = "glm-4.5-flash",
        suggestedModels = listOf("glm-4.5-flash", "glm-4.5v", "glm-4.5", "glm-5"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = false,
        consoleUrl = "https://bigmodel.cn/usercenter/proj-mgmt/apikeys",
    ),
    KIMI(
        channelId = "official_kimi",
        category = ProviderCategory.FAST_TEXT_PLAN,
        badge = "K",
        title = "Kimi (月之暗面)",
        subtitle = "Moonshot 官方 API · Kimi K2.5 / 视觉模型",
        defaultBaseUrl = "https://api.moonshot.cn/v1",
        defaultModel = "kimi-k2.5",
        suggestedModels = listOf("kimi-k2.5", "kimi-k2-turbo-preview", "moonshot-v1-8k-vision-preview"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = false,
        consoleUrl = "https://platform.moonshot.cn/console/api-keys",
    );

    fun defaultChannel(): ModelChannel = ModelChannel(
        id = channelId,
        name = title,
        badge = badge,
        official = true,
        baseUrl = defaultBaseUrl,
        apiKey = "",
        model = defaultModel,
        apiFormat = apiFormat,
        sendScreenshot = defaultVision,
        maxSteps = ModelChannel.DEFAULT_MAX_STEPS,
        backendModel = defaultBackendModel,
    )

    companion object {
        fun fromChannelId(id: String?): OfficialProvider? =
            entries.firstOrNull { it.channelId == id }
    }
}

/** A single configured model channel (either an official provider or a user-added gateway). */
data class ModelChannel(
    val id: String,
    val name: String,
    val badge: String,
    val official: Boolean,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val apiFormat: ApiFormat,
    val sendScreenshot: Boolean,
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val backendModel: String = "",
) {
    fun isLiveStream(): Boolean = apiFormat.isLiveStream()

    fun effectiveBackendModel(): String =
        backendModel.trim().ifEmpty { DEFAULT_LIVE_BACKEND_MODEL }

    fun isLocalHost(): Boolean {
        val host = runCatching { URI(baseUrl.trim()).host?.lowercase() }.getOrNull() ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1" ||
            host.startsWith("10.") || host.startsWith("192.168.") ||
            Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
    }

    fun isReasoningModel(): Boolean {
        val m = model.trim().lowercase()
        return m.contains("reasoner") || m.contains("deepseek-r1") ||
            Regex("(^|[-_/])o[134]($|[-_.])").containsMatchIn(m)
    }

    fun endpointUrl(): String {
        val raw = baseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        val lower = raw.lowercase()
        return when (apiFormat) {
            ApiFormat.OPENAI -> when {
                lower.endsWith("/chat/completions") -> raw
                else -> {
                    val uri = runCatching { URI(raw) }.getOrNull()
                    val path = uri?.path?.trimEnd('/').orEmpty()
                    if (path.isEmpty()) "$raw/v1/chat/completions" else "$raw/chat/completions"
                }
            }
            ApiFormat.ANTHROPIC -> when {
                lower.endsWith("/messages") -> raw
                else -> {
                    val uri = runCatching { URI(raw) }.getOrNull()
                    val path = uri?.path?.trimEnd('/').orEmpty()
                    if (path.isEmpty()) "$raw/v1/messages" else "$raw/messages"
                }
            }
            ApiFormat.OPENAI_LIVE -> liveSessionsUrl()
            ApiFormat.GEMINI_LIVE -> liveWebSocketUrl(includeSecret = false)
            ApiFormat.QWEN_LIVE -> liveWebSocketUrl(includeSecret = false)
        }
    }

    /** Full POST URL for OpenAI GPT-Live WebRTC session creation (`POST /v1/live/sessions`). */
    fun liveSessionsUrl(): String {
        val raw = baseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        val lower = raw.lowercase()
        if (lower.endsWith("/live/sessions")) return raw
        val uri = runCatching { URI(raw) }.getOrNull()
        val path = uri?.path?.trimEnd('/').orEmpty()
        return if (path.isEmpty()) "$raw/v1/live/sessions" else "$raw/live/sessions"
    }

    /** WebSocket URL for Gemini Live or Qwen-Omni-Realtime. */
    fun liveWebSocketUrl(includeSecret: Boolean = true): String {
        val raw = baseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        return when (apiFormat) {
            ApiFormat.GEMINI_LIVE -> {
                val base = when {
                    raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.substring(8)
                    raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.substring(7)
                    else -> raw
                }
                val withPath = if (base.contains("BidiGenerateContent", ignoreCase = true)) {
                    base
                } else {
                    "$base/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
                }
                if (!includeSecret || apiKey.isBlank() || withPath.contains("key=")) {
                    withPath
                } else {
                    val sep = if (withPath.contains('?')) '&' else '?'
                    val encoded = URLEncoder.encode(apiKey.trim(), "UTF-8")
                    "$withPath${sep}key=$encoded"
                }
            }
            ApiFormat.QWEN_LIVE -> {
                val base = when {
                    raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.substring(8)
                    raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.substring(7)
                    else -> raw
                }
                val withPath = if (base.contains("/realtime", ignoreCase = true)) {
                    base
                } else {
                    "$base/api-ws/v1/realtime"
                }
                if (model.isBlank() || withPath.contains("model=")) {
                    withPath
                } else {
                    val sep = if (withPath.contains('?')) '&' else '?'
                    val encoded = URLEncoder.encode(model.trim(), "UTF-8")
                    "$withPath${sep}model=$encoded"
                }
            }
            else -> raw
        }
    }

    fun modelsUrl(): String {
        val raw = baseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        val lower = raw.lowercase()
        return when (apiFormat) {
            ApiFormat.GEMINI_LIVE -> {
                val uri = runCatching { URI(raw) }.getOrNull()
                val scheme = if (uri?.scheme.equals("ws", ignoreCase = true) || uri?.scheme.equals("http", ignoreCase = true)) "http" else "https"
                val host = uri?.host?.takeIf { it.isNotBlank() } ?: "generativelanguage.googleapis.com"
                val port = if (uri != null && uri.port > 0) ":${uri.port}" else ""
                "$scheme://$host$port/v1beta/models?pageSize=200"
            }
            ApiFormat.QWEN_LIVE -> {
                val uri = runCatching { URI(raw) }.getOrNull()
                val scheme = if (uri?.scheme.equals("ws", ignoreCase = true) || uri?.scheme.equals("http", ignoreCase = true)) "http" else "https"
                val host = uri?.host?.lowercase().orEmpty()
                val port = if (uri != null && uri.port > 0) ":${uri.port}" else ""
                when {
                    host.contains("dashscope-intl") || host.contains("ap-southeast-1.maas.aliyuncs.com") ->
                        "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/models"
                    host.contains("dashscope.aliyuncs.com") || host.contains("cn-beijing.maas.aliyuncs.com") ->
                        "https://dashscope.aliyuncs.com/compatible-mode/v1/models"
                    host.isNotBlank() -> "$scheme://$host$port/v1/models"
                    else -> "https://dashscope.aliyuncs.com/compatible-mode/v1/models"
                }
            }
            else -> {
                val base = when {
                    lower.endsWith("/chat/completions") -> raw.dropLast("/chat/completions".length)
                    lower.endsWith("/messages") -> raw.dropLast("/messages".length)
                    lower.endsWith("/live/sessions") -> raw.dropLast("/live/sessions".length)
                    lower.endsWith("/models") -> return raw
                    else -> raw
                }.trimEnd('/')
                val uri = runCatching { URI(base) }.getOrNull()
                val path = uri?.path?.trimEnd('/').orEmpty()
                if (path.isEmpty()) "$base/v1/models" else "$base/models"
            }
        }
    }

    /** Optional secondary /models URL tried if the primary URL returns 404 (e.g. Coding Plan or custom base path). */
    fun fallbackModelsUrl(): String? {
        val primary = modelsUrl()
        if (primary.isEmpty()) return null
        if (primary.contains("/api/coding/v3/models", ignoreCase = true)) {
            return primary.replace("/api/coding/v3/models", "/api/v3/models", ignoreCase = true)
        }
        val uri = runCatching { URI(primary) }.getOrNull() ?: return null
        val path = uri.path.orEmpty()
        if (!path.contains("/v1/") && path.endsWith("/models") && path != "/v1/models") {
            val port = if (uri.port > 0) ":${uri.port}" else ""
            return "${uri.scheme}://${uri.host}$port/v1/models"
        }
        return null
    }

    fun validate(): String? {
        if (name.trim().isEmpty()) return "请填写渠道名称"
        val url = baseUrl.trim()
        if (url.contains("{WorkspaceId}", ignoreCase = true)) {
            return "请将地址中的 {WorkspaceId} 替换为你的百炼业务空间 ID，或切换标准域"
        }
        val schemeOk = when (apiFormat) {
            ApiFormat.GEMINI_LIVE, ApiFormat.QWEN_LIVE ->
                url.startsWith("wss://", ignoreCase = true) ||
                    url.startsWith("ws://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true) ||
                    url.startsWith("http://", ignoreCase = true)
            else ->
                url.startsWith("https://", ignoreCase = true) ||
                    url.startsWith("http://", ignoreCase = true)
        }
        if (!schemeOk) {
            return if (apiFormat == ApiFormat.GEMINI_LIVE || apiFormat == ApiFormat.QWEN_LIVE) {
                "实时接口地址需以 wss:// 或 ws:// 开头"
            } else {
                "Base URL 需要以 https:// 或 http:// 开头"
            }
        }
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || uri.host.isNullOrBlank()) {
            return "接口地址格式不正确"
        }
        if (model.trim().isEmpty()) {
            return "请填写模型名称"
        }
        if (apiKey.trim().isEmpty() && !isLocalHost()) {
            return "请填写 API Key（仅本地/局域网服务可留空）"
        }
        if (!isLiveStream() && maxSteps !in MIN_STEPS..MAX_STEPS) {
            return "最大步数需在 $MIN_STEPS 到 $MAX_STEPS 之间"
        }
        return null
    }

    fun isConfigured(): Boolean = validate() == null

    fun displaySummary(): String {
        val cleanModel = model.trim().ifEmpty { "未设置模型" }
        val modeTag = when (apiFormat) {
            ApiFormat.GEMINI_LIVE -> "实时视频流"
            ApiFormat.OPENAI_LIVE -> "WebRTC 实时流"
            ApiFormat.QWEN_LIVE -> "实时音视频"
            else -> if (sendScreenshot) "视觉" else "控件树"
        }
        return "$name · $cleanModel ($modeTag)"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name.trim())
        .put("badge", badge.ifBlank { name.trim().take(1).uppercase().ifEmpty { "M" } })
        .put("official", official)
        .put("base_url", baseUrl.trim())
        .put("api_key", apiKey.trim())
        .put("model", model.trim())
        .put("api_format", apiFormat.wire)
        .put("send_screenshot", sendScreenshot)
        .put("max_steps", maxSteps.coerceIn(MIN_STEPS, MAX_STEPS))
        .put("backend_model", backendModel.trim())

    companion object {
        const val MIN_STEPS = 5
        const val MAX_STEPS = 60
        const val DEFAULT_MAX_STEPS = 25
        const val DEFAULT_LIVE_BACKEND_MODEL = "gpt-4.1-mini"

        fun newCustom(
            name: String = "自定义渠道",
            baseUrl: String = "https://api.deepseek.com/v1",
            apiKey: String = "",
            model: String = "deepseek-chat",
            apiFormat: ApiFormat = ApiFormat.OPENAI,
            sendScreenshot: Boolean = false,
            maxSteps: Int = DEFAULT_MAX_STEPS,
            backendModel: String = "",
        ): ModelChannel = ModelChannel(
            id = "custom_" + UUID.randomUUID().toString().take(8),
            name = name.trim().ifEmpty { "自定义渠道" },
            badge = name.trim().take(1).uppercase().ifEmpty { "+" },
            official = false,
            baseUrl = baseUrl.trim(),
            apiKey = apiKey.trim(),
            model = model.trim(),
            apiFormat = apiFormat,
            sendScreenshot = sendScreenshot,
            maxSteps = maxSteps.coerceIn(MIN_STEPS, MAX_STEPS),
            backendModel = backendModel.trim(),
        )

        fun fromJson(json: JSONObject): ModelChannel {
            val id = json.optString("id", "")
            val officialProvider = OfficialProvider.fromChannelId(id)
            val fallbackName = officialProvider?.title ?: "自定义渠道"
            val name = json.optString("name", fallbackName).ifBlank { fallbackName }
            val badge = json.optString("badge", officialProvider?.badge ?: name.take(1).uppercase())
            return ModelChannel(
                id = id.ifBlank { "custom_" + UUID.randomUUID().toString().take(8) },
                name = name,
                badge = badge.ifBlank { "M" },
                official = json.optBoolean("official", officialProvider != null),
                baseUrl = json.optString("base_url", officialProvider?.defaultBaseUrl.orEmpty()),
                apiKey = json.optString("api_key", ""),
                model = json.optString("model", officialProvider?.defaultModel.orEmpty()),
                apiFormat = ApiFormat.fromWire(
                    json.optString("api_format", officialProvider?.apiFormat?.wire ?: ApiFormat.OPENAI.wire)
                ),
                sendScreenshot = json.optBoolean("send_screenshot", officialProvider?.defaultVision ?: false),
                maxSteps = json.optInt("max_steps", DEFAULT_MAX_STEPS).coerceIn(MIN_STEPS, MAX_STEPS),
                backendModel = json.optString("backend_model", officialProvider?.defaultBackendModel.orEmpty()),
            )
        }
    }
}

/** Collection of all official + custom channels plus which channel is currently active. */
data class ModelHubState(
    val activeChannelId: String = OfficialProvider.DEEPSEEK.channelId,
    val channels: List<ModelChannel> = OfficialProvider.entries.map { it.defaultChannel() },
) {
    fun officialChannels(): List<ModelChannel> = OfficialProvider.entries.map { provider ->
        channels.firstOrNull { it.id == provider.channelId } ?: provider.defaultChannel()
    }

    fun officialChannelsIn(category: ProviderCategory): List<ModelChannel> =
        OfficialProvider.entries.filter { it.category == category }.map { provider ->
            channels.firstOrNull { it.id == provider.channelId } ?: provider.defaultChannel()
        }

    fun customChannels(): List<ModelChannel> = channels.filter { !it.official }

    fun channelById(id: String): ModelChannel? =
        channels.firstOrNull { it.id == id } ?: OfficialProvider.fromChannelId(id)?.defaultChannel()

    fun isSkydiveActive(): Boolean = activeChannelId == SKYDIVE_CHANNEL_ID

    fun activeCustomChannel(): ModelChannel? =
        if (isSkydiveActive()) null else channelById(activeChannelId)?.takeIf { it.isConfigured() }

    fun activeMode(chatSignedIn: Boolean): EngineMode {
        if (isSkydiveActive() && chatSignedIn) return EngineMode.SKYDIVE
        val effective = effectiveCustomChannel()
        if (effective != null) {
            return if (effective.isLiveStream()) EngineMode.LIVE_STREAM else EngineMode.CUSTOM
        }
        return if (chatSignedIn) EngineMode.SKYDIVE else EngineMode.CUSTOM
    }

    fun effectiveCustomChannel(): ModelChannel? =
        activeCustomChannel() ?: anyConfiguredCustomChannel()

    fun anyConfiguredCustomChannel(): ModelChannel? =
        channels.firstOrNull { it.isConfigured() }

    fun hasAnyReadyEngine(chatSignedIn: Boolean): Boolean =
        chatSignedIn || anyConfiguredCustomChannel() != null

    fun activeSummary(chatSignedIn: Boolean): String = when {
        isSkydiveActive() && chatSignedIn -> "ChatGPT · Skydive (WebRTC)"
        else -> effectiveCustomChannel()?.displaySummary()
            ?: if (chatSignedIn) "ChatGPT · Skydive (WebRTC)" else "未配置模型"
    }

    fun upsert(channel: ModelChannel, activate: Boolean = true): ModelHubState {
        val next = channels.toMutableList()
        val index = next.indexOfFirst { it.id == channel.id }
        if (index >= 0) next[index] = channel else next.add(channel)
        return copy(
            activeChannelId = if (activate) channel.id else activeChannelId,
            channels = normalize(next),
        )
    }

    fun removeCustom(channelId: String): ModelHubState {
        val next = normalize(channels.filterNot { !it.official && it.id == channelId })
        val nextActive = if (activeChannelId == channelId) {
            next.firstOrNull { it.isConfigured() }?.id ?: OfficialProvider.DEEPSEEK.channelId
        } else activeChannelId
        return copy(activeChannelId = nextActive, channels = next)
    }

    fun activate(channelId: String): ModelHubState = copy(activeChannelId = channelId)

    fun toJson(): JSONObject {
        val arr = JSONArray()
        normalize(channels).forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("active_channel_id", activeChannelId)
            .put("channels", arr)
    }

    companion object {
        const val SKYDIVE_CHANNEL_ID = "subscription_chatgpt_skydive"

        private fun normalize(raw: List<ModelChannel>): List<ModelChannel> {
            val officials = OfficialProvider.entries.map { provider ->
                raw.firstOrNull { it.id == provider.channelId }?.copy(
                    official = true,
                    badge = provider.badge,
                    name = provider.title,
                ) ?: provider.defaultChannel()
            }
            val customs = raw.filter { !it.official && OfficialProvider.fromChannelId(it.id) == null }
            return officials + customs
        }

        fun fromJson(json: JSONObject): ModelHubState {
            val list = mutableListOf<ModelChannel>()
            val arr = json.optJSONArray("channels")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { list.add(ModelChannel.fromJson(it)) }
                }
            }
            val normalized = normalize(list)
            val active = json.optString("active_channel_id", OfficialProvider.DEEPSEEK.channelId)
                .ifBlank { OfficialProvider.DEEPSEEK.channelId }
            return ModelHubState(activeChannelId = active, channels = normalized)
        }
    }
}
