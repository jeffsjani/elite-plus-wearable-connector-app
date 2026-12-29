package com.hapi.sdk

import android.util.Base64
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.testing.FakeHealthConnectClient
import androidx.health.connect.client.testing.FakePermissionController
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Native adapter against AndroidX's in-memory Health Connect provider, not a physical health store.
 * Uses actual HAPI coordinator, outbox and proof-bound SDK transport contract. All fixtures are synthetic. */
@RunWith(RobolectricTestRunner::class)
class DirectHealthPipelineTests {
    private val floor=Instant.parse("2026-12-01T00:00:00Z")
    private val now=Instant.parse("2026-12-28T00:00:00Z")
    private val epoch=now.epochSecond
    private val member="fixture-health-member"
    private val stream="StepsRecord"
    private val access="fixture-health-access"
    private class Key:HapiProofBoundSDK.SigningKey {
        private val pair=KeyPairGenerator.getInstance("EC").run{initialize(ECGenParameterSpec("secp256r1"));generateKeyPair()}
        override val publicKey=pair.public as ECPublicKey
        override fun sign(message:ByteArray)=Signature.getInstance("SHA256withECDSA").run{initSign(pair.private);update(message);sign()}
    }
    private class DurableStore:HapiHealthJournal.Store{
        var raw:ByteArray?=null
        override fun read()=raw?.copyOf()
        override fun replace(expected:ByteArray?,next:ByteArray){check(if(expected==null)raw==null else raw?.contentEquals(expected)==true);raw=next.copyOf()}
    }
    private class TokenStore(var record:HapiProofBoundSDK.Session?):HapiProofBoundSDK.Store{
        override fun load()=record
        override fun save(s:HapiProofBoundSDK.Session){record=s}
        override fun remove(){record=null}
    }
    private fun decode(s:String)=Base64.decode(s,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun der(raw:ByteArray):ByteArray {
        fun i(bytes:ByteArray):ByteArray{val v=BigInteger(1,bytes).toByteArray();return byteArrayOf(2,v.size.toByte())+v}
        assertEquals(64,raw.size);val b=i(raw.copyOfRange(0,32))+i(raw.copyOfRange(32,64));return byteArrayOf(0x30,b.size.toByte())+b
    }
    private fun step(count:Long,seconds:Long)=StepsRecord(startTime=floor.plusSeconds(seconds),startZoneOffset=ZoneOffset.UTC,
        endTime=floor.plusSeconds(seconds+60),endZoneOffset=ZoneOffset.UTC,count=count,metadata=Metadata.manualEntry())

    @Test fun androidXNativeProviderProofPipelineRetriesPermissionDeletionAndExpiredCoverage()=runBlocking {
        val permissions=FakePermissionController(grantAll=false)
        val client=FakeHealthConnectClient(packageName="com.fixture.watch",clock=Clock.fixed(now,ZoneOffset.UTC),permissionController=permissions)
        val first=client.insertRecords(listOf(step(42,60))).recordIdsList.single()
        val second=client.insertRecords(listOf(step(13,120))).recordIdsList.single()
        val source=HapiDirectHealthConnect.NativeSource(client,stream,floor){true}
        val p=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true,HapiProofBoundSDK.Issuer.PUBLIC_TEST_ONLY)
        val key=Key();val proof=HapiProofBoundSDK.Proof(key);val durable=DurableStore()
        val tokens=TokenStore(HapiProofBoundSDK.Session(p.core.client,member,proof.thumbprint,access,"hrt_"+"a".repeat(43),epoch+300,p.issuer))
        var failACK=true;var lastNext:String?=null;var sends=0;val proofs=mutableSetOf<String>();val receipts=linkedMapOf<String,ByteArray>()
        val transport=HapiProofBoundSDK.Transport{path,method,headers,body->
            fun reply(j:JSONObject)=HapiProofBoundSDK.Response(200,j.toString().toByteArray())
            if(path=="/.well-known/openid-configuration"){
                assertEquals("GET",method);assertNull(body);assertFalse(headers.containsKey("DPoP"));assertFalse(headers.containsKey("Authorization"))
                val b=p.issuer.origin
                reply(JSONObject().put("issuer",b).put("authorization_endpoint",b+"/authorize").put("token_endpoint",b+"/token").put("jwks_uri",b+"/jwks")
                    .put("userinfo_endpoint",b+"/userinfo").put("authorization_response_iss_parameter_supported",true))
            }else{
                assertEquals("/health/v1/ingest",path);assertEquals("POST",method);assertEquals("DPoP $access",headers["Authorization"])
                val compact=headers.getValue("DPoP").split(".");assertEquals(3,compact.size)
                val claims=JSONObject(String(decode(compact[1])))
                assertEquals(p.issuer.origin+path,claims.getString("htu"));assertEquals("POST",claims.getString("htm"))
                assertEquals(Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(access.toByteArray()),Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP),claims.getString("ath"))
                assertTrue(proofs.add(claims.getString("jti")))
                assertTrue(Signature.getInstance("SHA256withECDSA").run{initVerify(key.publicKey);update((compact[0]+"."+compact[1]).toByteArray());verify(der(decode(compact[2])))})
                val bytes=checkNotNull(body);val wire=JSONObject(String(bytes));assertEquals(stream,wire.getString("stream"))
                assertEquals(setOf("batchId","stream","prior","next","mode","upsertions","deletions"),wire.keys().asSequence().toSet())
                // Raw native cursor (including page token and history floor) is never a wire field.
                assertFalse(String(bytes).contains("\"token\""));assertFalse(String(bytes).contains("\"page\""))
                val id=wire.getString("batchId");val old=receipts.putIfAbsent(id,bytes.copyOf());val retry=old!=null
                if(old!=null)assertArrayEquals(old,bytes)
                else{
                    if(lastNext==null)assertTrue(wire.isNull("prior"))else assertEquals(lastNext,wire.getString("prior"))
                    if(wire.getString("mode")!="expired"){lastNext=wire.getString("next");assertEquals(43,lastNext!!.length)}
                    else{assertTrue(wire.isNull("next"));assertEquals(0,wire.getJSONArray("upsertions").length());assertEquals(0,wire.getJSONArray("deletions").length())}
                }
                sends++
                if(failACK){failACK=false;HapiProofBoundSDK.Response(503,ByteArray(0))}
                else reply(JSONObject().put("status",if(wire.getString("mode")=="expired")"resnapshot_required" else "accepted").put("duplicate",retry))
            }
        }
        val manager=HapiProofBoundSDK.Manager(p,member,proof,tokens,transport)
        var consent=true
        var q=HapiHealthJournal.Stream(p,member,proof,stream,durable)
        fun coordinator(journal:HapiHealthJournal.Stream)=HapiDirectHealthConnect.Coordinator(source,HapiDirectHealthConnect.JournalQueue(journal,manager,{epoch}),floor,{consent},{now})
        var c=coordinator(q)
        // No native permission: coordinator refuses before any wire request (even if Fake provider permits reads).
        assertTrue(runCatching{c.syncOnce()}.isFailure);assertEquals(0,sends)
        permissions.grantPermissions(HapiDirectHealthConnect.readPermissions(setOf(stream)))
        // Fake client does not advertise background feature; foreground permission alone never permits background.
        assertTrue(runCatching{c.syncOnce(HapiDirectHealthConnect.Execution.BACKGROUND)}.isFailure);assertEquals(0,sends)
        assertTrue(runCatching{c.syncOnce()}.isFailure);assertTrue(q.hasPending());assertNull(q.committedCursor().nativeToken);assertEquals(1,sends)
        // Process relaunch: retry the same staged body before any query. Block even pending upload when consent revoked.
        q=HapiHealthJournal.Stream(p,member,proof,stream,durable);c=coordinator(q);consent=false
        assertTrue(runCatching{c.syncOnce()}.isFailure);assertEquals(1,sends);consent=true
        assertEquals(HapiDirectHealthConnect.Result.MORE,c.syncOnce());assertEquals(2,sends)
        val firstCursor=HapiDirectHealthConnect.CaptureCursor.parse(q.committedCursor().nativeToken!!,floor);assertNotNull(firstCursor.page)
        // Fixture has two parents, one per native read. Final ACK publishes native changes token.
        val bounded=c.drain(HapiDirectHealthConnect.Execution.FOREGROUND,1);assertEquals(1,bounded.processed);assertTrue(bounded.needsAnotherInvocation)
        assertNull(HapiDirectHealthConnect.CaptureCursor.parse(q.committedCursor().nativeToken!!,floor).page)
        val pages=receipts.values.map{JSONObject(String(it))}
        val observed=pages.flatMap{body->val a=body.getJSONArray("upsertions");(0 until a.length()).map{a.getJSONObject(it)}}
        assertEquals(setOf(first,second),observed.map{it.getString("recordId")}.toSet());assertEquals(setOf(42.0,13.0),observed.map{it.getDouble("value")}.toSet())
        assertTrue(observed.all{it.getString("originPackage")=="com.fixture.watch"})
        // Only actual OS deletion change becomes a tombstone. This is the fake provider, never a real user store.
        client.deleteRecords(StepsRecord::class,listOf(first),emptyList())
        assertEquals(HapiDirectHealthConnect.Result.ACCEPTED,c.syncOnce())
        val removed=JSONObject(String(receipts.values.last())).getJSONArray("deletions")
        assertEquals(1,removed.length());assertEquals(first,removed.getString(0))
        // Simulate history gap: second record disappears during token expiration; never infer deletion from absence.
        val token=HapiDirectHealthConnect.CaptureCursor.parse(q.committedCursor().nativeToken!!,floor).token
        client.expireToken(token);client.deleteRecords(StepsRecord::class,listOf(second),emptyList())
        assertEquals(HapiDirectHealthConnect.Result.RESNAPSHOT_REQUIRED,c.syncOnce());assertTrue(q.committedCursor().needsResnapshot)
        assertTrue(c.requiresHistoryReconciliation())
        q=HapiHealthJournal.Stream(p,member,proof,stream,durable);c=coordinator(q)
        assertEquals(HapiDirectHealthConnect.Result.MORE,c.syncOnce())
        assertFalse(q.committedCursor().needsResnapshot);assertTrue(c.requiresHistoryReconciliation())
        val reseed=JSONObject(String(receipts.values.last()));assertEquals("resnapshot",reseed.getString("mode"))
        assertEquals(0,reseed.getJSONArray("deletions").length());assertEquals(0,reseed.getJSONArray("upsertions").length())
        assertTrue(HapiHealthJournal.Stream(p,member,proof,stream,durable).committedCursor().requiresHistoryReconciliation)
        // Do not claim history certified just because new token and new writes are accepted.
        assertTrue(c.requiresHistoryReconciliation());assertEquals(sends,proofs.size)
        assertTrue(runCatching{c.retireAfterFence(false)}.isFailure)
        c.retireAfterFence(true);assertTrue(runCatching{q.committedCursor()}.isFailure)
        val terminal=JSONObject(String(durable.raw!!));assertTrue(terminal.getBoolean("retired"));assertTrue(terminal.isNull("pending"));assertTrue(terminal.isNull("cursor"))
    }

    @Test fun migratedCandidateCursorConservativelyRequiresReview() {
        val p=HapiProofBoundSDK.Profile("eliteplus-device-android-staging",HapiProofBoundSDK.ELITE_CALLBACK,true,HapiProofBoundSDK.Issuer.PUBLIC_TEST_ONLY)
        val proof=HapiProofBoundSDK.Proof(Key());val store=DurableStore()
        val j=HapiHealthJournal.Stream(p,member,proof,stream,store)
        j.stage("synthetic-local-token",emptyList(),emptyList());val staged=JSONObject(String(store.raw!!))
        val pending=staged.getJSONObject("pending")
        // Construct acknowledged pre-upgrade state in fixture. Existing real candidate records untouched.
        staged.put("cursor","synthetic-local-token").put("checkpoint",pending.getString("next")).put("pending",JSONObject.NULL);staged.remove("historyGap")
        store.raw=staged.toString().toByteArray()
        val old=HapiHealthJournal.Stream(p,member,proof,stream,store).committedCursor()
        assertFalse(old.needsResnapshot);assertTrue(old.requiresHistoryReconciliation)
    }
}
