package com.solarized.firedown.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.solarized.firedown.sync.crypto.BookmarkBlob;
import com.solarized.firedown.sync.crypto.SyncIdentity;
import com.solarized.firedown.sync.model.BookmarkDoc;
import com.solarized.firedown.sync.model.SyncItem;
import com.solarized.firedown.sync.model.VaultEntry;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/** Bookmark sync through a shared place: several phones, one directory. */
public class SyncEngineTest {

    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final long T0 = 1_800_000_000_000L;
    private static final SyncIdentity ACCOUNT = SyncIdentity.fromCode(new byte[32]);

    /** The place: name -> bytes, with switches for what can go wrong. */
    private static class Place implements BackupStore {
        final Map<String, byte[]> files = new TreeMap<>();
        IOException readFails;
        IOException writeFails;
        int writes;

        @Override
        public List<BookmarkFile> readBookmarkFiles(String account) throws IOException {
            if (readFails != null) {
                throw readFails;
            }
            List<BookmarkFile> out = new ArrayList<>();
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                out.add(new BookmarkFile(e.getKey(), e.getValue()));
            }
            return out;
        }

        @Override
        public void writeBookmarkFile(String account, String name, byte[] blob)
                throws IOException {
            if (writeFails != null) {
                throw writeFails;
            }
            writes++;
            files.put(name, blob);
        }

        @Override
        public void deleteBookmarkFile(String account, String name) {
            files.remove(name);
        }

        @Override
        public void deleteBookmarks(String account) {
            files.clear();
        }

