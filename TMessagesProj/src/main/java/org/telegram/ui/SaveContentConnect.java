package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SaveContent;
import org.telegram.messenger.SaveContentUpdater;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Business.BusinessChatbotController;
import org.telegram.ui.Business.ChatbotsActivity;
import org.telegram.ui.Components.BulletinFactory;

import java.util.ArrayList;

/**
 * Connecting TeleSave as the account's chatbot (Chat Automation), with the
 * account holder's consent.
 *
 * Once per account, after launch, the app offers it in a plain window that says
 * what the bot gets: read, reply to and delete messages in private chats, as
 * Telegram's own chatbot screen grants by default; nothing on the profile,
 * gifts or Stars. One tap connects, "Not now" closes it for good; the row in
 * Settings → TeleSave stays for later. It is never connected without that tap,
 * and an account that already has another chatbot is not asked: replacing it
 * happens only from the Settings row, after a window that names the old bot.
 *
 * Remote switch "connect" (on unless the bot's config turns it off).
 */
public class SaveContentConnect {

    public static final int STATE_UNKNOWN = 0;
    public static final int STATE_NONE = 1;
    public static final int STATE_OURS = 2;
    public static final int STATE_OTHER = 3;

    public interface StateCallback {
        /** bot: our bot (null when it could not be found); other: the bot connected now, for STATE_OTHER. */
        void done(int state, TLRPC.User bot, TLRPC.User other);
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("sc_connect", Context.MODE_PRIVATE);
    }

    private static String askedKey(int account) {
        return "asked_" + UserConfig.getInstance(account).getClientUserId();
    }

    private static void markAsked(int account) {
        prefs().edit().putBoolean(askedKey(account), true).apply();
    }

