package org.telegram.messenger;

import android.graphics.Bitmap;
import android.provider.MediaStore;
import android.text.TextUtils;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;

/**
 * Forwards protected posts the only way Telegram allows: the file is downloaded (when it is not
 * on the phone yet) and sent again as a new message. Text posts are sent again as text.
 * Items go one at a time so the order stays the same as the original posts.
 */
public class SaveContentForwarder implements NotificationCenter.NotificationCenterDelegate {

    private static final SaveContentForwarder[] instances = new SaveContentForwarder[UserConfig.MAX_ACCOUNT_COUNT];

    public static SaveContentForwarder getInstance(int account) {
        SaveContentForwarder f = instances[account];
        if (f == null) {
            synchronized (SaveContentForwarder.class) {
                f = instances[account];
                if (f == null) {
                    instances[account] = f = new SaveContentForwarder(account);
                }
            }
        }
        return f;
    }

    private static class Item {
        MessageObject message;
        long peer;
        boolean hideCaption;
        boolean notify;
        int scheduleDate;
        String waitingFor;
        File loaded;
        boolean triedRef;
        boolean inFlight;
    }

    private final int account;
    private final LinkedList<Item> queue = new LinkedList<>();
    private boolean observing;

    private SaveContentForwarder(int account) {
        this.account = account;
    }

    /**
     * Splits off the protected posts and queues them for re-sending.
     * Returns the posts that can still be forwarded normally (the same list when nothing was taken).
     */
    public static ArrayList<MessageObject> takeProtected(int account, ArrayList<MessageObject> messages, long peer, boolean hideCaption, boolean notify, int scheduleDate) {
        if (!SaveContent.UNLOCK_PROTECTED || messages == null || messages.isEmpty()) {
            return messages;
        }
        ArrayList<MessageObject> rest = new ArrayList<>();
        ArrayList<MessageObject> taken = new ArrayList<>();
        for (MessageObject m : messages) {
            if (SaveContent.isReallyProtected(account, m)) {
                taken.add(m);
            } else {
                rest.add(m);
            }
        }
        if (taken.isEmpty()) {
            return messages;
        }
        String channel = SaveContentServer.channelOf(account, taken.get(0).getDialogId());
        Long dest = SaveContentServer.destOf(account, peer);
        if (channel == null || dest == null || !SaveContentUpdater.flag("server_forward")) {
            // Only the phone can do this one (basic group, private chat, secret
            // chat), or the bot switched server forwarding off remotely.
            getInstance(account).enqueue(taken, peer, hideCaption, notify, scheduleDate);
        } else {
            AndroidUtilities.runOnUIThread(() -> getInstance(account).choose(taken, peer, hideCaption, notify, scheduleDate, channel, dest));
        }
        return rest;
    }

    /** True when every one of these goes through this forwarder (all protected). */
    public static boolean allTaken(int account, ArrayList<MessageObject> messages) {
        if (!SaveContent.UNLOCK_PROTECTED || messages == null || messages.isEmpty()) {
            return false;
        }
        for (MessageObject m : messages) {
            if (!SaveContent.isReallyProtected(account, m)) {
                return false;
            }
        }
        return true;
    }

    private static long sizeOf(MessageObject m) {
        TLRPC.Document d = m.getDocument();
        if (d != null) {
            return d.size;
        }
        if (m.messageOwner != null && m.messageOwner.media != null && m.messageOwner.media.photo != null) {
            TLRPC.PhotoSize s = FileLoader.getClosestPhotoSizeWithSize(m.messageOwner.media.photo.sizes, AndroidUtilities.getPhotoSize());
            return s != null ? s.size : 0;
        }
        return 0;
    }

    /** ⚡ through the bot's servers, or 📱 from this phone. */
    private void choose(ArrayList<MessageObject> taken, long peer, boolean hideCaption, boolean notify, int scheduleDate, String channel, long dest) {
        android.app.Activity activity = org.telegram.ui.LaunchActivity.instance;
        if (activity == null || activity.isFinishing()) {
            enqueue(taken, peer, hideCaption, notify, scheduleDate);
            return;
        }
        long bytes = 0;
        for (MessageObject m : taken) {
            bytes += sizeOf(m);
        }
        String size = bytes > 0 ? AndroidUtilities.formatFileSize(bytes) : "";
        String msg = SaveContent.str(R.string.sc_fwd_count, taken.size()) +
                (size.isEmpty() ? "" : "\n" + SaveContent.str(R.string.sc_fwd_size, size)) +
                "\n\n" + SaveContent.str(R.string.sc_fwd_server_info) +
                "\n" + SaveContent.str(R.string.sc_fwd_phone_info);
        org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(activity);
        b.setTitle(SaveContent.str(R.string.sc_fwd_title));
        b.setMessage(msg);
        b.setPositiveButton(SaveContent.str(R.string.sc_fwd_server), (dialog, which) -> viaServer(taken, peer, hideCaption, notify, scheduleDate, channel, dest));
        b.setNeutralButton(SaveContent.str(R.string.sc_fwd_phone), (dialog, which) -> enqueue(taken, peer, hideCaption, notify, scheduleDate));
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        b.show();
    }

