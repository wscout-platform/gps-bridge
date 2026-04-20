package com.wscout.gpsbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Foreground service that owns the three data collectors (GPS, cell,
 * WiFi) and the TCP server wificonnector connects to.
 *
 * Lifecycle:
 *   - BootReceiver or `am start-foreground-service` starts us
 *   - onCreate: allocate collectors + TCP server (do NOT start listeners yet)
 *   - onStartCommand: startForeground, then fire up collectors + server
 *   - onDestroy: symmetric teardown, unregister all listeners
 *
 * We never stop on intent — the priv-app lives as long as Android
 * lets it. Restart-on-crash handled by `START_STICKY`.
 */
public class BridgeService extends Service {
    private static final String TAG = "GpsBridgeService";
    private static final String CHANNEL_ID = "gps_bridge_fg";
    private static final int    NOTIF_ID   = 1;

    private LocationCollector locationCollector;
    private CellCollector     cellCollector;
    private WifiCollector     wifiCollector;
    private TcpServer         tcpServer;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        // TcpServer is created first so collectors can push into it
        // as soon as they produce data, even before onStartCommand.
        tcpServer = new TcpServer();
        locationCollector = new LocationCollector(this, tcpServer);
        cellCollector = new CellCollector(this, tcpServer);
        wifiCollector = new WifiCollector(this, tcpServer);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Must be first — API 34+ kills us if we don't surface a
        // notification within 5 s of startForegroundService.
        Notification notif = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        tcpServer.start();
        locationCollector.start();
        cellCollector.start();
        wifiCollector.start();

        Log.i(TAG, "GPS bridge up: tcp :9002, collectors active");
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "Shutting down");
        if (locationCollector != null) locationCollector.stop();
        if (cellCollector != null) cellCollector.stop();
        if (wifiCollector != null) wifiCollector.stop();
        if (tcpServer != null) tcpServer.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "wScout GPS Bridge",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Background GPS/Cell/WiFi collector for wScout");
        ch.setShowBadge(false);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("wScout GPS")
                .setContentText("Providing location to wificonnector")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setOngoing(true)
                .build();
    }
}
