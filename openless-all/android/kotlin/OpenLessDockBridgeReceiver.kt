package com.openless.app

import android.Manifest
import android.app.Activity
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Process
import android.util.Log
import android.widget.Toast

/**
 * Wire protocol constants and pure validation helpers shared with OpenLess Dock (com.openless.dock)
 * for headless background dictation without rendering OpenLess's own floating bubble.
 */
object OpenLessDockBridgeProtocol {
    const val DOCK_PACKAGE = "com.openless.dock"
    const val PERMISSION_DOCK_BRIDGE = "com.openless.dock.permission.DOCK_BRIDGE"

    const val ACTION_DOCK_TOGGLE = "com.openless.app.action.DOCK_TOGGLE_DICTATION"
    const val ACTION_DOCK_START = "com.openless.app.action.DOCK_START_DICTATION"
    const val ACTION_DOCK_STOP = "com.openless.app.action.DOCK_STOP_DICTATION"
    const val ACTION_DOCK_CANCEL = "com.openless.app.action.DOCK_CANCEL_DICTATION"
    const val ACTION_DOCK_POLISH = "com.openless.app.action.DOCK_VOICE_POLISH"

    const val ACTION_STATE_CHANGED = "com.openless.dock.action.OPENLESS_STATE_CHANGED"
    const val EXTRA_STATE = "state"
    const val EXTRA_SESSION_ID = "sessionId"

    const val STATE_RECORDING = "recording"
    const val STATE_PROCESSING = "processing"
    const val STATE_IDLE = "idle"

    internal const val MAX_VALID_SESSION_ID: Long = Long.MAX_VALUE / 2L
    internal const val MAX_INCOMING_SESSION_ID: Long = MAX_VALID_SESSION_ID - 1_000_000L

    private val supportedActions = setOf(
        ACTION_DOCK_TOGGLE,
        ACTION_DOCK_START,
        ACTION_DOCK_STOP,
        ACTION_DOCK_CANCEL,
        ACTION_DOCK_POLISH,
    )

    fun isSupportedCommandAction(action: String?): Boolean = action != null && action in supportedActions

    fun isValidCommandSessionId(action: String?, sessionId: Long): Boolean {
        if (action == null || action !in supportedActions) return false
        if (sessionId < 0L) return false
        return when (action) {
            ACTION_DOCK_STOP, ACTION_DOCK_CANCEL -> sessionId in 1L until MAX_VALID_SESSION_ID
            ACTION_DOCK_POLISH -> sessionId < MAX_INCOMING_SESSION_ID
            else -> sessionId in 1L until MAX_INCOMING_SESSION_ID
        }
    }

    fun mapCapsuleState(rawState: String?): String? = when (rawState?.trim()?.lowercase()) {
        "starting", "recording" -> STATE_RECORDING
        "processing", "transcribing", "polishing" -> STATE_PROCESSING
        "done", "idle", "cancelled", "error" -> STATE_IDLE
        else -> null
    }

    fun isActiveLegacyDictationPhase(phase: String?): Boolean = when (phase?.trim()?.lowercase()) {
        "starting", "recording", "transcribing", "polishing", "inserting" -> true
        else -> false
    }

