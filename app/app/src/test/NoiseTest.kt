package jp.poi.atomgadget

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.system.exitProcess

/**
 * W1 JVM tests: X25519 RFC 7748 vectors, Noise proto/framing/WS frame
 * roundtrips, and interop against the Python reference responder
 * (app/test-noise-responder.py) when a port argument is given:
 * full XX handshake + encrypted control-stream request/response echo.
 */
private var checks = 0
private var failures = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

private fun hex(s: String): ByteArray =
    ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

private fun ByteArray.hex(): String = joinToString("") { String.format("%02x", it) }

private fun x25519Tests() {
    // RFC 7748 §5.2 vector 1 (verified against Python cryptography).
    val out1 = X25519.scalarmult(
        hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
        hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")
    )
    check(
        "rfc7748 vector1",
        out1.hex() == "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"
    )
    // RFC 7748 §6.1 Alice keypair.
    val alicePub = X25519.scalarmultBase(
        hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
    )
    check(
        "rfc7748 alice pub",
        alicePub.hex() == "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
    )
    // DH agreement + low-order rejection.
    val a = X25519.generateKeyPair()
    val b = X25519.generateKeyPair()
    check(
        "dh agreement",
        X25519.scalarmult(a.privateKey, b.publicKey)
            .contentEquals(X25519.scalarmult(b.privateKey, a.publicKey))
    )
    val lowRejected = try {
        X25519.scalarmult(a.privateKey, ByteArray(32))
        false
    } catch (e: IllegalArgumentException) {
        true
    }
    check("low-order rejected", lowRejected)
    val t0 = System.nanoTime()
    repeat(10) { X25519.generateKeyPair() }
    println("x25519 keygen avg ${(System.nanoTime() - t0) / 10_000_000} ms")
}

private fun protoTests() {
    // Framing roundtrip incl. multi-chunk.
    val big = ByteArray(200_000) { (it % 251).toByte() }
    val frames = NoiseFraming.encodeFrames(big)
    check("framing chunk count", frames.size == 4)
    val decoder = NoiseFraming.Decoder()
    var reassembled: ByteArray? = null
    for (f in frames) reassembled = decoder.decode(f) ?: reassembled
    check("framing roundtrip", reassembled != null && reassembled.contentEquals(big))

    // Envelope: request encode shape + response decode.
    val req = NoiseEnvelope.encodeServiceRequest(
        NoiseEnvelope.SERVICE_GADGET,
        NoiseEnvelope.requestFrame(1, "POST", "/api/gadget/control", endBody = false)
    )
    check("envelope nonempty", req.isNotEmpty())
    // Hand-built ServiceResponse{ServiceFrame{stream=7, response{status=200, body="ok", end=true}}}
    var resp = ProtoWire.int64Field(1, 7)
    var inner = ProtoWire.int32Field(1, 200)
    inner += ProtoWire.bytesField(3, "ok".toByteArray())
    inner += ProtoWire.boolField(4, true)
    resp += ProtoWire.bytesField(3, inner)
    val decoded = NoiseEnvelope.decodeServiceResponse(ProtoWire.bytesField(1, resp))
    check(
        "response decode",
        decoded is NoiseEnvelope.Response && decoded.streamId == 7L &&
            decoded.status == 200 && String(decoded.body) == "ok" && decoded.endBody
    )

    // WS client frame encode -> readFrame roundtrip (masked).
    val payload = "hello noise".toByteArray()
    val frame = WebSocketClient.encodeClientFrame(
        WebSocketClient.OP_BINARY, payload, byteArrayOf(1, 2, 3, 4)
    )
    val read = WebSocketClient.readFrame(ByteArrayInputStream(frame))
    check("ws frame roundtrip", read.fin && read.opcode == 2 && read.payload.contentEquals(payload))
    val bigPayload = ByteArray(70_000) { 0x5a }
    val bigFrame = WebSocketClient.encodeClientFrame(
        WebSocketClient.OP_BINARY, bigPayload, byteArrayOf(9, 9, 9, 9)
    )
    val bigRead = WebSocketClient.readFrame(ByteArrayInputStream(bigFrame))
    check("ws big frame roundtrip", bigRead.payload.contentEquals(bigPayload))

    // Review #12: response field before stream_id still decodes
    // with the real stream id (protobuf order is not guaranteed).
    var reordered = ProtoWire.bytesField(3, inner)
    reordered += ProtoWire.int64Field(1, 7)
    val decodedReordered =
        NoiseEnvelope.decodeServiceResponse(ProtoWire.bytesField(1, reordered))
    check(
        "response decode field order",
        decodedReordered is NoiseEnvelope.Response &&
            decodedReordered.streamId == 7L && decodedReordered.status == 200
    )
}

/** InputStream that serves [bytes] then times out like a socket. */
private class TimeoutAfterInputStream(private val bytes: ByteArray) : InputStream() {
    private var pos = 0
    override fun read(): Int {
        if (pos >= bytes.size) throw SocketTimeoutException("read timed out")
        return bytes[pos++].toInt() and 0xff
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= bytes.size) throw SocketTimeoutException("read timed out")
        val n = minOf(len, bytes.size - pos)
        bytes.copyInto(b, off, pos, pos + n)
        pos += n
        return n
    }
}

