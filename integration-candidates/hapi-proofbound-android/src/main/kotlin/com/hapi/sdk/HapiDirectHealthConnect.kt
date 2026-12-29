package com.hapi.sdk

import android.content.Context
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import kotlin.reflect.KClass

/** Read-only Stage B source. No changes to shipping app, existing Health Connect cursor, BLE or ROOK. */
object HapiDirectHealthConnect {
    private val types:Map<String,KClass<out Record>> = mapOf(
        "StepsRecord" to StepsRecord::class,"HeartRateRecord" to HeartRateRecord::class,
        "RestingHeartRateRecord" to RestingHeartRateRecord::class,"HeartRateVariabilityRmssdRecord" to HeartRateVariabilityRmssdRecord::class,
        "SleepSessionRecord" to SleepSessionRecord::class,"ActiveCaloriesBurnedRecord" to ActiveCaloriesBurnedRecord::class,
        "ExerciseSessionRecord" to ExerciseSessionRecord::class,"RespiratoryRateRecord" to RespiratoryRateRecord::class,
        "OxygenSaturationRecord" to OxygenSaturationRecord::class,"WeightRecord" to WeightRecord::class,
        "HeightRecord" to HeightRecord::class,"BodyTemperatureRecord" to BodyTemperatureRecord::class)
    val candidateStreams:Set<String> get()=types.keys.toSet()
    /** Host launches Health Connect's PermissionController result contract from explicit native UI with this exact read set. */
    fun readPermissions(streams:Set<String>):Set<String>{
        require(streams.isNotEmpty());return streams.map { HealthPermission.getReadPermission(types.getValue(it)) }.toSet()
    }
    /** Request this only after explicit member opt-in and runtime feature availability. */
    val backgroundReadPermission:String get()=HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    fun available(context:Context)= Build.VERSION.SDK_INT>=28 && HealthConnectClient.getSdkStatus(context)==HealthConnectClient.SDK_AVAILABLE
    private val idFormat=Regex("^[A-Za-z0-9_-]{1,128}$")
    internal fun row(id:String,origin:String,version:Instant,metric:String,unit:String,value:Double,start:Instant,end:Instant,index:Int?=null):JSONObject {
        require(idFormat.matches(id)&&origin.matches(Regex("^[A-Za-z0-9_.:-]{1,160}$"))&&start<=end&&value.isFinite()&&kotlin.math.abs(value)<=1e12)
        require(index==null||index in 0..999999)
        require(unit!="percent"||value in 0.0..100.0)
        val wire=if(index==null) id else "$id:$index"
        return JSONObject().put("recordId",wire).put("originPackage",origin).put("lastModifiedTime",version.toString())
            .put("metric",metric).put("unit",unit).put("value",value).put("startTime",start.toString()).put("endTime",end.toString())
            .apply{if(index!=null)put("parentRecordId",id)}
    }
    private fun minutes(a:Instant,b:Instant)=Duration.between(a,b).toMillis().toDouble()/60000.0
    private fun seconds(a:Instant,b:Instant)=Duration.between(a,b).toMillis().toDouble()/1000.0
    internal fun mapRecord(stream:String,r:Record):List<JSONObject>{
        require(types.getValue(stream).isInstance(r))
        val md=r.metadata
        fun v(metric:String,unit:String,value:Double,start:Instant,end:Instant=start,index:Int?=null)=row(md.id,md.dataOrigin.packageName,md.lastModifiedTime,metric,unit,value,start,end,index)
        return when(r){
            is StepsRecord->listOf(v("steps","count",r.count.toDouble(),r.startTime,r.endTime))
            is HeartRateRecord->{
                require(r.samples.isNotEmpty())
                r.samples.sortedWith(compareBy({it.time},{it.beatsPerMinute})).mapIndexed{i,s->v("heartRate","bpm",s.beatsPerMinute.toDouble(),s.time,s.time,i)}
            }
            is RestingHeartRateRecord->listOf(v("restingHeartRate","bpm",r.beatsPerMinute.toDouble(),r.time))
            is HeartRateVariabilityRmssdRecord->listOf(v("hrv_rmssd","millisecond",r.heartRateVariabilityMillis,r.time))
            is SleepSessionRecord->listOf(v("sleep_session","minute",minutes(r.startTime,r.endTime),r.startTime,r.endTime))+
                    r.stages.sortedWith(compareBy({it.startTime},{it.endTime},{it.stage})).mapIndexed{i,s->v("sleep_stage_"+s.stage,"minute",minutes(s.startTime,s.endTime),s.startTime,s.endTime,i)}
            is ActiveCaloriesBurnedRecord->listOf(v("active_energy","kilocalorie",r.energy.inKilocalories,r.startTime,r.endTime))
            is ExerciseSessionRecord->listOf(v("exercise_"+r.exerciseType,"second",seconds(r.startTime,r.endTime),r.startTime,r.endTime))
            is RespiratoryRateRecord->listOf(v("respiratoryRate","breaths/minute",r.rate,r.time))
            is OxygenSaturationRecord->listOf(v("oxygenSaturation","percent",r.percentage.value,r.time))
            is WeightRecord->listOf(v("weight","kilogram",r.weight.inKilograms,r.time))
            is HeightRecord->listOf(v("height","meter",r.height.inMeters,r.time))
            is BodyTemperatureRecord->listOf(v("bodyTemperature","celsius",r.temperature.inCelsius,r.time))
            else->error("unsupported record")
        }
    }
    internal data class Snapshot(val rows:List<JSONObject>,val pageToken:String?)
    internal data class Changes(val rows:List<JSONObject>,val removed:List<String>,val nextToken:String,val expired:Boolean,val hasMore:Boolean)
    internal interface Source {
        suspend fun allowed():Boolean
        suspend fun backgroundAllowed():Boolean=false
        suspend fun changesToken():String
        suspend fun snapshot(start:Instant,end:Instant,pageToken:String?):Snapshot
        suspend fun changes(token:String):Changes
    }
    internal class NativeSource(private val client:HealthConnectClient,private val stream:String,private val floor:Instant,
        private val isAvailable:()->Boolean):Source{
        private val type=types.getValue(stream)
        override suspend fun allowed()=isAvailable()&&client.permissionController.getGrantedPermissions().containsAll(readPermissions(setOf(stream)))
        override suspend fun backgroundAllowed()=isAvailable()&&
            client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)==HealthConnectFeatures.FEATURE_STATUS_AVAILABLE&&
            backgroundReadPermission in client.permissionController.getGrantedPermissions()
        override suspend fun changesToken()=client.getChangesToken(ChangesTokenRequest(setOf(type)))
        private fun within(r:Record)=when(r){
            is StepsRecord->r.startTime;is HeartRateRecord->r.startTime;is SleepSessionRecord->r.startTime
            is ActiveCaloriesBurnedRecord->r.startTime;is ExerciseSessionRecord->r.startTime
            is RestingHeartRateRecord->r.time;is HeartRateVariabilityRmssdRecord->r.time;is RespiratoryRateRecord->r.time
            is OxygenSaturationRecord->r.time;is WeightRecord->r.time;is HeightRecord->r.time;is BodyTemperatureRecord->r.time
            else->error("unsupported record type")
        }>=floor
        override suspend fun snapshot(start:Instant,end:Instant,pageToken:String?):Snapshot{
            // One parent per page. A parent and all children must remain atomic for server version/idempotency.
            val response=client.readRecords(ReadRecordsRequest(recordType=type,timeRangeFilter=TimeRangeFilter.between(start,end),pageSize=1,pageToken=pageToken))
            return Snapshot(response.records.filter(::within).flatMap{mapRecord(stream,it)},response.pageToken)
        }
        override suspend fun changes(token:String):Changes{
            val response=client.getChanges(token)
            if(response.changesTokenExpired)return Changes(emptyList(),emptyList(),"",true,false)
            val removed=mutableSetOf<String>();val upstream=mutableMapOf<String,Record>()
            for(change in response.changes)when(change){
                is DeletionChange->{require(idFormat.matches(change.recordId));removed.add(change.recordId)}
                is UpsertionChange->{
                    val r=change.record;require(type.isInstance(r));if(!within(r))continue;val key=r.metadata.id;val old=upstream[key]
                    if(old==null||r.metadata.lastModifiedTime>old.metadata.lastModifiedTime)upstream[key]=r
                    else if(r.metadata.lastModifiedTime==old.metadata.lastModifiedTime) {
                        check(mapRecord(stream,old).map{it.toString()}==mapRecord(stream,r).map{it.toString()}){"conflicting same-version record"}
                    }
                }
                else->error("unsupported changes entry")
            }
            return Changes(upstream.filterKeys{it !in removed}.toSortedMap().values.flatMap{mapRecord(stream,it)},removed.sorted(),response.nextChangesToken,false,response.hasMore)
        }
    }
    // The cursor is strictly device-local. Store both the pre-snapshot changes token and ACKed page token.
    // This prevents a crash between snapshot pages from silently advancing the native changes checkpoint.
    internal data class CaptureCursor(val token:String,val start:Instant,val end:Instant?,val page:String?) {
        fun encode()=JSONObject().put("v",1).put("token",token).put("start",start.toString()).put("end",end?.toString()?:JSONObject.NULL)
            .put("page",page?:JSONObject.NULL).toString().also{check(it.toByteArray().size<=65536)}
        companion object {
            fun parse(raw:String,expectedStart:Instant):CaptureCursor {
                val j=JSONObject(raw);check(j.keys().asSequence().toSet()==setOf("v","token","start","end","page")&&j.getInt("v")==1)
                val t=j.getString("token");val s=Instant.parse(j.getString("start"));val e=if(j.isNull("end"))null else Instant.parse(j.getString("end"))
                val p=if(j.isNull("page"))null else j.getString("page")
                check(t.isNotBlank()&&s==expectedStart&&(e==null)==(p==null)&&(e==null||e>s)&&(p==null||p.isNotBlank()))
                return CaptureCursor(t,s,e,p)
            }
        }
    }
    internal interface Queue {
        fun cursor():HapiHealthJournal.Cursor
        fun pending():Boolean
        fun stage(next:String?,rows:List<JSONObject>,removed:List<String>,expired:Boolean=false)
        fun deliver()
        fun retire()
    }
    internal class JournalQueue(private val journal:HapiHealthJournal.Stream,private val manager:HapiProofBoundSDK.Manager,
        private val clock:()->Long={System.currentTimeMillis()/1000}):Queue {
        override fun cursor()=journal.committedCursor()
        override fun pending()=journal.hasPending()
        override fun stage(next:String?,rows:List<JSONObject>,removed:List<String>,expired:Boolean)=journal.stage(next,rows,removed,expired)
        override fun deliver()=journal.deliver(manager,clock())
        override fun retire()=journal.retireAfterFence(true)
    }
    enum class Result{IDLE,ACCEPTED,MORE,RESNAPSHOT_REQUIRED}
    enum class Execution{FOREGROUND,BACKGROUND}
    data class DrainResult(val processed:Int,val needsAnotherInvocation:Boolean,val requiresHistoryReconciliation:Boolean)
    /** `grant` must check current HAPI Connect consent and device/account state, never a stale WebView flag. */
    class Coordinator internal constructor(private val source:Source,private val queue:Queue,private val start:Instant,
        private val grant:suspend()->Boolean,private val clock:()->Instant={Instant.now()}) {
        private val mutex=Mutex();private var retired=false
        private suspend fun allowed(execution:Execution){
            currentCoroutineContext().ensureActive()
            check(!retired&&grant()&&source.allowed()&&(execution!=Execution.BACKGROUND||source.backgroundAllowed())){"consent or native read permission unavailable"}
            currentCoroutineContext().ensureActive()
        }
        private fun capacity(rows:List<JSONObject>,removed:List<String>){
            // Do not fragment a parent or skip an over-limit response. The server contract cannot acknowledge partial parent versions.
            check(rows.size+removed.size<=1000){"oversized parent/change page requires bounded upstream support"}
        }
        /** A bounded unit of work; the host schedules another call for MORE/RESNAPSHOT_REQUIRED. */
        suspend fun syncOnce(execution:Execution=Execution.FOREGROUND):Result=withContext(Dispatchers.IO){mutex.withLock{
            step(execution)
        }}
        /** A bounded, cancellable drain. Background mode must be explicitly selected by trusted host. */
        suspend fun drain(execution:Execution,maxPages:Int=8):DrainResult=withContext(Dispatchers.IO){mutex.withLock{
            require(maxPages in 1..16);var processed=0
            for(i in 0 until maxPages){
                val result=step(execution)
                if(result==Result.IDLE)return@withLock DrainResult(processed,false,queue.cursor().requiresHistoryReconciliation)
                processed++
            }
            DrainResult(processed,true,queue.cursor().requiresHistoryReconciliation)
        }}
        /** Never treat successful new capture as proof of past erasure if earlier changes token expired. */
        suspend fun requiresHistoryReconciliation():Boolean=withContext(Dispatchers.IO){mutex.withLock{
            check(!retired);queue.cursor().requiresHistoryReconciliation
        }}
        private suspend fun step(execution:Execution):Result {
            allowed(execution)
            if(queue.pending()){allowed(execution);queue.deliver();return Result.MORE}
            val committed=queue.cursor()
            val prior=if(committed.nativeToken==null||committed.needsResnapshot)null else CaptureCursor.parse(committed.nativeToken,start)
            if(prior==null||prior.end!=null){
                // Obtain changes token before reading the first snapshot page. Captures concurrent modifications as deltas afterward.
                val cursor=prior?:CaptureCursor(source.changesToken(),start,clock(),null)
                val end=checkNotNull(cursor.end);check(end>start)
                val result=source.snapshot(start,end,cursor.page)
                capacity(result.rows,emptyList());check(result.pageToken==null||result.pageToken!=cursor.page)
                val next=if(result.pageToken==null)CaptureCursor(cursor.token,start,null,null) else cursor.copy(page=result.pageToken)
                allowed(execution);queue.stage(next.encode(),result.rows,emptyList());allowed(execution);queue.deliver()
                return Result.MORE
            }
            val result=source.changes(prior.token)
            if(result.expired){allowed(execution);queue.stage(null,emptyList(),emptyList(),true);allowed(execution);queue.deliver();return Result.RESNAPSHOT_REQUIRED}
            capacity(result.rows,result.removed);check(result.nextToken.isNotBlank())
            if(result.nextToken==prior.token){check(result.rows.isEmpty()&&result.removed.isEmpty()&&!result.hasMore);return Result.IDLE}
            allowed(execution);queue.stage(prior.copy(token=result.nextToken).encode(),result.rows,result.removed);allowed(execution);queue.deliver()
            return if(result.hasMore)Result.MORE else Result.ACCEPTED
        }
        /** Retires only this isolated journal after independently verified app-scoped deletion fence. */
        suspend fun retireAfterFence(verified:Boolean)=withContext(Dispatchers.IO){mutex.withLock{
            check(verified);retired=true;queue.retire()
        }}
    }
    /** Build after explicit native consent + authenticated staged session. `start` is an approved fixed historical window floor. */
    fun makeCoordinator(context:Context,profile:HapiProofBoundSDK.Profile,member:String,proof:HapiProofBoundSDK.Proof,stream:String,
        manager:HapiProofBoundSDK.Manager,start:Instant,grant:suspend()->Boolean):Coordinator {
        check(available(context));require(stream in candidateStreams&&start<Instant.now())
        val app=context.applicationContext;val client=HealthConnectClient.getOrCreate(app)
        val journal=HapiHealthJournal.Stream(profile,member,proof,stream,HapiHealthJournal.SealedFileStore(app,profile,member,proof,stream))
        return Coordinator(NativeSource(client,stream,start){available(app)},JournalQueue(journal,manager),start,grant)
    }
}
