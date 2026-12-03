package org.telegram.messenger;

import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;

/**
 * Crash reports to the bot (POST /api/app/crash). A crash is written to a small
 * file at the moment it happens; the next launch sends it. The report holds the
 * stack, the app version and the phone model — no account, name or number.
 */
public class SaveContentCrash {

    static final String URL_CRASH = "https://telesave.sbs/api/app/crash";
    private static final int MAX_FILES = 5;
    private static final int MAX_STACK = 6000;
    private static final long MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;
    private static boolean installed;

    private static File dir() {
        File d = new File(ApplicationLoader.applicationContext.getFilesDir(), "sc_crash");
        d.mkdirs();
        return d;
    }

    /** Wraps the existing handler; Telegram's own crash handling still runs after ours. */
    public static void install() {
        if (installed || ApplicationLoader.applicationContext == null) {
            return;
        }
        installed = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            try {
                write(thread, e);
            } catch (Throwable ignore) {
            }
            if (prev != null) {
                prev.uncaughtException(thread, e);
            } else {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });
    }

    private static void write(Thread thread, Throwable e) throws Exception {
        File[] old = dir().listFiles();
        if (old != null && old.length >= MAX_FILES) {
            return; // a crash loop: the first few reports are enough
        }
        String stack = Log.getStackTraceString(e);
        if (stack.length() > MAX_STACK) {
            stack = stack.substring(0, MAX_STACK);
        }
        JSONObject j = new JSONObject();
        String version = "";
        int code = 0;
        try {
            PackageInfo p = ApplicationLoader.applicationContext.getPackageManager().getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0);
            version = p.versionName;
            code = p.versionCode;
        } catch (Throwable ignore) {
        }
        j.put("version", version);
        j.put("code", code);
        j.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        j.put("android", Build.VERSION.SDK_INT);
        j.put("thread", thread != null ? thread.getName() : "");
        j.put("stack", stack);
        j.put("at", System.currentTimeMillis() / 1000);
        File f = new File(dir(), "crash_" + System.currentTimeMillis() + ".json");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(j.toString().getBytes("UTF-8"));
        }
    }

    /** Sends the reports left by earlier crashes. Runs off the UI thread. */
    public static void sendPending() {
        try {
            File[] files = dir().listFiles();
            if (files == null || files.length == 0) {
                return;
            }
            Arrays.sort(files);
            for (File f : files) {
                if (System.currentTimeMillis() - f.lastModified() > MAX_AGE_MS) {
                    f.delete();
                    continue;
                }
                byte[] body = new byte[(int) Math.min(f.length(), 64 * 1024)];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0, n;
                    while (off < body.length && (n = in.read(body, off, body.length - off)) > 0) {
                        off += n;
                    }
                }
                int status = post(body);
                FileLog.d("SaveContent crash report " + f.getName() + " → " + status);
                if (status == 200 || status == 400) {
                    f.delete(); // sent, or the server will never take it
                } else {
                    break; // offline or rate-limited: try next launch
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static int post(byte[] body) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(URL_CRASH).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
            }
            int code = c.getResponseCode();
            c.disconnect();
            return code;
        } catch (Throwable e) {
            return 0;
        }
    }
}
