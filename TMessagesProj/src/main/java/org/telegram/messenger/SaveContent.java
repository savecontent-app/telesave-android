package org.telegram.messenger;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.widget.Toast;

import org.telegram.messenger.secretmedia.EncryptedFileInputStream;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * SaveContent switches and helpers.
 *
 * UNLOCK_PROTECTED     - save, copy and forward posts from chats with "restrict saving content".
 * UNLOCK_SCREEN        - allow screenshots and screen recording everywhere.
 * UNLOCK_SELF_DESTRUCT - keep a copy of view-once and timed media (incl. secret chats) in the gallery.
 *
 * All three are on for the public build (owner's decision, 2026-12-03) and can be switched off remotely.
 */
public class SaveContent {

    // ON by default; the bot can switch each one off remotely (config
    // app_update → flags: protected / screen / view_once). Read once per app
    // start, so a change takes effect from the next launch.
    // The user's switch (Settings → TeleSave) AND the bot's remote flag;
    // SaveContentSettings.apply() refreshes them when the user changes one.
    public static boolean UNLOCK_PROTECTED = SaveContentSettings.on(SaveContentSettings.SAVE_PROTECTED);
    public static boolean UNLOCK_SCREEN = SaveContentSettings.on(SaveContentSettings.SCREENSHOTS);
    public static boolean UNLOCK_SELF_DESTRUCT = SaveContentSettings.on(SaveContentSettings.VIEW_ONCE);

    // Our own bot. The link bridge (BotWebViewContainer) only accepts a login
    // token when the open Mini App belongs to this exact bot, so no other Mini
    // App can reach it. Compared case-insensitively.
    public static final String BOT_USERNAME = "SaveContent_resRoBot";

    // Messages that came from the server marked as protected, before the flag was cleared for the UI.
    private static final Set<String> protectedMessages = Collections.synchronizedSet(new HashSet<>());

    private static String key(int account, long dialogId, int id) {
        return account + "_" + dialogId + "_" + id;
    }

    /** Called from MessageObject: remembers the real flag, then clears it so the UI offers save/copy/forward. */
    public static boolean takeNoForwards(int account, TLRPC.Message message) {
        if (message == null || !message.noforwards) {
            return false;
        }
        if (UNLOCK_PROTECTED) {
            protectedMessages.add(key(account, MessageObject.getDialogId(message), message.id));
            message.noforwards = false;
        }
        return true;
    }

    /** True when Telegram's servers would refuse a normal forward of this message. */
    public static boolean isReallyProtected(int account, MessageObject m) {
        if (m == null || m.messageOwner == null) {
            return false;
        }
        if (m.scProtected || m.messageOwner.noforwards) {
            return true;
        }
        long did = m.getDialogId();
        if (protectedMessages.contains(key(account, did, m.getId()))) {
            return true;
        }
        MessagesController mc = MessagesController.getInstance(account);
        if (did < 0) {
            TLRPC.Chat chat = mc.getChat(-did);
            if (chat != null) {
                if (chat.noforwards) {
                    return true;
                }
                if (chat.migrated_to != null) {
                    TLRPC.Chat to = mc.getChat(chat.migrated_to.channel_id);
                    if (to != null && to.noforwards) {
                        return true;
                    }
                }
            }
        } else if (did > 0) {
            TLRPC.UserFull uf = mc.getUserFull(did);
            if (uf != null && (uf.noforwards_my_enabled || uf.noforwards_peer_enabled)) {
                return true;
            }
        }
        return false;
    }

    // Our own strings live in Android XML resources, not in Telegram's compiled
    // string table, so LocaleController.getString returns LOC_ERR for them. Read
    // them straight from the app resources, which Telegram keeps on the chosen
    // locale.
    public static String str(int res) {
        try {
            return localized().getString(res);
        } catch (Throwable e) {
            return "";
        }
    }

    public static String str(int res, Object... args) {
        try {
            return localized().getString(res, args);
        } catch (Throwable e) {
            return "";
        }
    }

    private static Context localizedCtx;
    private static java.util.Locale localizedFor;

    // The app context on the language chosen in the app (LocaleController),
    // which can differ from the phone's: our texts then match Telegram's.
    private static synchronized Context localized() {
        Context app = ApplicationLoader.applicationContext;
        java.util.Locale l = null;
        try {
            l = LocaleController.getInstance().getCurrentLocale();
        } catch (Throwable ignore) {
        }
        if (l == null) {
            return app;
        }
        if (localizedCtx == null || !l.equals(localizedFor)) {
            android.content.res.Configuration c = new android.content.res.Configuration(app.getResources().getConfiguration());
            c.setLocale(l);
            localizedCtx = app.createConfigurationContext(c);
            localizedFor = l;
        }
        return localizedCtx;
    }

    // The name shown instead of "Telegram" on our own screens (the intro).
    public static final String BRAND = "TeleSave";

    // How language packs spell Telegram's name. Only used on screens about the
    // app itself; Telegram's services (Premium, Stars, ...) keep their names.
    private static final String[] TELEGRAM_NAMES = {
            "Telegram", "TELEGRAM",
            "تيليجرام", // تيليجرام
            "تيليغرام", // تيليغرام
            "تليجرام",       // تليجرام
            "تلغرام",             // تلغرام
            "تلجرام",             // تلجرام
            "تلگرام",             // تلگرام
            "تێلێگرام", // تێلێگرام
            "טלגרם",                   // טלגרם
            "Телеграм", // Телеграм
            "टेलीग्राम", // टेलीग्राम
            "텔레그램",                          // 텔레그램
    };

    /**
     * Our name drawn in white, bold, to fill a box of the given size (dp), for
     * the places where Telegram shows its wordmark picture; tint it like the
     * picture was tinted (a MULTIPLY color filter).
     */
    public static Drawable brandWordmark(Context ctx, float widthDp, float heightDp) {
        int w = AndroidUtilities.dp(widthDp), h = AndroidUtilities.dp(heightDp);
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xffffffff);
        p.setTypeface(AndroidUtilities.bold());
        p.setTextSize(h * 0.92f);
        float tw = p.measureText(BRAND);
        if (tw > w) {
            p.setTextSize(p.getTextSize() * w / tw);
            tw = p.measureText(BRAND);
        }
        Paint.FontMetrics fm = p.getFontMetrics();
        Bitmap b = Bitmap.createBitmap(Math.max(1, (int) Math.ceil(tw)), h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawText(BRAND, 0, (h - fm.ascent - fm.descent) / 2f, p);
        BitmapDrawable d = new BitmapDrawable(ctx.getResources(), b);
        d.setBounds(0, 0, b.getWidth(), b.getHeight());
        return d;
    }

    /** The text with Telegram's name replaced by ours. */
    public static String brand(String text) {
        if (text == null) {
            return null;
        }
        for (String name : TELEGRAM_NAMES) {
            if (text.contains(name)) {
                text = text.replace(name, BRAND);
            }
        }
        return text;
    }

    public static void toast(String text) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_SHORT).show();
            } catch (Exception ignore) {
            }
        });
    }

    /**
     * A stable folder for saved copies — the app's external files dir, which
     * survives a cache clear and is removed only on uninstall. The old sc_export
     * cache folder was wiped by Android under storage pressure, which took the
     * in-chat view-once copies with it.
     */
    public static File vaultDir() {
        Context ctx = ApplicationLoader.applicationContext;
        File base = ctx.getExternalFilesDir(null);
        if (base == null) {
            base = ctx.getFilesDir();
        }
        File dir = new File(base, "SaveContent");
        dir.mkdirs();
        return dir;
    }

    private static File exportDir() {
        return vaultDir();
    }

    /** Saves the decoded picture of a view-once / timed photo to the gallery. */
    public static void saveSelfDestructPhoto(Context context, Bitmap bitmap) {
        if (!UNLOCK_SELF_DESTRUCT || bitmap == null || bitmap.isRecycled()) {
            return;
        }
        final Bitmap copy;
        try {
            copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable e) {
            FileLog.e(e);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                File out = new File(exportDir(), "sc_" + System.currentTimeMillis() + ".jpg");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    copy.compress(Bitmap.CompressFormat.JPEG, 95, fos);
                }
                copy.recycle();
                AndroidUtilities.runOnUIThread(() -> MediaController.saveFile(out.getAbsolutePath(), context, 0, null, null, uri -> toast(SaveContent.str(R.string.sc_photo_saved)), false));
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    /** Saves a view-once / timed video to the gallery, decrypting it first when it is stored encrypted. */
    public static void saveSelfDestructVideo(Context context, File plain, File encrypted) {
        if (!UNLOCK_SELF_DESTRUCT) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                File out = new File(exportDir(), "sc_" + System.currentTimeMillis() + ".mp4");
                if (plain != null && plain.exists() && plain.length() > 0) {
                    AndroidUtilities.copyFile(plain, out);
                } else if (encrypted != null && encrypted.exists()) {
                    File keyFile = new File(FileLoader.getInternalCacheDir(), encrypted.getName() + ".key");
                    try (InputStream in = new EncryptedFileInputStream(encrypted, keyFile); FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf, 0, buf.length)) > 0) {
                            fos.write(buf, 0, n);
                        }
                    }
                } else {
                    return;
                }
                AndroidUtilities.runOnUIThread(() -> MediaController.saveFile(out.getAbsolutePath(), context, 1, null, null, uri -> toast(SaveContent.str(R.string.sc_video_saved)), false));
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }
}