    /** A server forward that stopped at «link your account first». */
    private static class Pending {
        ArrayList<MessageObject> taken;
        long peer;
        boolean hideCaption;
        boolean notify;
        int scheduleDate;
        String channel;
        long dest;
        long at;
    }

    private static final long PENDING_LIFE_MS = 20 * 60 * 1000L;
    private Pending pendingLink;

    /**
     * The bot's Mini App says the account is now linked (web_app_sc_link_done, our
     * own bot only): the forward that was waiting for it starts by itself.
     */
    public void onLinked() {
        AndroidUtilities.runOnUIThread(() -> {
            Pending p = pendingLink;
            pendingLink = null;
            if (p == null || System.currentTimeMillis() - p.at > PENDING_LIFE_MS) {
                return;
            }
            SaveContent.toast(SaveContent.str(R.string.sc_srv_resume));
            viaServer(p.taken, p.peer, p.hideCaption, p.notify, p.scheduleDate, p.channel, p.dest);
        });
    }

    private void viaServer(ArrayList<MessageObject> taken, long peer, boolean hideCaption, boolean notify, int scheduleDate, String channel, long dest) {
        ArrayList<long[]> runs = SaveContentServer.runsOf(taken);
        SaveContent.toast(SaveContent.str(R.string.sc_srv_sending));
        final boolean[] linkAsked = {false};
        final boolean[] okShown = {false};
        for (long[] run : runs) {
            SaveContentServer.forward(account, channel, run[0], run[1], dest, (queued, outcome) -> {
                if (queued) {
                    if (!okShown[0]) {
                        okShown[0] = true;
                        SaveContent.toast(dest == 0
                                ? SaveContent.str(R.string.sc_srv_queued_saved)
                                : SaveContent.str(R.string.sc_srv_queued_chat));
                    }
                    return;
                }
                if ("login_required".equals(outcome)) {
                    if (!linkAsked[0]) {
                        linkAsked[0] = true;
                        // Kept until the link finishes (onLinked), then sent again by itself.
                        Pending pend = new Pending();
                        pend.taken = taken;
                        pend.peer = peer;
                        pend.hideCaption = hideCaption;
                        pend.notify = notify;
                        pend.scheduleDate = scheduleDate;
                        pend.channel = channel;
                        pend.dest = dest;
                        pend.at = System.currentTimeMillis();
                        pendingLink = pend;
                        SaveContent.toast(SaveContent.str(R.string.sc_srv_link_first));
                        android.app.Activity a = org.telegram.ui.LaunchActivity.instance;
                        if (a != null) {
                            org.telegram.messenger.browser.Browser.openUrl(a, SaveContentServer.LINK_URL);
                        }
                    }
                    return;
                }
                if (isTechnical(outcome)) {
                    // The server could not take it: the phone does this run instead.
                    ArrayList<MessageObject> part = new ArrayList<>();
                    for (MessageObject m : taken) {
                        if (m.getId() >= run[0] && m.getId() <= run[1]) {
                            part.add(m);
                        }
                    }
                    SaveContent.toast(SaveContent.str(R.string.sc_srv_fallback, outcome));
                    enqueue(part, peer, hideCaption, notify, scheduleDate);
                    return;
                }
                // A plan refusal (limit, balance, cooldown): the bot chat explains it.
                SaveContent.toast(SaveContent.str(R.string.sc_srv_refused, outcome));
            });
        }
    }

    private static boolean isTechnical(String outcome) {
        if (outcome == null) {
            return true;
        }
        switch (outcome) {
            case "cannot_send":
            case "bad_channel":
            case "bad_range":
            case "network":
            case "no_init_data":
            case "unavailable":
            case "forbidden":
            case "head_failed":
                return true;
        }
        return outcome.startsWith("http_") || outcome.startsWith("session") || outcome.startsWith("chats");
    }

    private void enqueue(ArrayList<MessageObject> messages, long peer, boolean hideCaption, boolean notify, int scheduleDate) {
        AndroidUtilities.runOnUIThread(() -> {
            for (MessageObject m : messages) {
                Item it = new Item();
                it.message = m;
                it.peer = peer;
                it.hideCaption = hideCaption;
                it.notify = notify;
                it.scheduleDate = scheduleDate;
                queue.add(it);
            }
            SaveContent.toast(SaveContent.str(R.string.sc_phone_sending, messages.size()));
            next();
        });
    }

