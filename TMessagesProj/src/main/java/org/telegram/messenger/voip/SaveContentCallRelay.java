package org.telegram.messenger.voip;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * SaveContent: our own call relay (the TeleSave coturn) added to every private call.
 *
 * Where Telegram is blocked (Iraq) the MTProto proxy carries messages but not
 * calls: the call engine talks straight to Telegram's relays, which are blocked
 * too. tgcalls treats every relay it is given alike and lets ICE pick the path
 * that works, so adding ours (reachable from the blocked network) lets the call
 * go phone -> our relay -> the other side's relay.
 *
 * The credential is short-lived (coturn REST: "<expiry>:<label>" +
 * HMAC-SHA1). It lives in the prefs file "sc_call_relay"; nothing is added
 * when it is missing or expired. refresh() asks the bot for a new one (GET
 * /api/app/call_relay) when it is missing or has under 6 hours left, and
 * forgets it when the bot says the switch is off.
 *
 * Mode (from the bot): "auto" adds our relay only when SaveContentCallProbe
 * finds Telegram's call servers unreachable on this network (or does not know
 * yet: a call should never fail for want of an answer); "always" adds it to
 * every call (tests). Each decision goes to the bot as one anonymous line.
 */
public class SaveContentCallRelay {

    private static final String PREFS = "sc_call_relay";
    static final String URL_RELAY = "https://telesave.sbs/api/app/call_relay";
    static final String URL_STAT = "https://telesave.sbs/api/app/call_stat";
    private static final long RENEW_BEFORE_MS = 6L * 60 * 60 * 1000;

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** An HTTP GET returning the body, or null when there was no answer. */
    public interface Getter {
        String get(String url);
    }

