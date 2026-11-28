package com.lastwave.app.playback.neuralfuse

internal enum class ContinuityAction { MIX, HOLD_OUTGOING, WAIT_INCOMING, FINISH, ABORT }

/** Never lower the sole playable deck just because a planned transition clock advanced. */
internal object ContinuityPolicy {
    fun action(incomingAdvancing: Boolean, outgoingEnded: Boolean, handedOver: Boolean, overdue: Boolean): ContinuityAction = when {
        outgoingEnded -> if (incomingAdvancing || overdue) ContinuityAction.FINISH else ContinuityAction.WAIT_INCOMING
        !incomingAdvancing -> if (overdue) {
            if (handedOver) ContinuityAction.FINISH else ContinuityAction.ABORT
        } else ContinuityAction.HOLD_OUTGOING
        else -> ContinuityAction.MIX
    }
}
