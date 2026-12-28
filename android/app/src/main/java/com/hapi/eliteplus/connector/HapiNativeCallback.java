package com.hapi.eliteplus.connector;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

final class HapiNativeCallback {
    static final class Attempt {
        final String client, callback, state, nonce, verifier, challenge;
        final long createdAt;
        Attempt(String client,String callback,String state,String nonce,String verifier,String challenge,long createdAt) {
            this.client=client;this.callback=callback;this.state=state;this.nonce=nonce;this.verifier=verifier;this.challenge=challenge;this.createdAt=createdAt;
        }
    }
    static final class Code {
        final String code; final Attempt attempt;
        Code(String code,Attempt attempt){this.code=code;this.attempt=attempt;}
    }
    static boolean opaque(String v){return v!=null&&v.matches("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]");}
    static String sha256(String v){
        try{return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){return "";}
    }
    static boolean matches(String callback,String incoming){
        try{
            URI p=new URI(callback),u=new URI(incoming);
            return "https".equals(p.getScheme())&&p.getHost()!=null&&p.getRawUserInfo()==null&&p.getPort()==-1&&p.getRawQuery()==null&&p.getRawFragment()==null&&
              p.getRawPath().matches("/[A-Za-z0-9/_-]+")&&!p.getRawPath().endsWith("/")&&!p.getRawPath().contains("//")&&
              "https".equals(u.getScheme())&&p.getHost().equals(u.getHost())&&u.getRawUserInfo()==null&&u.getPort()==-1&&p.getRawPath().equals(u.getRawPath());
        }catch(Exception e){return false;}
    }
    static boolean valid(Attempt a,String client,String callback,long now){
        return a!=null&&client.equals(a.client)&&callback.equals(a.callback)&&opaque(a.state)&&opaque(a.nonce)&&
            a.verifier!=null&&a.verifier.matches("[A-Za-z0-9._~-]{43,128}")&&sha256(a.verifier).equals(a.challenge)&&
            a.createdAt>=0&&a.createdAt<=now&&now-a.createdAt<300000;
    }
    static Code parse(String incoming,String client,String callback,Attempt a,long now){
        if(incoming==null||incoming.length()>2048||!matches(callback,incoming)||!valid(a,client,callback,now))return null;
        try{
            URI u=new URI(incoming);if(u.getRawFragment()!=null||u.getRawQuery()==null)return null;
            Map<String,String> fields=new HashMap<>();
            for(String part:u.getRawQuery().split("&",-1)){
                String[] v=part.split("=",2);if(v.length!=2)return null;
                String k=URLDecoder.decode(v[0],"UTF-8"),val=URLDecoder.decode(v[1],"UTF-8");
                if(!("code".equals(k)||"state".equals(k)||"iss".equals(k))||fields.put(k,val)!=null)return null;
            }
            String code=fields.get("code"),state=fields.get("state");
            if(state==null||!MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8),a.state.getBytes(StandardCharsets.UTF_8))||
               code==null||!code.matches("[A-Za-z0-9._~-]{16,512}")||(fields.containsKey("iss")&&!"https://id-staging.hapiinc.com".equals(fields.get("iss"))))return null;
            return new Code(code,a);
        }catch(Exception e){return null;}
    }
}
