package org.telegram.messenger.voip;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * SaveContent: is Telegram's call network reachable from the network the phone
 * is on right now?
 *
 * One STUN Binding request (20 bytes) to Telegram's own call servers (the
 * "stun" relays a call's config lists). An answer means calls work normally
 * here and our relay is not added; silence means the network blocks
 * Telegram (Iraq), so the call gets our relay. Measured 2026-12-17: from an
 * open network 91.108.17.24:1400 answers in ~160 ms; from the phone in Iraq it
 * never answers.
 *
 * The probe starts when a call starts (ringing takes seconds), so the answer is
 * ready by the time the call connects. The result is kept per network for 30
 * minutes, so a second call on the same network does not wait at all.
 */
public class SaveContentCallProbe {

    public static final int UNKNOWN = 0, REACHABLE = 1, BLOCKED = 2;

    private static final String PREFS = "sc_call_probe";
    private static final long KEEP_MS = 30L * 60 * 1000;
    private static final int TIMEOUT_MS = 1500;
    // Used until the first call shows us the real list (then that list is kept).
    private static final String DEFAULT_TARGETS = "91.108.17.24:1400";

    private static volatile String resultNet;
    private static volatile int result = UNKNOWN;
    private static volatile long resultAt;
    private static volatile boolean running;

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** A key for the network in use now: "wifi:<handle>", "cell:<handle>", or "none". */
    public static String networkKey() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ApplicationLoader.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null || Build.VERSION.SDK_INT < 23) {
                return "other:0";
            }
            Network n = cm.getActiveNetwork();
            if (n == null) {
                return "none";
            }
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            String type = "other";
            if (c != null) {
                if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    type = "vpn";
                } else if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    type = "wifi";
                } else if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    type = "cell";
                }
            }
            return type + ":" + n.getNetworkHandle();
        } catch (Throwable e) {
            return "other:0";
        }
    }

    /** "wifi" / "cell" / "other" for the anonymous stats line. */
    static String networkType() {
        String k = networkKey();
        if (k.startsWith("wifi")) {
            return "wifi";
        }
        if (k.startsWith("cell")) {
            return "cell";
        }
        return "other";
    }

    /** The result for the current network, if fresh. */
    public static int current() {
        String net = networkKey();
        if (net.equals(resultNet) && SystemClock.elapsedRealtime() - resultAt < KEEP_MS) {
            return result;
        }
        return UNKNOWN;
    }

    /** Remembers the call servers of this call: the next probe asks them. */
    public static void rememberTargets(List<TLRPC.PhoneConnection> connections) {
        if (connections == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (TLRPC.PhoneConnection c : connections) {
            if (c instanceof TLRPC.TL_phoneConnectionWebrtc && c.stun && c.ip != null && !c.ip.isEmpty() && c.port > 0) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(c.ip).append(':').append(c.port);
            }
        }
        if (sb.length() > 0) {
            prefs().edit().putString("targets", sb.toString()).apply();
        }
    }

    /** Starts a probe in the background unless a fresh answer for this network is known. */
    public static void kick() {
        if (running || current() != UNKNOWN) {
            return;
        }
        running = true;
        final String net = networkKey();
        Utilities.globalQueue.postRunnable(() -> {
            int r = UNKNOWN;
            try {
                r = probe(prefs().getString("targets", DEFAULT_TARGETS)) ? REACHABLE : BLOCKED;
            } catch (Throwable e) {
                FileLog.e(e);
            }
            if (r != UNKNOWN && net.equals(networkKey())) {
                resultNet = net;
                result = r;
                resultAt = SystemClock.elapsedRealtime();
            }
            running = false;
            FileLog.d("SaveContent call probe: " + net + " -> " + (r == REACHABLE ? "telegram reachable" : r == BLOCKED ? "telegram blocked" : "unknown"));
        });
    }

    /** True when any target answers a STUN Binding request within the timeout. */
    static boolean probe(String targets) throws Exception {
        List<InetSocketAddress> to = new ArrayList<>();
        for (String t : targets.split(",")) {
            int i = t.lastIndexOf(':');
            if (i > 0) {
                try {
                    to.add(new InetSocketAddress(t.substring(0, i), Integer.parseInt(t.substring(i + 1))));
                } catch (Throwable ignored) {
                }
            }
        }
        if (to.isEmpty()) {
            return false;
        }
        byte[] req = new byte[20];
        req[0] = 0x00;
        req[1] = 0x01; // Binding request, no attributes
        req[4] = 0x21;
        req[5] = 0x12;
        req[6] = (byte) 0xA4;
        req[7] = 0x42; // magic cookie
        byte[] tid = new byte[12];
        new SecureRandom().nextBytes(tid);
        System.arraycopy(tid, 0, req, 8, 12);
        try (DatagramSocket s = new DatagramSocket()) {
            for (InetSocketAddress a : to) {
                s.send(new DatagramPacket(req, req.length, a));
            }
            long until = SystemClock.elapsedRealtime() + TIMEOUT_MS;
            byte[] buf = new byte[512];
            while (true) {
                long left = until - SystemClock.elapsedRealtime();
                if (left <= 0) {
                    return false;
                }
                s.setSoTimeout((int) left);
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (java.net.SocketTimeoutException e) {
                    return false;
                }
                // A STUN answer to our request: same transaction id.
                if (p.getLength() >= 20 && (buf[0] & 0xC0) == 0) {
                    boolean same = true;
                    for (int i = 0; i < 12; i++) {
                        if (buf[8 + i] != tid[i]) {
                            same = false;
                            break;
                        }
                    }
                    if (same) {
                        return true;
                    }
                }
            }
        }
    }
}
