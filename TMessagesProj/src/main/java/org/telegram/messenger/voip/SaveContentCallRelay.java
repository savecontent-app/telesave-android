package org.telegram.messenger.voip;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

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
 * when it is missing or expired.
 */
public class SaveContentCallRelay {

    private static final String PREFS = "sc_call_relay";

    public static Instance.Endpoint[] extend(Instance.Endpoint[] endpoints) {
        try {
            SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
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
            Instance.Endpoint[] out = new Instance.Endpoint[endpoints.length + 2];
            System.arraycopy(endpoints, 0, out, 0, endpoints.length);
            // UDP relay (isRtc: a plain TURN server) and the same relay over TCP
            // (the non-rtc path is the only one that passes the tcp flag down).
            out[endpoints.length] = new Instance.Endpoint(true, 0, host, "", port, Instance.ENDPOINT_TYPE_UDP_RELAY, null, true, false, user, pass, false);
            out[endpoints.length + 1] = new Instance.Endpoint(false, 0, host, "", port, Instance.ENDPOINT_TYPE_TCP_RELAY, null, true, false, user, pass, true);
            FileLog.d("SaveContent call relay: added " + host + ":" + port + " (udp+tcp)");
            return out;
        } catch (Throwable e) {
            FileLog.e(e);
            return endpoints;
        }
    }
}
