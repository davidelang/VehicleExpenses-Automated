package com.davidlang.vehicleexpensesautomated.data.transfer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupContentsOAuthExclusionTest {

    @Test
    fun oauthTokenSecrets_isExcluded_andCarriedOver() {
        val path = "shared_prefs/oauth_token_secrets.xml"

        // Excluded from export in both modes
        assertTrue(BackupContents.isExcluded(path, rawFiles = false))
        assertTrue(BackupContents.isExcluded(path, rawFiles = true))

        // Carried over on restore
        assertTrue(BackupContents.carryOver(path))
        assertTrue(BackupContents.carryOver("/$path"))
    }

    @Test
    fun legacyMsalPreferences_remainExcluded_andCarriedOver() {
        val msalPref = "shared_prefs/com.microsoft.identity.client.account_credential_cache.xml"

        assertTrue(BackupContents.isExcluded(msalPref, rawFiles = false))
        assertTrue(BackupContents.isExcluded(msalPref, rawFiles = true))
        assertTrue(BackupContents.carryOver(msalPref))
    }

    @Test
    fun vehicleSettings_notExcluded() {
        val path = "shared_prefs/vehicle_settings.xml"

        // vehicle_settings contains non-secret client IDs and is preserved across backups
        assertFalse(BackupContents.isExcluded(path, rawFiles = false))
        assertFalse(BackupContents.isExcluded(path, rawFiles = true))
    }
}
