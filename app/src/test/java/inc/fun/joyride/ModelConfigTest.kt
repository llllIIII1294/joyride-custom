package inc.`fun`.joyride

import org.junit.Assert.*
import org.junit.Test

class ModelConfigTest {
    @Test fun normalizesOpenAiAndAnthropicEndpoints() {
        val dsBare = OfficialProvider.DEEPSEEK.defaultChannel().copy(baseUrl = "https://api.deepseek.com", apiKey = "sk-1")
        assertEquals("https://api.deepseek.com/v1/chat/completions", dsBare.endpointUrl())

        val dsV1 = OfficialProvider.DEEPSEEK.defaultChannel().copy(baseUrl = "https://api.deepseek.com/v1/", apiKey = "sk-1")
        assertEquals("https://api.deepseek.com/v1/chat/completions", dsV1.endpointUrl())

        val dsFull = OfficialProvider.DEEPSEEK.defaultChannel()
            .copy(baseUrl = "https://proxy.example.com/custom/chat/completions", apiKey = "sk-1")
        assertEquals("https://proxy.example.com/custom/chat/completions", dsFull.endpointUrl())

        val gemini = OfficialProvider.GEMINI.defaultChannel().copy(apiKey = "AIza-1")
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            gemini.endpointUrl()
        )

        val claudeBare = OfficialProvider.CLAUDE.defaultChannel().copy(baseUrl = "https://api.anthropic.com", apiKey = "sk-ant")
        assertEquals("https://api.anthropic.com/v1/messages", claudeBare.endpointUrl())

