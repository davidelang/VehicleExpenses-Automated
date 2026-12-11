package com.davidlang.vehicleexpensesautomated.data.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Base64

class OAuthTokenStoreHelpersTest {

    @Test
    fun resolveEffectiveClientId_fallbackRules() {
        // User entered non-blank overrides build default
        assertEquals("user-123", OAuthTokenStore.resolveEffectiveClientId("user-123", "default-456"))
        assertEquals("user-123", OAuthTokenStore.resolveEffectiveClientId("  user-123  ", "default-456"))

        // Blank user entered falls back to build default
        assertEquals("default-456", OAuthTokenStore.resolveEffectiveClientId("", "default-456"))
        assertEquals("default-456", OAuthTokenStore.resolveEffectiveClientId("   ", "default-456"))
        assertEquals("default-456", OAuthTokenStore.resolveEffectiveClientId(null, "default-456"))

        // Both blank return empty string
        assertEquals("", OAuthTokenStore.resolveEffectiveClientId("", ""))
        assertEquals("", OAuthTokenStore.resolveEffectiveClientId(null, null))
    }

    @Test
    fun redirectUris_matchSchemeAndPath() {
        val appId = "com.davidlang.vehicleexpensesautomated"
        assertEquals(
            "com.davidlang.vehicleexpensesautomated:/oauth2redirect",
            OAuthTokenStore.googleRedirectUri(appId),
        )
        assertEquals(
            "com.davidlang.vehicleexpensesautomated://oauth2redirect/microsoft",
            OAuthTokenStore.microsoftRedirectUri(appId),
        )

        val testAppId = "com.davidlang.vehicleexpensesautomated.test"
        assertEquals(
            "com.davidlang.vehicleexpensesautomated.test:/oauth2redirect",
            OAuthTokenStore.googleRedirectUri(testAppId),
        )
        assertEquals(
            "com.davidlang.vehicleexpensesautomated.test://oauth2redirect/microsoft",
            OAuthTokenStore.microsoftRedirectUri(testAppId),
        )
    }

    @Test
    fun extractEmailFromIdToken_extractsClaims() {
        fun makeJwt(payloadJson: String): String {
            val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"none"}""".toByteArray())
            val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.toByteArray())
            return "$header.$payload.signature"
        }

        // Email claim
        val emailJwt = makeJwt("""{"email":"user@example.com","sub":"123"}""")
        assertEquals("user@example.com", OAuthTokenStore.extractEmailFromIdToken(emailJwt))

        // Preferred username claim
        val prefJwt = makeJwt("""{"preferred_username":"user@tenant.onmicrosoft.com"}""")
        assertEquals("user@tenant.onmicrosoft.com", OAuthTokenStore.extractEmailFromIdToken(prefJwt))

        // UPN claim
        val upnJwt = makeJwt("""{"upn":"user@domain.com"}""")
        assertEquals("user@domain.com", OAuthTokenStore.extractEmailFromIdToken(upnJwt))

        // Email prioritized over preferred_username and upn
        val multiJwt = makeJwt("""{"email":"p@example.com","preferred_username":"other@example.com","upn":"upn@example.com"}""")
        assertEquals("p@example.com", OAuthTokenStore.extractEmailFromIdToken(multiJwt))

        // Missing claims / invalid format
        assertNull(OAuthTokenStore.extractEmailFromIdToken(makeJwt("""{"sub":"123"}""")))
        assertNull(OAuthTokenStore.extractEmailFromIdToken(""))
        assertNull(OAuthTokenStore.extractEmailFromIdToken("not.a.valid.jwt"))
        assertNull(OAuthTokenStore.extractEmailFromIdToken(null))
    }

    @Test
    fun hasRequiredScopes_checksAllScopes() {
        val granted = setOf("openid", "email", "https://www.googleapis.com/auth/spreadsheets", "https://www.googleapis.com/auth/drive.file")
        assertTrue(OAuthTokenStore.hasRequiredScopes(granted, listOf("openid", "email")))
        assertTrue(OAuthTokenStore.hasRequiredScopes(granted, listOf("https://www.googleapis.com/auth/spreadsheets")))
        assertFalse(OAuthTokenStore.hasRequiredScopes(granted, listOf("https://www.googleapis.com/auth/drive.readonly")))
        assertFalse(OAuthTokenStore.hasRequiredScopes(emptySet(), listOf("openid")))
    }

    @Test
    fun buildRcloneTokenJson_producesExpectedStructure() {
        val tokenJson = OAuthTokenStore.buildRcloneTokenJson(
            accessToken = "access-token-123",
            expiryMillis = 1700000000000L,
            refreshToken = "refresh-token-456",
        )
        val obj = JSONObject(tokenJson)
        assertEquals("access-token-123", obj.getString("access_token"))
        assertEquals("Bearer", obj.getString("token_type"))
        assertEquals("refresh-token-456", obj.getString("refresh_token"))
        assertEquals(Instant.ofEpochMilli(1700000000000L), Instant.parse(obj.getString("expiry")))

        // Optional parameters omitted
        val minimalJson = OAuthTokenStore.buildRcloneTokenJson(
            accessToken = "access-token-123",
        )
        val minObj = JSONObject(minimalJson)
        assertEquals("access-token-123", minObj.getString("access_token"))
        assertEquals("Bearer", minObj.getString("token_type"))
        assertFalse(minObj.has("refresh_token"))
        assertFalse(minObj.has("expiry"))
    }
}
