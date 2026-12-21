package jp.poi.atomgadget

import java.math.BigInteger
import java.security.SecureRandom

/**
 * Pure-Kotlin X25519 (RFC 7748). Android 9's JCE has no X25519 (added
 * API 33), and the hand-built APK takes no dependencies, so the Noise
 * handshake (W1) needs its own. BigInteger Montgomery ladder: simple
 * and auditable, but NOT constant-time — acceptable here because the
 * static key is generated fresh per connection and identity rests on
 * the per-VM bearer, not on this key (023-PHASE2-DESIGN.md §3). A
 * limb-based constant-time version can replace this if that changes.
 *
 * Low-order public keys and all-zero outputs are rejected exactly as
 * the reference does (linux noise_xx.py _x25519_dh).
 */
object X25519 {

    class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray)

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
    private val A24: BigInteger = BigInteger.valueOf(121665)
    private val BASE_POINT = ByteArray(32).also { it[0] = 9 }

    // Same list as noise_xx.py X25519_LOW_ORDER_POINTS.
    private val LOW_ORDER: List<ByteArray> = listOf(
        ByteArray(32),
        ByteArray(32).also { it[0] = 1 },
        hex("e0eb7a7c3b41b8ae1656e3faf19fc46ada098debbc32b1fd866205165f49b800"),
        hex("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157"),
        hex("ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
        hex("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
        hex("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")
    )

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun generateKeyPair(random: SecureRandom = SecureRandom()): KeyPair {
        val priv = ByteArray(32)
        random.nextBytes(priv)
        return KeyPair(priv, scalarmultBase(priv))
    }

    fun scalarmultBase(privateKey: ByteArray): ByteArray = scalarmult(privateKey, BASE_POINT)

    /** Raw RFC 7748 X25519; throws on low-order input / zero output. */
    fun scalarmult(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        require(privateKey.size == 32 && publicKey.size == 32) { "x25519: key length" }
        for (low in LOW_ORDER) {
            if (constantTimeEquals(publicKey, low)) {
                throw IllegalArgumentException("x25519: rejected low-order public key")
            }
        }
        val out = try {
            ladder(privateKey, publicKey)
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("x25519: DH produced all-zeros output")
        }
        if (out.all { it == 0.toByte() }) {
            throw IllegalArgumentException("x25519: DH produced all-zeros output")
        }
        return out
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    private fun decodeLE(bytes: ByteArray, maskTopBit: Boolean): BigInteger {
        val be = ByteArray(33)
        for (i in 0 until 32) be[32 - i] = bytes[i]
        if (maskTopBit) be[1] = (be[1].toInt() and 0x7f).toByte()
        return BigInteger(be)
    }

    private fun encodeLE(value: BigInteger): ByteArray {
        val be = value.mod(P).toByteArray()
        val out = ByteArray(32)
        // be is big-endian two's complement; copy the low 32 bytes reversed.
        var i = 0
        while (i < 32 && i < be.size) {
            out[i] = be[be.size - 1 - i]
            i++
        }
        return out
    }

    private fun ladder(scalarBytes: ByteArray, uBytes: ByteArray): ByteArray {
        val k = scalarBytes.copyOf()
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = (k[31].toInt() and 127).toByte()
        k[31] = (k[31].toInt() or 64).toByte()
        val n = decodeLE(k, maskTopBit = false)
        val x1 = decodeLE(uBytes, maskTopBit = true).mod(P)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val bit = if (n.testBit(t)) 1 else 0
            swap = swap xor bit
            if (swap == 1) {
                var tmp = x2; x2 = x3; x3 = tmp
                tmp = z2; z2 = z3; z3 = tmp
            }
            swap = bit

            val a = (x2 + z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = (x2 - z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = (aa - bb).mod(P)
            val c = (x3 + z3).mod(P)
            val d = (x3 - z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            x3 = (da + cb).let { it.multiply(it).mod(P) }
            z3 = x1.multiply((da - cb).let { it.multiply(it).mod(P) }).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa + A24.multiply(e)).mod(P)
        }
        if (swap == 1) {
            val tmp = x2; x2 = x3; x3 = tmp
            val tmpZ = z2; z2 = z3; z3 = tmpZ
        }
        val result = x2.multiply(z2.modInverse(P)).mod(P)
        return encodeLE(result)
    }
}
