package com.bitlockerdroid.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialAutoUnlockTest {
    @Test
    fun firstSaveIgnoresOrphanedDisabledFlag() {
        assertTrue(PreferenceHelper.autoUnlockForSave(hasCredential = false, stored = false, requested = null))
    }

    @Test
    fun replacingPasswordOrRecoveryKeyKeepsExistingChoiceByDefault() {
        for (stored in listOf(false, true)) {
            assertEquals(stored, PreferenceHelper.autoUnlockForSave(true, stored, null))
        }
    }

    @Test
    fun explicitChoiceWinsEvenOnFirstSave() {
        for (existing in listOf(false, true)) {
            for (choice in listOf(false, true)) {
                assertEquals(choice, PreferenceHelper.autoUnlockForSave(existing, !choice, choice))
            }
        }
    }
}
