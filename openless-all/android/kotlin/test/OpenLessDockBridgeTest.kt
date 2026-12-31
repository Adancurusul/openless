package com.openless.app

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenLessDockBridgeTest {

    @Test
    fun protocolConstantsMatchOpenLessDockContract() {
        assertEquals("com.openless.dock", OpenLessDockBridgeProtocol.DOCK_PACKAGE)
        assertEquals("com.openless.dock.permission.DOCK_BRIDGE", OpenLessDockBridgeProtocol.PERMISSION_DOCK_BRIDGE)
        assertEquals("com.openless.app.action.DOCK_TOGGLE_DICTATION", OpenLessDockBridgeProtocol.ACTION_DOCK_TOGGLE)
        assertEquals("com.openless.app.action.DOCK_START_DICTATION", OpenLessDockBridgeProtocol.ACTION_DOCK_START)
        assertEquals("com.openless.app.action.DOCK_STOP_DICTATION", OpenLessDockBridgeProtocol.ACTION_DOCK_STOP)
        assertEquals("com.openless.app.action.DOCK_CANCEL_DICTATION", OpenLessDockBridgeProtocol.ACTION_DOCK_CANCEL)
        assertEquals("com.openless.app.action.DOCK_VOICE_POLISH", OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH)
        assertEquals("com.openless.dock.action.OPENLESS_STATE_CHANGED", OpenLessDockBridgeProtocol.ACTION_STATE_CHANGED)
        assertEquals("state", OpenLessDockBridgeProtocol.EXTRA_STATE)
        assertEquals("sessionId", OpenLessDockBridgeProtocol.EXTRA_SESSION_ID)
        assertEquals(OpenLessDockBridgeProtocol.STATE_PROCESSING, OpenLessDockBridgeProtocol.mapCapsuleState("processing"))

        assertTrue(OpenLessDockBridgeProtocol.isValidCommandSessionId(OpenLessDockBridgeProtocol.ACTION_DOCK_START, 1L))
        assertFalse(OpenLessDockBridgeProtocol.isValidCommandSessionId(OpenLessDockBridgeProtocol.ACTION_DOCK_START, 0L))
        assertFalse(OpenLessDockBridgeProtocol.isValidCommandSessionId(OpenLessDockBridgeProtocol.ACTION_DOCK_STOP, -5L))
        assertFalse(OpenLessDockBridgeProtocol.isValidCommandSessionId(OpenLessDockBridgeProtocol.ACTION_DOCK_CANCEL, Long.MAX_VALUE))
        assertFalse(
            OpenLessDockBridgeProtocol.isValidCommandSessionId(
                OpenLessDockBridgeProtocol.ACTION_DOCK_START,
                OpenLessDockBridgeProtocol.MAX_INCOMING_SESSION_ID,
            ),
        )
        // Auto-allocated IDs in [MAX_INCOMING_SESSION_ID, MAX_VALID_SESSION_ID) remain stoppable/cancellable
        assertTrue(
            OpenLessDockBridgeProtocol.isValidCommandSessionId(
                OpenLessDockBridgeProtocol.ACTION_DOCK_STOP,
                OpenLessDockBridgeProtocol.MAX_INCOMING_SESSION_ID,
            ),
        )
        assertTrue(
            OpenLessDockBridgeProtocol.isValidCommandSessionId(
                OpenLessDockBridgeProtocol.ACTION_DOCK_CANCEL,
                OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID - 1L,
            ),
        )
        assertFalse(
            OpenLessDockBridgeProtocol.isValidCommandSessionId(
                OpenLessDockBridgeProtocol.ACTION_DOCK_STOP,
                OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID,
            ),
        )
        assertTrue(OpenLessDockBridgeProtocol.isValidCommandSessionId(OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH, 0L))
        assertFalse(OpenLessDockBridgeProtocol.isValidCommandSessionId("com.evil.OTHER", 1L))
    }

    @Test
    fun authRejectsPermissionSquattingForeignPackagesAndUnknownApi34Uid() {
        val myUid = 10200
        val dockUid = 10205

        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.openless.dock",
                dockUid = dockUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = false,
            ),
        )
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.openless.dock",
                dockUid = dockUid,
                dockSignatureMatched = false,
                bridgePermissionOwnedByDock = true,
            ),
        )
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = -1,
                sentFromPackage = "com.openless.dock",
                dockUid = dockUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
        // UID mismatch (even when sentFromPackage claims com.openless.dock or sentFromUid == myUid) is rejected
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = myUid,
                sentFromPackage = "com.openless.dock",
                dockUid = dockUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.evil.spoof",
                dockUid = dockUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
        assertTrue(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.openless.dock",
                dockUid = dockUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
        assertTrue(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 33,
                sentFromUid = -1,
                sentFromPackage = null,
                dockUid = dockUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
    }

    @Test
    fun stateTrackerPreservesDockSessionIdDeduplicatesFramesAndIsolatesStaleStops() {
        val tracker = OpenLessDockBridgeStateTracker()

        assertEquals(7L, tracker.beginDockSession(7L))
        assertTrue(tracker.isRecordingOrProcessing())
        assertTrue(tracker.isDockOwnedSession())
        assertFalse(tracker.isForeignMirroredSession(7L))

        assertEquals("recording" to 7L, tracker.onCapsuleState("recording", "uuid-a"))
        assertNull(tracker.onCapsuleState("recording", "uuid-a"))
        assertNull(tracker.onCapsuleState("starting", "uuid-a"))

        assertFalse(tracker.matchesStopOrCancelSession(6L))
        assertTrue(tracker.matchesStopOrCancelSession(7L))

        // Explicit processing phase emission preserves session ID and advances phase rank
        assertEquals("processing" to 7L, tracker.emitPhaseForSession("processing", 7L))
        assertEquals("processing", tracker.currentPhaseState())
        assertNull(tracker.onCapsuleState("polishing", "uuid-a"))
        assertNull(tracker.onCapsuleState("recording", "uuid-a"))

        assertEquals("idle" to 7L, tracker.onCapsuleState("done", "uuid-a"))
        assertNull(tracker.onCapsuleState("idle", "uuid-a"))
        assertFalse(tracker.isRecordingOrProcessing())

        // OpenLess-initiated dictation allocates strictly monotonic numeric ID > 7 (8L) and is foreign-mirrored
        assertEquals("recording" to 8L, tracker.onCapsuleState("recording", "uuid-b"))
        assertTrue(tracker.isForeignMirroredSession(8L))
        assertEquals("processing" to 8L, tracker.onCapsuleState("transcribing", "uuid-b"))
        assertEquals("idle" to 8L, tracker.onCapsuleState("cancelled", "uuid-b"))
        assertEquals(0L, tracker.activeSessionId())
    }

    @Test
    fun retiredNativeUuidCannotResurrectOrReplaceActiveSession() {
        val tracker = OpenLessDockBridgeStateTracker()
        assertEquals("recording" to 1L, tracker.onCapsuleState("recording", "uuid-a"))
        assertEquals("idle" to 1L, tracker.onCapsuleState("done", "uuid-a"))
        assertEquals("recording" to 2L, tracker.onCapsuleState("recording", "uuid-b"))

        // Delayed frame for retired uuid-a must be dropped without displacing uuid-b
        assertNull(tracker.onCapsuleState("recording", "uuid-a"))
        assertEquals(2L, tracker.activeSessionId())
        assertTrue(tracker.matchesStopOrCancelSession(2L))
    }

    @Test
    fun terminalIdleForOtherSessionDoesNotClearActiveSession() {
        val tracker = OpenLessDockBridgeStateTracker()
        assertEquals(8L, tracker.beginDockSession(8L))
        assertEquals("recording" to 8L, tracker.emitPhaseForSession("recording", 8L))

        // Reporting idle for older session 7 must NOT clear active session 8
        assertEquals("idle" to 7L, tracker.emitTerminalIdle(7L))
        assertEquals(8L, tracker.activeSessionId())
        assertTrue(tracker.isRecordingOrProcessing())
        assertFalse(tracker.matchesStopOrCancelSession(7L))
        assertTrue(tracker.matchesStopOrCancelSession(8L))
    }

    @Test
    fun immediateCancelBeforeQueuedStartRecordsPersistentAbortTombstone() {
        val tracker = OpenLessDockBridgeStateTracker()
        assertEquals(7L, tracker.reserveDockStart(7L))
        assertTrue(tracker.isPendingStartReservation(7L))
        // Pending start reservation must NEVER report live recording phase or force snapshot before service begins
        assertEquals(OpenLessDockBridgeProtocol.STATE_IDLE, tracker.currentLivePhaseState())
        assertNull(tracker.forceCurrentPhaseSnapshot())
        // Foreign capsule frame arriving during reservation must NOT consume or adopt the reservation
        assertNull(tracker.onCapsuleState("recording", "uuid-foreign"))
        assertTrue(tracker.isPendingStartReservation(7L))

        // CANCEL arrives in receiver before OpenLessOverlayService runs queued START(7)
        assertTrue(tracker.markPendingStartAborted(7L))
        assertFalse(tracker.isRecordingOrProcessing())
        // Tombstone is non-consuming so duplicate queued START(7) intents are all aborted
        assertTrue(tracker.isStartAborted(7L))
        assertTrue(tracker.isStartAborted(7L))
        assertTrue(tracker.consumeAbortedStart(7L))
        assertTrue(tracker.consumeAbortedStart(7L))

        // Terminating a live Dock session also tombstones that ID against queued POLISH/START/TOGGLE replay
        assertEquals(9L, tracker.beginDockSession(9L))
        assertEquals("idle" to 9L, tracker.emitTerminalIdle(9L))
        assertTrue(tracker.isStartAborted(9L))
        // Even reserveDockStart must never erase an existing tombstone
        tracker.reserveDockStart(9L)
        assertTrue(tracker.isStartAborted(9L))
    }

    @Test
    fun uncorrelatedTerminalCapsuleFramesNeverClearLiveDockSession() {
        val tracker = OpenLessDockBridgeStateTracker()
        assertEquals(12L, tracker.beginDockSession(12L))
        // Delayed idle from an unrelated prior UUID before session 12's own frame must be dropped
        assertNull(tracker.onCapsuleState("idle", "uuid-unrelated"))
        assertEquals(12L, tracker.activeSessionId())
        assertTrue(tracker.isDockOwnedSession())

        // Once bound to canonical native UUID, UUID-less or foreign UUID frames must NEVER displace session 12
        tracker.bindNativeSessionUuid(12L, "uuid-live-12")
        assertNull(tracker.onCapsuleState("idle", null))
        assertNull(tracker.onCapsuleState("recording", "uuid-foreign-unseen"))
        assertEquals(12L, tracker.activeSessionId())
        assertTrue(tracker.isDockOwnedSession())
        assertTrue(tracker.matchesStopOrCancelSession(12L))
        // Matching UUID terminal frame cleanly finishes session 12 and tombstones ID 12 against replay
        assertEquals("idle" to 12L, tracker.onCapsuleState("done", "uuid-live-12"))
        assertEquals(0L, tracker.activeSessionId())
        assertTrue(tracker.isStartAborted(12L))

        // Monotonic floor keeps old retired IDs blocked even after > 64 subsequent sessions
        for (sid in 20L..100L) {
            tracker.emitTerminalIdle(sid)
        }
        assertTrue(tracker.isStartAborted(12L))
        assertTrue(tracker.isStartAborted(20L))

        // Eviction NEVER drops a low ID uncovered by floor when cancelling a low ID after 64+ higher IDs
        val t2 = OpenLessDockBridgeStateTracker()
        for (sid in 2L..66L) {
            t2.emitTerminalIdle(sid)
        }
        t2.reserveDockStart(1L)
        assertTrue(t2.markPendingStartAborted(1L))
        // Native Dock start awaiting authoritative UUID confirmation must ignore BOTH UUID-less and foreign UUID frames,
        // and must NEVER advertise recording via currentLivePhaseState/forceCurrentPhaseSnapshot before UUID binding.
        val t3 = OpenLessDockBridgeStateTracker()
        assertEquals(7L, t3.beginDockSession(7L, requiresNativeUuid = true))
        assertEquals(OpenLessDockBridgeProtocol.STATE_IDLE, t3.currentLivePhaseState())
        assertNull(t3.forceCurrentPhaseSnapshot())
        assertNull(t3.emitPhaseForSession("recording", 7L))
        assertNull(t3.onCapsuleState("idle", null))
        assertNull(t3.onCapsuleState("recording", "uuid-foreign-hijack"))
        assertNull(t3.onCapsuleState("idle", "uuid-foreign-hijack"))
        assertEquals(7L, t3.activeSessionId())
        assertFalse(t3.isStartAborted(7L))
        t3.bindNativeSessionUuid(7L, "uuid-authoritative-7")
        assertEquals("recording" to 7L, t3.onCapsuleState("recording", "uuid-authoritative-7"))
        assertEquals("recording" to 7L, t3.forceCurrentPhaseSnapshot())
        assertEquals("idle" to 7L, t3.onCapsuleState("done", "uuid-authoritative-7"))

        // Legacy Dock start awaiting first UUID-bearing frame ignores delayed UUID-less "idle"/"done",
        // while immediately terminating cleanly on an unretired startup "error"/"cancelled" (with or without UUID).
        val t4 = OpenLessDockBridgeStateTracker()
        assertEquals(15L, t4.beginDockSession(15L, requiresNativeUuid = false))
        assertNull(t4.onCapsuleState("idle", null))
        assertNull(t4.onCapsuleState("done", null))
        assertEquals(15L, t4.activeSessionId())
        assertFalse(t4.isStartAborted(15L))
        assertEquals("idle" to 15L, t4.onCapsuleState("error", "uuid-legacy-startup-err-15"))
        assertEquals(0L, t4.activeSessionId())
        assertTrue(t4.isStartAborted(15L))
        // Retired startup-error UUID cannot resurrect as a foreign session
        assertNull(t4.onCapsuleState("recording", "uuid-legacy-startup-err-15"))

        // Pre-bind native termination explicitly retiring UUID prevents delayed recording resurrection
        val t5 = OpenLessDockBridgeStateTracker()
        assertEquals(16L, t5.beginDockSession(16L, requiresNativeUuid = true))
        t5.retireNativeSessionUuid("uuid-native-prebind-cancelled")
        assertEquals("idle" to 16L, t5.emitTerminalIdle(16L))
        assertNull(t5.onCapsuleState("recording", "uuid-native-prebind-cancelled"))
        assertEquals(0L, t5.activeSessionId())

        // Overlay-originated native termination clears active foreign mirrored session cleanly without stranding
        val t6 = OpenLessDockBridgeStateTracker()
        assertEquals("recording" to 1L, t6.onCapsuleState("recording", "uuid-overlay-foreign"))
        assertTrue(t6.isForeignMirroredSession(1L))
        assertEquals("idle" to 1L, t6.emitTerminalIdleForNativeUuid("uuid-overlay-foreign"))
        assertEquals(0L, t6.activeSessionId())
        assertFalse(t6.isForeignMirroredSession(0L))
        assertFalse(t6.isStartAborted(1L))
        // Late capsule frames for the completed overlay session are dropped and never resurrect it
        assertNull(t6.onCapsuleState("done", "uuid-overlay-foreign"))
        assertNull(t6.onCapsuleState("recording", "uuid-overlay-foreign"))
        assertEquals(0L, t6.activeSessionId())
    }

    @Test
    fun foreignMirroredSessionCompletionDoesNotBlockDockCommandSessionIds() {
        val tracker = OpenLessDockBridgeStateTracker()
        // OpenLess-initiated foreign session locally allocates numeric ID 1 and completes
        assertEquals("recording" to 1L, tracker.onCapsuleState("recording", "uuid-foreign-1"))
        assertTrue(tracker.isForeignMirroredSession(1L))
        assertEquals("idle" to 1L, tracker.onCapsuleState("done", "uuid-foreign-1"))
        // Must NOT tombstone ID 1 in Dock's command namespace
        assertFalse(tracker.isStartAborted(1L))
        assertEquals(1L, tracker.reserveDockStart(1L))
        assertTrue(tracker.isPendingStartReservation(1L))
        // Explicit out-of-order STOP(2) while idle still tombstones Dock ID 2
        tracker.markSessionAbortedIfInactive(2L)
        assertTrue(tracker.isStartAborted(2L))
        // Must never tombstone the currently active session ID 1
        tracker.markSessionAbortedIfInactive(1L)
        assertFalse(tracker.isStartAborted(1L))
    }

    @Test
    fun mismatchedCancelBehindActiveSessionRemainsBoundedAndBlocksDelayedStart() {
        val tracker = OpenLessDockBridgeStateTracker()
        assertEquals(10L, tracker.beginDockSession(10L))
        // Out-of-order CANCEL(11..210) while session 10 is active must stay strictly bounded <= 64
        // and keep every single cancelled future ID blocked without aborting active session 10.
        for (futureId in 11L..210L) {
            assertFalse(tracker.matchesStopOrCancelSession(futureId))
            tracker.markSessionAbortedIfInactive(futureId)
        }
        assertTrue(tracker.abortedStartCacheSize() <= 64)
        assertFalse(tracker.isStartAborted(10L))
        assertTrue(tracker.isStartAborted(11L))
        assertTrue(tracker.isStartAborted(100L))
        assertTrue(tracker.isStartAborted(210L))
        // After session 10 ends, delayed START(11) is still rejected
        assertEquals("idle" to 10L, tracker.emitTerminalIdle(10L))
        assertTrue(tracker.isStartAborted(11L))
        assertTrue(tracker.isStartAborted(210L))

        // Failed broadcast rollback restores deduplication retryability
        val retryTracker = OpenLessDockBridgeStateTracker()
        assertEquals(30L, retryTracker.beginDockSession(30L))
        assertEquals("recording" to 30L, retryTracker.emitPhaseForSession("recording", 30L))
        assertNull(retryTracker.emitPhaseForSession("recording", 30L))
        retryTracker.rollbackEmission("recording", 30L)
        assertEquals("recording" to 30L, retryTracker.emitPhaseForSession("recording", 30L))

        // Auto-allocation (POLISH(0) or foreign mirrored capture) never reuses a cancelled ID,
        // and emitTerminalIdle never clears a live foreign mirrored session.
        val allocTracker = OpenLessDockBridgeStateTracker()
        assertEquals(1L, allocTracker.beginDockSession(1L))
        allocTracker.markSessionAbortedIfInactive(2L)
        assertEquals("idle" to 1L, allocTracker.emitTerminalIdle(1L))
        val allocatedPolishId = allocTracker.reserveDockStart(0L)
        assertTrue(allocatedPolishId > 2L)
        assertFalse(allocTracker.isStartAborted(allocatedPolishId))
        assertEquals("idle" to allocatedPolishId, allocTracker.emitTerminalIdle(allocatedPolishId))

        val foreignEmission = allocTracker.onCapsuleState("recording", "uuid-foreign-alloc")
        assertNotNull(foreignEmission)
        val foreignId = foreignEmission!!.second
        assertTrue(foreignId > allocatedPolishId)
        assertFalse(allocTracker.isStartAborted(foreignId))
        // Dock command-path emitTerminalIdle must never clear a live foreign mirrored session
        assertNull(allocTracker.emitTerminalIdle(foreignId))
        assertNull(allocTracker.emitTerminalIdle(0L))
        assertEquals(foreignId, allocTracker.activeSessionId())
        assertTrue(allocTracker.isForeignMirroredSession(foreignId))

        // Foreign-session STOP/CANCEL explicitly tombstones its ID so delayed START(foreignId) cannot execute after completion
        allocTracker.markForeignStopOrCancelAborted(foreignId)
        assertEquals(foreignId, allocTracker.activeSessionId())
        assertEquals("idle" to foreignId, allocTracker.onCapsuleState("done", "uuid-foreign-alloc"))
        assertTrue(allocTracker.isStartAborted(foreignId))

        // Repeated command-path emitTerminalIdle always re-emits idle so Dock can recover a missed broadcast
        assertEquals("idle" to 42L, allocTracker.emitTerminalIdle(42L))
        assertEquals("idle" to 42L, allocTracker.emitTerminalIdle(42L))

        // Backend snapshot parsing and suppression of stale unbound legacy cancel while newer session B is live
        val parsedActive = OpenLessDockBridgeProtocol.parseLegacyBackendDictationSnapshot(
            """{"ok":true,"payload":{"dictation":{"phase":"starting","sessionId":"uuid-session-b"}}}""",
        )
        assertEquals("starting" to "uuid-session-b", parsedActive)
        assertTrue(OpenLessDockBridgeProtocol.isActiveLegacyDictationPhase(parsedActive!!.first))
        assertFalse(OpenLessDockBridgeProtocol.isActiveLegacyDictationPhase("cancelled"))

        val staleCancelTracker = OpenLessDockBridgeStateTracker()
        assertEquals(50L, staleCancelTracker.beginDockSession(50L, requiresNativeUuid = false))
        assertNull(
            staleCancelTracker.onCapsuleState(
                rawState = "cancelled",
                nativeSessionUuid = "uuid-stale-session-a",
                allowUnboundLegacyAbort = false,
            ),
        )
        assertEquals(50L, staleCancelTracker.activeSessionId())
        assertFalse(staleCancelTracker.isStartAborted(50L))

        // Burst of 100 valid high STOPs near MAX_VALID_SESSION_ID must NOT poison allocator or floor
        val highStopTracker = OpenLessDockBridgeStateTracker()
        for (offset in 1L..100L) {
            val highId = OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID - offset
            assertEquals("idle" to highId, highStopTracker.emitTerminalIdle(highId))
        }
        val freshAllocated = highStopTracker.reserveDockStart(0L)
        assertTrue(freshAllocated in 1L until OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID)
        assertFalse(highStopTracker.isStartAborted(freshAllocated))
    }

    @Test
    fun overlayProducerBindingAllowsRetryAfterRejectedTerminationAndPreservesStopOnCancelFailure() {
        var req = 0L
        val owner = CaptureProducerOwner(CaptureProducerSource.OVERLAY, generation = 1L, targetEpoch = 1L)
        val binding = OverlayProducerBinding(owner) { ++req }
        val start = binding.start()
        assertNotNull(start)
        val uuid = UUID.randomUUID().toString()
        assertNull(binding.started(start!!.requestId, uuid))

        val firstCancel = binding.end(cancel = true)
        assertNotNull(firstCancel)
        assertTrue(binding.endDeliveryFailed(firstCancel!!.requestId, firstCancel.action))
        assertFalse(binding.ending)

        val retryCancel = binding.end(cancel = true)
        assertNotNull(retryCancel)
        assertEquals("cancel", retryCancel!!.action)

        // Now verify failed CANCEL upgrade during async startup restores prior deferred STOP
        val b2 = OverlayProducerBinding(owner) { ++req }
        val s2 = b2.start()!!
        assertNull(b2.end(cancel = false)) // Deferred STOP waiting for started()
        assertTrue(b2.ending)
        val cancelUpgrade = b2.end(cancel = true)!!
        assertEquals("cancel", cancelUpgrade.action)
        assertTrue(b2.endDeliveryFailed(cancelUpgrade.requestId, cancelUpgrade.action))
        assertTrue(b2.ending)
        val replay = b2.started(s2.requestId, UUID.randomUUID().toString())
        assertNotNull(replay)
        assertEquals("stop", replay!!.action)
    }
}