private fun wsTimeoutTests() {
    // Review #6: timeout at a frame boundary stays an idle
    // SocketTimeoutException; mid-frame it becomes a disconnect.
    val idle = try {
        WebSocketClient.readFrame(TimeoutAfterInputStream(ByteArray(0)))
        "none"
    } catch (e: SocketTimeoutException) {
        "idle"
    } catch (e: WebSocketException) {
        "disconnect"
    }
    check("ws idle timeout propagates", idle == "idle")
    val midFrame = try {
        // FIN+binary, len=5, then timeout inside the payload.
        WebSocketClient.readFrame(
            TimeoutAfterInputStream(byteArrayOf(0x82.toByte(), 5, 1, 2))
        )
        "none"
    } catch (e: SocketTimeoutException) {
        "idle"
    } catch (e: WebSocketException) {
        "disconnect"
    }
    check("ws mid-frame timeout disconnects", midFrame == "disconnect")

    // PONG watchdog: ping outstanding + idle timeout past the
    // deadline disconnects; within the deadline it stays idle.
    fun clientWithClock(now: LongArray): WebSocketClient {
        val c = WebSocketClient(
            Socket(),
            BufferedInputStream(TimeoutAfterInputStream(ByteArray(0))),
            ByteArrayOutputStream()
        )
        c.clockMs = { now[0] }
        return c
    }
    val now = longArrayOf(1_000_000L)
    val client = clientWithClock(now)
    client.sendPing()
    now[0] += WebSocketClient.PONG_TIMEOUT_MS + 1
    val pongDead = try {
        client.receiveBinary()
        "none"
    } catch (e: SocketTimeoutException) {
        "idle"
    } catch (e: WebSocketException) {
        "disconnect"
    }
    check("ws pong timeout disconnects", pongDead == "disconnect")
    val now2 = longArrayOf(2_000_000L)
    val client2 = clientWithClock(now2)
    client2.sendPing()
    now2[0] += 1_000
    val pongAlive = try {
        client2.receiveBinary()
        "none"
    } catch (e: SocketTimeoutException) {
        "idle"
    } catch (e: WebSocketException) {
        "disconnect"
    }
    check("ws ping within deadline stays idle", pongAlive == "idle")
}

private fun interopTest(python: String, responderScript: String, sdkLinuxSrc: String) {
    // Pipes, not TCP: the VM sandbox blocks Java loopback connections.
    val process = ProcessBuilder(python, responderScript, "--stdio")
        .redirectError(ProcessBuilder.Redirect.INHERIT)
        .apply { environment()["PYTHONPATH"] = sdkLinuxSrc }
        .start()
    val input = process.inputStream
    val output = process.outputStream
    fun sendMsg(data: ByteArray) {
        output.write(byteArrayOf(
            (data.size ushr 24).toByte(), (data.size ushr 16).toByte(),
            (data.size ushr 8).toByte(), data.size.toByte()
        ))
        output.write(data)
        output.flush()
    }
    fun recvMsg(): ByteArray {
        val header = ByteArray(4)
        var got = 0
        while (got < 4) {
            val r = input.read(header, got, 4 - got)
            check("interop header read", r > 0)
            got += r
        }
        val len = ((header[0].toInt() and 0xff) shl 24) or
            ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or (header[3].toInt() and 0xff)
        val data = ByteArray(len)
        got = 0
        while (got < len) {
            val r = input.read(data, got, len - got)
            check("interop body read", r > 0)
            got += r
        }
        return data
    }

    val initiator = NoiseXxInitiator()
    initiator.initialize()
    sendMsg(initiator.writeMessage1())
    val payload = initiator.readMessage2(recvMsg())
    check("interop msg2 payload empty", payload.isEmpty())
    sendMsg(initiator.writeMessage3())
    val (send, recv) = initiator.split()
    val transport = NoiseTransport(send, recv)
    println("interop: handshake OK")

    // Encrypted control-stream open + register-shaped body chunk; the
    // Python responder echoes a response + body chunk back.
    val control = transport.startStreamRequest(
        "POST", "/api/gadget/control", service = NoiseEnvelope.SERVICE_GADGET
    )
    for (f in control.frames) sendMsg(f)
    val registerJson = """{"type":"req","id":"test-id","method":"link.register","params":{"node_id":"gadget-test"}}"""
    val data = registerJson.toByteArray()
    val framed = ByteArray(4 + data.size)
    framed[0] = data.size.toByte()
    framed[1] = (data.size ushr 8).toByte()
    data.copyInto(framed, 4)
    for (f in transport.encryptBodyChunk(
        control.streamId, framed, service = NoiseEnvelope.SERVICE_GADGET
    )) sendMsg(f)

    var sawResponse = false
    var sawEcho = false
    repeat(2) {
        val frame = transport.decryptFrame(recvMsg()) ?: return@repeat
        when (frame) {
            is NoiseEnvelope.Response -> {
                sawResponse = frame.streamId == control.streamId && frame.status == 200
                println("interop: response status=${frame.status}")
            }
            is NoiseEnvelope.BodyChunk -> {
                val text = String(frame.data)
                sawEcho = text.contains("link.register") && text.contains("gadget-test")
                println("interop: echo body ${frame.data.size}B")
            }
            is NoiseEnvelope.Reset -> println("interop: reset ${frame.code} ${frame.reason}")
        }
    }
    check("interop response 200", sawResponse)
    check("interop echo register", sawEcho)
    output.close()
    process.waitFor()
}

fun main(args: Array<String>) {
    x25519Tests()
    protoTests()
    wsTimeoutTests()
    if (args.size >= 3) {
        interopTest(args[0], args[1], args[2])
    } else {
        println("interop skipped (need: python responder.py sdk-linux-src)")
    }
    println("checks=$checks failures=$failures")
    if (failures > 0) exitProcess(1)
}
