package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import org.json.JSONObject;
import org.telegram.messenger.voip.SaveContentCallProbe;
import org.telegram.messenger.voip.SaveContentCallRelay;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.utils.proxy.ProxySettings;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SaveContent: connect by itself where Telegram is blocked.
 *
 * While the app is open it watches the connection. When it has been stuck on
 * "Connecting" for 8 s, the phone has a network, and the user has no proxy or
 * VPN of their own, it tries Telegram's data centres directly (a TCP connect
 * to port 443). No answer from any of them = the network blocks Telegram, so
 * the built-in proxy (ours) is switched on. While ours is on, it tries the
 * direct path again every 30 minutes and on every network change, and
 * switches ours off as soon as Telegram answers directly (our traffic is
 * only spent where it is needed).
 *
 * A proxy the user set up themselves is never touched and always wins. Ours
 * is never written into Telegram's proxy list or proxy settings: it is handed
 * to the connection directly, so it does not show in the proxy screen, cannot
 * be shared from it, and has no t.me/proxy link. The proxy screen shows only a
 * "TeleSave proxy" on/off switch (userEnabled). The proxy comes from the bot
 * (GET /api/app/proxy, panel switch app_proxy) and is kept in the prefs file
 * "sc_auto_proxy" (host, port, secret); nothing happens without it. It is
 * asked for on the hourly check (SaveContentUpdater, which runs before any
 * login too) and at once when the app is stuck connecting and has none yet,
 * so a new user in a blocked country gets it on the first screen. "off" from
 * the bot forgets it and switches ours off.
 */
public class SaveContentAutoProxy {

    private static final String PREFS = "sc_auto_proxy";
    private static final long TICK_MS = 3000;
    private static final long STUCK_MS = 8000;
    private static final long RECHECK_MS = 30L * 60 * 1000;
    private static final long REACHABLE_QUIET_MS = 2L * 60 * 1000;
    private static final int PROBE_TIMEOUT_MS = 3000;
    private static final long FETCH_GAP_MS = 60L * 1000;
    static final String URL_PROXY = "https://telesave.sbs/api/app/proxy";

    // Telegram's data centres (IPv4), port 443.
    private static final String[] DCS = {
            "149.154.175.50", "149.154.167.51", "149.154.175.100", "149.154.167.91", "91.108.56.130"
    };

    private static boolean ticking;
    private static long connectingSince;
    private static long lastProbe;
    private static long lastReachable;
    private static String activeNet;
    private static boolean applied;
    private static final AtomicBoolean probing = new AtomicBoolean();
    private static final AtomicBoolean fetching = new AtomicBoolean();
    private static long lastFetch;

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean configured() {
        SharedPreferences p = prefs();
        return !p.getString("host", "").isEmpty() && p.getInt("port", 0) > 0 && !p.getString("secret", "").isEmpty();
    }

    /** True while the connection runs through our proxy. */
    public static boolean ours() {
        return prefs().getBoolean("mine", false) && !SharedConfig.isProxyEnabled();
    }

    /** True when a TeleSave proxy is configured (the proxy screen then shows its switch). */
    public static boolean available() {
        return configured();
    }

    /** The "TeleSave proxy" switch in the proxy screen (on unless the user turned it off). */
    public static boolean userEnabled() {
        return prefs().getBoolean("enabled", true);
    }

    public static void setUserEnabled(boolean on) {
        prefs().edit().putBoolean("enabled", on).apply();
        FileLog.d("SaveContent auto proxy: switch set " + (on ? "on" : "off") + " by the user");
        if (!on && prefs().getBoolean("mine", false)) {
            switchOff("switched off by the user");
        }
        connectingSince = 0;
        lastReachable = 0;
    }

