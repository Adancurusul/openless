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
        if (sessionId < 0L || sessionId >= MAX_INCOMING_SESSION_ID) return false
        return if (action == ACTION_DOCK_POLISH) true else sessionId > 0L
    }

    fun mapCapsuleState(rawState: String?): String? = when (rawState?.trim()?.lowercase()) {
        "starting", "recording" -> STATE_RECORDING
        "transcribing", "polishing" -> STATE_PROCESSING
        "done", "idle", "cancelled", "error" -> STATE_IDLE
        else -> null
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
        myUid: Int,
        dockSignatureMatched: Boolean,
        bridgePermissionOwnedByDock: Boolean,
    ): Boolean {
        if (!dockSignatureMatched || !bridgePermissionOwnedByDock) return false
        if (sdkInt >= 34) {
            if (sentFromUid < 0) return false
            return sentFromUid == myUid || sentFromPackage == OpenLessDockBridgeProtocol.DOCK_PACKAGE
        }
        return true
    }
}

/**
 * Pure session-ID & phase deduplication state machine for OpenLess -> Dock state mirroring:
 * - Preserves Dock-originated sessionId across recording -> processing -> idle.
 * - Allocates strictly increasing numeric sessionIds (> 0) for sessions started inside OpenLess.
 * - Deduplicates repeated 30 Hz audio-level recording frames and suppresses backward phase regressions.
 * - Rejects stale STOP/CANCEL commands targeting an older session once a newer session is active.
 */
class OpenLessDockBridgeStateTracker {
    private var watermark: Long = 0L
    private var activeNumericSessionId: Long = 0L
    private var activeNativeSessionUuid: String? = null
    private var activePhaseRank: Int = 0 // 0=none, 1=recording, 2=processing, 3=idle
    private var lastEmittedState: String? = null
    private var lastEmittedSessionId: Long = 0L

    fun activeSessionId(): Long = activeNumericSessionId

    fun isRecordingOrProcessing(): Boolean = activeNumericSessionId > 0L && activePhaseRank in 1..2

    fun currentPhaseState(): String = when (activePhaseRank) {
        1 -> OpenLessDockBridgeProtocol.STATE_RECORDING
        2 -> OpenLessDockBridgeProtocol.STATE_PROCESSING
        else -> OpenLessDockBridgeProtocol.STATE_IDLE
    }

    fun beginDockSession(dockSessionId: Long): Long {
        val id = if (dockSessionId in 1L until OpenLessDockBridgeProtocol.MAX_INCOMING_SESSION_ID) {
            if (dockSessionId > watermark) watermark = dockSessionId
            dockSessionId
        } else {
            allocateNextId()
        }
        activeNumericSessionId = id
        activeNativeSessionUuid = null
        activePhaseRank = 1
        return id
    }

    fun matchesStopOrCancelSession(incomingSessionId: Long): Boolean {
        if (incomingSessionId <= 0L || incomingSessionId >= OpenLessDockBridgeProtocol.MAX_INCOMING_SESSION_ID) {
            return false
        }
        val active = activeNumericSessionId
        return active == 0L || active == incomingSessionId
    }

    fun onCapsuleState(rawState: String?, nativeSessionUuid: String?): Pair<String, Long>? {
        val mapped = OpenLessDockBridgeProtocol.mapCapsuleState(rawState) ?: return null
        val rank = phaseRankOf(mapped)
        val cleanUuid = nativeSessionUuid?.trim()?.takeIf { it.isNotEmpty() }

        if (activeNumericSessionId == 0L) {
            if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE) {
                return null
            }
            activeNumericSessionId = allocateNextId()
            activeNativeSessionUuid = cleanUuid
            activePhaseRank = rank
            return recordEmission(mapped, activeNumericSessionId)
        }

