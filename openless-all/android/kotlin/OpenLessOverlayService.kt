package com.openless.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import kotlin.math.abs
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

internal fun shouldIgnoreOverlayRecordingFrame(processing: Boolean, message: String?): Boolean =
    processing && message.isNullOrBlank()

internal enum class OverlayRecordingFrameAction {
    /** 排队中的电平帧，忽略。 */
    IGNORE,

    /** 非本入口发起的录音：只镜像显示，绝不做麦克风 FGS 提升/失败自动取消/生命周期清理。 */
    MIRROR_ONLY,

    /** 本入口发起的录音：保留原有 FGS 提升与失败取消行为。 */
    PROMOTE_AND_SHOW,
}

internal fun overlayRecordingFrameAction(
    ownsSession: Boolean,
    processing: Boolean,
    message: String?,
): OverlayRecordingFrameAction = when {
    shouldIgnoreOverlayRecordingFrame(processing, message) -> OverlayRecordingFrameAction.IGNORE
    !ownsSession -> OverlayRecordingFrameAction.MIRROR_ONLY
    else -> OverlayRecordingFrameAction.PROMOTE_AND_SHOW
}

/** Guards auto-cancel so only overlay-initiated sessions are cancelled on failure. */
internal fun shouldAutoCancelOwnedSession(ownsSession: Boolean): Boolean = ownsSession

internal class OverlaySessionOwnership {
    var owned: Boolean = false
        private set

    fun markStarted() {
        owned = true
    }

    fun release() {
        owned = false
    }
}

/** Foreground service + TYPE_APPLICATION_OVERLAY floating dictation control. */
class OpenLessOverlayService : Service(), OpenLessOverlayBridge.OverlayStateListener {

    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var recording = false
        set(value) {
            val wasRecording = field
            field = value
            if (nativeCapture == null && wasRecording && !value) demoteFromRecordingForeground()
        }
    private var processing = false
    private var keyboardVisible = false
    private var armed = false
    private var dragStartX = 0
    private var dragStartY = 0
    private var paramStartX = 0
    private var paramStartY = 0
    private var dragging = false
    private var longPressRecording = false
    private var pendingSwipe: SwipeDirection? = null
    private var swipeConsumed = false
    private var headlessDockOwned = false
    private var pendingShowOverlayAfterHeadless = false
    private var transientBridgeForegroundActive = false
    private var latestStartId = 0
    private var nativeBindingDockSessionId = 0L
    private var legacyDockSessionId = 0L
    private var legacyActiveSessionUuid: String? = null
    private val retiredLegacyUuids = LinkedHashSet<String>()
    private var pendingNativeVoiceEdit = false
    private val sessionOwnership = OverlaySessionOwnership()

    private var nativeCapture: OpenLessProducerCaptureBridge? = null
    private val nativeGeneration = nextNativeIdentity()
    private var nativeTargetEpoch = 0L
    private var nativeBinding: OverlayProducerBinding? = null
    private var nativeObserver: AutoCloseable? = null
    private var nativeRoot: View? = null
    private var nativeMirrorSession: String? = null
    private var nativeAlive = false

    /** Verifies [root] and [binding] are still the active overlay instance. */
    private fun nativeListenerLive(root: View, binding: OverlayProducerBinding): Boolean =
        nativeAlive && nativeCapture != null && nativeRoot === root && rootView === root &&
            nativeBinding === binding && binding.owner.generation == nativeGeneration &&
            binding.owner.targetEpoch == nativeTargetEpoch && root.isAttachedToWindow

