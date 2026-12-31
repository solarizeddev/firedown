package com.solarized.firedown.glide;

import java.util.Iterator;
import java.util.LinkedHashSet;

/**
 * The downloads whose thumbnail failed once this session and wait for a
 * second, isolated look before the failure is kept.
 *
 * <p>A failed decode is not proof the file is broken. One file can crash
 * the phone's shared media service (Samsung's MP4 reader aborts on a
 * {@code btrt} box after a FLAC {@code dfLa}), and every thumbnail decoding
 * at that moment fails with it. Marking those rows for good showed the type
 * glyph on good files until the user tapped Regenerate. So a first failure
 * only strikes the row: it shows the glyph and is not decoded again in the
 * list, and one serial check, alone and after a pause, decides
 * ({@code GlideHelper.checkStruck}). A file that fails alone is marked; one
 * that decodes is shown.</p>
 *
 * <p>In memory only: after the app restarts a broken file fails once more
 * before it is marked. Keyed by row id; thread safe (the list strikes on the
 * main thread, the check and Regenerate clear on others).</p>
 */
public final class ThumbnailStrikes {

    /** Far more than a screenful: a fling over a large library must not
     *  evict the struck culprit before its check runs. An entry is one int. */
    static final int MAX_ENTRIES = 8192;

    /** The one the app uses; tests make their own. */
    public static final ThumbnailStrikes SHARED = new ThumbnailStrikes();

    private final LinkedHashSet<Integer> mStruck = new LinkedHashSet<>();

    /** New strikes ever made: a check whose count moved while it ran shared
     *  the media service with another failing decode, and decides nothing. */
    private long mStrikeCount;

    /** Strikes {@code id}; true when it was not struck yet (the caller then
     *  schedules the one check). */
    public synchronized boolean strike(int id) {
        if (!mStruck.add(id)) {
            return false;
        }
        mStrikeCount++;
        if (mStruck.size() > MAX_ENTRIES) {
            Iterator<Integer> it = mStruck.iterator();
            it.next();
            it.remove();
        }
        return true;
    }

    public synchronized boolean isStruck(int id) {
        return mStruck.contains(id);
    }

    public synchronized void clear(int id) {
        mStruck.remove(id);
    }

    public synchronized long strikeCount() {
        return mStrikeCount;
    }

    public synchronized int size() {
        return mStruck.size();
    }
}