        // Native session UUID changed to a brand-new recording session: advance monotonic ID.
        if (cleanUuid != null && activeNativeSessionUuid != null && cleanUuid != activeNativeSessionUuid) {
            if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE) {
                return null
            }
            activeNumericSessionId = allocateNextId()
            activeNativeSessionUuid = cleanUuid
            activePhaseRank = rank
            return recordEmission(mapped, activeNumericSessionId)
        }
        if (cleanUuid != null && activeNativeSessionUuid == null) {
            activeNativeSessionUuid = cleanUuid
        }

        // Enforce monotonic progression within the same session (suppress late audio-level meter frames).
        if (rank < activePhaseRank) {
            return null
        }

        val sessionId = activeNumericSessionId
        activePhaseRank = rank
        val emission = recordEmission(mapped, sessionId)
        if (mapped == OpenLessDockBridgeProtocol.STATE_IDLE) {
            clearActiveSession()
        }
        return emission
    }

    fun emitTerminalIdle(requestedSessionId: Long): Pair<String, Long>? {
        val sessionId = when {
            activeNumericSessionId > 0L && (requestedSessionId <= 0L || requestedSessionId == activeNumericSessionId) ->
                activeNumericSessionId
            requestedSessionId in 1L until OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID -> {
                if (requestedSessionId > watermark) watermark = requestedSessionId
                requestedSessionId
            }
            else -> return null
        }
        clearActiveSession()
        return recordEmission(OpenLessDockBridgeProtocol.STATE_IDLE, sessionId)
    }

    private fun allocateNextId(): Long {
        val next = watermark + 1L
        check(next < OpenLessDockBridgeProtocol.MAX_VALID_SESSION_ID) {
            "Dock bridge session ID range exhausted"
        }
        watermark = next
        return next
    }

    private fun clearActiveSession() {
        activeNumericSessionId = 0L
        activeNativeSessionUuid = null
        activePhaseRank = 0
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
            val emission = synchronized(lock) { tracker.onCapsuleState(state, sessionId) } ?: return
            broadcastStateToDock(ctx, emission.first, emission.second)
        }
    }

    fun attach(context: Context) {
        appContext = context.applicationContext
        if (OpenLessOverlayBridge.dockBridgeListener !== bridgeListener) {
            OpenLessOverlayBridge.dockBridgeListener = bridgeListener
        }
    }

    fun beginDockSession(context: Context, dockSessionId: Long): Long {
        attach(context)
        return synchronized(lock) { tracker.beginDockSession(dockSessionId) }
    }

    fun matchesStopOrCancelSession(incomingSessionId: Long): Boolean =
        synchronized(lock) { tracker.matchesStopOrCancelSession(incomingSessionId) }

    fun isSessionActive(): Boolean = synchronized(lock) { tracker.isRecordingOrProcessing() }

    fun currentPhaseState(): String = synchronized(lock) { tracker.currentPhaseState() }

    fun activeSessionId(): Long = synchronized(lock) { tracker.activeSessionId() }

    fun emitStateForSession(context: Context, state: String, sessionId: Long) {
        attach(context)
        val emission = synchronized(lock) {
            if (state == OpenLessDockBridgeProtocol.STATE_IDLE) {
                tracker.emitTerminalIdle(sessionId)
            } else {
                tracker.onCapsuleState(state, null)
            }
        } ?: return
        broadcastStateToDock(context.applicationContext, emission.first, emission.second)
    }

    fun emitTerminalIdleForSession(context: Context, sessionId: Long) {
        attach(context)
        val emission = synchronized(lock) { tracker.emitTerminalIdle(sessionId) } ?: return
        broadcastStateToDock(context.applicationContext, emission.first, emission.second)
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

    fun isDockBridgePermissionOwnedByDock(context: Context): Boolean = runCatching {
        val info = context.packageManager.getPermissionInfo(
            OpenLessDockBridgeProtocol.PERMISSION_DOCK_BRIDGE,
            0,
        )
        @Suppress("DEPRECATION")
        val baseProtection = info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        info.packageName == OpenLessDockBridgeProtocol.DOCK_PACKAGE &&
            baseProtection == PermissionInfo.PROTECTION_SIGNATURE
    }.getOrDefault(false)

    private fun broadcastStateToDock(context: Context, state: String, sessionId: Long) {
        if (sessionId <= 0L) return
        if (!isVerifiedDockInstalled(context)) return
        val intent = Intent(OpenLessDockBridgeProtocol.ACTION_STATE_CHANGED).apply {
            setPackage(OpenLessDockBridgeProtocol.DOCK_PACKAGE)
            putExtra(OpenLessDockBridgeProtocol.EXTRA_STATE, state)
            putExtra(OpenLessDockBridgeProtocol.EXTRA_SESSION_ID, sessionId)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.sendBroadcast(intent, OpenLessDockBridgeProtocol.PERMISSION_DOCK_BRIDGE, options)
            } else {
                context.sendBroadcast(intent, OpenLessDockBridgeProtocol.PERMISSION_DOCK_BRIDGE)
            }
        }.onFailure { error ->
            Log.w(TAG, "Failed to broadcast state=$state session=$sessionId to OpenLess Dock", error)
        }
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
        val permOwnedByDock = OpenLessDockBridge.isDockBridgePermissionOwnedByDock(appCtx)
        val (senderUid, senderPkg) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { sentFromUid to sentFromPackage }.getOrElse { -1 to null }
        } else {
            -1 to null
        }

        if (!OpenLessDockBridgeAuth.isAuthorizedSender(
                sdkInt = Build.VERSION.SDK_INT,
                sentFromUid = senderUid,
                sentFromPackage = senderPkg,
                myUid = Process.myUid(),
                dockSignatureMatched = signatureMatched,
                bridgePermissionOwnedByDock = permOwnedByDock,
            )
        ) {
            Log.w(TAG, "Rejected unauthorized dock bridge action=$action senderUid=$senderUid pkg=$senderPkg")
            return
        }

        val sessionId = intent.getLongExtra(OpenLessDockBridgeProtocol.EXTRA_SESSION_ID, 0L)
        if (!OpenLessDockBridgeProtocol.isValidCommandSessionId(action, sessionId)) {
            Log.w(TAG, "Rejected invalid dock bridge sessionId=$sessionId for action=$action")
            return
        }

        OpenLessDockBridge.attach(appCtx)
        Log.i(TAG, "Accepted dock bridge action=$action session=$sessionId senderUid=$senderUid pkg=$senderPkg")

        when (action) {
            OpenLessDockBridgeProtocol.ACTION_DOCK_STOP,
            OpenLessDockBridgeProtocol.ACTION_DOCK_CANCEL,
            -> {
                if (!OpenLessDockBridge.matchesStopOrCancelSession(sessionId)) {
                    // Stale session target; acknowledge cleanly without disturbing newer session.
                    resultCode = Activity.RESULT_OK
                    return
                }
                if (OpenLessOverlayService.instance == null && !OpenLessDockBridge.isSessionActive()) {
                    OpenLessDockBridge.emitTerminalIdleForSession(appCtx, sessionId)
                    resultCode = Activity.RESULT_OK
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
                if (action == OpenLessDockBridgeProtocol.ACTION_DOCK_START &&
                    OpenLessDockBridge.isSessionActive() &&
                    OpenLessDockBridge.activeSessionId() != sessionId
                ) {
                    val activeId = OpenLessDockBridge.activeSessionId()
                    if (activeId > 0L) {
                        OpenLessDockBridge.emitStateForSession(
                            appCtx,
                            OpenLessDockBridge.currentPhaseState(),
                            activeId,
                        )
                    }
                    Log.i(
                        TAG,
                        "Ignored competing DOCK_START session=$sessionId while activeSession=$activeId",
                    )
                    return
                }
                val willStartRecording = action == OpenLessDockBridgeProtocol.ACTION_DOCK_START ||
                    !OpenLessDockBridge.isSessionActive()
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
                val serviceAction = when (action) {
                    OpenLessDockBridgeProtocol.ACTION_DOCK_START -> OpenLessOverlayService.ACTION_DOCK_START
                    OpenLessDockBridgeProtocol.ACTION_DOCK_POLISH -> OpenLessOverlayService.ACTION_DOCK_POLISH
                    else -> OpenLessOverlayService.ACTION_DOCK_TOGGLE
                }
                if (dispatchToOverlayService(appCtx, serviceAction, sessionId, allowForegroundFallback = willStartRecording)) {
                    resultCode = Activity.RESULT_OK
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
            context.startService(serviceIntent)
            true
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
                    context.startForegroundService(serviceIntent)
                    true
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
