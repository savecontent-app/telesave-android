package org.telegram.messenger;

import android.content.Context;

import org.telegram.messenger.secretmedia.EncryptedFileInputStream;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * View-once and timed media are saved the moment they arrive, silently: the file
 * is downloaded but never marked read, so the sender is not told it was opened
 * and the message stays in the chat as "not viewed". The user keeps a copy.
 *
 * This is the owner's private test build only (SaveContent.UNLOCK_SELF_DESTRUCT).
 */
public class SaveContentSelfDestruct implements NotificationCenter.NotificationCenterDelegate {

    private static final SaveContentSelfDestruct[] instances = new SaveContentSelfDestruct[UserConfig.MAX_ACCOUNT_COUNT];

    public static SaveContentSelfDestruct getInstance(int account) {
        SaveContentSelfDestruct s = instances[account];
        if (s == null) {
            synchronized (SaveContentSelfDestruct.class) {
                s = instances[account];
                if (s == null) {
                    instances[account] = s = new SaveContentSelfDestruct(account);
                }
            }
        }
        return s;
    }

    private final int account;
    private final Set<String> seen = Collections.synchronizedSet(new HashSet<>());
    // file name → message it belongs to, while a silent download runs.
    private final java.util.Map<String, MessageObject> waiting = Collections.synchronizedMap(new java.util.HashMap<>());
    private boolean observing;

    private SaveContentSelfDestruct(int account) {
        this.account = account;
    }

    private static boolean isOnce(MessageObject m) {
        if (m == null || m.messageOwner == null) {
            return false;
        }
        try {
            return m.isSecretMedia() || m.isVoiceOnce() || m.isRoundOnce();
        } catch (Throwable e) {
            return false;
        }
    }

    /** Called with the new messages of a dialog. Grabs any view-once / timed media. */
    public static void onNewMessages(int account, java.util.List<MessageObject> messages) {
        if (!SaveContent.UNLOCK_SELF_DESTRUCT || messages == null || messages.isEmpty()) {
            return;
        }
        SaveContentSelfDestruct self = getInstance(account);
        for (MessageObject m : messages) {
            if (m != null && !m.isOut() && isOnce(m)) {
                self.capture(m);
            }
        }
    }

    private String key(MessageObject m) {
        return m.getDialogId() + "_" + m.getId() + "_" + m.messageOwner.random_id;
    }

