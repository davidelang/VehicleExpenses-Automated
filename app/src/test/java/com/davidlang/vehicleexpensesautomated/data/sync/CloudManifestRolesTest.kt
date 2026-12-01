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
        val result = PhotoBackupResult(
            success = true,
            message = "ok",
            missing = listOf("fuel: dash.jpg"),
        )
        val text = SyncResultMessages.photoSummary(
            results = listOf("Drive" to result),
            anyFailure = false,
            totalUploads = 0,
            totalDownloads = 0,
        )
        assertTrue(text.contains("missing"))
        assertTrue(text.contains("dash.jpg"))
    }
}
