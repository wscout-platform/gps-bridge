package com.wscout.gpsbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Auto-start GPS Bridge on boot. Mirrors {@code ble_bridge.BootReceiver}
 * so operators don't have to remember two different start commands.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) ||
            Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            Log.i("BootReceiver", "Boot completed — starting GPS Bridge");
            Intent svc = new Intent(context, BridgeService.class);
            context.startForegroundService(svc);
        }
    }
}