    private void capture(MessageObject m) {
        final String k = key(m);
        if (!seen.add(k)) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            FileLoader fl = FileLoader.getInstance(account);
            File file = existing(m);
            if (file != null) {
                save(m, file);
                return;
            }
            // Download it silently. This never marks the message read.
            TLRPC.Document doc = m.getDocument();
            if (doc != null) {
                String name = FileLoader.getAttachFileName(doc);
                waiting.put(name, m);
                observe(true);
                fl.loadFile(doc, m, FileLoader.PRIORITY_HIGH, 0);
            } else if (m.messageOwner.media != null && m.messageOwner.media.photo instanceof TLRPC.TL_photo) {
                TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(m.messageOwner.media.photo.sizes, AndroidUtilities.getPhotoSize());
                if (size != null) {
                    String name = FileLoader.getAttachFileName(size);
                    waiting.put(name, m);
                    observe(true);
                    fl.loadFile(ImageLocation.getForPhoto(size, m.messageOwner.media.photo), m, "jpg", FileLoader.PRIORITY_HIGH, 0);
                }
            }
        });
    }

    /** The plain or still-encrypted file for this message, if it is already on disk. */
    private File existing(MessageObject m) {
        try {
            if (m.messageOwner.attachPath != null) {
                File f = new File(m.messageOwner.attachPath);
                if (f.exists() && f.length() > 0) {
                    return f;
                }
            }
        } catch (Throwable ignore) {
        }
        File f = FileLoader.getInstance(account).getPathToMessage(m.messageOwner);
        if (f != null && f.exists() && f.length() > 0) {
            return f;
        }
        if (f != null) {
            File enc = new File(f.getAbsolutePath() + ".enc");
            if (enc.exists() && enc.length() > 0) {
                return enc;
            }
        }
        return null;
    }

    private void observe(boolean on) {
        if (on == observing) {
            return;
        }
        observing = on;
        NotificationCenter nc = NotificationCenter.getInstance(account);
        if (on) {
            nc.addObserver(this, NotificationCenter.fileLoaded);
        } else {
            nc.removeObserver(this, NotificationCenter.fileLoaded);
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id != NotificationCenter.fileLoaded || args.length == 0) {
            return;
        }
        String name = (String) args[0];
        MessageObject m = waiting.remove(name);
        if (m == null) {
            return;
        }
        if (waiting.isEmpty()) {
            observe(false);
        }
        File file = args.length > 1 && args[1] instanceof File ? (File) args[1] : existing(m);
        if (file != null && file.exists()) {
            save(m, file);
        }
    }

    /** Decrypts when needed and keeps a copy; never touches the message's read state. */
    private void save(MessageObject m, File file) {
        final Context ctx = ApplicationLoader.applicationContext;
        final boolean video = safe(m::isVideo) || safe(m::isRoundVideo);
        final boolean photo = safe(m::isPhoto);
        final boolean voice = safe(m::isVoice);
        final File keyFile = keyFor(file);
        Utilities.globalQueue.postRunnable(() -> {
            try {
                File out = decoded(file, keyFile, video ? ".mp4" : photo ? ".jpg" : voice ? ".ogg" : extOf(m));
                if (out == null) {
                    return;
                }
                if (photo || video) {
                    AndroidUtilities.runOnUIThread(() -> MediaController.saveFile(out.getAbsolutePath(), ctx, photo ? 0 : 1, null, null, uri -> {
                    }, false));
                }
                // Voice and other files stay in the SaveContent folder (sc_export).
                FileLog.d("SaveContent self-destruct saved " + out.getName() + " from dialog " + m.getDialogId());
                keepInChat(m, out);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    /**
     * Turns the view-once / timed message into a normal one, in place: clears the
     * timer and points it at the saved file, so it shows in the chat as an ordinary
     * photo/video instead of a blurred "view once" bubble. Regular chats only —
     * secret-chat messages are left as they are (the copy is in the gallery).
     */
    private void keepInChat(MessageObject m, File plain) {
        if (m.messageOwner instanceof TLRPC.TL_message_secret) {
            return;
        }
        if (plain == null || !plain.exists() || plain.length() == 0) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                TLRPC.Message msg = m.messageOwner;
                if (msg.media != null) {
                    msg.media.ttl_seconds = 0;
                }
                msg.ttl = 0;
                msg.attachPath = plain.getAbsolutePath();
                m.attachPathExists = true;
                m.mediaExists = true;
                MessagesStorage.getInstance(account).replaceMessageIfExists(msg, null, null, true);
                FileLog.d("SaveContent once: kept in chat id=" + m.getId());
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private interface BoolFn {
        boolean run();
    }

    private static boolean safe(BoolFn f) {
        try {
            return f.run();
        } catch (Throwable e) {
            return false;
        }
    }

    private static File keyFor(File file) {
        File dir = FileLoader.getInternalCacheDir();
        String name = file.getName();
        File k1 = new File(dir, name + ".key");
        if (k1.exists()) {
            return k1;
        }
        File k2 = new File(dir, name + ".enc.key");
        if (k2.exists()) {
            return k2;
        }
        if (name.endsWith(".enc")) {
            File k3 = new File(dir, name.substring(0, name.length() - 4) + ".key");
            if (k3.exists()) {
                return k3;
            }
        }
        return null;
    }

    private static String extOf(MessageObject m) {
        try {
            TLRPC.Document d = m.getDocument();
            if (d != null && d.file_name_fixed != null) {
                int i = d.file_name_fixed.lastIndexOf('.');
                if (i > 0) {
                    return d.file_name_fixed.substring(i);
                }
            }
        } catch (Throwable ignore) {
        }
        return ".bin";
    }

    /** Copies the file to the SaveContent folder, decrypting it first when it is encrypted. */
    private static File decoded(File src, File keyFile, String ext) throws Exception {
        File dir = new File(ApplicationLoader.applicationContext.getExternalCacheDir(), "sc_export");
        dir.mkdirs();
        File out = new File(dir, "once_" + System.currentTimeMillis() + "_" + Math.abs(src.getName().hashCode() % 10000) + ext);
        if (keyFile != null && keyFile.exists()) {
            try (InputStream in = new EncryptedFileInputStream(src, keyFile); FileOutputStream fos = new FileOutputStream(out)) {
                copy(in, fos);
            }
        } else {
            AndroidUtilities.copyFile(src, out);
        }
        return out.length() > 0 ? out : null;
    }

    private static void copy(InputStream in, FileOutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf, 0, buf.length)) > 0) {
            out.write(buf, 0, n);
        }
    }
}