    private val okTrueRegex = Regex(""""ok"\s*:\s*true\b""")
    private val dictationObjectRegex = Regex(""""dictation"\s*:\s*\{([^{}]*)\}""")
    private val phaseFieldRegex = Regex(""""phase"\s*:\s*"([^"]+)"""")
    private val sessionIdFieldRegex = Regex(""""sessionId"\s*:\s*"([^"]+)"""")

    /** Parses (phase, sessionId) from OpenLessNative.nativeBackendSnapshot() JSON payload. */
    fun parseLegacyBackendDictationSnapshot(snapshotJson: String?): Pair<String, String?>? {
        if (snapshotJson.isNullOrBlank()) return null
        try {
            val root = org.json.JSONObject(snapshotJson)
            if (!root.optBoolean("ok", false)) return null
            val dictation = root.optJSONObject("payload")?.optJSONObject("dictation") ?: return null
            val phase = dictation.optString("phase").trim().takeIf { it.isNotEmpty() } ?: return null
            val sessionId = dictation.optString("sessionId")
                .trim()
                .takeUnless { it.isEmpty() || it == "null" }
            return phase to sessionId
        } catch (err: RuntimeException) {
            val isJvmAndroidStub = err.message?.contains("not mocked", ignoreCase = true) == true ||
                err.message?.contains("Stub!", ignoreCase = true) == true
            if (!isJvmAndroidStub) return null
        } catch (_: Throwable) {
            return null
        }
        if (!okTrueRegex.containsMatchIn(snapshotJson)) return null
        val dictationBody = dictationObjectRegex.find(snapshotJson)?.groupValues?.getOrNull(1) ?: return null
        val phase = phaseFieldRegex.find(dictationBody)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val sessionId = sessionIdFieldRegex.find(dictationBody)?.groupValues?.getOrNull(1)?.trim()
            ?.takeUnless { it.isEmpty() || it == "null" }
        return phase to sessionId
    }
}

/**
 * Pure sender-authentication guard defeating first-definer-wins permission squatting and
 * API 34+ unknown-UID bypasses.
 */
object OpenLessDockBridgeAuth {
    fun isAuthorizedSender(
        sdkInt: Int,
        sentFromUid: Int,
        sentFromPackage: String?,
        dockUid: Int,
        dockSignatureMatched: Boolean,
        bridgePermissionOwnedByDock: Boolean,
    ): Boolean {
        if (!dockSignatureMatched || !bridgePermissionOwnedByDock) return false
        if (sdkInt >= 34) {
            return sentFromUid >= 0 &&
                dockUid >= 0 &&
                sentFromUid == dockUid &&
                sentFromPackage == OpenLessDockBridgeProtocol.DOCK_PACKAGE
        }
        return true
    }
}

/**
 * Pure session-ID, ownership, and phase deduplication state machine for OpenLess -> Dock mirroring:
 * - Preserves Dock-originated sessionId across recording -> processing -> idle.
 * - Synchronously reserves pending START sessions before service dispatch and records immediate
 *   STOP/CANCEL tombstones so queued START intents never start recording after cancellation.
 * - Allocates strictly increasing numeric sessionIds (> 0) for sessions started inside OpenLess.
 * - Retires completed native session UUIDs (bounded LRU) so delayed meter frames never resurrect
 *   an older session or evict a newer active session.
 * - Tracks Dock-owned vs foreign mirrored sessions and never clears an active session when a
 *   terminal idle notification targets a different sessionId.
 */
class OpenLessDockBridgeStateTracker {
    private var watermark: Long = 0L
    private var activeNumericSessionId: Long = 0L
    private var activeNativeSessionUuid: String? = null
    private var activePhaseRank: Int = 0 // 0=none, 1=recording, 2=processing, 3=idle
    private var activeSessionOwnedByDock: Boolean = false
    private var activeSessionReservedForStart: Boolean = false
    private var activeSessionRequiresNativeUuid: Boolean = false
    private var lastEmittedState: String? = null
    private var lastEmittedSessionId: Long = 0L
    private val retiredNativeUuids = LinkedHashSet<String>()
    private val abortedStartSessions = LinkedHashSet<Long>()
    private var retiredSessionFloor: Long = 0L
    private var retiredHighRangeStart: Long = 0L
    private var retiredHighRangeEnd: Long = 0L

    fun activeSessionId(): Long = activeNumericSessionId

    fun isRecordingOrProcessing(): Boolean = activeNumericSessionId > 0L && activePhaseRank in 1..2

    fun isDockOwnedSession(): Boolean = activeNumericSessionId > 0L && activeSessionOwnedByDock

    fun isForeignMirroredSession(sessionId: Long = 0L): Boolean =
        activeNumericSessionId > 0L &&
            !activeSessionOwnedByDock &&
            (sessionId <= 0L || activeNumericSessionId == sessionId)

    fun isPendingStartReservation(sessionId: Long): Boolean =
        activeSessionReservedForStart &&
            activeNumericSessionId > 0L &&
            (sessionId <= 0L || activeNumericSessionId == sessionId)

    fun currentPhaseState(): String = when (activePhaseRank) {
        1 -> OpenLessDockBridgeProtocol.STATE_RECORDING
        2 -> OpenLessDockBridgeProtocol.STATE_PROCESSING
        else -> OpenLessDockBridgeProtocol.STATE_IDLE
    }

    private fun isAwaitingProducerConfirmation(): Boolean =
        activeSessionReservedForStart || (activeSessionRequiresNativeUuid && activeNativeSessionUuid == null)

    /** Returns only confirmed live phases; never reports pending reservations or unconfirmed native starts as recording. */
    fun currentLivePhaseState(): String = when {
        isAwaitingProducerConfirmation() -> OpenLessDockBridgeProtocol.STATE_IDLE
        activePhaseRank == 1 -> OpenLessDockBridgeProtocol.STATE_RECORDING
        activePhaseRank == 2 -> OpenLessDockBridgeProtocol.STATE_PROCESSING
        else -> OpenLessDockBridgeProtocol.STATE_IDLE
    }

    fun reserveDockStart(dockSessionId: Long): Long {
        val id = normalizeDockSessionId(dockSessionId)
        activeNativeSessionUuid?.let { retireNativeUuid(it) }
        activeNumericSessionId = id
        activeNativeSessionUuid = null
        activePhaseRank = 1
        activeSessionOwnedByDock = true
        activeSessionReservedForStart = true
        return id
    }

    fun abortPendingDockStart(sessionId: Long) {
        if (activeSessionReservedForStart &&
            activeNumericSessionId > 0L &&
            (sessionId <= 0L || activeNumericSessionId == sessionId)
        ) {
            clearActiveSession()
        }
    }

    fun markPendingStartAborted(sessionId: Long): Boolean {
        if (!isPendingStartReservation(sessionId)) return false
        val targetId = activeNumericSessionId
        clearActiveSession()
        recordAbortedStart(targetId)
        return true
    }

    fun markSessionAbortedIfInactive(sessionId: Long) {
        if (sessionId <= 0L || sessionId >= OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID) return
        if (activeNumericSessionId == sessionId) return
        recordAbortedStart(sessionId)
    }

    fun markForeignStopOrCancelAborted(sessionId: Long) {
        if (sessionId <= 0L || sessionId >= OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID) return
        if (isForeignMirroredSession(sessionId)) {
            recordAbortedStart(sessionId)
        }
    }

    fun isStartAborted(sessionId: Long): Boolean =
        sessionId > 0L && (
            sessionId <= retiredSessionFloor ||
                (retiredHighRangeStart > 0L && sessionId in retiredHighRangeStart..retiredHighRangeEnd) ||
                abortedStartSessions.contains(sessionId)
            )

    internal fun abortedStartCacheSize(): Int = abortedStartSessions.size

    fun consumeAbortedStart(sessionId: Long): Boolean = isStartAborted(sessionId)

    fun beginDockSession(dockSessionId: Long, requiresNativeUuid: Boolean = false): Long {
        if (activeNumericSessionId > 0L &&
            activeSessionOwnedByDock &&
            (dockSessionId <= 0L || activeNumericSessionId == dockSessionId)
        ) {
            activeSessionReservedForStart = false
            activeSessionRequiresNativeUuid = requiresNativeUuid
            return activeNumericSessionId
        }
        val id = normalizeDockSessionId(dockSessionId)
        activeNativeSessionUuid?.let { retireNativeUuid(it) }
        activeNumericSessionId = id
        activeNativeSessionUuid = null
        activePhaseRank = 1
        activeSessionOwnedByDock = true
        activeSessionReservedForStart = false
        activeSessionRequiresNativeUuid = requiresNativeUuid
        return id
    }

    fun bindNativeSessionUuid(dockSessionId: Long, nativeSessionUuid: String?) {
        val cleanUuid = nativeSessionUuid?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (activeNumericSessionId > 0L &&
            activeNumericSessionId == dockSessionId &&
            activeNativeSessionUuid == null &&
            !retiredNativeUuids.contains(cleanUuid)
        ) {
            activeNativeSessionUuid = cleanUuid
        }
    }

    fun retireNativeSessionUuid(nativeSessionUuid: String?) {
        val cleanUuid = nativeSessionUuid?.trim()?.takeIf { it.isNotEmpty() } ?: return
        retireNativeUuid(cleanUuid)
    }

    fun emitTerminalIdleForNativeUuid(nativeSessionUuid: String?): Pair<String, Long>? {
        val cleanUuid = nativeSessionUuid?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (activeNumericSessionId > 0L &&
            !activeSessionOwnedByDock &&
            activeNativeSessionUuid == cleanUuid
        ) {
            val id = activeNumericSessionId
            clearActiveSession()
            return recordEmission(OpenLessDockBridgeProtocol.STATE_IDLE, id)
        }
        if (activeNativeSessionUuid != cleanUuid) {
            retireNativeUuid(cleanUuid)
        }
        return null
    }

    fun matchesStopOrCancelSession(incomingSessionId: Long): Boolean {
        if (incomingSessionId <= 0L || incomingSessionId >= OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID) {
            return false
        }
        val active = activeNumericSessionId
        return active == 0L || active == incomingSessionId
    }

    fun onCapsuleState(
        rawState: String?,
        nativeSessionUuid: String?,
        allowUnboundLegacyAbort: Boolean = true,
    ): Pair<String, Long>? {
        val mapped = OpenLessDockBridgeProtocol.mapCapsuleState(rawState) ?: return null
        val rank = phaseRankOf(mapped)
        val cleanUuid = nativeSessionUuid?.trim()?.takeIf { it.isNotEmpty() }

        if (cleanUuid != null && retiredNativeUuids.contains(cleanUuid)) {
            return null
        }

        // Do not let unrelated foreign capsule frames adopt or clear a pending Dock start reservation
        // or an unconfirmed native-host Dock start awaiting authoritative bindNativeSessionUuid().
        if (isAwaitingProducerConfirmation()) {
            return null
        }

        if (activeNumericSessionId == 0L) {
            if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE) {
                if (cleanUuid != null) retireNativeUuid(cleanUuid)
                return null
            }
            activeNumericSessionId = allocateNextId()
            activeNativeSessionUuid = cleanUuid
            activePhaseRank = rank
            activeSessionOwnedByDock = false
            activeSessionReservedForStart = false
            return recordEmission(mapped, activeNumericSessionId)
        }

        // Native session UUID changed to a different recording session:
        if (cleanUuid != null && activeNativeSessionUuid != null && cleanUuid != activeNativeSessionUuid) {
            if (activeSessionOwnedByDock) {
                // Mirror OverlayProducerBinding.classify(): ignore unrelated foreign UUID frames while Dock owns capture.
                return null
            }
            if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE) {
                retireNativeUuid(cleanUuid)
                return null
            }
            retireNativeUuid(activeNativeSessionUuid)
            activeNumericSessionId = allocateNextId()
            activeNativeSessionUuid = cleanUuid
            activePhaseRank = rank
            activeSessionOwnedByDock = false
            activeSessionReservedForStart = false
            return recordEmission(mapped, activeNumericSessionId)
        }
        val rawLower = rawState?.trim()?.lowercase()
        val isStartupAbortTerminal = allowUnboundLegacyAbort && (rawLower == "error" || rawLower == "cancelled")
        if (cleanUuid != null && activeNativeSessionUuid == null) {
            if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE && !isStartupAbortTerminal) {
                // Uncorrelated "idle"/"done" (or backend-refuted stale cancel/error) must never clear a fresh Dock session.
                retireNativeUuid(cleanUuid)
                return null
            }
            activeNativeSessionUuid = cleanUuid
        } else if (cleanUuid == null && (
                activeNativeSessionUuid != null ||
                    activeSessionRequiresNativeUuid ||
                    (activeSessionOwnedByDock && mapped == OpenLessDockBridgeProtocol.STATE_IDLE && !isStartupAbortTerminal)
                )
        ) {
            // Once bound to a canonical native UUID, while awaiting native UUID confirmation, or
            // when an unrelated UUID-less terminal arrives for a Dock-owned session, ignore it.
            return null
        }

