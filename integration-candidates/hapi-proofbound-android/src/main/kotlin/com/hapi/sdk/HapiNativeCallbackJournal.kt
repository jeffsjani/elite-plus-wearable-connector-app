package com.hapi.sdk

import android.content.Context
import java.net.URI
import java.net.URLDecoder
import java.net.URL
import org.json.JSONObject

/** Staging-only native callback coordinator. Invoke from Activity cold/warm link handler; never pass code to WebView. */
object HapiNativeCallbackJournal {
    private fun scope(session:String)=HapiMobileSDK.challenge(session+"|native-callback-v1")
    fun secureStore(context:Context,profile:HapiProofBoundSDK.Profile,member:String,proof:HapiProofBoundSDK.Proof)=
        HapiHealthJournal.SealedFileStore(context,scope(HapiProofBoundSDK.journalScope(profile,member,proof)))
    class Coordinator(private val profile:HapiProofBoundSDK.Profile,member:String,proof:HapiProofBoundSDK.Proof,private val store:HapiHealthJournal.Store){
        private val session=HapiProofBoundSDK.journalScope(profile,member,proof)
        private val scope=scope(session)
        private fun state():Pair<ByteArray?,JSONObject>{
            val raw=store.read()
            if(raw==null)return null to JSONObject().put("scope",scope).put("attempt",JSONObject.NULL)
            check(raw.size<=4096);val j=JSONObject(String(raw,Charsets.UTF_8));check(j.getString("scope")==scope);return raw to j
        }
        private fun attempt(j:JSONObject):HapiMobileSDK.Attempt? {
            if(j.isNull("attempt"))return null
            val a=j.getJSONObject("attempt");return HapiMobileSDK.Attempt(a.getString("state"),a.getString("nonce"),a.getString("verifier"),a.getString("challenge"),a.getLong("created"))
        }
        private fun valid(a:HapiMobileSDK.Attempt,now:Long)=a.created>=0&&a.created<=now&&now-a.created<300&&
            a.state.matches(Regex("^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$"))&&a.nonce.matches(Regex("^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$"))&&
            a.verifier.matches(Regex("^[A-Za-z0-9._~-]{43,128}$"))&&HapiMobileSDK.challenge(a.verifier)==a.challenge
        private fun save(old:ByteArray?,value:JSONObject)=store.replace(old,value.toString().toByteArray(Charsets.UTF_8))
        @Synchronized fun begin(now:Long=System.currentTimeMillis()/1000,manager:HapiProofBoundSDK.Manager?=null):URL {
            check(now>0);val(old,j)=state();check(attempt(j)?.let{!valid(it,now)}?:true)
            // The alternate test issuer cannot launch a browser until exact discovery is verified.
            val prepared=if(profile.issuer==HapiProofBoundSDK.Issuer.PUBLIC_TEST_ONLY){
                check(manager!=null&&manager.acceptsJournal(session));manager.prepare(now)
            }else HapiMobileSDK.prepare(profile.core,now)
            val a=prepared.attempt
            j.put("attempt",JSONObject().put("state",a.state).put("nonce",a.nonce).put("verifier",a.verifier).put("challenge",a.challenge).put("created",a.created))
            save(old,j);return prepared.url
        }
        fun recognizes(raw:String):Boolean=runCatching{
            val u=URI(raw);val p=URI(profile.core.callback)
            u.scheme==p.scheme&&u.host==p.host&&u.rawPath==p.rawPath&&u.port == -1&&u.rawUserInfo==null
        }.getOrDefault(false)
        @Synchronized fun accept(raw:String,manager:HapiProofBoundSDK.Manager,now:Long=System.currentTimeMillis()/1000){
            check(manager.acceptsJournal(session));val(old,j)=state();val a=attempt(j)?:error("missing attempt")
            check(valid(a,now)&&raw.length<=2048&&recognizes(raw)&&raw.startsWith(profile.core.callback+"?"))
            val u=URI(raw);check(u.rawFragment==null&&u.rawQuery!=null)
            val fields=mutableMapOf<String,String>()
            for(part in u.rawQuery.split("&")){
                val v=part.split("=",limit=2);check(v.size==2)
                val k=URLDecoder.decode(v[0],"UTF-8");val value=URLDecoder.decode(v[1],"UTF-8")
                check(k in setOf("code","state","iss")&&!fields.containsKey(k));fields[k]=value
            }
            val code=fields["code"]?:error("missing code")
            check(fields["state"]==a.state&&code.matches(Regex("^[A-Za-z0-9._~-]{16,512}$"))&&
                (if(profile.issuer==HapiProofBoundSDK.Issuer.PUBLIC_TEST_ONLY)fields["iss"]==profile.issuer.origin
                else !fields.containsKey("iss")||fields["iss"]==profile.issuer.origin))
            j.put("attempt",JSONObject.NULL);save(old,j)
            manager.exchangeJournal(session,a,code,now)
        }
        @Synchronized fun cancel(){val(old,j)=state();j.put("attempt",JSONObject.NULL);save(old,j)}
    }
}