    private void observe(boolean on) {
        if (on == observing) {
            return;
        }
        observing = on;
        NotificationCenter nc = NotificationCenter.getInstance(account);
        if (on) {
            nc.addObserver(this, NotificationCenter.fileLoaded);
            nc.addObserver(this, NotificationCenter.fileLoadFailed);
        } else {
            nc.removeObserver(this, NotificationCenter.fileLoaded);
            nc.removeObserver(this, NotificationCenter.fileLoadFailed);
        }
    }

    private void next() {
        while (!queue.isEmpty()) {
            Item it = queue.peek();
            if (it.waitingFor != null || it.inFlight) {
                return; // still downloading or sending the head item
            }
            if (process(it)) {
                queue.poll();
            } else {
                return;
            }
        }
        observe(false);
    }

    /** Returns true when the item is done (sent or skipped), false when it waits for a download. */
    private boolean process(Item it) {
        MessageObject m = it.message;
        TLRPC.Message msg = m.messageOwner;
        TLRPC.MessageMedia media = msg.media;
        String caption = it.hideCaption ? null : msg.message;
        ArrayList<TLRPC.MessageEntity> entities = it.hideCaption || TextUtils.isEmpty(caption) ? null : msg.entities;

        boolean textOnly = media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage;
        if (textOnly) {
            if (!TextUtils.isEmpty(msg.message)) {
                SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(msg.message, it.peer, null, null, null, true, msg.entities, null, null, it.notify, it.scheduleDate, 0, null, false);
                SendMessagesHelper.getInstance(account).sendMessage(p);
            }
            return true;
        }

        TLRPC.Document document = m.getDocument();
        TLRPC.Photo photo = media.photo;
        if (document == null && photo == null) {
            SaveContent.toast(SaveContent.str(R.string.sc_type_unsupported));
            return true;
        }

        if (!it.triedRef) {
            it.triedRef = true;
            it.inFlight = true;
            sendByReference(it, caption, entities, document, photo);
            return false;
        }

        FileLoader fl = FileLoader.getInstance(account);
        File file = it.loaded != null ? it.loaded : fl.getPathToMessage(msg);
        if (file == null || !file.exists() || file.length() == 0) {
            if (document != null) {
                File other = fl.getPathToAttach(document, true);
                if (other != null && other.exists() && other.length() > 0) {
                    file = other;
                }
            } else {
                TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize());
                File other = fl.getPathToAttach(size, true);
                if (other != null && other.exists() && other.length() > 0) {
                    file = other;
                }
            }
        }
        if (file == null || !file.exists() || file.length() == 0) {
            observe(true);
            if (document != null) {
                it.waitingFor = FileLoader.getAttachFileName(document);
                // A paused video preview may already own this file; restart it as a full download.
                fl.cancelLoadFile(document);
                fl.loadFile(document, m, FileLoader.PRIORITY_HIGH, 0);
            } else {
                TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize());
                it.waitingFor = FileLoader.getAttachFileName(size);
                fl.cancelLoadFile(size);
                fl.loadFile(ImageLocation.getForPhoto(size, photo), m, "jpg", FileLoader.PRIORITY_HIGH, 0);
            }
            return false;
        }

        final File src = file;
        final long peer = it.peer;
        final boolean notify = it.notify;
        final int scheduleDate = it.scheduleDate;
        if (document == null) {
            Utilities.globalQueue.postRunnable(() -> {
                TLRPC.TL_photo newPhoto = SendMessagesHelper.getInstance(account).generatePhotoSizes(src.getAbsolutePath(), null);
                AndroidUtilities.runOnUIThread(() -> {
                    if (newPhoto == null) {
                        SaveContent.toast(SaveContent.str(R.string.sc_photo_prepare_fail));
                        return;
                    }
                    SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(newPhoto, null, peer, null, null, caption, entities, null, new HashMap<>(), notify, scheduleDate, 0, 0, null, false);
                    SendMessagesHelper.getInstance(account).sendMessage(p);
                });
            });
        } else {
            final TLRPC.Document orig = document;
            Utilities.globalQueue.postRunnable(() -> {
                TLRPC.TL_document d = new TLRPC.TL_document();
                d.id = 0;
                d.access_hash = 0;
                d.file_reference = new byte[0];
                d.date = ConnectionsManager.getInstance(account).getCurrentTime();
                d.size = src.length();
                d.dc_id = 0;
                d.mime_type = TextUtils.isEmpty(orig.mime_type) ? "application/octet-stream" : orig.mime_type;
                boolean isVideo = false;
                for (TLRPC.DocumentAttribute a : orig.attributes) {
                    if (a instanceof TLRPC.TL_documentAttributeSticker) {
                        continue;
                    }
                    if (a instanceof TLRPC.TL_documentAttributeVideo) {
                        isVideo = true;
                    }
                    d.attributes.add(a);
                }
                if (isVideo) {
                    try {
                        Bitmap thumb = SendMessagesHelper.createVideoThumbnail(src.getAbsolutePath(), MediaStore.Video.Thumbnails.MINI_KIND);
                        if (thumb != null) {
                            TLRPC.PhotoSize size = ImageLoader.scaleAndSaveImage(thumb, 320, 320, 80, false);
                            if (size != null) {
                                d.thumbs.add(size);
                            }
                        }
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
                AndroidUtilities.runOnUIThread(() -> {
                    SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(d, null, src.getAbsolutePath(), peer, null, null, caption, entities, null, new HashMap<>(), notify, scheduleDate, 0, 0, null, null, false);
                    SendMessagesHelper.getInstance(account).sendMessage(p);
                });
            });
        }
        return true;
    }

    /**
     * Sends the same file again by pointing at the copy already on Telegram's servers (no download, no upload).
     * Telegram may refuse it for protected posts; then the item falls back to download + re-upload.
     */
    private void sendByReference(Item it, String caption, ArrayList<TLRPC.MessageEntity> entities, TLRPC.Document document, TLRPC.Photo photo) {
        TLRPC.TL_messages_sendMedia req = new TLRPC.TL_messages_sendMedia();
        req.peer = MessagesController.getInstance(account).getInputPeer(it.peer);
        if (document != null) {
            TLRPC.TL_inputMediaDocument media = new TLRPC.TL_inputMediaDocument();
            media.id = new TLRPC.TL_inputDocument();
            media.id.id = document.id;
            media.id.access_hash = document.access_hash;
            media.id.file_reference = document.file_reference != null ? document.file_reference : new byte[0];
            req.media = media;
        } else {
            TLRPC.TL_inputMediaPhoto media = new TLRPC.TL_inputMediaPhoto();
            media.id = new TLRPC.TL_inputPhoto();
            media.id.id = photo.id;
            media.id.access_hash = photo.access_hash;
            media.id.file_reference = photo.file_reference != null ? photo.file_reference : new byte[0];
            req.media = media;
        }
        req.message = caption == null ? "" : caption;
        if (entities != null && !entities.isEmpty()) {
            req.entities = entities;
            req.flags |= 8;
        }
        req.random_id = Utilities.random.nextLong();
        req.silent = !it.notify;
        if (it.scheduleDate != 0) {
            req.schedule_date = it.scheduleDate;
            req.flags |= 1024;
        }
        final long started = System.currentTimeMillis();
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            long ms = System.currentTimeMillis() - started;
            if (error == null && response instanceof TLRPC.Updates) {
                FileLog.d("SaveContent byref: OK in " + ms + "ms");
                MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
                AndroidUtilities.runOnUIThread(() -> {
                    SaveContent.toast(SaveContent.str(R.string.sc_byref_ok));
                    it.inFlight = false;
                    if (queue.peek() == it) {
                        queue.poll();
                    }
                    next();
                });
            } else {
                String why = error != null ? error.code + " " + error.text : "no response";
                // Expected for protected content (CHAT_FORWARDS_RESTRICTED): the quick
                // by-reference send can't work, so we fall back to downloading silently.
                // No error is shown — the user never asked for the by-reference attempt.
                FileLog.d("SaveContent byref: REFUSED " + why + " in " + ms + "ms — falling back to download");
                AndroidUtilities.runOnUIThread(() -> {
                    it.inFlight = false;
                    next();
                });
            }
        });
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (queue.isEmpty()) {
            observe(false);
            return;
        }
        Item head = queue.peek();
        if (head.waitingFor == null || args.length == 0 || !head.waitingFor.equals(args[0])) {
            return;
        }
        if (id == NotificationCenter.fileLoadFailed && args.length > 1 && args[1] instanceof Integer && (Integer) args[1] == 1) {
            return; // our own restart of a paused download, not a real failure
        }
        head.waitingFor = null;
        if (id == NotificationCenter.fileLoaded && args.length > 1 && args[1] instanceof File) {
            head.loaded = (File) args[1];
        }
        if (id == NotificationCenter.fileLoadFailed) {
            SaveContent.toast(SaveContent.str(R.string.sc_download_fail));
            queue.poll();
        }
        next();
    }
}
