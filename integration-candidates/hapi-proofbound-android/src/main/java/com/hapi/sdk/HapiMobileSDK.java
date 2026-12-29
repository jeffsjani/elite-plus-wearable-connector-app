package com.hapi.sdk;
import org.json.*;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.RSAPublicKeySpec;
import java.math.BigInteger;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

/** Staging-only native public-client SDK. Java library usable from Kotlin. */
public final class HapiMobileSDK {
 public static final String ISSUER="https://id-staging.hapiinc.com";
 static final String PUBLIC_TEST_ISSUER="https://hapi-native-test-issuer-public-staging.up.railway.app";
 public static final class Profile { public final String client,callback; final String issuer; public Profile(String client,String callback)throws Exception{this(client,callback,ISSUER);}
 Profile(String client,String callback,String issuer)throws Exception{
  if(!ISSUER.equals(issuer)&&!PUBLIC_TEST_ISSUER.equals(issuer))throw new GeneralSecurityException("issuer");
  if(PUBLIC_TEST_ISSUER.equals(issuer)&&(!"eliteplus-device-android-staging".equals(client)||!"https://native-id-staging.hapiinc.com/native/eliteplus/android/callback".equals(callback)))throw new GeneralSecurityException("test profile");
  this.issuer=issuer;
  URI u=new URI(callback);if(client==null||!client.matches("[a-z][a-z0-9-]{2,80}-staging")||!"https".equals(u.getScheme())||u.getHost()==null||u.getRawUserInfo()!=null||u.getPort()!=-1||u.getRawQuery()!=null||u.getRawFragment()!=null||!u.getRawPath().matches("/[A-Za-z0-9/_-]+")||u.getRawPath().contains("//")||u.getRawPath().endsWith("/"))throw new GeneralSecurityException("profile");this.client=client;this.callback=callback;
 }}
 public static final class Attempt { public final String state,nonce,verifier,challenge;public final long created;public Attempt(String state,String nonce,String verifier,String challenge,long created){this.state=state;this.nonce=nonce;this.verifier=verifier;this.challenge=challenge;this.created=created;} }
 public static final class Prepared {public final Attempt attempt;public final URL url;Prepared(Attempt a,URL u){attempt=a;url=u;}}
 public static final class VerifiedSession {public final String subject,accessToken,idToken;private final String refreshToken;public final long expiresAt;VerifiedSession(String s,String a,String i,long e,String r){subject=s;accessToken=a;idToken=i;expiresAt=e;refreshToken=r;}}
 public static final class Response {public final int status;public final byte[] data;public Response(int s,byte[] d){status=s;data=d;}}
 public interface Transport {Response send(URL url,String method,byte[] body)throws Exception;}
 private static String b64(byte[] b){return android.util.Base64.encodeToString(b,android.util.Base64.URL_SAFE|android.util.Base64.NO_PADDING|android.util.Base64.NO_WRAP);}
 private static byte[] dec(String s)throws Exception{if(s==null||!s.matches("[A-Za-z0-9_-]+"))throw new GeneralSecurityException("encoding");byte[] b=android.util.Base64.decode(s,android.util.Base64.URL_SAFE|android.util.Base64.NO_PADDING|android.util.Base64.NO_WRAP);if(!b64(b).equals(s))throw new GeneralSecurityException("encoding");return b;}
 private static String random(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return b64(b);}
 public static String challenge(String v)throws Exception{return b64(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8)));}
 private static String form(Map<String,String> m)throws Exception {StringBuilder b=new StringBuilder();for(Map.Entry<String,String> e:m.entrySet()){if(b.length()>0)b.append('&');b.append(URLEncoder.encode(e.getKey(),"UTF-8")).append('=').append(URLEncoder.encode(e.getValue(),"UTF-8"));}return b.toString();}
 public static Prepared prepare(Profile p,long now)throws Exception {String v=random();Attempt a=new Attempt(random(),random(),v,challenge(v),now);Map<String,String> m=new LinkedHashMap<>();m.put("response_type","code");m.put("client_id",p.client);m.put("redirect_uri",p.callback);m.put("scope","openid profile email");m.put("state",a.state);m.put("nonce",a.nonce);m.put("code_challenge",a.challenge);m.put("code_challenge_method","S256");return new Prepared(a,new URL(p.issuer+"/authorize?"+form(m)));}
 public static Response strictTransport(URL u,String method,byte[] body)throws Exception {return strictSessionTransport(u,method,body,null);}
 public static Response strictSessionTransport(URL u,String method,byte[] body,String bearer)throws Exception {
  if(!u.toString().equals(ISSUER+"/token")&&!u.toString().equals(ISSUER+"/jwks")&&!u.toString().equals(ISSUER+"/userinfo"))throw new GeneralSecurityException("endpoint");
  HttpsURLConnection c=(HttpsURLConnection)u.openConnection();try{c.setInstanceFollowRedirects(false);c.setUseCaches(false);c.setConnectTimeout(15000);c.setReadTimeout(15000);c.setRequestMethod(method);c.setRequestProperty("Accept","application/json");
  if(bearer!=null){if(!u.toString().equals(ISSUER+"/userinfo")||!validAccess(bearer))throw new GeneralSecurityException("bearer");c.setRequestProperty("Authorization","Bearer "+bearer);}
  if(body!=null){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/x-www-form-urlencoded");c.setFixedLengthStreamingMode(body.length);try(OutputStream o=c.getOutputStream()){o.write(body);}}
  int code=c.getResponseCode();if(code!=200)throw new GeneralSecurityException("transport");try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[4096];for(int n;(n=in.read(b))!=-1;){if(out.size()+n>65536)throw new GeneralSecurityException("response");out.write(b,0,n);}return new Response(code,out.toByteArray());}
  }finally{c.disconnect();}
 }
 private static JSONObject json(byte[] b)throws Exception{if(b==null||b.length>65536)throw new GeneralSecurityException("response");return new JSONObject(new String(b,StandardCharsets.UTF_8));}
 private static long number(JSONObject j,String k)throws Exception{Object n=j.get(k);if(!(n instanceof Number))throw new GeneralSecurityException("claim");double d=((Number)n).doubleValue();if(!Double.isFinite(d)||d!=Math.rint(d)||Math.abs(d)>9007199254740991d)throw new GeneralSecurityException("claim");return ((Number)n).longValue();}
 private static String text(JSONObject j,String k)throws Exception{Object s=j.get(k);if(!(s instanceof String))throw new GeneralSecurityException("claim");return (String)s;}
 public static long verifyIDToken(String token,byte[] jwks,Profile p,String nonce,String subject,long now)throws Exception{
  if(token==null||token.length()>24000)throw new GeneralSecurityException("token");String[] s=token.split("\\.",-1);if(s.length!=3)throw new GeneralSecurityException("token");
  JSONObject h=json(dec(s[0])),claims=json(dec(s[1]));if(!"RS256".equals(text(h,"alg"))||h.has("jku")||h.has("jwk")||h.has("x5u")||h.has("crit"))throw new GeneralSecurityException("header");
  String kid=text(h,"kid");if(kid.isEmpty()||kid.length()>128)throw new GeneralSecurityException("kid");JSONArray keys=json(jwks).getJSONArray("keys");if(keys.length()>20)throw new GeneralSecurityException("keys");JSONObject k=null;for(int i=0;i<keys.length();i++){JSONObject v=keys.getJSONObject(i);if(kid.equals(v.opt("kid"))){if(k!=null)throw new GeneralSecurityException("duplicate kid");k=v;}}
  if(k==null||!"RSA".equals(k.opt("kty"))||(k.has("alg")&&!"RS256".equals(k.opt("alg")))||(k.has("use")&&!"sig".equals(k.opt("use"))))throw new GeneralSecurityException("key");
  byte[] n=dec(text(k,"n")),e=dec(text(k,"e"));BigInteger modulus=new BigInteger(1,n),exponent=new BigInteger(1,e);if(modulus.bitLength()<2048||modulus.bitLength()>4096||e.length>8)throw new GeneralSecurityException("key");
  PublicKey pub=KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus,exponent));Signature verifier=Signature.getInstance("SHA256withRSA");verifier.initVerify(pub);verifier.update((s[0]+"."+s[1]).getBytes(StandardCharsets.UTF_8));if(!verifier.verify(dec(s[2])))throw new GeneralSecurityException("signature");
  Object aud=claims.get("aud");boolean audience=p.client.equals(aud)||(aud instanceof JSONArray&&((JSONArray)aud).length()==1&&p.client.equals(((JSONArray)aud).get(0)));
  long exp=number(claims,"exp"),iat=number(claims,"iat");if(!p.issuer.equals(text(claims,"iss"))||!audience||(claims.has("azp")&&!p.client.equals(claims.opt("azp")))||!nonce.equals(text(claims,"nonce"))||subject==null||subject.isEmpty()||!subject.equals(text(claims,"sub"))||exp<=now||iat>now+30||iat<now-330||exp>iat+330||(claims.has("nbf")&&number(claims,"nbf")>now+30))throw new GeneralSecurityException("binding");return exp;
 }
 /** Call only after the trusted app adapter atomically consumes the callback. Do not retry ambiguously failed exchanges. */
 public static VerifiedSession exchange(Profile p,Attempt a,String code,String subject,long now,Transport t)throws Exception{
  if(!ISSUER.equals(p.issuer)||subject==null||subject.isEmpty()||a.created>now||now-a.created>=300||dec(a.state).length!=32||dec(a.nonce).length!=32||!a.verifier.matches("[A-Za-z0-9._~-]{43,128}")||!challenge(a.verifier).equals(a.challenge)||code==null||!code.matches("[A-Za-z0-9._~-]{16,512}"))throw new GeneralSecurityException("attempt");
  Map<String,String> m=new LinkedHashMap<>();m.put("grant_type","authorization_code");m.put("client_id",p.client);m.put("redirect_uri",p.callback);m.put("code",code);m.put("code_verifier",a.verifier);
  Response r=t.send(new URL(ISSUER+"/token"),"POST",form(m).getBytes(StandardCharsets.UTF_8));if(r.status!=200)throw new GeneralSecurityException("transport");JSONObject body=json(r.data);String access=text(body,"access_token"),id=text(body,"id_token");long seconds=number(body,"expires_in");if(!"Bearer".equals(text(body,"token_type"))||access.isEmpty()||access.length()>16384||seconds<1||seconds>330)throw new GeneralSecurityException("token");
  Response jwks=t.send(new URL(ISSUER+"/jwks"),"GET",null);if(jwks.status!=200)throw new GeneralSecurityException("transport");long exp=verifyIDToken(id,jwks.data,p,a.nonce,subject,now);String refresh=body.has("refresh_token")?text(body,"refresh_token"):null;if(refresh!=null&&!validRefresh(refresh))throw new GeneralSecurityException("refresh response");return new VerifiedSession(subject,access,id,Math.min(exp,now+seconds),refresh);
 }

 private static boolean validRefresh(String s){return s!=null&&s.matches("hrt_[A-Za-z0-9_-]{43}");}
 private static boolean validAccess(String s){return s!=null&&s.matches("[A-Za-z0-9._~+/-]{1,16384}={0,2}");}
 public interface SessionTransport{Response send(URL url,String method,byte[] body,String bearer)throws Exception;}
 public static final class Binding {
  public final String client,subject,installation;
  public Binding(Profile p,String subject,String installation)throws Exception{
   if(!ISSUER.equals(p.issuer)||subject==null||!subject.matches("[A-Za-z0-9._:-]{1,256}")||installation==null||!installation.matches("[A-Za-z0-9_-]{16,128}"))throw new GeneralSecurityException("binding");
   client=p.client;this.subject=subject;this.installation=installation;
  }
  public String key()throws Exception{return challenge(client+"|"+subject+"|"+installation);}
 }
 public static final class SessionRecord {
  public final String accessToken;public final long expiresAt;private final String refreshToken,bindingKey;
  SessionRecord(String k,String a,long e,String r){bindingKey=k;accessToken=a;expiresAt=e;refreshToken=r;}
  public boolean requiresReauthentication(){return refreshToken==null;}
  public String encode()throws Exception{return new JSONObject().put("key",bindingKey).put("access",accessToken).put("expires",expiresAt).put("refresh",refreshToken==null?JSONObject.NULL:refreshToken).toString();}
  public static SessionRecord decode(String s)throws Exception{JSONObject j=new JSONObject(s);String r=j.isNull("refresh")?null:text(j,"refresh");String a=text(j,"access");if(!validAccess(a)||(r!=null&&!validRefresh(r)))throw new GeneralSecurityException("store");return new SessionRecord(text(j,"key"),a,number(j,"expires"),r);}
 }
 public interface SessionStore{SessionRecord load()throws Exception;void save(SessionRecord r)throws Exception;void remove()throws Exception;}
 private static void verifyUserInfo(String token,String subject,SessionTransport t)throws Exception{
  if(!validAccess(token))throw new GeneralSecurityException("access");
  Response res=t.send(new URL(ISSUER+"/userinfo"),"GET",null,token);if(res.status!=200||!subject.equals(text(json(res.data),"sub")))throw new GeneralSecurityException("subject");
 }
 /** One manager per installation binding; no retry of an ambiguous rotation. */
 public static final class SessionManager{
  private final Binding binding;private final SessionStore store;private final String key;
  public SessionManager(Binding b,SessionStore s)throws Exception{binding=b;store=s;key=b.key();}
  public synchronized SessionRecord current()throws Exception{SessionRecord r=store.load();if(r!=null&&!key.equals(r.bindingKey))throw new GeneralSecurityException("binding");return r;}
  public synchronized void adopt(VerifiedSession s,long now,SessionTransport t)throws Exception{
   if(!binding.subject.equals(s.subject)||s.expiresAt<=now||!validRefresh(s.refreshToken))throw new GeneralSecurityException("session");
   verifyUserInfo(s.accessToken,binding.subject,t);store.save(new SessionRecord(key,s.accessToken,s.expiresAt,s.refreshToken));
  }
  public synchronized SessionRecord renew(long now,SessionTransport t)throws Exception{
   SessionRecord old=current();if(old==null||!validRefresh(old.refreshToken))throw new GeneralSecurityException("reauthentication");
   store.save(new SessionRecord(key,old.accessToken,old.expiresAt,null));
   Map<String,String> m=new LinkedHashMap<>();m.put("grant_type","refresh_token");m.put("client_id",binding.client);m.put("refresh_token",old.refreshToken);
   Response res=t.send(new URL(ISSUER+"/token"),"POST",form(m).getBytes(StandardCharsets.UTF_8),null);if(res.status!=200)throw new GeneralSecurityException("transport");
   JSONObject j=json(res.data);String access=text(j,"access_token"),next=text(j,"refresh_token");long ttl=number(j,"expires_in");Set<String> scopes=new HashSet<>(Arrays.asList(text(j,"scope").split(" ")));
   if(!"Bearer".equals(text(j,"token_type"))||!validAccess(access)||!validRefresh(next)||next.equals(old.refreshToken)||ttl<1||ttl>330||!scopes.equals(new HashSet<>(Arrays.asList("openid","profile","email"))))throw new GeneralSecurityException("response");
   verifyUserInfo(access,binding.subject,t);SessionRecord record=new SessionRecord(key,access,now+ttl,next);store.save(record);return record;
  }
  public synchronized void clear()throws Exception{store.remove();}
 }
 private HapiMobileSDK(){}
}
