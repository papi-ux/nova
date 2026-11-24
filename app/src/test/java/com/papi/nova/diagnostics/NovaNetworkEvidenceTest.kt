package com.papi.nova.diagnostics

import com.papi.nova.binding.video.PerfOverlaySample
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaNetworkEvidenceTest {
    private fun sample(at: Long, expected: Long, lost: Long, generation: Long = 1) = PerfOverlaySample(
        60.0, 60.0, 60.0, 1920, 1080, "hevc", 0, 0, 2.0, 0.0,
        monotonicTimestampMs = at, framesExpected = expected, framesLost = lost, sessionGeneration = generation)

    private fun periodic(lossAt: Set<Int> = setOf(2, 32, 62, 92)): NovaNetworkEvidence.Tracker {
        val tracker = NovaNetworkEvidence.Tracker()
        var lost = 0L
        for (second in 1..94) {
            if (second in lossAt) lost += 4
            tracker.accept(sample(second * 1000L, second * 60L, lost), second * 1000L)
        }
        return tracker
    }

    @Test fun fourActualCounterBurstsEstablishARepetitionWithoutAHealthVerdict() {
        assertEquals(NovaNetworkEvidence.Repetition(30_000, 4, 2_000), periodic().snapshot(94_000).repeatedVideoLoss)
        assertNull(periodic(setOf(2, 32, 62)).snapshot(94_000).repeatedVideoLoss)
        assertNull(periodic(setOf(2, 32, 65, 92)).snapshot(94_000).repeatedVideoLoss)
    }

    @Test fun oneLongBurstAndReusedCumulativeLossDoNotBecomeManyStalls() {
        assertNull(periodic((2..92).toSet()).snapshot(94_000).repeatedVideoLoss)
        val t = NovaNetworkEvidence.Tracker()
        for (second in 1..94) t.accept(sample(second * 1000L, second * 60L, 4), second * 1000L)
        assertNull(t.snapshot(94_000).repeatedVideoLoss)
    }

    @Test fun missingStaleFutureAndDuplicateSamplesCannotSupplyNewBursts() {
        val t = periodic()
        assertNull(t.snapshot(98_000).repeatedVideoLoss)
        t.accept(sample(200_000, 6000, 100), 94_000)
        t.accept(sample(94_000, 6000, 100), 94_000)
        assertEquals(4, t.snapshot(94_000).repeatedVideoLoss?.bursts)
    }

    @Test fun counterResetGenerationChangeAndObservationGapsRetireTheOldPattern() {
        for (next in listOf(sample(95_000, 60, 1), sample(95_000, 6000, 100, 2), sample(125_000, 9000, 100))) {
            val t = periodic()
            t.accept(next, next.monotonicTimestampMs)
            assertNull(t.snapshot(next.monotonicTimestampMs).repeatedVideoLoss)
        }
    }

    @Test fun decoderSilenceIsCountedWhenFreshFramesResumeWithMonotonicLossCounters() {
        val t = NovaNetworkEvidence.Tracker()
        var lost = 0L
        for (second in 1..98) {
            if (second in 2..5 || second in 32..35 || second in 62..65 || second in 92..95) continue
            if (second in setOf(6, 36, 66, 96)) lost += 300
            t.accept(sample(second * 1000L, second * 60L, lost), second * 1000L)
        }
        assertEquals(NovaNetworkEvidence.Repetition(30_000, 4, 2_000), t.snapshot(98_000).repeatedVideoLoss)
    }

    @Test fun endedStreamKeepsBoundedHistoricalFactsWithAgesWhileLiveViewsStayFreshOnly() {
        val t = periodic()
        t.link(NovaNetworkEvidence.wifi(-55, 5180, 866, -1, -1, null), 94_000)
        assertNull(t.snapshot(114_000).wifi)
        assertNull(t.snapshot(114_000).repeatedVideoLoss)
        val historical = t.snapshot(114_000, historical = true)
        assertEquals(20_000L, historical.wifiAgeMs)
        assertEquals(22_000L, historical.repeatedVideoLoss?.ageMs)
        assertEquals(historical, NovaNetworkEvidence.fromJson(NovaNetworkEvidence.toJson(historical)))
        val expired = t.snapshot(94_000 + NovaNetworkEvidence.MAX_HISTORY_MS + 1, historical = true)
        assertNull(expired.wifi)
        assertNull(expired.repeatedVideoLoss)
    }

    @Test fun separateConnectionsHaveNoSharedHistory() {
        periodic()
        assertNull(NovaNetworkEvidence.Tracker().snapshot(94_000).repeatedVideoLoss)
    }

    @Test fun wifiFactsExpireAndPermissionOrRouteLossReplacesThemWithUnknown() {
        val t = NovaNetworkEvidence.Tracker()
        val facts = NovaNetworkEvidence.wifi(-55, 5180, 1200, 600, 1200, "802.11ax")
        t.link(facts, 1000)
        assertEquals(facts, t.snapshot(16_000).wifi)
        assertNull(t.snapshot(16_001).wifi)
        assertNull(t.snapshot(999).wifi)
        t.link(null, 2000)
        assertNull(t.snapshot(2000).wifi)
    }

    @Test fun unavailableRadioValuesNeverBecomeMeasuredZero() {
        val w = NovaNetworkEvidence.wifi(-127, -1, -1, 0, 0, "unknown")
        assertEquals(NovaNetworkEvidence.Wifi(null, null, null, null, null, null), w)
    }

    @Test fun closedRadioEvidenceRoundTripsAndContainsNoNetworkIdentity() {
        val original = NovaNetworkEvidence.Snapshot(
            NovaNetworkEvidence.wifi(-55, 5180, 1200, 600, 1200, null), 500, NovaNetworkEvidence.Repetition(60_000, 4))
        val json = NovaNetworkEvidence.toJson(original) as JSONObject
        assertEquals(original, NovaNetworkEvidence.fromJson(json))
        assertEquals(setOf("wifi", "wifi_age_ms", "repeated_video_loss"), json.keys().asSequence().toSet())
        val text = json.toString()
        for (word in listOf("ssid", "bssid", "address", "host", "healthy", "packet_loss")) assertFalse(word, text.contains(word))
    }

    @Test fun malformedAndIdentifyingEvidenceIsRefused() {
        fun original() = NovaNetworkEvidence.toJson(NovaNetworkEvidence.Snapshot(null, null, null)) as JSONObject
        val bad = listOf(original().put("ssid", "private"), original().put("wifi_age_ms", 0),
            original().put("repeated_video_loss", JSONObject().put("period_ms", JSONObject.NULL).put("bursts", 4)
                .put("scope", "decoder_media_counter_intervals")))
        bad.forEach { value ->
            try { NovaNetworkEvidence.fromJson(value); fail("accepted $value") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun baselineV1RemainsReadableAndV2CarriesOnlyValidatedLinkEvidence() {
        val scope = NovaWorkingBaseline.scope(NovaWorkingBaselineFixtures.key, NovaWorkingBaselineFixtures.entry)!!
        val network = NovaNetworkEvidence.Snapshot(NovaNetworkEvidence.wifi(-50, 5805, 866, -1, -1, null), 500, null)
        val snapshot = NovaWorkingBaselineFixtures.snapshot().copy(networkEvidence = network)
        val baseline = NovaWorkingBaseline.fromSnapshot(scope, snapshot)!!
        val json = JSONObject(NovaWorkingBaseline.encode(baseline)!!)
        assertEquals(network, NovaWorkingBaseline.parse(json.toString(), scope)!!.networkEvidence)
        json.put("kind", "nova-working-baseline-v1").remove("network_evidence")
        assertNull(NovaWorkingBaseline.parse(json.toString(), scope)!!.networkEvidence)
        json.put("kind", NovaWorkingBaseline.KIND).put("network_evidence", JSONObject().put("ssid", "private"))
        assertNull(NovaWorkingBaseline.parse(json.toString(), scope))
    }
}
