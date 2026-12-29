package com.hapi.sdk

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
class CallbackIngressTests {
    private val direct = Executor { command -> command.run() }
    private val subject = "synthetic-callback-lifecycle-member"
    private class Key: HapiProofBoundSDK.SigningKey {
        val key = KeyPairGenerator.getInstance("EC").apply{initialize(ECGenParameterSpec("secp256r1"))}.generateKeyPair()
        override val publicKey = key.public as ECPublicKey
        override fun sign(message:ByteArray)=Signature.getInstance("SHA256withECDSA").run{initSign(key.private);update(message);sign()}
    }
    private class Store:HapiProofBoundSDK.Store {
        var r:HapiProofBoundSDK.Session?=null
        override fun load()=r
        override fun save(s:HapiProofBoundSDK.Session){r=HapiProofBoundSDK.Session.decode(s.encode())}
        override fun remove(){r=null}
    }
    private class Journal:HapiHealthJournal.Store {
        var data:ByteArray?=null
        override fun read()=data?.copyOf()
        override fun replace(expected:ByteArray?,next:ByteArray){
            check(if(expected==null)data==null else data?.contentEquals(expected)==true)
            data=next.copyOf()
        }
    }
    private fun link(raw:String) = Intent(Intent.ACTION_VIEW,Uri.parse(raw))
    @Test fun coldAndWarmReservedIntentIsClaimedAndScrubbedBeforeBridge() {
        val callback = HapiProofBoundSDK.ELITE_CALLBACK
        val old = link("https://elitesports.ai/existing-login").putExtra("ordinary", "untouched")
        val wrong=link("https://id-staging.hapiinc.com/native/eliteplus/android/callback")
        val unrelated=link(callback+"/other")
        listOf(old,wrong,unrelated).forEach { assertFalse(HapiNativeCallbackIngress.consume(it,null));assertEquals(Intent.ACTION_VIEW,it.action);assertNotNull(it.data) }
        assertEquals("untouched",old.getStringExtra("ordinary"))
        listOf(callback, callback+"?code=bad&code=duplicate", callback+"#fragment",
            "https://native-id-staging.hapiinc.com:443/native/eliteplus/android/callback",
            "https://native-id-staging.hapiinc.com/native/eliteplus/android/c%61llback").forEach { raw ->
            val intent=link(raw).apply { addCategory(Intent.CATEGORY_BROWSABLE);putExtra("secret","fixture");clipData=ClipData.newPlainText("fixture","not-for-bridge") }
            assertTrue(HapiNativeCallbackIngress.consume(intent,null))
            assertEquals(Intent.ACTION_MAIN,intent.action);assertNull(intent.data);assertNull(intent.clipData)
            assertNull(intent.getStringExtra("secret"));assertTrue(intent.categories.isNullOrEmpty())
            assertFalse(HapiNativeCallbackIngress.consume(intent,null))
        }
    }
    @Test fun unavailableEnrollmentCannotFallBack() {
        val results = mutableListOf<HapiNativeCallbackIngress.Outcome>()
        val router = HapiNativeCallbackIngress.Router(direct,{null},{results.add(it)})
        val intent=link(HapiProofBoundSDK.ELITE_CALLBACK+"?code=bad")
        assertTrue(HapiNativeCallbackIngress.consume(intent,router))
        assertNull(intent.data);assertEquals(listOf(HapiNativeCallbackIngress.Outcome.UNAVAILABLE),results)
        val unexpected = Intent(Intent.ACTION_MAIN, Uri.parse(HapiProofBoundSDK.ELITE_CALLBACK+"?code=bad"))
        assertTrue(HapiNativeCallbackIngress.consume(unexpected,router));assertNull(unexpected.data)
        assertEquals(listOf(HapiNativeCallbackIngress.Outcome.UNAVAILABLE),results)
    }
    @Test fun coldJournalRestoreAndWarmReplayUseSingleProofBoundExchange() {
        val proof=HapiProofBoundSDK.Proof(Key())
        val profile=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true,HapiProofBoundSDK.Issuer.PUBLIC_TEST_ONLY)
        val journal=Journal()
        val initial=HapiNativeCallbackJournal.Coordinator(profile,subject,proof,journal)
        val origin=profile.issuer.origin
        var tokenCalls=0
        val transport=HapiProofBoundSDK.Transport{path,method,headers,body->
            if(path=="/.well-known/openid-configuration"){
                val d=JSONObject().put("issuer",origin).put("authorization_endpoint",origin+"/authorize").put("token_endpoint",origin+"/token")
                    .put("userinfo_endpoint",origin+"/userinfo").put("jwks_uri",origin+"/jwks").put("authorization_response_iss_parameter_supported",true)
                HapiProofBoundSDK.Response(200,d.toString().toByteArray())
            }else{
                assertEquals("/token",path);assertEquals("POST",method);assertTrue(headers.containsKey("DPoP"));assertFalse(headers.containsKey("Authorization"))
                tokenCalls++
                HapiProofBoundSDK.Response(503,ByteArray(0))
            }
        }
        val manager=HapiProofBoundSDK.Manager(profile,subject,proof,Store(),transport)
        val auth=initial.begin(manager=manager)
        val state=auth.query.split("&").first{it.startsWith("state=")}.substringAfter("=")
        val raw=HapiProofBoundSDK.ELITE_CALLBACK+"?code=fixture-callback-abcdefghijkl&state="+state
        val exact=raw+"&iss="+origin
        val resumed=HapiNativeCallbackJournal.Coordinator(profile,subject,proof,journal)
        val results=mutableListOf<HapiNativeCallbackIngress.Outcome>()
        val router=HapiNativeCallbackIngress.Router(direct,{HapiNativeCallbackIngress.Binding(resumed,manager)},{results.add(it)})
        val wrong=link(raw)
        assertTrue(HapiNativeCallbackIngress.consume(wrong,router));assertNull(wrong.data);assertEquals(0,tokenCalls)
        val cold=link(exact);assertTrue(HapiNativeCallbackIngress.consume(cold,router));assertNull(cold.data);assertEquals(1,tokenCalls)
        val warmReplay=link(exact);assertTrue(HapiNativeCallbackIngress.consume(warmReplay,router));assertNull(warmReplay.data);assertEquals(1,tokenCalls)
        assertEquals(List(3){HapiNativeCallbackIngress.Outcome.REJECTED},results)
    }
}
