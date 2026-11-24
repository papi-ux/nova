package com.papi.nova.diagnostics

import com.papi.nova.binding.video.PerfOverlaySample
import org.json.JSONObject
import kotlin.math.abs

/** Descriptive, identity-free link facts. These never authorize tuning or diagnose a cause. */
object NovaNetworkEvidence {
    const val WIFI_FRESH_MS = 15_000L
    private const val MIN_PERIOD_MS = 30_000L
    private const val MAX_PERIOD_MS = 600_000L
    private const val MAX_COUNTER_INTERVAL_MS = 30_000L
    const val MAX_HISTORY_MS = 30 * 60_000L

    data class Wifi(val signalDbm: Int?, val frequencyMhz: Int?, val linkMbps: Int?,
        val txLinkMbps: Int?, val rxLinkMbps: Int?, val standard: String?)
    data class Repetition(val periodMs: Long, val bursts: Int, val ageMs: Long? = null)
    data class Snapshot(val wifi: Wifi?, val wifiAgeMs: Long?, val repeatedVideoLoss: Repetition?)

    fun wifi(signal: Int, frequency: Int, link: Int, tx: Int, rx: Int, standard: String?): Wifi = Wifi(
        signal.takeIf { it in -126..-1 }, frequency.takeIf { it in 1_000..100_000 },
        link.takeIf { it in 1..100_000 }, tx.takeIf { it in 1..100_000 }, rx.takeIf { it in 1..100_000 },
        standard?.takeIf { it in STANDARDS })

    /** One Game connection owns this instance. No global history and no frame-thread I/O. */
    class Tracker {
        private var wifi: Wifi? = null
        private var wifiAt = 0L
        private var lastAt = 0L
        private var generation = 0L
        private var previousExpected = 0L
        private var previousLost = 0L
        private var lastLossAt = 0L
        private val bursts = ArrayDeque<Long>()

        fun link(value: Wifi?, elapsedMs: Long) {
            wifi = value
            wifiAt = elapsedMs
        }

        fun accept(sample: PerfOverlaySample, now: Long) {
            val at = sample.monotonicTimestampMs
            if (at <= 0 || at > now || now - at > NovaMomentReport.SAMPLE_FRESH_MS || at <= lastAt) return
            val validCounters = sample.sessionGeneration > 0 && sample.framesExpected >= 0 &&
                sample.framesLost in 0..sample.framesExpected
            val continuous = validCounters && generation == sample.sessionGeneration && lastAt > 0 &&
                at - lastAt <= MAX_COUNTER_INTERVAL_MS && sample.framesExpected >= previousExpected &&
                sample.framesLost >= previousLost
            if (!continuous) { bursts.clear(); lastLossAt = 0 }
            if (continuous) {
                val expected = sample.framesExpected - previousExpected
                val lost = sample.framesLost - previousLost
                // Count actual fresh media-counter intervals, never control-channel estimates,
                // static-content FPS or a cumulative loss percentage reused on every sample.
                if (expected > 0 && lost in 1..expected && lost.toDouble() / expected >= 0.05) {
                    if (lastLossAt == 0L || at - lastLossAt > 2_500L) {
                        bursts.addLast(at)
                        while (bursts.size > 4) bursts.removeFirst()
                    }
                    lastLossAt = at
                }
            }
            lastAt = at
            generation = if (validCounters) sample.sessionGeneration else 0
            previousExpected = sample.framesExpected
            previousLost = sample.framesLost
        }

        fun snapshot(now: Long, historical: Boolean = false): Snapshot {
            val age = (now - wifiAt).takeIf { wifiAt > 0 && it in 0..(if (historical) MAX_HISTORY_MS else WIFI_FRESH_MS) }
            val lossAge = bursts.lastOrNull()?.let { now - it }?.takeIf { it in 0..(if (historical) MAX_HISTORY_MS else MAX_PERIOD_MS) }
            val period = if (lastAt > 0 && (historical || now - lastAt in 0..NovaMomentReport.SAMPLE_FRESH_MS) &&
                bursts.size == 4 && lossAge != null) {
                val gaps = bursts.zipWithNext { a, b -> b - a }
                val middle = gaps.sorted()[1]
                middle.takeIf { it in MIN_PERIOD_MS..MAX_PERIOD_MS &&
                    gaps.all { gap -> abs(gap - it) <= maxOf(2_000L, it / 25) } }
            } else null
            return Snapshot(wifi.takeIf { age != null }, age.takeIf { wifi != null }, period?.let { Repetition(it, 4, lossAge) })
        }
    }

