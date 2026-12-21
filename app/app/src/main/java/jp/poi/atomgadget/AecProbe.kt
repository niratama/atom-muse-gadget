package jp.poi.atomgadget

/**
 * AcousticEchoCanceler availability probe (0.20.17, record
 * 120): ahead-of-time check for a possible realtime voice
 * call. The official SDK only runs full duplex where the
 * board confirms hardware AEC (XMOS) and falls back to
 * half duplex otherwise; on the Atom the question is
 * whether Android's platform AcousticEchoCanceler
 * (AudioEffect) is usable. This file is the pure part
 * (formatting / summary); the Android calls live in
 * GadgetRuntime so this compiles on the JVM for tests.
 *
 * isAvailable() and a successful create() do NOT prove
 * the canceller actually removes the speaker echo on
 * this device — that needs a live call test. The probe
 * only settles "can we attach it at all".
 */
object AecProbe {

    /** isAvailable() snapshot of the three capture effects. */
    data class Availability(
        val aec: Boolean,
        val noiseSuppressor: Boolean,
        val gainControl: Boolean
    )

    /** Startup log line, e.g. "aec: available aec=true ns=false agc=true". */
    fun availabilityLog(a: Availability): String =
        "aec: available aec=${a.aec} ns=${a.noiseSuppressor} " +
            "agc=${a.gainControl}"

    /** Settings debug-row summary (Japanese, one line). */
    fun availabilitySummary(a: Availability): String {
        fun mark(b: Boolean) = if (b) "可" else "不可"
        return "AEC ${mark(a.aec)} / NS ${mark(a.noiseSuppressor)}" +
            " / AGC ${mark(a.gainControl)}"
    }

    /**
     * Create-probe log line. [created] false means create()
     * returned null or threw ([error] carries the reason);
     * when created, [enabledSet] is the setEnabled(true)
     * result and [enabled] the read-back, and the
     * descriptor name/implementor identify which effect
     * implementation the platform handed us.
     */
    fun createLog(
        created: Boolean,
        enabledSet: Boolean?,
        enabled: Boolean?,
        name: String?,
        implementor: String?,
        error: String?
    ): String {
        if (!created) {
            return "aec: create failed" +
                (if (error.isNullOrEmpty()) "" else " ($error)")
        }
        return "aec: create ok enabledSet=$enabledSet " +
            "enabled=$enabled name=${sanitize(name)} " +
            "implementor=${sanitize(implementor)}"
    }

    /** Keep descriptor strings single-line and bounded. */
    fun sanitize(s: String?): String {
        if (s.isNullOrEmpty()) return "-"
        val cleaned = s.map { c ->
            if (c.code in 0x20..0x7e) c else '_'
        }.joinToString("").trim()
        return if (cleaned.isEmpty()) "-"
        else cleaned.take(64)
    }
}
