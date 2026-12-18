package org.telegram.ui;

import android.view.View;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SaveContent;
import org.telegram.messenger.SaveContentSettings;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.Business.ChatbotsActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/** Settings → TeleSave: the app's own switches, in one place. */
public class SaveContentSettingsActivity extends UniversalFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int ID_OPEN_BOT = 100;
    private static final int ID_CONNECT = 101;

    private int connectState = SaveContentConnect.STATE_UNKNOWN;

    @Override
    public boolean onFragmentCreate() {
        getNotificationCenter().addObserver(this, NotificationCenter.updatedChatbot);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.updatedChatbot);
        super.onFragmentDestroy();
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshConnect();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.updatedChatbot) {
            refreshConnect();
        }
    }

    // Asking for the state can answer at once, and the answer posts
    // updatedChatbot, which lands back here: without this guard that was an
    // endless loop and a StackOverflowError on opening the page (users of
    // 13.4.6.12 hit it, 2026-12-18).
    private boolean refreshing;

    private void refreshConnect() {
        if (refreshing) {
            return;
        }
        refreshing = true;
        try {
            SaveContentConnect.state(currentAccount, (state, bot, other) -> {
                if (state != connectState) {
                    connectState = state;
                    if (listView != null && listView.adapter != null) {
                        listView.adapter.update(true);
                    }
                }
            });
        } finally {
            refreshing = false;
        }
    }

    // Row id → the switch it controls (index = id - 1).
    private static final String[] KEYS = {
            SaveContentSettings.SAVE_PROTECTED,
            SaveContentSettings.SCREENSHOTS,
            SaveContentSettings.VIEW_ONCE,
            SaveContentSettings.KEEP_DELETED,
            SaveContentSettings.EDIT_HISTORY,
            SaveContentSettings.GHOST_READ,
            SaveContentSettings.GHOST_TYPING,
            SaveContentSettings.GHOST_ONLINE,
            SaveContentSettings.GHOST_STORIES,
    };

    private static String keyOf(int id) {
        return id >= 1 && id <= KEYS.length ? KEYS[id - 1] : null;
    }

    private static int idOf(String key) {
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i].equals(key)) {
                return i + 1;
            }
        }
        return 0;
    }

    @Override
    protected CharSequence getTitle() {
        return SaveContent.BRAND;
    }

    private UItem check(String key, int text) {
        return UItem.asCheck(idOf(key), SaveContent.str(text)).setChecked(SaveContentSettings.on(key));
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        String status = connectState == SaveContentConnect.STATE_OURS ? SaveContent.str(R.string.sc_connect_on)
                : connectState == SaveContentConnect.STATE_UNKNOWN ? "" : SaveContent.str(R.string.sc_connect_off);
        items.add(UItem.asHeader(SaveContent.str(R.string.sc_set_account)));
        items.add(UItem.asButton(ID_CONNECT, R.drawable.msg_bot, SaveContent.str(R.string.sc_connect_row), status));
        items.add(UItem.asShadow(SaveContent.str(R.string.sc_connect_info)));

        items.add(UItem.asHeader(SaveContent.str(R.string.sc_set_saving)));
        items.add(check(SaveContentSettings.SAVE_PROTECTED, R.string.sc_set_protected));
        items.add(check(SaveContentSettings.SCREENSHOTS, R.string.sc_set_screen));
        items.add(check(SaveContentSettings.VIEW_ONCE, R.string.sc_set_view_once));
        items.add(UItem.asShadow(SaveContent.str(R.string.sc_set_saving_info)));

        items.add(UItem.asHeader(SaveContent.str(R.string.sc_set_history)));
        items.add(check(SaveContentSettings.KEEP_DELETED, R.string.sc_set_keep_deleted));
        items.add(check(SaveContentSettings.EDIT_HISTORY, R.string.sc_set_edit_history));
        items.add(UItem.asShadow(SaveContent.str(R.string.sc_set_history_info)));

        items.add(UItem.asHeader(SaveContent.str(R.string.sc_set_ghost)));
        items.add(check(SaveContentSettings.GHOST_READ, R.string.sc_set_ghost_read));
        items.add(check(SaveContentSettings.GHOST_TYPING, R.string.sc_set_ghost_typing));
        items.add(check(SaveContentSettings.GHOST_ONLINE, R.string.sc_set_ghost_online));
        items.add(check(SaveContentSettings.GHOST_STORIES, R.string.sc_set_ghost_stories));
        items.add(UItem.asShadow(SaveContent.str(R.string.sc_set_ghost_info)));

        items.add(UItem.asButton(ID_OPEN_BOT, R.drawable.msg_bot, SaveContent.str(R.string.sc_set_open_bot)));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_CONNECT) {
            SaveContentConnect.state(currentAccount, (state, bot, other) -> {
                if (state == SaveContentConnect.STATE_OURS) {
                    SaveContentConnect.showManage(this, currentAccount, bot); // disconnect, plainly
                } else if ((state == SaveContentConnect.STATE_NONE || state == SaveContentConnect.STATE_OTHER) && bot != null) {
                    SaveContentConnect.showOffer(this, currentAccount, bot, other);
                } else {
                    BulletinFactory.of(this).createErrorBulletin(LocaleController.getString(R.string.UnknownError)).show();
                }
            });
            return;
        }
        if (item.id == ID_OPEN_BOT) {
            Browser.openUrl(getParentActivity(), "https://t.me/" + SaveContent.BOT_USERNAME);
            return;
        }
        String key = keyOf(item.id);
        if (key == null) {
            return;
        }
        if (SaveContentSettings.blocked(key)) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, SaveContent.str(R.string.sc_set_blocked)).show();
            return;
        }
        SaveContentSettings.set(key, !SaveContentSettings.local(key));
        listView.adapter.update(true);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
