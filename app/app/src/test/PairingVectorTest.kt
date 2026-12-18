package jp.poi.atomgadget

import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECPrivateKeySpec

/**
 * Verifies Pairing.kt against the published v5 test vectors
 * (muse-gadget-sdk/esp32/tests/vectors/link_pairing_v5.json).
 *
 * Run via test-pairing.sh. Pure JVM: no Android, no Bluetooth.
 * Exit code 0 = every vector passed.
 */

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (cond) {
        println("  ok   $name")
    } else {
        failures++
        println("  FAIL $name $detail")
    }
}

private fun hexToBytes(hex: String): ByteArray {
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        out[i] = hex.substring(2 * i, 2 * i + 2).toInt(16).toByte()
    }
    return out
}

private fun bytesToHex(data: ByteArray): String =
    data.joinToString("") { "%02x".format(it) }

private fun keyPairFromScalar(scalarHex: String, pubB64: String): KeyPair {
    val kf = KeyFactory.getInstance("EC")
    val priv = kf.generatePrivate(
        ECPrivateKeySpec(BigInteger(1, hexToBytes(scalarHex)), PairingCrypto.ecParams)
    ) as ECPrivateKey
    val pub = PairingCrypto.publicFromPointBytes(B64Url.decode(pubB64))
    return KeyPair(pub, priv)
}

