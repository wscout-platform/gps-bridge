package com.wscout.gpsbridge;

import android.util.Log;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Broadcast-style TCP server on 127.0.0.1:9002. Every collector
 * produces newline-delimited JSON; the server fans it out to every
 * connected client (wificonnector is the only expected one, but
 * multi-client is free and useful for debugging with `nc`).
 *
 * Compared to `ble_bridge.TcpBridge`, this one is simpler by design:
 *   - No request/response protocol — pure push from collectors.
 *   - No "kick previous" — multiple consumers (wificonnector +
 *     a debug nc) can coexist since they don't send commands back.
 *   - No heartbeat — TCP keepalive does the dead-connection detection.
 *
 * Frame shapes (see individual collectors for full spec):
 *   {"ts":…, "gps":  {"lat":…, "lon":…, "acc":…, …}}
 *   {"ts":…, "cells":[{"type":"lte", "mcc":401, …}, …]}
 *   {"ts":…, "wifi": [{"bssid":"AA:BB:…", "rssi":-45, …}, …]}
 */
public class TcpServer {
    private static final String TAG = "GpsBridgeTcp";
    private static final int PORT = 9002;

    private volatile ServerSocket serverSocket;
    /** Pool for accept loop. One thread is enough — accept is the only blocking op. */
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    /**
     * Single-threaded broadcast pump. Serializes writes (preserves
     * frame order across collectors) and moves I/O off the caller's
     * thread. Critical: LocationListener callbacks fire on Android's
     * main thread, and socket I/O there raises
     * `NetworkOnMainThreadException`.
     */
    private final ExecutorService broadcastPump = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();

    private static final class Client {
        final Socket socket;
        final PrintWriter writer;
        Client(Socket s, PrintWriter w) { socket = s; writer = w; }
    }

    public void start() {
        executor.execute(this::serverLoop);
    }

    public void stop() {
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        for (Client c : clients) {
            try { c.socket.close(); } catch (IOException ignored) {}
        }
        clients.clear();
        executor.shutdownNow();
        broadcastPump.shutdownNow();
    }

    /**
     * Fan-out a single line to every connected client. Dead clients
     * are pruned. Safe to call from any thread including Android's
     * main thread — the actual socket write is submitted to a
     * single-threaded executor so we never hit NetworkOnMainThread.
     */
    public void broadcast(String line) {
        try {
            broadcastPump.execute(() -> writeInternal(line));
        } catch (java.util.concurrent.RejectedExecutionException ree) {
            // Pump was shut down — we're tearing down, drop the frame.
        }
    }

    private void writeInternal(String line) {
        for (Client c : clients) {
            try {
                c.writer.write(line);
                c.writer.flush();
                if (c.writer.checkError()) throw new IOException("writer error");
            } catch (Throwable t) {
                Log.d(TAG, "client gone: " + t);
                try { c.socket.close(); } catch (IOException ignored) {}
                clients.remove(c);
            }
        }
    }

    private void serverLoop() {
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress("127.0.0.1", PORT));
            Log.i(TAG, "listening on :" + PORT);
            while (!Thread.currentThread().isInterrupted()) {
                Socket s;
                try {
                    s = serverSocket.accept();
                } catch (IOException ioe) {
                    if (serverSocket.isClosed()) return;
                    Log.w(TAG, "accept: " + ioe);
                    continue;
                }
                try {
                    s.setTcpNoDelay(true);
                    s.setKeepAlive(true);
                } catch (IOException ignored) {}
                PrintWriter w = new PrintWriter(
                        new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8),
                        false);
                clients.add(new Client(s, w));
                Log.i(TAG, "client connected: " + s.getRemoteSocketAddress() +
                        " (now " + clients.size() + ")");
            }
        } catch (IOException e) {
            Log.e(TAG, "server loop: " + e);
        }
    }
}