        @Override
        public Set<String> accounts() {
            return Collections.emptySet();
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public boolean isReachable() {
            return true;
        }

        @Override
        public String providerLabel() {
            return "";
        }

        @Override
        public String locationLabel() {
            return "";
        }

        @Override
        public List<VaultEntry> listEntries(String account, byte[] storageKey) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void writeEntry(String account, VaultEntry entry, byte[] storageKey) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OutputStream openNewObject(String account, String objectId, long length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public InputStream openObject(String account, String objectId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RangeReader openObjectRanges(String account, String objectId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deleteObject(String account, String objectId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deleteBackups(String account) {
            throw new UnsupportedOperationException();
        }
    }

    private static class Phone implements SyncEngine.Local {
        final String id = BackupLayout.newObjectId();
        final Map<String, SyncItem> rows = new HashMap<>();
        int rowsWritten;

        void add(String url, String title, long at) {
            rows.put(url, new SyncItem(url, title, at, null, null, at, false, 0));
        }

        void delete(String url, long at) {
            SyncItem was = rows.get(url);
            rows.put(url, new SyncItem(url, was.title, was.date, null, null, at, true, at));
        }

        @Override
        public void update(Function<List<SyncItem>, SyncEngine.Change> merge) {
            SyncEngine.Change change = merge.apply(new ArrayList<>(rows.values()));
            for (SyncItem item : change.put) {
                rows.put(item.url, item);
                rowsWritten++;
            }
            for (String url : change.forget) {
                SyncItem row = rows.get(url);
                if (row != null && row.deleted) {
                    rows.remove(url);
                }
            }
        }

        int sync(Place place, long now) throws IOException {
            return new SyncEngine(this, place, ACCOUNT, id).run(now, () -> false);
        }

        TreeSet<String> urls() {
            TreeSet<String> out = new TreeSet<>();
            for (SyncItem item : rows.values()) {
                if (!item.deleted) {
                    out.add(item.url);
                }
            }
            return out;
        }

        String file() {
            return id + BackupLayout.BOOKMARKS_EXT;
        }
    }

    private static TreeSet<String> set(String... urls) {
        TreeSet<String> out = new TreeSet<>();
        Collections.addAll(out, urls);
        return out;
    }

    @Test
    public void twoPhonesShareAddsEditsAndDeletes() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        Phone b = new Phone();
        a.add("a", "A", T0);
        b.add("b", "B", T0);
        a.sync(place, T0 + 1);
        assertEquals(2, b.sync(place, T0 + 2));
        a.sync(place, T0 + 3);
        assertEquals(set("a", "b"), a.urls());
        assertEquals(set("a", "b"), b.urls());

        b.add("a", "renamed", T0 + 10);
        a.delete("b", T0 + 11);
        a.sync(place, T0 + 12);
        b.sync(place, T0 + 13);
        a.sync(place, T0 + 14);
        assertEquals(set("a"), a.urls());
        assertEquals(set("a"), b.urls());
        assertEquals("renamed", a.rows.get("a").title);
    }

    @Test
    public void nothingIsWrittenWhenNothingChanged() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        Phone b = new Phone();
        a.sync(place, T0);
        assertEquals("an empty phone leaves no file", 0, place.files.size());
        a.add("a", "A", T0);
        a.sync(place, T0 + 1);
        b.sync(place, T0 + 2);
        a.sync(place, T0 + 3);
        int writes = place.writes;
        int rows = a.rowsWritten + b.rowsWritten;
        for (int i = 0; i < 5; i++) {
            a.sync(place, T0 + DAY + i);
            b.sync(place, T0 + DAY + i);
        }
        assertEquals(writes, place.writes);
        assertEquals(rows, a.rowsWritten + b.rowsWritten);
    }

    @Test
    public void newPhoneGetsEverythingFromAnOldFile() throws Exception {
        Place place = new Place();
        Phone lost = new Phone();
        lost.add("a", "A", T0);
        lost.sync(place, T0);
        Phone fresh = new Phone();
        fresh.sync(place, T0 + 900 * DAY);
        assertEquals(set("a"), fresh.urls());
        assertTrue("the old file stays until ours was read back",
                place.files.containsKey(lost.file()));
        fresh.sync(place, T0 + 900 * DAY + 1);
        assertFalse(place.files.containsKey(lost.file()));
        assertEquals(set("a"), fresh.urls());
    }

    @Test
    public void aPhoneAwayForAYearDoesNotBringDeletedBookmarksBack() throws Exception {
        Place place = new Place();
        Phone away = new Phone();
        Phone used = new Phone();
        away.add("gone", "G", T0);
        away.add("kept", "K", T0);
        away.sync(place, T0);
        used.sync(place, T0 + DAY);
        used.delete("gone", T0 + 2 * DAY);
        for (int d = 2; d <= 400; d += 7) {
            used.sync(place, T0 + d * DAY);
        }
        assertNotNull("the deletion is kept while a file still lists it", used.rows.get("gone"));
        away.sync(place, T0 + 401 * DAY);
        assertEquals(set("kept"), away.urls());
        used.sync(place, T0 + 402 * DAY);
        assertEquals(set("kept"), used.urls());
        assertNotNull(used.rows.get("gone"));
        away.sync(place, T0 + 800 * DAY);
        used.sync(place, T0 + 801 * DAY);
        assertNull("then it is forgotten everywhere", used.rows.get("gone"));
        assertNull(away.rows.get("gone"));
    }

    @Test
    public void aPhoneInUseNeverLooksGone() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        Phone b = new Phone();
        a.add("a", "A", T0);
        for (int d = 0; d < 800; d++) {
            a.sync(place, T0 + d * DAY);
            b.sync(place, T0 + d * DAY + 1);
            if (d > 0) {
                assertEquals("day " + d, 2, place.files.size());
            }
        }
        assertTrue("a refresh now and then, not every day: " + place.writes, place.writes < 40);
    }

    @Test
    public void filesThatDoNotOpenAreLeftAlone() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        String foreign = BackupLayout.newObjectId() + BackupLayout.BOOKMARKS_EXT;
        place.files.put(foreign, new byte[]{1, 2, 3});
        a.add("a", "A", T0);
        a.sync(place, T0);
        a.sync(place, T0 + 400 * DAY);
        a.sync(place, T0 + 400 * DAY + 1);
        assertTrue(place.files.containsKey(foreign));
    }

