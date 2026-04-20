package com.wscout.gpsbridge;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.util.List;

/**
 * Polls WifiManager's last scan result every 30 s and emits the list
 * of visible BSSIDs + RSSI for GeoMac-based fallback.
 *
 * Intentional non-feature: we do NOT call `startScan()`. Android 10+
 * throttles that aggressively (4 per 2 minutes per app) and Kismet
 * already does active scanning during a wScout session. Reading the
 * *cached* scan list via `getScanResults()` is permission-checked
 * but has no throttle.
 *
 * When Kismet isn't running (no scan session), the cached list is
 * whatever the system's own background scan populated — usually
 * 10-30 nearby AP within the last 60-120 s. That's plenty for a
 * GeoMac resolver query.
 */
public class WifiCollector {
    private static final String TAG = "WifiCollector";
    private static final long POLL_MS = 30_000L;

    private final Context ctx;
    private final TcpServer tcp;
    private final WifiManager wm;
    private HandlerThread handlerThread;
    private Handler handler;
    private boolean running = false;

    public WifiCollector(Context ctx, TcpServer tcp) {
        this.ctx = ctx;
        this.tcp = tcp;
        this.wm = (WifiManager) ctx.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
    }

    public void start() {
        if (running) return;
        handlerThread = new HandlerThread("WifiCollector");
        handlerThread.start();
        handler = new Handler(handlerThread.getLooper());
        handler.post(pollTask);
        running = true;
    }

    public void stop() {
        if (!running) return;
        running = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (handlerThread != null) handlerThread.quitSafely();
    }

    private final Runnable pollTask = new Runnable() {
        @Override public void run() {
            if (!running) return;
            try {
                publish();
            } catch (Throwable t) {
                Log.w(TAG, "poll: " + t);
            }
            handler.postDelayed(this, POLL_MS);
        }
    };

    private void publish() {
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        List<ScanResult> scan;
        try {
            scan = wm.getScanResults();
        } catch (SecurityException se) {
            Log.w(TAG, "getScanResults denied: " + se);
            return;
        }
        if (scan == null || scan.isEmpty()) return;

        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"ts\":").append(System.currentTimeMillis() / 1000L);
        sb.append(",\"wifi\":[");
        boolean first = true;
        // Cap at 30 — GeoMac resolver queries more than this give
        // diminishing returns, and the payload stays under a single
        // TCP segment.
        int n = Math.min(scan.size(), 30);
        for (int i = 0; i < n; i++) {
            ScanResult r = scan.get(i);
            if (r.BSSID == null) continue;
            if (!first) sb.append(',');
            sb.append("{\"bssid\":\"").append(r.BSSID).append('"');
            sb.append(",\"rssi\":").append(r.level);
            sb.append(",\"freq\":").append(r.frequency);
            sb.append('}');
            first = false;
        }
        sb.append("]}\n");
        if (!first) tcp.broadcast(sb.toString());
    }
}