        // Enforce monotonic progression within the same session (suppress late audio-level meter frames).
        if (rank < activePhaseRank) {
            return null
        }

        val sessionId = activeNumericSessionId
        val wasDockOwned = activeSessionOwnedByDock
        activePhaseRank = rank
        activeSessionReservedForStart = false
        val emission = recordEmission(mapped, sessionId)
        if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE) {
            clearActiveSession()
            if (wasDockOwned) {
                recordAbortedStart(sessionId)
            }
        }
        return emission
    }

    fun emitPhaseForSession(rawState: String?, requestedSessionId: Long): Pair<String, Long>? {
        val mapped = OpenLessDockBridgeProtocol.mapCapsuleState(rawState) ?: return null
        if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE) {
            return emitTerminalIdle(requestedSessionId)
        }
        if (activeNumericSessionId <= 0L || isAwaitingProducerConfirmation()) return null
        if (requestedSessionId > 0L && requestedSessionId != activeNumericSessionId) return null
        val rank = phaseRankOf(mapped)
        if (rank < activePhaseRank) return null
        activePhaseRank = rank
        activeSessionReservedForStart = false
        return recordEmission(mapped, activeNumericSessionId)
    }

    fun forceCurrentPhaseSnapshot(): Pair<String, Long>? {
        if (isAwaitingProducerConfirmation() || activeNumericSessionId <= 0L || activePhaseRank !in 1..2) {
            return null
        }
        val state = currentLivePhaseState()
        if (state == OpenLessDockBridgeProtocol.STATE_IDLE) return null
        lastEmittedState = state
        lastEmittedSessionId = activeNumericSessionId
        return state to activeNumericSessionId
    }

    fun emitTerminalIdle(requestedSessionId: Long): Pair<String, Long>? {
        if (activeNumericSessionId > 0L &&
            activeSessionOwnedByDock &&
            (requestedSessionId <= 0L || requestedSessionId == activeNumericSessionId)
        ) {
            val id = activeNumericSessionId
            clearActiveSession()
            recordAbortedStart(id)
            lastEmittedState = OpenLessDockBridgeProtocol.STATE_IDLE
            lastEmittedSessionId = id
            return OpenLessDockBridgeProtocol.STATE_IDLE to id
        }
        if (activeNumericSessionId > 0L &&
            !activeSessionOwnedByDock &&
            (requestedSessionId <= 0L || requestedSessionId == activeNumericSessionId)
        ) {
            // Never allow a Dock command path to clear or fake-idle a live foreign mirrored capture.
            return null
        }
        if (requestedSessionId in 1L until OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID) {
            if (requestedSessionId < OpenLessDockBridgeProtocol.MAX_INCOMING_SESSION_ID && requestedSessionId > watermark) {
                watermark = requestedSessionId
            }
            recordAbortedStart(requestedSessionId)
            // Always emit explicit command-path terminal idle (even on repeated STOP/CANCEL retry)
            // so Dock can recover a missed broadcast without clearing an unrelated active session.
            lastEmittedState = OpenLessDockBridgeProtocol.STATE_IDLE
            lastEmittedSessionId = requestedSessionId
            return OpenLessDockBridgeProtocol.STATE_IDLE to requestedSessionId
        }
        return null
    }

    private fun normalizeDockSessionId(dockSessionId: Long): Long =
        if (dockSessionId in 1L until OpenLessDockBridgeProtocol.MAX_INCOMING_SESSION_ID) {
            if (dockSessionId > watermark) watermark = dockSessionId
            dockSessionId
        } else {
            allocateNextId()
        }

    private fun allocateNextId(): Long {
        var next = maxOf(watermark, retiredSessionFloor, retiredHighRangeEnd) + 1L
        while (isStartAborted(next)) {
            next += 1L
        }
        check(next < OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID) {
            "Dock bridge session ID range exhausted"
        }
        watermark = next
        return next
    }

    private fun retireNativeUuid(uuid: String?) {
        if (uuid.isNullOrEmpty()) return
        retiredNativeUuids.add(uuid)
        if (retiredNativeUuids.size > MAX_RETIRED_IDS) {
            retiredNativeUuids.remove(retiredNativeUuids.first())
        }
    }

    private fun recordAbortedStart(sessionId: Long) {
        // START/TOGGLE/POLISH already reject sessionId >= MAX_INCOMING_SESSION_ID at the protocol gate,
        // so high-range STOP/CANCEL IDs never need tombstones and must never advance retiredSessionFloor.
        if (sessionId <= 0L || sessionId >= OpenLessDockBridgeProtocol.MAX_INCOMING_SESSION_ID) return
        if (sessionId > watermark) {
            watermark = sessionId
        }
        if (sessionId <= retiredSessionFloor) return
        if (retiredHighRangeStart > 0L && sessionId in retiredHighRangeStart..retiredHighRangeEnd) return
        abortedStartSessions.add(sessionId)
        while (abortedStartSessions.size > MAX_RETIRED_IDS) {
            val candidate = abortedStartSessions
                .filter { activeNumericSessionId == 0L || it < activeNumericSessionId }
                .minOrNull()
            if (candidate != null) {
                abortedStartSessions.remove(candidate)
                if (candidate > retiredSessionFloor) {
                    retiredSessionFloor = candidate
                }
                if (retiredHighRangeStart > 0L && retiredHighRangeStart <= retiredSessionFloor + 1L) {
                    if (retiredHighRangeEnd > retiredSessionFloor) {
                        retiredSessionFloor = retiredHighRangeEnd
                    }
                    retiredHighRangeStart = 0L
                    retiredHighRangeEnd = 0L
                }
            } else {
                val aboveCandidate = abortedStartSessions
                    .filter { activeNumericSessionId == 0L || it > activeNumericSessionId }
                    .minOrNull()
                    ?: break
                abortedStartSessions.remove(aboveCandidate)
                if (retiredHighRangeEnd > 0L && activeNumericSessionId > 0L && retiredHighRangeEnd < activeNumericSessionId) {
                    if (retiredHighRangeEnd > retiredSessionFloor) {
                        retiredSessionFloor = retiredHighRangeEnd
                    }
                    retiredHighRangeStart = 0L
                    retiredHighRangeEnd = 0L
                }
                if (retiredHighRangeStart == 0L) {
                    retiredHighRangeStart = aboveCandidate
                    retiredHighRangeEnd = aboveCandidate
                } else {
                    if (aboveCandidate < retiredHighRangeStart) retiredHighRangeStart = aboveCandidate
                    if (aboveCandidate > retiredHighRangeEnd) retiredHighRangeEnd = aboveCandidate
                }
            }
        }
    }

    fun rollbackEmission(state: String, sessionId: Long) {
        if (lastEmittedState == state && lastEmittedSessionId == sessionId) {
            lastEmittedState = null
            lastEmittedSessionId = 0L
        }
    }

    private fun clearActiveSession() {
        retireNativeUuid(activeNativeSessionUuid)
        activeNumericSessionId = 0L
        activeNativeSessionUuid = null
        activePhaseRank = 0
        activeSessionOwnedByDock = false
        activeSessionReservedForStart = false
        activeSessionRequiresNativeUuid = false
    }

    private fun recordEmission(state: String, sessionId: Long): Pair<String, Long>? {
        if (lastEmittedState == state && lastEmittedSessionId == sessionId) {
            return null
        }
        lastEmittedState = state
        lastEmittedSessionId = sessionId
        return state to sessionId
    }

    private fun phaseRankOf(state: String): Int = when (state) {
        OpenLessDockBridgeProtocol.STATE_RECORDING -> 1
        OpenLessDockBridgeProtocol.STATE_PROCESSING -> 2
        else -> 3
    }

    companion object {
        private const val MAX_RETIRED_IDS = 64
    }
}