    /** Called after the launch update check found nothing to install. */
    public static void maybeAsk(int account) {
        try {
            if (!SaveContentUpdater.flag("connect") || !UserConfig.getInstance(account).isClientActivated()) {
                return;
            }
            if (prefs().getBoolean(askedKey(account), false)) {
                return;
            }
            state(account, (state, bot, other) -> {
                if (state == STATE_OURS || state == STATE_OTHER) {
                    markAsked(account); // nothing to offer, or never offer to replace another bot unasked
                    return;
                }
                if (state != STATE_NONE || bot == null) {
                    return; // no answer from Telegram: ask on a later launch
                }
                BaseFragment f = LaunchActivity.getSafeLastFragment();
                if (f == null || f.getParentActivity() == null || f.getCurrentAccount() != account) {
                    return;
                }
                markAsked(account);
                FileLog.d("SaveContent connect: offered");
                showOffer(f, account, bot, null);
            });
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Which chatbot the account has now, and our bot's user. */
    public static void state(int account, StateCallback cb) {
        resolveBot(account, bot -> BusinessChatbotController.getInstance(account).load(value -> {
            if (value == null) {
                cb.done(STATE_UNKNOWN, bot, null);
                return;
            }
            if (value.connected_bots.isEmpty()) {
                cb.done(STATE_NONE, bot, null);
                return;
            }
            long id = value.connected_bots.get(0).bot_id;
            if (bot != null && id == bot.id) {
                cb.done(STATE_OURS, bot, null);
                return;
            }
            cb.done(STATE_OTHER, bot, MessagesController.getInstance(account).getUser(id));
        }));
    }

    private static void resolveBot(int account, Utilities.Callback<TLRPC.User> done) {
        MessagesController mc = MessagesController.getInstance(account);
        TLObject cached = mc.getUserOrChat(SaveContent.BOT_USERNAME);
        if (cached instanceof TLRPC.User) {
            done.run((TLRPC.User) cached);
            return;
        }
        TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
        req.username = SaveContent.BOT_USERNAME;
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
            TLRPC.User bot = null;
            if (res instanceof TLRPC.TL_contacts_resolvedPeer) {
                TLRPC.TL_contacts_resolvedPeer r = (TLRPC.TL_contacts_resolvedPeer) res;
                mc.putUsers(r.users, false);
                mc.putChats(r.chats, false);
                for (TLRPC.User u : r.users) {
                    if (u != null && u.bot) {
                        bot = u;
                    }
                }
            }
            done.run(bot);
        }));
    }

    /**
     * The consent window. other: the chatbot that would be replaced, or null.
     */
    public static void showOffer(BaseFragment fragment, int account, TLRPC.User bot, TLRPC.User other) {
        Activity activity = fragment == null ? null : fragment.getParentActivity();
        if (activity == null || bot == null) {
            return;
        }
        String text = SaveContent.str(R.string.sc_connect_text);
        if (other != null) {
            text = SaveContent.str(R.string.sc_connect_replace, UserObject.getUserName(other)) + "\n\n" + text;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity, fragment.getResourceProvider())
                .setTitle(SaveContent.str(R.string.sc_connect_title))
                .setMessage(text)
                .setPositiveButton(SaveContent.str(R.string.sc_connect_ok), (d, w) -> connect(fragment, account, bot, other))
                .setNegativeButton(SaveContent.str(R.string.sc_connect_later), null)
                .create();
        fragment.showDialog(dialog);
    }

    /**
     * When TeleSave is linked: what it can do, a red Disconnect, and Telegram's
     * own chatbot screen for the finer settings (the owner, 2026-12-18: a clear
     * way out, for safety).
     */
    public static void showManage(BaseFragment fragment, int account, TLRPC.User bot) {
        Activity activity = fragment == null ? null : fragment.getParentActivity();
        if (activity == null || bot == null) {
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity, fragment.getResourceProvider())
                .setTitle(SaveContent.str(R.string.sc_connect_manage_title))
                .setMessage(SaveContent.str(R.string.sc_connect_manage_text))
                .setPositiveButton(SaveContent.str(R.string.sc_connect_unlink), (d, w) -> disconnect(fragment, account, bot))
                .setNeutralButton(SaveContent.str(R.string.sc_connect_advanced), (d, w) -> fragment.presentFragment(new ChatbotsActivity()))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        fragment.showDialog(dialog);
        dialog.redPositive();
    }

    /** Removes TeleSave as the account's chatbot, through the account itself. */
    public static void disconnect(BaseFragment fragment, int account, TLRPC.User bot) {
        TL_account.updateConnectedBot req = new TL_account.updateConnectedBot();
        req.deleted = true;
        req.bot = MessagesController.getInstance(account).getInputUser(bot);
        req.recipients = new TL_account.TL_inputBusinessBotRecipients();
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
            BusinessChatbotController.getInstance(account).invalidate(true);
            if (err != null) {
                FileLog.d("SaveContent connect: disconnect refused " + err.text);
                BulletinFactory.showError(err);
                return;
            }
            if (res instanceof TLRPC.Updates) {
                Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(account).processUpdates((TLRPC.Updates) res, false));
            }
            FileLog.d("SaveContent connect: disconnected");
            MessagesController.getInstance(account).clearFullUsers();
            BaseFragment last = LaunchActivity.getSafeLastFragment();
            BulletinFactory.of(last != null ? last : fragment)
                    .createSimpleBulletin(R.raw.contact_check, SaveContent.str(R.string.sc_connect_unlinked))
                    .show();
        }));
    }

    private static void connect(BaseFragment fragment, int account, TLRPC.User bot, TLRPC.User other) {
        MessagesController mc = MessagesController.getInstance(account);
        ArrayList<TLObject> requests = new ArrayList<>();
        if (other != null) {
            TL_account.updateConnectedBot off = new TL_account.updateConnectedBot();
            off.deleted = true;
            off.bot = mc.getInputUser(other);
            off.recipients = new TL_account.TL_inputBusinessBotRecipients();
            requests.add(off);
        }
        TL_account.updateConnectedBot req = new TL_account.updateConnectedBot();
        req.deleted = false;
        req.rights = TL_account.TL_businessBotRights.makeDefault(); // messages only, as Telegram's own screen
        req.bot = mc.getInputUser(bot);
        TL_account.TL_inputBusinessBotRecipients to = new TL_account.TL_inputBusinessBotRecipients();
        to.exclude_selected = true; // every private chat, excluding none: Telegram's default for a new chatbot
        req.recipients = to;
        requests.add(req);
        send(fragment, account, bot, requests, 0);
    }

    private static void send(BaseFragment fragment, int account, TLRPC.User bot, ArrayList<TLObject> requests, int i) {
        ConnectionsManager.getInstance(account).sendRequest(requests.get(i), (res, err) -> AndroidUtilities.runOnUIThread(() -> {
            if (err != null || res instanceof TLRPC.TL_boolFalse) {
                FileLog.d("SaveContent connect: refused " + (err != null ? err.text : "false"));
                BusinessChatbotController.getInstance(account).invalidate(true);
                if (err != null) {
                    BulletinFactory.showError(err);
                } else {
                    BulletinFactory.of(fragment).createErrorBulletin(LocaleController.getString(R.string.UnknownError)).show();
                }
                return;
            }
            if (res instanceof TLRPC.Updates) {
                Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(account).processUpdates((TLRPC.Updates) res, false));
            }
            if (i + 1 < requests.size()) {
                send(fragment, account, bot, requests, i + 1);
                return;
            }
            FileLog.d("SaveContent connect: connected");
            BusinessChatbotController.getInstance(account).invalidate(true);
            MessagesController.getInstance(account).clearFullUsers();
            BaseFragment last = LaunchActivity.getSafeLastFragment();
            BulletinFactory.of(last != null ? last : fragment)
                    .createSimpleBulletin(R.raw.contact_check, SaveContent.str(R.string.sc_connect_done))
                    .show();
        }));
    }
}
