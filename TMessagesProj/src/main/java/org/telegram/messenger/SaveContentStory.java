package org.telegram.messenger;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;

import java.io.File;

/**
 * Saves anyone's story to the gallery, also when its owner switched saving off,
 * when it is not public and when the account has no Premium (SaveContent.UNLOCK_PROTECTED).
 *
 * A video story is usually streamed, so its full file is not on the phone yet:
 * fetch() downloads it first (the story is the parent object, so an expired file
 * reference is refreshed by Telegram's own FileRefController) and hands the file
 * back on the UI thread.
 */
public class SaveContentStory implements NotificationCenter.NotificationCenterDelegate {

    public interface OnFile {
        void run(File file);
    }

    private final int account;
    private final String fileName;
    private final OnFile onFile;
    private final Runnable onFail;
    private boolean finished;

    private SaveContentStory(int account, String fileName, OnFile onFile, Runnable onFail) {
        this.account = account;
        this.fileName = fileName;
        this.onFile = onFile;
        this.onFail = onFail;
    }

    /** Starts the full download of the story's media. Returns false when there is nothing to load. */
    public static boolean fetch(int account, TL_stories.StoryItem story, OnFile onFile, Runnable onFail) {
        if (story == null || story.media == null) {
            return false;
        }
        FileLoader loader = FileLoader.getInstance(account);
        TLRPC.Document document = story.media.getDocument();
        if (document != null) {
            File have = loader.getPathToAttach(document);
            if (have != null && have.exists() && have.length() > 0) {
                onFile.run(have);
                return true;
            }
            SaveContentStory job = new SaveContentStory(account, FileLoader.getAttachFileName(document), onFile, onFail);
            job.listen();
            loader.loadFile(document, story, FileLoader.PRIORITY_HIGH, 0);
            return true;
        }
        if (story.media.photo != null) {
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(story.media.photo.sizes, Integer.MAX_VALUE);
            if (size == null) {
                return false;
            }
            SaveContentStory job = new SaveContentStory(account, FileLoader.getAttachFileName(size), onFile, onFail);
            job.listen();
            loader.loadFile(ImageLocation.getForPhoto(size, story.media.photo), story, "jpg", FileLoader.PRIORITY_HIGH, 1);
            return true;
        }
        return false;
    }

    private void listen() {
        NotificationCenter nc = NotificationCenter.getInstance(account);
        nc.addObserver(this, NotificationCenter.fileLoaded);
        nc.addObserver(this, NotificationCenter.fileLoadFailed);
        // Never wait forever: give up after 10 minutes.
        AndroidUtilities.runOnUIThread(() -> finish(null), 10 * 60 * 1000);
    }

    @Override
    public void didReceivedNotification(int id, int acc, Object... args) {
        if (acc != account || args == null || args.length == 0 || !fileName.equals(args[0])) {
            return;
        }
        if (id == NotificationCenter.fileLoaded) {
            File f = args.length > 1 && args[1] instanceof File ? (File) args[1] : null;
            finish(f);
        } else if (id == NotificationCenter.fileLoadFailed) {
            finish(null);
        }
    }

    private void finish(File file) {
        if (finished) {
            return;
        }
        finished = true;
        NotificationCenter nc = NotificationCenter.getInstance(account);
        nc.removeObserver(this, NotificationCenter.fileLoaded);
        nc.removeObserver(this, NotificationCenter.fileLoadFailed);
        if (file != null && file.exists()) {
            onFile.run(file);
        } else if (onFail != null) {
            onFail.run();
        }
    }
}
