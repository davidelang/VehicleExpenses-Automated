package com.davidlang.vehicleexpensesautomated.data.sync

import com.davidlang.vehicleexpensesautomated.data.model.ExpensePhotoUrls
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudManifestRolesTest {
    @Test
    fun originalRolesAreNotReceipts() {
        assertFalse(ExpensePhotoUrls.isExpenseReceiptRole("expense_original"))
        assertFalse(ExpensePhotoUrls.isExpenseReceiptRole(CloudManifest.ROLE_EXPENSE_ORIGINAL))
    }

    @Test
    fun photoSummaryNamesMissingItems() {
        val missing = PhotoBackupResult(
            success = true,
            message = "ok",
            missing = listOf("fuel: dash.jpg"),
        )
        val withMissing = SyncResultMessages.photoSummary(
            results = listOf("Drive" to missing),
            anyFailure = false,
            totalUploads = 0,
            totalDownloads = 0,
        )
        val withNone = SyncResultMessages.photoSummary(
            results = listOf("Drive" to missing.copy(missing = emptyList())),
            anyFailure = false,
            totalUploads = 0,
            totalDownloads = 0,
        )
        assertTrue(withMissing != withNone)
        assertTrue(withMissing.contains("dash.jpg"))
        assertFalse(withNone.contains("dash.jpg"))
    }
}
