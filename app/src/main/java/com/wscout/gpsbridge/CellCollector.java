package com.wscout.gpsbridge;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.telephony.CellIdentityGsm;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityNr;
import android.telephony.CellIdentityWcdma;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.CellIdentity;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.NetworkRegistrationInfo;
import android.telephony.ServiceState;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.List;

/**
 * Polls cell-tower information every 15 s and emits a single JSON
 * frame with every visible tower. The wificonnector side feeds the
 * (mcc, mnc, ci/tac) tuples to GeoMac's /api/geomac/cell for
 * triangulated fallback when GPS isn't available.
 *
 * Why 15 s cadence:
 *   - Cell tower changes are rare (one per minute at most even while
 *     driving). Reporting more often is pure battery burn.
 *   - `getAllCellInfo` is cheap (cached by modem) — it's the JSON
 *     build + TCP push that dominates.
 *
 * LTE / NR / GSM / WCDMA all supported. The LTE path is primary —
 * that's what vili runs.
 */
public class CellCollector {
    private static final String TAG = "CellCollector";
    private static final long POLL_MS = 15_000L;

    private final Context ctx;
    private final TcpServer tcp;
    private final TelephonyManager tm;
    private HandlerThread handlerThread;
    private Handler handler;
    private boolean running = false;

    public CellCollector(Context ctx, TcpServer tcp) {
        this.ctx = ctx;
        this.tcp = tcp;
        this.tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
    }

    public void start() {
        if (running) return;
        handlerThread = new HandlerThread("CellCollector");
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
        boolean hasPhone = ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasLoc = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!hasPhone || !hasLoc) {
            Log.w(TAG, "missing perms: READ_PHONE_STATE=" + hasPhone + " FINE_LOCATION=" + hasLoc);
            return;
        }
        List<CellInfo> cells;
        try {
            cells = tm.getAllCellInfo();
        } catch (SecurityException se) {
            Log.w(TAG, "SecurityException on getAllCellInfo: " + se);
            return;
        }
        int nCells = cells == null ? 0 : cells.size();