/**
 * Process-wide companion bridge wiring OpenLessOverlayBridge events to OpenLess Dock
 * (com.openless.dock) when same-signature verification passes.
 */
object OpenLessDockBridge {
    private const val TAG = "OpenLessDockBridge"
    private val lock = Any()
    private val tracker = OpenLessDockBridgeStateTracker()

    @Volatile
    private var appContext: Context? = null

    private val bridgeListener = object : OpenLessOverlayBridge.OverlayStateListener {
        override fun onCapsuleStateChanged(state: String, message: String?, level: Float) {
            onCapsuleStateChangedWithSession(state, message, level, null)
        }

        override fun onCapsuleStateChangedWithSession(
            state: String,
            message: String?,
            level: Float,
            sessionId: String?,
        ) {
            val ctx = appContext ?: return
            val cleanUuid = sessionId?.trim()?.takeIf { it.isNotEmpty() }
            val allowUnboundLegacyAbort = OpenLessOverlayService.instance
                ?.isUnboundLegacyStartupAbortAuthoritative(cleanUuid)
                ?: true
            val emission = synchronized(lock) {
                tracker.onCapsuleState(state, sessionId, allowUnboundLegacyAbort)
            } ?: return
            deliverStateToDock(ctx, emission.first, emission.second)
        }
    }

