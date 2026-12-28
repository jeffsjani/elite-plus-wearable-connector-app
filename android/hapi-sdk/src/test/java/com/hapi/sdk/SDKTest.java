package com.hapi.sdk;
import java.nio.file.*;import java.nio.charset.StandardCharsets;import org.json.*;
public final class SDKTest {
 static HapiMobileSDK.Response response(JSONObject o){return new HapiMobileSDK.Response(200,o.toString().getBytes(StandardCharsets.UTF_8));}
 static final class MemoryStore implements HapiMobileSDK.SessionStore{
  HapiMobileSDK.SessionRecord record;
  public HapiMobileSDK.SessionRecord load(){return record;}
  public void save(HapiMobileSDK.SessionRecord r)throws Exception{record=HapiMobileSDK.SessionRecord.decode(r.encode());}
  public void remove(){record=null;}
 }
 static void check(boolean b){if(!b)throw new AssertionError("SDK assertion");}
 public static void main(String[] args)throws Exception{
  JSONObject v=new JSONObject(new String(Files.readAllBytes(Paths.get(args[0])),StandardCharsets.UTF_8)),cases=v.getJSONObject("cases").getJSONObject("android");
  byte[] jwks=v.getJSONObject("jwks").toString().getBytes(StandardCharsets.UTF_8);
  long now=v.getLong("now");String nonce=v.getString("nonce"),subject=v.getString("subject");
  HapiMobileSDK.Profile p=new HapiMobileSDK.Profile("eliteplus-android-staging","https://cert.example.invalid/android/callback");
  HapiMobileSDK.Attempt a=new HapiMobileSDK.Attempt(v.getString("state"),nonce,v.getString("verifier"),v.getString("challenge"),now);
  HapiMobileSDK.Prepared b=HapiMobileSDK.prepare(p,now);check(b.url.getHost().equals("id-staging.hapiinc.com"));check(!b.attempt.state.equals(b.attempt.nonce));
  check(HapiMobileSDK.verifyIDToken(cases.getString("valid"),jwks,p,nonce,subject,now)==now+300);
  for(String label:cases.keySet()){if(label.equals("valid"))continue;boolean denied=false;try{HapiMobileSDK.verifyIDToken(cases.getString(label),jwks,p,nonce,subject,now);}catch(Exception e){denied=true;}check(denied);}
  HapiMobileSDK.VerifiedSession session=HapiMobileSDK.exchange(p,a,"abcdefghijklmnop",subject,now,(url,method,body)->{
   if(url.getPath().equals("/token")){check(method.equals("POST"));String form=new String(body,StandardCharsets.UTF_8);check(form.contains("code_verifier=")&&!form.contains("client_secret"));return new HapiMobileSDK.Response(200,new JSONObject().put("token_type","Bearer").put("access_token","fixture-only").put("id_token",cases.getString("valid")).put("expires_in",300).put("refresh_token","hrt_"+"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa").toString().getBytes(StandardCharsets.UTF_8));}
   check(url.toString().equals(HapiMobileSDK.ISSUER+"/jwks"));return new HapiMobileSDK.Response(200,jwks);
  });check(session.subject.equals(subject)&&session.expiresAt==now+300);
  HapiMobileSDK.Binding binding=new HapiMobileSDK.Binding(p,subject,"device_fixture_001");
  MemoryStore store=new MemoryStore();
  HapiMobileSDK.SessionManager manager=new HapiMobileSDK.SessionManager(binding,store);
  HapiMobileSDK.SessionTransport userInfo=(url,method,body,bearer)->{check(url.getPath().equals("/userinfo")&&bearer!=null);return response(new JSONObject().put("sub",subject));};
  manager.adopt(session,now,userInfo);
  HapiMobileSDK.SessionRecord next=manager.renew(now+10,(url,method,body,bearer)->{
   if(url.getPath().equals("/userinfo"))return userInfo.send(url,method,body,bearer);
   check(store.record.requiresReauthentication()&&bearer==null&&new String(body,StandardCharsets.UTF_8).contains("grant_type=refresh_token"));
   return response(new JSONObject().put("token_type","Bearer").put("access_token","new-access").put("refresh_token","hrt_"+"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").put("expires_in",300).put("scope","openid profile email"));
  });check(next.accessToken.equals("new-access")&&!next.requiresReauthentication());
  boolean failed=false;try{manager.renew(now+20,(u,m,d,bearer)->{throw new java.io.IOException("timeout");});}catch(Exception e){failed=true;}check(failed&&store.record.requiresReauthentication());
  HapiMobileSDK.SessionManager restarted=new HapiMobileSDK.SessionManager(binding,store);failed=false;
  try{restarted.renew(now+21,(u,m,d,bearer)->{throw new AssertionError("old token retried");});}catch(Exception e){failed=true;}check(failed);
  restarted.clear();check(store.record==null);failed=false;
  try{restarted.adopt(session,now,(u,m,d,bearer)->response(new JSONObject().put("sub","other")));}catch(Exception e){failed=true;}check(failed&&store.record==null);
  System.out.println("HAPI_ANDROID_SDK_SIGNED_EXCHANGE_AND_SESSION_PASS");
 }
}
