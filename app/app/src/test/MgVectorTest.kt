package jp.poi.atomgadget

import java.io.File

/**
 * JVM validation of MgProtocol.kt against the SDK's official test vectors
 * (muse-gadget-sdk/protocols/test-vectors/):
 *  1. mg-token-proof-v1.json — K derivation, MACs, and the full
 *     challenge/response/confirm/result/clear frame exchange.
 *  2. mg-session-seal-v1.json — seal key derivation and seal/unseal answers.
 *  3. mg-session-v1.json "exchanges" — frame-level replay of the reference
 *     device session. Frames are compared byte-for-byte, including the
 *     VM session payload (session data, sub 3: POST /link-control,
 *     link.register, link.result), except:
 *       - credentials frames (sub 6): ours carry no device_key/key_id (the
 *         Atom's provision_v2 had none), so both sides are unsealed and the
 *         shared fields compared instead.
 *     The harness device is configured with the reference's own register
 *     document and invoke payloads (mg_session_ref.py's register_request
 *     and TEST_PAYLOADS), so its data frames must match byte for byte.
 * Run via test-mg.sh. Exit code 0 only when nothing failed.
 */

private var checks = 0
private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name  $detail")
    }
}

private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

private fun unhex(s: String): ByteArray =
    ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }

@Suppress("UNCHECKED_CAST")
private fun loadJson(path: String): Map<String, Any?> =
    MiniJson.parse(File(path).readText()) as Map<String, Any?>

/** The reference's register document (mg_session_ref.py's register_request). */
private fun refRegisterMessage(): Map<String, Any?> = linkedMapOf(
    "type" to "req",
    "id" to "reg-1",
    "method" to "link.register",
    "params" to linkedMapOf(
        "node_id" to "gadget-ref-0001",
        "display_name" to "Reference Gadget",
        "platform" to "mg-ref",
        "version" to "1",
        "device_family" to "gadget",
        "model_id" to "mg-ref",
        "is_wakeup_supported" to true,
        "commands_v2" to linkedMapOf(
            "display.card" to linkedMapOf(
                "description" to "Show a card on the home screen: a title and a body.",
                "required" to linkedMapOf(
                    "title" to linkedMapOf(
                        "type" to "string", "description" to "Up to 40 characters"
                    ),
                    "body" to linkedMapOf(
                        "type" to "string", "description" to "Up to 200 characters"
                    )
                ),
                "optional" to emptyMap<String, Any?>(),
                "timeout_ms" to 5000
            ),
            "device.health" to linkedMapOf(
                "description" to "Battery and connection status.",
                "required" to emptyMap<String, Any?>(),
                "optional" to emptyMap<String, Any?>(),
                "timeout_ms" to 5000
            )
        )
    )
)

/** The reference's TEST_PAYLOADS: what link.invoke returns per command. */
private fun refInvoke(name: String): Any? = when (name) {
    "display.card" -> linkedMapOf("shown" to true)
    "device.health" -> linkedMapOf("battery" to 87, "overall" to "ok")
    else -> null
}

private class Harness(
    val mtuVal: Int,
    private val proofKeyFn: () -> ByteArray?,
    initialCreds: MgCreds?,
    nodeId: String = "gadget-ref-0001",
    initialTask: Boolean = false
) {
    val sent = mutableListOf<ByteArray>()
    var stored: MgCreds? = initialCreds
    var clearCalls = 0
    var nextDeviceNonce: ByteArray? = null

    val conn = MgConnection(
        nodeId = nodeId,
        mtu = { mtuVal },
        send = { sent.add(it) },
        proofKey = proofKeyFn,
        creds = { stored },
        storeCreds = { c -> stored = c; true },
        clearCreds = { clearCalls++; stored = null },
        settingGet = { null },
        settingSet = { _, _ -> },
        log = { },
        random = { n -> nextDeviceNonce ?: ByteArray(n) { it.toByte() } },
        initialTask = initialTask,
        registerMessage = ::refRegisterMessage,
        invokeHandler = ::refInvoke
    )

    fun write(frame: ByteArray): List<ByteArray> {
        sent.clear()
        conn.handleWrite(frame)
        return sent.toList()
    }

    /** Drives a full token proof for (cn, dn) with the harness's K. Returns true on a match. */
    fun proof(cn: ByteArray, dn: ByteArray): Boolean {
        val k = proofKeyFn() ?: return false
        nextDeviceNonce = dn
        val r1 = write(byteArrayOf(34, 0) + cn)
        if (r1.size != 1 || r1[0].size != 50 || r1[0][0] != 34.toByte() || r1[0][1] != 1.toByte()) return false
        if (!r1[0].copyOfRange(2, 18).contentEquals(dn)) return false
        val confirm = byteArrayOf(34, 2) + MgCrypto.clientMac(k, cn, dn)
        val r2 = write(confirm)
        return r2.size == 1 && r2[0].contentEquals(byteArrayOf(34, 3, 1))
    }
}

