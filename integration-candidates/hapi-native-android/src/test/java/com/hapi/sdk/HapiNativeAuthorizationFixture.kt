package com.hapi.sdk

import android.net.Uri
import android.util.Base64
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HapiNativeAuthorizationFixture {
    private val helper = HapiNativeAuthorization()
    private val redirect = Uri.parse("https://example.test/hapi/android/callback")
    private val registry = HapiNativeAuthorization.Registration("eliteplus-android", redirect, true)
    private fun request() = helper.begin(registry)
    private fun state(q: Uri) = requireNotNull(q.getQueryParameter("state"))
    private fun callback(state: String, target: Uri = redirect) =
        target.buildUpon().appendQueryParameter("code","fixture-code")
            .appendQueryParameter("state",state).build()
    private fun refused(action: () -> Unit) {
        try { action() } catch (_: IllegalStateException) { return }
        fail("Expected refusal")
    }
    @Test fun defaultsDenyAndRejectsWebClient() {
        refused { helper.begin(registry.copy(certified=false)) }
        refused { helper.begin(registry.copy(clientId="eliteplus-web")) }
        refused { helper.begin(registry.copy(redirectUri=Uri.parse("http://example.test/callback"))) }
    }
    @Test fun exactPkceAndOneUse() {
        val q=request()
        assertEquals("https",q.scheme)
        assertEquals("id.hapiinc.com",q.host)
        assertEquals("/authorize",q.path)
        assertEquals("openid",q.getQueryParameter("scope"))
        assertEquals("S256",q.getQueryParameter("code_challenge_method"))
        assertNull(q.getQueryParameter("client_secret"))
        refused { request() }
        val accepted=helper.acceptCallback(callback(state(q)))
        val expected=Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(accepted.verifier.toByteArray()),Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        assertEquals(q.getQueryParameter("code_challenge"),expected)
        assertEquals(q.getQueryParameter("nonce"),accepted.nonce)
        assertEquals("HapiExchangeInput(redacted)",accepted.toString())
        refused { helper.acceptCallback(callback(state(q))) }
    }
    @Test fun wrongStateWrongOriginAndDuplicateDenied() {
        val a=request();refused { helper.acceptCallback(callback(state(a)+"x")) }
        val b=request();refused { helper.acceptCallback(callback(state(b),Uri.parse("https://wrong.example/hapi/android/callback"))) }
        val c=request();refused { helper.acceptCallback(callback(state(c)).buildUpon().appendQueryParameter("state",state(c)).build()) }
        val d=request();refused { helper.acceptCallback(callback(state(d)).buildUpon().appendQueryParameter("iss","https://wrong.example").build()) }
    }
    @Test fun cancelDiscardsPending() {
        val a=request();helper.cancel();refused { helper.acceptCallback(callback(state(a))) }
    }
}
