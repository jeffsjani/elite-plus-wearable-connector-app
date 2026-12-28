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
 public static final class Profile { public final String client,callback; public Profile(String client,String callback)throws Exception{
  URI u=new URI(callback);if(client==null||!client.matches("[a-z][a-z0-9-]{2,80}-staging")||!"https".equals(u.getScheme())||u.getHost()==null||u.getRawUserInfo()!=null||u.getPort()!=-1||u.getRawQuery()!=null||u.getRawFragment()!=null||!u.getRawPath().matches("/[A-Za-z0-9/_-]+")||u.getRawPath().contains("//")||u.getRawPath().endsWith("/"))throw new GeneralSecurityException("profile");this.client=client;this.callback=callback;
 }}
 public static final class Attempt { public final String state,nonce,verifier,challenge;public final long created;public Attempt(String state,String nonce,String verifier,String challenge,long created){this.state=state;this.nonce=nonce;this.verifier=verifier;this.challenge=challenge;this.created=created;} }
 public static final class Prepared {public final Attempt attempt;public final URL url;Prepared(Attempt a,URL u){attempt=a;url=u;}}
 public static final class VerifiedSession {public final String subject,accessToken,idToken;public final long expiresAt;VerifiedSession(String s,String a,String i,long e){subject=s;accessToken=a;idToken=i;expiresAt=e;}}
 public static final class Response {public final int status;public final byte[] data;public Response(int s,byte[] d){status=s;data=d;}}
 public interface Transport {Response send(URL url,String method,byte[] body)throws Exception;}
 private static String b64(byte[] b){return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
 private static byte[] dec(String s)throws Exception{if(s==null||!s.matches("[A-Za-z0-9_-]+"))throw new GeneralSecurityException("encoding");byte[] b=Base64.getUrlDecoder().decode(s);if(!b64(b).equals(s))throw new GeneralSecurityException("encoding");return b;}
 private static String random(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return b64(b);}
 public static String challenge(String v)throws Exception{return b64(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8)));}
 private static String form(Map<String,String> m)throws Exception {StringBuilder b=new StringBuilder();for(Map.Entry<String,String> e:m.entrySet()){if(b.length()>0)b.append('&');b.append(URLEncoder.encode(e.getKey(),"UTF-8")).append('=').append(URLEncoder.encode(e.getValue(),"UTF-8"));}return b.toString();}
 public static Prepared prepare(Profile p,long now)throws Exception {String v=random();Attempt a=new Attempt(random(),random(),v,challenge(v),now);Map<String,String> m=new LinkedHashMap<>();m.put("response_type","code");m.put("client_id",p.client);m.put("redirect_uri",p.callback);m.put("scope","openid profile email");m.put("state",a.state);m.put("nonce",a.nonce);m.put("code_challenge",a.challenge);m.put("code_challenge_method","S256");return new Prepared(a,new URL(ISSUER+"/authorize?"+form(m)));}
 public static Response strictTransport(URL u,String method,byte[] body)throws Exception {
  if(!u.toString().equals(ISSUER+"/token")&&!u.toString().equals(ISSUER+"/jwks"))throw new GeneralSecurityException("endpoint");
  HttpsURLConnection c=(HttpsURLConnection)u.openConnection();try{c.setInstanceFollowRedirects(false);c.setUseCaches(false);c.setConnectTimeout(15000);c.setReadTimeout(15000);c.setRequestMethod(method);c.setRequestProperty("Accept","application/json");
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
  long exp=number(claims,"exp"),iat=number(claims,"iat");if(!ISSUER.equals(text(claims,"iss"))||!audience||(claims.has("azp")&&!p.client.equals(claims.opt("azp")))||!nonce.equals(text(claims,"nonce"))||subject==null||subject.isEmpty()||!subject.equals(text(claims,"sub"))||exp<=now||iat>now+30||iat<now-330||exp>iat+330||(claims.has("nbf")&&number(claims,"nbf")>now+30))throw new GeneralSecurityException("binding");return exp;
 }
 /** Call only after the trusted app adapter atomically consumes the callback. Do not retry ambiguously failed exchanges. */
 public static VerifiedSession exchange(Profile p,Attempt a,String code,String subject,long now,Transport t)throws Exception{
  if(subject==null||subject.isEmpty()||a.created>now||now-a.created>=300||dec(a.state).length!=32||dec(a.nonce).length!=32||!a.verifier.matches("[A-Za-z0-9._~-]{43,128}")||!challenge(a.verifier).equals(a.challenge)||code==null||!code.matches("[A-Za-z0-9._~-]{16,512}"))throw new GeneralSecurityException("attempt");
  Map<String,String> m=new LinkedHashMap<>();m.put("grant_type","authorization_code");m.put("client_id",p.client);m.put("redirect_uri",p.callback);m.put("code",code);m.put("code_verifier",a.verifier);
  Response r=t.send(new URL(ISSUER+"/token"),"POST",form(m).getBytes(StandardCharsets.UTF_8));if(r.status!=200)throw new GeneralSecurityException("transport");JSONObject body=json(r.data);String access=text(body,"access_token"),id=text(body,"id_token");long seconds=number(body,"expires_in");if(!"Bearer".equals(text(body,"token_type"))||access.isEmpty()||access.length()>16384||seconds<1||seconds>330)throw new GeneralSecurityException("token");
  Response jwks=t.send(new URL(ISSUER+"/jwks"),"GET",null);if(jwks.status!=200)throw new GeneralSecurityException("transport");long exp=verifyIDToken(id,jwks.data,p,a.nonce,subject,now);return new VerifiedSession(subject,access,id,Math.min(exp,now+seconds));
 }
 private HapiMobileSDK(){}
}
