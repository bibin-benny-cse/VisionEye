package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.HorizontalPosition
import com.bibin.visioneye.speech.DefaultSpeechEventArbitrator
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.SpeechSubmissionResult
import com.bibin.visioneye.speech.SpeechSubmissionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M1.1 / M1.2A hardening regression tests covering mutable track identity removal,
 * monotonic elapsed-time alert intervals, and generation-scoped obstacle speech cancellation.
 */
class DecisionEngineM1HardeningTest {

    private class FakeSpeechController : SpeechController {
        val submittedEvents = mutableListOf<SpeechEvent>()
        val stoppedSources = mutableListOf<SpeechSource>()
        var globalStopCalls = 0

        override fun submit(event: SpeechEvent): SpeechSubmissionResult {
            submittedEvents.add(event)
            return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.SPOKEN_IMMEDIATELY)
        }

        override fun speak(utterance: String, priority: SpeechPriority) {}

        override fun stop() {
            globalStopCalls++
        }

        override fun stopForSource(source: SpeechSource) {
            stoppedSources.add(source)
        }

        override fun stopForSourceExcludingSession(source: SpeechSource, preservedSessionId: String?) {
            stoppedSources.add(source)
        }
    }

    @Test
    fun trackedObject_disappearedTracksEvictedCleanlyAfterMutationAcrossFrames() {
        val engine = DefaultDecisionEngine(
            config = DecisionConfig(
                cooldownPeriodMs = 3_000L,
                minimumStableObservations = 2,
                objectDisappearanceTimeoutMs = 1_000L
            )
        )

        engine.process(
            detections = listOf(Detection(0, "person", 0.90f, BoundingBox(0.20f, 0.20f, 0.45f, 0.70f))),
            timestampMs = 1_000L,
            elapsedNowMs = 10_000L
        )
        engine.process(
            detections = listOf(Detection(0, "person", 0.91f, BoundingBox(0.22f, 0.21f, 0.47f, 0.72f))),
            timestampMs = 1_200L,
            elapsedNowMs = 10_200L
        )
        assertEquals(1, engine.getActiveTracks().size)

        // Frame 3: track disappears and must be cleanly evicted after objectDisappearanceTimeoutMs (1000ms)
        val expiryResult = engine.process(detections = emptyList(), timestampMs = 2_300L, elapsedNowMs = 11_300L)
        assertTrue(
            "Expired mutated track must be cleanly removed without leaking",
            engine.getActiveTracks().isEmpty()
        )
        assertEquals(1, expiryResult.expiredTracks.size)
    }

    @Test
    fun decisionEngine_elapsedCooldownUnaffectedByBackwardWallClockJump() {
        val engine = DefaultDecisionEngine(
            config = DecisionConfig(
                cooldownPeriodMs = 3_000L,
                minimumStableObservations = 1,
                objectDisappearanceTimeoutMs = 2_000L
            )
        )
        val det = listOf(Detection(56, "chair", 0.92f, BoundingBox(0.35f, 0.35f, 0.65f, 0.75f)))

        val first = engine.process(det, timestampMs = 1_700_000_010_000L, elapsedNowMs = 5_000L)
        assertEquals(1, first.selectedAlerts.size)
        assertNotNull(first.newAlertEvent)

        // Wall clock jumps BACKWARDS by 10 minutes, monotonic elapsed advances by only 1000ms (< 3000ms cooldown)
        val duringCooldown = engine.process(det, timestampMs = 1_699_999_400_000L, elapsedNowMs = 6_000L)
        assertTrue("Selected alerts must stay suppressed until monotonic cooldown expires", duringCooldown.selectedAlerts.isEmpty())
        assertNull("Speech must not repeat while stationary", duringCooldown.newAlertEvent)

        // Monotonic elapsed passes 3000ms cooldown (8_500L - 5_000L = 3_500ms) -> selectedAlerts re-eligible (speech still silent since unchanged!)
        val afterCooldown = engine.process(det, timestampMs = 1_699_999_402_500L, elapsedNowMs = 8_500L)
        assertEquals(1, afterCooldown.selectedAlerts.size)
        assertNull("Unchanged stationary object remains silent in speech even after cooldown", afterCooldown.newAlertEvent)
    }

    private fun assertNotNull(value: Any?) {
        org.junit.Assert.assertNotNull(value)
    }

    @Test
    fun speechEventArbitrator_generationInvalidationCancelsOnlyObstaclesAndRejectsStaleSubmissions() {
        val fakeSpeech = FakeSpeechController()
        val arbitrator = DefaultSpeechEventArbitrator(fakeSpeech)

        val alertGen1 = AlertCandidate(
            className = "person",
            confidence = 0.90f,
            position = HorizontalPosition.CENTER,
            priority = AlertPriority.URGENT,
            message = "Caution, person ahead.",
            trackId = 1,
            proximity = ProximityLevel.NEAR,
            hazardLevel = HazardLevel.URGENT
        )
        arbitrator.submitForGeneration(listOf(alertGen1), generation = 1L)
        assertEquals(1, fakeSpeech.submittedEvents.size)
        assertEquals("obstacle_gen_1", fakeSpeech.submittedEvents.first().sessionId)

        // Advance generation -> cancels only SpeechSource.OBSTACLE (preserves SOS and other modes)
        arbitrator.invalidateGeneration(newGeneration = 2L, stopActiveSpeech = true)
        assertEquals(listOf(SpeechSource.OBSTACLE), fakeSpeech.stoppedSources)
        assertEquals("Global stop must never be called on obstacle generation reset", 0, fakeSpeech.globalStopCalls)

        // Stale submission with old generation 1L is silently discarded
        val staleGen1Alert = alertGen1.copy(trackId = 99)
        arbitrator.submitForGeneration(listOf(staleGen1Alert), generation = 1L)
        assertEquals("Stale generation submission must be dropped", 1, fakeSpeech.submittedEvents.size)

        // Submission for active generation 2L succeeds cleanly
        val activeGen2Alert = alertGen1.copy(trackId = 2)
        arbitrator.submitForGeneration(listOf(activeGen2Alert), generation = 2L)
        assertEquals(2, fakeSpeech.submittedEvents.size)
        assertEquals("obstacle_gen_2", fakeSpeech.submittedEvents.last().sessionId)
        assertFalse(fakeSpeech.stoppedSources.contains(SpeechSource.SOS))
    }
}