    /**
     * Earlier test builds stored our proxy in Telegram's own proxy settings:
     * take it out again so it never shows in the proxy screen.
     */
    private static void forgetOldCopy() {
        try {
            String host = prefs().getString("host", "");
            if (host.isEmpty() || prefs().getBoolean("cleaned", false)) {
                return;
            }
            SharedPreferences main = MessagesController.getGlobalMainSettings();
            if (host.equals(main.getString("proxy_ip", ""))) {
                SharedPreferences.Editor e = main.edit();
                e.putBoolean("proxy_enabled", false);
                e.putString("proxy_ip", "");
                e.putString("proxy_pass", "");
                e.putString("proxy_user", "");
                e.putInt("proxy_port", 1080);
                e.putString("proxy_secret", "");
                e.commit();
                SharedConfig.currentProxy = null;
            }
            SharedConfig.loadProxyList();
            for (int i = SharedConfig.proxyList.size() - 1; i >= 0; i--) {
                SharedConfig.ProxyInfo info = SharedConfig.proxyList.get(i);
                if (host.equals(info.settings.getAddress())) {
                    SharedConfig.deleteProxy(info);
                }
            }
            prefs().edit().putBoolean("cleaned", true).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** LaunchActivity.onResume. */
    public static void start() {
        if (ticking) {
            return;
        }
        ticking = true;
        connectingSince = 0;
        forgetOldCopy();
        if (configured() && userEnabled() && prefs().getBoolean("mine", false) && !SharedConfig.isProxyEnabled() && !applied) {
            // ours was on when the app closed: put it back at once (re-checked below)
            applied = true;
            activeNet = null;
            ConnectionsManager.setProxySettings(true, ourSettings());
            FileLog.d("SaveContent auto proxy: restored after start");
        }
        AndroidUtilities.runOnUIThread(SaveContentAutoProxy::tick, 1500);
    }

    /** LaunchActivity.onPause. */
    public static void stop() {
        ticking = false;
        AndroidUtilities.cancelRunOnUIThread(SaveContentAutoProxy::tick);
    }

    private static void tick() {
        if (!ticking) {
            return;
        }
        try {
            check();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        AndroidUtilities.runOnUIThread(SaveContentAutoProxy::tick, TICK_MS);
    }

    private static void check() {
        if (!configured()) {
            fetchIfStuck();
            return;
        }
        boolean mine = prefs().getBoolean("mine", false);
        if (SharedConfig.isProxyEnabled()) {
            // the user's own proxy is on: it replaced ours in the connection
            if (mine) {
                prefs().edit().putBoolean("mine", false).apply();
                applied = false;
                FileLog.d("SaveContent auto proxy: the user's own proxy took over");
            }
            return;
        }
        if (!userEnabled()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        String net = SaveContentCallProbe.networkKey();
        if (mine) {
            if (!net.equals(activeNet) || now - lastProbe > RECHECK_MS) {
                activeNet = net;
                probe(reachable -> {
                    if (reachable) {
                        switchOff("telegram answers directly on " + net);
                    }
                });
            }
            return;
        }
        if (net.startsWith("vpn") || net.equals("none")) {
            connectingSince = 0;
            return; // a VPN of the user's own, or no network at all
        }
        int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        if (state != ConnectionsManager.ConnectionStateConnecting) {
            connectingSince = 0;
            return;
        }
        if (connectingSince == 0) {
            connectingSince = now;
            return;
        }
        if (now - connectingSince < STUCK_MS || now - lastReachable < REACHABLE_QUIET_MS) {
            return;
        }
        probe(reachable -> {
            if (reachable) {
                lastReachable = SystemClock.elapsedRealtime();
                FileLog.d("SaveContent auto proxy: stuck connecting but telegram answers directly on " + net + ", not switching");
            } else {
                activeNet = net;
                switchOn(net);
            }
        });
    }

    /**
     * No proxy yet and the app cannot reach Telegram: ask the bot now instead
     * of waiting for the hourly check (a new user on a blocked network).
     */
    private static void fetchIfStuck() {
        String net = SaveContentCallProbe.networkKey();
        if (SharedConfig.isProxyEnabled() || !userEnabled() || net.startsWith("vpn") || net.equals("none")) {
            connectingSince = 0;
            return;
        }
        int state = ConnectionsManager.getInstance(UserConfig.selectedAccount).getConnectionState();
        if (state != ConnectionsManager.ConnectionStateConnecting) {
            connectingSince = 0;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (connectingSince == 0) {
            connectingSince = now;
            return;
        }
        if (now - connectingSince < STUCK_MS || (lastFetch != 0 && now - lastFetch < FETCH_GAP_MS)) {
            return;
        }
        lastFetch = now;
        Utilities.globalQueue.postRunnable(() -> refresh(url -> {
            try {
                return SaveContentUpdater.get(url);
            } catch (Throwable e) {
                return null;
            }
        }));
    }

    /** Background thread only: asks the bot for the proxy (hourly check, or stuck without one). */
    public static void refresh(SaveContentCallRelay.Getter get) {
        if (!fetching.compareAndSet(false, true)) {
            return;
        }
        try {
            lastFetch = SystemClock.elapsedRealtime();
            String body = get.get(URL_PROXY);
            if (body == null) {
                return; // no answer: keep what we have
            }
            JSONObject res = new JSONObject(body);
            if (!res.optBoolean("ok")) {
                if (res.optBoolean("off") && configured()) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (prefs().getBoolean("mine", false)) {
                            switchOff("switched off by the bot");
                        }
                        prefs().edit().remove("host").remove("port").remove("secret").apply();
                        FileLog.d("SaveContent auto proxy: forgotten (off at the bot)");
                    });
                }
                return;
            }
            String host = res.optString("host");
            int port = res.optInt("port");
            String secret = res.optString("secret");
            if (host.isEmpty() || port <= 0 || port > 65535 || secret.length() < 32) {
                return;
            }
            AndroidUtilities.runOnUIThread(() -> {
                SharedPreferences p = prefs();
                boolean changed = !host.equals(p.getString("host", "")) || port != p.getInt("port", 0)
                        || !secret.equals(p.getString("secret", ""));
                if (!changed) {
                    return;
                }
                boolean had = configured();
                p.edit().putString("host", host).putInt("port", port).putString("secret", secret)
                        .putBoolean("cleaned", true).apply();
                FileLog.d("SaveContent auto proxy: " + (had ? "updated" : "received") + " from the bot");
                if (p.getBoolean("mine", false) && !SharedConfig.isProxyEnabled()) {
                    ConnectionsManager.setProxySettings(true, ourSettings()); // new address or secret
                }
                // connectingSince is kept: a stuck app probes on the next tick and switches on at once
            });
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            fetching.set(false);
        }
    }

    private interface Result {
        void done(boolean reachable);
    }

    /** TCP connect to every data centre at once; answers on the UI thread. */
    private static void probe(Result r) {
        if (!probing.compareAndSet(false, true)) {
            return;
        }
        lastProbe = SystemClock.elapsedRealtime();
        Utilities.globalQueue.postRunnable(() -> {
            AtomicBoolean ok = new AtomicBoolean();
            CountDownLatch left = new CountDownLatch(DCS.length);
            for (String ip : DCS) {
                new Thread(() -> {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(ip, 443), PROBE_TIMEOUT_MS);
                        ok.set(true);
                    } catch (Throwable ignored) {
                    } finally {
                        left.countDown();
                    }
                }, "sc-dc-probe").start();
            }
            try {
                left.await(PROBE_TIMEOUT_MS + 1000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
            }
            boolean reachable = ok.get();
            probing.set(false);
            AndroidUtilities.runOnUIThread(() -> r.done(reachable));
        });
    }

    private static ProxySettings ourSettings() {
        SharedPreferences p = prefs();
        return ProxySettings.builder()
                .setType(ProxySettings.Type.MTPROTO)
                .setAddress(p.getString("host", ""))
                .setPort(p.getInt("port", 0))
                .setUser("")
                .setPassword("")
                .setSecret(p.getString("secret", ""))
                .build();
    }

    private static void switchOn(String net) {
        if (SharedConfig.isProxyEnabled()) {
            return;
        }
        ProxySettings settings = ourSettings();
        if (!settings.isValid()) {
            FileLog.d("SaveContent auto proxy: stored proxy is not valid");
            return;
        }
        prefs().edit().putBoolean("mine", true).apply();
        applied = true;
        ConnectionsManager.setProxySettings(true, settings);
        FileLog.d("SaveContent auto proxy: telegram blocked on " + net + " -> built-in proxy ON");
    }

    private static void switchOff(String why) {
        prefs().edit().putBoolean("mine", false).apply();
        applied = false;
        if (!SharedConfig.isProxyEnabled()) {
            ConnectionsManager.setProxySettings(false, null);
        }
        connectingSince = 0;
        FileLog.d("SaveContent auto proxy: " + why + " -> built-in proxy OFF");
    }
}
