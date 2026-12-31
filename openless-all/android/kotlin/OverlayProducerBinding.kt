package com.openless.app

import java.util.UUID

/** Tracks overlay capture request ownership without granting permissions or audio leases. */
internal class OverlayProducerBinding(val owner: CaptureProducerOwner, private val nextRequest: () -> Long) {
    data class Command(
        val action: String,
        val requestId: Long,
        val sessionId: String? = null,
        val translation: Boolean = false,
        val quickNote: Boolean = false,
        val raw: Boolean? = null,
    )
    enum class Frame { OWN, MIRROR, IGNORE }
    var requestId: Long = 0
        private set
    var sessionId: String? = null
        private set
    var active = false
        private set
    var ending = false
        private set
    private var revoked = false
    private var pendingEnd: Command? = null
    private var previousPendingEnd: Command? = null
    private var endSent = false
    private val retired = LinkedHashSet<String>()

    init { require(owner.valid() && owner.source == CaptureProducerSource.OVERLAY) }

    fun start(translation: Boolean = false): Command? {
        if (revoked || active) return null
        val id = nextRequest()
        require(id > 0)
        requestId = id
        sessionId = null
        active = true
        ending = false
        pendingEnd = null
        previousPendingEnd = null
        endSent = false
        return Command("start", id, translation = translation)
    }

    fun end(cancel: Boolean = false, translation: Boolean = false, quickNote: Boolean = false, raw: Boolean? = null): Command? {
        if (revoked || !active) return null
        if (ending && (!cancel || pendingEnd?.action == "cancel")) return null
        if (cancel && pendingEnd != null && pendingEnd?.action == "stop") {
            previousPendingEnd = pendingEnd
        } else {
            previousPendingEnd = null
        }
        ending = true
        val command = Command(if (cancel) "cancel" else "stop", requestId, sessionId, translation, quickNote, raw)
        pendingEnd = command
        if (sessionId == null && !cancel) return null
        endSent = true
        return command
    }

    fun auxiliary(action: String): Command? {
        require(action == "style" || action == "voice_edit")
        if (revoked || !active || ending || sessionId == null) return null
        return Command(action, requestId, sessionId)
    }

    fun started(request: Long, session: String): Command? {
        if (revoked || !active || request != requestId || !canonical(session) || retired.contains(session)) return null
        if (sessionId != null && sessionId != session) return null
        sessionId = session
        val pending = pendingEnd
        if (pending != null && !endSent) {
            endSent = true
            previousPendingEnd = null
            return pending.copy(sessionId = session)
        }
        return null
    }

    fun owns(request: Long, session: String): Boolean =
        !revoked && active && request == requestId && sessionId == session

    fun terminal(request: Long, session: String?): Boolean {
        if (revoked || !active || request != requestId) return false
        if (sessionId != null && session != sessionId) return false
        if (session != null && !canonical(session)) return false
        (sessionId ?: session)?.let { retire(it) }
        active = false
        ending = false
        pendingEnd = null
        previousPendingEnd = null
        endSent = false
        sessionId = null
        return true
    }

    fun rejected(request: Long): Boolean = if (sessionId == null) terminal(request, null) else false

    fun endDeliveryFailed(request: Long, action: String): Boolean {
        if (revoked || !active || request != requestId) return false
        if (pendingEnd?.action != action) return false
        val priorStop = if (action == "cancel") previousPendingEnd else null
        previousPendingEnd = null
        if (priorStop != null) {
            // Failed cancel upgrade must restore the previously queued STOP rather than discarding it.
            pendingEnd = priorStop
            ending = true
            endSent = false
            return true
        }
        ending = false
        endSent = false
        pendingEnd = null
        return true
    }

    fun classify(session: String?): Frame = when {
        revoked || session == null || !canonical(session) || retired.contains(session) -> Frame.IGNORE
        active && sessionId == session -> Frame.OWN
        active -> Frame.IGNORE
        else -> Frame.MIRROR
    }

    fun revoke() {
        sessionId?.let { retire(it) }
        revoked = true
        active = false
        ending = false
        pendingEnd = null
        previousPendingEnd = null
        endSent = false
        sessionId = null
    }
    private fun retire(session: String) {
        retired.add(session)
        if (retired.size > 64) retired.remove(retired.first())
    }
    private fun canonical(value: String): Boolean = value.length == 36 &&
        runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
}
