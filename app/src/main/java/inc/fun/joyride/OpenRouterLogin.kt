package inc.`fun`.joyride

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.HttpsURLConnection

/**
 * Official OpenRouter OAuth PKCE sign-in flow for public mobile clients.
 * Opens the system browser to https://openrouter.ai/auth with an ephemeral localhost
 * callback port and exchanges the returned one-time code for a user-controlled API key.
 */
internal class OpenRouterLogin(context: Context) {
    private val returnMessage = context.getString(R.string.return_to_finish)
    private val declinedMessage = context.getString(R.string.login_cancelled)

    class Denied : Exception()
    class ExchangeFailed(val status: Int, val detail: String = "") : Exception()

    suspend fun login(
        openBrowser: suspend (Uri, cancel: () -> Unit) -> Boolean,
        awaitReturn: suspend () -> Unit,
    ): String {
        val state = randomToken()
        val verifier = randomToken()
        val challenge = sha256Base64Url(verifier)
        val code = receiveCode(state, challenge, openBrowser)
        awaitReturn()
        return exchangeCode(code, verifier)
    }

    private suspend fun receiveCode(
        state: String,
        challenge: String,
        openBrowser: suspend (Uri, cancel: () -> Unit) -> Boolean,
    ): String {
        ServerSocket().use { server ->
            server.reuseAddress = true
            server.bind(InetSocketAddress("127.0.0.1", 0))
            val callbackUrl = "http://127.0.0.1:${server.localPort}/callback"
            val authUri = Uri.parse(buildAuthorizeUrl(callbackUrl, challenge, state))
            val autoReturn = openBrowser(authUri, server::close)
            val until = SystemClock.elapsedRealtime() + CALLBACK_TIMEOUT_MS
            while (SystemClock.elapsedRealtime() < until) {
                val connection = try {
                    server.soTimeout = (until - SystemClock.elapsedRealtime()).coerceAtLeast(1).toInt()
                    server.accept()
                } catch (failure: SocketException) {
                    if (server.isClosed) throw Denied()
                    throw failure
                }
                connection.use client@{ socket ->
                    socket.soTimeout = 3000
                    val line = runCatching {
                        val input = socket.getInputStream().buffered()
                        buildString {
                            while (length < 16384 && SystemClock.elapsedRealtime() < until) {
                                val c = input.read()
                                if (c < 0 || c == 10) break
                                append(c.toChar())
                            }
                        }
                    }.getOrNull() ?: return@client
                    if (!line.startsWith("GET /callback?")) return@client
                    val uri = Uri.parse(line.split(" ")[1])
                    val returnedState = uri.getQueryParameter("state")
                    if (returnedState != null && returnedState != state) return@client
                    val code = uri.getQueryParameter("code")?.takeIf {
                        it.isNotBlank() && uri.getQueryParameter("error") == null
                    }
                    val body = (if (code != null) returnMessage else declinedMessage).toByteArray(StandardCharsets.UTF_8)
                    runCatching {
                        val output = socket.getOutputStream()
                        val status = if (autoReturn) "302 Found\r\nLocation: ${ChatLogin.RETURN_SCHEME}://complete" else "200 OK"
                        output.write(
                            ("HTTP/1.1 $status\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
                                "Content-Type: text/plain; charset=utf-8\r\nConnection: close\r\n" +
                                "Content-Length: ${body.size}\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                        )
                        output.write(body)
                    }
                    return code ?: throw Denied()
                }
            }
            throw SocketTimeoutException("Sign-in expired")
        }
    }

    private fun exchangeCode(code: String, verifier: String): String {
        val request = URL(EXCHANGE_URL).openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.connectTimeout = 12_000
            request.readTimeout = 15_000
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            request.setRequestProperty("User-Agent", "Joyride-Android/1")
            val body = JSONObject()
                .put("code", code)
                .put("code_verifier", verifier)
                .put("code_challenge_method", "S256")
                .toString()
                .toByteArray(StandardCharsets.UTF_8)
            request.setFixedLengthStreamingMode(body.size)
            request.outputStream.use { it.write(body) }
            val status = request.responseCode
            if (status !in 200..299) {
                val err = runCatching {
                    request.errorStream?.use { String(it.readNBytes(4096), StandardCharsets.UTF_8) }.orEmpty()
                }.getOrDefault("")
                throw ExchangeFailed(status, err.take(120))
            }
            val result = request.inputStream.use {
                JSONObject(String(it.readNBytes(65536), StandardCharsets.UTF_8))
            }
            val key = result.optString("key").trim()
            if (key.isEmpty()) throw IOException("OpenRouter 未返回有效 API Key")
            return key
        } finally {
            request.disconnect()
        }
    }

    companion object {
        private const val CALLBACK_TIMEOUT_MS = 170_000L
        const val AUTH_BASE_URL = "https://openrouter.ai/auth"
        const val EXCHANGE_URL = "https://openrouter.ai/api/v1/auth/keys"

        fun randomToken(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun sha256Base64Url(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        fun buildAuthorizeUrl(callbackUrl: String, codeChallenge: String, state: String): String {
            fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
            return "$AUTH_BASE_URL?callback_url=${enc(callbackUrl)}" +
                "&code_challenge=${enc(codeChallenge)}" +
                "&code_challenge_method=S256" +
                "&state=${enc(state)}" +
                "&key_label=Joyride-Android"
        }
    }
}
