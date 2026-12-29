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
    private fun checkProof(path:String,method:String,headers:Map<String,String>,key:Key,token:String?,issuer:String=HapiProofBoundSDK.ISSUER):String{
        val parts=headers.getValue("DPoP").split(".");assertEquals(3,parts.size)
        val header=JSONObject(String(unb64(parts[0])));val claims=JSONObject(String(unb64(parts[1])))
        assertEquals("dpop+jwt",header.getString("typ"));assertEquals("ES256",header.getString("alg"))
        assertEquals(issuer+path,claims.getString("htu"));assertEquals(method,claims.getString("htm"))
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

    private val testProfile get()=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true,HapiProofBoundSDK.Issuer.PUBLIC_TEST_ONLY)
    private val oldProfile get()=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true)
    private fun discovery():JSONObject{
        val base=HapiProofBoundSDK.PUBLIC_TEST_ISSUER
        return JSONObject().put("issuer",base).put("authorization_endpoint",base+"/authorize")
            .put("token_endpoint",base+"/token").put("jwks_uri",base+"/jwks").put("userinfo_endpoint",base+"/userinfo")
            .put("authorization_response_iss_parameter_supported",true)
    }
    @Test fun publicTestIssuerExactDiscoveryAndOrigin(){
        val p=testProfile;val old=oldProfile;val key=Key();val proof=HapiProofBoundSDK.Proof(key);val member="fixture-issuer-member"
        val base="https://hapi-native-test-issuer-public-staging.up.railway.app"
        assertEquals(base,p.issuer.origin);assertEquals(HapiProofBoundSDK.ISSUER,old.issuer.origin)
        assertEquals(old.core.callback,p.core.callback)
        assertTrue(runCatching{HapiProofBoundSDK.Profile(p.core.client,p.core.callback,issuer=HapiProofBoundSDK.Issuer.PUBLIC_TEST_ONLY)}.isFailure)
        assertTrue(runCatching{HapiProofBoundSDK.Profile(p.core.client,"https://wrong.invalid/callback",true,p.issuer)}.isFailure)
        assertEquals(base+"/token",HapiProofBoundSDK.endpoint(p.issuer,"/token").toString())
        for(path in listOf("https://wrong.invalid/token","/token?redirect=1","//wrong.invalid/token","/token/../userinfo"))
            assertTrue(runCatching{HapiProofBoundSDK.endpoint(p.issuer,path)}.isFailure)
        var sends=0
        fun manager(meta:JSONObject)=HapiProofBoundSDK.Manager(p,member,proof,Store(),HapiProofBoundSDK.Transport{path,method,headers,body->
            sends++;assertEquals("/.well-known/openid-configuration",path);assertEquals("GET",method)
            assertNull(body);assertFalse(headers.containsKey("DPoP"));assertFalse(headers.containsKey("Authorization"))
            HapiProofBoundSDK.Response(200,meta.toString().toByteArray())
        })
        for(field in listOf("issuer","authorization_endpoint","token_endpoint","jwks_uri","userinfo_endpoint","authorization_response_iss_parameter_supported")){
            assertTrue(runCatching{manager(discovery().put(field,if(field=="authorization_response_iss_parameter_supported")false else HapiProofBoundSDK.ISSUER)).prepare(1798499900)}.isFailure)
        }
        val prep=manager(discovery()).prepare(1798499900)
        assertEquals(base+"/authorize",prep.url.toString().substringBefore("?"));assertTrue(prep.url.query.contains("redirect_uri="))
        assertEquals(7,sends)
        assertEquals(HapiProofBoundSDK.ISSUER+"/authorize",HapiProofBoundSDK.Manager(old,member,proof,Store(),HapiProofBoundSDK.Transport{_,_,_,_->error("old prepare must not contact discovery")}).prepare(1798499900).url.toString().substringBefore("?"))
    }
    @Test fun issuerBoundTokensDpopHealthAndStorageIsolation(){
        val v=JSONObject(javaClass.classLoader!!.getResourceAsStream("test-issuer-vectors.json")!!.bufferedReader().use{it.readText()})
        val now=v.getLong("now");val member=v.getString("subject");val key=Key();val proof=HapiProofBoundSDK.Proof(key)
        val p=testProfile;val old=oldProfile;val store=Store()
        val attempt=HapiMobileSDK.Attempt(v.getString("state"),v.getString("nonce"),v.getString("verifier"),v.getString("challenge"),now)
        assertNotEquals(HapiProofBoundSDK.journalScope(old,member,proof),HapiProofBoundSDK.journalScope(p,member,proof))
        assertNotEquals(HapiProofBoundSDK.vaultScope(old,member,proof),HapiProofBoundSDK.vaultScope(p,member,proof))
        assertNotEquals(HapiProofBoundSDK.signingKeyAlias(old,member),HapiProofBoundSDK.signingKeyAlias(p,member))
        fun oldDigest(s:String)=Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()),Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        assertEquals(oldDigest(old.core.client+"|"+member+"|"+proof.thumbprint),HapiProofBoundSDK.vaultScope(old,member,proof))
        assertEquals(oldDigest("hapi-health-outbox-v1|"+old.core.client+"|"+member+"|"+proof.thumbprint),HapiProofBoundSDK.journalScope(old,member,proof))
        assertEquals("hapi.staging.proof.v2."+oldDigest(old.core.client+"|"+member),HapiProofBoundSDK.signingKeyAlias(old,member))
        val oldSession=HapiProofBoundSDK.Session(old.core.client,member,proof.thumbprint,"old-token","hrt_"+"o".repeat(43),now+300)
        val legacy=JSONObject(oldSession.encode());legacy.remove("issuer");val decoded=HapiProofBoundSDK.Session.decode(legacy.toString())
        assertEquals(HapiProofBoundSDK.Issuer.EXISTING_STAGING,decoded.issuer)
        store.save(decoded)
        var sends=0;var useOldId=false;var renewals=0;var accepted=0
        val transport=HapiProofBoundSDK.Transport{path,method,headers,body->
            sends++;fun response(j:JSONObject)=HapiProofBoundSDK.Response(200,j.toString().toByteArray())
            when(path){
                "/.well-known/openid-configuration"->{assertFalse(headers.containsKey("DPoP"));assertFalse(headers.containsKey("Authorization"));response(discovery())}
                "/jwks"->{assertFalse(headers.containsKey("DPoP"));assertFalse(headers.containsKey("Authorization"));response(v.getJSONObject("jwks"))}
                "/token"->{
                    checkProof(path,method,headers,key,null,p.issuer.origin)
                    val form=String(body!!);if(form.contains("authorization_code")){
                        assertTrue(form.contains("redirect_uri="+java.net.URLEncoder.encode(HapiProofBoundSDK.ELITE_CALLBACK,"UTF-8")))
                        assertFalse(form.contains("client_secret"))
                        response(JSONObject().put("token_type","DPoP").put("access_token","test-first").put("refresh_token","hrt_"+"a".repeat(43)).put("id_token",v.getString(if(useOldId)"old" else "test")).put("expires_in",300))
                    }else{
                        renewals++;assertTrue(form.contains("hrt_"+"a".repeat(43)));assertTrue(store.r!!.requiresReauthentication)
                        response(JSONObject().put("token_type","DPoP").put("access_token","test-next").put("refresh_token","hrt_"+"b".repeat(43)).put("expires_in",300).put("scope","openid profile email"))
                    }
                }
                "/userinfo"->{checkProof(path,method,headers,key,if(renewals==0)"test-first" else "test-next",p.issuer.origin);response(JSONObject().put("sub",member))}
                else->{assertEquals("/health/v1/ingest",path);checkProof(path,method,headers,key,"test-next",p.issuer.origin);accepted++;response(JSONObject().put("status","accepted").put("duplicate",false))}
            }
        }
        val manager=HapiProofBoundSDK.Manager(p,member,proof,store,transport)
        val raw="""{"batchId":"fixture","stream":"StepsRecord","prior":null,"next":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","mode":"delta","upsertions":[],"deletions":[]}""".toByteArray()
        // Old tokens and stores must not even reach discovery or a transport on another issuer.
        assertTrue(runCatching{manager.renew(now)}.isFailure);assertTrue(runCatching{manager.ingest(raw,now)}.isFailure)
        assertTrue(runCatching{manager.exchange(attempt,"abcdefghijklmnop",now)}.isFailure)
        assertTrue(runCatching{manager.prepare(now)}.isFailure)
        assertTrue(runCatching{manager.clearLocalSession()}.isFailure);assertEquals(0,sends);assertEquals("old-token",store.r!!.access)
        store.remove();useOldId=true
        assertTrue(runCatching{manager.exchange(attempt,"abcdefghijklmnop",now)}.isFailure);assertNull(store.r)
        useOldId=false;manager.exchange(attempt,"abcdefghijklmnop",now);assertEquals(p.issuer,store.r!!.issuer)
        manager.renew(now+5);assertEquals(p.issuer,store.r!!.issuer);assertEquals(1,renewals)
        // Wrong issuer cannot adopt, refresh or remove the newly selected test session.
        val reverse=HapiProofBoundSDK.Manager(old,member,proof,store,transport)
        val count=sends
        assertTrue(runCatching{reverse.renew(now+6)}.isFailure)
        assertTrue(runCatching{reverse.ingest(raw,now+6)}.isFailure)
        assertTrue(runCatching{reverse.clearLocalSession()}.isFailure);assertEquals(count,sends)
        val oldJournal=JournalStore();val oldQ=HapiHealthJournal.Stream(old,member,proof,"StepsRecord",oldJournal)
        oldQ.stage("legacy-token",emptyList(),emptyList())
        val mixed=HapiHealthJournal.Stream(p,member,proof,"StepsRecord",oldJournal)
        assertTrue(runCatching{mixed.committedCursor()}.isFailure)
        assertTrue(runCatching{oldQ.deliver(manager,now+7)}.isFailure);assertEquals(count,sends)
        val q=HapiHealthJournal.Stream(p,member,proof,"StepsRecord",JournalStore())
        q.stage("new-native-token",emptyList(),emptyList());q.deliver(manager,now+8)
        assertEquals(1,accepted);assertEquals("new-native-token",q.committedCursor().nativeToken)
        // The older bearer core must not be usable for this test issuer.
        assertTrue(runCatching{HapiMobileSDK.exchange(p.core,attempt,"abcdefghijklmnop",member,now){_,_,_->error("must reject before transport")}}.isFailure)
        assertTrue(runCatching{HapiMobileSDK.Binding(p.core,member,"fixture-installation-id")}.isFailure)
    }
    @Test fun publicTestCallbackRequiresExactRfc9207Issuer(){
        val p=testProfile;val old=oldProfile;val member="callback-test-issuer";val key=Key();val proof=HapiProofBoundSDK.Proof(key);val now=1798499900L
        var tokenRequests=0;var metaRequests=0
        val transport=HapiProofBoundSDK.Transport{path,method,headers,body->
            if(path=="/.well-known/openid-configuration"){metaRequests++;HapiProofBoundSDK.Response(200,discovery().toString().toByteArray())}
            else{assertEquals("/token",path);checkProof(path,method,headers,key,null,p.issuer.origin);tokenRequests++;HapiProofBoundSDK.Response(503,ByteArray(0))}
        }
        val manager=HapiProofBoundSDK.Manager(p,member,proof,Store(),transport)
        val oldManager=HapiProofBoundSDK.Manager(old,member,proof,Store(),transport)
        val journal=JournalStore();val c=HapiNativeCallbackJournal.Coordinator(p,member,proof,journal)
        assertTrue(runCatching{c.begin(now)}.isFailure);assertTrue(runCatching{c.begin(now,oldManager)}.isFailure)
        assertEquals(0,metaRequests)
        val url=c.begin(now,manager);assertEquals(p.issuer.origin+"/authorize",url.toString().substringBefore("?"));assertEquals(1,metaRequests)
        val state=url.query.split("&").first{it.startsWith("state=")}.substringAfter("=")
        val callback=p.core.callback+"?code=abcdefghijklmnop&state="+state
        assertTrue(c.recognizes(callback));assertTrue(runCatching{c.accept(callback,manager,now+1)}.isFailure)
        val wrongIssuer=java.net.URLEncoder.encode(old.issuer.origin,"UTF-8")
        assertTrue(runCatching{c.accept(callback+"&iss="+wrongIssuer,manager,now+2)}.isFailure)
        val oldCoordinator=HapiNativeCallbackJournal.Coordinator(old,member,proof,journal)
        assertTrue(runCatching{oldCoordinator.accept(callback,oldManager,now+2)}.isFailure)
        val exact=callback+"&iss="+java.net.URLEncoder.encode(p.issuer.origin,"UTF-8")
        assertTrue(runCatching{c.accept(exact,oldManager,now+3)}.isFailure)
        assertEquals(0,tokenRequests)
        assertTrue(runCatching{c.accept(exact,manager,now+4)}.isFailure);assertEquals(1,tokenRequests)
        assertTrue(runCatching{HapiNativeCallbackJournal.Coordinator(p,member,proof,journal).accept(exact,manager,now+5)}.isFailure)
        assertEquals(1,tokenRequests)
    }
}
