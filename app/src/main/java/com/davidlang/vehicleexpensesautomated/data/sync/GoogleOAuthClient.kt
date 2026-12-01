package com.davidlang.vehicleexpensesautomated.data.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.davidlang.vehicleexpensesautomated.BuildConfig
import com.google.api.client.http.HttpExecuteInterceptor
import com.google.api.client.http.HttpRequestInitializer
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

@Singleton
class GoogleOAuthClient @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val tokenStore: OAuthTokenStore,
) {
    private val authEndpoint = Uri.parse(AUTH_URL)
    private val tokenEndpoint = Uri.parse(TOKEN_URL)
    private val serviceConfig = AuthorizationServiceConfiguration(authEndpoint, tokenEndpoint)

    fun effectiveClientId(): String = tokenStore.getEffectiveGoogleClientId()

    fun getUserClientId(): String = tokenStore.getGoogleUserClientId()

    fun setUserClientId(id: String) = tokenStore.setGoogleUserClientId(id)

    fun buildSignInIntent(scopes: Collection<String>, loginHint: String? = null): Intent {
        val clientId = effectiveClientId()
        val redirectUri = Uri.parse(OAuthTokenStore.googleRedirectUri(BuildConfig.APPLICATION_ID))
        if (clientId.isBlank()) {
            throw IllegalStateException(
                "Google OAuth client ID is not configured. Enter a client ID in settings with redirect URI '$redirectUri'."
            )
        }

        val allScopes = linkedSetOf("openid", "email")
        if (!loginHint.isNullOrBlank()) {
            val existing = tokenStore.loadAuthState(OAuthTokenStore.PROVIDER_GOOGLE, loginHint)
            existing?.scopeSet?.let { allScopes.addAll(it) }
        }
        allScopes.addAll(scopes)

        val authRequestBuilder = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            redirectUri,
        )
            .setScopes(allScopes)
            .setAdditionalParameters(
                mapOf(
                    "access_type" to "offline",
                    "include_granted_scopes" to "true",
                    "prompt" to "consent",
                )
            )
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

    suspend fun completeSignIn(data: Intent?): String = withContext(Dispatchers.IO) {
        if (data == null) throw IllegalStateException("Google sign-in cancelled or no data returned")
        val resp = AuthorizationResponse.fromIntent(data)
        val ex = AuthorizationException.fromIntent(data)
        if (resp == null) {
            throw IllegalStateException(
                "Google sign-in failed: ${ex?.errorDescription ?: ex?.message ?: "Unknown error"}",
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
                                "Google token exchange failed: ${exception?.errorDescription ?: exception?.message ?: "Unknown error"}",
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

        var email = OAuthTokenStore.extractEmailFromIdToken(tokenResponse.idToken)
        if (email.isNullOrBlank()) {
            email = fetchGoogleUserInfoEmail(tokenResponse.accessToken)
        }
        if (email.isNullOrBlank()) {
            throw IllegalStateException("Could not resolve email from Google sign-in")
        }
        val normalizedEmail = email.trim().lowercase()
        tokenStore.saveAuthState(OAuthTokenStore.PROVIDER_GOOGLE, normalizedEmail, authState)
        return@withContext normalizedEmail
    }

    fun blockingAccessToken(accountEmail: String?, requiredScope: String): String {
        val targetEmail = accountEmail?.trim()?.takeIf { it.isNotBlank() }
            ?: tokenStore.getLastAccountEmail(OAuthTokenStore.PROVIDER_GOOGLE)

        if (targetEmail.isNullOrBlank()) {
            val recoveryIntent = try { buildSignInIntent(listOf(requiredScope)) } catch (_: Exception) { null }
            throw OAuthRecoverableException(recoveryIntent, "Sign in with Google first")
        }

        val authState = tokenStore.loadAuthState(OAuthTokenStore.PROVIDER_GOOGLE, targetEmail)
        if (authState == null) {
            val recoveryIntent = try { buildSignInIntent(listOf(requiredScope), targetEmail) } catch (_: Exception) { null }
            throw OAuthRecoverableException(recoveryIntent, "Sign in with Google first")
        }

        if (authState.scopeSet?.isNotEmpty() == true && !authState.scopeSet!!.contains(requiredScope)) {
            val recoveryIntent = try { buildSignInIntent(listOf(requiredScope), targetEmail) } catch (_: Exception) { null }
            throw OAuthRecoverableException(recoveryIntent, "Google authorization needed for $requiredScope")
        }

        val authService = AuthorizationService(context)
        var freshToken: String? = null
        var authException: Exception? = null
        val latch = CountDownLatch(1)
        try {
            authState.performActionWithFreshTokens(authService) { accessToken, _, ex ->
                try {
                    if (ex != null) {
                        authException = ex
                    } else if (accessToken != null) {
                        freshToken = accessToken
                    } else {
                        authException = IllegalStateException("No access token returned")
                    }
                } finally {
                    latch.countDown()
                }
            }
            latch.await(30, TimeUnit.SECONDS)
        } finally {
            authService.dispose()
        }

        if (authException != null) {
            val recoveryIntent = try { buildSignInIntent(listOf(requiredScope), targetEmail) } catch (_: Exception) { null }
            throw OAuthRecoverableException(
                recoveryIntent,
                "Google token refresh failed: ${authException?.message}",
                authException,
            )
        }

        if (freshToken == null) {
            val recoveryIntent = try { buildSignInIntent(listOf(requiredScope), targetEmail) } catch (_: Exception) { null }
            throw OAuthRecoverableException(recoveryIntent, "No Google access token available")
        }

        tokenStore.saveAuthState(OAuthTokenStore.PROVIDER_GOOGLE, targetEmail, authState)
        return freshToken!!
    }

    fun bearerRequestInitializer(accountEmail: String?, requiredScope: String): HttpRequestInitializer {
        return HttpRequestInitializer { request ->
            request.interceptor = HttpExecuteInterceptor { req ->
                val token = blockingAccessToken(accountEmail, requiredScope)
                req.headers.authorization = "Bearer $token"
            }
        }
    }

    fun hasScope(scope: String, accountEmail: String? = null): Boolean {
        val targetEmail = accountEmail?.trim()?.takeIf { it.isNotBlank() }
            ?: tokenStore.getLastAccountEmail(OAuthTokenStore.PROVIDER_GOOGLE)
            ?: return false
        val state = tokenStore.loadAuthState(OAuthTokenStore.PROVIDER_GOOGLE, targetEmail) ?: return false
        return state.scopeSet?.contains(scope) == true
    }

    fun lastAccountEmail(): String? = tokenStore.getLastAccountEmail(OAuthTokenStore.PROVIDER_GOOGLE)

    fun persistEmail(prefsKey: String, email: String) = tokenStore.setPersistedEmail(prefsKey, email)

    fun persistedEmail(prefsKey: String): String? = tokenStore.getPersistedEmail(prefsKey)

    fun resolveAccountFromHint(hint: String?, prefsKey: String): String? {
        if (!hint.isNullOrBlank()) return hint.trim()
        lastAccountEmail()?.let { return it }
        return persistedEmail(prefsKey)
    }

    private fun fetchGoogleUserInfoEmail(accessToken: String?): String? {
        if (accessToken.isNullOrBlank()) return null
        return try {
            val conn = (URL(USERINFO_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $accessToken")
                connectTimeout = 15_000
                readTimeout = 15_000
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val body = conn.inputStream.bufferedReader().readText()
                val json = JSONObject(body)
                json.optString("email", "").trim().ifBlank { null }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        private const val USERINFO_URL = "https://openidconnect.googleapis.com/v1/userinfo"
    }
}
