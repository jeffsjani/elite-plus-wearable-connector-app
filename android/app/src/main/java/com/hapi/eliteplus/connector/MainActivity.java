package com.hapi.eliteplus.connector;

import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;
import com.hapi.eliteplus.connector.jcvital.JCVitalV8Plugin;

public class MainActivity extends BridgeActivity {
	@Override
	protected void onCreate(Bundle savedInstanceState) {
		if (Build.VERSION.SDK_INT >= 28) {
			registerPlugin(EliteHealthConnectPlugin.class);
		}
		registerPlugin(JCVitalV8Plugin.class);
		Intent launch = getIntent();
		if (HapiCallbackIngress.intercept(this, launch)) setIntent(HapiCallbackIngress.sanitized(launch));
		super.onCreate(savedInstanceState);
	}

	@Override
	public void onNewIntent(Intent intent) {
		Intent delivered = intent;
		if (HapiCallbackIngress.intercept(this, intent)) {
			delivered = HapiCallbackIngress.sanitized(intent);
			setIntent(delivered);
		}
		super.onNewIntent(delivered);
	}
}
