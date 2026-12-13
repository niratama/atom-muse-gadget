package jp.poi.atomgadget

import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Protobuf envelope + chunk framing + HTTP-like multiplexing for the
 * Wi-Fi Noise session, ported from the SDK Linux reference
 * (noise/_proto.py, noise/envelope.py, noise/framing.py,
 * noise/transport.py). Only the client direction is implemented:
 * we send ServiceRequest{service, payload=ServiceFrame} and receive
 * ServiceResponse{payload=ServiceFrame}.
 *
 * Wire shape per message: envelope bytes -> chunk frames (<=65489 B
 * payload each) -> each chunk Noise-encrypted as one WebSocket
 * binary message.
 */
class ProtoException(message: String) : Exception(message)

// ---------------------------------------------------------------------------
// Protobuf wire primitives (_proto.py)
// ---------------------------------------------------------------------------

object ProtoWire {
    const val VARINT = 0
    const val FIXED64 = 1
    const val DELIMITED = 2
    const val FIXED32 = 5

    fun varint(value: Long): ByteArray {
        // value is the unsigned 64-bit pattern.
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            val b = (v and 0x7f).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(b)
                return out.toByteArray()
            }
            out.write(b or 0x80)
        }
    }

    private fun key(field: Int, wire: Int): ByteArray = varint(((field shl 3) or wire).toLong())

    fun varintField(field: Int, value: Long): ByteArray = key(field, VARINT) + varint(value)
    fun int64Field(field: Int, value: Long): ByteArray = varintField(field, value)
    fun int32Field(field: Int, value: Int): ByteArray =
        varintField(field, value.toLong()) // sign-extends to 10 bytes when negative, as proto3
    fun uint32Field(field: Int, value: Long): ByteArray = varintField(field, value and 0xffffffffL)
    fun boolField(field: Int, value: Boolean): ByteArray = varintField(field, if (value) 1 else 0)
    fun bytesField(field: Int, payload: ByteArray): ByteArray =
        key(field, DELIMITED) + varint(payload.size.toLong()) + payload
    fun stringField(field: Int, value: String): ByteArray =
        bytesField(field, value.toByteArray(Charsets.UTF_8))

    class Reader(private val data: ByteArray) {
        var offset = 0
            private set

        fun atEnd(): Boolean = offset >= data.size

        fun readVarint(): Long {
            var value = 0L
            var shift = 0
            for (i in 0 until 10) {
                if (offset >= data.size) throw ProtoException("truncated varint")
                val b = data[offset++].toInt() and 0xff
                if (i == 9 && (b and 0xfe) != 0) throw ProtoException("malformed varint")
                value = value or ((b and 0x7f).toLong() shl shift)
                if ((b and 0x80) == 0) return value
                shift += 7
            }
            throw ProtoException("malformed varint")
        }

        /** Returns (fieldNumber, wireType). */
        fun readKey(): Pair<Int, Int> {
            val k = readVarint()
            val field = (k ushr 3).toInt()
            val wire = (k and 0x07).toInt()
            if (field == 0 || field > (1 shl 29) - 1 || field in 19000..19999) {
                throw ProtoException("invalid field number")
            }
            if (wire != VARINT && wire != FIXED64 && wire != DELIMITED && wire != FIXED32) {
                throw ProtoException("invalid wire type")
            }
            return field to wire
        }

        fun readDelimited(): ByteArray {
            val len = readVarint()
            if (len < 0 || len > Int.MAX_VALUE || offset + len > data.size) {
                throw ProtoException("truncated delimited field")
            }
            val out = data.copyOfRange(offset, offset + len.toInt())
            offset += len.toInt()
            return out
        }

        fun readString(): String = String(readDelimited(), Charsets.UTF_8)

        fun skip(wire: Int) {
            when (wire) {
                VARINT -> readVarint()
                FIXED64 -> advance(8)
                DELIMITED -> readDelimited()
                FIXED32 -> advance(4)
                else -> throw ProtoException("invalid wire type")
            }
        }

        private fun advance(n: Int) {
            if (offset + n > data.size) throw ProtoException("truncated fixed field")
            offset += n
        }

        fun expectWire(actual: Int, expected: Int, what: String) {
            if (actual != expected) throw ProtoException("$what wrong wire type")
        }
    }
}