        val claudeV1 = OfficialProvider.CLAUDE.defaultChannel().copy(baseUrl = "https://api.anthropic.com/v1", apiKey = "sk-ant")
        assertEquals("https://api.anthropic.com/v1/messages", claudeV1.endpointUrl())
    }

    @Test fun allowsBlankApiKeyOnlyForLocalOrLanEndpoints() {
        val localOllama = ModelChannel.newCustom(
            name = "Ollama",
            baseUrl = "http://127.0.0.1:11434/v1",
            apiKey = "",
            model = "qwen2.5vl:7b",
        )
        assertTrue(localOllama.isLocalHost())
        assertNull(localOllama.validate())

        val lanProxy = ModelChannel.newCustom(
            name = "LAN",
            baseUrl = "http://192.168.1.20:8080/v1",
            apiKey = "",
            model = "deepseek-chat",
        )
        assertTrue(lanProxy.isLocalHost())
        assertNull(lanProxy.validate())

        val cloudMissingKey = OfficialProvider.DEEPSEEK.defaultChannel().copy(apiKey = "")
        assertFalse(cloudMissingKey.isLocalHost())
        assertNotNull(cloudMissingKey.validate())
    }

    @Test fun detectsReasoningModelsAccurately() {
        assertTrue(OfficialProvider.DEEPSEEK.defaultChannel().copy(model = "deepseek-reasoner").isReasoningModel())
        assertTrue(OfficialProvider.DEEPSEEK.defaultChannel().copy(model = "deepseek-r1-0528").isReasoningModel())
        assertTrue(OfficialProvider.OPENAI.defaultChannel().copy(model = "o4-mini").isReasoningModel())
        assertFalse(OfficialProvider.DEEPSEEK.defaultChannel().copy(model = "deepseek-chat").isReasoningModel())
        assertFalse(OfficialProvider.OPENAI.defaultChannel().copy(model = "gpt-4o").isReasoningModel())
        assertFalse(OfficialProvider.GEMINI.defaultChannel().copy(model = "gemini-2.5-flash").isReasoningModel())
    }

    @Test fun hubStatePersistsMultipleChannelsAndSwitchesCleanly() {
        var hub = ModelHubState()
        assertFalse(hub.hasAnyReadyEngine(chatSignedIn = false))
        assertTrue(hub.hasAnyReadyEngine(chatSignedIn = true))
        assertEquals(EngineMode.SKYDIVE, hub.activeMode(chatSignedIn = true))

        val ds = OfficialProvider.DEEPSEEK.defaultChannel().copy(apiKey = "sk-ds")
        hub = hub.upsert(ds, activate = true)
        assertEquals(EngineMode.CUSTOM, hub.activeMode(chatSignedIn = true))
        assertEquals("official_deepseek", hub.effectiveCustomChannel()?.id)

        val custom = ModelChannel.newCustom(
            name = "WorkBuddy",
            baseUrl = "https://wb.example.com/v1",
            apiKey = "sk-wb",
            model = "claude-sonnet-4-5",
            apiFormat = ApiFormat.ANTHROPIC,
            sendScreenshot = true,
        )
        hub = hub.upsert(custom, activate = true)
        assertEquals(1, hub.customChannels().size)
        assertEquals("WorkBuddy", hub.effectiveCustomChannel()?.name)

        // Round-trip through JSON
        val restored = ModelHubState.fromJson(hub.toJson())
        assertEquals(OfficialProvider.entries.size, restored.officialChannels().size)
        assertEquals(1, restored.customChannels().size)
        assertEquals("WorkBuddy", restored.effectiveCustomChannel()?.name)
        assertEquals(ApiFormat.ANTHROPIC, restored.effectiveCustomChannel()?.apiFormat)

        // Switch to ChatGPT Skydive and back
        val skydiveActive = restored.activate(ModelHubState.SKYDIVE_CHANNEL_ID)
        assertEquals(EngineMode.SKYDIVE, skydiveActive.activeMode(chatSignedIn = true))
        assertEquals(EngineMode.CUSTOM, skydiveActive.activeMode(chatSignedIn = false))

        // Removing custom channel falls back cleanly to configured official DeepSeek
        val afterRemove = restored.removeCustom(custom.id)
        assertEquals(0, afterRemove.customChannels().size)
        assertEquals(OfficialProvider.DEEPSEEK.channelId, afterRemove.effectiveCustomChannel()?.id)
    }

    @Test fun derivesModelsUrlForAllProviderFormats() {
        val dsBare = OfficialProvider.DEEPSEEK.defaultChannel().copy(baseUrl = "https://api.deepseek.com")
        assertEquals("https://api.deepseek.com/v1/models", dsBare.modelsUrl())

        val dsV1 = OfficialProvider.DEEPSEEK.defaultChannel().copy(baseUrl = "https://api.deepseek.com/v1/")
        assertEquals("https://api.deepseek.com/v1/models", dsV1.modelsUrl())

        val dsFull = OfficialProvider.DEEPSEEK.defaultChannel()
            .copy(baseUrl = "https://proxy.example.com/openai/v1/chat/completions")
        assertEquals("https://proxy.example.com/openai/v1/models", dsFull.modelsUrl())

        val claudeFull = OfficialProvider.CLAUDE.defaultChannel()
            .copy(baseUrl = "https://api.anthropic.com/v1/messages")
        assertEquals("https://api.anthropic.com/v1/models", claudeFull.modelsUrl())
    }

    @Test fun taskRunRecordRoundTripsAndCapsHistorySize() {
        val sample = TaskRunRecord(
            id = 1001L,
            timestampMs = 1700000000000L,
            task = "打开设置关闭蓝牙",
            modelSummary = "DeepSeek · deepseek-chat (控件树)",
            status = TaskRunStatus.COMPLETED,
            finalMessage = "已关闭蓝牙",
            durationMs = 2400L,
            steps = listOf("#1 [launcher] open(设置) => opened(设置)", "#2 [done] 已关闭蓝牙"),
        )
        val restored = TaskRunRecord.fromJson(sample.toJson())
        assertEquals(sample, restored)
        assertTrue(restored.formatFullLog().contains("打开设置关闭蓝牙"))
        assertTrue(restored.formatFullLog().contains("#1 [launcher]"))

        var list = emptyList<TaskRunRecord>()
        for (i in 1..25) {
            list = TaskRunRecord.appendToList(list, sample.copy(id = i.toLong(), task = "task-$i"))
        }
        assertEquals(TaskRunRecord.MAX_RECORDS, list.size)
        assertEquals("task-25", list.first().task)
    }

    @Test fun doubaoWorkBuddyAndOpenRouterEndpointsAndPkceWork() {
        val doubao = OfficialProvider.DOUBAO.defaultChannel().copy(apiKey = "ark-key")
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/chat/completions", doubao.endpointUrl())
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/models", doubao.modelsUrl())

        val doubaoCoding = doubao.copy(baseUrl = OfficialProvider.DOUBAO.endpointPresets[1].baseUrl)
        assertEquals("https://ark.cn-beijing.volces.com/api/coding/v3/chat/completions", doubaoCoding.endpointUrl())

        val tokenHub = OfficialProvider.WORKBUDDY_TOKENHUB.defaultChannel().copy(apiKey = "th-key")
        assertEquals("https://tokenhub.tencentmaas.com/v1/chat/completions", tokenHub.endpointUrl())
        assertEquals("https://tokenhub.tencentmaas.com/v1/models", tokenHub.modelsUrl())

        // RFC 7636 known test vector: SHA-256("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            OpenRouterLogin.sha256Base64Url("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        )
        val authUrl = OpenRouterLogin.buildAuthorizeUrl("http://127.0.0.1:43210/callback", "chal123", "st456")
        assertTrue(authUrl.startsWith("https://openrouter.ai/auth?"))
        assertTrue(authUrl.contains("code_challenge=chal123"))
        assertTrue(authUrl.contains("code_challenge_method=S256"))
        assertTrue(authUrl.contains("state=st456"))
    }

    @Test fun liveVideoProtocolsCategoriesAndModelsDiscoveryWork() {
        val hub = ModelHubState()
        val liveChannels = hub.officialChannelsIn(ProviderCategory.REALTIME_STREAM)
        assertEquals(
            listOf("official_gemini_live", "official_openai_live", "official_qwen_live"),
            liveChannels.map { it.id }
        )
        assertTrue(hub.officialChannelsIn(ProviderCategory.MULTIMODAL_VISION).any { it.id == "official_doubao" })
        assertTrue(hub.officialChannelsIn(ProviderCategory.FAST_TEXT_PLAN).any { it.id == "official_deepseek" })

        // Gemini Live WS + REST /models discovery
        val gemLive = OfficialProvider.GEMINI_LIVE.defaultChannel().copy(apiKey = "AIzaTest")
        assertNull(gemLive.validate())
        assertTrue(gemLive.isLiveStream())
        assertFalse(gemLive.apiFormat.needsScreenProjection())
        assertTrue(gemLive.liveWebSocketUrl(true).startsWith("wss://generativelanguage.googleapis.com/ws/"))
        assertTrue(gemLive.liveWebSocketUrl(true).contains("key=AIzaTest"))
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200", gemLive.modelsUrl())

        // OpenAI GPT-Live WebRTC + backend model persistence
        val oaiLive = OfficialProvider.OPENAI_LIVE.defaultChannel().copy(apiKey = "sk-live", backendModel = "gpt-6-luna")
        assertNull(oaiLive.validate())
        assertTrue(oaiLive.apiFormat.needsScreenProjection())
        assertEquals("https://api.openai.com/v1/live/sessions", oaiLive.liveSessionsUrl())
        assertEquals("https://api.openai.com/v1/models", oaiLive.modelsUrl())
        assertEquals("gpt-6-luna", ModelChannel.fromJson(oaiLive.toJson()).effectiveBackendModel())

        // Qwen Omni Live WS + WorkspaceId validation + REST /models discovery
        val qwenLive = OfficialProvider.QWEN_LIVE.defaultChannel().copy(apiKey = "sk-dash")
        assertNull(qwenLive.validate())
        assertEquals(
            "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3.5-omni-plus-realtime",
            qwenLive.liveWebSocketUrl(false)
        )
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/models", qwenLive.modelsUrl())

        val qwenPlaceholder = qwenLive.copy(baseUrl = OfficialProvider.QWEN_LIVE.endpointPresets[1].baseUrl)
        assertNotNull(qwenPlaceholder.validate())
        assertTrue(qwenPlaceholder.validate()!!.contains("{WorkspaceId}"))

        // Doubao Coding Plan fallback models URL
        val doubaoCoding = OfficialProvider.DOUBAO.defaultChannel()
            .copy(baseUrl = "https://ark.cn-beijing.volces.com/api/coding/v3", apiKey = "ark-key")
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/models", doubaoCoding.fallbackModelsUrl())

        // Active mode resolves to LIVE_STREAM when a live channel is active
        val activeLiveHub = hub.upsert(gemLive, activate = true)
        assertEquals(EngineMode.LIVE_STREAM, activeLiveHub.activeMode(chatSignedIn = true))
    }
}

