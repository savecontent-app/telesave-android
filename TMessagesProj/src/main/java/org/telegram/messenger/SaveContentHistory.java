package org.telegram.messenger;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.StyleSpan;
import android.graphics.Typeface;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Deleted messages and edit history, kept on the phone.
 *
 * Deleted: when someone deletes a message, Telegram tells the app with an
 * update; with "Keep deleted messages" on, the app does not remove the message
 * and remembers it was deleted, and its bubble shows 🗑 before the time.
 * Telegram gives the ids of a private chat or basic group without the chat, so
 * those are kept by id alone (ids are unique per account outside channels);
 * channel ids are kept with their channel.
 *
 * Edits: before an edit is applied, the text it replaces is read from the
 * app's own message store and kept with its date; the message menu then shows
 * "Edit history".
 *
 * Only what reached this phone can be kept: a message deleted before the app
 * ever received it is gone. Secret chats delete through their own encrypted
 * messages and are not covered.
 */
public class SaveContentHistory {

    private static final String DB_NAME = "sc_history.db";
    private static final DispatchQueue queue = new DispatchQueue("scHistory");
    private static final Set<String> deleted = Collections.synchronizedSet(new HashSet<>());
    private static final Set<String> edited = Collections.synchronizedSet(new HashSet<>());
    private static volatile boolean loaded;
    private static Helper helper;