// ---------------------------------------------------------------------------
// Envelope (envelope.py)
// ---------------------------------------------------------------------------

object NoiseEnvelope {
    const val SERVICE_DAEMON = 0
    const val SERVICE_GADGET = 6

    data class Header(val key: String, val value: String)

    sealed class Frame {
        abstract val streamId: Long
    }

    data class Response(
        override val streamId: Long,
        val status: Int,
        val headers: List<Header>,
        val body: ByteArray,
        val endBody: Boolean
    ) : Frame()

    data class BodyChunk(
        override val streamId: Long,
        val data: ByteArray,
        val endBody: Boolean
    ) : Frame()

    data class Reset(
        override val streamId: Long,
        val code: Int,
        val reason: String
    ) : Frame()

    private fun encodeHeader(h: Header): ByteArray {
        var out = ByteArray(0)
        if (h.key.isNotEmpty()) out += ProtoWire.stringField(1, h.key)
        if (h.value.isNotEmpty()) out += ProtoWire.stringField(2, h.value)
        return out
    }

    private fun encodeRequest(
        verb: String, path: String, headers: List<Header>, body: ByteArray, endBody: Boolean
    ): ByteArray {
        var out = ByteArray(0)
        if (verb.isNotEmpty()) out += ProtoWire.stringField(1, verb)
        if (path.isNotEmpty()) out += ProtoWire.stringField(2, path)
        for (h in headers) out += ProtoWire.bytesField(3, encodeHeader(h))
        if (body.isNotEmpty()) out += ProtoWire.bytesField(4, body)
        if (endBody) out += ProtoWire.boolField(5, true)
        return out
    }

    private fun encodeBodyChunk(data: ByteArray, endBody: Boolean): ByteArray {
        var out = ByteArray(0)
        if (data.isNotEmpty()) out += ProtoWire.bytesField(1, data)
        if (endBody) out += ProtoWire.boolField(2, true)
        return out
    }

    private fun encodeReset(code: Int, reason: String): ByteArray {
        var out = ByteArray(0)
        if (code != 0) out += ProtoWire.int32Field(1, code)
        if (reason.isNotEmpty()) out += ProtoWire.stringField(2, reason)
        return out
    }

    /** ServiceRequest{service, payload=ServiceFrame{stream_id, request|body_chunk|reset}}. */
    fun encodeServiceRequest(service: Int, frameBytes: ByteArray): ByteArray {
        var out = ByteArray(0)
        if (service != SERVICE_DAEMON) out += ProtoWire.varintField(1, service.toLong())
        if (frameBytes.isNotEmpty()) out += ProtoWire.bytesField(2, frameBytes)
        return out
    }

    fun requestFrame(
        streamId: Long, verb: String, path: String,
        headers: List<Header> = emptyList(), body: ByteArray = ByteArray(0),
        endBody: Boolean = true
    ): ByteArray {
        var out = ByteArray(0)
        if (streamId != 0L) out += ProtoWire.int64Field(1, streamId)
        out += ProtoWire.bytesField(2, encodeRequest(verb, path, headers, body, endBody))
        return out
    }

    fun bodyChunkFrame(streamId: Long, data: ByteArray, endBody: Boolean = false): ByteArray {
        var out = ByteArray(0)
        if (streamId != 0L) out += ProtoWire.int64Field(1, streamId)
        out += ProtoWire.bytesField(4, encodeBodyChunk(data, endBody))
        return out
    }

    fun resetFrame(streamId: Long, code: Int = 1, reason: String = ""): ByteArray {
        var out = ByteArray(0)
        if (streamId != 0L) out += ProtoWire.int64Field(1, streamId)
        out += ProtoWire.bytesField(5, encodeReset(code, reason))
        return out
    }

