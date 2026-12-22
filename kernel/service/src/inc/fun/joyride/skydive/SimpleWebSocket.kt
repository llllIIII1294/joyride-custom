package inc.`fun`.joyride.skydive

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal class WebSocketHttpException(val statusCode: Int, message: String) : IOException(message)

/**
 * Lightweight zero-dependency RFC 6455 WebSocket client supporting wss:// (TLS + SNI)
 * and ws:// endpoints, custom request headers, masked client frames, fragmented messages,
 * and automatic PING/PONG replies.
 */
internal class SimpleWebSocket(
    private val url: String,
    private val headers: Map<String, String> = emptyMap(),
    private val connectTimeoutMs: Int = 12_000,
    private val readTimeoutMs: Int = 0,
    private val onOpen: () -> Unit = {},
    private val onMessage: (String) -> Unit,
    private val onClose: (Int, String) -> Unit = { _, _ -> },
    private val onError: (Throwable) -> Unit = {},
) : AutoCloseable {
    private val random = SecureRandom()
    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var readerThread: Thread? = null

    val isOpen: Boolean get() = !closed.get() && socket?.isClosed == false

    fun connectBlocking() {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase().orEmpty()
        require(scheme == "wss" || scheme == "ws") { "Unsupported WebSocket scheme: $scheme" }
        val host = uri.host ?: throw IOException("Missing host in WebSocket URL")
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "wss" -> 443
            else -> 80
        }
        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
        val target = if (uri.rawQuery.isNullOrEmpty()) rawPath else "$rawPath?${uri.rawQuery}"

        val tcp = Socket()
        tcp.connect(InetSocketAddress(host, port), connectTimeoutMs)
        val sock: Socket = if (scheme == "wss") {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = sslFactory.createSocket(tcp, host, port, true) as SSLSocket
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            if (!isIpLiteral(host)) {
                runCatching { params.serverNames = listOf(SNIHostName(host)) }
            }
            ssl.sslParameters = params
            ssl.soTimeout = connectTimeoutMs
            ssl.startHandshake()
            ssl
        } else {
            tcp
        }
        sock.soTimeout = connectTimeoutMs
        sock.tcpNoDelay = true
        socket = sock

        val keyBytes = ByteArray(16).also { random.nextBytes(it) }
        val wsKey = encodeBase64(keyBytes)
        val hostHeader = if ((scheme == "wss" && port == 443) || (scheme == "ws" && port == 80)) {
            host
        } else {
            "$host:$port"
        }

        val req = StringBuilder()
            .append("GET ").append(target).append(" HTTP/1.1\r\n")
            .append("Host: ").append(hostHeader).append("\r\n")
            .append("Upgrade: websocket\r\n")
            .append("Connection: Upgrade\r\n")
            .append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            .append("Sec-WebSocket-Version: 13\r\n")
        for ((k, v) in headers) {
            if (k.isNotBlank()) req.append(k).append(": ").append(v).append("\r\n")
        }
        req.append("\r\n")

        val output = sock.getOutputStream()
        out = output
        output.write(req.toString().toByteArray(Charsets.UTF_8))
        output.flush()

        val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
        val statusLine = readAsciiLine(input) ?: throw EOFException("Server closed during handshake")
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw IOException("Malformed HTTP status line: $statusLine")

        val respHeaders = LinkedHashMap<String, String>()
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                respHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }

        if (statusCode != 101) {
            val snippet = readErrorSnippet(input, respHeaders["content-length"]?.toIntOrNull())
            runCatching { sock.close() }
            val msg = if (snippet.isNotBlank()) "HTTP $statusCode: $snippet" else "HTTP $statusCode ($statusLine)"
            throw WebSocketHttpException(statusCode, msg)
        }

        val expectedAccept = computeAcceptKey(wsKey)
        val actualAccept = respHeaders["sec-websocket-accept"].orEmpty()
        if (actualAccept != expectedAccept) {
            runCatching { sock.close() }
            throw IOException("Invalid Sec-WebSocket-Accept header")
        }

        sock.soTimeout = readTimeoutMs
        onOpen()

        val t = Thread({ readLoop(input) }, "Joyride-WS-Reader").apply {
            isDaemon = true
            start()
        }
        readerThread = t
    }

    fun sendText(text: String): Boolean {
        if (closed.get()) return false
        return runCatching {
            writeFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
            true
        }.getOrElse { err ->
            if (!closed.get()) onError(err)
            false
        }
    }

    fun closeGracefully(code: Int = 1000, reason: String = "") {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            val reasonBytes = reason.toByteArray(Charsets.UTF_8).take(120).toByteArray()
            val payload = ByteArray(2 + reasonBytes.size)
            payload[0] = ((code ushr 8) and 0xFF).toByte()
            payload[1] = (code and 0xFF).toByte()
            System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
            writeFrame(OPCODE_CLOSE, payload)
        }
        runCatching { socket?.close() }
    }

    override fun close() {
        closeGracefully(1000, "closed")
    }

    private fun readLoop(input: InputStream) {
        val fragment = ByteArrayOutputStream()
        var fragmented = false
        try {
            while (!closed.get()) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break

                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    val h = readByteStrict(input)
                    val l = readByteStrict(input)
                    len = ((h shl 8) or l).toLong()
                } else if (len == 127L) {
                    len = 0L
                    for (i in 0 until 8) {
                        len = (len shl 8) or readByteStrict(input).toLong()
                    }
                }
                if (len < 0L || len > MAX_FRAME_BYTES) {
                    throw IOException("WebSocket frame too large: $len bytes")
                }

                val maskKey = if (masked) readExact(input, 4) else null
                val payload = readExact(input, len.toInt())
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }

                when (opcode) {
                    OPCODE_PING -> runCatching { writeFrame(OPCODE_PONG, payload) }
                    OPCODE_PONG -> Unit
                    OPCODE_CLOSE -> {
                        val closeCode = if (payload.size >= 2) {
                            ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                        } else 1005
                        val closeReason = if (payload.size > 2) {
                            String(payload, 2, payload.size - 2, Charsets.UTF_8)
                        } else ""
                        if (closed.compareAndSet(false, true)) {
                            runCatching { writeFrame(OPCODE_CLOSE, payload.copyOf(minOf(payload.size, 2))) }
                            runCatching { socket?.close() }
                            onClose(closeCode, closeReason)
                        }
                        return
                    }
                    OPCODE_TEXT, OPCODE_BINARY -> {
                        if (fin && !fragmented) {
                            onMessage(String(payload, Charsets.UTF_8))
                        } else {
                            fragment.reset()
                            fragment.write(payload)
                            fragmented = !fin
                            if (fin) {
                                onMessage(String(fragment.toByteArray(), Charsets.UTF_8))
                                fragment.reset()
                            }
                        }
                    }
                    OPCODE_CONT -> {
                        if (fragmented) {
                            if (fragment.size() + payload.size > MAX_FRAME_BYTES) {
                                throw IOException("Fragmented WebSocket message exceeded limit")
                            }
                            fragment.write(payload)
                            if (fin) {
                                fragmented = false
                                onMessage(String(fragment.toByteArray(), Charsets.UTF_8))
                                fragment.reset()
                            }
                        }
                    }
                }
            }
            if (closed.compareAndSet(false, true)) {
                runCatching { socket?.close() }
                onClose(1006, "EOF")
            }
        } catch (t: Throwable) {
            if (closed.compareAndSet(false, true)) {
                runCatching { socket?.close() }
                onError(t)
                onClose(1006, t.message.orEmpty())
            }
        }
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        val output = out ?: throw IOException("WebSocket not connected")
        val mask = ByteArray(4).also { random.nextBytes(it) }
        val header = ByteArrayOutputStream(14)
        header.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len < 126 -> header.write(0x80 or len)
            len <= 0xFFFF -> {
                header.write(0x80 or 126)
                header.write((len ushr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                val len64 = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header.write(((len64 ushr shift) and 0xFFL).toInt())
                }
            }
        }
        header.write(mask)
        val maskedPayload = ByteArray(len)
        for (i in 0 until len) {
            maskedPayload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        synchronized(writeLock) {
            output.write(header.toByteArray())
            if (maskedPayload.isNotEmpty()) output.write(maskedPayload)
            output.flush()
        }
    }

    private fun readByteStrict(input: InputStream): Int {
        val v = input.read()
        if (v < 0) throw EOFException("Unexpected EOF in WebSocket frame")
        return v
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) throw EOFException("Unexpected EOF reading $count bytes")
            off += n
        }
        return buf
    }

    private fun readAsciiLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (sawAny) out.toString("ISO-8859-1") else null
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            if (out.size() > 8192) throw IOException("HTTP header line too long")
        }
        return out.toString("ISO-8859-1")
    }

    private fun readErrorSnippet(input: InputStream, contentLength: Int?): String {
        val limit = (contentLength ?: 512).coerceIn(0, 512)
        if (limit == 0) return ""
        return runCatching {
            val buf = ByteArray(limit)
            val n = input.read(buf)
            if (n > 0) String(buf, 0, n, Charsets.UTF_8).replace(Regex("\\s+"), " ").trim().take(240)
            else ""
        }.getOrDefault("")
    }

    companion object {
        private const val OPCODE_CONT = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        internal fun computeAcceptKey(key: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(Charsets.US_ASCII))
            return encodeBase64(sha1)
        }

        private fun encodeBase64(bytes: ByteArray): String =
            runCatching { Base64.encodeToString(bytes, Base64.NO_WRAP) }
                .getOrElse { java.util.Base64.getEncoder().encodeToString(bytes) }

        private fun isIpLiteral(host: String): Boolean =
            host.contains(':') || host.all { it.isDigit() || it == '.' }
    }
}
