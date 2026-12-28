package com.hapi.eliteplus.connector;
import android.content.Context;
import com.hapi.sdk.HapiMobileSDK;
import java.net.URL;

// Native-only, default-disabled by the original staging metadata. Never exposes tokens to Capacitor.
final class HapiSDKCoordinator {
 static URL prepare(Context c)throws Exception {
  String callback=HapiCallbackIngress.callback(c);if(callback==null)throw new IllegalStateException("staging disabled");
  HapiMobileSDK.Profile p=new HapiMobileSDK.Profile("eliteplus-android-staging",callback);
  HapiMobileSDK.Prepared r=HapiMobileSDK.prepare(p,System.currentTimeMillis()/1000);
  HapiMobileSDK.Attempt a=r.attempt;
  if(!HapiCallbackIngress.prepare(c,new HapiNativeCallback.Attempt(p.client,p.callback,a.state,a.nonce,a.verifier,a.challenge,a.created*1000)))throw new IllegalStateException("pending attempt");
  return r.url;
 }
 static HapiMobileSDK.VerifiedSession exchangeReturningMember(Context c,String expectedCanonicalSubject)throws Exception {
  String callback=HapiCallbackIngress.callback(c);HapiNativeCallback.Code accepted=HapiCallbackIngress.take(c);
  if(callback==null||accepted==null)throw new IllegalStateException("callback unavailable");
  HapiNativeCallback.Attempt a=accepted.attempt;
  return HapiMobileSDK.exchange(new HapiMobileSDK.Profile(a.client,a.callback),new HapiMobileSDK.Attempt(a.state,a.nonce,a.verifier,a.challenge,a.createdAt/1000),accepted.code,expectedCanonicalSubject,System.currentTimeMillis()/1000,HapiMobileSDK::strictTransport);
 }
}
