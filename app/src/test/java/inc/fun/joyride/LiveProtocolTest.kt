package inc.`fun`.joyride.skydive

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LiveProtocolTest {
    @Test fun buildsAndParsesGeminiLiveMessagesAndToolCalls() {
        val setup = JSONObject(
            LiveProtocol.buildGeminiSetup("gemini-live-1", "Be helpful", PhoneToolBridge.geminiToolsJson())
        ).getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup.getString("model"))
        assertEquals("AUDIO", setup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertTrue(decls.length() >= 7)

        val videoMsg = JSONObject(LiveProtocol.buildGeminiVideoFrame("QUJD"))
        assertEquals("image/jpeg", videoMsg.getJSONObject("realtimeInput").getJSONObject("video").getString("mimeType"))

        val audioMsg = JSONObject(LiveProtocol.buildGeminiAudioChunk("AAAA"))
        assertEquals("audio/pcm;rate=16000", audioMsg.getJSONObject("realtimeInput").getJSONObject("audio").getString("mimeType"))

        val toolResp = JSONObject(
            LiveProtocol.buildGeminiToolResponse("fc-1", "tap", JSONObject().put("ok", true))
        )
        assertEquals("fc-1", toolResp.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0).getString("id"))

        val parsedSetup = LiveProtocol.parseGeminiServerMessage("""{"setupComplete":{}}""")
        assertEquals(1, parsedSetup.size)
        assertTrue(parsedSetup[0] is GeminiLiveEvent.SetupComplete)

        val parsedTool = LiveProtocol.parseGeminiServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"id_9","name":"open_app","args":{"app_name":"微信"}}]}}"""
        )
        assertEquals(1, parsedTool.size)
        val tc = parsedTool[0] as GeminiLiveEvent.ToolCalls
        assertEquals("open_app", tc.calls[0].name)
        assertEquals("微信", tc.calls[0].args.getString("app_name"))

        val parsedAudio = LiveProtocol.parseGeminiServerMessage(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQID"}}]},"outputTranscription":{"text":"正在打开"}}}"""
        )
        assertEquals(2, parsedAudio.size)
        assertEquals("AQID", (parsedAudio[0] as GeminiLiveEvent.AudioChunk).base64Pcm)
        assertEquals("正在打开", (parsedAudio[1] as GeminiLiveEvent.Transcript).text)
    }

    @Test fun buildsAndParsesQwenOmniRealtimeEvents() {
        val update = JSONObject(
            LiveProtocol.buildQwenSessionUpdate("Prompt", PhoneToolBridge.qwenToolsJson(), voice = "Tina")
        )
        assertEquals("session.update", update.getString("type"))
        val sess = update.getJSONObject("session")
        assertEquals("Tina", sess.getString("voice"))
        assertTrue(sess.getJSONArray("tools").length() >= 7)

        val imgEvt = JSONObject(LiveProtocol.buildQwenImageAppend("QUJD"))
        assertEquals("input_image_buffer.append", imgEvt.getString("type"))
        assertEquals("QUJD", imgEvt.getString("image"))

        val outEvt = JSONObject(LiveProtocol.buildQwenToolOutput("call_7", """{"ok":true}"""))
        assertEquals("conversation.item.create", outEvt.getString("type"))
        assertEquals("function_call_output", outEvt.getJSONObject("item").getString("type"))
        assertEquals("call_7", outEvt.getJSONObject("item").getString("call_id"))

        val created = LiveProtocol.parseQwenServerEvent("""{"type":"session.created","session":{"id":"sess_1"}}""")
        assertEquals("sess_1", (created as QwenLiveEvent.SessionCreated).sessionId)

        val fc = LiveProtocol.parseQwenServerEvent(
            """{"type":"response.function_call_arguments.done","call_id":"c1","name":"tap","arguments":"{\"element_id\":4}"}"""
        ) as QwenLiveEvent.FunctionCallDone
        assertEquals("c1", fc.call.id)
        assertEquals("tap", fc.call.name)
        assertEquals(4, fc.call.args.getInt("element_id"))
    }

    @Test fun buildsAndParsesOpenAiGptLiveWebRtcAndEvents() {
        val req = JSONObject(
            LiveProtocol.buildOpenAiLiveSessionRequest(
                liveModel = "gpt-live-1.2",
                backendModel = "gpt-6-luna",
                liveInstructions = "live-inst",
                backendInstructions = "back-inst",
                tools = PhoneToolBridge.openAiResponsesToolsJson(),
                sdpOffer = "v=0\r\n",
                initialTask = "打开设置",
            )
        )
        assertEquals("gpt-live-1.2", req.getJSONObject("session").getString("model"))
        val respCfg = req.getJSONObject("session").getJSONObject("delegation").getJSONObject("responses")
        assertEquals("gpt-6-luna", respCfg.getString("model"))
        assertTrue(respCfg.getJSONArray("tools").length() >= 7)
        assertEquals("webrtc", req.getJSONObject("transport").getString("type"))

        val answer = LiveProtocol.parseOpenAiLiveSessionResponse(
            """{"session":{"id":"live_abc"},"transport":{"type":"webrtc","sdp":"v=0\r\nanswer"}}"""
        )!!
        assertEquals("live_abc", answer.sessionId)
        assertTrue(answer.sdpAnswer.contains("answer"))

        val started = LiveProtocol.parseOpenAiDataChannelEvent(
            """{"type":"session.started","session":{"id":"live_abc"}}"""
        ) as OpenAiLiveEvent.SessionStarted
        assertEquals("live_abc", started.sessionId)

        val nestedCall = LiveProtocol.parseOpenAiDataChannelEvent(
            """{"type":"response.event","delegation_id":"d1","event":{"type":"response.output_item.done","item":{"type":"function_call","call_id":"call_99","name":"swipe","arguments":"{\"direction\":\"up\"}"}}}"""
        ) as OpenAiLiveEvent.FunctionCall
        assertEquals("call_99", nestedCall.call.id)
        assertEquals("swipe", nestedCall.call.name)
        assertEquals("up", nestedCall.call.args.getString("direction"))
    }

    @Test fun simpleWebSocketPerformsHandshakeMaskedSendAndFragmentedReceive() {
        val server = ServerSocket(0)
        val port = server.localPort
        val receivedFromClient = AtomicReference<String>("")
        val seenAuthHeader = AtomicReference<String>("")
        val serverDone = CountDownLatch(1)

        val serverThread = Thread {
            server.use { srv ->
                val sock = srv.accept()
                sock.use { s ->
                    val input = s.getInputStream()
                    val reader = BufferedReader(InputStreamReader(input, Charsets.ISO_8859_1))
                    var wsKey = ""
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                            wsKey = line.substringAfter(':').trim()
                        } else if (line.startsWith("Authorization:", ignoreCase = true)) {
                            seenAuthHeader.set(line.substringAfter(':').trim())
                        }
                    }
                    val accept = SimpleWebSocket.computeAcceptKey(wsKey)
                    val out = s.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n"
                            ).toByteArray(Charsets.ISO_8859_1)
                    )
                    out.flush()

                    // Send a fragmented 2-frame text message from server -> client: "hello " + "live!"
                    val part1 = "hello ".toByteArray(Charsets.UTF_8)
                    val part2 = "live!".toByteArray(Charsets.UTF_8)
                    out.write(byteArrayOf(0x01.toByte(), part1.size.toByte()) + part1) // FIN=0, TEXT
                    out.write(byteArrayOf(0x80.toByte(), part2.size.toByte()) + part2) // FIN=1, CONT
                    out.flush()

                    // Read 1 masked text frame from client
                    val b0 = input.read()
                    val b1 = input.read()
                    assertEquals(0x81, b0)
                    assertTrue((b1 and 0x80) != 0)
                    val len = b1 and 0x7F
                    val mask = ByteArray(4)
                    var r = 0
                    while (r < 4) r += input.read(mask, r, 4 - r)
                    val payload = ByteArray(len)
                    var p = 0
                    while (p < len) p += input.read(payload, p, len - p)
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                    receivedFromClient.set(String(payload, Charsets.UTF_8))
                    serverDone.countDown()
                }
            }
        }
        serverThread.start()

        val gotServerMsg = AtomicReference<String>("")
        val clientMsgLatch = CountDownLatch(1)
        val ws = SimpleWebSocket(
            url = "ws://127.0.0.1:$port/api-ws/v1/realtime?model=test",
            headers = mapOf("Authorization" to "Bearer sk-test-ws"),
            onMessage = { msg ->
                gotServerMsg.set(msg)
                clientMsgLatch.countDown()
            },
        )
        try {
            ws.connectBlocking()
            assertTrue(ws.sendText("""{"ping":1}"""))
            assertTrue("Expected fragmented server message", clientMsgLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected server to receive masked client frame", serverDone.await(5, TimeUnit.SECONDS))
            assertEquals("hello live!", gotServerMsg.get())
            assertEquals("""{"ping":1}""", receivedFromClient.get())
            assertEquals("Bearer sk-test-ws", seenAuthHeader.get())
        } finally {
            ws.close()
            serverThread.join(2000)
        }
    }
}