    /** Decode ServiceResponse{payload} -> ServiceFrame. Null for an empty/unknown frame. */
    fun decodeServiceResponse(data: ByteArray): Frame? {
        val r = ProtoWire.Reader(data)
        var payload = ByteArray(0)
        while (!r.atEnd()) {
            val (field, wire) = r.readKey()
            if (field == 1) {
                r.expectWire(wire, ProtoWire.DELIMITED, "ServiceResponse.payload")
                payload = r.readDelimited()
            } else r.skip(wire)
        }
        if (payload.isEmpty()) throw NoiseException("empty ServiceResponse payload")
        return decodeServiceFrame(payload)
    }

    private fun decodeHeaders(data: ByteArray): Header {
        val r = ProtoWire.Reader(data)
        var k = ""
        var v = ""
        while (!r.atEnd()) {
            val (field, wire) = r.readKey()
            when (field) {
                1 -> { r.expectWire(wire, ProtoWire.DELIMITED, "Header.key"); k = r.readString() }
                2 -> { r.expectWire(wire, ProtoWire.DELIMITED, "Header.value"); v = r.readString() }
                else -> r.skip(wire)
            }
        }
        return Header(k, v)
    }

    private fun decodeServiceFrame(data: ByteArray): Frame? {
        // Protobuf field order is not guaranteed (review #12):
        // collect stream_id and the oneof payload first, decode
        // the payload only once the whole frame has been read, so
        // a response/body_chunk/reset that precedes stream_id
        // still gets its real stream id instead of 0.
        val r = ProtoWire.Reader(data)
        var streamId = 0L
        var payloadField = 0
        var payload = ByteArray(0)
        while (!r.atEnd()) {
            val (field, wire) = r.readKey()
            when (field) {
                1 -> {
                    r.expectWire(wire, ProtoWire.VARINT, "ServiceFrame.stream_id")
                    streamId = r.readVarint()
                }
                2 -> {
                    r.expectWire(wire, ProtoWire.DELIMITED, "ServiceFrame.request")
                    r.readDelimited()
                    throw NoiseException("NoiseTransport: unexpected request frame from server")
                }
                3, 4, 5 -> {
                    r.expectWire(wire, ProtoWire.DELIMITED, "ServiceFrame.payload")
                    payloadField = field
                    payload = r.readDelimited()
                }
                else -> r.skip(wire)
            }
        }
        return when (payloadField) {
            3 -> decodeResponse(streamId, payload)
            4 -> decodeBodyChunk(streamId, payload)
            5 -> decodeReset(streamId, payload)
            else -> null
        }
    }

    private fun decodeResponse(streamId: Long, data: ByteArray): Response {
        val r = ProtoWire.Reader(data)
        var status = 0
        val headers = mutableListOf<Header>()
        var body = ByteArray(0)
        var endBody = false
        while (!r.atEnd()) {
            val (field, wire) = r.readKey()
            when (field) {
                1 -> { r.expectWire(wire, ProtoWire.VARINT, "response.status"); status = r.readVarint().toInt() }
                2 -> { r.expectWire(wire, ProtoWire.DELIMITED, "response.headers"); headers.add(decodeHeaders(r.readDelimited())) }
                3 -> { r.expectWire(wire, ProtoWire.DELIMITED, "response.body"); body = r.readDelimited() }
                4 -> { r.expectWire(wire, ProtoWire.VARINT, "response.end_body"); endBody = r.readVarint() != 0L }
                else -> r.skip(wire)
            }
        }
        return Response(streamId, status, headers, body, endBody)
    }

    private fun decodeBodyChunk(streamId: Long, data: ByteArray): BodyChunk {
        val r = ProtoWire.Reader(data)
        var chunk = ByteArray(0)
        var endBody = false
        while (!r.atEnd()) {
            val (field, wire) = r.readKey()
            when (field) {
                1 -> { r.expectWire(wire, ProtoWire.DELIMITED, "body_chunk.data"); chunk = r.readDelimited() }
                2 -> { r.expectWire(wire, ProtoWire.VARINT, "body_chunk.end_body"); endBody = r.readVarint() != 0L }
                else -> r.skip(wire)
            }
        }
        return BodyChunk(streamId, chunk, endBody)
    }

