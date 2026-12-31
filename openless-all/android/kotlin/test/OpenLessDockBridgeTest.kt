package com.openless.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(OpenLessDockBridgeProtocol.isValidCommandSessionId(OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH, 0L))
        assertFalse(OpenLessDockBridgeProtocol.isValidCommandSessionId("com.evil.OTHER", 1L))
    }

    @Test
    fun authRejectsPermissionSquattingForeignPackagesAndUnknownApi34Uid() {
        val myUid = 10200
        val dockUid = 10205

        // Squatted permission (not owned by com.openless.dock) is ALWAYS rejected
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.openless.dock",
                myUid = myUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = false,
            ),
        )
        // Signature mismatch is ALWAYS rejected
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.openless.dock",
                myUid = myUid,
                dockSignatureMatched = false,
                bridgePermissionOwnedByDock = true,
            ),
        )
        // API 34+ unknown UID (-1) is strictly rejected
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = -1,
                sentFromPackage = "com.openless.dock",
                myUid = myUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
        // API 34+ spoofed package is rejected even if signature/permission match
        assertFalse(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.evil.spoof",
                myUid = myUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
        // API 34+ verified Dock package passes
        assertTrue(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 34,
                sentFromUid = dockUid,
                sentFromPackage = "com.openless.dock",
                myUid = myUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
        // Pre-API 34 passes when BOTH signature match and Dock-owned signature permission hold
        assertTrue(
            OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = 33,
                sentFromUid = -1,
                sentFromPackage = null,
                myUid = myUid,
                dockSignatureMatched = true,
                bridgePermissionOwnedByDock = true,
            ),
        )
    }

    @Test
    fun stateTrackerPreservesDockSessionIdDeduplicatesFramesAndIsolatesStaleStops() {
        val tracker = OpenLessDockBridgeStateTracker()

        // Dock initiates session 7
        assertEquals(7L, tracker.beginDockSession(7L))
        assertTrue(tracker.isRecordingOrProcessing())

        // First recording frame emits ("recording", 7); repeated 30 Hz level frames are suppressed
        assertEquals("recording" to 7L, tracker.onCapsuleState("recording", "uuid-a"))
        assertNull(tracker.onCapsuleState("recording", "uuid-a"))
        assertNull(tracker.onCapsuleState("starting", "uuid-a"))

        // Stale STOP/CANCEL targeting older session 6 is rejected while session 7 is active
        assertFalse(tracker.matchesStopOrCancelSession(6L))
        assertTrue(tracker.matchesStopOrCancelSession(7L))

        // Transition to processing suppresses late recording meter frames
        assertEquals("processing" to 7L, tracker.onCapsuleState("transcribing", "uuid-a"))
        assertNull(tracker.onCapsuleState("polishing", "uuid-a"))
        assertNull(tracker.onCapsuleState("recording", "uuid-a"))

        // Terminal done emits ("idle", 7) once and clears active session
        assertEquals("idle" to 7L, tracker.onCapsuleState("done", "uuid-a"))
        assertNull(tracker.onCapsuleState("idle", "uuid-a"))
        assertFalse(tracker.isRecordingOrProcessing())

        // OpenLess-initiated dictation allocates strictly monotonic numeric ID > 7 (8L)
        assertEquals("recording" to 8L, tracker.onCapsuleState("recording", "uuid-b"))
        assertEquals("processing" to 8L, tracker.onCapsuleState("transcribing", "uuid-b"))
        assertEquals("idle" to 8L, tracker.onCapsuleState("cancelled", "uuid-b"))
        assertEquals(0L, tracker.activeSessionId())
    }
}