    private static class Helper extends SQLiteOpenHelper {
        Helper(Context c) {
            super(c, DB_NAME, null, 1);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE deleted (account INTEGER, scope INTEGER, mid INTEGER, at INTEGER, PRIMARY KEY (account, scope, mid))");
            db.execSQL("CREATE TABLE edits (account INTEGER, dialog INTEGER, mid INTEGER, at INTEGER, text TEXT)");
            db.execSQL("CREATE INDEX edits_msg ON edits (account, dialog, mid)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        }
    }

    private static SQLiteDatabase db() {
        if (helper == null) {
            helper = new Helper(ApplicationLoader.applicationContext);
        }
        return helper.getWritableDatabase();
    }

    private static String key(int account, long scope, int mid) {
        return account + "_" + scope + "_" + mid;
    }

    /** Channel messages are kept with their channel; all others by id alone. */
    private static long scopeOf(TLRPC.Message m) {
        return m != null && m.peer_id != null && m.peer_id.channel_id != 0 ? -m.peer_id.channel_id : 0;
    }

    /** Loads what is kept, off the UI thread; called once at app start. */
    public static void init() {
        queue.postRunnable(() -> {
            try {
                SQLiteDatabase d = db();
                try (Cursor c = d.rawQuery("SELECT account, scope, mid FROM deleted", null)) {
                    while (c.moveToNext()) {
                        deleted.add(key(c.getInt(0), c.getLong(1), c.getInt(2)));
                    }
                }
                try (Cursor c = d.rawQuery("SELECT DISTINCT account, dialog, mid FROM edits", null)) {
                    while (c.moveToNext()) {
                        edited.add(key(c.getInt(0), c.getLong(1), c.getInt(2)));
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            loaded = true;
            if (!deleted.isEmpty() || !edited.isEmpty()) {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    changed(a);
                }
            }
        });
    }

    private static void changed(int account) {
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.scHistoryChanged));
    }

    public static boolean isDeleted(int account, MessageObject m) {
        if (m == null || m.messageOwner == null || m.getId() <= 0 || deleted.isEmpty()) {
            return false;
        }
        return deleted.contains(key(account, scopeOf(m.messageOwner), m.getId()));
    }

    public static boolean hasEdits(int account, MessageObject m) {
        if (m == null || m.getId() <= 0 || edited.isEmpty()) {
            return false;
        }
        return edited.contains(key(account, m.getDialogId(), m.getId()));
    }

    /**
     * Called for a delete update. Returns true when the messages are kept: the
     * caller then leaves them in place instead of deleting them.
     *
     * @param channelDialog -channel_id for a channel's update, 0 otherwise
     */
    public static boolean keepDeleted(int account, long channelDialog, List<Integer> mids) {
        if (mids == null || mids.isEmpty() || !SaveContentSettings.on(SaveContentSettings.KEEP_DELETED)) {
            return false;
        }
        final ArrayList<Integer> ids = new ArrayList<>(mids);
        final int at = (int) (System.currentTimeMillis() / 1000);
        for (int mid : ids) {
            deleted.add(key(account, channelDialog, mid));
        }
        queue.postRunnable(() -> {
            try {
                SQLiteDatabase d = db();
                d.beginTransaction();
                try {
                    for (int mid : ids) {
                        ContentValues v = new ContentValues();
                        v.put("account", account);
                        v.put("scope", channelDialog);
                        v.put("mid", mid);
                        v.put("at", at);
                        d.insertWithOnConflict("deleted", null, v, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                    d.setTransactionSuccessful();
                } finally {
                    d.endTransaction();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
        FileLog.d("SaveContent kept " + ids.size() + " deleted message(s) scope=" + channelDialog);
        changed(account);
        return true;
    }

    /**
     * Called for an edit update, before it is stored: keeps the text it
     * replaces. The read runs on the message store's own queue, so it happens
     * before the edit is written there.
     */
    public static void beforeEdit(int account, TLRPC.Message incoming) {
        if (incoming == null || incoming.id <= 0 || !SaveContentSettings.on(SaveContentSettings.EDIT_HISTORY)) {
            return;
        }
        final long did = MessageObject.getDialogId(incoming);
        final int mid = incoming.id;
        final String newText = incoming.message == null ? "" : incoming.message;
        final MessagesStorage st = MessagesStorage.getInstance(account);
        st.getStorageQueue().postRunnable(() -> {
            String oldText = null;
            int oldDate = 0;
            SQLiteCursor cursor = null;
            try {
                cursor = st.getDatabase().queryFinalized(String.format(Locale.US, "SELECT data FROM messages_v2 WHERE mid = %d AND uid = %d", mid, did));
                if (cursor.next()) {
                    NativeByteBuffer data = cursor.byteBufferValue(0);
                    if (data != null) {
                        TLRPC.Message old = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        data.reuse();
                        if (old != null) {
                            oldText = old.message;
                            oldDate = old.edit_date != 0 ? old.edit_date : old.date;
                        }
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            if (TextUtils.isEmpty(oldText) || oldText.equals(newText)) {
                return; // a link preview, a poll or a reaction refresh: no new text
            }
            final String text = oldText;
            final int date = oldDate;
            edited.add(key(account, did, mid));
            queue.postRunnable(() -> {
                try {
                    ContentValues v = new ContentValues();
                    v.put("account", account);
                    v.put("dialog", did);
                    v.put("mid", mid);
                    v.put("at", date);
                    v.put("text", text);
                    db().insert("edits", null, v);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
            changed(account);
        });
    }

    /** Prefixes 🗑 to a bubble's time when the message was deleted. */
    public static String decorateTime(int account, MessageObject m, String time) {
        if (time == null || !isDeleted(account, m)) {
            return time;
        }
        return "🗑 " + time;
    }

    /** The "Edit history" window: every earlier text with its date, then the current one. */
    public static void showEdits(Activity activity, int account, MessageObject m) {
        if (activity == null || m == null) {
            return;
        }
        final long did = m.getDialogId();
        final int mid = m.getId();
        queue.postRunnable(() -> {
            ArrayList<int[]> dates = new ArrayList<>();
            ArrayList<String> texts = new ArrayList<>();
            try (Cursor c = db().rawQuery("SELECT at, text FROM edits WHERE account = ? AND dialog = ? AND mid = ? ORDER BY at, rowid",
                    new String[]{String.valueOf(account), String.valueOf(did), String.valueOf(mid)})) {
                while (c.moveToNext()) {
                    dates.add(new int[]{c.getInt(0)});
                    texts.add(c.getString(1));
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                SpannableStringBuilder sb = new SpannableStringBuilder();
                for (int i = 0; i < texts.size(); i++) {
                    appendVersion(sb, LocaleController.formatDateAudio(dates.get(i)[0], true), texts.get(i));
                    sb.append("\n\n");
                }
                String now = m.messageOwner != null ? m.messageOwner.message : null;
                int nowDate = m.messageOwner != null ? (m.messageOwner.edit_date != 0 ? m.messageOwner.edit_date : m.messageOwner.date) : 0;
                appendVersion(sb, SaveContent.str(R.string.sc_edit_now) + " · " + LocaleController.formatDateAudio(nowDate, true), now == null ? "" : now);
                try {
                    new AlertDialog.Builder(activity)
                            .setTitle(SaveContent.str(R.string.sc_edit_history))
                            .setMessage(sb)
                            .setPositiveButton(LocaleController.getString(R.string.OK), null)
                            .show();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
        });
    }

    private static void appendVersion(SpannableStringBuilder sb, String header, String text) {
        int start = sb.length();
        sb.append(header);
        sb.setSpan(new StyleSpan(Typeface.BOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append('\n').append(text);
    }
}
