package com.wscout.gpsbridge;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.util.Log;

/**
 * Subscribes to Android's LocationManager on GPS + fused providers
 * and forwards every fix as a JSON frame on the TCP server.
 *
 * Frame shape:
 * {
 *   "ts": 1714000000,
 *   "gps": {
 *     "provider": "gps",
 *     "lat": 51.139514,
 *     "lon": 71.474475,
 *     "acc": 10.8,
 *     "alt": 396.25,
 *     "vacc": 7.1,
 *     "bearing": 0.0,
 *     "speed": 0.0,
 *     "sats": 14
 *   }
 * }
 *
 * Why both GPS and fused:
 *   - GPS is the true-accuracy path (satellite-based, ~10 m open sky)
 *   - Fused can blend in network location when GPS is cold — gives us
 *     a *something* quickly while GPS is still acquiring almanac.
 *
 * Fastest interval 1 s matches GPSTest's default; 0 m distance filter
 * means every tick, not "only when moved X m" — the consumer decides.
 */
public class LocationCollector {
    private static final String TAG = "LocationCollector";

    private final Context ctx;
    private final TcpServer tcp;
    private final LocationManager lm;

    private final LocationListener listener = new LocationListener() {
        @Override public void onLocationChanged(Location loc) { publish(loc); }
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
        @Override public void onStatusChanged(String p, int s, Bundle extras) {}
    };

    private boolean running = false;

    public LocationCollector(Context ctx, TcpServer tcp) {
        this.ctx = ctx;
        this.tcp = tcp;
        this.lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
    }

    public void start() {
        if (running) return;
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "No ACCESS_FINE_LOCATION — priv-app placement missing?");
            return;
        }
        try {
            // GPS provider only. We intentionally do NOT subscribe to
            // FUSED_PROVIDER — testing showed both providers emit the
            // same underlying fix ~1 s apart, which manifests as
            // duplicate frames on the wire. The consumer can treat
            // `provider=="gps"` as the truth source and we save ~50%
            // bandwidth. If cold-start is ever a concern (no fix for
            // 60+ s), we can re-subscribe to fused as a first-fix
            // accelerator — but current TTFF on vili is ≤ 45 s cold,
            // sub-5 s warm, so it's not worth the doubled frames.
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener);
            running = true;
            Log.i(TAG, "location updates registered (GPS provider, 1 Hz)");
        } catch (SecurityException se) {
            Log.e(TAG, "SecurityException requesting updates: " + se);
        }
    }

    public void stop() {
        if (!running) return;
        try {
            lm.removeUpdates(listener);
        } catch (Throwable t) {
            Log.w(TAG, "removeUpdates: " + t);
        }
        running = false;
    }

    private void publish(Location loc) {
        if (loc == null) return;
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ts\":").append(System.currentTimeMillis() / 1000L);
        sb.append(",\"gps\":{");
        sb.append("\"provider\":\"").append(esc(loc.getProvider())).append('"');
        sb.append(",\"lat\":").append(loc.getLatitude());
        sb.append(",\"lon\":").append(loc.getLongitude());
        if (loc.hasAccuracy()) sb.append(",\"acc\":").append(loc.getAccuracy());
        if (loc.hasAltitude()) sb.append(",\"alt\":").append(loc.getAltitude());
        if (loc.hasVerticalAccuracy()) sb.append(",\"vacc\":").append(loc.getVerticalAccuracyMeters());
        if (loc.hasBearing()) sb.append(",\"bearing\":").append(loc.getBearing());
        if (loc.hasSpeed()) sb.append(",\"speed\":").append(loc.getSpeed());
        // Satellites count — carried in the extras bundle on most
        // Android versions. Optional; absence is fine.
        Bundle b = loc.getExtras();
        if (b != null) {
            Object sats = b.get("satellites");
            if (sats != null) sb.append(",\"sats\":").append(sats);
        }
        sb.append("}}\n");
        tcp.broadcast(sb.toString());
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