        // Also pull serving-cell identity from ServiceState. On
        // Android 12+, `getAllCellInfo()` often returns only
        // neighbors with CI=MAX_VALUE (redacted without modem
        // attention); the serving CI lives in ServiceState's
        // per-network RegistrationInfo and is populated even when
        // the data session is on WiFi.
        ServiceState ss = null;
        try {
            ss = tm.getServiceState();
        } catch (SecurityException se) {
            Log.w(TAG, "SecurityException on getServiceState: " + se);
        }

        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"ts\":").append(System.currentTimeMillis() / 1000L);
        sb.append(",\"cells\":[");
        boolean first = true;
        int emitted = 0;

        // Serving cell first (primary target for GeoMac resolution).
        if (ss != null) {
            for (NetworkRegistrationInfo nri : ss.getNetworkRegistrationInfoList()) {
                CellIdentity id = nri.getCellIdentity();
                if (id == null) continue;
                String one = formatCellIdentity(id, true);
                if (one == null) continue;
                if (!first) sb.append(',');
                sb.append(one);
                first = false;
                emitted++;
                break; // one serving cell is enough
            }
        }

        // Then neighbors (may be redacted — useful for ancillary
        // signal estimates even without CI).
        if (cells != null) for (CellInfo ci : cells) {
            String one = formatCell(ci);
            if (one == null) continue;
            if (!first) sb.append(',');
            sb.append(one);
            first = false;
            emitted++;
        }

        sb.append("]}\n");
        Log.d(TAG, "poll: all=" + nCells + " emitted=" + emitted);
        if (emitted > 0) tcp.broadcast(sb.toString());
    }

    /** Format a bare CellIdentity (from ServiceState) — no signal strength. */
    private String formatCellIdentity(CellIdentity id, boolean serving) {
        if (id instanceof CellIdentityLte) {
            CellIdentityLte l = (CellIdentityLte) id;
            if (l.getCi() == Integer.MAX_VALUE) return null;
            return "{\"type\":\"lte\",\"serving\":" + serving +
                    ",\"mcc\":" + parseIntOr(l.getMccString(), l.getMcc()) +
                    ",\"mnc\":" + parseIntOr(l.getMncString(), l.getMnc()) +
                    ",\"ci\":" + l.getCi() +
                    ",\"pci\":" + l.getPci() +
                    ",\"tac\":" + l.getTac() +
                    ",\"earfcn\":" + l.getEarfcn() + "}";
        }
        if (id instanceof CellIdentityNr) {
            CellIdentityNr n = (CellIdentityNr) id;
            if (n.getNci() == Long.MAX_VALUE) return null;
            return "{\"type\":\"nr\",\"serving\":" + serving +
                    ",\"mcc\":" + parseIntOr(n.getMccString(), Integer.MAX_VALUE) +
                    ",\"mnc\":" + parseIntOr(n.getMncString(), Integer.MAX_VALUE) +
                    ",\"nci\":" + n.getNci() +
                    ",\"pci\":" + n.getPci() +
                    ",\"tac\":" + n.getTac() +
                    ",\"nrarfcn\":" + n.getNrarfcn() + "}";
        }
        if (id instanceof CellIdentityGsm) {
            CellIdentityGsm g = (CellIdentityGsm) id;
            if (g.getCid() == Integer.MAX_VALUE) return null;
            return "{\"type\":\"gsm\",\"serving\":" + serving +
                    ",\"mcc\":" + parseIntOr(g.getMccString(), g.getMcc()) +
                    ",\"mnc\":" + parseIntOr(g.getMncString(), g.getMnc()) +
                    ",\"cid\":" + g.getCid() +
                    ",\"lac\":" + g.getLac() + "}";
        }
        if (id instanceof CellIdentityWcdma) {
            CellIdentityWcdma w = (CellIdentityWcdma) id;
            if (w.getCid() == Integer.MAX_VALUE) return null;
            return "{\"type\":\"wcdma\",\"serving\":" + serving +
                    ",\"mcc\":" + parseIntOr(w.getMccString(), w.getMcc()) +
                    ",\"mnc\":" + parseIntOr(w.getMncString(), w.getMnc()) +
                    ",\"cid\":" + w.getCid() +
                    ",\"lac\":" + w.getLac() + "}";
        }
        return null;
    }

    private String formatCell(CellInfo ci) {
        if (ci instanceof CellInfoLte) {
            CellInfoLte c = (CellInfoLte) ci;
            CellIdentityLte id = c.getCellIdentity();
            CellSignalStrengthLte s = c.getCellSignalStrength();
            return sbLte(id, s, c.isRegistered());
        }
        if (ci instanceof CellInfoNr) {
            CellInfoNr c = (CellInfoNr) ci;
            CellIdentityNr id = (CellIdentityNr) c.getCellIdentity();
            CellSignalStrengthNr s = (CellSignalStrengthNr) c.getCellSignalStrength();
            return sbNr(id, s, c.isRegistered());
        }
        if (ci instanceof CellInfoGsm) {
            CellInfoGsm c = (CellInfoGsm) ci;
            CellIdentityGsm id = c.getCellIdentity();
            return sbGsm(id, c.getCellSignalStrength().getDbm(), c.isRegistered());
        }
        if (ci instanceof CellInfoWcdma) {
            CellInfoWcdma c = (CellInfoWcdma) ci;
            CellIdentityWcdma id = c.getCellIdentity();
            return sbWcdma(id, c.getCellSignalStrength().getDbm(), c.isRegistered());
        }
        return null;
    }

    private String sbLte(CellIdentityLte id, CellSignalStrengthLte s, boolean reg) {
        if (id.getCi() == Integer.MAX_VALUE) return null;
        return "{\"type\":\"lte\"" +
                ",\"mcc\":" + parseIntOr(id.getMccString(), id.getMcc()) +
                ",\"mnc\":" + parseIntOr(id.getMncString(), id.getMnc()) +
                ",\"ci\":" + id.getCi() +
                ",\"pci\":" + id.getPci() +
                ",\"tac\":" + id.getTac() +
                ",\"earfcn\":" + id.getEarfcn() +
                ",\"rsrp\":" + s.getRsrp() +
                ",\"rsrq\":" + s.getRsrq() +
                ",\"reg\":" + reg + "}";
    }

    private String sbNr(CellIdentityNr id, CellSignalStrengthNr s, boolean reg) {
        if (id.getNci() == Long.MAX_VALUE) return null;
        return "{\"type\":\"nr\"" +
                ",\"mcc\":" + parseIntOr(id.getMccString(), Integer.MAX_VALUE) +
                ",\"mnc\":" + parseIntOr(id.getMncString(), Integer.MAX_VALUE) +
                ",\"nci\":" + id.getNci() +
                ",\"pci\":" + id.getPci() +
                ",\"tac\":" + id.getTac() +
                ",\"nrarfcn\":" + id.getNrarfcn() +
                ",\"ss_rsrp\":" + s.getSsRsrp() +
                ",\"reg\":" + reg + "}";
    }

    private String sbGsm(CellIdentityGsm id, int dbm, boolean reg) {
        if (id.getCid() == Integer.MAX_VALUE) return null;
        return "{\"type\":\"gsm\"" +
                ",\"mcc\":" + parseIntOr(id.getMccString(), id.getMcc()) +
                ",\"mnc\":" + parseIntOr(id.getMncString(), id.getMnc()) +
                ",\"cid\":" + id.getCid() +
                ",\"lac\":" + id.getLac() +
                ",\"dbm\":" + dbm +
                ",\"reg\":" + reg + "}";
    }

    private String sbWcdma(CellIdentityWcdma id, int dbm, boolean reg) {
        if (id.getCid() == Integer.MAX_VALUE) return null;
        return "{\"type\":\"wcdma\"" +
                ",\"mcc\":" + parseIntOr(id.getMccString(), id.getMcc()) +
                ",\"mnc\":" + parseIntOr(id.getMncString(), id.getMnc()) +
                ",\"cid\":" + id.getCid() +
                ",\"lac\":" + id.getLac() +
                ",\"dbm\":" + dbm +
                ",\"reg\":" + reg + "}";
    }

    /**
     * LTE / NR Android APIs return MCC/MNC as Strings (post-API-28)
     * but legacy getters still exist returning int. Prefer the
     * String form — it preserves leading zeros (MNC "01" vs 1).
     */
    private static int parseIntOr(String s, int fallback) {
        if (s == null) return fallback;
        try { return Integer.parseInt(s); }
        catch (NumberFormatException e) { return fallback; }
    }
}
