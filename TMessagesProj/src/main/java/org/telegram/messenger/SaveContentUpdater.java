package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.SystemClock;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Iterator;
import java.util.Locale;

/**
 * Our own app updates and remote switches.
 *
 * The bot answers GET /api/app/update with the newest version (versionCode +
 * versionName), the public channel post that holds its APK, and the switches
 * for the app's riskier features. The APK downloads through Telegram from that
 * post — Telegram's CDN, not our server — and installs with Telegram's own
 * standalone update screen. Android installs it only when it is signed with
 * our key, so a wrong post can never replace the app with someone else's.
 */
public class SaveContentUpdater {

    public static final boolean ENABLED = true;

    static final String URL_UPDATE = "https://telesave.sbs/api/app/update";
    private static final String PREFS = "sc_updater";
    private static final long MIN_GAP_MS = 60 * 60 * 1000L;

    private static long lastCheck;
    private static boolean running;
    // The channel post that carries the APK: the download's parent, so an
    // expired file reference is refreshed from the channel.
    private static volatile MessageObject parentMessage;

    public interface Result {
        /** update: the newer version (with its APK document), or null when there is none. */
        void done(TLRPC.TL_help_appUpdate update);
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Before an APK goes to Android's installer: when the phone has too little
     * free storage, say so plainly and stop. Android itself only shows "There
     * was a problem parsing the package", which reads like a broken file
     * (measured 2026-12-05: 253 MB free, a 155 MB update refused with "Not
     * enough space on existing volume").
     *
     * The installer needs room for its own copy of the APK plus what it unpacks,
     * on top of the storage Android keeps in reserve; getAllocatableBytes already
     * leaves that reserve out. Twice the APK is a safe estimate. Any error here
     * lets the install go ahead, as it did before this check.
     *
     * @return true when the install was stopped and the message shown
     */
    public static boolean blockedBySpace(Activity activity, File apk, Theme.ResourcesProvider resourcesProvider) {
        if (activity == null || apk == null) {
            return false;
        }
        try {
            long need = apk.length() * 2;
            long free;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                StorageManager sm = (StorageManager) activity.getSystemService(Context.STORAGE_SERVICE);
                free = sm.getAllocatableBytes(StorageManager.UUID_DEFAULT);
            } else {
                free = new StatFs(Environment.getDataDirectory().getPath()).getAvailableBytes();
            }
            if (need <= 0 || free >= need) {
                return false;
            }
            long mb = 1024L * 1024L;
            long missing = Math.max(100 * mb, ((need - free) + 50 * mb - 1) / (50 * mb) * (50 * mb));
            FileLog.d("SaveContent update: not enough storage, free " + free + ", need " + need);
            new AlertDialog.Builder(activity, resourcesProvider)
                    .setTitle(SaveContent.str(R.string.sc_update_no_space_title))
                    .setMessage(SaveContent.str(R.string.sc_update_no_space, AndroidUtilities.formatFileSize(missing)))
                    .setPositiveButton(LocaleController.getString(R.string.OK), null)
                    .show();
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /**
     * Deletes update APKs that are already installed. The update downloads into
     * the cache and nothing removes it after the install: 155 MB left behind on
     * the phone (measured 2026-12-05). Only a file that is this app (same
     * package) at the installed version or older goes; a newer one that is
     * downloaded but not installed yet stays, so "Update now" still works.
     * Runs off the UI thread at every update check.
     */
    static void removeInstalledApks() {
        try {
            File dir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE);
            File[] files = dir == null ? null : dir.listFiles((d, n) -> n.toLowerCase(Locale.US).endsWith(".apk"));
            if (files == null || files.length == 0) {
                return;
            }
            Context c = ApplicationLoader.applicationContext;
            String pkg = c.getPackageName();
            int current = currentCode();
            if (current <= 0) {
                return;
            }
            for (File f : files) {
                PackageInfo p = c.getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), 0);
                if (p == null || !pkg.equals(p.packageName) || p.versionCode > current) {
                    continue;
                }
                long size = f.length();
                if (f.delete()) {
                    FileLog.d("SaveContent update: removed installed APK " + f.getName() + " (" + p.versionCode + ", " + size + " bytes)");
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** What the APK download should name as its parent. */
    public static Object parent() {
        MessageObject m = parentMessage;
        return m != null ? m : "update";
    }

    /**
     * A remote switch. Every feature is ON unless the bot's config turns it off,
     * so a phone that never reached the server keeps working as built.
     */
    public static boolean flag(String name) {
        try {
            return prefs().getBoolean("flag_" + name, true);
        } catch (Throwable e) {
            return true;
        }
    }

    static int currentCode() {
        try {
            PackageInfo p = ApplicationLoader.applicationContext.getPackageManager().getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0);
            return p.versionCode;
        } catch (Throwable e) {
            return 0;
        }
    }

    /**
     * Asks the bot for the newest version. Returns false when nothing was
     * started (a check is running, or one ran less than an hour ago and this
     * one is not forced); the callback then never runs.
     */
    public static boolean check(int account, boolean force, Result cb) {
        long now = SystemClock.elapsedRealtime();
        if (running || (!force && lastCheck != 0 && now - lastCheck < MIN_GAP_MS)) {
            return false;
        }
        running = true;
        lastCheck = now;
        Utilities.globalQueue.postRunnable(() -> {
            SaveContentCrash.sendPending();
            removeInstalledApks();
            org.telegram.messenger.voip.SaveContentCallRelay.refresh(url -> {
                try {
                    return get(url);
                } catch (Throwable e) {
                    return null;
                }
            });
            SaveContentAutoProxy.refresh(url -> {
                try {
                    return get(url);
                } catch (Throwable e) {
                    return null;
                }
            });
            if (org.telegram.messenger.voip.SaveContentCallRelay.autoMode()) {
                org.telegram.messenger.voip.SaveContentCallProbe.kick();
            }
            JSONObject res = null;
            try {
                res = new JSONObject(get(URL_UPDATE));
            } catch (Throwable e) {
                FileLog.e(e);
            }
            if (res == null || !res.optBoolean("ok")) {
                finish(cb, null, null);
                return;
            }
            saveFlags(res.optJSONObject("flags"));
            JSONObject latest = res.optJSONObject("latest");
            int current = currentCode();
            if (latest == null || latest.optInt("code") <= current) {
                FileLog.d("SaveContent update: latest " + (latest == null ? "none" : latest.optInt("code")) + ", installed " + current);
                finish(cb, null, null);
                return;
            }
            if (!UserConfig.getInstance(account).isClientActivated()) {
                finish(cb, null, null); // the APK comes through Telegram: needs a logged-in account
                return;
            }
            String channel = latest.optString("channel");
            int pickedId = latest.optInt("msg_id");
            // one file per processor type: take the one matching this app's own native code
            // (a 32-bit build on a 64-bit phone runs as a 32-bit process and stays 32-bit)
            JSONObject abis = latest.optJSONObject("abis");
            String myAbi = android.os.Process.is64Bit() ? "arm64-v8a" : "armeabi-v7a";
            if (abis != null && abis.optInt(myAbi) > 0) {
                pickedId = abis.optInt(myAbi);
            }
            final int msgId = pickedId;
            prefs().edit().putString("channel", channel).putInt("msg_id", msgId).apply();
            fetchPost(account, channel, msgId, (response, error) -> {
                TLRPC.Message msg = apkMessage(response);
                if (msg == null) {
                    FileLog.d("SaveContent update: no APK in @" + channel + "/" + msgId + " " + (error != null ? error.text : ""));
                    finish(cb, null, null);
                    return;
                }
                TLRPC.TL_help_appUpdate u = new TLRPC.TL_help_appUpdate();
                u.id = latest.optInt("code");
                u.version = latest.optString("name");
                u.document = msg.media.document;
                u.flags = 2; // FLAG_1: has document
                u.can_not_skip = latest.optInt("force_below") > current;
                u.text = notes(latest.optJSONObject("notes"));
                finish(cb, u, msg);
            });
        });
        return true;
    }

    private static void finish(Result cb, TLRPC.TL_help_appUpdate update, TLRPC.Message msg) {
        AndroidUtilities.runOnUIThread(() -> {
            running = false;
            if (msg != null) {
                try {
                    parentMessage = new MessageObject(UserConfig.selectedAccount, msg, false, false);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
            if (cb != null) {
                cb.done(update);
            }
        });
    }

    private static String notes(JSONObject notes) {
        if (notes == null) {
            return "";
        }
        String lang = SaveContentServer.appLang();
        String t = notes.optString(lang, "");
        if (TextUtils.isEmpty(t)) {
            t = notes.optString("en", "");
        }
        return t;
    }

    private static void saveFlags(JSONObject flags) {
        SharedPreferences.Editor e = prefs().edit();
        for (String k : prefs().getAll().keySet()) {
            if (k.startsWith("flag_")) {
                e.remove(k);
            }
        }
        if (flags != null) {
            Iterator<String> it = flags.keys();
            while (it.hasNext()) {
                String k = it.next();
                e.putBoolean("flag_" + k, flags.optBoolean(k, true));
            }
        }
        e.apply();
    }

    /** The message in the response that carries an APK. */
    private static TLRPC.Message apkMessage(TLObject response) {
        if (!(response instanceof TLRPC.messages_Messages)) {
            return null;
        }
        for (TLRPC.Message m : ((TLRPC.messages_Messages) response).messages) {
            if (m == null || m.media == null || m.media.document == null) {
                continue;
            }
            TLRPC.Document d = m.media.document;
            String name = FileLoader.getDocumentFileName(d);
            if ("application/vnd.android.package-archive".equals(d.mime_type) || (name != null && name.toLowerCase().endsWith(".apk"))) {
                return m;
            }
        }
        return null;
    }

    /** channels.getMessages for the post, resolving the channel first when needed. */
    private static void fetchPost(int account, String username, int msgId, RequestDelegate done) {
        MessagesController mc = MessagesController.getInstance(account);
        TLObject cached = mc.getUserOrChat(username);
        if (cached instanceof TLRPC.Chat) {
            getMessages(account, (TLRPC.Chat) cached, msgId, done);
            return;
        }
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = username;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (response instanceof TLRPC.TL_contacts_resolvedPeer) {
                TLRPC.TL_contacts_resolvedPeer r = (TLRPC.TL_contacts_resolvedPeer) response;
                AndroidUtilities.runOnUIThread(() -> {
                    mc.putUsers(r.users, false);
                    mc.putChats(r.chats, false);
                    if (!r.chats.isEmpty()) {
                        getMessages(account, r.chats.get(0), msgId, done);
                    } else {
                        done.run(null, error);
                    }
                });
            } else {
                done.run(null, error);
            }
        });
    }

    private static void getMessages(int account, TLRPC.Chat chat, int msgId, RequestDelegate done) {
        TLRPC.TL_channels_getMessages req = new TLRPC.TL_channels_getMessages();
        req.channel = MessagesController.getInputChannel(chat);
        req.id.add(msgId);
        ConnectionsManager.getInstance(account).sendRequest(req, done);
    }

    /**
     * FileRefController asks for a fresh file reference of an "update" download
     * here, never from Telegram's own help.getAppUpdate (whose answer is
     * Telegram's APK). Always handles it: no stored post answers with an error.
     */
    public static void refreshFileReference(int account, RequestDelegate done) {
        String channel = prefs().getString("channel", null);
        int msgId = prefs().getInt("msg_id", 0);
        if (TextUtils.isEmpty(channel) || msgId <= 0) {
            TLRPC.TL_error err = new TLRPC.TL_error();
            err.code = 400;
            err.text = "SC_NO_UPDATE_POST";
            done.run(null, err);
            return;
        }
        AndroidUtilities.runOnUIThread(() -> fetchPost(account, channel, msgId, done));
    }

    static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
        }
        c.disconnect();
        return out.toString("UTF-8");
    }
}
