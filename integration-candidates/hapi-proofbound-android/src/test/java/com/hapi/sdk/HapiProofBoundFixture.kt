package com.hapi.sdk
import android.util.Base64
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.*
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.math.BigInteger

@RunWith(RobolectricTestRunner::class)
class HapiProofBoundFixture{
    private class Key: HapiProofBoundSDK.SigningKey{
        val pair=KeyPairGenerator.getInstance("EC").apply{initialize(ECGenParameterSpec("secp256r1"))}.generateKeyPair()
        override val publicKey=pair.public as ECPublicKey
        override fun sign(message:ByteArray)=Signature.getInstance("SHA256withECDSA").run{initSign(pair.private);update(message);sign()}
    }
    private class Store:HapiProofBoundSDK.Store{
        var r:HapiProofBoundSDK.Session?=null
        override fun load()=r
        override fun save(s:HapiProofBoundSDK.Session){r=HapiProofBoundSDK.Session.decode(s.encode())}
        override fun remove(){r=null}
    }
    private fun unb64(s:String)=Base64.decode(s,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun der(sig:ByteArray):ByteArray{
        fun integer(b:ByteArray):ByteArray{val v=BigInteger(1,b).toByteArray();return byteArrayOf(2,v.size.toByte())+v}
        val b=integer(sig.copyOfRange(0,32))+integer(sig.copyOfRange(32,64));return byteArrayOf(0x30,b.size.toByte())+b
    }
    private fun checkProof(path:String,method:String,headers:Map<String,String>,key:Key,token:String?):String{
        val parts=headers.getValue("DPoP").split(".");assertEquals(3,parts.size)
        val header=JSONObject(String(unb64(parts[0])));val claims=JSONObject(String(unb64(parts[1])))
        assertEquals("dpop+jwt",header.getString("typ"));assertEquals("ES256",header.getString("alg"))
        assertEquals(HapiProofBoundSDK.ISSUER+path,claims.getString("htu"));assertEquals(method,claims.getString("htm"))
        if(token==null){assertFalse(claims.has("ath"));assertFalse(headers.containsKey("Authorization"))}else{
            assertEquals("DPoP "+token,headers["Authorization"])
            assertEquals(Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()),Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP),claims.getString("ath"))
        }
        val s=Signature.getInstance("SHA256withECDSA");s.initVerify(key.publicKey);s.update((parts[0]+"."+parts[1]).toByteArray());assertTrue(s.verify(der(unb64(parts[2]))))
        return claims.getString("jti")
    }
    @Test fun proofBoundSessionAndIngest(){
        val v=JSONObject(javaClass.classLoader!!.getResourceAsStream("vectors.json")!!.bufferedReader().use{it.readText()})
        val now=v.getLong("now");val member=v.getString("subject");val key=Key();val proof=HapiProofBoundSDK.Proof(key);val store=Store()
        val p=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true)
        assertTrue(runCatching{HapiProofBoundSDK.Profile(p.core.client,p.core.callback)}.isFailure)
        assertTrue(runCatching{HapiProofBoundSDK.Profile(p.core.client,HapiProofBoundSDK.ISSUER+"/native/eliteplus/android/callback",true)}.isFailure)
        assertEquals("https://id-staging.hapiinc.com",HapiProofBoundSDK.ISSUER);assertEquals("https://native-id-staging.hapiinc.com/native/eliteplus/android/callback",p.core.callback)
        assertTrue(runCatching{proof.make("POST","/token","not-allowed")}.isFailure)
        val a=HapiMobileSDK.Attempt(v.getString("state"),v.getString("nonce"),v.getString("verifier"),v.getString("challenge"),now)
        val ids=mutableSetOf<String>();var rotations=0;var ingests=0;var last:ByteArray?=null;var fail=false
        val transport=HapiProofBoundSDK.Transport{path,method,headers,body->
            fun response(j:JSONObject)=HapiProofBoundSDK.Response(200,j.toString().toByteArray())
            if(path=="/jwks"){assertFalse(headers.containsKey("DPoP"));response(v.getJSONObject("jwks"))}
            else if(path=="/token"){
                assertTrue(ids.add(checkProof(path,method,headers,key,null)))
                val form=String(body!!);assertFalse(form.contains("client_secret"))
                if(form.contains("authorization_code"))response(JSONObject().put("token_type","DPoP").put("access_token","fixture-initial").put("refresh_token","hrt_"+"a".repeat(43)).put("id_token",v.getString("android")).put("expires_in",300))
                else{assertTrue(store.r!!.requiresReauthentication);rotations++;if(fail)throw java.io.IOException("fixture failure")
                    response(JSONObject().put("token_type","DPoP").put("access_token","fixture-next").put("refresh_token","hrt_"+"b".repeat(43)).put("expires_in",300).put("scope","openid profile email"))}
            }else{
                assertTrue(ids.add(checkProof(path,method,headers,key,if(rotations==0)"fixture-initial" else "fixture-next")))
                if(path=="/userinfo")response(JSONObject().put("sub",member)) else{
                    ingests++;if(last!=null)assertArrayEquals(last,body) else last=body!!.copyOf()
                    response(JSONObject().put("status","accepted").put("duplicate",ingests>1))
                }
            }
        }
        val m=HapiProofBoundSDK.Manager(p,member,proof,store,transport);m.exchange(a,"abcdefghijklmnop",now);m.renew(now+5)
        val input="""{"batchId":"fixture","stream":"StepsRecord","prior":null,"next":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","mode":"delta","upsertions":[],"deletions":[]}""".toByteArray()
        assertEquals("accepted",m.ingest(input,now+6));assertEquals("accepted",m.ingest(input,now+7))
        val other=HapiProofBoundSDK.Manager(p,member,HapiProofBoundSDK.Proof(Key()),store,transport)
        assertTrue(runCatching{other.renew(now+8)}.isFailure)
        fail=true;assertTrue(runCatching{m.renew(now+9)}.isFailure);assertTrue(store.r!!.requiresReauthentication)
        assertTrue(runCatching{m.renew(now+10)}.isFailure);assertEquals(2,rotations);assertEquals(2,ingests)
        m.clearLocalSession();assertNull(store.r)
    }

    private class JournalStore:HapiHealthJournal.Store{
        var state:ByteArray?=null
        var fail=false
        override fun read()=state?.copyOf()
        override fun replace(expected:ByteArray?,next:ByteArray){
            check(!fail);check(if(expected==null)state==null else state?.contentEquals(expected)==true)
            state=next.copyOf()
        }
    }
    @Test fun persistentHealthJournalAndExpiredTokenFixture(){
        val v=JSONObject(javaClass.classLoader!!.getResourceAsStream("vectors.json")!!.bufferedReader().use{it.readText()})
        val now=v.getLong("now");val member=v.getString("subject");val key=Key();val proof=HapiProofBoundSDK.Proof(key)
        val p=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true)
        val a=HapiMobileSDK.Attempt(v.getString("state"),v.getString("nonce"),v.getString("verifier"),v.getString("challenge"),now)
        val access="fixture-health-session";val stream="StepsRecord";val token="fake-native-changes-token-not-for-network"
        val journal=JournalStore()
        val ids=mutableSetOf<String>();val batches=mutableMapOf<String,ByteArray>()
        var sends=0;var reject=false;var wrongStatus=false;var lastNext:String?=null
        val transport=HapiProofBoundSDK.Transport{path,method,headers,body->
            fun response(j:JSONObject)=HapiProofBoundSDK.Response(200,j.toString().toByteArray())
            when(path){
                "/jwks"->response(v.getJSONObject("jwks"))
                "/token"->response(JSONObject().put("token_type","DPoP").put("access_token",access).put("refresh_token","hrt_"+"c".repeat(43)).put("id_token",v.getString("android")).put("expires_in",300))
                "/userinfo"->response(JSONObject().put("sub",member))
                else->{
                    assertTrue(ids.add(checkProof(path,method,headers,key,access)))
                    val bytes=body!!;assertFalse(String(bytes).contains("fake-native-changes-token"))
                    val wire=JSONObject(String(bytes));assertEquals(stream,wire.getString("stream"));val bid=wire.getString("batchId")
                    val prev=batches.putIfAbsent(bid,bytes.copyOf());if(prev!=null)assertArrayEquals(prev,bytes)
                    else if(lastNext==null)assertTrue(wire.isNull("prior"))
                    else assertEquals(lastNext,wire.getString("prior"))
                    sends++;val mode=wire.getString("mode")
                    if(reject){reject=false;HapiProofBoundSDK.Response(403,ByteArray(0))}
                    else if(wrongStatus){wrongStatus=false;response(JSONObject().put("status","accepted").put("duplicate",false))}
                    else{
                        if(mode=="expired"){assertTrue(wire.isNull("next"));assertEquals(0,wire.getJSONArray("upsertions").length())}
                        else {lastNext=wire.getString("next");assertEquals(43,lastNext!!.length)}
                        response(JSONObject().put("status",if(mode=="expired")"resnapshot_required" else "accepted").put("duplicate",prev!=null))
                    }
                }
            }
        }
        val manager=HapiProofBoundSDK.Manager(p,member,proof,Store(),transport);manager.exchange(a,"abcdefghijklmnop",now)
        val j=HapiHealthJournal.Stream(p,member,proof,stream,journal)
        j.stage(token,emptyList(),emptyList());assertNull(j.committedCursor().nativeToken);assertTrue(j.hasPending())
        assertTrue(runCatching{j.stage("other",emptyList(),emptyList())}.isFailure)
        val wrong=HapiProofBoundSDK.Manager(p,"other-fixture-member",proof,Store(),transport)
        assertTrue(runCatching{j.deliver(wrong,now+1)}.isFailure);assertEquals(0,sends)
        reject=true;assertTrue(runCatching{j.deliver(manager,now+2)}.isFailure);assertNull(j.committedCursor().nativeToken)
        journal.fail=true;assertTrue(runCatching{j.deliver(manager,now+3)}.isFailure);journal.fail=false;assertTrue(j.hasPending())
        val resumed=HapiHealthJournal.Stream(p,member,proof,stream,journal)
        resumed.deliver(manager,now+4);assertEquals(token,resumed.committedCursor().nativeToken);assertFalse(resumed.hasPending())
        resumed.stage(null,emptyList(),emptyList(),expired=true)
        wrongStatus=true;assertTrue(runCatching{resumed.deliver(manager,now+5)}.isFailure);assertFalse(resumed.committedCursor().needsResnapshot)
        resumed.deliver(manager,now+6);assertTrue(resumed.committedCursor().needsResnapshot);assertEquals(token,resumed.committedCursor().nativeToken)
        resumed.stage(token+"-next",emptyList(),emptyList());resumed.deliver(manager,now+7)
        assertFalse(resumed.committedCursor().needsResnapshot);assertEquals(token+"-next",resumed.committedCursor().nativeToken)
        assertEquals(3,batches.size);assertEquals(6,sends);assertEquals(sends,ids.size)
        assertTrue(runCatching{resumed.retireAfterFence(false)}.isFailure);resumed.retireAfterFence(true)
        val relaunched=HapiHealthJournal.Stream(p,member,proof,stream,journal)
        assertTrue(runCatching{relaunched.committedCursor()}.isFailure);assertTrue(runCatching{relaunched.stage("new",emptyList(),emptyList())}.isFailure)
        assertFalse(String(journal.state!!).contains("fake-native-changes-token"))
    }

    @Test fun durableCallbackHandoffFixture(){
        val profile=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true)
        val member="callback-test-member";val proof=HapiProofBoundSDK.Proof(Key());val journal=JournalStore()
        val now=1800000000L;val c=HapiNativeCallbackJournal.Coordinator(profile,member,proof,journal)
        val url=c.begin(now);val state=url.query.split("&").first{it.startsWith("state=")}.substringAfter("=")
        val code="abcdefghijklmnop";val callback=profile.core.callback+"?code="+code+"&state="+state
        assertTrue(c.recognizes(callback));assertFalse(c.recognizes("https://id-staging.hapiinc.com/native/eliteplus/android/callback"));assertFalse(c.recognizes("https://wrong.invalid/native/eliteplus/android/callback"));assertEquals("id-staging.hapiinc.com",url.host)
        assertTrue(runCatching{c.begin(now+1)}.isFailure)
        var sends=0
        val transport=HapiProofBoundSDK.Transport{path,method,headers,body->
            sends++;assertEquals("/token",path);assertTrue(headers.containsKey("DPoP"));HapiProofBoundSDK.Response(503,ByteArray(0))
        }
        val manager=HapiProofBoundSDK.Manager(profile,member,proof,Store(),transport)
        val resumed=HapiNativeCallbackJournal.Coordinator(profile,member,proof,journal)
        listOf(callback+"&state="+state,callback+"&iss=https%3A%2F%2Fwrong.invalid",callback+"#fragment",
            profile.core.callback+"?code="+code+"&state=wrong",callback.replace("native-id-staging.hapiinc.com","wrong.invalid"),callback.replace("native-id-staging.hapiinc.com","id-staging.hapiinc.com")).forEach{
            assertTrue(runCatching{resumed.accept(it,manager,now+2)}.isFailure)
        }
        assertEquals(0,sends)
        journal.fail=true;assertTrue(runCatching{resumed.accept(callback,manager,now+3)}.isFailure);journal.fail=false
        assertEquals(0,sends)
        assertTrue(runCatching{resumed.accept(callback,manager,now+4)}.isFailure);assertEquals(1,sends)
        val after=HapiNativeCallbackJournal.Coordinator(profile,member,proof,journal)
        assertTrue(runCatching{after.accept(callback,manager,now+5)}.isFailure)
        assertEquals(1,sends);assertFalse(String(journal.state!!).contains(state))
    }
}
