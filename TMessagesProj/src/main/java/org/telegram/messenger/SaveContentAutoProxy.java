package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import org.telegram.messenger.voip.SaveContentCallProbe;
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
 * A proxy the user set up themselves is never touched. The proxy comes from
 * the prefs file "sc_auto_proxy" (host, port, secret); nothing happens
 * without it. TEST BUILD: loaded by hand; later from the bot.
 */
public class SaveContentAutoProxy {

    private static final String PREFS = "sc_auto_proxy";
    private static final long TICK_MS = 3000;
    private static final long STUCK_MS = 8000;
    private static final long RECHECK_MS = 30L * 60 * 1000;
    private static final long REACHABLE_QUIET_MS = 2L * 60 * 1000;
    private static final int PROBE_TIMEOUT_MS = 3000;

    // Telegram's data centres (IPv4), port 443.
    private static final String[] DCS = {
            "149.154.175.50", "149.154.167.51", "149.154.175.100", "149.154.167.91", "91.108.56.130"
    };

    private static boolean ticking;
    private static long connectingSince;
    private static long lastProbe;
    private static long lastReachable;
    private static String activeNet;
    private static final AtomicBoolean probing = new AtomicBoolean();

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean configured() {
        SharedPreferences p = prefs();
        return !p.getString("host", "").isEmpty() && p.getInt("port", 0) > 0 && !p.getString("secret", "").isEmpty();
    }

    /** True while the proxy in use is the one this class switched on. */
    public static boolean ours() {
        return prefs().getBoolean("mine", false) && SharedConfig.isProxyEnabled();
    }

    /** LaunchActivity.onResume. */
    public static void start() {
        if (ticking) {
            return;
        }
        ticking = true;
        connectingSince = 0;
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
            return;
        }
        boolean mine = prefs().getBoolean("mine", false);
        if (SharedConfig.isProxyEnabled() && !mine) {
            return; // the user's own proxy
        }
        if (mine && !SharedConfig.isProxyEnabled()) {
            // the user switched ours off by hand: respect it until the next block is found
            prefs().edit().putBoolean("mine", false).apply();
            mine = false;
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
        SharedConfig.ProxyInfo info = new SharedConfig.ProxyInfo(settings);
        SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        info.settings.toSharedPreferences(editor);
        editor.putBoolean("proxy_enabled", true);
        editor.commit();
        SharedConfig.currentProxy = info;
        prefs().edit().putBoolean("mine", true).apply();
        ConnectionsManager.setProxySettings(true, info.settings);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
        FileLog.d("SaveContent auto proxy: telegram blocked on " + net + " -> built-in proxy ON");
    }

    private static void switchOff(String why) {
        SharedPreferences.Editor editor = MessagesController.getGlobalMainSettings().edit();
        editor.putBoolean("proxy_enabled", false);
        editor.commit();
        prefs().edit().putBoolean("mine", false).apply();
        ConnectionsManager.setProxySettings(false, SharedConfig.currentProxy != null ? SharedConfig.currentProxy.settings : null);
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
        connectingSince = 0;
        FileLog.d("SaveContent auto proxy: " + why + " -> built-in proxy OFF");
    }
}
