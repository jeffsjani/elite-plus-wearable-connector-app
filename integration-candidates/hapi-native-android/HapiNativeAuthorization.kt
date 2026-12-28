package com.hapi.sdk

import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Isolated authorization-request and callback candidate. Not wired to Elite+ or the
 * wearable service. App Links and registry association require independent certification.
 */
class HapiNativeAuthorization {
    data class Registration(val clientId: String, val redirectUri: Uri, val certified: Boolean = false)
    class ExchangeInput internal constructor(
        val code: String, val verifier: String, val nonce: String,
        val clientId: String, val redirectUri: Uri
    ) {
        override fun toString(): String = "HapiExchangeInput(redacted)"
    }
    private class Pending(val registration: Registration, val verifier: String, val nonce: String,
                          val state: String, val expiresAt: Long)
    private var pending: Pending? = null
    private val random = SecureRandom()
    private val issuer = "https://id.hapiinc.com"
    private fun base64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun randomValue(): String = base64Url(ByteArray(32).also(random::nextBytes))
    private fun validRedirect(uri: Uri): Boolean {
        val path = uri.encodedPath ?: return false
        return uri.isHierarchical && uri.scheme == "https" && !uri.host.isNullOrBlank() &&
            uri.port == -1 && uri.encodedUserInfo == null && uri.encodedQuery == null &&
            uri.encodedFragment == null && Regex("^/[A-Za-z0-9/_-]+$").matches(path) &&
            !path.contains("//") && !path.endsWith("/")
    }

    /** Use a verified OS browser/App Link. Do not open an embedded credential WebView. */
    @Synchronized fun begin(registration: Registration): Uri {
        check(pending == null && registration.certified &&
            registration.clientId in setOf("eliteplus-android", "fuellab-android") &&
            validRedirect(registration.redirectUri)) { "Native login unavailable" }
        val verifier = randomValue()
        val nonce = randomValue()
        val state = randomValue()
        val challenge = base64Url(MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(StandardCharsets.US_ASCII)))
        val url = Uri.parse("$issuer/authorize").buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", registration.clientId)
            .appendQueryParameter("redirect_uri", registration.redirectUri.toString())
            .appendQueryParameter("scope", "openid")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .appendQueryParameter("nonce", nonce).build()
        pending = Pending(registration, verifier, nonce, state, SystemClock.elapsedRealtime() + 300000)
        return url
    }

    @Synchronized fun cancel() { pending = null }

    /** A callback alone is neither identity verification nor authorization for ingest. */
    @Synchronized fun acceptCallback(uri: Uri): ExchangeInput {
        val p = pending ?: error("Invalid callback")
        pending = null
        check(SystemClock.elapsedRealtime() < p.expiresAt && uri.isHierarchical &&
            uri.encodedFragment == null) { "Invalid callback" }
        check(uri.buildUpon().clearQuery().build().toString() == p.registration.redirectUri.toString()) {
            "Invalid callback"
        }
        val keys = uri.queryParameterNames
        check(keys.all { it in setOf("code", "state", "iss") } &&
            keys.all { uri.getQueryParameters(it).size == 1 }) { "Invalid callback" }
        val state = uri.getQueryParameter("state")
        val code = uri.getQueryParameter("code")
        check(state == p.state && !code.isNullOrEmpty() && code.length <= 1024 &&
            (uri.getQueryParameter("iss")?.let { it == issuer } ?: true)) { "Invalid callback" }
        return ExchangeInput(code, p.verifier, p.nonce, p.registration.clientId, p.registration.redirectUri)
    }
}