    @Test
    public void aPhoneWithNoFileDoesNotBringDeletedBookmarksBack() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        Phone b = new Phone();
        a.add("gone", "G", T0);
        a.sync(place, T0);
        b.sync(place, T0 + 1);
        a.delete("gone", T0 + 2);
        place.files.clear(); // "Delete backed-up bookmarks"
        for (int d = 1; d < 700; d += 30) {
            a.sync(place, T0 + d * DAY);
        }
        b.sync(place, T0 + 700 * DAY);
        assertEquals(set(), b.urls());
    }

    @Test
    public void aTornFileForgetsNothingUntilItIsWhole() throws Exception {
        Place place = new Place();
        Phone away = new Phone();
        Phone used = new Phone();
        away.add("gone", "G", T0);
        away.sync(place, T0);
        used.sync(place, T0 + 1);
        used.delete("gone", T0 + 2);
        used.sync(place, T0 + 3);
        byte[] whole = place.files.get(away.file());
        place.files.put(away.file(), java.util.Arrays.copyOf(whole, whole.length / 2));
        used.sync(place, T0 + 200 * DAY);
        used.sync(place, T0 + 800 * DAY);
        assertNotNull(used.rows.get("gone"));
        assertTrue(place.files.containsKey(away.file()));
        place.files.put(away.file(), whole);
        used.sync(place, T0 + 801 * DAY);
        assertEquals(set(), used.urls());
    }

    @Test
    public void aNameTheProviderExtendedIsStillOurs() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        a.add("a", "A", T0);
        a.sync(place, T0);
        place.files.put(a.file() + ".bin", place.files.remove(a.file()));
        a.add("b", "B", T0 + 1);
        a.sync(place, T0 + 2);
        a.sync(place, T0 + 3);
        assertEquals(set(a.file() + ".bin"), new TreeSet<>(place.files.keySet()));
        Phone b = new Phone();
        b.sync(place, T0 + 4);
        assertEquals(set("a", "b"), b.urls());
    }

    @Test
    public void ourOwnTornFileIsWrittenAgain() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        a.add("a", "A", T0);
        a.sync(place, T0);
        byte[] whole = place.files.get(a.file());
        place.files.put(a.file(), java.util.Arrays.copyOf(whole, whole.length / 2));
        a.sync(place, T0 + 1);
        Phone b = new Phone();
        b.sync(place, T0 + 2);
        assertEquals(set("a"), b.urls());
    }

    @Test
    public void aProvidersConflictCopyIsMergedThenDeleted() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        a.add("a", "A", T0);
        a.sync(place, T0);
        List<SyncItem> only = new ArrayList<>();
        only.add(new SyncItem("copy", "C", T0, null, null, T0, false, 0));
        String copy = a.id + " (1)" + BackupLayout.BOOKMARKS_EXT;
        place.files.put(copy, BookmarkBlob.encrypt(BookmarkDoc.toJson(only, T0),
                ACCOUNT.fileKey()));
        a.sync(place, T0 + 1);
        assertEquals(set("a", "copy"), a.urls());
        a.sync(place, T0 + 2);
        assertEquals(set(a.file()), new TreeSet<>(place.files.keySet()));
    }

    @Test
    public void aFailedReadChangesNothingAndAStopWritesNothing() throws Exception {
        Place place = new Place();
        Phone a = new Phone();
        a.add("a", "A", T0);
        place.readFails = new IOException("timeout");
        try {
            a.sync(place, T0);
            fail("the failure must reach the worker");
        } catch (IOException expected) {
            assertEquals(0, place.files.size());
        }
        place.readFails = null;
        try {
            new SyncEngine(a, place, ACCOUNT, a.id).run(T0, () -> true);
            fail("a stopped pass does not finish");
        } catch (InterruptedIOException expected) {
            assertEquals(0, place.files.size());
        }
    }

    /**
     * Random edits on three phones in an order nobody controls, one of them
     * often offline, its place showing it old copies (a folder synced late).
     * Once everybody synced twice they agree, and the newest action per
     * address won.
     */
    @Test
    public void randomEditsConverge() throws Exception {
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            Place place = new Place();
            Phone[] phones = {new Phone(), new Phone(), new Phone()};
            Map<String, Long> lastAction = new HashMap<>();
            Map<String, Boolean> lastLive = new HashMap<>();
            Map<String, byte[]> late = new TreeMap<>();
            long now = T0;
            for (int step = 0; step < 120; step++) {
                now += 1 + random.nextInt((int) (DAY / 2));
                Phone p = phones[random.nextInt(3)];
                String url = "u" + random.nextInt(12);
                int what = random.nextInt(4);
                if (what == 0) {
                    p.add(url, "t" + step, now);
                    lastAction.put(url, now);
                    lastLive.put(url, true);
                } else if (what == 1 && p.rows.containsKey(url) && !p.rows.get(url).deleted) {
                    p.delete(url, now);
                    lastAction.put(url, now);
                    lastLive.put(url, false);
                } else if (what == 2) {
                    p.sync(place, now);
                } else {
                    Place old = new Place();
                    old.files.putAll(late);
                    if (place.files.containsKey(p.file())) {
                        old.files.put(p.file(), place.files.get(p.file()));
                    }
                    p.sync(old, now);
                    if (old.files.containsKey(p.file())) {
                        place.files.put(p.file(), old.files.get(p.file()));
                    }
                    late = new TreeMap<>(place.files);
                }
            }
            for (int round = 0; round < 2; round++) {
                for (Phone p : phones) {
                    p.sync(place, ++now);
                }
            }
            TreeSet<String> expected = new TreeSet<>();
            for (Map.Entry<String, Boolean> e : lastLive.entrySet()) {
                if (e.getValue()) {
                    expected.add(e.getKey());
                }
            }
            for (Phone p : phones) {
                assertEquals("seed " + seed, expected, p.urls());
            }
        }
    }
}