    /** Background thread only: renews the credential through the bot. */
    public static void refresh(Getter get) {
        try {
            long expires = prefs().getLong("expires", 0);
            if (expires * 1000L - System.currentTimeMillis() > RENEW_BEFORE_MS && !prefs().getString("pass", "").isEmpty()) {
                return;
            }
            String body = get.get(URL_RELAY);
            if (body == null) {
                return; // no answer: keep what we have
            }
            JSONObject res = new JSONObject(body);
            if (!res.optBoolean("ok")) {
                if (res.optBoolean("off")) {
                    // switched off (or not configured): calls go back to Telegram's relays only
                    if (prefs().contains("pass")) {
                        prefs().edit().clear().apply();
                        FileLog.d("SaveContent call relay: switched off by the bot");
                    }
                }
                return;
            }
            String host = res.optString("host");
            int port = res.optInt("port");
            String user = res.optString("user");
            String pass = res.optString("pass");
            long exp = res.optLong("expires");
            if (host.isEmpty() || port <= 0 || user.isEmpty() || pass.isEmpty() || exp <= 0) {
                return;
            }
            String mode = "auto".equals(res.optString("mode")) ? "auto" : "always";
            prefs().edit().putString("host", host).putInt("port", port).putString("user", user)
                    .putString("pass", pass).putLong("expires", exp).putString("mode", mode).apply();
            FileLog.d("SaveContent call relay: credential renewed, valid until " + exp);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public static Instance.Endpoint[] extend(Instance.Endpoint[] endpoints) {
        try {
            SharedPreferences p = prefs();
            String host = p.getString("host", "");
            int port = p.getInt("port", 0);
            String user = p.getString("user", "");
            String pass = p.getString("pass", "");
            long expires = p.getLong("expires", 0);
            if (host.isEmpty() || port <= 0 || user.isEmpty() || pass.isEmpty()) {
                return endpoints;
            }
            if (expires > 0 && expires * 1000L < System.currentTimeMillis() + 60_000L) {
                FileLog.d("SaveContent call relay: credential expired");
                return endpoints;
            }
            String why;
            if ("auto".equals(p.getString("mode", "always"))) {
                int r = SaveContentCallProbe.current();
                if (r == SaveContentCallProbe.REACHABLE) {
                    FileLog.d("SaveContent call relay: telegram reachable on this network, not added");
                    report(false, "reachable");
                    return endpoints;
                }
                why = r == SaveContentCallProbe.BLOCKED ? "blocked" : "unknown";
            } else {
                why = "always";
            }
            report(true, why);
            Instance.Endpoint[] out = new Instance.Endpoint[endpoints.length + 2];
            System.arraycopy(endpoints, 0, out, 0, endpoints.length);
            // UDP relay (isRtc: a plain TURN server) and the same relay over TCP
            // (the non-rtc path is the only one that passes the tcp flag down).
            out[endpoints.length] = new Instance.Endpoint(true, 0, host, "", port, Instance.ENDPOINT_TYPE_UDP_RELAY, null, true, false, user, pass, false);
            out[endpoints.length + 1] = new Instance.Endpoint(false, 0, host, "", port, Instance.ENDPOINT_TYPE_TCP_RELAY, null, true, false, user, pass, true);
            FileLog.d("SaveContent call relay: added " + host + ":" + port + " (udp+tcp), why=" + why);
            return out;
        } catch (Throwable e) {
            FileLog.e(e);
            return endpoints;
        }
    }

    /**
     * Before each group voice/video chat: hand our relay to the group-call engine where
     * Telegram's call servers are blocked (the same rule as private calls), else clear it.
     * The group engine then adds it to its ICE servers (jni/savecontent/sc_group_relay.h).
     */
    public static void applyGroup() {
        String host = "", user = "", pass = "";
        int port = 0;
        try {
            SharedPreferences p = prefs();
            String h = p.getString("host", "");
            int pt = p.getInt("port", 0);
            String u = p.getString("user", "");
            String pw = p.getString("pass", "");
            long expires = p.getLong("expires", 0);
            boolean valid = !h.isEmpty() && pt > 0 && !u.isEmpty() && !pw.isEmpty()
                    && (expires <= 0 || expires * 1000L > System.currentTimeMillis() + 60_000L);
            boolean add = false;
            String why = "off";
            if (valid) {
                if ("auto".equals(p.getString("mode", "always"))) {
                    int r = SaveContentCallProbe.current();
                    add = r != SaveContentCallProbe.REACHABLE;
                    why = r == SaveContentCallProbe.BLOCKED ? "blocked" : r == SaveContentCallProbe.REACHABLE ? "reachable" : "unknown";
                } else {
                    add = true;
                    why = "always";
                }
            }
            if (add) {
                host = h;
                port = pt;
                user = u;
                pass = pw;
            }
            FileLog.d("SaveContent call relay: group call " + (add ? "relay added" : "no relay") + ", why=" + why);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        try {
            NativeInstance.scSetGroupRelay(host, port, user, pass);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** True when a relay credential is stored and the mode is auto (the probe matters). */
    public static boolean autoMode() {
        try {
            return !prefs().getString("pass", "").isEmpty() && "auto".equals(prefs().getString("mode", "always"));
        } catch (Throwable e) {
            return false;
        }
    }

    /** One anonymous line to the bot: was our relay added to this call, and why. */
    private static void report(boolean relay, String why) {
        final String net = SaveContentCallProbe.networkType();
        Utilities.globalQueue.postRunnable(() -> {
            HttpURLConnection c = null;
            try {
                JSONObject j = new JSONObject();
                j.put("relay", relay);
                j.put("why", why);
                j.put("net", net);
                try {
                    j.put("code", ApplicationLoader.applicationContext.getPackageManager()
                            .getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0).versionCode);
                } catch (Throwable ignored) {
                }
                c = (HttpURLConnection) new URL(URL_STAT).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                byte[] b = j.toString().getBytes("UTF-8");
                try (OutputStream o = c.getOutputStream()) {
                    o.write(b);
                }
                c.getResponseCode();
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    c.disconnect();
                }
            }
        });
    }
}