    private fun bindNativeRoot(root: View) {
        val bridge = nativeCapture ?: return
        if (nativeRoot === root && nativeBinding != null) return
        if (headlessDockOwned && nativeRoot == null && nativeBinding?.active == true) return
        revokeNativeRoot()
        check(nativeTargetEpoch < Long.MAX_VALUE)
        val owner = CaptureProducerOwner(CaptureProducerSource.OVERLAY, nativeGeneration, ++nativeTargetEpoch)
        val binding = OverlayProducerBinding(owner, ::nextNativeIdentity)
        nativeRoot = root
        nativeBinding = binding
        root.isEnabled = true
        root.isClickable = true
        root.setOnClickListener { clicked ->
            if (nativeListenerLive(root, binding) && clicked === root) handleIconClick()
        }
        (root.layoutParams as? WindowManager.LayoutParams)?.let { attachDragHandler(root, it) }
        try {
            bridge.updateOwner(owner, active = true, attached = root.isAttachedToWindow, sensitive = false)
            nativeObserver = bridge.observe(owner) { json ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (nativeAlive && (nativeRoot === root || (headlessDockOwned && nativeRoot == null)) && nativeBinding === binding) {
                        nativeProducerEvent(binding, json)
                    }
                }
            }
            root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    if (nativeAlive && nativeRoot === view && nativeBinding === binding) {
                        runCatching { bridge.updateOwner(owner, active = true, attached = view.isAttachedToWindow, sensitive = false) }
                            .onFailure { revokeNativeRoot() }
                    }
                }
                override fun onViewDetachedFromWindow(view: View) {
                    if (nativeRoot === view && nativeBinding === binding) revokeNativeRoot()
                    view.removeOnAttachStateChangeListener(this)
                }
            })
        } catch (_: RuntimeException) {
            revokeNativeRoot()
            showToast("语音控制未就绪，请返回 OpenLess 重试")
        }
    }

    private fun ensureHeadlessNativeBinding(): OverlayProducerBinding? {
        val bridge = nativeCapture ?: return null
        nativeBinding?.let { return it }
        check(nativeTargetEpoch < Long.MAX_VALUE)
        val owner = CaptureProducerOwner(CaptureProducerSource.OVERLAY, nativeGeneration, ++nativeTargetEpoch)
        val binding = OverlayProducerBinding(owner, ::nextNativeIdentity)
        nativeRoot = null
        nativeBinding = binding
        return try {
            bridge.updateOwner(owner, active = true, attached = true, sensitive = false)
            nativeObserver = bridge.observe(owner) { json ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (nativeAlive && nativeRoot == null && nativeBinding === binding) {
                        nativeProducerEvent(binding, json)
                    }
                }
            }
            binding
        } catch (_: RuntimeException) {
            revokeNativeRoot()
            null
        }
    }

    private fun revokeNativeRoot() {
        if (nativeCapture == null) return
        val binding = nativeBinding
        val previousRoot = nativeRoot
        val staleDockSessionId = if (binding?.active == true) nativeBindingDockSessionId else 0L
        nativeBinding = null
        nativeRoot = null
        previousRoot?.let {
            it.setOnClickListener(null)
            it.setOnTouchListener(null)
            it.isClickable = false
            it.isEnabled = false
        }
        nativeMirrorSession = null
        nativeBindingDockSessionId = 0L
        pendingNativeVoiceEdit = false
        nativeObserver?.let { runCatching { it.close() } }
        nativeObserver = null
        if (binding != null) {
            binding.revoke()
            runCatching { nativeCapture?.revokeOwner(binding.owner) }
        }
        if (staleDockSessionId > 0L) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, staleDockSessionId)
        }
        if (nativeCapture != null) { recording = false; processing = false }
        pendingSwipe = null
        longPressRecording = false
    }

    private fun sendNative(command: OverlayProducerBinding.Command): Boolean {
        val binding = nativeBinding ?: return false
        val bridge = nativeCapture ?: return false
        if (binding.requestId != command.requestId) return false
        val request = JSONObject().put("action", command.action).put("requestId", command.requestId)
            .put("translation", command.translation).put("quickNote", command.quickNote)
        command.raw?.let { request.put("raw", it) }
        command.sessionId?.let { request.put("sessionId", it) }
        return try {
            val reply = JSONObject(bridge.command(binding.owner, request.toString()))
            check(reply.opt("ok") is Boolean)
            if (!reply.getBoolean("ok")) {
                if (command.action == "start") binding.rejected(command.requestId)
                showToast("语音操作未被接受，请检查 OpenLess 中的配置")
                false
            } else true
        } catch (_: RuntimeException) {
            if (command.action == "start") binding.rejected(command.requestId)
            showToast("语音操作确认失败，可重试取消；不会控制其他录音")
            false
        }
    }

    private fun nativeProducerEvent(binding: OverlayProducerBinding, text: String) {
        if (text.length > 131_072) return
        val event = runCatching { JSONObject(text) }.getOrNull() ?: return
        val id = event.opt("requestId") as? Number ?: return
        if (id !is Long && id !is Int) return
        val request = id.toLong()
        if (request <= 0 || request != binding.requestId) return
        val session = event.optString("sessionId").takeUnless { it.isBlank() || it == "null" }
        when (event.optString("kind")) {
            "notice" -> {
                if (session == null || !binding.owns(request, session) || event.opt("terminal") != false) return
                if (event.optString("error") == "StyleChangeFailed") {
                    showToast("风格切换失败；当前录音仍可继续或取消")
                }
            }
            "started" -> {
                if (session == null) return
                val alreadyBound = binding.owns(request, session)
                val pending = binding.started(request, session)
                if (!binding.owns(request, session) || alreadyBound) return
                nativeMirrorSession = null
                recording = false
                processing = binding.ending
                setArmed(!binding.ending)
                applyVisualState(if (binding.ending) OverlayVisualState.Processing else OverlayVisualState.Armed)
                val boundDockId = nativeBindingDockSessionId
                if (boundDockId > 0L) {
                    OpenLessDockBridge.bindNativeSessionUuid(boundDockId, session)
                }
                if (!binding.ending && boundDockId > 0L) {
                    OpenLessDockBridge.emitStateForSession(
                        this,
                        OpenLessDockBridgeProtocol.STATE_RECORDING,
                        boundDockId,
                    )
                }
                if (pending != null) {
                    pendingNativeVoiceEdit = false
                    if (sendNative(pending)) {
                        if (pending.action == "stop" && boundDockId > 0L) {
                            OpenLessDockBridge.emitStateForSession(
                                this,
                                OpenLessDockBridgeProtocol.STATE_PROCESSING,
                                boundDockId,
                            )
                        }
                    } else {
                        binding.endDeliveryFailed(pending.requestId, pending.action)
                        recording = true
                        processing = false
                        applyVisualState(OverlayVisualState.Recording)
                        if (boundDockId > 0L) {
                            OpenLessDockBridge.emitStateForSession(
                                this,
                                OpenLessDockBridgeProtocol.STATE_RECORDING,
                                boundDockId,
                            )
                        }
                    }
                } else if (!binding.ending && pendingNativeVoiceEdit) {
                    pendingNativeVoiceEdit = false
                    binding.auxiliary("voice_edit")?.let { sendNative(it) }
                }
            }
            "completed", "cancelled", "error" -> {
                if (event.opt("terminal") == false) {
                    showToast("此手势尚不可用；仍可取消当前录音")
                    return
                }
                if (!binding.terminal(request, session)) return
                pendingNativeVoiceEdit = false
                val boundDockId = nativeBindingDockSessionId
                nativeBindingDockSessionId = 0L
                recording = false; processing = false
                setArmed(false)
                if (event.optString("kind") == "error") {
                    applyVisualState(OverlayVisualState.Error)
                    showToast("语音输入失败，请检查 OpenLess 中的配置")
                }
                if (boundDockId > 0L) {
                    OpenLessDockBridge.retireNativeSessionUuid(session)
                    OpenLessDockBridge.emitTerminalIdleForSession(this, boundDockId)
                } else {
                    OpenLessDockBridge.emitTerminalIdleForNativeUuid(this, session)
                }
                if (headlessDockOwned && rootView == null) {
                    val shouldShowDeferredOverlay = pendingShowOverlayAfterHeadless
                    pendingShowOverlayAfterHeadless = false
                    headlessDockOwned = false
                    revokeNativeRoot()
                    demoteTransientBridgeForegroundIfNeeded()
                    if (shouldShowDeferredOverlay && overlayDisplayAllowed() && canDrawOverlays()) {
                        if (!showOverlay()) {
                            stopSelf(latestStartId)
                        }
                    } else {
                        stopSelf(latestStartId)
                    }
                }
            }
        }
    }

    private fun beginNative(translation: Boolean = false) {
        if (nativeMirrorSession != null) return
        val binding = nativeBinding ?: return
        val command = binding.start(translation) ?: return
        pendingNativeVoiceEdit = false
        processing = false
        setArmed(true)
        if (!sendNative(command) && !binding.active) {
            recording = false
            setArmed(false)
            applyVisualState(OverlayVisualState.Error)
        }
    }

    private enum class NativeEndOutcome {
        DELIVERED,
        DEFERRED_UNTIL_STARTED,
        FAILED,
    }

    private fun endNative(cancel: Boolean = false, translation: Boolean = false, quickNote: Boolean = false): NativeEndOutcome {
        val binding = nativeBinding ?: return NativeEndOutcome.FAILED
        if (!binding.active) return NativeEndOutcome.FAILED
        val command = binding.end(cancel = cancel, translation = translation, quickNote = quickNote)
            ?: return if (binding.ending) NativeEndOutcome.DEFERRED_UNTIL_STARTED else NativeEndOutcome.FAILED
        recording = false
        processing = true
        applyVisualState(OverlayVisualState.Processing)
        if (!sendNative(command)) {
            binding.endDeliveryFailed(command.requestId, command.action)
            if (binding.ending) {
                recording = false
                processing = true
                applyVisualState(OverlayVisualState.Processing)
            } else {
                recording = true
                processing = false
                applyVisualState(OverlayVisualState.Recording)
            }
            return NativeEndOutcome.FAILED
        }
        return NativeEndOutcome.DELIVERED
    }

    private fun retireLegacyUuid(uuid: String?, propagateToDockBridge: Boolean = false) {
        val clean = uuid?.trim()?.takeIf { it.isNotEmpty() } ?: return
        retiredLegacyUuids.add(clean)
        if (retiredLegacyUuids.size > 64) {
            retiredLegacyUuids.remove(retiredLegacyUuids.first())
        }
        if (propagateToDockBridge) {
            OpenLessDockBridge.retireNativeSessionUuid(clean)
        }
    }

    private fun readLegacyBackendDictationSnapshot(): Pair<String, String?>? {
        if (nativeCapture != null) return null
        return runCatching {
            OpenLessDockBridgeProtocol.parseLegacyBackendDictationSnapshot(
                OpenLessNative.nativeBackendSnapshot(),
            )
        }.getOrNull()
    }

    /**
     * Authoritatively verifies whether an unbound legacy startup "error"/"cancelled" event reflects
     * actual backend termination (vs. a delayed cancel from an earlier cancelled session A while
     * newer Dock session B is actively starting/recording in the Rust backend).
     */
    internal fun isUnboundLegacyStartupAbortAuthoritative(cleanUuid: String?): Boolean {
        if (nativeCapture != null) return false
        if (legacyActiveSessionUuid != null) return cleanUuid == legacyActiveSessionUuid
        val snapshot = readLegacyBackendDictationSnapshot() ?: return true
        val (phase, snapshotUuid) = snapshot
        if (OpenLessDockBridgeProtocol.isActiveLegacyDictationPhase(phase)) {
            if (cleanUuid == null || snapshotUuid == null || snapshotUuid != cleanUuid) {
                if (snapshotUuid != null && !retiredLegacyUuids.contains(snapshotUuid)) {
                    legacyActiveSessionUuid = snapshotUuid
                    if (legacyDockSessionId > 0L) {
                        OpenLessDockBridge.bindNativeSessionUuid(legacyDockSessionId, snapshotUuid)
                    }
                }
                return false
            }
        }
        return true
    }

    override fun onCapsuleStateChangedWithSession(state: String, message: String?, level: Float, sessionId: String?) {
        if (nativeCapture == null) {
            val cleanUuid = sessionId?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanUuid != null && retiredLegacyUuids.contains(cleanUuid)) {
                return
            }
            val isTerminal = state == "done" || state == "idle" || state == "cancelled" || state == "error"
            val isStartupAbortTerminal = state == "cancelled" || state == "error"
            if (isTerminal) {
                if (cleanUuid != null && legacyActiveSessionUuid != null && cleanUuid != legacyActiveSessionUuid) {
                    retireLegacyUuid(cleanUuid, propagateToDockBridge = true)
                    return
                }
                if (cleanUuid != null && legacyActiveSessionUuid == null && (headlessDockOwned || legacyDockSessionId > 0L)) {
                    if (!isStartupAbortTerminal || !isUnboundLegacyStartupAbortAuthoritative(cleanUuid)) {
                        retireLegacyUuid(cleanUuid, propagateToDockBridge = true)
                        return
                    }
                }
                if (cleanUuid == null && (headlessDockOwned || legacyDockSessionId > 0L)) {
                    if (legacyActiveSessionUuid != null ||
                        !isStartupAbortTerminal ||
                        !isUnboundLegacyStartupAbortAuthoritative(null)
                    ) {
                        return
                    }
                }
                // Normal matching terminal frame: retire locally only so OpenLessOverlayBridge's
                // subsequent dockBridgeListener still consumes this frame and emits idle to Dock.
                retireLegacyUuid(cleanUuid ?: legacyActiveSessionUuid, propagateToDockBridge = false)
                legacyActiveSessionUuid = null
            } else if (cleanUuid != null) {
                if (legacyActiveSessionUuid == null && (headlessDockOwned || legacyDockSessionId > 0L)) {
                    val snapshot = readLegacyBackendDictationSnapshot()
                    val snapshotUuid = snapshot?.second
                    if (snapshot != null &&
                        OpenLessDockBridgeProtocol.isActiveLegacyDictationPhase(snapshot.first) &&
                        snapshotUuid != null &&
                        snapshotUuid != cleanUuid
                    ) {
                        retireLegacyUuid(cleanUuid, propagateToDockBridge = true)
                        return
                    }
                }
                if (legacyActiveSessionUuid != null && legacyActiveSessionUuid != cleanUuid) {
                    if (headlessDockOwned || legacyDockSessionId > 0L) {
                        // Ignore foreign UUID frames while Dock owns the active legacy capture.
                        return
                    }
                    retireLegacyUuid(legacyActiveSessionUuid)
                }
                legacyActiveSessionUuid = cleanUuid
            }
            onCapsuleStateChanged(state, message, level)
            return
        }
        val binding = nativeBinding ?: return
        when (binding.classify(sessionId)) {
            OverlayProducerBinding.Frame.IGNORE -> return
            OverlayProducerBinding.Frame.OWN -> {
                when (state) {
                    "starting" -> if (!binding.ending) {
                        recording = false; processing = false; setArmed(true)
                        applyVisualState(OverlayVisualState.Armed)
                    }
                    "recording" -> if (!binding.ending) { recording = true; processing = false; applyVisualState(OverlayVisualState.Recording) }
                    "transcribing", "polishing" -> { recording = false; processing = true; applyVisualState(OverlayVisualState.Processing) }
                    "done", "idle", "cancelled", "error" -> {
                        recording = false
                        processing = true
                        applyVisualState(OverlayVisualState.Processing)
                    }
                }
            }
            OverlayProducerBinding.Frame.MIRROR -> {
                if (state == "recording") {
                    if (nativeMirrorSession == sessionId && shouldIgnoreOverlayRecordingFrame(processing, message)) return
                    nativeMirrorSession = sessionId
                    recording = true; processing = false
                    applyVisualState(OverlayVisualState.Recording)
                } else if (nativeMirrorSession == sessionId) {
                    recording = false
                    processing = state == "transcribing" || state == "polishing"
                    if (!processing) nativeMirrorSession = null
                    applyVisualState(if (processing) OverlayVisualState.Processing else OverlayVisualState.Idle)
                }
            }
        }
    }

    private lateinit var iconContainer: FrameLayout
    private lateinit var iconButton: ImageView

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nativeAlive = true
        nativeCapture = (application as? OpenLessProducerCaptureOwner)?.producerCaptureBridge
        OpenLessDockBridge.attach(applicationContext)
        if (nativeCapture != null) {
            instance = this
            OpenLessOverlayBridge.listener = this
            return
        }
        runCatching {
            OpenLessNative.nativeRegisterActivityContext(this)
            android.util.Log.i(
                "OpenLessDbg58c22b",
                """{"sessionId":"58c22b","hypothesisId":"A","location":"OpenLessOverlayService.onCreate","message":"registered overlay service context","data":{"hasCtx":${OpenLessNative.nativeHasRegisteredActivityContext()}},"timestamp":${System.currentTimeMillis()}}""",
            )
        }.onFailure { error ->
            android.util.Log.w(
                "OpenLessDbg58c22b",
                """{"sessionId":"58c22b","hypothesisId":"A","location":"OpenLessOverlayService.onCreate","message":"overlay register failed","data":{"error":"${error.message}"},"timestamp":${System.currentTimeMillis()}}""",
            )
        }
        try {
            OpenLessNative.requireBackendContract()
        } catch (error: Throwable) {
            Log.e(TAG, "backend contract handshake failed", error)
            stopSelf()
            return
        }
        instance = this
        OpenLessOverlayBridge.listener = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        Log.i(
            TAG,
            "onStartCommand action=${intent?.action} startId=$startId rootAttached=${rootView?.isAttachedToWindow}",
        )
        when (intent?.action) {
            null, ACTION_SHOW -> showOverlay()
            ACTION_START_RECORDING -> {
                if (nativeCapture != null) {
                    showOverlay()
                    showToast("请点悬浮球开始语音输入")
                    return START_NOT_STICKY
                }
                if (!showOverlay()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (!tryPromoteRecordingForeground()) {
                    abortRecordingStart(startId)
                    return START_NOT_STICKY
                }
                beginDictationFromOverlay()
            }
            ACTION_HIDE -> {
                pendingShowOverlayAfterHeadless = false
                val hasActiveHeadlessCapture = headlessDockOwned && rootView == null &&
                    (recording || processing || nativeBinding?.active == true)
                if (hasActiveHeadlessCapture) {
                    return START_NOT_STICKY
                }
                val hasActiveVisibleLegacyDockCapture = nativeCapture == null &&
                    legacyDockSessionId > 0L &&
                    (recording || processing || sessionOwnership.owned)
                if (hasActiveVisibleLegacyDockCapture) {
                    headlessDockOwned = true
                    hideOverlay()
                    return START_NOT_STICKY
                }
                val hasActiveVisibleNativeDockCapture = nativeCapture != null &&
                    nativeBindingDockSessionId > 0L &&
                    nativeBinding?.active == true
                if (hasActiveVisibleNativeDockCapture) {
                    promoteVisibleNativeDockCaptureToHeadless()
                    hideOverlay()
                    return START_NOT_STICKY
                }
                hideOverlay()
                sessionOwnership.release()
                demoteFromRecordingForeground()
                stopSelf(startId)
            }
            ACTION_REPLACE_OVERLAY -> replaceOverlay()
            ACTION_TOGGLE_EXPAND -> {
                if (overlayDisplayAllowed()) {
                    handleIconClick()
                } else {
                    hideOverlay()
                }
            }
            ACTION_KEYBOARD_CHANGED -> handleKeyboardChanged(intent)
            ACTION_REFRESH_LAYOUT -> refreshOverlayLayout()
            ACTION_DOCK_START -> {
                handleDockBridgeStart(
                    sessionId = intent.getLongExtra(EXTRA_DOCK_SESSION_ID, 0L),
                    startId = startId,
                    foregroundStart = intent.getBooleanExtra(EXTRA_DOCK_FOREGROUND_START, false),
                )
                return if (rootView == null) START_NOT_STICKY else START_STICKY
            }
            ACTION_DOCK_STOP -> {
                handleDockBridgeStop(
                    sessionId = intent.getLongExtra(EXTRA_DOCK_SESSION_ID, 0L),
                    startId = startId,
                )
                return if (rootView == null) START_NOT_STICKY else START_STICKY
            }
            ACTION_DOCK_CANCEL -> {
                handleDockBridgeCancel(
                    sessionId = intent.getLongExtra(EXTRA_DOCK_SESSION_ID, 0L),
                    startId = startId,
                )
                return if (rootView == null) START_NOT_STICKY else START_STICKY
            }
            ACTION_DOCK_TOGGLE -> {
                handleDockBridgeToggle(
                    sessionId = intent.getLongExtra(EXTRA_DOCK_SESSION_ID, 0L),
                    startId = startId,
                    foregroundStart = intent.getBooleanExtra(EXTRA_DOCK_FOREGROUND_START, false),
                )
                return if (rootView == null) START_NOT_STICKY else START_STICKY
            }
            ACTION_DOCK_POLISH -> {
                handleDockBridgePolish(
                    sessionId = intent.getLongExtra(EXTRA_DOCK_SESSION_ID, 0L),
                    startId = startId,
                    foregroundStart = intent.getBooleanExtra(EXTRA_DOCK_FOREGROUND_START, false),
                )
                return if (rootView == null) START_NOT_STICKY else START_STICKY
            }
        }
        return START_STICKY
    }

    internal fun isCaptureActiveForBridge(): Boolean =
        recording || processing || sessionOwnership.owned || nativeBinding?.active == true || nativeMirrorSession != null

    /**
     * Verifies the legacy Rust backend is still running the Dock-owned session before invoking
     * global legacy stop/cancel/polish JNI APIs (which do not accept a session UUID).
     */
    private fun legacyBackendMatchesOwnedSession(): Pair<Boolean, String?> {
        val snapshot = readLegacyBackendDictationSnapshot() ?: return true to null
        val (phase, snapshotUuid) = snapshot
        val ownedUuid = legacyActiveSessionUuid
        if (ownedUuid != null) {
            if (snapshotUuid != null && snapshotUuid != ownedUuid) {
                return false to snapshotUuid
            }
            if (!OpenLessDockBridgeProtocol.isActiveLegacyDictationPhase(phase) && snapshotUuid == null) {
                return false to null
            }
        }
        return true to snapshotUuid
    }

    private fun clearStaleLegacyDockSession(sessionId: Long, startId: Int) {
        legacyDockSessionId = 0L
        retireLegacyUuid(legacyActiveSessionUuid, propagateToDockBridge = true)
        legacyActiveSessionUuid = null
        sessionOwnership.release()
        recording = false
        processing = false
        longPressRecording = false
        setArmed(false)
        demoteFromRecordingForeground()
        applyVisualState(OverlayVisualState.Idle)
        OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
        stopServiceIfRootlessAndIdle(startId)
    }

    private fun stopServiceIfRootlessAndIdle(startId: Int) {
        if (rootView == null && !recording && !processing && !sessionOwnership.owned && nativeBinding?.active != true) {
            val shouldShowDeferredOverlay = pendingShowOverlayAfterHeadless
            pendingShowOverlayAfterHeadless = false
            headlessDockOwned = false
            revokeNativeRoot()
            demoteFromRecordingForeground()
            demoteTransientBridgeForegroundIfNeeded()
            if (shouldShowDeferredOverlay && overlayDisplayAllowed() && canDrawOverlays()) {
                if (!showOverlay()) {
                    stopSelf(startId)
                }
            } else {
                stopSelf(startId)
            }
        }
    }

    private fun demoteTransientBridgeForegroundIfNeeded() {
        if (!transientBridgeForegroundActive) return
        transientBridgeForegroundActive = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION") stopForeground(true)
        }
    }

    private fun handleDockBridgeStart(
        sessionId: Long,
        startId: Int,
        foregroundStart: Boolean = false,
    ) {
        if (foregroundStart && !tryPromoteRecordingForeground(allowNativeBridge = true)) {
            if (!OpenLessDockBridge.isForeignMirroredSession(sessionId)) {
                OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            }
            if (rootView == null && !recording && !processing && !sessionOwnership.owned && nativeBinding?.active != true) {
                headlessDockOwned = false
                stopSelf(startId)
            }
            return
        }
        if (OpenLessDockBridge.consumeAbortedStart(sessionId)) {
            // Immediate STOP/CANCEL arrived before this queued START ran; never open microphone.
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            val hasUnrelatedLiveCapture = recording || processing || sessionOwnership.owned || nativeBinding?.active == true
            if (!hasUnrelatedLiveCapture) {
                demoteFromRecordingForeground()
            }
            demoteTransientBridgeForegroundIfNeeded()
            if (rootView == null && !hasUnrelatedLiveCapture) {
                headlessDockOwned = false
                stopSelf(startId)
            }
            return
        }
        val hasValidReservationOrLiveSession = OpenLessDockBridge.isPendingStartReservation(sessionId) ||
            (OpenLessDockBridge.isDockOwnedSession() && OpenLessDockBridge.activeSessionId() == sessionId)
        if (!hasValidReservationOrLiveSession) {
            // Orphaned START delivered without an active in-process reservation (e.g. after process recreation).
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            demoteTransientBridgeForegroundIfNeeded()
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (nativeCapture == null && instance !== this) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            demoteFromRecordingForeground()
            stopSelf(startId)
            return
        }
        if (OpenLessDockBridge.isForeignMirroredSession(0L) || nativeMirrorSession != null) {
            OpenLessDockBridge.abortPendingDockStart(sessionId)
            val reemitted = OpenLessDockBridge.reemitCurrentPhase(this)
            if (!reemitted && sessionId > 0L) {
                OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            }
            demoteTransientBridgeForegroundIfNeeded()
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (nativeCapture != null) {
            val activeBinding = nativeBinding
            if (activeBinding?.active == true) {
                if (nativeBindingDockSessionId > 0L && nativeBindingDockSessionId == sessionId) {
                    OpenLessDockBridge.beginDockSession(this, sessionId, requiresNativeUuid = true)
                    if (activeBinding.sessionId != null) {
                        val state = if (activeBinding.ending) {
                            OpenLessDockBridgeProtocol.STATE_PROCESSING
                        } else {
                            OpenLessDockBridgeProtocol.STATE_RECORDING
                        }
                        OpenLessDockBridge.emitStateForSession(this, state, sessionId)
                        OpenLessDockBridge.reemitCurrentPhase(this)
                    }
                } else {
                    // Unrelated overlay-native capture already owns the producer; release Dock reservation cleanly.
                    OpenLessDockBridge.abortPendingDockStart(sessionId)
                    if (sessionId > 0L && !OpenLessDockBridge.isSessionActive()) {
                        OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
                    }
                }
                demoteTransientBridgeForegroundIfNeeded()
                return
            }
            val boundSessionId = OpenLessDockBridge.beginDockSession(this, sessionId, requiresNativeUuid = true)
            if (rootView == null) {
                headlessDockOwned = true
                if (ensureHeadlessNativeBinding() == null) {
                    headlessDockOwned = false
                    OpenLessDockBridge.emitTerminalIdleForSession(this, boundSessionId)
                    demoteTransientBridgeForegroundIfNeeded()
                    stopSelf(startId)
                    return
                }
            }
            nativeBindingDockSessionId = boundSessionId
            beginNative(translation = false)
            demoteTransientBridgeForegroundIfNeeded()
            if (nativeBinding?.active != true) {
                nativeBindingDockSessionId = 0L
                if (headlessDockOwned && rootView == null) {
                    headlessDockOwned = false
                    revokeNativeRoot()
                    stopSelf(startId)
                }
                OpenLessDockBridge.emitTerminalIdleForSession(this, boundSessionId)
            }
            return
        }
        if (recording || processing) {
            if (legacyDockSessionId > 0L && legacyDockSessionId == sessionId) {
                OpenLessDockBridge.beginDockSession(this, sessionId)
                val state = if (processing) {
                    OpenLessDockBridgeProtocol.STATE_PROCESSING
                } else {
                    OpenLessDockBridgeProtocol.STATE_RECORDING
                }
                OpenLessDockBridge.emitStateForSession(this, state, sessionId)
                OpenLessDockBridge.reemitCurrentPhase(this)
            } else {
                OpenLessDockBridge.abortPendingDockStart(sessionId)
                if (sessionId > 0L && !OpenLessDockBridge.isSessionActive()) {
                    OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
                }
            }
            return
        }
        val boundSessionId = OpenLessDockBridge.beginDockSession(this, sessionId)
        // Headless recording for OpenLess Dock: NEVER call showOverlay()/attachNewOverlayRoot().
        if (!foregroundStart && !tryPromoteRecordingForeground()) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, boundSessionId)
            if (rootView == null) {
                headlessDockOwned = false
                stopSelf(startId)
            }
            return
        }
        if (rootView == null) {
            headlessDockOwned = true
        }
        retireLegacyUuid(legacyActiveSessionUuid, propagateToDockBridge = true)
        legacyActiveSessionUuid = null
        beginDictationFromOverlay(translation = false)
        if (recording) {
            legacyDockSessionId = boundSessionId
            readLegacyBackendDictationSnapshot()?.let { (phase, snapshotUuid) ->
                if (OpenLessDockBridgeProtocol.isActiveLegacyDictationPhase(phase) &&
                    snapshotUuid != null &&
                    !retiredLegacyUuids.contains(snapshotUuid)
                ) {
                    legacyActiveSessionUuid = snapshotUuid
                    OpenLessDockBridge.bindNativeSessionUuid(boundSessionId, snapshotUuid)
                }
            }
            OpenLessDockBridge.emitStateForSession(this, OpenLessDockBridgeProtocol.STATE_RECORDING, boundSessionId)
        } else {
            legacyDockSessionId = 0L
            OpenLessDockBridge.emitTerminalIdleForSession(this, boundSessionId)
            if (headlessDockOwned && rootView == null) {
                headlessDockOwned = false
                stopSelf(startId)
            }
        }
    }

    private fun handleDockBridgeStop(sessionId: Long, startId: Int) {
        if (!OpenLessDockBridge.matchesStopOrCancelSession(sessionId)) {
            OpenLessDockBridge.markSessionAbortedIfInactive(sessionId)
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (OpenLessDockBridge.markPendingStartAborted(sessionId)) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (nativeCapture == null && instance !== this) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            stopSelf(startId)
            return
        }
        if (nativeCapture != null) {
            if (nativeBinding?.active == true) {
                if (nativeBindingDockSessionId <= 0L || nativeBindingDockSessionId != sessionId) {
                    // Active overlay capture belongs to another producer/session; never stop or fake idle.
                    OpenLessDockBridge.reemitCurrentPhase(this)
                    return
                }
                if (endNative(cancel = false) == NativeEndOutcome.DELIVERED) {
                    OpenLessDockBridge.emitStateForSession(this, OpenLessDockBridgeProtocol.STATE_PROCESSING, sessionId)
                }
            } else if (nativeMirrorSession != null || OpenLessDockBridge.isForeignMirroredSession(sessionId)) {
                OpenLessDockBridge.markForeignStopOrCancelAborted(sessionId)
                OpenLessDockBridge.reemitCurrentPhase(this)
                showToast("当前录音由输入法发起，请在输入法中结束")
            } else {
                OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
                stopServiceIfRootlessAndIdle(startId)
            }
            return
        }
        if (OpenLessDockBridge.isForeignMirroredSession(sessionId)) {
            OpenLessDockBridge.markForeignStopOrCancelAborted(sessionId)
            OpenLessDockBridge.reemitCurrentPhase(this)
            return
        }
        val ownsLegacyDockSession = legacyDockSessionId > 0L && legacyDockSessionId == sessionId
        val bridgeRecording = OpenLessDockBridge.currentLivePhaseState() == OpenLessDockBridgeProtocol.STATE_RECORDING
        if (ownsLegacyDockSession && (recording || bridgeRecording)) {
            val (matchesBackend, _) = legacyBackendMatchesOwnedSession()
            if (!matchesBackend) {
                clearStaleLegacyDockSession(sessionId, startId)
                return
            }
            if (stopRecordingFromOverlay(translation = false)) {
                OpenLessDockBridge.emitStateForSession(this, OpenLessDockBridgeProtocol.STATE_PROCESSING, sessionId)
            }
        } else if (recording || processing || sessionOwnership.owned || OpenLessDockBridge.isSessionActive()) {
            // Unmirrored/non-Dock legacy capture is live; never stop it or report false idle.
            OpenLessDockBridge.reemitCurrentPhase(this)
        } else {
            legacyDockSessionId = 0L
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            stopServiceIfRootlessAndIdle(startId)
        }
    }

    private fun handleDockBridgeCancel(sessionId: Long, startId: Int) {
        if (!OpenLessDockBridge.matchesStopOrCancelSession(sessionId)) {
            OpenLessDockBridge.markSessionAbortedIfInactive(sessionId)
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (OpenLessDockBridge.markPendingStartAborted(sessionId)) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (nativeCapture == null && instance !== this) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            stopSelf(startId)
            return
        }
        if (nativeCapture != null) {
            if (nativeBinding?.active == true) {
                if (nativeBindingDockSessionId <= 0L || nativeBindingDockSessionId != sessionId) {
                    // Active overlay capture belongs to another producer/session; never cancel or fake idle.
                    OpenLessDockBridge.reemitCurrentPhase(this)
                    return
                }
                // Keep native producer alive until terminal "cancelled" event confirms AudioRecord release.
                endNative(cancel = true)
            } else if (nativeMirrorSession != null || OpenLessDockBridge.isForeignMirroredSession(sessionId)) {
                OpenLessDockBridge.markForeignStopOrCancelAborted(sessionId)
                OpenLessDockBridge.reemitCurrentPhase(this)
                showToast("当前录音由输入法发起，请在输入法中取消")
            } else {
                OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
                stopServiceIfRootlessAndIdle(startId)
            }
            return
        }
        if (OpenLessDockBridge.isForeignMirroredSession(sessionId)) {
            OpenLessDockBridge.markForeignStopOrCancelAborted(sessionId)
            OpenLessDockBridge.reemitCurrentPhase(this)
            return
        }
        val ownsLegacyDockSession = legacyDockSessionId > 0L && legacyDockSessionId == sessionId
        val hasLiveLegacySession = recording || processing || sessionOwnership.owned ||
            OpenLessDockBridge.currentLivePhaseState() != OpenLessDockBridgeProtocol.STATE_IDLE
        if (hasLiveLegacySession) {
            if (!ownsLegacyDockSession) {
                // Active legacy capture is not owned by this Dock sessionId; never cancel or fake idle.
                OpenLessDockBridge.reemitCurrentPhase(this)
                return
            }
            val (matchesBackend, cancellingSnapshotUuid) = legacyBackendMatchesOwnedSession()
            if (!matchesBackend) {
                // Backend already finished or moved on to another producer's session; never cancel it.
                clearStaleLegacyDockSession(sessionId, startId)
                return
            }
            try {
                OpenLessNative.nativeCancelDictation()
            } catch (error: Throwable) {
                Log.w(TAG, "legacy dock bridge cancel failed", error)
                showToast("取消录音失败，请重试")
                OpenLessDockBridge.reemitCurrentPhase(this)
                return
            }
            legacyDockSessionId = 0L
            retireLegacyUuid(legacyActiveSessionUuid, propagateToDockBridge = true)
            if (cancellingSnapshotUuid != null &&
                (legacyActiveSessionUuid == null || cancellingSnapshotUuid == legacyActiveSessionUuid)
            ) {
                retireLegacyUuid(cancellingSnapshotUuid, propagateToDockBridge = true)
            }
            legacyActiveSessionUuid = null
            sessionOwnership.release()
            recording = false
            processing = false
            longPressRecording = false
            setArmed(false)
            demoteFromRecordingForeground()
            applyVisualState(OverlayVisualState.Idle)
        }
        OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
        stopServiceIfRootlessAndIdle(startId)
    }

    private fun handleDockBridgeToggle(
        sessionId: Long,
        startId: Int,
        foregroundStart: Boolean = false,
    ) {
        if (OpenLessDockBridge.isPendingStartReservation(sessionId)) {
            handleDockBridgeStart(
                sessionId = sessionId,
                startId = startId,
                foregroundStart = foregroundStart,
            )
            return
        }
        val livePhase = OpenLessDockBridge.currentLivePhaseState()
        val activeNow = (
            if (nativeCapture != null) nativeBinding?.let { it.active && !it.ending } == true else recording
        ) || livePhase == OpenLessDockBridgeProtocol.STATE_RECORDING
        val processingNow = (
            if (nativeCapture != null) nativeBinding?.let { it.active && it.ending } == true else processing
        ) || livePhase == OpenLessDockBridgeProtocol.STATE_PROCESSING
        when {
            processingNow -> {
                if (foregroundStart) {
                    tryPromoteRecordingForeground(allowNativeBridge = true)
                }
                if (OpenLessDockBridge.matchesStopOrCancelSession(sessionId)) {
                    handleDockBridgeCancel(
                        sessionId = sessionId,
                        startId = startId,
                    )
                }
                demoteTransientBridgeForegroundIfNeeded()
            }
            activeNow -> {
                if (foregroundStart) {
                    tryPromoteRecordingForeground(allowNativeBridge = true)
                }
                if (OpenLessDockBridge.matchesStopOrCancelSession(sessionId)) {
                    handleDockBridgeStop(
                        sessionId = sessionId,
                        startId = startId,
                    )
                }
                demoteTransientBridgeForegroundIfNeeded()
            }
            else -> {
                // Idle TOGGLE is already routed to ACTION_DOCK_START by OpenLessDockBridgeReceiver;
                // never restart a microphone capture if the targeted session ended before delivery.
                demoteTransientBridgeForegroundIfNeeded()
                stopServiceIfRootlessAndIdle(startId)
            }
        }
    }

    private fun handleDockBridgePolish(
        sessionId: Long,
        startId: Int,
        foregroundStart: Boolean = false,
    ) {
        if (foregroundStart && !tryPromoteRecordingForeground(allowNativeBridge = true)) {
            if (sessionId > 0L && !OpenLessDockBridge.isForeignMirroredSession(sessionId)) {
                OpenLessDockBridge.emitTerminalIdleForSession(this, sessionId)
            }
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (sessionId > 0L && OpenLessDockBridge.isStartAborted(sessionId)) {
            demoteTransientBridgeForegroundIfNeeded()
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        if (sessionId > 0L && OpenLessDockBridge.isPendingStartReservation(sessionId)) {
            handleDockBridgeStart(
                sessionId = sessionId,
                startId = startId,
                foregroundStart = foregroundStart,
            )
            return
        }
        if (sessionId > 0L && OpenLessDockBridge.isSessionActive() && OpenLessDockBridge.activeSessionId() != sessionId) {
            demoteTransientBridgeForegroundIfNeeded()
            return
        }
        if (nativeCapture != null) {
            val binding = nativeBinding
            val matchesNativeSession = sessionId > 0L && nativeBindingDockSessionId == sessionId
            if (binding != null && binding.active && !binding.ending && matchesNativeSession) {
                val command = binding.auxiliary("voice_edit")
                if (command != null) {
                    sendNative(command)
                } else {
                    // Async native startup has not delivered sessionId yet; replay on "started".
                    pendingNativeVoiceEdit = true
                }
            }
            // Idle POLISH is already dispatched as ACTION_DOCK_START by OpenLessDockBridgeReceiver;
            // never restart an ended/cancelled recording from handleDockBridgePolish.
            demoteTransientBridgeForegroundIfNeeded()
            stopServiceIfRootlessAndIdle(startId)
            return
        }
        val matchesLegacySession = sessionId > 0L && legacyDockSessionId == sessionId
        if (recording && matchesLegacySession) {
            val (matchesBackend, _) = legacyBackendMatchesOwnedSession()
            if (!matchesBackend) {
                clearStaleLegacyDockSession(sessionId, startId)
                demoteTransientBridgeForegroundIfNeeded()
                return
            }
            if (finalizeVoiceEditFromOverlay()) {
                OpenLessDockBridge.emitStateForSession(this, OpenLessDockBridgeProtocol.STATE_PROCESSING, sessionId)
            }
        }
        demoteTransientBridgeForegroundIfNeeded()
        stopServiceIfRootlessAndIdle(startId)
    }

    private fun maybeStopHeadlessAfterTerminalState() {
        legacyDockSessionId = 0L
        demoteFromRecordingForeground()
        if (headlessDockOwned && rootView == null) {
            stopServiceIfRootlessAndIdle(latestStartId)
        }
    }

    override fun onDestroy() {
        nativeAlive = false
        val staleLegacyDockId = legacyDockSessionId
        legacyDockSessionId = 0L
        pendingShowOverlayAfterHeadless = false
        retireLegacyUuid(legacyActiveSessionUuid, propagateToDockBridge = true)
        legacyActiveSessionUuid = null
        revokeNativeRoot()
        if (nativeCapture == null && staleLegacyDockId > 0L) {
            OpenLessDockBridge.emitTerminalIdleForSession(this, staleLegacyDockId)
        }
        sessionOwnership.release()
        if (OpenLessOverlayBridge.listener === this) {
            OpenLessOverlayBridge.listener = null
        }
        hideOverlay()
        if (instance === this) {
            instance = null
        }
        if (nativeCapture == null) runCatching { OpenLessNative.nativeNotifyOverlayDestroyed() }
        android.util.Log.i(
            "OpenLessDbg58c22b",
            """{"sessionId":"58c22b","hypothesisId":"A","location":"OpenLessOverlayService.onDestroy","message":"unregistering overlay service context","timestamp":${System.currentTimeMillis()}}""",
        )
        if (nativeCapture == null) {
            runCatching { OpenLessNative.nativeUnregisterActivityContext(this) }
            runCatching { OpenLessNative.nativeRegisterActivityContext(applicationContext) }
        }
        super.onDestroy()
    }

    override fun onCapsuleStateChanged(state: String, message: String?, level: Float) {
        if (nativeCapture != null) return
        when (state) {
            "recording" -> {
                when (overlayRecordingFrameAction(sessionOwnership.owned, processing, message)) {
                    OverlayRecordingFrameAction.IGNORE -> return
                    OverlayRecordingFrameAction.MIRROR_ONLY -> {
                        recording = true
                        processing = false
                        applyVisualState(OverlayVisualState.Recording)
                        return
                    }
                    OverlayRecordingFrameAction.PROMOTE_AND_SHOW -> {
                        recording = true
                        processing = false
                        if (!tryPromoteRecordingForeground()) {
                            if (shouldAutoCancelOwnedSession(sessionOwnership.owned)) {
                                try {
                                    OpenLessNative.nativeCancelDictation()
                                } catch (error: Throwable) {
                                    Log.w(TAG, "cancel dictation bridge unavailable", error)
                                }
                            }
                            sessionOwnership.release()
                            return
                        }
                        applyVisualState(OverlayVisualState.Recording)
                    }
                }
            }
            "transcribing",
            "polishing" -> {
                sessionOwnership.release()
                recording = false
                processing = true
                applyVisualState(OverlayVisualState.Processing)
            }
            "done" -> {
                sessionOwnership.release()
                recording = false
                processing = false
                setArmed(false)
                maybeStopHeadlessAfterTerminalState()
            }
            "error" -> {
                sessionOwnership.release()
                recording = false
                processing = false
                setArmed(false)
                applyVisualState(OverlayVisualState.Error)
                message?.takeIf { it.isNotBlank() }?.let { showToast(it) }
                maybeStopHeadlessAfterTerminalState()
            }
            "cancelled",
            "idle" -> {
                sessionOwnership.release()
                recording = false
                processing = false
                setArmed(false)
                maybeStopHeadlessAfterTerminalState()
            }
        }
    }

    private fun showOverlay(): Boolean = withOverlayLock {
        if (!overlayDisplayAllowed()) {
            pendingShowOverlayAfterHeadless = false
            clearAllOverlayRoots()
            Log.i(TAG, "overlay show skipped by preference")
            return@withOverlayLock false
        }
        if (nativeCapture != null && headlessDockOwned && rootView == null && nativeBinding?.active == true) {
            // Preserve active headless native Dock capture; attach bubble automatically once recording finishes.
            pendingShowOverlayAfterHeadless = true
            Log.i(TAG, "overlay show deferred until active headless Dock capture ends")
            return@withOverlayLock false
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        reconcileOverlayRoots()
        overlayRoots.lastOrNull()?.let { existing ->
            val params = existing.layoutParams as? WindowManager.LayoutParams
            if (params != null) {
                refreshExistingOverlayLayout(existing, params)
                Log.i(TAG, "overlay already shown roots=${overlayRoots.size}")
                return@withOverlayLock true
            }
            removeOverlayRoot(existing)
            synchronized(overlayRoots) {
                overlayRoots.remove(existing)
            }
            if (rootView === existing) {
                rootView = null
                layoutParams = null
            }
        }
        attachNewOverlayRoot()
    }

    private fun replaceOverlay() = withOverlayLock {
        if (nativeCapture != null && nativeBindingDockSessionId > 0L && nativeBinding?.active == true) {
            if (!overlayDisplayAllowed()) {
                promoteVisibleNativeDockCaptureToHeadless()
                clearAllOverlayRoots()
                return@withOverlayLock
            }
            if (rootView == null) {
                pendingShowOverlayAfterHeadless = true
            }
            Log.i(TAG, "overlay replace deferred until active Dock capture ends")
            return@withOverlayLock
        }
        windowManager = windowManager ?: getSystemService(WINDOW_SERVICE) as WindowManager
        reconcileOverlayRoots()
        val removed = clearAllOverlayRoots()
        if (removed > 0) {
            Log.i(TAG, "overlay replace cleared removed=$removed")
        }
        if (!overlayDisplayAllowed()) {
            Log.i(TAG, "overlay replace skipped by preference")
            return@withOverlayLock
        }
        if (!canDrawOverlays()) {
            Log.i(TAG, "overlay replace skipped no overlay permission")
            return@withOverlayLock
        }
        if (!attachNewOverlayRoot()) {
            return@withOverlayLock
        }
        if (recording) {
            tryPromoteRecordingForeground()
        }
        Log.i(TAG, "overlay replaced roots=1")
    }

    private fun hideOverlay() = withOverlayLock {
        val removed = clearAllOverlayRoots()
        if (!overlayDisplayAllowed()) {
            OpenLessAccessibilityService.sendVocabularyCommand("refresh")
        }
        if (removed > 0) {
            Log.i(TAG, "overlay hidden removed=$removed")
        }
    }

    private fun promoteVisibleNativeDockCaptureToHeadless(): Boolean {
        if (nativeCapture == null || nativeBindingDockSessionId <= 0L || nativeBinding?.active != true) {
            return false
        }
        headlessDockOwned = true
        val activeBinding = nativeBinding
        val previousRoot = nativeRoot
        if (previousRoot != null) {
            previousRoot.setOnClickListener(null)
            previousRoot.setOnTouchListener(null)
            previousRoot.isClickable = false
            previousRoot.isEnabled = false
            nativeRoot = null
        }
        if (activeBinding != null) {
            runCatching {
                nativeCapture?.updateOwner(
                    activeBinding.owner,
                    active = true,
                    attached = true,
                    sensitive = false,
                )
            }
        }
        return true
    }

    private fun clearAllOverlayRoots(): Int {
        if (nativeAlive) {
            promoteVisibleNativeDockCaptureToHeadless()
            if (nativeCapture == null && legacyDockSessionId > 0L && (recording || processing || sessionOwnership.owned)) {
                headlessDockOwned = true
            }
        }
        if (nativeRoot != null || !(headlessDockOwned && nativeBinding?.active == true)) {
            revokeNativeRoot()
        }
        windowManager = windowManager ?: getSystemService(WINDOW_SERVICE) as WindowManager
        val views =
            synchronized(overlayRoots) {
                (overlayRoots + listOfNotNull(rootView)).distinct().also {
                    overlayRoots.clear()
                }
            }
        views.forEach { view ->
            removeOverlayRoot(view)
        }
        rootView = null
        layoutParams = null
        return views.size
    }

    private fun attachNewOverlayRoot(): Boolean {
        val savedPosition = loadSavedPosition()
        val params =
            WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
                    },
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                )
                .apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = savedPosition.first
                    y = savedPosition.second
                }
        layoutParams = params

        val root =
            FrameLayout(this).apply {
                contentDescription = "OpenLess"
                isClickable = true
                isFocusable = false
                if (nativeCapture == null) setOnClickListener { handleIconClick() }
            }
        iconContainer = root
        iconButton = buildIconButton()
        root.addView(
            iconButton,
            FrameLayout.LayoutParams(1, 1, Gravity.CENTER),
        )
        applyOverlaySize(root)
        attachDragHandler(root, params)
        return try {
            windowManager?.addView(root, params)
            headlessDockOwned = false
            rootView = root
            bindNativeRoot(root)
            synchronized(overlayRoots) {
                overlayRoots.add(root)
            }
            Log.i(TAG, "overlay shown x=${params.x} y=${params.y} roots=${overlayRoots.size}")
            applyVisualState(
                when {
                    recording -> OverlayVisualState.Recording
                    processing -> OverlayVisualState.Processing
                    armed -> OverlayVisualState.Armed
                    else -> OverlayVisualState.Idle
                }
            )
            true
        } catch (error: Throwable) {
            Log.w(TAG, "show overlay failed", error)
            layoutParams = null
            false
        }
    }

    private fun canDrawOverlays(): Boolean {
        return OpenLessPermissionBridge.canDrawOverlaysSafely(this)
    }

    private fun overlayDisplayAllowed(): Boolean {
        return OpenLessAndroidPreferences.overlayDisplayAllowed(this)
    }

    private fun refreshExistingOverlayLayout(
        root: FrameLayout,
        params: WindowManager.LayoutParams,
    ) {
        rootView = root
        bindNativeRoot(root)
        layoutParams = params
        iconContainer = root
        (root.getChildAt(0) as? ImageView)?.let { iconButton = it }
        applyOverlaySize(root)
        attachDragHandler(root, params)
        clampToScreen(params)
        windowManager?.updateViewLayout(root, params)
    }

    private fun refreshOverlayLayout() = withOverlayLock {
        windowManager = windowManager ?: getSystemService(WINDOW_SERVICE) as WindowManager
        reconcileOverlayRoots()
        if (!overlayDisplayAllowed()) {
            clearAllOverlayRoots()
            Log.i(TAG, "overlay refresh skipped by preference")
            return@withOverlayLock
        }
        val root = overlayRoots.lastOrNull() ?: rootView
        if (root == null || !root.isAttachedToWindow) {
            Log.i(TAG, "overlay refresh skipped roots=0")
            return@withOverlayLock
        }
        val params = root.layoutParams as? WindowManager.LayoutParams
        if (params == null) {
            Log.i(TAG, "overlay refresh skipped roots=0")
            return@withOverlayLock
        }
        refreshExistingOverlayLayout(root, params)
        val sizeDp = OpenLessAndroidPreferences.overlaySizeDp(this)
        Log.i(TAG, "overlay layout refreshed sizeDp=$sizeDp roots=1")
    }

    private fun reconcileOverlayRoots() {
        val roots =
            synchronized(overlayRoots) {
                (overlayRoots + listOfNotNull(rootView))
                    .distinct()
                    .filter { it.isAttachedToWindow }
                    .also {
                        overlayRoots.clear()
                        overlayRoots.addAll(it)
                    }
            }
        if (roots.isEmpty()) {
            if (!(headlessDockOwned && nativeBinding?.active == true)) {
                revokeNativeRoot()
            }
            rootView = null
            layoutParams = null
            return
        }
        roots.dropLast(1).forEach { staleRoot ->
            removeOverlayRoot(staleRoot)
            synchronized(overlayRoots) {
                overlayRoots.remove(staleRoot)
            }
        }
        val activeRoot = roots.last()
        synchronized(overlayRoots) {
            overlayRoots.clear()
            overlayRoots.add(activeRoot)
        }
        rootView = activeRoot
        layoutParams = activeRoot.layoutParams as? WindowManager.LayoutParams
        Log.i(TAG, "reconciled overlay roots kept=1 removed=${roots.size - 1}")
    }

    private fun removeOverlayRoot(view: FrameLayout) {
        try {
            if (view.isAttachedToWindow) {
                windowManager?.removeViewImmediate(view)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "remove overlay root failed", error)
        }
    }

    private fun buildIconButton(): ImageView {
        return ImageView(this).apply {
            setImageResource(R.drawable.ic_overlay_logo)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(0, 0, 0, 0)
            contentDescription = "OpenLess"
            isClickable = false
            isFocusable = false
        }
    }

    private fun applyOverlaySize(container: FrameLayout) {
        if (!::iconButton.isInitialized) return
        val sizeDp = OpenLessAndroidPreferences.overlaySizeDp(this)
        val paddingDp = overlayPaddingDp(sizeDp)
        val imageSizePx = dp((sizeDp - paddingDp * 2).coerceAtLeast(MIN_ICON_IMAGE_SIZE_DP))
        val paddingPx = dp(paddingDp)
        container.setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
        (iconButton.layoutParams as? FrameLayout.LayoutParams)?.let { childParams ->
            childParams.width = imageSizePx
            childParams.height = imageSizePx
            childParams.gravity = Gravity.CENTER
            iconButton.layoutParams = childParams
        }
        container.requestLayout()
        Log.i(TAG, "overlay size applied sizeDp=$sizeDp imagePx=$imageSizePx")
    }

    private fun overlayPaddingDp(sizeDp: Int): Int {
        return (sizeDp * ICON_PADDING_DP / DEFAULT_ICON_SIZE_DP).coerceIn(8, 20)
    }

    private fun handleIconClick() {
        if (nativeCapture != null) {
            val binding = nativeBinding ?: return
            if (nativeMirrorSession != null || binding.ending) return
            if (binding.active) endNative() else if (isTapActivationMode()) beginNative()
            return
        }
        if (processing) return
        if (recording) {
            stopRecordingFromOverlay()
            return
        }
        if (!isTapActivationMode()) {
            return
        }
        startRecordingFromOverlay()
    }

    private fun handleKeyboardChanged(intent: Intent) {
        val visible = intent.getBooleanExtra(EXTRA_KEYBOARD_VISIBLE, false)
        keyboardVisible = visible
        Log.i(TAG, "keyboard changed visible=$visible")
        if (visible) {
            showOverlay()
            return
        }
        if (!recording && !processing && nativeBinding?.active != true) {
            hideOverlay()
        }
    }

    private fun attachDragHandler(view: View, params: WindowManager.LayoutParams) {
        val native = nativeCapture != null
        val capturedBinding = if (native) nativeBinding else null
        if (native && (capturedBinding == null || nativeRoot !== view)) return
        view.setOnTouchListener { touchedView, event ->
            if (native && (capturedBinding == null || touchedView !== view || !nativeListenerLive(view, capturedBinding))) {
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    swipeConsumed = false
                    longPressRecording = false
                    pendingSwipe = null
                    if (processing && !(nativeCapture != null && nativeBinding?.active == true)) {
                        return@setOnTouchListener true
                    }
                    dragStartX = event.rawX.toInt()
                    dragStartY = event.rawY.toInt()
                    paramStartX = params.x
                    paramStartY = params.y
                    if (!isTapActivationMode() && !recording && !processing) {
                        longPressRecording = true
                        startRecordingFromOverlay()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX.toInt() - dragStartX
                    val dy = event.rawY.toInt() - dragStartY
                    val verticalSwipe = detectVerticalSwipe(dx, dy)
                    if (
                        (recording || (nativeCapture != null && nativeBinding?.active == true)) &&
                            verticalSwipe != null &&
                            gestureAction(verticalSwipe) != "none" &&
                            !swipeConsumed
                    ) {
                        pendingSwipe = verticalSwipe
                        swipeConsumed = true
                        applySwipePreview(verticalSwipe)
                        return@setOnTouchListener true
                    }
                    val swipe = detectHorizontalSwipe(dx, dy)
                    if (
                        (recording || armed || longPressRecording || (nativeCapture != null && nativeBinding?.active == true)) &&
                            swipe != null &&
                            gestureAction(swipe) != "none" &&
                            !swipeConsumed
                    ) {
                        pendingSwipe = swipe
                        swipeConsumed = true
                        applySwipePreview(swipe)
                        return@setOnTouchListener true
                    }
                    if (
                        !processing &&
                            !armed &&
                            !recording &&
                            !longPressRecording &&
                            (abs(dx) > DRAG_SLOP_PX || abs(dy) > DRAG_SLOP_PX)
                    ) {
                        dragging = true
                        params.x = paramStartX + dx
                        params.y = paramStartY + dy
                        clampToScreen(params)
                        rootView?.let { windowManager?.updateViewLayout(it, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        val swipe = pendingSwipe
                        if (swipe != null) {
                            commitSwipe(swipe)
                        } else if (longPressRecording || (!isTapActivationMode() && recording)) {
                            stopRecordingFromOverlay()
                        } else if (!isTapActivationMode()) {
                            setArmed(false)
                        } else if (!swipeConsumed) {
                            touchedView.performClick()
                        }
                    } else {
                        savePosition(params.x, params.y)
                    }
                    longPressRecording = false
                    pendingSwipe = null
                    swipeConsumed = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (nativeCapture != null) {
                        if (nativeBinding?.active == true) endNative(cancel = true)
                        longPressRecording = false
                        pendingSwipe = null
                        swipeConsumed = false
                        return@setOnTouchListener true
                    }
                    if (longPressRecording || (!isTapActivationMode() && recording)) {
                        stopRecordingFromOverlay()
                    }
                    longPressRecording = false
                    pendingSwipe = null
                    swipeConsumed = false
                    true
                }
                else -> false
            }
        }
    }

    private fun applyVisualState(state: OverlayVisualState) {
        if (!::iconContainer.isInitialized || !::iconButton.isInitialized) return
        val (alpha, fill, stroke, strokeWidth, enabled) =
            when (state) {
                OverlayVisualState.Idle ->
                    VisualStyle(
                        alpha = 0.58f,
                        fill = Color.parseColor("#66202A36"),
                        stroke = Color.parseColor("#66FFFFFF"),
                        strokeWidth = 1,
                        enabled = true,
                    )
                OverlayVisualState.Armed ->
                    VisualStyle(
                        alpha = 1f,
                        fill = Color.parseColor("#E6111827"),
                        stroke = Color.parseColor("#38BDF8"),
                        strokeWidth = 3,
                        enabled = true,
                    )
                OverlayVisualState.Recording ->
                    VisualStyle(
                        alpha = 1f,
                        fill = Color.parseColor("#E6111827"),
                        stroke = Color.parseColor("#F43F5E"),
                        strokeWidth = 3,
                        enabled = true,
                    )
                OverlayVisualState.Processing ->
                    VisualStyle(
                        alpha = 0.86f,
                        fill = Color.parseColor("#D1111827"),
                        stroke = Color.parseColor("#38BDF8"),
                        strokeWidth = 2,
                        enabled = true,
                    )
                OverlayVisualState.Error ->
                    VisualStyle(
                        alpha = 0.95f,
                        fill = Color.parseColor("#E67F1D1D"),
                        stroke = Color.parseColor("#EF4444"),
                        strokeWidth = 2,
                        enabled = true,
                    )
            }
        iconContainer.alpha = alpha
        iconContainer.isEnabled = enabled
        iconContainer.background = circleDrawable(fill, stroke, dp(strokeWidth))
        iconButton.isEnabled = enabled
    }

    private fun setArmed(value: Boolean) {
        armed = value
        if (!recording && !processing) {
            applyVisualState(if (value) OverlayVisualState.Armed else OverlayVisualState.Idle)
        }
    }

    private fun detectHorizontalSwipe(dx: Int, dy: Int): SwipeDirection? {
        if (abs(dx) < dp(SWIPE_THRESHOLD_DP)) return null
        if (abs(dy) > abs(dx) * SWIPE_VERTICAL_RATIO) return null
        return if (dx < 0) SwipeDirection.Left else SwipeDirection.Right
    }

    private fun detectVerticalSwipe(dx: Int, dy: Int): SwipeDirection? {
        if (abs(dy) < dp(SWIPE_THRESHOLD_DP)) return null
        if (abs(dx) > abs(dy) * SWIPE_VERTICAL_RATIO) return null
        return if (dy < 0) SwipeDirection.Up else SwipeDirection.Down
    }

    private fun gestureAction(direction: SwipeDirection): String {
        return OpenLessAndroidPreferences.overlayGestureAction(this, direction.name.lowercase())
    }

    private fun applySwipePreview(direction: SwipeDirection) {
        when (gestureAction(direction)) {
            "quick_note",
            "translation",
            "style_pack" -> applyVisualState(OverlayVisualState.Processing)
            "voice_edit" -> applyVisualState(OverlayVisualState.Processing)
            "cancel" -> applyVisualState(OverlayVisualState.Error)
            else -> Unit
        }
    }

    private fun commitSwipe(direction: SwipeDirection) {
        if (nativeCapture != null) {
            val binding = nativeBinding ?: return
            if (!binding.active || nativeMirrorSession != null) return
            when (gestureAction(direction)) {
                "quick_note" -> endNative(quickNote = true)
                "translation" -> endNative(translation = true)
                "cancel" -> endNative(cancel = true)
                "style_pack", "voice_edit" -> {
                    val action = if (gestureAction(direction) == "style_pack") "style" else "voice_edit"
                    val command = binding.auxiliary(action)
                    if (command != null) sendNative(command)
                    else showToast("录音尚未就绪，此手势未执行；仍可取消")
                }
            }
            return
        }
        Log.i(TAG, "commit swipe direction=$direction recording=$recording processing=$processing")
        when (gestureAction(direction)) {
            "quick_note" -> stopQuickNoteFromOverlay()
            "translation" -> stopRecordingFromOverlay(translation = true)
            "style_pack" -> {
                switchStylePackFromOverlay()
                if (recording) stopRecordingFromOverlay()
            }
            "voice_edit" -> finalizeVoiceEditFromOverlay()
            "cancel" -> cancelRecordingFromOverlay(direction)
            else -> Unit
        }
    }

    private fun cancelRecordingFromOverlay(direction: SwipeDirection) {
        if (nativeCapture != null) { if (gestureAction(direction) == "cancel") endNative(cancel = true); return }
        if (!recording || gestureAction(direction) != "cancel") {
            return
        }
        sessionOwnership.release()
        try {
            OpenLessNative.nativeCancelDictation()
            recording = false
            processing = false
            longPressRecording = false
            setArmed(false)
            applyVisualState(OverlayVisualState.Idle)
            Log.i(TAG, "recording cancelled from overlay direction=$direction")
        } catch (error: Throwable) {
            Log.w(TAG, "cancel dictation bridge unavailable", error)
            applyVisualState(OverlayVisualState.Error)
            showToast("语音服务未就绪，请打开 OpenLess 后重试")
        }
    }

    private fun switchStylePackFromOverlay() {
        if (nativeCapture != null) { nativeBinding?.auxiliary("style")?.let { sendNative(it) }; return }
        try {
            OpenLessNative.nativeSwitchStylePack()
            setArmed(false)
        } catch (error: Throwable) {
            Log.w(TAG, "switch style pack bridge unavailable", error)
            applyVisualState(OverlayVisualState.Error)
            showToast("语音服务未就绪，请打开 OpenLess 后重试")
        }
    }

    private fun finalizeVoiceEditFromOverlay(): Boolean {
        if (nativeCapture != null) {
            val cmd = nativeBinding?.auxiliary("voice_edit") ?: return false
            return sendNative(cmd)
        }
        if (!recording) return false
        return try {
            OpenLessNative.nativeFinalizeVoiceEditFromOverlay()
            sessionOwnership.release()
            recording = false
            processing = true
            setArmed(false)
            applyVisualState(OverlayVisualState.Processing)
            true
        } catch (error: Throwable) {
            Log.w(TAG, "finalize voice edit bridge unavailable", error)
            processing = false
            applyVisualState(OverlayVisualState.Recording)
            showToast("语音服务未就绪，请打开 OpenLess 后重试")
            false
        }
    }

    private fun abortRecordingStart(startId: Int) {
        if (nativeCapture != null) { revokeNativeRoot(); stopSelf(startId); return }
        val owned = sessionOwnership.owned
        sessionOwnership.release()
        recording = false
        processing = false
        if (shouldAutoCancelOwnedSession(owned)) {
            try {
                OpenLessNative.nativeCancelDictation()
            } catch (error: Throwable) {
                Log.w(TAG, "cancel dictation after foreground failure", error)
            }
        }
        stopSelf(startId)
    }

    private fun beginDictationFromOverlay(translation: Boolean = false) {
        if (nativeCapture != null) { beginNative(translation); return }
        try {
            if (translation) {
                OpenLessNative.nativeStartDictationWithTranslation(true)
            } else {
                OpenLessNative.nativeStartDictation()
            }
            sessionOwnership.markStarted()
            recording = true
            processing = false
            setArmed(false)
            applyVisualState(OverlayVisualState.Recording)
        } catch (error: Throwable) {
            sessionOwnership.release()
            Log.w(TAG, "start dictation bridge unavailable", error)
            demoteFromRecordingForeground()
            recording = false
            processing = false
            applyVisualState(OverlayVisualState.Error)
            showToast("语音服务未就绪，请打开 OpenLess 后重试")
        }
    }

    private fun startRecordingFromOverlay(translation: Boolean = false) {
        if (nativeCapture != null) { if (showOverlay()) beginNative(translation); return }
        if (!showOverlay()) {
            return
        }
        if (tryPromoteRecordingForeground()) {
            beginDictationFromOverlay(translation)
            return
        }
        applyVisualState(OverlayVisualState.Error)
    }

    private fun stopRecordingFromOverlay(translation: Boolean = false): Boolean {
        if (nativeCapture != null) { return endNative(translation = translation) == NativeEndOutcome.DELIVERED }
        return try {
            if (translation) {
                OpenLessNative.nativeStopDictationWithTranslation(true)
            } else {
                OpenLessNative.nativeStopDictation()
            }
            sessionOwnership.release()
            recording = false
            processing = true
            applyVisualState(OverlayVisualState.Processing)
            true
        } catch (error: Throwable) {
            Log.w(TAG, "stop dictation bridge unavailable", error)
            if (legacyDockSessionId > 0L && recording) {
                applyVisualState(OverlayVisualState.Recording)
            } else {
                sessionOwnership.release()
                recording = false
                processing = false
                applyVisualState(OverlayVisualState.Error)
            }
            showToast("语音服务未就绪，请打开 OpenLess 后重试")
            false
        }
    }

    private fun demoteFromRecordingForeground() {
        if (nativeCapture != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION") stopForeground(true)
        }
    }

    private fun stopQuickNoteFromOverlay() {
        if (nativeCapture != null) { endNative(quickNote = true); return }
        sessionOwnership.release()
        try {
            recording = false
            processing = true
            applyVisualState(OverlayVisualState.Processing)
            OpenLessNative.nativeStopDictationAsQuickNote()
        } catch (error: Throwable) {
            Log.w(TAG, "stop quick note bridge unavailable", error)
            recording = false
            processing = false
            applyVisualState(OverlayVisualState.Error)
            showToast("语音服务未就绪，请打开 OpenLess 后重试")
        }
    }

    private fun tryPromoteRecordingForeground(allowNativeBridge: Boolean = false): Boolean {
        if (nativeCapture != null && !allowNativeBridge) return false
        if (
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            showToast("请先授予麦克风权限")
            return false
        }
        val notification = buildNotification(if (nativeCapture != null) "语音服务" else "录音中")
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            if (nativeCapture != null) {
                transientBridgeForegroundActive = true
            }
            true
        } catch (error: SecurityException) {
            Log.w(TAG, "microphone foreground service not allowed from current state", error)
            showToast("系统限制后台录音，请在 OpenLess 内开始")
            false
        } catch (error: IllegalStateException) {
            // Android 12+ ForegroundServiceStartNotAllowedException subclasses IllegalStateException.
            Log.w(TAG, "microphone foreground service start blocked by background restriction", error)
            showToast("系统限制后台录音，请在 OpenLess 内开始")
            false
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val channelId = "openless_overlay"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "OpenLess Overlay",
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
        return Notification.Builder(this, channelId)
            .setContentTitle("OpenLess")
            .setContentText(contentText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .build()
    }

    private fun circleDrawable(color: Int, strokeColor: Int, strokeWidth: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(strokeWidth, strokeColor)
        }
    }

    private fun overlaySize(): Int {
        val root = rootView
        val measured = maxOf(root?.width ?: 0, root?.height ?: 0)
        return measured.takeIf { it > 0 } ?: dp(OpenLessAndroidPreferences.overlaySizeDp(this))
    }

    private fun clampToScreen(params: WindowManager.LayoutParams) {
        val iconSize = overlaySize()
        val margin = dp(8)
        val maxX = (resources.displayMetrics.widthPixels - iconSize - margin).coerceAtLeast(margin)
        val maxY = (resources.displayMetrics.heightPixels - iconSize - margin).coerceAtLeast(margin)
        params.x = params.x.coerceIn(margin, maxX)
        params.y = params.y.coerceIn(margin, maxY)
    }

    private fun loadSavedPosition(): Pair<Int, Int> {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val defaultX = dp(24)
        val defaultY = dp(120)
        val x = prefs.getInt(PREF_KEY_X, defaultX)
        val y = prefs.getInt(PREF_KEY_Y, defaultY)
        return x to y
    }

    private fun savePosition(x: Int, y: Int) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putInt(PREF_KEY_X, x)
            .putInt(PREF_KEY_Y, y)
            .apply()
    }

    private fun isTapActivationMode(): Boolean {
        return OpenLessAndroidPreferences.overlayActivationMode(this) == "tap"
    }

    private fun showToast(message: String) {
        OpenLessNativeNotice.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private inline fun <T> withOverlayLock(block: () -> T): T {
        return synchronized(overlayLock) {
            block()
        }
    }

    private data class VisualStyle(
        val alpha: Float,
        val fill: Int,
        val stroke: Int,
        val strokeWidth: Int,
        val enabled: Boolean,
    )

    private enum class OverlayVisualState {
        Idle,
        Armed,
        Recording,
        Processing,
        Error,
    }

    private enum class SwipeDirection {
        Left,
        Right,
        Up,
        Down,
    }

    companion object {
        private val nativeIdentities = AtomicLong(0)
        private fun nextNativeIdentity(): Long {
            while (true) {
                val old = nativeIdentities.get()
                check(old < Long.MAX_VALUE) { "Overlay request identity exhausted" }
                if (nativeIdentities.compareAndSet(old, old + 1)) return old + 1
            }
        }

        const val ACTION_SHOW = "com.openless.app.overlay.SHOW"
        const val ACTION_HIDE = "com.openless.app.overlay.HIDE"
        const val ACTION_REPLACE_OVERLAY = "com.openless.app.overlay.REPLACE_OVERLAY"
        const val ACTION_REFRESH_LAYOUT = "com.openless.app.overlay.REFRESH_LAYOUT"
        const val ACTION_TOGGLE_EXPAND = "com.openless.app.overlay.TOGGLE_EXPAND"
        const val ACTION_START_RECORDING = "com.openless.app.overlay.START_RECORDING"
        const val ACTION_KEYBOARD_CHANGED = "com.openless.app.overlay.KEYBOARD_CHANGED"
        const val ACTION_DOCK_START = "com.openless.app.overlay.DOCK_START"
        const val ACTION_DOCK_STOP = "com.openless.app.overlay.DOCK_STOP"
        const val ACTION_DOCK_CANCEL = "com.openless.app.overlay.DOCK_CANCEL"
        const val ACTION_DOCK_TOGGLE = "com.openless.app.overlay.DOCK_TOGGLE"
        const val ACTION_DOCK_POLISH = "com.openless.app.overlay.DOCK_POLISH"
        const val EXTRA_DOCK_SESSION_ID = "dock_session_id"
        const val EXTRA_DOCK_FOREGROUND_START = "dock_foreground_start"
        const val EXTRA_KEYBOARD_VISIBLE = "keyboard_visible"
        const val EXTRA_KEYBOARD_TOP = "keyboard_top"
        const val EXTRA_KEYBOARD_BOTTOM = "keyboard_bottom"
        private const val DEFAULT_ICON_SIZE_DP = 72
        private const val MIN_ICON_IMAGE_SIZE_DP = 32
        private const val ICON_PADDING_DP = 12
        private const val DRAG_SLOP_PX = 8
        private const val SWIPE_THRESHOLD_DP = 56
        private const val SWIPE_VERTICAL_RATIO = 0.6f
        private const val PREFS_NAME = "openless_overlay"
        private const val PREF_KEY_X = "overlay_x"
        private const val PREF_KEY_Y = "overlay_y"
        private const val NOTIFICATION_ID = 42001
        private const val TAG = "OpenLessOverlayService"

        private val overlayLock = Any()
        private val overlayRoots = mutableListOf<FrameLayout>()

        @Volatile
        var instance: OpenLessOverlayService? = null
            private set
    }
}