    private fun decodeReset(streamId: Long, data: ByteArray): Reset {
        val r = ProtoWire.Reader(data)
        var code = 0
        var reason = ""
        while (!r.atEnd()) {
            val (field, wire) = r.readKey()
            when (field) {
                1 -> { r.expectWire(wire, ProtoWire.VARINT, "reset.code"); code = r.readVarint().toInt() }
                2 -> { r.expectWire(wire, ProtoWire.DELIMITED, "reset.reason"); reason = r.readString() }
                else -> r.skip(wire)
            }
        }
        return Reset(streamId, code, reason)
    }
}

// ---------------------------------------------------------------------------
// Chunk framing (framing.py)
// ---------------------------------------------------------------------------

object NoiseFraming {
    const val MAX_CHUNK_PAYLOAD = 65489
    private const val MAX_TOTAL_CHUNKS = 256
    private const val MAX_PENDING = 16
    private const val MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024
    private const val TTL_MS = 60_000L

    private val random = SecureRandom()

    /** Split envelope bytes into NoiseTransportFrame protobufs. */
    fun encodeFrames(data: ByteArray): List<ByteArray> {
        val chunkId = random.nextLong()
        val total = maxOf(1, (data.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD)
        require(total <= MAX_TOTAL_CHUNKS) { "payload too large for noise framing" }
        if (data.isEmpty()) return listOf(encodeFrame(chunkId, 0, 1, ByteArray(0)))
        return (0 until total).map { i ->
            val start = i * MAX_CHUNK_PAYLOAD
            val end = minOf(start + MAX_CHUNK_PAYLOAD, data.size)
            encodeFrame(chunkId, i, total, data.copyOfRange(start, end))
        }
    }

    private fun encodeFrame(chunkId: Long, index: Int, total: Int, payload: ByteArray): ByteArray {
        var out = ByteArray(0)
        if (chunkId != 0L) out += ProtoWire.int64Field(1, chunkId)
        if (index != 0) out += ProtoWire.uint32Field(2, index.toLong())
        if (total != 0) out += ProtoWire.uint32Field(3, total.toLong())
        if (payload.isNotEmpty()) out += ProtoWire.bytesField(4, payload)
        return out
    }

    class Decoder {
        private class Assembly(val total: Int, val createdAt: Long) {
            val chunks = HashMap<Int, ByteArray>()
            var totalBytes = 0
        }

        private val pending = HashMap<Long, Assembly>()
        private var poisoned = false

        /** Returns reassembled envelope bytes, or null while incomplete. */
        fun decode(frameBytes: ByteArray): ByteArray? {
            if (poisoned) throw NoiseException("NoiseFrameDecoder: poisoned")
            try {
                val r = ProtoWire.Reader(frameBytes)
                var chunkId = 0L
                var index = 0L
                var total = 1L
                var payload = ByteArray(0)
                while (!r.atEnd()) {
                    val (field, wire) = r.readKey()
                    when (field) {
                        1 -> { r.expectWire(wire, ProtoWire.VARINT, "chunk_id"); chunkId = r.readVarint() }
                        2 -> { r.expectWire(wire, ProtoWire.VARINT, "chunk_index"); index = r.readVarint() }
                        3 -> { r.expectWire(wire, ProtoWire.VARINT, "total_chunks"); total = r.readVarint() }
                        4 -> { r.expectWire(wire, ProtoWire.DELIMITED, "payload"); payload = r.readDelimited() }
                        else -> r.skip(wire)
                    }
                }
                if (total < 1 || total > MAX_TOTAL_CHUNKS) {
                    throw NoiseException("invalid totalChunks: $total")
                }
                if (index < 0 || index >= total) {
                    throw NoiseException("chunkIndex $index out of range [0, $total)")
                }
                if (payload.size > MAX_CHUNK_PAYLOAD) {
                    throw NoiseException("payload too large for noise frame")
                }
                evictExpired()
                val assembly = pending.getOrPut(chunkId) {
                    if (pending.size >= MAX_PENDING) {
                        throw NoiseException("too many pending noise frame assemblies")
                    }
                    Assembly(total.toInt(), System.currentTimeMillis())
                }
                if (assembly.total != total.toInt()) {
                    pending.remove(chunkId)
                    throw NoiseException("inconsistent totalChunks for chunkId")
                }
                if (assembly.chunks.containsKey(index.toInt())) {
                    pending.remove(chunkId)
                    throw NoiseException("duplicate chunkIndex $index")
                }
                assembly.totalBytes += payload.size
                if (assembly.totalBytes > MAX_ASSEMBLY_BYTES) {
                    pending.remove(chunkId)
                    throw NoiseException("assembly exceeded byte budget")
                }
                assembly.chunks[index.toInt()] = payload
                if (assembly.chunks.size < assembly.total) return null
                pending.remove(chunkId)
                val out = ByteArrayOutputStream()
                for (i in 0 until assembly.total) out.write(assembly.chunks[i]!!)
                return out.toByteArray()
            } catch (e: Exception) {
                poisoned = true
                throw e
            }
        }

        private fun evictExpired() {
            val now = System.currentTimeMillis()
            pending.entries.removeAll { now - it.value.createdAt > TTL_MS }
        }
    }
}

// ---------------------------------------------------------------------------
// Transport (transport.py): stream ids, encrypt requests, decrypt frames
// ---------------------------------------------------------------------------

class NoiseTransport(
    private val send: NoiseCipherState,
    private val recv: NoiseCipherState
) {
    private val decoder = NoiseFraming.Decoder()
    private var nextStreamId = 1L
    // Written by whichever thread hits a failure first (read loop
    // decrypt, voice-send encrypt), read by both (review #12).
    @Volatile private var dead = false

    data class Encrypted(val streamId: Long, val frames: List<ByteArray>)

    /** One-shot request (end_body=true). Returns stream id + ciphertext frames. */
    fun encryptHttpRequest(
        method: String, path: String, body: ByteArray = ByteArray(0),
        service: Int = NoiseEnvelope.SERVICE_DAEMON,
        headers: List<NoiseEnvelope.Header> = emptyList()
    ): Encrypted = sendRequest(method, path, body, service, headers, endBody = true)

    /** Streaming request (end_body=false); body follows as body chunks. */
    fun startStreamRequest(
        method: String, path: String,
        service: Int = NoiseEnvelope.SERVICE_DAEMON,
        headers: List<NoiseEnvelope.Header> = emptyList()
    ): Encrypted = sendRequest(method, path, ByteArray(0), service, headers, endBody = false)

    private fun sendRequest(
        method: String, path: String, body: ByteArray, service: Int,
        headers: List<NoiseEnvelope.Header>, endBody: Boolean
    ): Encrypted {
        checkAlive()
        return try {
            val streamId = nextStreamId++
            val frame = NoiseEnvelope.requestFrame(streamId, method, path, headers, body, endBody)
            Encrypted(streamId, encryptEnvelope(service, frame))
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptBodyChunk(
        streamId: Long, data: ByteArray,
        service: Int = NoiseEnvelope.SERVICE_DAEMON, endBody: Boolean = false
    ): List<ByteArray> {
        checkAlive()
        return try {
            encryptEnvelope(service, NoiseEnvelope.bodyChunkFrame(streamId, data, endBody))
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptReset(
        streamId: Long, service: Int = NoiseEnvelope.SERVICE_DAEMON,
        code: Int = 1, reason: String = ""
    ): List<ByteArray> {
        checkAlive()
        return try {
            encryptEnvelope(service, NoiseEnvelope.resetFrame(streamId, code, reason))
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    /** Decrypt one WebSocket binary message; null while a chunk assembly is incomplete. */
    fun decryptFrame(ciphertext: ByteArray): NoiseEnvelope.Frame? {
        checkAlive()
        return try {
            val plain = recv.decryptWithAd(ByteArray(0), ciphertext)
            val reassembled = decoder.decode(plain) ?: return null
            NoiseEnvelope.decodeServiceResponse(reassembled)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    private fun encryptEnvelope(service: Int, frameBytes: ByteArray): List<ByteArray> {
        val requestBytes = NoiseEnvelope.encodeServiceRequest(service, frameBytes)
        return NoiseFraming.encodeFrames(requestBytes).map {
            send.encryptWithAd(ByteArray(0), it)
        }
    }

    private fun checkAlive() {
        if (dead) throw NoiseException("NoiseTransport: dead after prior failure")
    }
}
