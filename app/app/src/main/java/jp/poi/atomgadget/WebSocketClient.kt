package jp.poi.atomgadget

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal RFC 6455 WebSocket client over a TLS socket (W1). Android 9
 * has no standard WebSocket client and the hand-built APK takes no
 * dependencies. Binary messages only (the Noise session), client
 * masking, fragmentation reassembly, ping->pong, close handshake.
 * Blocking IO: the caller owns the thread.
 *
 * java.util.Base64 (Android API 26+, minSdk is 28) keeps this file
 * JVM-testable; frame encode/decode is covered by test-noise.sh.
 */
class WebSocketException(message: String, val httpStatus: Int = -1) : IOException(message)

class WebSocketClient internal constructor(
    private val socket: Socket,
    private val input: BufferedInputStream,
    private val output: OutputStream
) {
    private val random = SecureRandom()
    private val writeLock = Object()
    @Volatile private var closed = false

    // PONG watchdog (0.10.1, review #6): a ping is outstanding from
    // sendPing() until any frame arrives. receiveBinary() turns an
    // idle timeout into a disconnect when the outstanding ping is
    // older than PONG_TIMEOUT_MS, so a half-open connection (NAT /
    // AP silent drop, no TCP RST) reconnects instead of sitting
    // "up" forever. PONG_TIMEOUT_MS must stay below the socket
    // read timeout (20 s in WifiSession): the first idle timeout
    // after a ping is what enforces it. clockMs is test-injectable.
    @Volatile private var pingSentAtMs = -1L
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    /** Send one binary message. */
    fun sendBinary(data: ByteArray) {
        writeFrame(OP_BINARY, data)
    }

    fun sendPing() {
        writeFrame(OP_PING, ByteArray(0))
        pingSentAtMs = clockMs()
    }

    /**
     * Block for the next complete binary message. Pings are answered
     * inline. Throws WebSocketException/IOException on close or error.
     * A SocketTimeoutException escapes only for a clean idle timeout
     * at a frame boundary with no fragment assembly in flight (the
     * caller pings and retries); a timeout mid-frame or
     * mid-fragment is a WebSocketException disconnect, because the
     * stream position is no longer a frame boundary (review #6).
     */
    fun receiveBinary(): ByteArray {
        var assembled: ByteArrayOutputStream? = null
        while (true) {
            val frame = try {
                readFrame(input)
            } catch (e: SocketTimeoutException) {
                if (assembled != null) {
                    throw WebSocketException(
                        "websocket timeout mid-fragment; disconnecting"
                    )
                }
                val pingAt = pingSentAtMs
                if (pingAt >= 0 && clockMs() - pingAt > PONG_TIMEOUT_MS) {
                    throw WebSocketException(
                        "websocket pong timeout (${clockMs() - pingAt}ms); disconnecting"
                    )
                }
                throw e
            }
            // Any frame proves the peer is alive (PONG included).
            pingSentAtMs = -1L
            when (frame.opcode) {
                OP_BINARY, OP_TEXT -> {
                    if (frame.fin) {
                        if (assembled != null) throw WebSocketException("unexpected new message mid-fragment")
                        return frame.payload
                    }
                    assembled = ByteArrayOutputStream().also { it.write(frame.payload) }
                }
                OP_CONTINUATION -> {
                    val buf = assembled ?: throw WebSocketException("continuation without start")
                    buf.write(frame.payload)
                    if (buf.size() > MAX_MESSAGE_BYTES) throw WebSocketException("message too large")
                    if (frame.fin) return buf.toByteArray()
                }
                OP_PING -> writeFrame(OP_PONG, frame.payload)
                OP_PONG -> { /* keepalive reply */ }
                OP_CLOSE -> {
                    try { writeFrame(OP_CLOSE, frame.payload) } catch (_: Exception) {}
                    close()
                    throw WebSocketException("peer closed websocket")
                }
                else -> throw WebSocketException("unknown opcode ${frame.opcode}")
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try { socket.close() } catch (_: Exception) {}
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4).also { random.nextBytes(it) }
        val frame = encodeClientFrame(opcode, payload, mask)
        synchronized(writeLock) {
            output.write(frame)
            output.flush()
        }
    }

    companion object {
        const val OP_CONTINUATION = 0
        const val OP_TEXT = 1
        const val OP_BINARY = 2
        const val OP_CLOSE = 8
        const val OP_PING = 9
        const val OP_PONG = 10
        private const val MAX_MESSAGE_BYTES = 1024 * 1024
        private const val MAX_FRAME_BYTES = 256 * 1024
        // See pingSentAtMs: enforced at the first idle read timeout
        // after a ping, so it must be under that timeout (20 s).
        internal const val PONG_TIMEOUT_MS = 15_000L

        data class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

        /** Client frame: FIN set, masked (RFC 6455 §5.3). */
        fun encodeClientFrame(opcode: Int, payload: ByteArray, mask: ByteArray): ByteArray {
            require(mask.size == 4)
            val out = ByteArrayOutputStream()
            out.write(0x80 or opcode)
            val len = payload.size
            when {
                len < 126 -> out.write(0x80 or len)
                len <= 0xffff -> {
                    out.write(0x80 or 126)
                    out.write(len ushr 8)
                    out.write(len)
                }
                else -> {
                    out.write(0x80 or 127)
                    for (i in 7 downTo 0) out.write((len.toLong() ushr (8 * i)).toInt())
                }
            }
            out.write(mask)
            for (i in payload.indices) {
                out.write(payload[i].toInt() xor mask[i % 4].toInt())
            }
            return out.toByteArray()
        }

        /**
         * Read one frame (server frames are unmasked; masked ones
         * are unmasked anyway). A SocketTimeoutException on the
         * very first byte propagates as-is (clean idle timeout at
         * a frame boundary); a timeout anywhere later becomes a
         * WebSocketException, since the stream is mid-frame and
         * cannot be resynchronized (review #6).
         */
        fun readFrame(input: InputStream): Frame {
            val b0 = input.read()
            if (b0 < 0) throw WebSocketException("websocket EOF")
            try {
                return readFrameRest(input, b0)
            } catch (e: SocketTimeoutException) {
                throw WebSocketException(
                    "websocket timeout mid-frame; disconnecting"
                )
            }
        }

        private fun readFrameRest(input: InputStream, b0: Int): Frame {
            val b1 = input.read()
            if (b1 < 0) throw WebSocketException("websocket EOF")
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0f
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7f).toLong()
            if (len == 126L) {
                len = ((readByte(input) shl 8) or readByte(input)).toLong()
            } else if (len == 127L) {
                len = 0
                repeat(8) { len = (len shl 8) or readByte(input).toLong() }
            }
            if (len < 0 || len > MAX_FRAME_BYTES) {
                throw WebSocketException("frame too large: $len")
            }
            val mask = if (masked) readFully(input, 4) else null
            val payload = readFully(input, len.toInt())
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            return Frame(fin, opcode, payload)
        }

        private fun readByte(input: InputStream): Int {
            val b = input.read()
            if (b < 0) throw WebSocketException("websocket EOF")
            return b
        }

        private fun readFully(input: InputStream, n: Int): ByteArray {
            val out = ByteArray(n)
            var got = 0
            while (got < n) {
                val r = input.read(out, got, n - got)
                if (r < 0) throw WebSocketException("websocket EOF")
                got += r
            }
            return out
        }

        /**
         * TLS connect + HTTP upgrade. [path] includes the query string
         * verbatim (vm_id hyphens must NOT be percent-encoded —
         * 025-REF-IOS-LINUX.md). Extra headers (Authorization) are sent
         * as given. Non-101 raises WebSocketException with httpStatus.
         */
        fun connect(
            host: String,
            port: Int = 443,
            path: String,
            headers: Map<String, String>,
            timeoutMs: Int = 20_000
        ): WebSocketClient {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val socket = factory.createSocket() as SSLSocket
            try {
                // Hostname verification is NOT on by default for a
                // raw SSLSocket (review #1): without it any CA-signed
                // cert passes, and the Noise XX initiator pins no
                // server static key, so TLS + the per-VM bearer are
                // the identity. Ask JSSE for HTTPS endpoint
                // identification (with SNI) and still verify
                // explicitly after the handshake.
                socket.sslParameters = socket.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    if (host.firstOrNull()?.isDigit() != true) {
                        serverNames = listOf(SNIHostName(host))
                    }
                }
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                socket.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier()
                        .verify(host, socket.session)
                ) {
                    throw WebSocketException("TLS hostname verification failed")
                }
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                val random = SecureRandom()
                val keyBytes = ByteArray(16).also { random.nextBytes(it) }
                val key = Base64.getEncoder().encodeToString(keyBytes)
                val req = StringBuilder()
                req.append("GET $path HTTP/1.1\r\n")
                req.append("Host: $host\r\n")
                req.append("Upgrade: websocket\r\n")
                req.append("Connection: Upgrade\r\n")
                req.append("Sec-WebSocket-Key: $key\r\n")
                req.append("Sec-WebSocket-Version: 13\r\n")
                for ((k, v) in headers) req.append("$k: $v\r\n")
                req.append("\r\n")
                output.write(req.toString().toByteArray(Charsets.US_ASCII))
                output.flush()

                val statusLine = readHttpLine(input)
                val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
                var accept: String? = null
                while (true) {
                    val line = readHttpLine(input)
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0 && line.substring(0, idx).trim()
                            .equals("Sec-WebSocket-Accept", ignoreCase = true)
                    ) {
                        accept = line.substring(idx + 1).trim()
                    }
                }
                if (status != 101) {
                    throw WebSocketException(
                        "websocket upgrade refused: HTTP $status", status
                    )
                }
                val expected = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                            .toByteArray(Charsets.US_ASCII))
                )
                if (accept != expected) {
                    throw WebSocketException("websocket accept key mismatch")
                }
                return WebSocketClient(socket, input, output)
            } catch (e: Exception) {
                // No FD leak on connect/handshake/upgrade failure.
                try { socket.close() } catch (_: Exception) {}
                throw e
            }
        }

        private fun readHttpLine(input: InputStream): String {
            val sb = StringBuilder()
            var prev = -1
            while (true) {
                val b = input.read()
                if (b < 0) throw WebSocketException("EOF during upgrade")
                if (prev == '\r'.code && b == '\n'.code) {
                    sb.setLength(sb.length - 1)
                    return sb.toString()
                }
                sb.append(b.toChar())
                prev = b
                if (sb.length > 8192) throw WebSocketException("upgrade header too long")
            }
        }
    }
}