    fun attach(context: Context) {
        appContext = context.applicationContext
        if (OpenLessOverlayBridge.dockBridgeListener !== bridgeListener) {
            OpenLessOverlayBridge.dockBridgeListener = bridgeListener
        }
    }

    fun reserveDockStart(context: Context, dockSessionId: Long): Long {
        attach(context)
        return synchronized(lock) { tracker.reserveDockStart(dockSessionId) }
    }

    fun abortPendingDockStart(sessionId: Long) {
        synchronized(lock) { tracker.abortPendingDockStart(sessionId) }
    }

    fun isPendingStartReservation(sessionId: Long): Boolean =
        synchronized(lock) { tracker.isPendingStartReservation(sessionId) }

    fun markPendingStartAborted(sessionId: Long): Boolean =
        synchronized(lock) { tracker.markPendingStartAborted(sessionId) }

    fun markSessionAbortedIfInactive(sessionId: Long) {
        synchronized(lock) { tracker.markSessionAbortedIfInactive(sessionId) }
    }

    fun markForeignStopOrCancelAborted(sessionId: Long) {
        synchronized(lock) { tracker.markForeignStopOrCancelAborted(sessionId) }
    }

    fun isStartAborted(sessionId: Long): Boolean =
        synchronized(lock) { tracker.isStartAborted(sessionId) }

