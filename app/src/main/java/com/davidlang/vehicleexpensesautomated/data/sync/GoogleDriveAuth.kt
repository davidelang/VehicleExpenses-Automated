package com.davidlang.vehicleexpensesautomated.data.sync

import android.content.Intent
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GoogleDriveAuth @Inject constructor(
    private val googleOAuthClient: GoogleOAuthClient,
) {
    fun signInIntent(loginHint: String? = null): Intent =
        googleOAuthClient.buildSignInIntent(listOf(DRIVE_SCOPE), loginHint)

    /** Sign-in that adds [DRIVE_READONLY_SCOPE] for hybrid browse (all + shared files). */
    fun readonlyBrowseSignInIntent(loginHint: String? = null): Intent =
        googleOAuthClient.buildSignInIntent(listOf(DRIVE_SCOPE, DRIVE_READONLY_SCOPE), loginHint)

    fun hasReadonlyBrowseScope(accountEmail: String? = null): Boolean =
        googleOAuthClient.hasScope(DRIVE_READONLY_SCOPE, accountEmail)

    fun getLastAccount(): String? = googleOAuthClient.lastAccountEmail()

    suspend fun completeSignIn(data: Intent?): String = googleOAuthClient.completeSignIn(data)

    fun persistAccountEmail(email: String) = googleOAuthClient.persistEmail(PREFS_DRIVE_ACCOUNT, email)

    fun getPersistedAccountEmail(): String? = googleOAuthClient.persistedEmail(PREFS_DRIVE_ACCOUNT)

    fun resolveAccountFromHint(hint: String?): String? =
        googleOAuthClient.resolveAccountFromHint(hint, PREFS_DRIVE_ACCOUNT)

    fun getUserClientId(): String = googleOAuthClient.getUserClientId()

    fun setUserClientId(id: String) = googleOAuthClient.setUserClientId(id)

    fun buildDriveServiceForAccountName(accountName: String): Drive {
        val resolved = resolveAccountFromHint(accountName)
            ?: throw IllegalStateException("No Google account signed in for Drive")
        val initializer = googleOAuthClient.bearerRequestInitializer(resolved, DRIVE_SCOPE)
        return Drive.Builder(NetHttpTransport(), GsonFactory.getDefaultInstance(), initializer)
            .setApplicationName("VehicleExpenses-Automated")
            .build()
    }

    fun buildDriveServiceReadOnlyForAccountName(accountName: String): Drive {
        val resolved = resolveAccountFromHint(accountName)
            ?: throw IllegalStateException("No Google account signed in for Drive")
        val initializer = googleOAuthClient.bearerRequestInitializer(resolved, DRIVE_READONLY_SCOPE)
        return Drive.Builder(NetHttpTransport(), GsonFactory.getDefaultInstance(), initializer)
            .setApplicationName("VehicleExpenses-Automated")
            .build()
    }

    companion object {
        const val PREFS_DRIVE_ACCOUNT = "drive_account_name"
        const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val DRIVE_READONLY_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
    }
}