    fun toJson(value: Snapshot?): Any {
        if (value == null) return JSONObject.NULL
        val w = value.wifi
        return JSONObject().put("wifi", if (w == null) JSONObject.NULL else JSONObject()
            .put("signal_dbm", w.signalDbm ?: JSONObject.NULL).put("frequency_mhz", w.frequencyMhz ?: JSONObject.NULL)
            .put("link_mbps", w.linkMbps ?: JSONObject.NULL).put("tx_link_mbps", w.txLinkMbps ?: JSONObject.NULL)
            .put("rx_link_mbps", w.rxLinkMbps ?: JSONObject.NULL).put("standard", w.standard ?: JSONObject.NULL))
            .put("wifi_age_ms", value.wifiAgeMs ?: JSONObject.NULL)
            .put("repeated_video_loss", value.repeatedVideoLoss?.let {
                JSONObject().put("period_ms", it.periodMs).put("bursts", it.bursts)
                    .put("age_ms", it.ageMs ?: JSONObject.NULL)
                    .put("scope", "decoder_media_counter_intervals")
            } ?: JSONObject.NULL).also { fromJson(it) }
    }

    /** Closed optional baseline extension; old entries remain readable with unknown link facts. */
    fun fromJson(value: Any?): Snapshot? {
        if (value == null || value == JSONObject.NULL) return null
        val obj = value as? JSONObject ?: throw IllegalArgumentException("Invalid link evidence")
        fun closed(o: JSONObject, keys: Set<String>) { require(o.keys().asSequence().toSet() == keys) }
        fun number(o: JSONObject, key: String, min: Long, max: Long): Long? {
            if (o.isNull(key)) return null
            val raw = o.get(key)
            require(raw is Int || raw is Long)
            return (raw as Number).toLong().also { require(it in min..max) }
        }
        closed(obj, setOf("wifi", "wifi_age_ms", "repeated_video_loss"))
        val age = number(obj, "wifi_age_ms", 0, MAX_HISTORY_MS)
        val wifi = if (obj.isNull("wifi")) null else obj.getJSONObject("wifi").let { w ->
            closed(w, setOf("signal_dbm", "frequency_mhz", "link_mbps", "tx_link_mbps", "rx_link_mbps", "standard"))
            val standard = if (w.isNull("standard")) null else {
                (w.get("standard") as? String)?.also { require(it in STANDARDS) }
                    ?: throw IllegalArgumentException("Invalid Wi-Fi standard")
            }
            Wifi(number(w, "signal_dbm", -126, -1)?.toInt(), number(w, "frequency_mhz", 1000, 100_000)?.toInt(),
                number(w, "link_mbps", 1, 100_000)?.toInt(), number(w, "tx_link_mbps", 1, 100_000)?.toInt(),
                number(w, "rx_link_mbps", 1, 100_000)?.toInt(), standard)
        }
        require((wifi == null) == (age == null))
        val repetition = if (obj.isNull("repeated_video_loss")) null else obj.getJSONObject("repeated_video_loss").let {
            closed(it, setOf("period_ms", "bursts", "age_ms", "scope"))
            require(it.get("scope") == "decoder_media_counter_intervals")
            require(number(it, "bursts", 4, 4) == 4L)
            Repetition(number(it, "period_ms", MIN_PERIOD_MS, MAX_PERIOD_MS)
                ?: throw IllegalArgumentException("Missing period"), 4, number(it, "age_ms", 0, MAX_HISTORY_MS))
        }
        return Snapshot(wifi, age, repetition)
    }

    private val STANDARDS = setOf("802.11n", "802.11ac", "802.11ax", "802.11ad", "802.11be", "legacy")
}
