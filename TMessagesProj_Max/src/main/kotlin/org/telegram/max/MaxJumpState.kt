package org.telegram.max

/** Identifies the latest asynchronous request to jump to a message. */
class MaxJumpState {
    private var sequence = 0L

    var targetId: Long? = null
        private set

    fun begin(messageId: Long): Long {
        sequence += 1
        targetId = messageId
        return sequence
    }

    fun isCurrent(token: Long): Boolean = targetId != null && token == sequence

    fun complete(token: Long) {
        if (isCurrent(token)) targetId = null
    }

    fun cancel() {
        sequence += 1
        targetId = null
    }
}
