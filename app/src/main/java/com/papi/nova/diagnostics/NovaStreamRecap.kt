package com.papi.nova.diagnostics

import com.papi.nova.binding.video.PerfOverlaySample

/**
 * After-stream recap: what this device measured of one stream connection, frozen once when that
 * connection ends, for the Library's optional Last Stream card.
 *
 * It describes a single client connection (one Game instance), not the host application's
 * session, which can outlive it (Nova left the screen, a reconnect replaced it, or a watcher
 * left). Every reading comes from accepted client samples, independent of the HUD. Nothing here
 * is a health grade, a regression verdict, Doctor authority or a tuning input, and nothing is
 * stored, logged, exported or shared.
 */
object NovaStreamRecap {
    /** Why this client connection ended, as its call site knows it. Descriptive only. */
    enum class End {
        /** The connection ended normally. Says nothing about whether the host app quit. */
        CONNECTION_ENDED,
        /** The host reported a graceful end. Not proof the host app quit. */
        HOST_END_REPORTED,
        /** The user asked to end the stream; whether the host acknowledged it isn't known here. */
        END_REQUESTED,
        /** Nova left the stream screen; the host session may still be running. */
        LEFT_STREAM,
        /** The connection ended with an error code. */
        ERROR,
        /** The video surface went away while connected, and nothing else was ending the stream. */
        SURFACE_LOST,
        /** A reconnect was requested, which replaces this connection. Not proof media recovered. */
        RECONNECT_REQUESTED,
        UNKNOWN,
    }

    /**
     * Why a connection being stopped right now is ending, from what is known at that moment. Android
     * destroys a finishing Activity's surface before its onStop, so a deliberate End usually reaches
     * the surface callback first, and [otherwise] is only what is left when nothing better is known.
     * The host saying its session ended beats the user's request. A finishing Game with neither was
     * left on purpose, by Disconnect or Back; Home and backgrounding don't finish it, so they keep
     * [otherwise].
     */
    fun stopReason(hostEnded: Boolean, endRequested: Boolean, finishing: Boolean, otherwise: End): End = when {
        hostEnded -> End.HOST_END_REPORTED
        endRequested -> End.END_REQUESTED
        finishing -> End.LEFT_STREAM
        else -> otherwise
    }

    /** Fixed at a safe launch point, before anything is torn down. */
    data class Launch(
        val role: NovaMomentReport.StreamRole,
        val requested: NovaMomentReport.Requested,
        /** This connection was launched as a requested reconnect (manual or automatic). */
        val reconnectRequested: Boolean,
        /** The requested host (PC entry) identity, in memory only, for matching a Library. */
        val requestedHost: String?,
    )

    /** One metric over the samples where it was valid. [count] is its own denominator. */
    data class Stat(val count: Int, val mean: Double, val min: Double, val max: Double)

    /** The newest accepted client sample before the end, validated like every other. */
    data class LastSample(
        /** Null when the end was stamped before this sample: its freshness isn't known. */
        val ageAtEndMs: Long?,
        val codec: String,
        val width: Int?,
        val height: Int?,
        val renderedFps: Double?,
        val receivedFps: Double?,
        val decodeTimeMs: Double?,
        val controlRttMs: Double?,
    )

    /** Video frames missing between accepted samples: deltas of cumulative decoder counters. */
    data class Loss(val intervals: Int, val framesExpected: Long, val framesLost: Long) {
        val pct: Double get() = framesLost.toDouble() / framesExpected.toDouble() * 100.0
    }

    /**
     * A connection's frame rate over its length, oldest first, for the recap's sparkline. Each value
     * covers about as many samples as the next, so the line's shape follows time.
     */
    data class FpsTrail(val kind: Kind, val values: List<Double>) {
        enum class Kind { RENDERED, RECEIVED }

        val min: Double get() = values.min()
        val max: Double get() = values.max()
    }

