package com.solarized.firedown.data.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.R;
import com.solarized.firedown.Sorting;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadIndexRow;
import com.solarized.firedown.data.entity.DownloadSeparatorEntity;
import com.solarized.firedown.utils.DownloadSortOrganizer;
import com.solarized.firedown.utils.GroupAggregate;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Every sort with every filter chip, over a mixed library: the rows shown are
 * exactly the chip's, each once, and every header's count and size are those
 * of the rows under it, with the real chip predicate (Sorting) and grouping
 * (DownloadSortOrganizer). The SQL order is reproduced here.
 */
public class DownloadSortFilterMatrixTest {

    private static final long KB = 1024, MB = KB * 1024, GB = MB * 1024;
    private static final int[] SORTS = {
            Sorting.SORT_DATE, Sorting.SORT_SIZE, Sorting.SORT_ALPHABET, Sorting.SORT_DOMAIN};

    /** Each type with the one chip that shows it (besides "no chip"). */
    private static final Map<String, Integer> TYPES = new LinkedHashMap<>();
    static {
        TYPES.put("video/mp4", R.id.chip_video);
        TYPES.put("audio/mpeg", R.id.chip_audio);
        TYPES.put("image/jpeg", R.id.chip_image);
        TYPES.put("image/gif", R.id.chip_gif);
        TYPES.put("application/pdf", R.id.chip_doc);
        TYPES.put("application/zip", R.id.chip_zip);
        TYPES.put("text/vtt", R.id.chip_subtitle);
        TYPES.put("application/vnd.android.package-archive", R.id.chip_apk);
    }

    /** Both sides of every size bucket's edge, and the unknown size. */
    private static final long[] SIZES = {
            0, 1, MB - 1, MB, 10 * MB - 1, 10 * MB, 100 * MB - 1, 100 * MB, GB - 1, GB, 5 * GB};

    private static List<DownloadIndexRow> library() {
        List<DownloadIndexRow> rows = new ArrayList<>();
        Random rnd = new Random(7);
        String[] names = {"Zoo", "apple", "Ñandú", "_draft", "1080p", "éclair", "banana"};
        String[] hosts = {"https://www.one.example/", "http://one.example/", "https://two.example/"};
        long now = System.currentTimeMillis();
        int id = 1;
        for (String mime : TYPES.keySet()) {
            for (long size : SIZES) {
                DownloadIndexRow r = new DownloadIndexRow();
                r.uid = id++;
                r.fileSize = size;
                r.fileMimeType = mime;
                r.fileStatus = Download.FINISHED;
                r.fileName = names[rnd.nextInt(names.length)] + id;
                r.fileOriginUrl = hosts[rnd.nextInt(hosts.length)] + id;
                r.fileUrl = r.fileOriginUrl;
                r.fileDate = now - (long) (rnd.nextDouble() * 400 * 86_400_000L);
                rows.add(r);
            }
        }
        DownloadIndexRow running = new DownloadIndexRow();
        running.uid = id;
        running.fileStatus = Download.PROGRESS;
        running.fileSize = 50 * MB;
        running.fileMimeType = "video/mp4";
        running.fileName = "running";
        running.fileOriginUrl = running.fileUrl = hosts[0];
        running.fileDate = now;
        rows.add(running);
        return rows;
    }

    /** DownloadDao.indexBy*'s ORDER BY. */
    private static List<DownloadIndexRow> sqlOrder(List<DownloadIndexRow> rows, int sort) {
        Comparator<DownloadIndexRow> newest = (a, b) -> Long.compare(b.fileDate, a.fileDate);
        Comparator<DownloadIndexRow> by = switch (sort) {
            case Sorting.SORT_SIZE -> (a, b) -> Long.compare(b.fileSize, a.fileSize);
            case Sorting.SORT_ALPHABET -> (a, b) -> a.fileName.compareToIgnoreCase(b.fileName);
            case Sorting.SORT_DOMAIN -> ((Comparator<DownloadIndexRow>)
                    (a, b) -> a.fileOriginUrl.compareTo(b.fileOriginUrl)).thenComparing(newest);
            default -> newest;
        };
        List<DownloadIndexRow> out = new ArrayList<>(rows);
        out.sort(((Comparator<DownloadIndexRow>) (a, b) -> Boolean.compare(
                b.fileStatus == Download.PROGRESS, a.fileStatus == Download.PROGRESS)).thenComparing(by));
        return out;
    }

    private static List<Object> layout(List<DownloadIndexRow> rows, int sort, int chip, Map<Integer, GroupAggregate> totals) {
        Sorting sorting = new Sorting(null);
        return DownloadListPagingSource.buildLayout(sqlOrder(rows, sort), new DownloadSortOrganizer(sort),
                e -> sorting.getPredicateDownloads(e, chip),
                sort == Sorting.SORT_DOMAIN ? DownloadListPagingSource.NEWEST_FIRST : null, totals);
    }