// ---------------------------------------------------------- token proof vectors

private fun tokenProofSuite(dir: String) {
    val root = loadJson("$dir/mg-token-proof-v1.json")
    @Suppress("UNCHECKED_CAST")
    val vectors = root["vectors"] as List<Map<String, Any?>>
    for (v in vectors) {
        val name = "token-proof/${v["name"]}"
        val access = v["access_token"] as String
        val nodeId = v["node_id"] as String
        val k = MgCrypto.proofKey(access, nodeId)
        check("$name K", hex(k) == v["K"], "got ${hex(k)} want ${v["K"]}")
        val cn = unhex(v["client_nonce"] as String)
        val dn = unhex(v["device_nonce"] as String)
        check("$name device_mac", hex(MgCrypto.deviceMac(k, cn, dn)) == v["device_mac"])
        check("$name client_mac", hex(MgCrypto.clientMac(k, cn, dn)) == v["client_mac"])

        @Suppress("UNCHECKED_CAST")
        val frames = v["frames"] as Map<String, String>
        val h = Harness(247, { MgCrypto.proofKey(access, nodeId) }, MgCreds("x", "y"), nodeId)
        h.nextDeviceNonce = dn
        val resp = h.write(unhex(frames["challenge"]!!))
        check("$name challenge->response", resp.size == 1 && hex(resp[0]) == frames["response"],
            "got ${resp.map { hex(it) }} want ${frames["response"]}")
        val result = h.write(unhex(frames["confirm"]!!))
        check("$name confirm->result", result.size == 1 && hex(result[0]) == frames["result"],
            "got ${result.map { hex(it) }} want ${frames["result"]}")
        check("$name proofMatched", h.conn.proofMatched)
        val cleared = h.write(unhex(frames["clear"]!!))
        check("$name clear->result first", cleared.isNotEmpty() && hex(cleared[0]) == frames["result"],
            "got ${cleared.map { hex(it) }}")
        check("$name clear erased", h.clearCalls == 1 && h.stored == null)

        // A wrong client_mac is refused with result 0 and no state.
        val h2 = Harness(247, { MgCrypto.proofKey(access, nodeId) }, MgCreds("x", "y"), nodeId)
        h2.nextDeviceNonce = dn
        h2.write(unhex(frames["challenge"]!!))
        val bad = unhex(frames["confirm"]!!)
        bad[10] = (bad[10].toInt() xor 1).toByte()
        val refused = h2.write(bad)
        check("$name bad confirm->result 0", refused.size == 1 && hex(refused[0]) == "220300",
            "got ${refused.map { hex(it) }}")
        check("$name bad confirm not matched", !h2.conn.proofMatched)
    }
    println("token proof suite done")
}

// ---------------------------------------------------------- seal vectors

