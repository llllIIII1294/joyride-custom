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
}
