package inc.`fun`.joyride

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

enum class EngineMode(val wire: String) {
    CUSTOM("custom"),
    SKYDIVE("skydive");

    companion object {
        fun fromWire(value: String?): EngineMode =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: CUSTOM
    }
}

enum class ApiFormat(val wire: String, val label: String) {
    OPENAI("openai", "OpenAI 兼容 (/chat/completions)"),
    ANTHROPIC("anthropic", "Anthropic 原生 (/messages)");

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
)

enum class OfficialProvider(
    val channelId: String,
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
) {
    DEEPSEEK(
        channelId = "official_deepseek",
        badge = "D",
        title = "DeepSeek",
        subtitle = "官方 API · 纯文本控件树极速控屏",
        defaultBaseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        suggestedModels = listOf("deepseek-chat", "deepseek-reasoner"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = false,
        consoleUrl = "https://platform.deepseek.com/api_keys",
    ),
    DOUBAO(
        channelId = "official_doubao",
        badge = "豆",
        title = "豆包 (火山方舟)",
        subtitle = "支持 Coding Plan 套餐 & 按量 API · 视觉",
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
    WORKBUDDY_TOKENHUB(
        channelId = "official_workbuddy_tokenhub",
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
    OPENAI(
        channelId = "official_openai",
        badge = "O",
        title = "OpenAI (GPT)",
        subtitle = "官方 API · 视觉 + 控件树",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o",
        suggestedModels = listOf("gpt-4o", "gpt-4.1", "gpt-4.1-mini", "o4-mini"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://platform.openai.com/api-keys",
    ),
    GEMINI(
        channelId = "official_gemini",
        badge = "G",
        title = "Gemini",
        subtitle = "Google AI · OpenAI 兼容视觉",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        defaultModel = "gemini-2.5-flash",
        suggestedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://aistudio.google.com/apikey",
    ),
    CLAUDE(
        channelId = "official_claude",
        badge = "C",
        title = "Claude",
        subtitle = "Anthropic 官方 · 视觉 + 控件树",
        defaultBaseUrl = "https://api.anthropic.com/v1",
        defaultModel = "claude-sonnet-4-5",
        suggestedModels = listOf("claude-sonnet-4-5", "claude-opus-4-1", "claude-3-7-sonnet-latest"),
        apiFormat = ApiFormat.ANTHROPIC,
        defaultVision = true,
        consoleUrl = "https://console.anthropic.com/settings/keys",
    ),
    OPENROUTER(
        channelId = "official_openrouter",
        badge = "R",
        title = "OpenRouter",
        subtitle = "官方浏览器一键登录 · 全模型聚合",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "deepseek/deepseek-chat-v3-0324",
        suggestedModels = listOf(
            "deepseek/deepseek-chat-v3-0324",
            "google/gemini-2.5-flash",
            "openai/gpt-4o-mini",
            "anthropic/claude-sonnet-4",
            "bytedance/ui-tars-1.5-7b",
        ),
        apiFormat = ApiFormat.OPENAI,
        defaultVision = true,
        consoleUrl = "https://openrouter.ai/keys",
        supportsBrowserOAuth = true,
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
) {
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
        }
    }

    fun modelsUrl(): String {
        val raw = baseUrl.trim().trimEnd('/')
        if (raw.isEmpty()) return ""
        val lower = raw.lowercase()
        val base = when {
            lower.endsWith("/chat/completions") -> raw.dropLast("/chat/completions".length)
            lower.endsWith("/messages") -> raw.dropLast("/messages".length)
            lower.endsWith("/models") -> return raw
            else -> raw
        }.trimEnd('/')
        val uri = runCatching { URI(base) }.getOrNull()
        val path = uri?.path?.trimEnd('/').orEmpty()
        return if (path.isEmpty()) "$base/v1/models" else "$base/models"
    }

    fun validate(): String? {
        if (name.trim().isEmpty()) return "请填写渠道名称"
        val url = baseUrl.trim()
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
            return "Base URL 需要以 https:// 或 http:// 开头"
        }
        val uri = runCatching { URI(url) }.getOrNull()
        if (uri == null || uri.host.isNullOrBlank()) {
            return "Base URL 格式不正确"
        }
        if (model.trim().isEmpty()) {
            return "请填写模型名称（例如 deepseek-chat）"
        }
        if (apiKey.trim().isEmpty() && !isLocalHost()) {
            return "请填写 API Key（仅本地/局域网服务可留空）"
        }
        if (maxSteps !in MIN_STEPS..MAX_STEPS) {
            return "最大步数需在 $MIN_STEPS 到 $MAX_STEPS 之间"
        }
        return null
    }

    fun isConfigured(): Boolean = validate() == null

    fun displaySummary(): String {
        val modeTag = if (sendScreenshot) "视觉" else "控件树"
        val cleanModel = model.trim().ifEmpty { "未设置模型" }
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

    companion object {
        const val MIN_STEPS = 5
        const val MAX_STEPS = 60
        const val DEFAULT_MAX_STEPS = 25

        fun newCustom(
            name: String = "自定义渠道",
            baseUrl: String = "https://api.deepseek.com/v1",
            apiKey: String = "",
            model: String = "deepseek-chat",
            apiFormat: ApiFormat = ApiFormat.OPENAI,
            sendScreenshot: Boolean = false,
            maxSteps: Int = DEFAULT_MAX_STEPS,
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

    fun customChannels(): List<ModelChannel> = channels.filter { !it.official }

    fun channelById(id: String): ModelChannel? =
        channels.firstOrNull { it.id == id } ?: OfficialProvider.fromChannelId(id)?.defaultChannel()

    fun isSkydiveActive(): Boolean = activeChannelId == SKYDIVE_CHANNEL_ID

    fun activeCustomChannel(): ModelChannel? =
        if (isSkydiveActive()) null else channelById(activeChannelId)?.takeIf { it.isConfigured() }

    fun activeMode(chatSignedIn: Boolean): EngineMode = when {
        isSkydiveActive() && chatSignedIn -> EngineMode.SKYDIVE
        activeCustomChannel() != null -> EngineMode.CUSTOM
        anyConfiguredCustomChannel() != null -> EngineMode.CUSTOM
        chatSignedIn -> EngineMode.SKYDIVE
        else -> EngineMode.CUSTOM
    }

    fun effectiveCustomChannel(): ModelChannel? =
        activeCustomChannel() ?: anyConfiguredCustomChannel()

    fun anyConfiguredCustomChannel(): ModelChannel? =
        channels.firstOrNull { it.isConfigured() }

    fun hasAnyReadyEngine(chatSignedIn: Boolean): Boolean =
        chatSignedIn || anyConfiguredCustomChannel() != null

    fun activeSummary(chatSignedIn: Boolean): String = when {
        isSkydiveActive() && chatSignedIn -> "ChatGPT · Skydive"
        else -> effectiveCustomChannel()?.displaySummary()
            ?: if (chatSignedIn) "ChatGPT · Skydive" else "未配置模型"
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
