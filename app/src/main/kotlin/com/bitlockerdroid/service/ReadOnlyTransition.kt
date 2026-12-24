package com.bitlockerdroid.service

/** Publish the new policy only after the old writer and optional mount have been replaced. */
internal object ReadOnlyTransition {
    fun change(
        writes: VolumeWriteState,
        writerLock: Any,
        previous: Boolean,
        requested: Boolean,
        detach: () -> Unit,
        resetWriter: () -> Unit,
        mount: ((Boolean) -> Unit)?,
        publish: (Boolean) -> Unit
    ) {
        writes.withWritesDrained {
            detach()
            // Exclude lazy writer initialization until the preference matches the new mount.
            synchronized(writerLock) {
                resetWriter()
                if (mount != null) {
                    try {
                        mount(requested)
                    } catch (failure: Exception) {
                        // Never roll preferences forward on failure, even when restoration fails.
                        try {
                            mount(previous)
                        } catch (rollback: Exception) {
                            failure.addSuppressed(rollback)
                        }
                        throw failure
                    }
                }
                publish(requested)
            }
        }
    }
}
