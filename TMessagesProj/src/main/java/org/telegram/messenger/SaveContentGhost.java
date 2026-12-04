package org.telegram.messenger;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_stories;

/**
 * Ghost mode: requests that tell others what you do, held back on the phone.
 *
 * Every request passes ConnectionsManager.sendRequestInternal, which asks
 * here first. A held request is simply never sent; the app still marks the
 * chat read on this phone, so only the other side (and your other devices)
 * do not see it.
 *
 * - read:    read receipts (✓✓), listened voice / watched round messages,
 *            read mentions and threads.
 * - typing:  "typing…", "recording…" and the like.
 * - online:  "online" is never sent; Telegram is told you are offline.
 * - stories: viewing a story does not add you to its viewers.
 *
 * Limits: Telegram can still show you online for a moment when you send a
 * message, and your other devices keep the chat unread.
 */
public class SaveContentGhost {

    /** True when this request must not be sent. May adjust the request instead. */
    public static boolean hold(TLObject req) {
        if (req == null) {
            return false;
        }
        try {
            if (req instanceof TLRPC.TL_messages_readHistory
                    || req instanceof TLRPC.TL_channels_readHistory
                    || req instanceof TLRPC.TL_messages_readDiscussion
                    || req instanceof TLRPC.TL_messages_readMessageContents
                    || req instanceof TLRPC.TL_channels_readMessageContents
                    || req instanceof TLRPC.TL_messages_readEncryptedHistory
                    || req instanceof TLRPC.TL_messages_readSavedHistory) {
                return SaveContentSettings.on(SaveContentSettings.GHOST_READ);
            }
            if (req instanceof TLRPC.TL_messages_setTyping || req instanceof TLRPC.TL_messages_setEncryptedTyping) {
                return SaveContentSettings.on(SaveContentSettings.GHOST_TYPING);
            }
            if (req instanceof TL_stories.TL_stories_readStories || req instanceof TL_stories.TL_stories_incrementStoryViews) {
                return SaveContentSettings.on(SaveContentSettings.GHOST_STORIES);
            }
            if (req instanceof TL_account.updateStatus) {
                TL_account.updateStatus s = (TL_account.updateStatus) req;
                if (!s.offline && SaveContentSettings.on(SaveContentSettings.GHOST_ONLINE)) {
                    s.offline = true; // tell Telegram "offline" instead of "online"
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return false;
    }
}
