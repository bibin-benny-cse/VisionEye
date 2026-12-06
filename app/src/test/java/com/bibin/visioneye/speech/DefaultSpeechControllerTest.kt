package com.bibin.visioneye.speech

import android.speech.tts.TextToSpeech
import com.bibin.visioneye.core.mode.VisionMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Deterministic JVM unit tests for [DefaultSpeechController], verifying:
 * - Unique utterance ID generation & strict callback correlation
 * - Unrelated, stale, and post-interruption callbacks ignored
 * - 5-tier priority ordering and explicit preemption boundaries
 * - Non-interruptibility of IMMEDIATE_SAFETY by lower priorities
 * - Deduplication vs intentional repeat preservation
 * - Event expiration (TTL) & bounded pending queue eviction
 * - Mode-transition queue cleanup & stale session/mode rejection
 * - Engine initialization failure & speak() failure handling
 * - Independent completed / interrupted / cancelled / error callbacks
 * - Watchdog recovery when TTS completion callback never arrives
 * - Voice-listening suspension, resume, and safety-interruption signaling
 * - Privacy-safe diagnostics
 */
class DefaultSpeechControllerTest {

    private lateinit var fakeEngine: FakeSpeechEngine
    private lateinit var fakeScheduler: ManualScheduledExecutorService
    private lateinit var controller: DefaultSpeechController
    private var nowMs: Long = 10_000L

    @Before
    fun setup() {
        nowMs = 10_000L
        fakeEngine = FakeSpeechEngine()
        fakeScheduler = ManualScheduledExecutorService()
        controller = DefaultSpeechController(
            speechEngine = fakeEngine,
            initialMode = VisionMode.NAVIGATE,
            clock = { nowMs },
            dedupWindowMs = 3000L,
            maxPendingQueueSize = 4,
            scheduler = fakeScheduler
        )
        fakeEngine.triggerReady()
    }

    @After
    fun teardown() {
        controller.shutdown()
    }

    @Test
    fun uniqueUtteranceIdsGeneratedPerSubmission() {
        val r1 = controller.submit(
            SpeechEvent(message = "First alert", source = SpeechSource.OBSTACLE)
        )
        fakeEngine.completeActive()
        val r2 = controller.submit(
            SpeechEvent(message = "Second alert", source = SpeechSource.OBSTACLE)
        )

        assertNotEquals(r1.eventId, r2.eventId)
        assertEquals(2, fakeEngine.spokenCalls.map { it.utteranceId }.toSet().size)
    }

