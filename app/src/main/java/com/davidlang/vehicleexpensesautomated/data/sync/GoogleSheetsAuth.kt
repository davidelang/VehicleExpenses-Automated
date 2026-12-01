package com.davidlang.vehicleexpensesautomated.data.sync

import android.content.Intent
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.sheets.v4.Sheets
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GoogleSheetsAuth @Inject constructor(
    private val googleOAuthClient: GoogleOAuthClient,
) {
    fun signInIntent(loginHint: String? = null): Intent =
        googleOAuthClient.buildSignInIntent(listOf(SHEETS_SCOPE), loginHint)

    /** Sheets plus Drive file and readonly browse, for the spreadsheet destination sign-in. */
    fun spreadsheetDestinationSignInIntent(loginHint: String? = null): Intent =
        googleOAuthClient.buildSignInIntent(
            listOf(
                SHEETS_SCOPE,
                GoogleDriveAuth.DRIVE_SCOPE,
                GoogleDriveAuth.DRIVE_READONLY_SCOPE,
            ),
            loginHint,
        )

    fun getLastAccount(): String? = googleOAuthClient.lastAccountEmail()

    suspend fun completeSignIn(data: Intent?): String = googleOAuthClient.completeSignIn(data)

    fun persistAccountEmail(email: String) = googleOAuthClient.persistEmail(PREFS_SHEETS_ACCOUNT, email)

    fun getPersistedAccountEmail(): String? = googleOAuthClient.persistedEmail(PREFS_SHEETS_ACCOUNT)

    fun resolveAccountFromHint(hint: String?): String? =
        googleOAuthClient.resolveAccountFromHint(hint, PREFS_SHEETS_ACCOUNT)

    fun getUserClientId(): String = googleOAuthClient.getUserClientId()

    fun setUserClientId(id: String) = googleOAuthClient.setUserClientId(id)

    fun buildSheetsServiceForAccountName(accountName: String): Sheets {
        val resolved = resolveAccountFromHint(accountName)
            ?: throw IllegalStateException("No Google account signed in for Sheets")
        val initializer = googleOAuthClient.bearerRequestInitializer(resolved, SHEETS_SCOPE)
        return Sheets.Builder(NetHttpTransport(), GsonFactory.getDefaultInstance(), initializer)
            .setApplicationName("VehicleExpenses-Automated")
            .build()
    }

    companion object {
        const val PREFS_SHEETS_ACCOUNT = "sheets_account_name"
        const val SHEETS_SCOPE = "https://www.googleapis.com/auth/spreadsheets"
        /** Origin device id assigned to human-created sheet rows without Origin Device ID. */
        const val SHEET_IMPORT_ORIGIN = "sheet-import"
    }
}
