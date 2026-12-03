package org.telegram.messenger;

import android.net.Uri;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;

/**
 * Forwards protected posts through the bot's servers: they download and re-upload
 * the files with the user's own linked session, so the phone spends no data.
 *
 * It reuses the bot's existing /api/range_save (the Mini App's range tool), so
 * every plan cap, daily limit and price applies exactly as in the bot chat.
 * The request is signed with a fresh Mini App init_data for our bot, which this
 * app gets from Telegram with messages.requestMainWebView (valid one hour).
 */
public class SaveContentServer {

    public static final String API = "https://telesave.sbs/api/range_save";
    public static final String LINK_URL = "https://t.me/" + SaveContent.BOT_USERNAME + "?startapp=applink";

    public interface Done {
        /** queued: the server took it; outcome: its word ("queued", "login_required", "daily_limit", ...). */
        void done(boolean queued, String outcome);
    }

    /** The app's display language as a base code (e.g. "ar", "en"). */
    static String appLang() {
        try {
            String code = LocaleController.getLocaleStringIso639();
            if (code != null) {
                code = code.toLowerCase();
                int dash = code.indexOf('-');
                if (dash > 0) {
                    code = code.substring(0, dash);
                }
                if (!code.isEmpty()) {
                    return code;
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return "en";
    }

    /** The channel string the server accepts ("-100<id>"), or null when only the phone can do it. */
    public static String channelOf(int account, long dialogId) {
        if (dialogId >= 0) {
            return null;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        if (chat == null || !ChatObject.isChannel(chat)) {
            return null; // basic groups and private chats: phone only
        }
        return "-100" + chat.id;
    }

    /** The destination in the server's form, 0 = Saved Messages, or null when the server cannot post there. */
    public static Long destOf(int account, long destDialogId) {
        if (destDialogId == UserConfig.getInstance(account).getClientUserId()) {
            return 0L;
        }
        if (DialogObject.isEncryptedDialog(destDialogId)) {
            return null;
        }
        if (destDialogId < 0) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-destDialogId);
            if (chat == null) {
                return null;
            }
            if (ChatObject.isChannel(chat)) {
                return -(1000000000000L + chat.id);
            }
            return destDialogId;
        }
        return destDialogId; // a person: the server may refuse, then the phone takes over
    }

    /** Consecutive message ids grouped into [from, to] runs. */
    public static ArrayList<long[]> runsOf(ArrayList<MessageObject> messages) {
        ArrayList<Long> ids = new ArrayList<>();
        for (MessageObject m : messages) {
            ids.add((long) m.getId());
        }
        Collections.sort(ids);
        ArrayList<long[]> runs = new ArrayList<>();
        long start = -1, prev = -1;
        for (long id : ids) {
            if (start < 0) {
                start = prev = id;
            } else if (id == prev + 1) {
                prev = id;
            } else if (id != prev) {
                runs.add(new long[]{start, prev});
                start = prev = id;
            }
        }
        if (start >= 0) {
            runs.add(new long[]{start, prev});
        }
        return runs;
    }

    /** One run of posts from a channel to a destination, through the server. */
    public static void forward(int account, String channel, long fromId, long toId, long dest, Done cb) {
        withInitData(account, initData -> {
            if (initData == null) {
                AndroidUtilities.runOnUIThread(() -> cb.done(false, "no_init_data"));
                return;
            }
            Utilities.globalQueue.postRunnable(() -> {
                String outcome;
                boolean queued = false;
                try {
                    JSONObject body = new JSONObject();
                    body.put("init_data", initData);
                    body.put("channel", channel);
                    body.put("from_id", fromId);
                    body.put("to_id", toId);
                    if (dest != 0) {
                        body.put("dest_chat_id", dest);
                    }
                    // The bot's messages for this save follow the app's language,
                    // not the account's Telegram language.
                    body.put("app_lang", appLang());
                    JSONObject res = post(body.toString());
                    queued = res.optBoolean("queued", false);
                    outcome = res.optString("outcome", "");
                    if (TextUtils.isEmpty(outcome)) {
                        outcome = res.optString("detail", queued ? "queued" : "refused");
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                    outcome = "network";
                }
                FileLog.d("SaveContent server forward " + channel + " " + fromId + "-" + toId + " → " + outcome);
                final boolean q = queued;
                final String o = outcome;
                AndroidUtilities.runOnUIThread(() -> cb.done(q, o));
            });
        });
    }

    private static JSONObject post(String json) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(API).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = c.getOutputStream()) {
            os.write(json.getBytes("UTF-8"));
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf, 0, buf.length)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
        }
        c.disconnect();
        String text = out.toString("UTF-8");
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            JSONObject o = new JSONObject();
            o.put("detail", "http_" + code);
            return o;
        }
    }

    private interface InitDataCallback {
        void got(String initData);
    }

    /** A fresh signed init_data for our bot, from Telegram (the same one its Mini App would get). */
    private static void withInitData(int account, InitDataCallback cb) {
        MessagesController mc = MessagesController.getInstance(account);
        TLObject cached = mc.getUserOrChat(SaveContent.BOT_USERNAME);
        if (cached instanceof TLRPC.User) {
            requestInitData(account, (TLRPC.User) cached, cb);
            return;
        }
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = SaveContent.BOT_USERNAME;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response instanceof TLRPC.TL_contacts_resolvedPeer) {
                TLRPC.TL_contacts_resolvedPeer r = (TLRPC.TL_contacts_resolvedPeer) response;
                mc.putUsers(r.users, false);
                mc.putChats(r.chats, false);
                TLRPC.User bot = r.users.isEmpty() ? null : r.users.get(0);
                if (bot != null) {
                    requestInitData(account, bot, cb);
                    return;
                }
            }
            cb.got(null);
        }));
    }

    private static void requestInitData(int account, TLRPC.User bot, InitDataCallback cb) {
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.TL_messages_requestMainWebView req = new TLRPC.TL_messages_requestMainWebView();
        req.peer = mc.getInputPeer(bot.id);
        req.bot = mc.getInputUser(bot);
        req.platform = "android";
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            String initData = null;
            if (response instanceof TLRPC.TL_webViewResultUrl) {
                initData = initDataFromUrl(((TLRPC.TL_webViewResultUrl) response).url);
            }
            if (initData == null) {
                FileLog.d("SaveContent server: no init_data " + (error != null ? error.text : ""));
            }
            cb.got(initData);
        });
    }

    /** The tgWebAppData value from the web view URL's fragment (or query). */
    static String initDataFromUrl(String url) {
        if (url == null) {
            return null;
        }
        try {
            Uri u = Uri.parse(url);
            String frag = u.getEncodedFragment();
            String found = paramFrom(frag);
            if (found == null) {
                found = paramFrom(u.getEncodedQuery());
            }
            return found == null ? null : URLDecoder.decode(found, "UTF-8");
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    private static String paramFrom(String encoded) {
        if (encoded == null) {
            return null;
        }
        for (String part : encoded.split("&")) {
            if (part.startsWith("tgWebAppData=")) {
                return part.substring("tgWebAppData=".length());
            }
        }
        return null;
    }
}