    data class Recap(
        /** The process-local generation of the Game instance that measured it. */
        val generation: Long,
        val endedAtUtc: String,
        val end: End,
        val errorCode: Int?,
        val launch: Launch,
        /** From connectionStarted to the end, on elapsedRealtime. Null if the end preceded it. */
        val connectedForMs: Long?,
        val acceptedSamples: Int,
        val rejectedSamples: Int,
        /** First to last accepted sample time. Null with fewer than two. Not the connection length. */
        val samplesCoveredMs: Long?,
        val renderedFps: Stat?,
        val receivedFps: Stat?,
        val decodeTimeMs: Stat?,
        val hostProcessingLatencyMs: Stat?,
        val controlRttMs: Stat?,
        /** Loss summed over valid intervals only; null when no interval qualified. */
        val lossBetweenSamples: Loss?,
        /**
         * The last sample's cumulative counters for the whole connection, only when every accepted
         * sample kept one positive generation and non-decreasing counters. Null otherwise.
         */
        val connectionLoss: Loss?,
        /** Codec families seen across accepted samples; more than one means the aggregates mix them. */
        val codecs: List<String>,
        /** The decoded dimensions changed during the connection. */
        val dimensionsChanged: Boolean,
        val last: LastSample?,
        /** Null with fewer than two valid readings: there is no line to draw. */
        val fpsTrail: FpsTrail? = null,
        val networkEvidence: NovaNetworkEvidence.Snapshot? = null,
    ) {
        val mediaSampled: Boolean get() = acceptedSamples > 0

        /**
         * Every frame of the whole connection arrived, as far as its counters can say. Only the
         * trusted whole-connection reading can: loss between samples leaves the gaps out.
         */
        val nothingMissing: Boolean
            get() = connectionLoss?.let { it.framesExpected > 0L && it.framesLost == 0L } == true

        /**
         * An hour or more, sampled, with nothing missing. Measured from the samples because the
         * counters say nothing about the time after the last one.
         */
        val clearSkies: Boolean
            get() = nothingMissing && (samplesCoveredMs ?: 0L) >= CLEAR_SKIES_MS
    }

    /**
     * Constant memory: running counts, sums and extremes, the first and last accepted sample, and
     * the counter and generation continuity. Main thread only. [finish] freezes it once.
     */
    class Accumulator(private val generation: Long) {
        private var launch: Launch? = null
        private var connectedAt = 0L
        private var finished = false
        private var accepted = 0
        private var rejected = 0
        private var firstAt = 0L
        private var lastAt = 0L
        private var lastSample: PerfOverlaySample? = null
        private val rendered = Running()
        private val received = Running()
        private val renderedTrail = Trail()
        private val receivedTrail = Trail()
        private val decode = Running()
        private val hostLatency = Running()
        private val rtt = Running()
        private var lossIntervals = 0
        private var lossExpected = 0L
        private var lossLost = 0L
        private var continuous = true
        private var connectionGeneration = 0L
        private var firstGeneration = 0L
        private val codecs = LinkedHashSet<String>()
        private var dimensions: Pair<Int, Int>? = null
        private var dimensionsChanged = false

        /** At a safe launch point, while the requested settings and role are still the launch's. */
        fun launch(value: Launch) {
            if (!finished && launch == null) launch = value
        }

        /** connectionStarted, on elapsedRealtime. Only the first counts. */
        fun connected(elapsedNow: Long) {
            if (!finished && connectedAt == 0L && elapsedNow > 0L) connectedAt = elapsedNow
        }

