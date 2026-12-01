package com.davidlang.vehicleexpensesautomated.data.sync

import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.davidlang.vehicleexpensesautomated.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenResponse
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class MicrosoftAuthResult(
    val email: String,
    val accessToken: String,
    val tokenJsonForRclone: String,
    val driveId: String,
    val driveType: String,
)

@Singleton
class MicrosoftOneDriveAuth @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val tokenStore: OAuthTokenStore,
) {
    private val authEndpoint = Uri.parse(AUTH_URL)
    private val tokenEndpoint = Uri.parse(TOKEN_URL)
    private val serviceConfig = AuthorizationServiceConfiguration(authEndpoint, tokenEndpoint)

    fun effectiveClientId(): String = tokenStore.getEffectiveMicrosoftClientId()

    fun getUserClientId(): String = tokenStore.getMicrosoftUserClientId()

    fun setUserClientId(id: String) = tokenStore.setMicrosoftUserClientId(id)

    fun persistAccountEmail(email: String) {
        tokenStore.setPersistedEmail(PREFS_ONEDRIVE_ACCOUNT, email.trim())
    }

    fun getPersistedAccountEmail(): String? =
        tokenStore.getPersistedEmail(PREFS_ONEDRIVE_ACCOUNT)

    /** Hints for Microsoft account picker — never reads passwords. */
    fun deviceMicrosoftAccountHints(): List<String> {
        return try {
            val am = AccountManager.get(context)
            val types = listOf(
                "com.microsoft.workaccount",
                "com.microsoft.skype.raima",
                "com.microsoft.msa.auth",
            )
            buildList {
                for (type in types) {
                    am.getAccountsByType(type).forEach { acct ->
                        val name = acct.name?.trim().orEmpty()
                        if (name.isNotBlank() && name !in this) add(name)
                    }
                }
            }.sorted()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun signInIntent(loginHint: String? = null): Intent {
        val clientId = effectiveClientId()
        val redirectUri = Uri.parse(OAuthTokenStore.microsoftRedirectUri(BuildConfig.APPLICATION_ID))
        if (clientId.isBlank()) {
            throw IllegalStateException(
                "Microsoft OAuth client ID is not configured. Enter a client ID in settings with redirect URI '$redirectUri'."
            )
        }

        val authRequestBuilder = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            redirectUri,
        )
            .setScopes(SCOPES)
        if (!loginHint.isNullOrBlank()) {
            authRequestBuilder.setLoginHint(loginHint.trim())
        }

        val authService = AuthorizationService(context)
        return try {
            authService.getAuthorizationRequestIntent(authRequestBuilder.build())
        } finally {
            authService.dispose()
        }
    }

    suspend fun completeSignIn(data: Intent?): MicrosoftAuthResult = withContext(Dispatchers.IO) {
        if (data == null) throw IllegalStateException("Microsoft sign-in cancelled or no data returned")
        val resp = AuthorizationResponse.fromIntent(data)
        val ex = AuthorizationException.fromIntent(data)
        if (resp == null) {
            throw IllegalStateException(
                "Microsoft sign-in failed: ${ex?.errorDescription ?: ex?.message ?: "Unknown error"}",
                ex,
            )
        }

        val authService = AuthorizationService(context)
        val tokenResponse = try {
            suspendCancellableCoroutine<TokenResponse> { cont ->
                authService.performTokenRequest(resp.createTokenExchangeRequest()) { response, exception ->
                    if (response != null) {
                        cont.resume(response)
                    } else {
                        cont.resumeWithException(
                            IllegalStateException(
                                "Microsoft token exchange failed: ${exception?.errorDescription ?: exception?.message ?: "Unknown error"}",
                                exception,
                            )
                        )
                    }
                }
            }
        } finally {
            authService.dispose()
        }

        val authState = AuthState(resp, ex)
        authState.update(tokenResponse, null)

        val accessToken = tokenResponse.accessToken ?: throw IllegalStateException("No access token returned")
        var email = OAuthTokenStore.extractEmailFromIdToken(tokenResponse.idToken)
        if (email.isNullOrBlank()) {
            email = fetchGraphMeEmail(accessToken)
        }
        if (email.isNullOrBlank()) {
            throw IllegalStateException("Could not resolve email from Microsoft account")
        }
        val normalizedEmail = email.trim().lowercase()
        tokenStore.saveAuthState(OAuthTokenStore.PROVIDER_MICROSOFT, normalizedEmail, authState)
        persistAccountEmail(normalizedEmail)

        val drive = fetchDefaultDrive(accessToken)
        val tokenJson = OAuthTokenStore.buildRcloneTokenJson(
            accessToken = accessToken,
            expiryMillis = authState.accessTokenExpirationTime,
            refreshToken = authState.refreshToken,
        )
        return@withContext MicrosoftAuthResult(
            email = normalizedEmail,
            accessToken = accessToken,
            tokenJsonForRclone = tokenJson,
            driveId = drive.first,
            driveType = drive.second,
        )
    }

    suspend fun refreshSilent(email: String? = null): MicrosoftAuthResult? = withContext(Dispatchers.IO) {
        val targetEmail = email?.trim()?.takeIf { it.isNotBlank() } ?: getPersistedAccountEmail()
        val authState = tokenStore.loadAuthState(OAuthTokenStore.PROVIDER_MICROSOFT, targetEmail) ?: return@withContext null
        val target = targetEmail ?: tokenStore.getLastAccountEmail(OAuthTokenStore.PROVIDER_MICROSOFT) ?: return@withContext null

        val authService = AuthorizationService(context)
        val latch = CountDownLatch(1)
        var freshToken: String? = null
        var authError: Exception? = null
        try {
            authState.performActionWithFreshTokens(authService) { accessToken, _, ex ->
                try {
                    if (ex != null) {
                        authError = ex
                    } else if (accessToken != null) {
                        freshToken = accessToken
                    } else {
                        authError = IllegalStateException("No access token from Microsoft silent refresh")
                    }
                } finally {
                    latch.countDown()
                }
            }
            latch.await(30, TimeUnit.SECONDS)
        } finally {
            authService.dispose()
        }

        if (authError != null || freshToken == null) {
            return@withContext null
        }

        tokenStore.saveAuthState(OAuthTokenStore.PROVIDER_MICROSOFT, target, authState)
        val drive = try {
            fetchDefaultDrive(freshToken!!)
        } catch (_: Exception) {
            return@withContext null
        }
        val tokenJson = OAuthTokenStore.buildRcloneTokenJson(
            accessToken = freshToken!!,
            expiryMillis = authState.accessTokenExpirationTime,
            refreshToken = authState.refreshToken,
        )
        return@withContext MicrosoftAuthResult(
            email = target,
            accessToken = freshToken!!,
            tokenJsonForRclone = tokenJson,
            driveId = drive.first,
            driveType = drive.second,
        )
    }

    private fun fetchGraphMeEmail(accessToken: String): String? {
        return try {
            val conn = (URL(GRAPH_ME_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $accessToken")
                connectTimeout = 15_000
                readTimeout = 15_000
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val body = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(body)
                val mail = json.optString("mail", "").trim()
                if (mail.isNotBlank()) return mail
                val upn = json.optString("userPrincipalName", "").trim()
                if (upn.isNotBlank()) return upn
                null
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchDefaultDrive(accessToken: String): Pair<String, String> =
        withContext(Dispatchers.IO) {
            val conn = (URL(GRAPH_DRIVE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $accessToken")
                connectTimeout = 15_000
                readTimeout = 15_000
            }
            try {
                val code = conn.responseCode
                val body = if (code in 200..299) {
                    conn.inputStream.bufferedReader().readText()
                } else {
                    conn.errorStream?.bufferedReader()?.readText().orEmpty()
                }
                if (code !in 200..299) {
                    throw IllegalStateException("Could not read OneDrive drive info (HTTP $code)")
                }
                val obj = JSONObject(body)
                val driveId = obj.optString("id", "").trim()
                if (driveId.isBlank()) throw IllegalStateException("OneDrive drive id missing")
                val driveType = obj.optString("driveType", "personal").ifBlank { "personal" }
                driveId to driveType
            } finally {
                conn.disconnect()
            }
        }

    companion object {
        const val PREFS_ONEDRIVE_ACCOUNT = "onedrive_account_name"
        private const val AUTH_URL = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
        private const val TOKEN_URL = "https://login.microsoftonline.com/common/oauth2/v2.0/token"
        private const val GRAPH_ME_URL = "https://graph.microsoft.com/v1.0/me"
        private const val GRAPH_DRIVE_URL = "https://graph.microsoft.com/v1.0/me/drive"
        val SCOPES = listOf(
            "offline_access",
            "openid",
            "email",
            "profile",
            "https://graph.microsoft.com/Files.ReadWrite",
            "https://graph.microsoft.com/User.Read",
        )
    }
}
