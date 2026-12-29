package com.hapi.sdk

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Independent staging journal, never reads or updates the legacy Health Connect cursor or wearable state. */
object HapiHealthJournal {
    private const val maxBytes=1_300_000
    private val streams=setOf("StepsRecord","HeartRateRecord","RestingHeartRateRecord","HeartRateVariabilityRmssdRecord","SleepSessionRecord","ActiveCaloriesBurnedRecord","ExerciseSessionRecord","RespiratoryRateRecord","OxygenSaturationRecord","WeightRecord","HeightRecord","BodyTemperatureRecord")
    private fun utf(s:String)=s.toByteArray(Charsets.UTF_8)
    private fun b64(b:ByteArray)=Base64.encodeToString(b,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun decode(s:String)=Base64.decode(s,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun sha(s:String)=b64(MessageDigest.getInstance("SHA-256").digest(utf(s)))
    private fun same(a:ByteArray?,b:ByteArray?)=if(a==null)b==null else b!=null&&a.contentEquals(b)
    private fun stateScope(profile:HapiProofBoundSDK.Profile,member:String,proof:HapiProofBoundSDK.Proof,stream:String):String {
        check(stream in streams)
        return sha(HapiProofBoundSDK.journalScope(profile,member,proof)+"|"+stream)
    }
    /** Exactly one compare-and-replace operation, including the complete immutable batch and its next native cursor. */
    interface Store {fun read():ByteArray?;fun replace(expected:ByteArray?,next:ByteArray)}
    /** AtomicFile + cross-process file lock + AES-GCM in the app's private no-backup directory.
     * Scope and key alias are derived from the exact staged client/member/proof/stream. */
    class SealedFileStore internal constructor(context:Context,private val id:String):Store{
        constructor(context:Context,profile:HapiProofBoundSDK.Profile,member:String,proof:HapiProofBoundSDK.Proof,stream:String):this(context,stateScope(profile,member,proof,stream))
        private val alias="hapi.staging.health-outbox.v1."+id
        private val dir=File(context.applicationContext.noBackupFilesDir,"hapi_staging_health_outbox_v1").apply{check(isDirectory||mkdirs())}
        private val file=AtomicFile(File(dir,id+".sealed"))
        private val lock=File(dir,id+".lock")
        companion object{private val processLock=Any()}
        private fun <T> locked(action:()->T):T=synchronized(processLock){
            RandomAccessFile(lock,"rw").use { raf->raf.channel.lock().use{action()} }
        }
        private fun key(create:Boolean):SecretKey{
            val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
            if(ks.containsAlias(alias))return ks.getKey(alias,null) as SecretKey
            check(create){"journal key unavailable"}
            val gen=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
            gen.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
            return gen.generateKey()
        }
        private fun validate(plain:ByteArray):ByteArray{
            check(plain.size<=maxBytes&&JSONObject(String(plain,Charsets.UTF_8)).getString("scope")==id)
            return plain
        }
        private fun current():ByteArray?{
            if(!file.baseFile.exists()&&!File(file.baseFile.path+".bak").exists())return null
            val sealed=file.openRead().use{input->
                val out=java.io.ByteArrayOutputStream();val buf=ByteArray(4096)
                while(true){val n=input.read(buf);if(n<0)break;check(out.size()+n<=maxBytes+64);out.write(buf,0,n)}
                out.toByteArray()
            }
            check(sealed.size in 29..maxBytes+64)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,sealed.copyOfRange(0,12)));cipher.updateAAD(utf(id))
            return validate(cipher.doFinal(sealed.copyOfRange(12,sealed.size)))
        }
        override fun read()=locked{current()}
        override fun replace(expected:ByteArray?,next:ByteArray){locked{
            validate(next);check(same(expected,current())){"journal conflict"}
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key(expected==null));cipher.updateAAD(utf(id));val sealed=cipher.doFinal(next);check(cipher.iv.size==12)
            val out=file.startWrite()
            try{out.write(cipher.iv+sealed);file.finishWrite(out)}catch(t:Throwable){file.failWrite(out);throw t}
        }}
    }
    /** A successful resnapshot restarts ingestion, not proof that deleted history was reconciled. */
    data class Cursor(val nativeToken:String?,val needsResnapshot:Boolean,val requiresHistoryReconciliation:Boolean=false)
    class Stream(private val profile:HapiProofBoundSDK.Profile,member:String,proof:HapiProofBoundSDK.Proof,private val stream:String,private val store:Store){
        private val sessionScope=HapiProofBoundSDK.journalScope(profile,member,proof)
        private val scope=stateScope(profile,member,proof,stream)
        private fun nullable(j:JSONObject,k:String)=if(j.isNull(k))null else j.get(k) as? String ?: error("invalid journal")
        private fun state():Pair<ByteArray?,JSONObject>{
            val old=store.read()
            val s=if(old==null)JSONObject().put("scope",scope).put("cursor",JSONObject.NULL).put("checkpoint",JSONObject.NULL)
                .put("stale",false).put("historyGap",false).put("pending",JSONObject.NULL).put("retired",false)
                else{check(old.size<=maxBytes);JSONObject(String(old,Charsets.UTF_8))}
            check(s.getString("scope")==scope)
            val cursor=nullable(s,"cursor");val checkpoint=nullable(s,"checkpoint")
            // Older candidate journals had no persistent history-gap field. If data was ever ACKed,
            // we cannot attest that a prior token expiry did not occur. Conservatively require review.
            if(!s.has("historyGap"))s.put("historyGap",cursor!=null||s.getBoolean("stale"))
            check(!s.getBoolean("stale")||s.getBoolean("historyGap"))
            check((cursor==null)==(checkpoint==null)&&utf(cursor?:"").size<=65536)
            if(!s.isNull("pending")){
                val p=s.getJSONObject("pending");val bytes=decode(p.getString("bytes"));val body=JSONObject(String(bytes,Charsets.UTF_8))
                check(bytes.size<=800000&&body.getString("stream")==stream&&nullable(body,"prior")==checkpoint)
                check(nullable(body,"next")==nullable(p,"next"))
                check(body.getString("mode")==p.getString("mode"))
            }
            return old to s
        }
        private fun save(old:ByteArray?,s:JSONObject){val next=utf(s.toString());check(next.size<=maxBytes);store.replace(old,next)}
        @Synchronized fun committedCursor():Cursor {
            val(_,s)=state();check(!s.getBoolean("retired"))
            return Cursor(nullable(s,"cursor"),s.getBoolean("stale"),s.getBoolean("historyGap"))
        }
        @Synchronized fun hasPending():Boolean{val(_,s)=state();return !s.isNull("pending")}
        /** Only approved Health Connect wire fields; no user or install ID, changes token, or extra metadata in the envelope. */
        @Synchronized fun stage(nextToken:String?,upsertions:List<JSONObject>,deletions:List<String>,expired:Boolean=false){
            val(old,s)=state();check(!s.getBoolean("retired")&&s.isNull("pending"))
            val stale=s.getBoolean("stale");val prior=nullable(s,"checkpoint")
            val mode=if(expired)"expired" else if(stale)"resnapshot" else "delta"
            check(upsertions.size+deletions.size<=1000)
            if(expired){check(!stale&&prior!=null&&nextToken==null&&upsertions.isEmpty()&&deletions.isEmpty())}
            else check(nextToken!=null&&utf(nextToken).size in 1..65536&&(stale||nextToken!=nullable(s,"cursor")))
            val required=setOf("recordId","originPackage","value","unit","metric","lastModifiedTime","startTime","endTime")
            val allowed=required+"parentRecordId"
            upsertions.forEach{r->
                val keys=r.keys().asSequence().toSet()
                check(keys.containsAll(required)&&allowed.containsAll(keys)&&r.get("value") is Number&&
                    (keys-"value").all{r.get(it) is String})
            }
            check(deletions.all{it.matches(Regex("^[A-Za-z0-9_-]{1,128}$"))})
            val next=if(expired)null else b64(ByteArray(32).also(SecureRandom()::nextBytes))
            val body=JSONObject().put("batchId",UUID.randomUUID().toString()).put("stream",stream).put("prior",prior?:JSONObject.NULL)
                .put("next",next?:JSONObject.NULL).put("mode",mode).put("upsertions",JSONArray(upsertions)).put("deletions",JSONArray(deletions))
            val bytes=utf(body.toString());check(bytes.size<=800000)
            s.put("pending",JSONObject().put("bytes",b64(bytes)).put("next",next?:JSONObject.NULL).put("cursor",nextToken?:JSONObject.NULL).put("mode",mode))
            save(old,s)
        }
        @Synchronized fun deliver(manager:HapiProofBoundSDK.Manager,now:Long=System.currentTimeMillis()/1000){
            val(old,s)=state();check(!s.getBoolean("retired"));if(s.isNull("pending"))return
            val p=s.getJSONObject("pending");val mode=p.getString("mode")
            val status=manager.ingestJournal(sessionScope,decode(p.getString("bytes")),now)
            if(mode=="expired"){check(status=="resnapshot_required");s.put("stale",true).put("historyGap",true)}
            else{check(status=="accepted");s.put("cursor",p.get("cursor")).put("checkpoint",p.get("next")).put("stale",false)}
            s.put("pending",JSONObject.NULL);save(old,s)
        }
        /** Call only after verified app-specific server deletion fence. Terminal no-data state blocks relaunch. */
        @Synchronized fun retireAfterFence(verified:Boolean){
            check(verified);val(old,s)=state()
            s.put("cursor",JSONObject.NULL).put("checkpoint",JSONObject.NULL).put("pending",JSONObject.NULL)
                .put("stale",false).put("historyGap",false).put("retired",true);save(old,s)
        }
    }
}
