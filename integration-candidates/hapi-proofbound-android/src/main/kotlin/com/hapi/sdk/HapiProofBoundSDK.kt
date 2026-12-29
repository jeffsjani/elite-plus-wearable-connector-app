package com.hapi.sdk

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.URL
import java.net.URLEncoder
import java.security.*
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** Isolated staging module. No production endpoints, WebView tokens or existing wearable credentials. */
object HapiProofBoundSDK {
    const val ISSUER = "https://id-staging.hapiinc.com"
    const val PUBLIC_TEST_ISSUER = "https://hapi-native-test-issuer-public-staging.up.railway.app"
    const val ELITE_CALLBACK = "https://native-id-staging.hapiinc.com/native/eliteplus/android/callback"
    private val random=SecureRandom()
    private fun b64(data:ByteArray)=Base64.encodeToString(data,Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun sha(data:ByteArray)=b64(MessageDigest.getInstance("SHA-256").digest(data))
    private fun access(s:String)=s.matches(Regex("^[A-Za-z0-9._~+/-]{1,16384}={0,2}$"))
    private fun refresh(s:String?)=s?.matches(Regex("^hrt_[A-Za-z0-9_-]{43}$"))==true
    private fun subject(s:String)=s.matches(Regex("^[A-Za-z0-9._:-]{1,256}$"))
    private fun scope(s:String)=s.split(" ").toSet()==setOf("openid","profile","email")
    private fun canonicalJwk(x:String,y:String)="""{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}"""
    private fun utf(s:String)=s.toByteArray(Charsets.UTF_8)
    private fun text(j:JSONObject,k:String)=j.get(k) as? String ?: error("invalid response")
    private fun number(j:JSONObject,k:String):Long {
        val n=j.get(k) as? Number ?: error("invalid number")
        val d=n.toDouble();check(d.isFinite()&&d==kotlin.math.floor(d)&&kotlin.math.abs(d)<=9007199254740991.0);return n.toLong()
    }
    private fun json(b:ByteArray):JSONObject {check(b.size<=65536);return JSONObject(String(b,Charsets.UTF_8))}
    private fun form(vararg args:Pair<String,String>)=utf(args.joinToString("&"){URLEncoder.encode(it.first,"UTF-8")+"="+URLEncoder.encode(it.second,"UTF-8")})
    /** No URL string, discovery document, callback, or remote flag can select this public test issuer.
     * Explicit build-time opt-in only. Public authentication remains closed. */
    enum class Issuer(val origin:String) { EXISTING_STAGING(ISSUER), PUBLIC_TEST_ONLY(PUBLIC_TEST_ISSUER) }
    class Profile(client:String,callback:String,certified:Boolean=false,val issuer:Issuer=Issuer.EXISTING_STAGING) {
        val core:HapiMobileSDK.Profile
        init{check(certified&&client=="eliteplus-device-android-staging"&&callback==ELITE_CALLBACK);core=HapiMobileSDK.Profile(client,callback,issuer.origin)}
    }
    // Preserve old staging namespace byte-for-byte; the test issuer has no access to any old session,
    // proof key, callback attempt, cursor or outbox, even if the canonical subject/installed client matches.
    private fun isolated(profile:Profile,base:String)=if(profile.issuer==Issuer.EXISTING_STAGING)base else base+"|issuer="+profile.issuer.origin
    internal fun vaultScope(profile:Profile,member:String,proof:Proof):String { check(subject(member));return sha(utf(isolated(profile,profile.core.client+"|"+member+"|"+proof.thumbprint))) }
    internal fun signingKeyAlias(profile:Profile,member:String):String { check(subject(member));return "hapi.staging.proof.v2."+sha(utf(isolated(profile,profile.core.client+"|"+member))) }
    interface SigningKey {
        val publicKey:ECPublicKey
        /** DER ECDSA signature, converted into JOSE R||S by the proof builder. */
        fun sign(message:ByteArray):ByteArray
    }
    private fun fixed(v:ByteArray):ByteArray {
        require(v.isNotEmpty()&&v.size<=33)
        val b=if(v.size==33){require(v[0]==0.toByte());v.copyOfRange(1,33)} else v
        return ByteArray(32).also{b.copyInto(it,32-b.size)}
    }
    internal fun derToJose(der:ByteArray):ByteArray {
        // P-256 DER signatures are at most 72 bytes and use a short form length.
        check(der.size in 8..72&&der[0]==0x30.toByte()&&der[1].toInt()==der.size-2)
        var i=2
        fun integer():ByteArray{
            check(i+2<=der.size&&der[i++]==2.toByte())
            val len=der[i++].toInt();check(len in 1..33&&i+len<=der.size)
            val v=der.copyOfRange(i,i+len);i+=len
            check((v[0].toInt() and 128)==0&&!(len>1&&v[0]==0.toByte()&&(v[1].toInt() and 128)==0))
            return fixed(v)
        }
        val a=integer();val b=integer();check(i==der.size);return a+b
    }
    class Proof(private val key:SigningKey) {
        private val x=b64(fixed(key.publicKey.w.affineX.toByteArray()))
        private val y=b64(fixed(key.publicKey.w.affineY.toByteArray()))
        val thumbprint=sha(utf(canonicalJwk(x,y)))
        fun publicJwk()=JSONObject(canonicalJwk(x,y))
        fun make(method:String,path:String,token:String?=null,now:Long=System.currentTimeMillis()/1000,issuer:Issuer=Issuer.EXISTING_STAGING):String {
            check((method=="POST"&&path=="/token"&&token==null)||(method=="GET"&&path=="/userinfo"&&token!=null)||(method=="POST"&&path=="/health/v1/ingest"&&token!=null))
            check(now>0)
            val h=JSONObject().put("typ","dpop+jwt").put("alg","ES256").put("jwk",publicJwk())
            val p=JSONObject().put("htm",method).put("htu",issuer.origin+path).put("jti",b64(ByteArray(24).also(random::nextBytes))).put("iat",now)
            if(token!=null){check(access(token));p.put("ath",sha(utf(token)))}
            val data=b64(utf(h.toString()))+"."+b64(utf(p.toString()))
            return data+"."+b64(derToJose(key.sign(utf(data))))
        }
        fun signWipe(raw:ByteArray):String {check(raw.size<=4096);return b64(derToJose(key.sign(utf("hapi-native-wipe-v2\n")+raw)))}
    }
    class AndroidKey private constructor(private val alias:String,private val store:KeyStore):SigningKey {
        private val privateKey=store.getKey(alias,null) as PrivateKey
        override val publicKey=store.getCertificate(alias).publicKey as ECPublicKey
        override fun sign(message:ByteArray)=Signature.getInstance("SHA256withECDSA").run {initSign(privateKey);update(message);sign()}
        fun removeAfterAcknowledgment(){store.deleteEntry(alias)}
        companion object {
            fun open(profile:Profile,expectedSubject:String,allowNewEnrollment:Boolean=false):AndroidKey {
                check(subject(expectedSubject))
                val alias=signingKeyAlias(profile,expectedSubject)
                val ks=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
                if(!ks.containsAlias(alias)){
                    check(allowNewEnrollment){"proof key unavailable"}
                    val g=KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,"AndroidKeyStore")
                    g.initialize(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256)
                        .setUserAuthenticationRequired(false).build());g.generateKeyPair()
                }
                val key=ks.getKey(alias,null) as PrivateKey
                val info=KeyFactory.getInstance(key.algorithm,"AndroidKeyStore").getKeySpec(key,KeyInfo::class.java)
                // Fail closed if key lacks hardware protection. This is not remote attestation.
                @Suppress("DEPRECATION")
                val hardware=if(Build.VERSION.SDK_INT>=31) info.securityLevel==KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT||info.securityLevel==KeyProperties.SECURITY_LEVEL_STRONGBOX else info.isInsideSecureHardware
                check(hardware){"hardware proof key unavailable"}
                return AndroidKey(alias,ks)
            }
        }
    }
    internal fun journalScope(profile:Profile,member:String,proof:Proof):String {
        check(subject(member));return sha(utf(isolated(profile,"hapi-health-outbox-v1|"+profile.core.client+"|"+member+"|"+proof.thumbprint)))
    }
    class Session internal constructor(internal val client:String,internal val subject:String,internal val thumb:String,
                  internal val access:String,internal val refresh:String?,internal val expires:Long,internal val issuer:Issuer=Issuer.EXISTING_STAGING) {
        val requiresReauthentication get()=refresh==null
        override fun toString()="HAPI proof-bound session (redacted)"
        internal fun encode()=JSONObject().put("client",client).put("subject",subject).put("thumb",thumb)
            .put("access",access).put("refresh",refresh ?: JSONObject.NULL).put("expires",expires).put("issuer",issuer.origin).toString()
        companion object {internal fun decode(raw:String):Session {
            val j=JSONObject(raw);val origin=if(j.has("issuer"))text(j,"issuer") else ISSUER
            val issuer=Issuer.entries.singleOrNull{it.origin==origin}?:error("invalid session issuer")
            return Session(text(j,"client"),text(j,"subject"),text(j,"thumb"),text(j,"access"),if(j.isNull("refresh"))null else text(j,"refresh"),number(j,"expires"),issuer)
        }}
    }
    interface Store {fun load():Session?;fun save(s:Session);fun remove()}
    class Vault(context:Context,profile:Profile,expectedSubject:String,proof:Proof):Store {
        private val scope=vaultScope(profile,expectedSubject,proof)
        private val issuer=profile.issuer
        private val alias="hapi.staging.proof.session.v2."+scope
        private val prefs=context.applicationContext.getSharedPreferences("hapi_staging_proof_sessions_v2",Context.MODE_PRIVATE)
        init{check(subject(expectedSubject))}
        private fun ks()=KeyStore.getInstance("AndroidKeyStore").apply{load(null)}
        private fun key(create:Boolean):SecretKey {
            val k=ks();if(k.containsAlias(alias))return k.getKey(alias,null) as SecretKey
            check(create);val g=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
            g.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build());return g.generateKey()
        }
        override fun load():Session?{
            val raw=prefs.getString(scope,null)?:return null;val b=Base64.decode(raw,Base64.NO_WRAP);check(b.size in 29..70000)
            val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,b.copyOfRange(0,12)));c.updateAAD(utf(scope))
            return Session.decode(String(c.doFinal(b.copyOfRange(12,b.size)),Charsets.UTF_8)).also{check(it.issuer==issuer)}
        }
        override fun save(s:Session){
            check(s.issuer==issuer)
            val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,key(true));c.updateAAD(utf(scope));val sealed=c.doFinal(utf(s.encode()));check(c.iv.size==12)
            check(prefs.edit().putString(scope,Base64.encodeToString(c.iv+sealed,Base64.NO_WRAP)).commit())
        }
        override fun remove(){check(prefs.edit().remove(scope).commit());val k=ks();if(k.containsAlias(alias))k.deleteEntry(alias)}
    }
    data class Response(val status:Int,val bytes:ByteArray)
    fun interface Transport{fun send(path:String,method:String,headers:Map<String,String>,body:ByteArray?):Response}
    internal fun endpoint(issuer:Issuer,path:String):URL{
        check(path in listOf("/token","/jwks","/userinfo","/health/v1/ingest","/.well-known/openid-configuration"))
        check(path!="/.well-known/openid-configuration"||issuer==Issuer.PUBLIC_TEST_ONLY)
        return URL(issuer.origin+path)
    }
    private fun transportFor(issuer:Issuer)=Transport{path,method,headers,body->
        val c=endpoint(issuer,path).openConnection() as HttpsURLConnection
        try{
            c.instanceFollowRedirects=false;c.useCaches=false;c.connectTimeout=15000;c.readTimeout=30000;c.requestMethod=method
            headers.forEach{(k,v)->c.setRequestProperty(k,v)}
            if(body!=null){c.doOutput=true;c.setFixedLengthStreamingMode(body.size);c.outputStream.use{it.write(body)}}
            val status=c.responseCode;check(status==200);val out=ByteArrayOutputStream()
            c.inputStream.use{input->val b=ByteArray(4096);while(true){val n=input.read(b);if(n<0)break;check(out.size()+n<=65536);out.write(b,0,n)}};Response(status,out.toByteArray())
        }finally{c.disconnect()}
    }
    val strictTransport=transportFor(Issuer.EXISTING_STAGING)
    class Manager(private val profile:Profile,private val expectedSubject:String,private val proof:Proof,private val store:Store,
                  private val transport:Transport=transportFor(profile.issuer)){
        private var discoveryVerified=false
        init{check(subject(expectedSubject))}
        @Synchronized fun prepare(now:Long=System.currentTimeMillis()/1000):HapiMobileSDK.Prepared {
            store.load()?.let(::checkBinding)
            ensureDiscovery(now);return HapiMobileSDK.prepare(profile.core,now)
        }
        private fun request(path:String,method:String,token:String?,body:ByteArray?,isForm:Boolean,now:Long):JSONObject{
            val h=linkedMapOf("Accept" to "application/json")
            if(path!="/jwks"&&path!="/.well-known/openid-configuration")h["DPoP"]=proof.make(method,path,token,now,profile.issuer)
            else check(method=="GET"&&token==null&&body==null)
            if(token!=null)h["Authorization"]="DPoP $token"
            if(body!=null)h["Content-Type"]=if(isForm)"application/x-www-form-urlencoded" else "application/json"
            val out=transport.send(path,method,h,body);check(out.status==200);return json(out.bytes)
        }
        private fun ensureDiscovery(now:Long){
            // Keep the old staging path unchanged. The opted-in public test path requires exact metadata
            // before its first token/resource operation. Metadata is never used to choose transport URLs.
            if(profile.issuer==Issuer.EXISTING_STAGING||discoveryVerified)return
            val meta=request("/.well-known/openid-configuration","GET",null,null,false,now)
            val base=profile.issuer.origin
            check(text(meta,"issuer")==base&&text(meta,"authorization_endpoint")==base+"/authorize"&&
                text(meta,"token_endpoint")==base+"/token"&&text(meta,"jwks_uri")==base+"/jwks"&&
                text(meta,"userinfo_endpoint")==base+"/userinfo"&&meta.get("authorization_response_iss_parameter_supported")==true)
            discoveryVerified=true
        }
        private fun info(token:String,now:Long){check(text(request("/userinfo","GET",token,null,false,now),"sub")==expectedSubject)}
        private fun checkBinding(r:Session){
            check(r.issuer==profile.issuer&&r.client==profile.core.client&&r.subject==expectedSubject&&r.thumb==proof.thumbprint&&access(r.access)&&(r.refresh==null||refresh(r.refresh)))
        }
        private fun current():Session{
            val r=store.load()?:error("reauthenticate");checkBinding(r);return r
        }
        private fun parse(j:JSONObject,now:Long):Session {
            val a=text(j,"access_token");val r=text(j,"refresh_token");val ttl=number(j,"expires_in")
            check(text(j,"token_type")=="DPoP"&&access(a)&&refresh(r)&&ttl in 1..330)
            return Session(profile.core.client,expectedSubject,proof.thumbprint,a,r,now+ttl,profile.issuer)
        }
        /** Call only after the trusted app callback atomically consumed state. */
        @Synchronized fun exchange(a:HapiMobileSDK.Attempt,code:String,now:Long=System.currentTimeMillis()/1000){
            check(a.created<=now&&now-a.created<300&&a.state.matches(Regex("^[A-Za-z0-9_-]{43}$"))&&a.nonce.matches(Regex("^[A-Za-z0-9_-]{43}$"))&&
                a.verifier.matches(Regex("^[A-Za-z0-9._~-]{43,128}$"))&&HapiMobileSDK.challenge(a.verifier)==a.challenge&&code.matches(Regex("^[A-Za-z0-9._~-]{16,512}$")))
            store.load()?.let(::checkBinding)
            ensureDiscovery(now)
            val j=request("/token","POST",null,form("grant_type" to "authorization_code","client_id" to profile.core.client,"redirect_uri" to profile.core.callback,
                "code" to code,"code_verifier" to a.verifier),true,now);val r=parse(j,now)
            val jwks=request("/jwks","GET",null,null,false,now)
            val exp=HapiMobileSDK.verifyIDToken(text(j,"id_token"),utf(jwks.toString()),profile.core,a.nonce,expectedSubject,now)
            info(r.access,now);store.save(Session(r.client,r.subject,r.thumb,r.access,r.refresh,minOf(exp,r.expires),r.issuer))
        }
        @Synchronized fun renew(now:Long=System.currentTimeMillis()/1000){
            val old=current();val token=old.refresh?:error("reauthenticate")
            ensureDiscovery(now)
            store.save(Session(old.client,old.subject,old.thumb,old.access,null,old.expires,old.issuer))
            val j=request("/token","POST",null,form("grant_type" to "refresh_token","client_id" to old.client,"refresh_token" to token),true,now)
            val next=parse(j,now);check(next.refresh!=token&&scope(text(j,"scope")));info(next.access,now);store.save(next)
        }
        @Synchronized fun ingest(batch:ByteArray,now:Long=System.currentTimeMillis()/1000):String{
            check(batch.size<=800000)
            val j=JSONObject(String(batch,Charsets.UTF_8));check(j.keys().asSequence().toSet()==setOf("batchId","stream","prior","next","mode","upsertions","deletions"))
            val r=current();check(r.refresh!=null&&r.expires>now)
            ensureDiscovery(now)
            val resp=request("/health/v1/ingest","POST",r.access,batch,false,now);val status=text(resp,"status")
            check(status in setOf("accepted","resnapshot_required")&&resp.get("duplicate") is Boolean);return status
        }
        @Synchronized internal fun acceptsJournal(scope:String)=scope==journalScope(profile,expectedSubject,proof)
        @Synchronized internal fun exchangeJournal(scope:String,a:HapiMobileSDK.Attempt,code:String,now:Long){
            check(acceptsJournal(scope));exchange(a,code,now)
        }
        @Synchronized internal fun ingestJournal(scope:String,batch:ByteArray,now:Long):String {
            check(scope==journalScope(profile,expectedSubject,proof));return ingest(batch,now)
        }
        @Synchronized fun clearLocalSession(){store.load()?.let(::checkBinding);store.remove()}
        @Synchronized fun requiresReauthentication()=current().requiresReauthentication
    }
}