    fun consumeAbortedStart(sessionId: Long): Boolean = isStartAborted(sessionId)

    fun beginDockSession(context: Context, dockSessionId: Long, requiresNativeUuid: Boolean = false): Long {
        attach(context)
        return synchronized(lock) { tracker.beginDockSession(dockSessionId, requiresNativeUuid) }
    }

    fun bindNativeSessionUuid(dockSessionId: Long, nativeSessionUuid: String?) {
        synchronized(lock) { tracker.bindNativeSessionUuid(dockSessionId, nativeSessionUuid) }
    }

    fun retireNativeSessionUuid(nativeSessionUuid: String?) {
        synchronized(lock) { tracker.retireNativeSessionUuid(nativeSessionUuid) }
    }

    fun emitTerminalIdleForNativeUuid(context: Context, nativeSessionUuid: String?) {
        attach(context)
        val emission = synchronized(lock) { tracker.emitTerminalIdleForNativeUuid(nativeSessionUuid) } ?: return
        deliverStateToDock(context.applicationContext, emission.first, emission.second)
    }

    fun matchesStopOrCancelSession(incomingSessionId: Long): Boolean =
        synchronized(lock) { tracker.matchesStopOrCancelSession(incomingSessionId) }

    fun isSessionActive(): Boolean = synchronized(lock) { tracker.isRecordingOrProcessing() }

    fun isDockOwnedSession(): Boolean = synchronized(lock) { tracker.isDockOwnedSession() }

    fun isForeignMirroredSession(sessionId: Long = 0L): Boolean =
        synchronized(lock) { tracker.isForeignMirroredSession(sessionId) }

    fun currentPhaseState(): String = synchronized(lock) { tracker.currentPhaseState() }

    fun currentLivePhaseState(): String = synchronized(lock) { tracker.currentLivePhaseState() }

    fun activeSessionId(): Long = synchronized(lock) { tracker.activeSessionId() }

    fun emitStateForSession(context: Context, state: String, sessionId: Long) {
        attach(context)
        val emission = synchronized(lock) {
            tracker.emitPhaseForSession(state, sessionId)
        } ?: return
        deliverStateToDock(context.applicationContext, emission.first, emission.second)
    }

    fun reemitCurrentPhase(context: Context): Boolean {
        attach(context)
        val snapshot = synchronized(lock) { tracker.forceCurrentPhaseSnapshot() } ?: return false
        return deliverStateToDock(context.applicationContext, snapshot.first, snapshot.second)
    }

    fun emitTerminalIdleForSession(context: Context, sessionId: Long) {
        attach(context)
        val emission = synchronized(lock) { tracker.emitTerminalIdle(sessionId) } ?: return
        deliverStateToDock(context.applicationContext, emission.first, emission.second)
    }

    fun isVerifiedDockInstalled(context: Context): Boolean {
        val pm = context.packageManager
        val signatureMatched = runCatching {
            @Suppress("DEPRECATION")
            pm.checkSignatures(context.packageName, OpenLessDockBridgeProtocol.DOCK_PACKAGE) ==
                PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
        return signatureMatched && isDockBridgePermissionOwnedByDock(context)
    }

    /**
     * Verifies DOCK_BRIDGE is a signature-level permission defined either by OpenLess itself or by
     * com.openless.dock (supporting both install orders while rejecting any third-party squatter).
     */
    fun isDockBridgePermissionOwnedByDock(context: Context): Boolean = runCatching {
        val info = context.packageManager.getPermissionInfo(
            OpenLessDockBridgeProtocol.PERMISSION_DOCK_BRIDGE,
            0,
        )
        @Suppress("DEPRECATION")
        val baseProtection = info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        val trustedDefiner = info.packageName == OpenLessDockBridgeProtocol.DOCK_PACKAGE ||
            info.packageName == context.packageName
        trustedDefiner && baseProtection == PermissionInfo.PROTECTION_SIGNATURE
    }.getOrDefault(false)

    private fun deliverStateToDock(context: Context, state: String, sessionId: Long): Boolean {
        val sent = broadcastStateToDock(context, state, sessionId)
        if (!sent) {
            synchronized(lock) { tracker.rollbackEmission(state, sessionId) }
        }
        return sent
    }

    private fun broadcastStateToDock(context: Context, state: String, sessionId: Long): Boolean {
        if (sessionId <= 0L) return false
        if (!isVerifiedDockInstalled(context)) return false
        val intent = Intent(OpenLessDockBridgeProtocol.ACTION_STATE_CHANGED).apply {
            setPackage(OpenLessDockBridgeProtocol.DOCK_PACKAGE)
            putExtra(OpenLessDockBridgeProtocol.EXTRA_STATE, state)
            putExtra(OpenLessDockBridgeProtocol.EXTRA_SESSION_ID, sessionId)
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.sendBroadcast(intent, OpenLessDockBridgeProtocol.PERMISSION_DOCK_BRIDGE, options)
            } else {
                context.sendBroadcast(intent, OpenLessDockBridgeProtocol.PERMISSION_DOCK_BRIDGE)
            }
            true
        }.onFailure { error ->
            Log.w(TAG, "Failed to broadcast state=$state session=$sessionId to OpenLess Dock", error)
        }.getOrDefault(false)
    }
}

/**
 * Signature-permission-guarded ordered-broadcast receiver allowing OpenLess Dock to drive
 * OpenLess dictation headlessly (zero official floating bubble on screen).
 */
class OpenLessDockBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (!OpenLessDockBridgeProtocol.isSupportedCommandAction(action)) return

        val appCtx = context.applicationContext
        val pm = appCtx.packageManager
        val signatureMatched = runCatching {
            @Suppress("DEPRECATION")
            pm.checkSignatures(appCtx.packageName, OpenLessDockBridgeProtocol.DOCK_PACKAGE) ==
                PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
        val permOwnedByTrustedPeer = OpenLessDockBridge.isDockBridgePermissionOwnedByDock(appCtx)
        val (senderUid, senderPkg) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { sentFromUid to sentFromPackage }.getOrElse { -1 to null }
        } else {
            -1 to null
        }

        val dockUid = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageUid(OpenLessDockBridgeProtocol.DOCK_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageUid(OpenLessDockBridgeProtocol.DOCK_PACKAGE, 0)
            }
        }.getOrDefault(-1)

        if (!OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = Build.VERSION.SDK_INT,
                sentFromUid = senderUid,
                sentFromPackage = senderPkg,
                dockUid = dockUid,
                dockSignatureMatched = signatureMatched,
                bridgePermissionOwnedByDock = permOwnedByTrustedPeer,
            )
        ) {
            Log.w(TAG, "Rejected unauthorized dock bridge action=$action senderUid=$senderUid dockUid=$dockUid pkg=$senderPkg")
            return
        }

        val sessionId = intent.getLongExtra(OpenLessDockBridgeProtocol.EXTRA_SESSION_ID, 0L)
        if (!OpenLessDockBridgeProtocol.isValidCommandSessionId(action, sessionId)) {
            Log.w(TAG, "Rejected invalid dock bridge sessionId=$sessionId for action=$action")
            return
        }

        OpenLessDockBridge.attach(appCtx)
        Log.i(TAG, "Accepted dock bridge action=$action session=$sessionId senderUid=$senderUid pkg=$senderPkg")
        val isNativeHost = appCtx is OpenLessProducerCaptureOwner
        when (action) {
            OpenLessDockBridgeProtocol.ACTION_DOCK_STOP,
            OpenLessDockBridgeProtocol.ACTION_DOCK_CANCEL,
            -> {
                if (!OpenLessDockBridge.matchesStopOrCancelSession(sessionId)) {
                    // Mismatched session target: tombstone it against delayed START(sessionId) and
                    // acknowledge cleanly without disturbing the currently active unrelated session.
                    OpenLessDockBridge.markSessionAbortedIfInactive(sessionId)
                    resultCode = Activity.RESULT_OK
                    return
                }
                if (OpenLessDockBridge.isForeignMirroredSession(sessionId)) {
                    // Non-Dock producer owns this capture; overlay/Dock cannot stop it—never falsely emit idle,
                    // and tombstone sessionId so a delayed START(sessionId) cannot run after the foreign capture ends.
                    OpenLessDockBridge.markForeignStopOrCancelAborted(sessionId)
                    OpenLessDockBridge.reemitCurrentPhase(appCtx)
                    Log.i(TAG, "Refused $action for foreign mirrored session=$sessionId (nativeHost=$isNativeHost)")
                    return
                }
                if (OpenLessDockBridge.markPendingStartAborted(sessionId)) {
                    // Queued START(sessionId) has not executed yet; tombstone prevents mic start.
                    OpenLessDockBridge.emitTerminalIdleForSession(appCtx, sessionId)
                    resultCode = Activity.RESULT_OK
                    return
                }
                val service = OpenLessOverlayService.instance
                if (!OpenLessDockBridge.isSessionActive()) {
                    if (service == null || !service.isCaptureActiveForBridge()) {
                        // Service absent or idle: emit idle & tombstone sessionId synchronously so
                        // an out-of-order/queued START(sessionId) can never open the microphone.
                        OpenLessDockBridge.emitTerminalIdleForSession(appCtx, sessionId)
                        resultCode = Activity.RESULT_OK
                        return
                    }
                    // Unmirrored non-Dock capture is active: never stop it or report false idle,
                    // but still tombstone this Dock sessionId against an out-of-order START.
                    OpenLessDockBridge.markSessionAbortedIfInactive(sessionId)
                    OpenLessDockBridge.reemitCurrentPhase(appCtx)
                    return
                }
                val serviceAction = if (action == OpenLessDockBridgeProtocol.ACTION_DOCK_STOP) {
                    OpenLessOverlayService.ACTION_DOCK_STOP
                } else {
                    OpenLessOverlayService.ACTION_DOCK_CANCEL
                }
                if (dispatchToOverlayService(appCtx, serviceAction, sessionId, allowForegroundFallback = false)) {
                    resultCode = Activity.RESULT_OK
                }
            }

            OpenLessDockBridgeProtocol.ACTION_DOCK_START,
            OpenLessDockBridgeProtocol.ACTION_DOCK_TOGGLE,
            OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH,
            -> {
                if (OpenLessDockBridge.isForeignMirroredSession(0L)) {
                    // Never allow Dock START/TOGGLE/POLISH (including stale aborted IDs) to hijack or clear a live foreign capture.
                    OpenLessDockBridge.reemitCurrentPhase(appCtx)
                    Log.i(TAG, "Refused $action while foreign mirrored session=${OpenLessDockBridge.activeSessionId()} is active")
                    return
                }
                if (sessionId > 0L && OpenLessDockBridge.isStartAborted(sessionId)) {
                    OpenLessDockBridge.emitTerminalIdleForSession(appCtx, sessionId)
                    return
                }
                if (action == OpenLessDockBridgeProtocol.ACTION_DOCK_START &&
                    OpenLessDockBridge.isPendingStartReservation(sessionId)
                ) {
                    // Duplicate queued START for the exact same pending reservation: ACK without double-dispatch.
                    resultCode = Activity.RESULT_OK
                    return
                }
                if ((action == OpenLessDockBridgeProtocol.ACTION_DOCK_START ||
                        action == OpenLessDockBridgeProtocol.ACTION_DOCK_TOGGLE) &&
                    OpenLessDockBridge.isSessionActive() &&
                    OpenLessDockBridge.activeSessionId() != sessionId
                ) {
                    OpenLessDockBridge.reemitCurrentPhase(appCtx)
                    Log.i(
                        TAG,
                        "Ignored stale/competing $action session=$sessionId while activeSession=${OpenLessDockBridge.activeSessionId()}",
                    )
                    return
                }
                if (action == OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH &&
                    sessionId > 0L &&
                    OpenLessDockBridge.isSessionActive() &&
                    OpenLessDockBridge.activeSessionId() != sessionId
                ) {
                    Log.i(
                        TAG,
                        "Ignored cross-session DOCK_POLISH session=$sessionId while activeSession=${OpenLessDockBridge.activeSessionId()}",
                    )
                    return
                }
                if (action == OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH &&
                    sessionId > 0L &&
                    !OpenLessDockBridge.isSessionActive()
                ) {
                    // Session-bound POLISH arriving while idle must NEVER reserve or restart the microphone.
                    OpenLessDockBridge.emitTerminalIdleForSession(appCtx, sessionId)
                    Log.i(TAG, "Ignored idle session-bound DOCK_POLISH session=$sessionId")
                    return
                }
                val willStartRecording = !OpenLessDockBridge.isSessionActive() &&
                    (action != OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH || sessionId == 0L)
                if (willStartRecording &&
                    appCtx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                ) {
                    OpenLessNativeNotice.makeText(
                        appCtx,
                        "请先在 OpenLess 中授予麦克风权限",
                        Toast.LENGTH_SHORT,
                    ).show()
                    OpenLessDockBridge.emitTerminalIdleForSession(appCtx, sessionId)
                    return
                }
                val serviceAction = when {
                    action == OpenLessDockBridgeProtocol.ACTION_DOCK_START -> OpenLessOverlayService.ACTION_DOCK_START
                    willStartRecording -> OpenLessOverlayService.ACTION_DOCK_START
                    action == OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH -> OpenLessOverlayService.ACTION_DOCK_POLISH
                    else -> OpenLessOverlayService.ACTION_DOCK_TOGGLE
                }
                val reservedSessionId = if (willStartRecording && !OpenLessDockBridge.isSessionActive()) {
                    OpenLessDockBridge.reserveDockStart(appCtx, sessionId)
                } else {
                    0L
                }
                val effectiveSessionId = when {
                    reservedSessionId > 0L -> reservedSessionId
                    action == OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH && sessionId == 0L ->
                        OpenLessDockBridge.activeSessionId().takeIf { it > 0L } ?: sessionId
                    else -> sessionId
                }
                if (dispatchToOverlayService(appCtx, serviceAction, effectiveSessionId, allowForegroundFallback = willStartRecording)) {
                    resultCode = Activity.RESULT_OK
                } else {
                    if (reservedSessionId > 0L) {
                        OpenLessDockBridge.abortPendingDockStart(reservedSessionId)
                    }
                    if (!OpenLessDockBridge.isSessionActive() && effectiveSessionId > 0L) {
                        OpenLessDockBridge.emitTerminalIdleForSession(appCtx, effectiveSessionId)
                    }
                }
            }
        }
    }

    private fun dispatchToOverlayService(
        context: Context,
        serviceAction: String,
        sessionId: Long,
        allowForegroundFallback: Boolean,
    ): Boolean {
        val serviceIntent = Intent(context, OpenLessOverlayService::class.java).apply {
            action = serviceAction
            putExtra(OpenLessOverlayService.EXTRA_DOCK_SESSION_ID, sessionId)
        }
        return try {
            context.startService(serviceIntent) != null
        } catch (bgError: IllegalStateException) {
            // Native host (OpenLessProducerCaptureOwner) promotes FGS in MicrophoneCaptureService,
            // never inside OpenLessOverlayService; avoid startForegroundService() FGS timeout crash.
            val overlayManagesOwnFgs = context.applicationContext !is OpenLessProducerCaptureOwner
            if (!allowForegroundFallback || !overlayManagesOwnFgs || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                Log.w(TAG, "Background service start rejected for $serviceAction", bgError)
                false
            } else {
                runCatching {
                    serviceIntent.putExtra(OpenLessOverlayService.EXTRA_DOCK_FOREGROUND_START, true)
                    context.startForegroundService(serviceIntent) != null
                }.onFailure { fgError ->
                    Log.w(TAG, "Foreground service start rejected for $serviceAction", fgError)
                }.getOrDefault(false)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Failed to dispatch $serviceAction to OpenLessOverlayService", error)
            false
        }
    }

    companion object {
        private const val TAG = "OpenLessDockBridge"
    }
}
