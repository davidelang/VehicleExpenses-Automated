package com.davidlang.vehicleexpensesautomated.data.sync

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.davidlang.vehicleexpensesautomated.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import net.openid.appauth.AuthState
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Secure store for serialized OAuth [AuthState] tokens backed by EncryptedSharedPreferences.
 * Never logs tokens or refresh tokens. Non-secret client IDs are stored in [PREFS_VEHICLE_SETTINGS].
 */
@Singleton
class OAuthTokenStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val encryptedPrefs: SharedPreferences = createPrefs(context)
    private val vehicleSettingsPrefs: SharedPreferences =
        context.getSharedPreferences(PREFS_VEHICLE_SETTINGS, Context.MODE_PRIVATE)

    fun saveAuthState(provider: String, email: String, authState: AuthState) {
        val normalizedEmail = email.trim().lowercase()
        val key = authStateKey(provider, normalizedEmail)
        val jsonStr = authState.jsonSerializeString()
        encryptedPrefs.edit()
            .putString(key, jsonStr)
            .putString(lastAccountKey(provider), normalizedEmail)
            .apply()
    }

    fun loadAuthState(provider: String, email: String?): AuthState? {
        val targetEmail = email?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: getLastAccountEmail(provider)
            ?: return null
        val key = authStateKey(provider, targetEmail)
        val jsonStr = encryptedPrefs.getString(key, null) ?: return null
        return try {
            AuthState.jsonDeserialize(jsonStr)
        } catch (_: Exception) {
            null
        }
    }

    fun clearAuthState(provider: String, email: String) {
        val normalizedEmail = email.trim().lowercase()
        val key = authStateKey(provider, normalizedEmail)
        encryptedPrefs.edit().remove(key).apply()
    }

    fun getLastAccountEmail(provider: String): String? =
        encryptedPrefs.getString(lastAccountKey(provider), null)?.takeIf { it.isNotBlank() }

    fun getGoogleUserClientId(): String =
        vehicleSettingsPrefs.getString(KEY_GOOGLE_CLIENT_ID, "")?.trim() ?: ""

    fun setGoogleUserClientId(id: String) {
        vehicleSettingsPrefs.edit().putString(KEY_GOOGLE_CLIENT_ID, id.trim()).apply()
    }

    fun getMicrosoftUserClientId(): String =
        vehicleSettingsPrefs.getString(KEY_MICROSOFT_CLIENT_ID, "")?.trim() ?: ""

    fun setMicrosoftUserClientId(id: String) {
        vehicleSettingsPrefs.edit().putString(KEY_MICROSOFT_CLIENT_ID, id.trim()).apply()
    }

    fun getEffectiveGoogleClientId(): String =
        resolveEffectiveClientId(getGoogleUserClientId(), BuildConfig.GOOGLE_OAUTH_CLIENT_ID)

    fun getEffectiveMicrosoftClientId(): String =
        resolveEffectiveClientId(getMicrosoftUserClientId(), BuildConfig.MICROSOFT_OAUTH_CLIENT_ID)

    fun getPersistedEmail(key: String): String? =
        vehicleSettingsPrefs.getString(key, null)?.takeIf { it.isNotBlank() }

    fun setPersistedEmail(key: String, email: String) {
        vehicleSettingsPrefs.edit().putString(key, email.trim()).apply()
    }

    companion object {
        private const val TAG = "OAuthTokenStore"
        const val FILE = "oauth_token_secrets"
        const val PREFS_VEHICLE_SETTINGS = "vehicle_settings"
        const val KEY_GOOGLE_CLIENT_ID = "google_oauth_client_id"
        const val KEY_MICROSOFT_CLIENT_ID = "microsoft_oauth_client_id"

        const val PROVIDER_GOOGLE = "google"
        const val PROVIDER_MICROSOFT = "microsoft"

        fun authStateKey(provider: String, email: String): String =
            "auth_state_${provider.lowercase()}_${email.trim().lowercase()}"

        fun lastAccountKey(provider: String): String =
            "last_account_${provider.lowercase()}"

        fun resolveEffectiveClientId(userEntered: String?, buildDefault: String?): String {
            val user = userEntered?.trim().orEmpty()
            if (user.isNotBlank()) return user
            return buildDefault?.trim().orEmpty()
        }

        fun googleRedirectUri(applicationId: String): String =
            "$applicationId:/oauth2redirect"

        fun microsoftRedirectUri(applicationId: String): String =
            "$applicationId://oauth2redirect/microsoft"

        fun extractEmailFromIdToken(idToken: String?): String? {
            if (idToken.isNullOrBlank()) return null
            val parts = idToken.split('.')
            if (parts.size < 2) return null
            return try {
                val payloadBytes = java.util.Base64.getUrlDecoder().decode(parts[1])
                val json = JSONObject(String(payloadBytes, Charsets.UTF_8))
                val email = json.optString("email", "").trim()
                if (email.isNotBlank()) return email
                val preferred = json.optString("preferred_username", "").trim()
                if (preferred.isNotBlank()) return preferred
                val upn = json.optString("upn", "").trim()
                if (upn.isNotBlank()) return upn
                null
            } catch (_: Exception) {
                null
            }
        }

        fun hasRequiredScopes(grantedScopes: Set<String>, requiredScopes: Collection<String>): Boolean =
            grantedScopes.containsAll(requiredScopes)

        fun formatRfc3339(millis: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(millis))
        }

        fun buildRcloneTokenJson(
            accessToken: String,
            expiryMillis: Long? = null,
            refreshToken: String? = null,
        ): String {
            return JSONObject().apply {
                put("access_token", accessToken)
                put("token_type", "Bearer")
                if (!refreshToken.isNullOrBlank()) {
                    put("refresh_token", refreshToken)
                }
                if (expiryMillis != null && expiryMillis > 0) {
                    put("expiry", formatRfc3339(expiryMillis))
                }
            }.toString()
        }

        private fun createPrefs(context: Context): SharedPreferences {
            return try {
                val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
                EncryptedSharedPreferences.create(
                    FILE,
                    masterKeyAlias,
                    context,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (e: Exception) {
                Log.w(TAG, "EncryptedSharedPreferences unavailable; using private prefs", e)
                context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            }
        }
    }
}