        /**
         * One delivered client sample. A sample whose time isn't positive, is in the future, or
         * doesn't advance past the last accepted one is rejected whole and breaks no interval.
         */
        fun accept(sample: PerfOverlaySample, elapsedNow: Long) {
            if (finished) return
            val at = sample.monotonicTimestampMs
            if (at <= 0L || at > elapsedNow || (lastAt != 0L && at <= lastAt)) {
                rejected++
                return
            }
            val previous = lastSample
            accepted++
            if (firstAt == 0L) firstAt = at
            lastAt = at
            lastSample = sample

            val renderedFps = fps(sample.renderedFps)
            renderedFps?.let(rendered::add)
            renderedFps?.let(renderedTrail::add)
            fps(sample.incomingFps)?.let {
                received.add(it)
                receivedTrail.add(it)
            }
            // A decode time means something only for a window that rendered frames.
            if (renderedFps != null && renderedFps > 0.0) {
                PerfOverlaySample.measuredDecodeLatencyMs(sample.codec, sample.decodeTimeMs)
                    ?.let(::decodeTime)?.let(decode::add)
            }
            sample.hostProcessingLatencyMs?.let { latency(it) }?.let(hostLatency::add)
            controlRtt(sample.rttMs)?.let(rtt::add)

            codecs += NovaMomentReport.codecFamily(sample.codec)
            val size = dimensions(sample)
            if (size != null) {
                if (dimensions != null && dimensions != size) dimensionsChanged = true
                dimensions = size
            }
            counters(previous, sample)
        }

        private fun counters(previous: PerfOverlaySample?, sample: PerfOverlaySample) {
            val generation = sample.sessionGeneration
            if (!validCounters(sample)) {
                continuous = false
                return
            }
            if (previous == null) {
                connectionGeneration = generation
                firstGeneration = generation
                return
            }
            // Both endpoints must be valid: an interval from an invalid previous sample says nothing.
            if (!validCounters(previous)) {
                continuous = false
                connectionGeneration = generation
                return
            }
            if (generation != connectionGeneration || previous.sessionGeneration != generation) {
                // A generation transition: no interval across it, and no whole-connection ratio,
                // whatever the counters did there.
                continuous = false
                connectionGeneration = generation
                return
            }
            val deltaExpected = sample.framesExpected - previous.framesExpected
            val deltaLost = sample.framesLost - previous.framesLost
            if (deltaExpected < 0 || deltaLost < 0 || deltaLost > deltaExpected) {
                // Decreasing or inconsistent counters: this interval and the whole-connection ratio go.
                continuous = false
                return
            }
            if (deltaExpected > 0) {
                lossIntervals++
                lossExpected += deltaExpected
                lossLost += deltaLost
            }
        }

        /** Rendered frames where they were read, received otherwise; one measure, never a mix of the two. */
        private fun fpsTrail(): FpsTrail? {
            val shown = renderedTrail.values()
            if (shown.size >= 2) return FpsTrail(FpsTrail.Kind.RENDERED, shown)
            val arrived = receivedTrail.values()
            return if (arrived.size >= 2) FpsTrail(FpsTrail.Kind.RECEIVED, arrived) else null
        }

        private fun validCounters(sample: PerfOverlaySample): Boolean =
            sample.sessionGeneration > 0L && sample.framesExpected >= 0 && sample.framesLost >= 0 &&
                sample.framesLost <= sample.framesExpected

