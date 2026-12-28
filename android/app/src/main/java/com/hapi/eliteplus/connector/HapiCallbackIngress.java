package com.hapi.eliteplus.connector;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

// Feature disabled unless a signed staging build is expressly configured.
// Native-only; no authorization code or PKCE verifier crosses the Capacitor bridge.
final class HapiCallbackIngress {
    private static final String PREFIX="com.hapi.eliteplus.HAPI_STAGING_CALLBACK_";
    private static final String CLIENT="eliteplus-android-staging", ALIAS="hapi.staging.callback.v1";
    private static HapiNativeCallback.Code pending;
    private static String callback(Context c){
        if(Build.VERSION.SDK_INT<26)return null;
        try{
            Bundle b=c.getPackageManager().getApplicationInfo(c.getPackageName(),PackageManager.GET_META_DATA).metaData;
            if(b==null||!b.getBoolean(PREFIX+"ENABLED",false)||!CLIENT.equals(b.getString(PREFIX+"CLIENT_ID")))return null;
            String u=b.getString(PREFIX+"URL");
            return HapiNativeCallback.matches(u,u)?u:null;
        }catch(Exception e){return null;}
    }
    private static SharedPreferences prefs(Context c){return c.getSharedPreferences("hapi_staging_callback_v1",Context.MODE_PRIVATE);}
    private static SecretKey key(boolean create)throws Exception{
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        java.security.Key k=ks.getKey(ALIAS,null);
        if(k instanceof SecretKey)return (SecretKey)k;
        if(!create)throw new IllegalStateException("no callback key");
        KeyGenerator g=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return g.generateKey();
    }
    static synchronized boolean prepare(Context c,HapiNativeCallback.Attempt a){
        String u=callback(c);if(u==null||!HapiNativeCallback.valid(a,CLIENT,u,System.currentTimeMillis()))return false;
        try{
            pending=null;
            JSONObject j=new JSONObject().put("client",a.client).put("callback",a.callback).put("state",a.state)
                .put("nonce",a.nonce).put("verifier",a.verifier).put("challenge",a.challenge).put("at",a.createdAt);
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key(true));
            byte[] cipherText=cipher.doFinal(j.toString().getBytes(StandardCharsets.UTF_8));
            return prefs(c).edit().putString("iv",Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP))
                .putString("cipher",Base64.encodeToString(cipherText,Base64.NO_WRAP)).commit();
        }catch(Exception e){return false;}
    }
    static synchronized boolean intercept(Context c,Intent i){
        String u=callback(c),incoming=i==null?null:i.getDataString();
        if(u==null||i==null||!Intent.ACTION_VIEW.equals(i.getAction())||!HapiNativeCallback.matches(u,incoming))return false;
        try{
            SharedPreferences p=prefs(c);
            String iv=p.getString("iv",null),encrypted=p.getString("cipher",null);if(iv==null||encrypted==null)return true;
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,key(false),new GCMParameterSpec(128,Base64.decode(iv,Base64.NO_WRAP)));
            JSONObject j=new JSONObject(new String(cipher.doFinal(Base64.decode(encrypted,Base64.NO_WRAP)),StandardCharsets.UTF_8));
            HapiNativeCallback.Attempt a=new HapiNativeCallback.Attempt(j.getString("client"),j.getString("callback"),j.getString("state"),j.getString("nonce"),j.getString("verifier"),j.getString("challenge"),j.getLong("at"));
            HapiNativeCallback.Code accepted=HapiNativeCallback.parse(incoming,CLIENT,u,a,System.currentTimeMillis());
            if(accepted!=null&&p.edit().remove("iv").remove("cipher").commit())pending=accepted;
        }catch(Exception ignored){}
        return true;
    }
    static synchronized HapiNativeCallback.Code take(Context c){
        HapiNativeCallback.Code r=pending;pending=null;String u=callback(c);
        return r!=null&&u!=null&&HapiNativeCallback.valid(r.attempt,CLIENT,u,System.currentTimeMillis())?r:null;
    }
    static Intent sanitized(Intent i){return new Intent(i).setData(null).setAction(Intent.ACTION_MAIN);}
}