    @Test
    public void everySortWithEveryChip_rowsAndHeaderTotalsAgree() {
        List<DownloadIndexRow> library = library();
        Map<Integer, DownloadIndexRow> byId = new HashMap<>();
        for (DownloadIndexRow r : library) byId.put(r.uid, r);
        List<Integer> chips = new ArrayList<>(TYPES.values());
        chips.add(R.id.chip_all);
        chips.add(android.view.View.NO_ID);

        for (int sort : SORTS) {
            for (int chip : chips) {
                String at = "sort " + sort + ", chip " + chip;
                Set<Integer> want = new HashSet<>();
                long wantBytes = 0;
                for (DownloadIndexRow r : library) {
                    boolean all = chip == R.id.chip_all || chip == android.view.View.NO_ID;
                    if (all || TYPES.get(r.fileMimeType) == chip) {
                        want.add(r.uid);
                        if (r.fileStatus == Download.FINISHED) wantBytes += r.fileSize;
                    }
                }

                Map<Integer, GroupAggregate> totals = new HashMap<>();
                List<Object> layout = layout(library, sort, chip, totals);
                Set<Integer> seen = new HashSet<>();
                Set<Integer> headers = new HashSet<>();
                long shownBytes = 0;
                int i = 0;
                while (i < layout.size()) {
                    assertTrue(at + ": a header starts each section", layout.get(i) instanceof DownloadSeparatorEntity);
                    int category = ((DownloadSeparatorEntity) layout.get(i++)).getCategory();
                    assertTrue(at + ": header " + category + " twice", headers.add(category));
                    int count = 0;
                    long bytes = 0;
                    while (i < layout.size() && layout.get(i) instanceof Integer id) {
                        assertTrue(at + ": row " + id + " twice", seen.add(id));
                        DownloadIndexRow r = byId.get(id);
                        count++;
                        bytes += r.fileStatus == Download.PROGRESS ? 0 : r.fileSize;
                        i++;
                    }
                    assertTrue(at + ": an empty section", count > 0);
                    assertEquals(at + ": header count", count, totals.get(category).count);
                    assertEquals(at + ": header size", bytes, totals.get(category).totalSize);
                    shownBytes += bytes;
                }
                assertEquals(at + ": the chip's rows", want, seen);
                assertEquals(at + ": totals for the sections shown, no others", headers, totals.keySet());
                assertEquals(at + ": sizes add up", wantBytes, shownBytes);
            }
        }
    }

    @Test
    public void sizeSort_biggestFirst_eachRowInItsBucket_underEveryChip() {
        List<DownloadIndexRow> library = library();
        Map<Integer, DownloadIndexRow> byId = new HashMap<>();
        for (DownloadIndexRow r : library) byId.put(r.uid, r);
        for (int chip : TYPES.values()) {
            String title = null;
            long previous = Long.MAX_VALUE;
            for (Object o : layout(library, Sorting.SORT_SIZE, chip, null)) {
                if (o instanceof DownloadSeparatorEntity s) {
                    title = s.getTitleText();
                    continue;
                }
                DownloadIndexRow r = byId.get((Integer) o);
                if (r.fileStatus == Download.PROGRESS) continue;
                assertTrue("chip " + chip + ": " + r.fileSize + " after " + previous, r.fileSize <= previous);
                previous = r.fileSize;
                String want = r.fileSize >= GB ? "> 1 GB" : r.fileSize >= 100 * MB ? "> 100 MB"
                        : r.fileSize >= 10 * MB ? "> 10 MB" : r.fileSize >= MB ? "> 1 MB" : "< 1 MB";
                assertEquals("chip " + chip + ", " + r.fileSize + " bytes", want, title);
            }
            assertFalse(previous == Long.MAX_VALUE);
        }
    }

    /** A chip and back: the same list and totals as before. */
    @Test
    public void aFilterOnAndOff_changesNothing() {
        List<DownloadIndexRow> library = library();
        for (int sort : SORTS) {
            Map<Integer, GroupAggregate> before = new HashMap<>(), during = new HashMap<>(), after = new HashMap<>();
            List<Integer> first = ids(layout(library, sort, android.view.View.NO_ID, before));
            layout(library, sort, R.id.chip_doc, during);
            assertEquals(first, ids(layout(library, sort, android.view.View.NO_ID, after)));
            assertEquals(before, after);
            assertFalse(before.equals(during));
        }
    }

    private static List<Integer> ids(List<Object> layout) {
        List<Integer> out = new ArrayList<>();
        for (Object o : layout) if (o instanceof Integer id) out.add(id);
        return out;
    }
}
