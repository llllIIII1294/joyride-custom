package inc.`fun`.joyride.skydive

import inc.`fun`.joyride.ApiFormat
import inc.`fun`.joyride.OfficialProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LlmAgentClientTest {
    @Test fun streamingParserEmitsEachActionImmediatelyAcrossSplitChunks() {
        val parser = StreamingActionParser()
        assertTrue(parser.feed("{\"op\":\"tap\",\"el\":3,\"say\":\"点").isEmpty())

        val first = parser.feed("击搜索\"}\n{\"op\":\"type\",\"text\":\"hello {world}\"")
        assertEquals(1, first.size)
        assertEquals("tap", first[0].op)
        assertEquals(3, first[0].element)
        assertEquals("点击搜索", first[0].say)

        val second = parser.feed(",\"submit\":true,\"say\":\"输入\"}\n")
        assertEquals(1, second.size)
        assertEquals("type", second[0].op)
        assertEquals("hello {world}", second[0].text)
        assertTrue(second[0].submit)
    }

    @Test fun normalizesCommonActionAliasesAndNestedActionsFallback() {
        val actions = StreamingActionParser.parseAll(
            """
            {"action":"open_app","package_name":"设置","status":"打开设置"}
            {"action":"click","index":7,"message":"点蓝牙"}
            {"action":"scroll","direction":"up"}
            {"action":"finish","message":"已完成"}
            """.trimIndent()
        )
        assertEquals(listOf("open", "tap", "swipe", "done"), actions.map { it.op })
        assertEquals("设置", actions[0].app)
        assertEquals(7, actions[1].element)
        assertEquals("up", actions[2].direction)
        assertTrue(actions[3].isTerminal())

        val nested = LlmAgentClient.extractNestedActions(
            """{"actions":[{"op":"tap","x":100,"y":200},{"op":"done","say":"好了"}]}"""
        )
        assertEquals(2, nested.size)
        assertEquals(100, nested[0].x)
        assertEquals("done", nested[1].op)
    }

    @Test fun buildsTextOnlyAndMultimodalPayloadsForOpenAiAndAnthropic() {
        val deepseek = OfficialProvider.DEEPSEEK.defaultChannel().copy(apiKey = "sk-ds")
        val dsBody = LlmAgentClient.buildRequestPayload(deepseek, "sys", "usr", screenshotBase64 = null, stream = true)
        assertEquals("deepseek-chat", dsBody.getString("model"))
        assertTrue(dsBody.getBoolean("stream"))
        assertEquals("usr", dsBody.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertEquals(0.1, dsBody.getDouble("temperature"), 0.001)

        val reasoner = deepseek.copy(model = "deepseek-reasoner")
        val rBody = LlmAgentClient.buildRequestPayload(reasoner, "sys", "usr", screenshotBase64 = null, stream = true)
        assertFalse(rBody.has("temperature"))
        assertEquals(2048, rBody.getInt("max_completion_tokens"))

        val gpt = OfficialProvider.OPENAI.defaultChannel().copy(apiKey = "sk-gpt")
        val gptBody = LlmAgentClient.buildRequestPayload(gpt, "sys", "usr", screenshotBase64 = "QUJD", stream = true)
        val gptContent = gptBody.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals(2, gptContent.length())
        assertEquals("data:image/jpeg;base64,QUJD", gptContent.getJSONObject(1).getJSONObject("image_url").getString("url"))

        val claude = OfficialProvider.CLAUDE.defaultChannel().copy(apiKey = "sk-ant")
        val claudeBody = LlmAgentClient.buildRequestPayload(claude, "sys", "usr", screenshotBase64 = "QUJD", stream = true)
        assertEquals("sys", claudeBody.getString("system"))
        val claudeContent = claudeBody.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("image", claudeContent.getJSONObject(0).getString("type"))
        assertEquals("QUJD", claudeContent.getJSONObject(0).getJSONObject("source").getString("data"))
    }

    @Test fun extractsSseAndNonStreamingTextForBothFormats() {
        val openAiSse = """{"choices":[{"delta":{"content":"{\"op\":\"back\"}"}}]}"""
        assertEquals("""{"op":"back"}""", LlmAgentClient.extractSseDelta(ApiFormat.OPENAI, openAiSse))

        val anthropicSse = """{"type":"content_block_delta","delta":{"type":"text_delta","text":"{\"op\":\"home\"}"}}"""
        assertEquals("""{"op":"home"}""", LlmAgentClient.extractSseDelta(ApiFormat.ANTHROPIC, anthropicSse))

        val openAiJson = JSONObject().put(
            "choices",
            JSONArray().put(JSONObject().put("message", JSONObject().put("content", "OK")))
        ).toString()
        assertEquals("OK", LlmAgentClient.extractNonStreamingText(ApiFormat.OPENAI, openAiJson))

        val anthropicJson = JSONObject().put(
            "content",
            JSONArray().put(JSONObject().put("type", "text").put("text", "OK"))
        ).toString()
        assertEquals("OK", LlmAgentClient.extractNonStreamingText(ApiFormat.ANTHROPIC, anthropicJson))
    }

    @Test fun screenTreeRedactsSensitivePasswordFields() {
        val tree = ScreenTree(
            packageName = "com.example.bank",
            screenWidth = 1080,
            screenHeight = 2400,
            keyboardVisible = true,
            elements = listOf(
                ScreenElement(1, "EditText", "secret123", "密码框", "pwd", 100, 500, 900, 620, true, true, false, null, true, sensitive = true),
                ScreenElement(2, "Button", "登录", "", "login_btn", 100, 700, 900, 820, true, false, false, null, false, sensitive = false),
            ),
        )
        val prompt = tree.toPromptText()
        assertFalse(prompt.contains("secret123"))
        assertTrue(prompt.contains("[PASSWORD]"))
        assertTrue(prompt.contains("sensitive"))
        assertTrue(prompt.contains("[2] Button \"登录\" id=login_btn click (500,760)"))
    }

    @Test fun parsesModelListsFromOpenAiAnthropicAndGeminiShapes() {
        val openAi = """{"data":[{"id":"deepseek-reasoner"},{"id":"deepseek-chat"},{"id":"deepseek-chat"}]}"""
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), LlmAgentClient.parseModelIds(openAi))

        val gemini = """{"models":[{"name":"models/gemini-2.5-pro"},{"name":"models/gemini-live-1","supportedGenerationMethods":["bidiGenerateContent"]},{"name":"models/gemini-2.5-flash"}]}"""
        assertEquals(
            listOf("gemini-live-1", "gemini-2.5-flash", "gemini-2.5-pro"),
            LlmAgentClient.parseModelIds(gemini, ApiFormat.GEMINI_LIVE)
        )

        val oaiLive = """{"data":[{"id":"gpt-4o"},{"id":"gpt-live-1.2"},{"id":"gpt-realtime-2.1"}]}"""
        assertEquals(
            listOf("gpt-live-1.2", "gpt-realtime-2.1", "gpt-4o"),
            LlmAgentClient.parseModelIds(oaiLive, ApiFormat.OPENAI_LIVE)
        )

        val qwenLive = """{"data":[{"id":"qwen-plus"},{"id":"qwen3.8-omni-flash-realtime"}]}"""
        assertEquals(
            listOf("qwen3.8-omni-flash-realtime", "qwen-plus"),
            LlmAgentClient.parseModelIds(qwenLive, ApiFormat.QWEN_LIVE)
        )

        val bareArray = """[{"id":"m-b"},{"id":"m-a"}]"""
        assertEquals(listOf("m-a", "m-b"), LlmAgentClient.parseModelIds(bareArray))

        assertTrue(LlmAgentClient.parseModelIds("{}").isEmpty())
    }

    @Test fun fetchModelsWorksEndToEndAndFallsBackOn404() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        try {
            var seenAuth = ""
            server.createContext("/api/coding/v3/models") { ex ->
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            server.createContext("/api/v3/models") { ex ->
                seenAuth = ex.requestHeaders.getFirst("Authorization").orEmpty()
                val bytes = """{"data":[{"id":"doubao-seed-2.0-lite"},{"id":"ark-code-latest"}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            var seenGoogKey = ""
            server.createContext("/v1beta/models") { ex ->
                seenGoogKey = ex.requestHeaders.getFirst("x-goog-api-key").orEmpty()
                val bytes = """{"models":[{"name":"models/gemini-2.5-flash"},{"name":"models/gemini-4-live","supportedGenerationMethods":["bidiGenerateContent"]}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.start()
            val port = server.address.port

            val codingCh = OfficialProvider.DOUBAO.defaultChannel().copy(
                baseUrl = "http://127.0.0.1:$port/api/coding/v3",
                apiKey = "ark-secret",
            )
            val res = LlmAgentClient(codingCh).use { it.fetchModels() }
            assertTrue(res is ModelListResult.Success)
            assertEquals("Bearer ark-secret", seenAuth)
            assertEquals(listOf("ark-code-latest", "doubao-seed-2.0-lite"), (res as ModelListResult.Success).models)

            val gemLiveCh = OfficialProvider.GEMINI_LIVE.defaultChannel().copy(
                baseUrl = "ws://127.0.0.1:$port/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
                apiKey = "AIza-local",
            )
            val gemRes = LlmAgentClient(gemLiveCh).use { it.fetchModels() }
            assertTrue(gemRes is ModelListResult.Success)
            assertEquals("AIza-local", seenGoogKey)
            assertEquals(listOf("gemini-4-live", "gemini-2.5-flash"), (gemRes as ModelListResult.Success).models)
        } finally {
            server.stop(0)
        }
    }
}

