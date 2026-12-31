package com.bitlockerdroid.service

/** Complete independent teardown steps even when one fails. Retry only that step
 * while the original admission barrier and resource identities still hold. */
internal class DetachCleanup {
    private var failure: Exception? = null

    fun step(block: () -> Unit) {
        try {
            block()
        } catch (first: Exception) {
            try {
                block()
            } catch (second: Exception) {
                if (second !== first) second.addSuppressed(first)
                val previous = failure
                if (previous == null) failure = second
                else if (previous !== second) previous.addSuppressed(second)
            }
        }
    }

    fun finish() {
        failure?.let { throw it }
    }
}
