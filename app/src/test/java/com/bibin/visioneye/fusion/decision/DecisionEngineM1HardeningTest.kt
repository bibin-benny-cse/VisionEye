package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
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
 * M1.1 hardening regression tests covering mutable track identity removal, monotonic
 * elapsed-time alert intervals, and generation-scoped obstacle speech cancellation.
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
    }

    @Test
    fun trackedObject_disappearedTracksEvictedCleanlyAfterMutationAcrossFrames() {
        val engine = DefaultDecisionEngine(
            config = DecisionConfig(
                cooldownPeriodMs = 3_000L,
                minFramesBeforeAlert = 2,
                maxTrackAgeMs = 1_000L
            )
        )

        // Frame 1 & Frame 2 with shifting box position (mutating TrackedObject fields in place)
        engine.process(
            detections = listOf(Detection("person", 0.90f, BoundingBox(0.20f, 0.20f, 0.45f, 0.70f))),
            timestampMs = 1_000L,
            elapsedNowMs = 10_000L
        )
        engine.process(
            detections = listOf(Detection("person", 0.91f, BoundingBox(0.22f, 0.21f, 0.47f, 0.72f))),
            timestampMs = 1_200L,
            elapsedNowMs = 10_200L
        )
        assertEquals(1, engine.getActiveTracks().size)

        // Frame 3..N empty: track disappears and must be cleanly evicted after maxTrackAgeMs (1000ms)
        engine.process(detections = emptyList(), timestampMs = 2_300L, elapsedNowMs = 11_300L)
        assertTrue(
            "Expired mutated track must be cleanly removed without leaking in hash collections",
            engine.getActiveTracks().isEmpty()
        )
    }

    @Test
    fun decisionEngine_elapsedCooldownUnaffectedByBackwardWallClockJump() {
        val engine = DefaultDecisionEngine(
            config = DecisionConfig(
                cooldownPeriodMs = 3_000L,
                minFramesBeforeAlert = 1,
                maxTrackAgeMs = 2_000L
            )
        )
        val det = listOf(Detection("chair", 0.92f, BoundingBox(0.30f, 0.30f, 0.65f, 0.75f)))

        val first = engine.process(det, timestampMs = 1_700_000_010_000L, elapsedNowMs = 5_000L)
        assertEquals("Should emit initial alert", "Chair ahead.", first.newAlertEvent?.message)

        // Wall clock jumps BACKWARDS by 10 minutes, monotonic elapsed advances by only 1000ms (< 3000ms cooldown)
        val duringCooldown = engine.process(det, timestampMs = 1_699_999_400_000L, elapsedNowMs = 6_000L)
        assertNull("Alert must stay suppressed until monotonic cooldown expires", duringCooldown.newAlertEvent)

        // Monotonic elapsed passes 3000ms cooldown (8_500L - 5_000L = 3_500ms) -> alert allowed again
        val afterCooldown = engine.process(det, timestampMs = 1_699_999_402_500L, elapsedNowMs = 8_500L)
        assertEquals("Chair ahead.", afterCooldown.newAlertEvent?.message)
    }

    @Test
    fun speechEventArbitrator_generationInvalidationCancelsOnlyObstaclesAndRejectsStaleSubmissions() {
        val fakeSpeech = FakeSpeechController()
        val arbitrator = DefaultSpeechEventArbitrator(fakeSpeech)

        val alertGen1 = AlertCandidate(
            id = "gen1_person",
            label = "person",
            message = "Person ahead.",
            priority = AlertPriority.IMMEDIATE_OBSTACLE,
            proximityLevel = ProximityLevel.NEAR,
            direction = Direction.AHEAD,
            deduplicationKey = "person_near_ahead"
        )
        arbitrator.submitForGeneration(listOf(alertGen1), generation = 1L)
        assertEquals(1, fakeSpeech.submittedEvents.size)
        assertEquals("obstacle_gen_1", fakeSpeech.submittedEvents.first().sessionId)

        // Advance generation -> cancels only SpeechSource.OBSTACLE (preserves SOS and other modes)
        arbitrator.invalidateGeneration(newGeneration = 2L, stopActiveSpeech = true)
        assertEquals(listOf(SpeechSource.OBSTACLE), fakeSpeech.stoppedSources)
        assertEquals("Global stop must never be called on obstacle generation reset", 0, fakeSpeech.globalStopCalls)

        // Stale submission with old generation 1L is silently discarded
        val staleGen1Alert = alertGen1.copy(id = "gen1_stale", deduplicationKey = "stale_key")
        arbitrator.submitForGeneration(listOf(staleGen1Alert), generation = 1L)
        assertEquals("Stale generation submission must be dropped", 1, fakeSpeech.submittedEvents.size)

        // Submission for active generation 2L succeeds cleanly
        val activeGen2Alert = alertGen1.copy(id = "gen2_person", deduplicationKey = "person_near_ahead_gen2")
        arbitrator.submitForGeneration(listOf(activeGen2Alert), generation = 2L)
        assertEquals(2, fakeSpeech.submittedEvents.size)
        assertEquals("obstacle_gen_2", fakeSpeech.submittedEvents.last().sessionId)
        assertFalse(fakeSpeech.stoppedSources.contains(SpeechSource.SOS))
    }
}
