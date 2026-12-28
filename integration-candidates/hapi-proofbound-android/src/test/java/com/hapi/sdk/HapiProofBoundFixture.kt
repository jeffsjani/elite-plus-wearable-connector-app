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
}