private fun sealSuite(dir: String) {
    val root = loadJson("$dir/mg-session-seal-v1.json")
    @Suppress("UNCHECKED_CAST")
    val vectors = root["vectors"] as List<Map<String, Any?>>
    for (v in vectors) {
        val name = "seal/${v["name"]}"
        val k = unhex(v["K"] as String)
        val cn = unhex(v["client_nonce"] as String)
        val dn = unhex(v["device_nonce"] as String)
        val nodeId = v["node_id"] as String
        val (enc, mac) = MgCrypto.sealKeys(k, cn, dn, nodeId)
        check("$name enc_key", hex(enc) == v["enc_key"])
        check("$name mac_key", hex(mac) == v["mac_key"])
        val direction = (v["direction"] as Number).toInt()
        val counter = (v["counter"] as Number).toLong()
        val plaintext = (v["plaintext"] as String).toByteArray(Charsets.UTF_8)
        val sealed = MgCrypto.seal(enc, mac, direction, counter, plaintext)
        check("$name seal", hex(sealed) == v["sealed"], "got ${hex(sealed)} want ${v["sealed"]}")
        val opened = MgCrypto.unseal(enc, mac, direction, counter, unhex(v["sealed"] as String))
        check("$name unseal", opened != null && opened.contentEquals(plaintext))
    }
    println("seal suite done (${vectors.size} vectors)")
}

// ---------------------------------------------------------- session exchanges

private fun isSessionFrame(f: ByteArray, sub: Int): Boolean =
    f.size >= 2 && (f[0].toInt() and 0xFF) == 0x89 && (f[1].toInt() and 0xFF) == sub

/** Reassembles one fragmented session message from a run of same-sub frames. */
private fun reassemble(frames: List<ByteArray>): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    for ((idx, f) in frames.withIndex()) {
        val header = if (idx == 0) 7 else 3
        out.write(f, header, f.size - header)
    }
    return out.toByteArray()
}

private fun unsealToJson(
    frames: List<ByteArray>, k: ByteArray, cn: ByteArray, dn: ByteArray, nodeId: String
): Map<String, Any?>? {
    val blob = reassemble(frames)
    if (blob.size < 20) return null
    val (enc, mac) = MgCrypto.sealKeys(k, cn, dn, nodeId)
    val counter = MgCrypto.be32At(blob, 0)
    val pt = MgCrypto.unseal(enc, mac, MgCrypto.DIR_DEVICE_TO_CLIENT, counter, blob) ?: return null
    return try {
        @Suppress("UNCHECKED_CAST")
        MiniJson.parse(String(pt, Charsets.UTF_8)) as Map<String, Any?>
    } catch (e: Exception) {
        null
    }
}

private fun credsSubsetEqual(a: Map<String, Any?>, b: Map<String, Any?>): Boolean {
    for (key in listOf("node_id", "access_token", "refresh_token")) {
        if (a[key] != b[key]) return false
    }
    val ea = a["access_expires_at"]
    val eb = b["access_expires_at"]
    if ((ea == null) != (eb == null)) return false
    if (ea != null && (ea as Number).toLong() != (eb as Number).toLong()) return false
    return true
}

/**
 * Compares one step's frames. Returns null when equal (under the rules in
 * the file header), or a divergence description.
 */
private fun compareFrames(
    expected: List<ByteArray>, actual: List<ByteArray>,
    k: ByteArray, cn: ByteArray, dn: ByteArray, nodeId: String
): String? {
    var i = 0
    var j = 0
    while (i < expected.size) {
        val e = expected[i]
        if (isSessionFrame(e, 6)) {
            val eRun = mutableListOf<ByteArray>()
            while (i < expected.size && isSessionFrame(expected[i], 6)) eRun.add(expected[i++])
            val aRun = mutableListOf<ByteArray>()
            while (j < actual.size && isSessionFrame(actual[j], 6)) aRun.add(actual[j++])
            if (aRun.isEmpty()) return "credentials frames missing"
            val eJson = unsealToJson(eRun, k, cn, dn, nodeId) ?: return "expected credentials unseal failed"
            val aJson = unsealToJson(aRun, k, cn, dn, nodeId) ?: return "actual credentials unseal failed"
            if (!credsSubsetEqual(eJson, aJson)) {
                return "credentials fields differ: expected ${eJson.keys} vs actual ${aJson.keys} / values"
            }
            continue
        }
        if (j >= actual.size) return "missing frame: expected ${hex(e)}"
        val a = actual[j]
        if (!e.contentEquals(a)) return "frame mismatch: expected ${hex(e)} got ${hex(a)}"
        i++
        j++
    }
    if (j < actual.size) return "extra frames: ${actual.subList(j, actual.size).map { hex(it) }}"
    return null
}

