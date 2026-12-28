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

// Dedicated staging vault. Never reads/writes the existing login or wearable credentials.
// Do not enable native-session adoption until the signed-device gate has passed.
final class HapiSessionVault implements HapiMobileSDK.SessionStore {
 private final android.content.SharedPreferences prefs;private final String scope,alias;
 HapiSessionVault(Context c,HapiMobileSDK.Binding b)throws Exception{
  scope=b.key();alias="hapi.staging.native.session."+scope;
  prefs=c.getApplicationContext().getSharedPreferences("hapi_staging_native_sessions_v1",Context.MODE_PRIVATE);
 }
 private javax.crypto.SecretKey key(boolean create)throws Exception{
  java.security.KeyStore ks=java.security.KeyStore.getInstance("AndroidKeyStore");ks.load(null);
  if(ks.containsAlias(alias))return (javax.crypto.SecretKey)ks.getKey(alias,null);
  if(!create)throw new java.security.GeneralSecurityException("vault unavailable");
  javax.crypto.KeyGenerator g=javax.crypto.KeyGenerator.getInstance("AES","AndroidKeyStore");
  g.init(new android.security.keystore.KeyGenParameterSpec.Builder(alias,android.security.keystore.KeyProperties.PURPOSE_ENCRYPT|android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
   .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build());
  return g.generateKey();
 }
 public HapiMobileSDK.SessionRecord load()throws Exception{
  String raw=prefs.getString(scope,null);if(raw==null)return null;
  byte[] buf=android.util.Base64.decode(raw,android.util.Base64.NO_WRAP);if(buf.length<29||buf.length>70000)throw new java.security.GeneralSecurityException("vault");
  javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");cipher.init(javax.crypto.Cipher.DECRYPT_MODE,key(false),new javax.crypto.spec.GCMParameterSpec(128,java.util.Arrays.copyOf(buf,12)));cipher.updateAAD(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  return HapiMobileSDK.SessionRecord.decode(new String(cipher.doFinal(java.util.Arrays.copyOfRange(buf,12,buf.length)),java.nio.charset.StandardCharsets.UTF_8));
 }
 public void save(HapiMobileSDK.SessionRecord record)throws Exception{
  javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,key(true));cipher.updateAAD(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8));byte[] iv=cipher.getIV(),ct=cipher.doFinal(record.encode().getBytes(java.nio.charset.StandardCharsets.UTF_8));if(iv.length!=12)throw new java.security.GeneralSecurityException("vault IV");
  byte[] out=new byte[iv.length+ct.length];System.arraycopy(iv,0,out,0,iv.length);System.arraycopy(ct,0,out,iv.length,ct.length);
  if(!prefs.edit().putString(scope,android.util.Base64.encodeToString(out,android.util.Base64.NO_WRAP)).commit())throw new java.io.IOException("vault commit");
 }
 public void remove()throws Exception{
  if(!prefs.edit().remove(scope).commit())throw new java.io.IOException("vault remove");
  java.security.KeyStore ks=java.security.KeyStore.getInstance("AndroidKeyStore");ks.load(null);if(ks.containsAlias(alias))ks.deleteEntry(alias);
 }
}
