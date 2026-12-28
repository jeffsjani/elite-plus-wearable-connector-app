package com.hapi.sdk;
import java.nio.file.*;import java.nio.charset.StandardCharsets;import org.json.*;
public final class SDKTest {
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
   if(url.getPath().equals("/token")){check(method.equals("POST"));String form=new String(body,StandardCharsets.UTF_8);check(form.contains("code_verifier=")&&!form.contains("client_secret"));return new HapiMobileSDK.Response(200,new JSONObject().put("token_type","Bearer").put("access_token","fixture-only").put("id_token",cases.getString("valid")).put("expires_in",300).toString().getBytes(StandardCharsets.UTF_8));}
   check(url.toString().equals(HapiMobileSDK.ISSUER+"/jwks"));return new HapiMobileSDK.Response(200,jwks);
  });check(session.subject.equals(subject)&&session.expiresAt==now+300);
  System.out.println("HAPI_ANDROID_SDK_SIGNED_EXCHANGE_PASS");
 }
}
