package com.hapi.sdk

import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.json.JSONObject
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class DirectHealthConnectTests {
    private val floor=Instant.parse("2026-12-01T00:00:00Z")
    private val now=Instant.parse("2026-12-28T00:00:00Z")
    private val sample=HapiDirectHealthConnect.row("fixture-id","com.fixture.watch",now,"steps","count",42.0,now,now)
    private class Journal:HapiDirectHealthConnect.Queue {
        var cursor=HapiHealthJournal.Cursor(null,false)
        data class Page(val next:String?,val rows:List<JSONObject>,val removed:List<String>,val expired:Boolean)
        var waiting:Page?=null;var sends=0;var fail=false;var retired=false
        override fun cursor()=cursor
        override fun pending()=waiting!=null
        override fun stage(next:String?,rows:List<JSONObject>,removed:List<String>,expired:Boolean){check(waiting==null);waiting=Page(next,rows,removed,expired)}
        override fun deliver(){sends++;if(fail){fail=false;error("fixture offline")}
            val page=checkNotNull(waiting)
            cursor=if(page.expired)cursor.copy(needsResnapshot=true,requiresHistoryReconciliation=true) else HapiHealthJournal.Cursor(page.next,false,cursor.requiresHistoryReconciliation)
            waiting=null
        }
        override fun retire(){retired=true;waiting=null;cursor=HapiHealthJournal.Cursor(null,false)}
    }
    private inner class Source:HapiDirectHealthConnect.Source {
        var permit=true;var backgroundPermit=false;var captures=0;var fetches=0;var delta=0;var expiry=false;var revokeOnRead=false;var oversized=false
        val pages=mutableListOf<String?>()
        override suspend fun allowed()=permit
        override suspend fun backgroundAllowed()=backgroundPermit
        override suspend fun changesToken()="token-"+(++captures)
        override suspend fun snapshot(start:Instant,end:Instant,pageToken:String?):HapiDirectHealthConnect.Snapshot{
            assertEquals(floor,start);assertEquals(now,end)
            fetches++;pages.add(pageToken)
            if(revokeOnRead)permit=false
            return HapiDirectHealthConnect.Snapshot(if(oversized)List(1001){sample} else listOf(sample),if(pageToken==null)"page-2" else null)
        }
        override suspend fun changes(token:String):HapiDirectHealthConnect.Changes{
            delta++;return if(expiry){expiry=false;HapiDirectHealthConnect.Changes(emptyList(),emptyList(),"",true,false)}
            else HapiDirectHealthConnect.Changes(emptyList(),listOf("fixture-id"),"token-next",false,false)
        }
    }
    @Test fun wireParentAndUnits(){
        val hr=HapiDirectHealthConnect.row("abc_123","com.watch",now,"heartRate","bpm",72.0,now,now,5)
        assertEquals("abc_123:5",hr.getString("recordId"));assertEquals("abc_123",hr.getString("parentRecordId"))
        assertEquals(72.0,hr.getDouble("value"),0.0)
        assertFalse(sample.has("parentRecordId"));assertTrue(runCatching{HapiDirectHealthConnect.row("bad/id","com.watch",now,"steps","count",1.0,now,now)}.isFailure)
        assertTrue(runCatching{HapiDirectHealthConnect.row("valid","com.watch",now,"oxygenSaturation","percent",101.0,now,now)}.isFailure)
        assertEquals(12,HapiDirectHealthConnect.candidateStreams.size)
    }
    @Test fun snapshotCrashResumeThenExpiredRecovery()=runBlocking{
        val source=Source();val q=Journal();var consent=true
        var c=HapiDirectHealthConnect.Coordinator(source,q,floor,{consent},{now})
        q.fail=true;assertTrue(runCatching{c.syncOnce()}.isFailure);assertNull(q.cursor.nativeToken);assertTrue(q.pending())
        // No read or transport after device permission revocation, even with pending snapshot bytes.
        source.permit=false;assertTrue(runCatching{c.syncOnce()}.isFailure);assertEquals(1,q.sends);source.permit=true
        c=HapiDirectHealthConnect.Coordinator(source,q,floor,{consent},{now})
        assertEquals(HapiDirectHealthConnect.Result.MORE,c.syncOnce());assertEquals(1,source.captures);assertEquals(1,source.fetches)
        assertEquals("page-2",HapiDirectHealthConnect.CaptureCursor.parse(q.cursor.nativeToken!!,floor).page)
        assertEquals(HapiDirectHealthConnect.Result.MORE,c.syncOnce());assertEquals(listOf(null,"page-2"),source.pages)
        assertNull(HapiDirectHealthConnect.CaptureCursor.parse(q.cursor.nativeToken!!,floor).end)
        assertEquals(HapiDirectHealthConnect.Result.ACCEPTED,c.syncOnce());assertEquals(1,source.delta)
        assertEquals("token-next",HapiDirectHealthConnect.CaptureCursor.parse(q.cursor.nativeToken!!,floor).token)
        source.expiry=true;assertEquals(HapiDirectHealthConnect.Result.RESNAPSHOT_REQUIRED,c.syncOnce());assertTrue(q.cursor.needsResnapshot)
        assertEquals(HapiDirectHealthConnect.Result.MORE,c.syncOnce());assertFalse(q.cursor.needsResnapshot);assertEquals(2,source.captures)
        consent=false;assertTrue(runCatching{c.syncOnce()}.isFailure);consent=true
        assertTrue(runCatching{c.retireAfterFence(false)}.isFailure);c.retireAfterFence(true)
        assertTrue(q.retired);assertTrue(runCatching{c.syncOnce()}.isFailure)
    }
    @Test fun revokeBetweenCaptureAndUploadAndOversizeFailClosed()=runBlocking{
        val source=Source();val q=Journal();val c=HapiDirectHealthConnect.Coordinator(source,q,floor,{true},{now})
        source.revokeOnRead=true;assertTrue(runCatching{c.syncOnce()}.isFailure);assertFalse(q.pending());assertEquals(0,q.sends)
        source.revokeOnRead=false;source.permit=true;source.oversized=true
        assertTrue(runCatching{c.syncOnce()}.isFailure);assertNull(q.cursor.nativeToken);assertFalse(q.pending());assertEquals(0,q.sends)
    }

    @Test fun boundedBackgroundDrainRequiresSeparateGrantAndRechecksIt()=runBlocking{
        val source=Source();val q=Journal();val c=HapiDirectHealthConnect.Coordinator(source,q,floor,{true},{now})
        assertTrue(runCatching{c.drain(HapiDirectHealthConnect.Execution.BACKGROUND,1)}.isFailure)
        assertEquals(0,source.captures);assertEquals(0,q.sends)
        source.backgroundPermit=true
        val one=c.drain(HapiDirectHealthConnect.Execution.BACKGROUND,1)
        assertEquals(1,one.processed);assertTrue(one.needsAnotherInvocation)
        source.backgroundPermit=false
        assertTrue(runCatching{c.drain(HapiDirectHealthConnect.Execution.BACKGROUND,2)}.isFailure);assertEquals(1,q.sends)
        assertEquals(HapiDirectHealthConnect.Result.MORE,c.syncOnce(HapiDirectHealthConnect.Execution.FOREGROUND));assertEquals(2,q.sends)
        assertTrue(runCatching{c.drain(HapiDirectHealthConnect.Execution.FOREGROUND,0)}.isFailure)
    }
}
