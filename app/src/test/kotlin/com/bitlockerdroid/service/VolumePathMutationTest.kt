package com.bitlockerdroid.service

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class VolumePathMutationTest {
    @Test fun pathMutationRejectsAnActiveFileAndItsParentDirectories() {
        val state = VolumeWriteState()
        val ticket = state.begin("/Projects/Report.txt")
        try {
            assertThrows(IOException::class.java) {
                state.withPathMutation { state.checkPathsIdle("/Projects/Report.txt") }
            }
            assertThrows(IOException::class.java) {
                state.withPathMutation { state.checkPathsIdle("/Projects") }
            }
            assertThrows(IOException::class.java) {
                state.withPathMutation { state.checkPathsIdle("/") }
            }
        } finally {
            state.finish(ticket)
        }
        state.withPathMutation { state.checkPathsIdle("/Projects") }
    }

    @Test fun moveDestinationAndCaseInsensitivePathsAreBlocked() {
        val state = VolumeWriteState()
        val ticket = state.begin("/Media/Clip.MP4")
        try {
            // A move checks both its source and destination; an active destination is unsafe too.
            assertThrows(IOException::class.java) {
                state.withPathMutation {
                    state.checkPathsIdle("/other/source.mp4", "/media/clip.mp4")
                }
            }
            assertThrows(IOException::class.java) {
                state.withPathMutation { state.checkPathsIdle("/MEDIA") }
            }
        } finally {
            state.finish(ticket)
        }
    }

    @Test fun siblingNamesAndSimilarPrefixesDoNotConflict() {
        val state = VolumeWriteState()
        val ticket = state.begin("/folder/file")
        try {
            state.withPathMutation {
                state.checkPathsIdle("/folder/file2", "/folderish", "/folder-other")
            }
        } finally {
            state.finish(ticket)
        }
    }

    @Test fun writerCannotEnterBetweenIdleCheckAndPathMutation() {
        val state = VolumeWriteState()
        val executor = Executors.newFixedThreadPool(2)
        val mutationEntered = CountDownLatch(1)
        val releaseMutation = CountDownLatch(1)
        val writerAttempting = CountDownLatch(1)
        val writerEntered = CountDownLatch(1)
        try {
            val mutation = executor.submit {
                state.withPathMutation {
                    state.checkPathsIdle("/target.bin")
                    mutationEntered.countDown()
                    if (!releaseMutation.await(5, TimeUnit.SECONDS)) {
                        throw AssertionError("Timed out waiting to release path mutation")
                    }
                }
            }
            assertTrue("path mutation did not start", mutationEntered.await(3, TimeUnit.SECONDS))

            val writer = executor.submit<VolumeWriteState.Ticket> {
                writerAttempting.countDown()
                state.withMutation {
                    val ticket = state.begin("/target.bin")
                    writerEntered.countDown()
                    ticket
                }
            }
            assertTrue("writer did not start", writerAttempting.await(3, TimeUnit.SECONDS))
            assertFalse("writer entered while idle check was still protected", writerEntered.await(100, TimeUnit.MILLISECONDS))

            releaseMutation.countDown()
            mutation.get(3, TimeUnit.SECONDS)
            val ticket = writer.get(3, TimeUnit.SECONDS)
            assertTrue("writer did not enter after path mutation released", writerEntered.await(3, TimeUnit.SECONDS))
            state.finish(ticket)
        } finally {
            releaseMutation.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun openTicketReservesCaseVariantsUntilFinalSync() {
        val state = VolumeWriteState()
        val ticket = state.withMutation { state.begin("/A/media.bin") }
        state.syncing(ticket)
        assertThrows(IOException::class.java) { state.begin("/a/MEDIA.bin", 0) }
        assertThrows(IOException::class.java) { state.withPathMutation { state.checkPathsIdle("/a/") } }
        state.finish(ticket)
        state.finish(state.begin("/a/MEDIA.bin", 0))
    }

    @Test fun exceptionalPathMutationReleasesExclusivity() {
        val state = VolumeWriteState()
        assertThrows(IllegalStateException::class.java) {
            state.withPathMutation { throw IllegalStateException("mutation failed") }
        }
        state.withPathMutation { state.checkPathsIdle("/after-failure") }
        val ticket = state.withMutation { state.begin("/after-failure") }
        state.finish(ticket)
    }
}