        /**
         * The recap, once: null if the connection never started or it was already finished. Reads
         * only what was accumulated; nothing from the stream after its teardown.
         */
        fun finish(end: End, errorCode: Int?, endElapsed: Long, endedAtUtc: String,
            networkEvidence: NovaNetworkEvidence.Snapshot? = null): Recap? {
            if (finished) return null
            finished = true
            val launched = launch ?: return null
            if (connectedAt == 0L) return null
            val last = lastSample
            // The renderer starts a connection at generation 1. Its cumulative counters are trusted
            // for the whole connection only over an unbroken generation-1 run; any transition fails closed.
            val connectionLoss = last?.takeIf {
                continuous && firstGeneration == FIRST_GENERATION && it.sessionGeneration == FIRST_GENERATION &&
                    it.framesExpected > 0L &&
                    it.framesLost in 0..it.framesExpected
            }?.let { Loss(intervals = 0, framesExpected = it.framesExpected, framesLost = it.framesLost) }
            return Recap(
                generation = generation,
                networkEvidence = networkEvidence,
                endedAtUtc = endedAtUtc,
                end = end,
                errorCode = errorCode.takeIf { end == End.ERROR },
                launch = launched,
                connectedForMs = (endElapsed - connectedAt).takeIf { it >= 0L },
                acceptedSamples = accepted,
                rejectedSamples = rejected,
                samplesCoveredMs = (lastAt - firstAt).takeIf { accepted >= 2 },
                renderedFps = rendered.stat(),
                receivedFps = received.stat(),
                decodeTimeMs = decode.stat(),
                hostProcessingLatencyMs = hostLatency.stat(),
                controlRttMs = rtt.stat(),
                lossBetweenSamples = Loss(lossIntervals, lossExpected, lossLost).takeIf { lossIntervals > 0 && lossExpected > 0 },
                connectionLoss = connectionLoss,
                codecs = codecs.toList(),
                dimensionsChanged = dimensionsChanged,
                fpsTrail = fpsTrail(),
                last = last?.let {
                    LastSample(
                        ageAtEndMs = (endElapsed - it.monotonicTimestampMs).takeIf { age -> age >= 0L },
                        codec = NovaMomentReport.codecFamily(it.codec),
                        width = it.width.takeIf { w -> w in 1..16_384 },
                        height = it.height.takeIf { h -> h in 1..16_384 },
                        renderedFps = fps(it.renderedFps),
                        receivedFps = fps(it.incomingFps),
                        decodeTimeMs = if ((fps(it.renderedFps) ?: 0.0) > 0.0) {
                            PerfOverlaySample.measuredDecodeLatencyMs(it.codec, it.decodeTimeMs)?.let(::decodeTime)
                        } else null,
                        controlRttMs = controlRtt(it.rttMs),
                    )
                },
            )
        }
    }

    /** The renderer's sessionGeneration for a connection whose counters never restarted. */
    const val FIRST_GENERATION = 1L

    /** The most values a [FpsTrail] holds, whatever the connection's length. */
    internal const val FPS_TRAIL_POINTS = 120

    internal const val CLEAR_SKIES_MS = 60L * 60L * 1000L

    /**
     * Constant memory over any length of stream: while it has room each reading takes a slot, and
     * when it fills, neighbouring slots average into one and each slot then covers twice as many.
     */
    private class Trail {
        private val slots = DoubleArray(FPS_TRAIL_POINTS)
        private var used = 0
        private var perSlot = 1
        private var pendingSum = 0.0
        private var pendingCount = 0

        fun add(value: Double) {
            pendingSum += value
            pendingCount++
            if (pendingCount < perSlot) return
            slots[used++] = pendingSum / pendingCount
            pendingSum = 0.0
            pendingCount = 0
            if (used == slots.size) {
                for (i in 0 until used / 2) slots[i] = (slots[2 * i] + slots[2 * i + 1]) / 2.0
                used /= 2
                perSlot *= 2
            }
        }

        fun values(): List<Double> {
            val whole = slots.take(used)
            return if (pendingCount > 0) whole + pendingSum / pendingCount else whole
        }
    }

    private class Running {
        var count = 0
        var sum = 0.0
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY

        fun add(value: Double) {
            count++
            sum += value
            if (value < min) min = value
            if (value > max) max = value
        }

        fun stat(): Stat? = if (count == 0) null else Stat(count, sum / count, min, max)
    }

    /** A sampled frame rate, including a genuine 0 (static or paused content). */
    internal fun fps(value: Double): Double? = value.takeIf { it.isFinite() && it >= 0.0 && it <= 1000.0 }

    internal fun decodeTime(value: Double): Double? = value.takeIf { it.isFinite() && it >= 0.0 && it <= 10_000.0 }

    internal fun latency(value: Double): Double? = value.takeIf { it.isFinite() && it >= 0.0 && it <= 10_000.0 }

    /** MoonBridge reports 0 before it has an estimate: unknown, not 0 ms. */
    internal fun controlRtt(value: Int): Double? = value.takeIf { it in 1..60_000 }?.toDouble()

    private fun dimensions(sample: PerfOverlaySample): Pair<Int, Int>? =
        if (sample.width in 1..16_384 && sample.height in 1..16_384) sample.width to sample.height else null
}
