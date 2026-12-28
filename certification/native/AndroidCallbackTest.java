package com.hapi.eliteplus.connector;
public class AndroidCallbackTest {
    static void expect(boolean b){if(!b)throw new AssertionError("callback core assertion");}
    public static void main(String[] args){
        String client="eliteplus-android-staging",callback="https://cert.example.invalid/android/callback",state="A".repeat(43),nonce="B".repeat(42)+"A",verifier="v".repeat(43);
        HapiNativeCallback.Attempt a=new HapiNativeCallback.Attempt(client,callback,state,nonce,verifier,HapiNativeCallback.sha256(verifier),1000);
        String url=callback+"?code=abcdefghijklmnop&state="+state+"&iss=https%3A%2F%2Fid-staging.hapiinc.com";
        expect(HapiNativeCallback.parse(url,client,callback,a,1001)!=null);
        expect(HapiNativeCallback.parse(url,client,callback,a,301000)==null);
        for(String value:new String[]{url+"&state="+state,url+"&access_token=bad",url+"#secret",url.replace("/android/","/ios/"),url.replace("cert.example","foreign.example"),url.replace(state,nonce),url.replace("id-staging.hapiinc.com","foreign.invalid")})expect(HapiNativeCallback.parse(value,client,callback,a,1001)==null);
        System.out.println("HAPI_ANDROID_CALLBACK_CORE_PASS 9 assertions");
    }
}