fun main(args: Array<String>) {
    val path = args.getOrElse(0) { "muse-gadget-sdk/esp32/tests/vectors/link_pairing_v5.json" }
    val root = MiniJson.parseObject(File(path).readText(Charsets.UTF_8))
    @Suppress("UNCHECKED_CAST")
    val vectors = root["vectors"] as List<Map<String, Any?>>

    for (v in vectors) {
        val name = v["name"] as String
        println("vector: $name")
        val community = v["community"] as Boolean
        val policy = v["pairing_policy"] as String
        val epoch = (v["pairing_auth_epoch"] as Number).toInt()

        // --- transcript -----------------------------------------------------
        val transcript = PairingCrypto.buildTranscript(
            community = community, authEpoch = epoch, policy = policy,
            deviceId = v["device_id"] as String,
            nodeId = v["node_id"] as String,
            mac = v["mac"] as String,
            firmwareVersion = v["firmware_version"] as String,
            mobilePubB64 = v["mobile_pub"] as String,
            devicePubB64 = v["device_pub"] as String,
            mobileNonceB64 = v["mobile_nonce"] as String,
            deviceNonceB64 = v["device_nonce"] as String
        )
        check("transcript text", transcript == v["transcript"] as String)
        val transcriptHash = PairingCrypto.sha256(transcript.toByteArray(Charsets.UTF_8))
        check("transcript_hash", B64Url.encode(transcriptHash) == v["transcript_hash"] as String)

        // --- ECDH + key schedule ---------------------------------------------
        val mobilePub = PairingCrypto.publicFromPointBytes(B64Url.decode(v["mobile_pub"] as String))
        val devicePriv = keyPairFromScalar(
            v["device_private_scalar_hex"] as String, v["device_pub"] as String
        ).private as ECPrivateKey
        val ecdh = PairingCrypto.ecdh(devicePriv, mobilePub)
        check("ecdh_secret", bytesToHex(ecdh) == v["ecdh_secret_hex"] as String,
            "got ${bytesToHex(ecdh)}")

        val keys = PairingCrypto.deriveSessionKeys(
            ecdh,
            B64Url.decode(v["mobile_nonce"] as String),
            B64Url.decode(v["device_nonce"] as String),
            transcriptHash
        )
        check("session_secret", bytesToHex(keys.sessionSecret) == v["session_secret_hex"] as String)
        check("rx key (mobile->device)", bytesToHex(keys.rxKey) == v["mobile_tx_key_hex"] as String)
        check("tx key (device->mobile)", bytesToHex(keys.txKey) == v["mobile_rx_key_hex"] as String)
        check("session_id", keys.sessionIdB64 == v["session_id"] as String)

        // --- AAD --------------------------------------------------------------
        val aad = String(
            PairingCrypto.recordAad(v["session_id"] as String, PairingCrypto.DIR_TO_DEVICE, 0),
            Charsets.US_ASCII
        )
        check("client_finished aad", aad == v["client_finished_aad"] as String)

        // --- full session through PairingSession ------------------------------
        val deviceKeyPair = keyPairFromScalar(
            v["device_private_scalar_hex"] as String, v["device_pub"] as String
        )
        val deviceNonce = B64Url.decode(v["device_nonce"] as String)
        val session = PairingSession(
            nodeId = v["node_id"] as String,
            deviceId = v["device_id"] as String,
            mac = v["mac"] as String,
            firmwareVersion = v["firmware_version"] as String,
            policy = policy,
            keyPairFactory = { deviceKeyPair },
            randomBytes = { deviceNonce.copyOf() }
        )
        val hello = MiniJson.stringify(
            linkedMapOf<String, Any?>(
                "action" to "pairing_client_hello",
                "version" to 5,
                "mobile_pub" to v["mobile_pub"] as String,
                "mobile_nonce" to v["mobile_nonce"] as String,
                "pairing_auth" to v["pairing_auth"] as String,
                "pairing_policy" to policy
            )
        )
        if (!community) {
            // Our session is community-only: a manufacturer-attested hello
            // (pairing_auth "fleet_ecdsa_p256_v1") must be refused, exactly as
            // the community reference refuses a mode it did not advertise.
            // The crypto above is shared, and it all passed for this vector.
            val refused = try {
                session.handleClientHello(hello)
                null
            } catch (e: PairingException) {
                e.status
            }
            check("attested hello refused by community session",
                refused == "error_pairing_invalid_hello", "got $refused")
            continue
        }
        val readyJson = try {
            session.handleClientHello(hello)
        } catch (e: PairingException) {
            check("handleClientHello", false, "threw ${e.status}")
            continue
        }
        val ready = MiniJson.parseObject(readyJson)
        check("pairing_ready device_pub", ready["device_pub"] == v["device_pub"])
        check("pairing_ready device_nonce", ready["device_nonce"] == v["device_nonce"])
        check("pairing_ready transcript_hash", ready["transcript_hash"] == v["transcript_hash"])
        check("pairing_ready session_id", ready["session_id"] == v["session_id"])

        val envelope = MiniJson.stringify(
            linkedMapOf<String, Any?>(
                "action" to "pairing_encrypted",
                "session_id" to v["session_id"] as String,
                "counter" to "0",
                "ciphertext" to v["client_finished_ciphertext"] as String,
                "tag" to v["client_finished_tag"] as String
            )
        )
        val plain = try {
            session.decrypt(envelope)
        } catch (e: PairingException) {
            check("decrypt client_finished", false, "threw ${e.status}")
            continue
        }
        check("client_finished plaintext", plain == v["client_finished_plaintext"] as String,
            "got $plain")
        check("handleClientFinished", session.handleClientFinished(plain))
        session.armConfirmation()
        check("confirm()", session.confirm())
        check("state READY", session.state == PairingSession.State.READY)

        // Device-to-mobile record: encrypt a status and open it with the
        // vector's mobile rx key, exactly as the phone would.
        val sealedStatus = session.encryptStatus("pairing_confirmed")
        check("encryptStatus produced a record", sealedStatus != null)
        if (sealedStatus != null) {
            val env = MiniJson.parseObject(sealedStatus)
            check("envelope type", env["type"] == "pairing_encrypted")
            check("envelope counter", env["counter"] == "0")
            val opened = PairingCrypto.gcmDecrypt(
                keys.txKey,
                B64Url.decode(env["ciphertext"] as String),
                B64Url.decode(env["tag"] as String),
                PairingCrypto.DIR_FROM_DEVICE, 0, keys.sessionIdB64
            )
            val openedText = String(opened, Charsets.UTF_8)
            check(
                "pairing_confirmed status roundtrip",
                openedText == "{\"type\":\"status\",\"status\":\"pairing_confirmed\"}",
                "got $openedText"
            )
        }

        // W0: provisioning may be retried after wifi_failed on the same
        // confirmed session, and wifi_failed carries its reason.
        check("markProvisioning", session.markProvisioning())
        check("markProvisioning retry after wifi_failed", session.markProvisioning())
        session.markProvisionCommitted()
        check("markProvisioning refused once committed", !session.markProvisioning())
        val sealedFailed = session.encryptStatus("wifi_failed", "unsupported_security")
        check("encryptStatus wifi_failed produced a record", sealedFailed != null)
        if (sealedFailed != null) {
            val env = MiniJson.parseObject(sealedFailed)
            val counter = (env["counter"] as String).toLong()
            val opened = PairingCrypto.gcmDecrypt(
                keys.txKey,
                B64Url.decode(env["ciphertext"] as String),
                B64Url.decode(env["tag"] as String),
                PairingCrypto.DIR_FROM_DEVICE, counter, keys.sessionIdB64
            )
            check(
                "wifi_failed reason roundtrip",
                String(opened, Charsets.UTF_8) ==
                    "{\"type\":\"status\",\"status\":\"wifi_failed\"," +
                    "\"reason\":\"unsupported_security\"}",
                "got ${String(opened, Charsets.UTF_8)}"
            )
        }
    }

    // MiniJson numbers (record 83 low).
    check(
        "minijson float",
        MiniJson.stringify(mapOf("v" to 1.5f)) == "{\"v\":1.5}"
    )
    check(
        "minijson huge double not saturated",
        MiniJson.stringify(1e30) == "1.0E30" &&
            MiniJson.parse(MiniJson.stringify(1e30)) == 1e30
    )
    check(
        "minijson integral double",
        MiniJson.stringify(42.0) == "42"
    )
    check(
        "minijson long max boundary",
        MiniJson.stringify(9223372036854775807.0) ==
            "9.223372036854776E18"
    )
    for (bad in listOf(
        Double.NaN, Double.POSITIVE_INFINITY,
        Double.NEGATIVE_INFINITY
    )) {
        var threw = false
        try {
            MiniJson.stringify(mapOf("v" to bad))
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        check("minijson non-finite refused $bad", threw)
    }
    var floatThrew = false
    try {
        MiniJson.stringify(Float.NaN)
    } catch (e: IllegalArgumentException) {
        floatThrew = true
    }
    check("minijson float nan refused", floatThrew)

    println("----")
    println("$checks checks, $failures failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