/**
 * The exchanges this harness is known to diverge on, and why (name ->
 * category). Anything outside this list must match byte-for-byte; an
 * entry that starts passing makes the whitelist stale, which the
 * passed-count check at the end of sessionSuite fails on purpose.
 *  - credentials_wait (2): the reference Recorder can hold a
 *    credentials_saved answer back until room frees up (its "buffer"
 *    event); our device answers immediately, so at step 1 we send a
 *    frame the reference has not sent yet. The harness has no buffer
 *    event to drive, so the models cannot be made to agree here.
 *  - counters (2): the vectors inject a 'counters' event mid-exchange;
 *    this harness does not drive that event.
 *  - device_key (1): the reference device's stored credentials
 *    document carries a device_key, so the oversized credentials_update
 *    overflows its 2048-byte stored-document limit and is refused;
 *    ours holds no device_key, accepts the same update and answers
 *    with a sealed credentials_saved instead (step 5).
 */
private val KNOWN_SESSION_DIVERGENCES = mapOf(
    "sealed credentials that wait for room at MTU 247" to "credentials_wait",
    "sealed clear while the credentials wait at MTU 247" to "credentials_wait",
    "the client's counter at the top at MTU 247" to "counters",
    "the device's counter at the top at MTU 247" to "counters",
    "a credentials_update the stored document can't hold at MTU 517" to "device_key"
)

private fun sessionSuite(dir: String) {
    val root = loadJson("$dir/mg-session-v1.json")
    @Suppress("UNCHECKED_CAST")
    val sealInfo = root["session_seal"] as Map<String, String>
    val k = unhex(sealInfo["K"]!!)
    val sealCn = unhex(sealInfo["client_nonce"]!!)
    val sealDn = unhex(sealInfo["device_nonce"]!!)
    @Suppress("UNCHECKED_CAST")
    val testCreds = root["test_credentials"] as Map<String, Any?>
    val nodeId = testCreds["node_id"] as String
    val pair = MgCreds(testCreds["access_token"] as String, testCreds["refresh_token"] as String)

    @Suppress("UNCHECKED_CAST")
    val exchanges = root["exchanges"] as List<Map<String, Any?>>
    var passed = 0
    var diverged = 0
    val divergedNames = mutableListOf<String>()
    for (ex in exchanges) {
        val name = ex["name"] as String
        val mtu = (ex["mtu"] as Number).toInt()
        val noToken = name.contains("no token")
        val noProof = name.contains("no proof")
        // Exchanges whose reference Recorder was built with task=True.
        val taskFirst = name in setOf(
            "failed open at MTU 247",
            "session end and reopen at MTU 247",
            "a state open while a sealed clear's answer waits at MTU 247"
        )
        val h = Harness(mtu, { if (noToken) null else k }, if (noToken) null else pair, nodeId, taskFirst)
        var curCn = sealCn
        var curDn = sealDn
        var problem: String? = null
        if (!noToken && !noProof) {
            if (!h.proof(sealCn, sealDn)) problem = "setup proof failed"
        }
        @Suppress("UNCHECKED_CAST")
        val steps = ex["steps"] as List<Map<String, Any?>>
        var stepIdx = 0
        if (problem == null) {
            for (step in steps) {
                stepIdx++
                val event = step["event"] as? String
                val writeHex = step["write"] as? String
                @Suppress("UNCHECKED_CAST")
                val expected = (step["notify"] as? List<String> ?: emptyList()).map { unhex(it) }
                if (event != null) {
                    if (event == "proof") {
                        curCn = unhex(step["client_nonce"] as String)
                        curDn = unhex(step["device_nonce"] as String)
                        if (!h.proof(curCn, curDn)) {
                            problem = "step $stepIdx: proof event failed"
                            break
                        }
                        continue
                    }
                    if (event == "task" || event == "nudge" || event == "buffer") {
                        h.sent.clear()
                        when (event) {
                            "task" -> h.conn.setTask(step["active"] as? Boolean ?: true)
                            "nudge" -> h.conn.nudge()
                            // buffer: our credentials never wait for room, so
                            // there is never anything to release.
                        }
                        val diff = compareFrames(expected, h.sent.toList(), k, curCn, curDn, nodeId)
                        if (diff != null) {
                            problem = "step $stepIdx ($event): $diff"
                            break
                        }
                        continue
                    }
                    problem = "step $stepIdx: event '$event' not driven by this harness"
                    break
                }
                if (writeHex == null) {
                    problem = "step $stepIdx: step shape not driven (${step.keys})"
                    break
                }
                val actual = h.write(unhex(writeHex))
                val diff = compareFrames(expected, actual, k, curCn, curDn, nodeId)
                if (diff != null) {
                    problem = "step $stepIdx: $diff"
                    break
                }
            }
        }
        if (problem == null) {
            passed++
            println("PASS exchange: $name")
        } else {
            diverged++
            divergedNames.add(name)
            val known = KNOWN_SESSION_DIVERGENCES[name]
            println(
                "DIVERGED exchange: $name — $problem" +
                    if (known != null) " (known harness divergence: $known)" else ""
            )
        }
    }
    println("session suite: $passed/${exchanges.size} exchanges fully matched, $diverged diverged/stopped (see lines above)")
    check("session suite ran", exchanges.isNotEmpty())
    // The whitelist is exact, in both directions: a divergence outside
    // it is a regression, and a whitelisted exchange that starts
    // passing (or disappears from the vectors) means the list is stale.
    val exchangeNames = exchanges.map { it["name"] as String }.toSet()
    check(
        "session suite: whitelist names all exist",
        KNOWN_SESSION_DIVERGENCES.keys.all { it in exchangeNames },
        "not in vectors: ${KNOWN_SESSION_DIVERGENCES.keys - exchangeNames}"
    )
    check(
        "session suite: no divergence outside the whitelist",
        divergedNames.all { it in KNOWN_SESSION_DIVERGENCES },
        "unexpected: ${divergedNames.toSet() - KNOWN_SESSION_DIVERGENCES.keys}"
    )
    check(
        "session suite: passed = total - whitelisted divergences",
        passed == exchanges.size - KNOWN_SESSION_DIVERGENCES.size,
        "passed=$passed total=${exchanges.size} whitelist=${KNOWN_SESSION_DIVERGENCES.size}"
    )
}