    @Test
    fun completionCallbackAdvancesPendingQueueAndNotifiesCorrectListener() {
        val completedIds = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceCompleted(utteranceId: String) {
                completedIds.add(utteranceId)
            }
        })

        val first = controller.submit(
            SpeechEvent(message = "Chair ahead", source = SpeechSource.OBSTACLE)
        )
        val second = controller.submit(
            SpeechEvent(message = "Door on left", source = SpeechSource.OBSTACLE)
        )

        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, first.status)
        assertEquals(SpeechSubmissionStatus.QUEUED, second.status)
        assertEquals(1, fakeEngine.spokenCalls.size)

        fakeEngine.completeActive()

        assertEquals(listOf(first.eventId), completedIds)
        assertEquals(2, fakeEngine.spokenCalls.size)
        assertEquals(second.eventId, fakeEngine.spokenCalls[1].utteranceId)
        assertEquals("Door on left", fakeEngine.spokenCalls[1].text)
    }

    @Test
    fun unrelatedAndStaleCallbacksAreIgnoredWithoutAdvancingQueue() {
        val completedIds = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceCompleted(utteranceId: String) {
                completedIds.add(utteranceId)
            }
        })

        val first = controller.submit(
            SpeechEvent(message = "Person ahead", source = SpeechSource.OBSTACLE)
        )
        val second = controller.submit(
            SpeechEvent(message = "Stairs ahead", source = SpeechSource.OBSTACLE)
        )

        // Unrelated TTS engine callbacks must be ignored cleanly
        fakeEngine.listener?.onUtteranceStarted("stale_utt_0")
        fakeEngine.listener?.onUtteranceCompleted("stale_utt_0")
        fakeEngine.listener?.onUtteranceInterrupted("stale_utt_0")
        fakeEngine.listener?.onUtteranceCancelled("stale_utt_0")
        fakeEngine.listener?.onUtteranceError("stale_utt_0", -1)

        assertEquals(1, fakeEngine.spokenCalls.size)
        assertEquals(first.eventId, controller.coordinationState.value.activeUtteranceId)
        assertTrue(completedIds.isEmpty())

        fakeEngine.completeActive()
        assertEquals(listOf(first.eventId), completedIds)
        assertEquals(second.eventId, controller.coordinationState.value.activeUtteranceId)
    }

    @Test
    fun immediateSafetyPreemptsLowerPriorityAndNotifiesInterruption() {
        val interruptedIds = mutableListOf<String>()
        val completedIds = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceInterrupted(utteranceId: String) {
                interruptedIds.add(utteranceId)
            }

            override fun onUtteranceCompleted(utteranceId: String) {
                completedIds.add(utteranceId)
            }
        })

        val normal = controller.submit(
            SpeechEvent(
                message = "Chair on left",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.NORMAL
            )
        )
        val safety = controller.submit(
            SpeechEvent(
                message = "Stop! Vehicle approaching",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.IMMEDIATE_SAFETY
            )
        )

        assertEquals(SpeechSubmissionStatus.PREEMPTED_ACTIVE, safety.status)
        assertEquals(listOf(normal.eventId), interruptedIds)
        assertEquals(safety.eventId, fakeEngine.spokenCalls.last().utteranceId)
        assertEquals(TextToSpeech.QUEUE_FLUSH, fakeEngine.spokenCalls.last().queueMode)

        // Late onDone from the preempted utterance must NOT advance or complete safety speech
        fakeEngine.listener?.onUtteranceCompleted(normal.eventId)
        assertEquals(safety.eventId, controller.coordinationState.value.activeUtteranceId)
        assertTrue(completedIds.isEmpty())
    }

    @Test
    fun lowerPrioritiesCannotInterruptActiveImmediateSafety() {
        val safety = controller.submit(
            SpeechEvent(
                message = "SOS triggered",
                source = SpeechSource.SOS,
                priority = SpeechPriority.IMMEDIATE_SAFETY
            )
        )
        val highAttempt = controller.submit(
            SpeechEvent(
                message = "Turn left",
                source = SpeechSource.NAVIGATION,
                priority = SpeechPriority.HIGH,
                interruptionPolicy = SpeechInterruptionPolicy.FLUSH_NON_CRITICAL
            )
        )
        val normalAttempt = controller.submit(
            SpeechEvent(
                message = "Chair on right",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.NORMAL
            )
        )

        assertEquals(SpeechSubmissionStatus.QUEUED, highAttempt.status)
        assertEquals(SpeechSubmissionStatus.QUEUED, normalAttempt.status)
        assertEquals(safety.eventId, controller.coordinationState.value.activeUtteranceId)
        assertEquals(1, fakeEngine.spokenCalls.size)

        // Completing safety speech dispatches queued HIGH before NORMAL
        fakeEngine.completeActive()
        assertEquals(highAttempt.eventId, controller.coordinationState.value.activeUtteranceId)
        fakeEngine.completeActive()
        assertEquals(normalAttempt.eventId, controller.coordinationState.value.activeUtteranceId)
    }

    @Test
    fun duplicateSuppressionBlocksNonCriticalRepeatWhileIntentionalRepeatAllowed() {
        val r1 = controller.submit(
            SpeechEvent(
                message = "Bench on right",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.BACKGROUND_INFO,
                deduplicationKey = "bench_right"
            )
        )
        fakeEngine.completeActive()

        nowMs += 1000L
        val suppressed = controller.submit(
            SpeechEvent(
                message = "Bench on right",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.BACKGROUND_INFO,
                deduplicationKey = "bench_right"
            )
        )
        assertEquals(SpeechSubmissionStatus.SUPPRESSED_DUPLICATE, suppressed.status)

        // Switch to READ mode so mode-scoped OCR request is active
        controller.onModeChanged(VisionMode.READ, VisionMode.NAVIGATE)

        // Intentional user-requested repeat (e.g. Read OCR re-read) is never suppressed
        val intentional = controller.submit(
            SpeechEvent(
                message = "Exit Sign",
                source = SpeechSource.OCR,
                priority = SpeechPriority.USER_REQUESTED,
                mode = VisionMode.READ,
                deduplicationKey = "ocr_exit",
                isIntentionalRepeat = true
            )
        )
        fakeEngine.completeActive()
        val intentionalAgain = controller.submit(
            SpeechEvent(
                message = "Exit Sign",
                source = SpeechSource.OCR,
                priority = SpeechPriority.USER_REQUESTED,
                mode = VisionMode.READ,
                deduplicationKey = "ocr_exit",
                isIntentionalRepeat = true
            )
        )

        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, r1.status)
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, intentional.status)
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, intentionalAgain.status)
        assertEquals(3, fakeEngine.spokenCalls.size)
    }

    @Test
    fun expiredTtlEventsRejectedAtSubmissionAndPrunedFromQueue() {
        // 1. Submitted already expired
        val expiredNow = controller.submit(
            SpeechEvent(
                message = "Stale cue",
                source = SpeechSource.OBSTACLE,
                createdAtMs = nowMs - 5000L,
                ttlMs = 2000L
            )
        )
        assertEquals(SpeechSubmissionStatus.REJECTED_EXPIRED, expiredNow.status)

        // 2. Active blocks queue while a TTL item expires before dispatch
        controller.submit(
            SpeechEvent(
                message = "First",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.USER_REQUESTED
            )
        )
        controller.submit(
            SpeechEvent(
                message = "Transient cue",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.NORMAL,
                createdAtMs = nowMs,
                ttlMs = 1500L
            )
        )
        val freshQueued = controller.submit(
            SpeechEvent(
                message = "Durable cue",
                source = SpeechSource.NAVIGATION,
                priority = SpeechPriority.BACKGROUND_INFO,
                createdAtMs = nowMs,
                ttlMs = 10_000L
            )
        )

        // Advance past Transient cue's TTL before First completes
        nowMs += 2000L
        fakeEngine.completeActive()

        assertEquals(freshQueued.eventId, controller.coordinationState.value.activeUtteranceId)
        assertEquals("Durable cue", fakeEngine.spokenCalls.last().text)
        assertEquals(2, fakeEngine.spokenCalls.size)
    }

    @Test
    fun boundedQueueDropsLowestPriorityOldestWhenFull() {
        // Active utterance (HIGH so lower/queued items accumulate cleanly in pending queue)
        controller.submit(SpeechEvent(message = "Active", priority = SpeechPriority.HIGH))

        // Fill maxPendingQueueSize = 4
        val bgOld = controller.submit(SpeechEvent(message = "BG1", priority = SpeechPriority.BACKGROUND_INFO))
        controller.submit(SpeechEvent(message = "Normal1", priority = SpeechPriority.NORMAL))
        controller.submit(SpeechEvent(message = "Normal2", priority = SpeechPriority.NORMAL))
        controller.submit(
            SpeechEvent(
                message = "High1",
                priority = SpeechPriority.HIGH,
                interruptionPolicy = SpeechInterruptionPolicy.QUEUE
            )
        )

        assertEquals(4, controller.coordinationState.value.pendingQueueSize)

        // Adding another HIGH item must evict BG1 (lowest priority)
        val high2 = controller.submit(
            SpeechEvent(
                message = "High2",
                priority = SpeechPriority.HIGH,
                interruptionPolicy = SpeechInterruptionPolicy.QUEUE
            )
        )
        assertEquals(SpeechSubmissionStatus.QUEUED, high2.status)
        assertEquals(4, controller.coordinationState.value.pendingQueueSize)

        // Drain queue and confirm BG1 was dropped while HIGH2 speaks
        repeat(4) { fakeEngine.completeActive() }
        val spokenTexts = fakeEngine.spokenCalls.map { it.text }
        assertFalse(spokenTexts.contains(bgOld.eventId))
        assertFalse(spokenTexts.contains("BG1"))
        assertTrue(spokenTexts.contains("High2"))
    }

    @Test
    fun modeTransitionCancelsPreviousNonCriticalAndPreservesImmediateSafety() {
        val cancelledIds = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceCancelled(utteranceId: String) {
                cancelledIds.add(utteranceId)
            }
        })

        val navigateSession = controller.currentSessionIdFor(VisionMode.NAVIGATE)!!

        // 1. Active non-critical utterance from NAVIGATE mode is cancelled on switch to READ
        val activeNav = controller.submit(
            SpeechEvent(
                message = "Chair ahead",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.NORMAL,
                mode = VisionMode.NAVIGATE,
                sessionId = navigateSession
            )
        )
        controller.onModeChanged(VisionMode.READ, VisionMode.NAVIGATE)
        assertTrue(cancelledIds.contains(activeNav.eventId))

        // 2. Switch back to NAVIGATE: critical SOS active with queued NAVIGATE items behind it;
        // switching NAVIGATE -> PEOPLE cancels pending NAVIGATE items while preserving critical SOS.
        controller.onModeChanged(VisionMode.NAVIGATE, VisionMode.READ)
        val navSession2 = controller.currentSessionIdFor(VisionMode.NAVIGATE)!!
        val criticalSos = controller.submit(
            SpeechEvent(
                message = "Obstacle collision imminent",
                source = SpeechSource.SOS,
                priority = SpeechPriority.IMMEDIATE_SAFETY,
                mode = VisionMode.SOS
            )
        )
        val pendingNav = controller.submit(
            SpeechEvent(
                message = "Table on right",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.HIGH,
                mode = VisionMode.NAVIGATE,
                sessionId = navSession2
            )
        )

        // Trigger mode switch NAVIGATE -> PEOPLE
        controller.onModeChanged(VisionMode.PEOPLE, VisionMode.NAVIGATE)

        assertTrue(cancelledIds.contains(pendingNav.eventId))
        // Critical SOS must NOT have been cancelled
        assertFalse(cancelledIds.contains(criticalSos.eventId))
        assertEquals(criticalSos.eventId, controller.coordinationState.value.activeUtteranceId)

        // Late result arriving from inactive NAVIGATE mode or old session is rejected
        val lateResult = controller.submit(
            SpeechEvent(
                message = "Delayed detection",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.HIGH,
                mode = VisionMode.NAVIGATE,
                sessionId = navSession2
            )
        )
        assertEquals(SpeechSubmissionStatus.REJECTED_INACTIVE_MODE, lateResult.status)
    }

    @Test
    fun engineInitFailureAndSpeakFailureHandledSafely() {
        val failingEngine = FakeSpeechEngine()
        val failController = DefaultSpeechController(
            speechEngine = failingEngine,
            initialMode = VisionMode.NAVIGATE,
            clock = { nowMs },
            scheduler = fakeScheduler
        )
        try {
            // Queue before init fails
            val queued = failController.submit(
                SpeechEvent(message = "Pending", source = SpeechSource.MODE)
            )
            assertEquals(SpeechSubmissionStatus.QUEUED_FOR_INIT, queued.status)

            val erroredOnInit = mutableListOf<String>()
            failController.addUtteranceListener(object : SpeechUtteranceListener {
                override fun onUtteranceError(utteranceId: String, errorCode: Int?) {
                    erroredOnInit.add(utteranceId)
                }
            })

            failingEngine.triggerInitFailed("No TTS engine installed")
            assertEquals(TtsStatus.ERROR, failController.ttsStatus.value)
            assertEquals(listOf(queued.eventId), erroredOnInit)

            val rejected = failController.submit(
                SpeechEvent(message = "After init failure", source = SpeechSource.MODE)
            )
            assertEquals(SpeechSubmissionStatus.ENGINE_UNAVAILABLE, rejected.status)
        } finally {
            failController.shutdown()
        }

        // Now test speak() failure on an otherwise initialized engine
        val errored = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceError(utteranceId: String, errorCode: Int?) {
                errored.add(utteranceId)
            }
        })
        fakeEngine.failNextSpeak = true
        val failedSpeak = controller.submit(
            SpeechEvent(message = "Fail once", source = SpeechSource.OBSTACLE)
        )
        val recoveredSpeak = controller.submit(
            SpeechEvent(message = "Recover next", source = SpeechSource.OBSTACLE)
        )

        assertEquals(listOf(failedSpeak.eventId), errored)
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, recoveredSpeak.status)
        assertEquals(recoveredSpeak.eventId, controller.coordinationState.value.activeUtteranceId)
    }

    @Test
    fun errorAndCancelledCallbacksHandledIndependentlyAndAdvanceQueue() {
        val events = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceCompleted(utteranceId: String) { events.add("done:$utteranceId") }
            override fun onUtteranceInterrupted(utteranceId: String) { events.add("int:$utteranceId") }
            override fun onUtteranceCancelled(utteranceId: String) { events.add("cancel:$utteranceId") }
            override fun onUtteranceError(utteranceId: String, errorCode: Int?) { events.add("err:$utteranceId") }
        })

        val first = controller.submit(SpeechEvent(message = "First", source = SpeechSource.OCR, priority = SpeechPriority.USER_REQUESTED))
        val second = controller.submit(SpeechEvent(message = "Second", source = SpeechSource.OCR, priority = SpeechPriority.USER_REQUESTED))

        fakeEngine.failActive(errorCode = TextToSpeech.ERROR_OUTPUT)
        assertEquals(listOf("err:${first.eventId}"), events)
        assertEquals(second.eventId, controller.coordinationState.value.activeUtteranceId)

        fakeEngine.cancelActive()
        assertEquals(listOf("err:${first.eventId}", "cancel:${second.eventId}"), events)
        assertFalse(controller.coordinationState.value.isSpeaking)
    }

    @Test
    fun watchdogTimeoutRecoversStuckUtteranceWithoutDroppingSubsequentSpeech() {
        val erroredIds = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceError(utteranceId: String, errorCode: Int?) {
                erroredIds.add(utteranceId)
            }
        })

        val stuck = controller.submit(SpeechEvent(message = "Hung TTS", source = SpeechSource.OBSTACLE))
        val waiting = controller.submit(SpeechEvent(message = "Next alert", source = SpeechSource.OBSTACLE))

        assertTrue(fakeScheduler.scheduledTasks.isNotEmpty())
        assertEquals(stuck.eventId, controller.coordinationState.value.activeUtteranceId)

        // Fire scheduled watchdog task simulating missing onDone callback
        nowMs += 15_000L
        fakeScheduler.runAllPending()

        assertTrue(erroredIds.contains(stuck.eventId))
        assertEquals(waiting.eventId, controller.coordinationState.value.activeUtteranceId)
        assertEquals("Next alert", fakeEngine.spokenCalls.last().text)
    }

    @Test
    fun voiceListeningSuspensionAndSafetyInterruptionCoordination() {
        val cancelledIds = mutableListOf<String>()
        controller.addUtteranceListener(object : SpeechUtteranceListener {
            override fun onUtteranceCancelled(utteranceId: String) {
                cancelledIds.add(utteranceId)
            }
        })

        // Active non-critical reading stops immediately when voice listening suspends speech
        val activeReading = controller.submit(
            SpeechEvent(message = "Active reading", source = SpeechSource.OCR, priority = SpeechPriority.USER_REQUESTED)
        )

        controller.notifyListeningActive(true)
        controller.suspendNonCriticalSpeech("voice_command")
        assertTrue(cancelledIds.contains(activeReading.eventId))
        assertTrue(controller.coordinationState.value.nonCriticalSpeechSuspended)

        val suppressedBg = controller.submit(
            SpeechEvent(
                message = "Bench nearby",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.BACKGROUND_INFO
            )
        )
        assertEquals(SpeechSubmissionStatus.SUPPRESSED_LISTENING, suppressedBg.status)

        val suppressedNav = controller.submit(
            SpeechEvent(
                message = "Turn right in 10 meters",
                source = SpeechSource.NAVIGATION,
                priority = SpeechPriority.HIGH
            )
        )
        assertEquals(SpeechSubmissionStatus.SUPPRESSED_LISTENING, suppressedNav.status)
        assertEquals(1, fakeEngine.spokenCalls.size) // Only Active reading spoke before listening started

        // Safety alert MUST bypass voice suspension and signal safetyInterruptedListening
        val urgent = controller.submit(
            SpeechEvent(
                message = "Stop! Car approaching",
                source = SpeechSource.OBSTACLE,
                priority = SpeechPriority.IMMEDIATE_SAFETY
            )
        )
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, urgent.status)
        assertTrue(controller.coordinationState.value.safetyInterruptedListening)

        controller.acknowledgeSafetyInterruption()
        assertFalse(controller.coordinationState.value.safetyInterruptedListening)

        // Ending voice listening and resuming allows normal speech again cleanly
        fakeEngine.completeActive()
        controller.notifyListeningActive(false)
        controller.resumeNonCriticalSpeech()
        assertFalse(controller.coordinationState.value.nonCriticalSpeechSuspended)

        val resumedSpeech = controller.submit(
            SpeechEvent(
                message = "Ready for commands",
                source = SpeechSource.VOICE,
                priority = SpeechPriority.NORMAL
            )
        )
        assertEquals(SpeechSubmissionStatus.SPOKEN_IMMEDIATELY, resumedSpeech.status)
        assertEquals(resumedSpeech.eventId, controller.coordinationState.value.activeUtteranceId)
    }

    @Test
    fun diagnosticsTrackCountsWithoutLeakingSensitiveText() {
        val sensitiveText = "Jane Doe INR 500 Secret Address 123 Main St"
        controller.submit(
            SpeechEvent(
                message = sensitiveText,
                source = SpeechSource.PEOPLE,
                priority = SpeechPriority.USER_REQUESTED
            )
        )
        fakeEngine.completeActive()

        val diag = controller.diagnostics.value
        assertEquals(1L, diag.acceptedCount)
        assertEquals(1L, diag.completedCount)
        assertEquals(SpeechSource.PEOPLE, diag.lastEventSource)
        assertFalse(diag.toString().contains("Jane Doe"))
        assertFalse(diag.toString().contains("Secret Address"))
        assertNull(controller.coordinationState.value.activeUtteranceId)
    }

    private class FakeSpeechEngine : SpeechEngine {
        data class SpokenCall(val text: String, val queueMode: Int, val utteranceId: String)

        var listener: SpeechEngineListener? = null
        val spokenCalls = mutableListOf<SpokenCall>()
        var failNextSpeak: Boolean = false
        private var ready = false
        private var activeId: String? = null

        override fun initialize(listener: SpeechEngineListener) {
            this.listener = listener
        }

        fun triggerReady() {
            ready = true
            listener?.onEngineReady()
        }

        fun triggerInitFailed(reason: String) {
            ready = false
            listener?.onEngineInitFailed(reason)
        }

        override fun speak(text: String, queueMode: Int, utteranceId: String): Boolean {
            if (!ready) return false
            if (failNextSpeak) {
                failNextSpeak = false
                return false
            }
            activeId = utteranceId
            spokenCalls.add(SpokenCall(text, queueMode, utteranceId))
            listener?.onUtteranceStarted(utteranceId)
            return true
        }

        override fun stop(): Boolean {
            activeId = null
            return true
        }

        override fun setSpeechRate(rate: Float) {}
        override fun setPitch(pitch: Float) {}
        override fun shutdown() {
            ready = false
            activeId = null
        }

        fun completeActive() {
            val id = activeId ?: return
            activeId = null
            listener?.onUtteranceCompleted(id)
        }

        fun failActive(errorCode: Int = -1) {
            val id = activeId ?: return
            activeId = null
            listener?.onUtteranceError(id, errorCode)
        }

        fun cancelActive() {
            val id = activeId ?: return
            activeId = null
            listener?.onUtteranceCancelled(id)
        }
    }

    private class ManualScheduledExecutorService : ScheduledExecutorService {
        val scheduledTasks = mutableListOf<ManualFuture>()
        private var isShutdownFlag = false

        class ManualFuture(private val runnable: Runnable) : ScheduledFuture<Any?> {
            var cancelled = false
            var done = false
            fun runIfActive() {
                if (!cancelled && !done) {
                    done = true
                    runnable.run()
                }
            }
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                if (done) return false
                cancelled = true
                return true
            }
            override fun isCancelled(): Boolean = cancelled
            override fun isDone(): Boolean = done || cancelled
            override fun get(): Any? = null
            override fun get(timeout: Long, unit: TimeUnit): Any? = null
            override fun getDelay(unit: TimeUnit): Long = 0L
            override fun compareTo(other: java.util.concurrent.Delayed): Int = 0
        }

        fun runAllPending() {
            val snapshot = scheduledTasks.toList()
            scheduledTasks.clear()
            snapshot.forEach { it.runIfActive() }
        }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            val future = ManualFuture(command)
            scheduledTasks.add(future)
            return future
        }

        override fun <V : Any?> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> {
            throw UnsupportedOperationException()
        }
        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> {
            throw UnsupportedOperationException()
        }
        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            throw UnsupportedOperationException()
        }
        override fun shutdown() { isShutdownFlag = true; scheduledTasks.clear() }
        override fun shutdownNow(): MutableList<Runnable> { shutdown(); return mutableListOf() }
        override fun isShutdown(): Boolean = isShutdownFlag
        override fun isTerminated(): Boolean = isShutdownFlag
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun <T : Any?> submit(task: Callable<T>): java.util.concurrent.Future<T> = throw UnsupportedOperationException()
        override fun <T : Any?> submit(task: Runnable, result: T): java.util.concurrent.Future<T> = throw UnsupportedOperationException()
        override fun submit(task: Runnable): java.util.concurrent.Future<*> = throw UnsupportedOperationException()
        override fun <T : Any?> invokeAll(tasks: MutableCollection<out Callable<T>>): MutableList<java.util.concurrent.Future<T>> = throw UnsupportedOperationException()
        override fun <T : Any?> invokeAll(tasks: MutableCollection<out Callable<T>>, timeout: Long, unit: TimeUnit): MutableList<java.util.concurrent.Future<T>> = throw UnsupportedOperationException()
        override fun <T : Any?> invokeAny(tasks: MutableCollection<out Callable<T>>): T = throw UnsupportedOperationException()
        override fun <T : Any?> invokeAny(tasks: MutableCollection<out Callable<T>>, timeout: Long, unit: TimeUnit): T = throw UnsupportedOperationException()
        override fun execute(command: Runnable) { command.run() }
    }
}