/**
 * request_status answer shape (mgcommands.h, Connection flow steps 2-3;
 * client side: mg_ble_client.py status() — expect(change_data_type) first,
 * then the FIRST non-typed supported_features is the command list, and the
 * token proof runs only if that list contains mg_command_token_proof).
 * Regression guard for the 0.3.7 bug: the answer used to open with
 * [16, 8] — a supported_features frame listing only command 8 — so the app
 * latched {8} as the command set and reported "lists no token proof".
 */
private fun statusSuite() {
    val h = Harness(247, { ByteArray(32) }, MgCreds("x", "y"))
    val out = h.write(byteArrayOf(10)) // mg_command_request_status
    // 6 frames since the LC3 probe (0.4.3-m2-probe): the start_mic codec
    // list and the capture formats list were added between the session
    // caps and the settings list (M2-LC3-PROBE.md).
    check("status frame count", out.size == 6, "got ${out.size}: ${out.map { hex(it) }}")
    if (out.size != 6) return
    check(
        "status opens with change_data_type (SBC label)",
        hex(out[0]) == "0801803e013c00401f", "got ${hex(out[0])}"
    )
    check("status command list", hex(out[1]) == "100a3f412289", "got ${hex(out[1])}")
    check(
        "status command list lists token_proof (34)",
        out[1].drop(1).any { it == 34.toByte() }, "got ${hex(out[1])}"
    )
    check("status session caps", hex(out[2]) == "10fe8903", "got ${hex(out[2])}")
    check(
        "status start_mic codec list (SBC, LC3)",
        hex(out[3]) == "10fe010113", "got ${hex(out[3])}"
    )
    check(
        "status capture formats list",
        hex(out[4]) == "10fe080101803e3c003c001301803e10006000", "got ${hex(out[4])}"
    )
    check("status settings typed list", hex(out[5]) == "10fe41000207", "got ${hex(out[5])}")
}

fun main(args: Array<String>) {
    val dir = args.getOrElse(0) { "muse-gadget-sdk/protocols/test-vectors" }
    tokenProofSuite(dir)
    sealSuite(dir)
    sessionSuite(dir)
    statusSuite()
    println("checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
