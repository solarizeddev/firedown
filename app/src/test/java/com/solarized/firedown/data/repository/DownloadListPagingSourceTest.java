package com.solarized.firedown.data.repository;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.Sorting;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadIndexRow;
import com.solarized.firedown.data.entity.DownloadSeparatorEntity;
import com.solarized.firedown.utils.DownloadSortOrganizer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The Downloads list's final layout (headers at absolute positions) and
 *  its page bounds — DownloadListPagingSource. */
public class DownloadListPagingSourceTest {

    private static DownloadIndexRow row(int id, int status, long size, String mime) {
        DownloadIndexRow r = new DownloadIndexRow();
        r.uid = id;
        r.fileStatus = status;
        r.fileSize = size;
        r.fileName = "f" + id;
        r.fileMimeType = mime;
        return r;
    }

    private static final long MB = 1 << 20;

    private static String shape(List<Object> layout) {
        StringBuilder sb = new StringBuilder();
        for (Object o : layout) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(o instanceof DownloadSeparatorEntity ? "H" : String.valueOf(o));
        }
        return sb.toString();
    }

    private static List<Object> layout(List<DownloadIndexRow> rows) {
        return DownloadListPagingSource.buildLayout(rows, new DownloadSortOrganizer(Sorting.SORT_SIZE), e -> true);
    }

    @Test
    public void emptyIndex_emptyList() {
        assertTrue(layout(new ArrayList<>()).isEmpty());
    }

    @Test
    public void aHeaderBeforeTheFirstRow_andAtEveryCategoryChange() {
        // Size buckets: 2 GB, 1.5 GB (> 1 GB) | 200 MB (> 100 MB) | 5 KB (< 1 MB)
        List<Object> l = layout(Arrays.asList(
                row(1, Download.FINISHED, 2048 * MB, "video/mp4"),
                row(2, Download.FINISHED, 1536 * MB, "video/mp4"),
                row(3, Download.FINISHED, 200 * MB, "video/mp4"),
                row(4, Download.FINISHED, 5 * 1024, "image/png")));
        assertEquals("H 1 2 H 3 H 4", shape(l));
    }

    @Test
    public void runningAndQueuedDownloads_shareTheActiveHeader() {
        List<Object> l = layout(Arrays.asList(
                row(1, Download.PROGRESS, 0, "video/mp4"),
                row(2, Download.QUEUED, 0, "video/mp4"),
                row(3, Download.FINISHED, 200 * MB, "video/mp4")));
        assertEquals("H 1 2 H 3", shape(l));
        assertEquals(DownloadSortOrganizer.ACTIVE_CATEGORY, ((DownloadSeparatorEntity) l.get(0)).getCategory());
    }

    @Test
    public void theFilter_dropsRowsAndTheHeadersLeftEmpty() {
        List<DownloadIndexRow> rows = Arrays.asList(
                row(1, Download.FINISHED, 2048 * MB, "video/mp4"),
                row(2, Download.FINISHED, 200 * MB, "image/png"),
                row(3, Download.FINISHED, 150 * MB, "video/mp4"));
        List<Object> videos = DownloadListPagingSource.buildLayout(rows,
                new DownloadSortOrganizer(Sorting.SORT_SIZE), e -> e.getFileMimeType().startsWith("video/"));
        assertEquals("H 1 H 3", shape(videos));
        List<Object> none = DownloadListPagingSource.buildLayout(rows,
                new DownloadSortOrganizer(Sorting.SORT_SIZE), e -> false);
        assertTrue(none.isEmpty());
    }

    @Test
    public void bounds_appendPrependRefresh_clampedToTheList() {
        // append from the start / from a key / at the end
        assertArrayEquals(new int[]{0, 25}, DownloadListPagingSource.bounds(false, false, null, 25, 100));
        assertArrayEquals(new int[]{90, 100}, DownloadListPagingSource.bounds(false, false, 90, 25, 100));
        assertArrayEquals(new int[]{100, 100}, DownloadListPagingSource.bounds(false, false, 120, 25, 100));
        // prepend ends at its key, never below 0
        assertArrayEquals(new int[]{25, 50}, DownloadListPagingSource.bounds(true, false, 50, 25, 100));
        assertArrayEquals(new int[]{0, 10}, DownloadListPagingSource.bounds(true, false, 10, 25, 100));
        assertArrayEquals(new int[]{0, 0}, DownloadListPagingSource.bounds(true, false, 0, 25, 100));
        // a refresh near the end still loads a full page, ending at the end
        assertArrayEquals(new int[]{25, 100}, DownloadListPagingSource.bounds(false, true, 80, 75, 100));
        // a refresh of a list shorter than a page loads all of it
        assertArrayEquals(new int[]{0, 10}, DownloadListPagingSource.bounds(false, true, 5, 75, 10));
        // an empty list
        assertArrayEquals(new int[]{0, 0}, DownloadListPagingSource.bounds(false, true, null, 75, 0));
    }

    // ---------------------------------------------------------------- load()

    /** A DownloadDao fake: indexBySize returns {@code index}, findByIds the
     *  rows of {@code existing} (a row missing there = deleted since the
     *  index), any other call {@code fail}s. */
    private static com.solarized.firedown.data.dao.DownloadDao dao(List<DownloadIndexRow> index,
                                                                java.util.Set<Integer> existing,
                                                                boolean fail) {
        return (com.solarized.firedown.data.dao.DownloadDao) java.lang.reflect.Proxy.newProxyInstance(
                DownloadListPagingSourceTest.class.getClassLoader(),
                new Class<?>[]{com.solarized.firedown.data.dao.DownloadDao.class},
                (proxy, method, args) -> {
                    if (fail) throw new IllegalStateException("Couldn't read row 0 from CursorWindow");
                    if (method.getName().equals("indexBySize")) return index;
                    if (method.getName().equals("findByIds")) {
                        List<com.solarized.firedown.data.entity.DownloadEntity> out = new ArrayList<>();
                        for (Object id : (List<?>) args[0]) {
                            if (!existing.contains((Integer) id)) continue;
                            com.solarized.firedown.data.entity.DownloadEntity e = new com.solarized.firedown.data.entity.DownloadEntity();
                            e.setId((Integer) id);
                            out.add(e);
                        }
                        return out;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static androidx.paging.PagingSource.LoadResult<Integer, Object> refresh(
            com.solarized.firedown.data.dao.DownloadDao dao, Integer key, int size) throws Exception {
        DownloadListPagingSource source = new DownloadListPagingSource(dao, null, Runnable::run,
                Sorting.SORT_SIZE, false, e -> true);
        return source.loadFuture(new androidx.paging.PagingSource.LoadParams.Refresh<>(key, size, true)).get();
    }

    private static List<DownloadIndexRow> sizes(long... bytes) {
        List<DownloadIndexRow> rows = new ArrayList<>();
        for (int i = 0; i < bytes.length; i++) rows.add(row(i + 1, Download.FINISHED, bytes[i], "video/mp4"));
        return rows;
    }

    @Test
    public void load_aPageOfHeadersAndRows_withAbsoluteKeysAndCounts() throws Exception {
        // H 1 2 H 3 H 4  (7 items)
        List<DownloadIndexRow> index = sizes(2048 * MB, 1536 * MB, 200 * MB, 5 * 1024);
        androidx.paging.PagingSource.LoadResult<Integer, Object> r =
                refresh(dao(index, new java.util.HashSet<>(Arrays.asList(1, 2, 3, 4)), false), 2, 3);
        androidx.paging.PagingSource.LoadResult.Page<Integer, Object> page =
                (androidx.paging.PagingSource.LoadResult.Page<Integer, Object>) r;
        assertEquals(3, page.getData().size());          // positions 2..4: "2 H 3"
        assertEquals(Integer.valueOf(2), page.getPrevKey());
        assertEquals(Integer.valueOf(5), page.getNextKey());
        assertEquals(2, page.getItemsBefore());
        assertEquals(2, page.getItemsAfter());
        assertTrue(page.getData().get(1) instanceof DownloadSeparatorEntity);
    }

    @Test
    public void load_aRefreshPastTheEnd_loadsTheLastPage() throws Exception {
        List<DownloadIndexRow> index = sizes(2048 * MB, 1536 * MB, 200 * MB, 5 * 1024);
        androidx.paging.PagingSource.LoadResult.Page<Integer, Object> page =
                (androidx.paging.PagingSource.LoadResult.Page<Integer, Object>)
                        refresh(dao(index, new java.util.HashSet<>(Arrays.asList(1, 2, 3, 4)), false), 40, 3);
        assertEquals(3, page.getData().size());
        assertEquals(null, page.getNextKey());
        assertEquals(4, page.getItemsBefore());
        assertEquals(0, page.getItemsAfter());
    }

    @Test
    public void load_aRowDeletedSinceTheIndex_isInvalid() throws Exception {
        List<DownloadIndexRow> index = sizes(2048 * MB, 1536 * MB);
        assertTrue(refresh(dao(index, new java.util.HashSet<>(Arrays.asList(1)), false), null, 10)
                instanceof androidx.paging.PagingSource.LoadResult.Invalid);
    }

    @Test
    public void load_aFailingQuery_isAnError_notACrash() throws Exception {
        assertTrue(refresh(dao(sizes(MB), java.util.Collections.emptySet(), true), null, 10)
                instanceof androidx.paging.PagingSource.LoadResult.Error);
    }

    @Test
    public void aCategoryInTwoRuns_isOneBlockUnderOneHeader() {
        // > 1 GB, < 1 MB, > 1 GB again: the category's rows are gathered
        // under its first header, in index order.
        List<Object> l = layout(Arrays.asList(
                row(1, Download.FINISHED, 2048 * MB, "video/mp4"),
                row(2, Download.FINISHED, 5 * 1024, "video/mp4"),
                row(3, Download.FINISHED, 2048 * MB, "video/mp4")));
        assertEquals("H 1 3 H 2", shape(l));
    }

    private static DownloadIndexRow named(int id, String name) {
        DownloadIndexRow r = row(id, Download.FINISHED, MB, "video/mp4");
        r.fileName = name;
        return r;
    }

    private static List<String> headers(List<Object> layout) {
        List<String> out = new ArrayList<>();
        for (Object o : layout) {
            if (o instanceof DownloadSeparatorEntity sep) out.add(sep.getTitleText());
        }
        return out;
    }

    @Test
    public void nameSort_oneHeaderPerLetter_whateverTheCaseOrSymbolOrder() {
        // The order SQLite gives with NOCASE: "1y", "_x" (# — "_" sorts
        // before letters), Apple/apricot/Avocado, Zebra, "~z" (# again, after z).
        List<Object> l = DownloadListPagingSource.buildLayout(Arrays.asList(
                named(1, "1y"), named(2, "_x"), named(3, "Apple"), named(4, "apricot"),
                named(5, "Avocado"), named(6, "Zebra"), named(7, "~z")),
                new DownloadSortOrganizer(Sorting.SORT_ALPHABET), e -> true);
        assertEquals("H 1 2 7 H 3 4 5 H 6", shape(l));
        assertEquals(Arrays.asList("#", "A", "Z"), headers(l));
    }

    @Test
    public void nameSort_binaryOrder_stillOneHeaderPerLetter() {
        // What the old BINARY order gave: Apple, Zebra, apple.
        List<Object> l = DownloadListPagingSource.buildLayout(Arrays.asList(
                named(1, "Apple"), named(2, "Zebra"), named(3, "apple")),
                new DownloadSortOrganizer(Sorting.SORT_ALPHABET), e -> true);
        assertEquals("H 1 3 H 2", shape(l));
    }

    @Test
    public void domainSort_oneBlockPerDomain_newestFirstInside() {
        // Ordered by origin URL, a domain can come in two runs; inside its
        // block the rows go newest first. (In a JVM test URLUtil is a stub,
        // so the "domain" is the origin string itself.)
        DownloadIndexRow a1 = row(1, Download.FINISHED, MB, "video/mp4");
        a1.fileOriginUrl = "a.com"; a1.fileDate = 100;
        DownloadIndexRow b = row(2, Download.FINISHED, MB, "video/mp4");
        b.fileOriginUrl = "b.com"; b.fileDate = 500;
        DownloadIndexRow a2 = row(3, Download.FINISHED, MB, "video/mp4");
        a2.fileOriginUrl = "a.com"; a2.fileDate = 300;
        List<Object> l = DownloadListPagingSource.buildLayout(Arrays.asList(a1, b, a2),
                new DownloadSortOrganizer(Sorting.SORT_DOMAIN), e -> true,
                DownloadListPagingSource.NEWEST_FIRST);
        assertEquals("H 3 1 H 2", shape(l));
    }

    @Test
    public void activeDownloads_stayFirst_inEverySort() {
        List<Object> l = DownloadListPagingSource.buildLayout(Arrays.asList(
                row(9, Download.PROGRESS, 0, "video/mp4"), named(1, "Apple"), named(2, "apple")),
                new DownloadSortOrganizer(Sorting.SORT_ALPHABET), e -> true);
        assertEquals("H 9 H 1 2", shape(l));
        assertEquals(DownloadSortOrganizer.ACTIVE_CATEGORY, ((DownloadSeparatorEntity) l.get(0)).getCategory());
    }

    // ------------------------------------------------------------- header totals

    @Test
    public void headerTotals_countAndBytesPerCategory_fromTheSamePass() {
        // > 1 GB: 2048 + 1536 MB | > 100 MB: 200 MB | < 1 MB: 5 KB (an image the filter drops)
        java.util.Map<Integer, com.solarized.firedown.utils.GroupAggregate> totals = new java.util.HashMap<>();
        List<Object> l = DownloadListPagingSource.buildLayout(Arrays.asList(
                        row(1, Download.FINISHED, 2048 * MB, "video/mp4"),
                        row(2, Download.FINISHED, 1536 * MB, "video/mp4"),
                        row(3, Download.FINISHED, 200 * MB, "video/mp4"),
                        row(4, Download.FINISHED, 5 * 1024, "image/png")),
                new DownloadSortOrganizer(Sorting.SORT_SIZE), e -> e.getFileMimeType().startsWith("video/"),
                null, totals);
        assertEquals("H 1 2 H 3", shape(l));
        assertEquals(2, totals.size());   // the dropped image's category has no header and no total
        int bigCat = ((DownloadSeparatorEntity) l.get(0)).getCategory();
        int midCat = ((DownloadSeparatorEntity) l.get(3)).getCategory();
        assertEquals(new com.solarized.firedown.utils.GroupAggregate(2, 3584 * MB), totals.get(bigCat));
        assertEquals(new com.solarized.firedown.utils.GroupAggregate(1, 200 * MB), totals.get(midCat));
    }

    @Test
    public void headerTotals_matchTheOldFullListAggregator() {
        // Parity with DownloadAggregator over the same filtered rows (what the
        // headers showed before the totals moved into the layout pass).
        List<DownloadIndexRow> rows = new ArrayList<>();
        java.util.Random rnd = new java.util.Random(5);
        for (int i = 1; i <= 300; i++) {
            DownloadIndexRow r = row(i, i % 17 == 0 ? Download.PROGRESS : Download.FINISHED,
                    (long) (rnd.nextDouble() * 3000) * MB, i % 3 == 0 ? "audio/mpeg" : "video/mp4");
            r.fileName = (char) ('a' + rnd.nextInt(26)) + "name" + i;
            r.fileDate = 1_700_000_000_000L + rnd.nextInt(1_000_000) * 1000L;
            rows.add(r);
        }
        for (int sort : new int[]{Sorting.SORT_DATE, Sorting.SORT_SIZE, Sorting.SORT_ALPHABET}) {
            java.util.Map<Integer, com.solarized.firedown.utils.GroupAggregate> totals = new java.util.HashMap<>();
            java.util.function.Predicate<com.solarized.firedown.data.entity.DownloadEntity> videos =
                    e -> e.getFileMimeType().startsWith("video/");
            DownloadListPagingSource.buildLayout(rows, new DownloadSortOrganizer(sort), videos, null, totals);
            List<com.solarized.firedown.data.entity.DownloadEntity> filtered = new ArrayList<>();
            for (DownloadIndexRow r : rows) if (videos.test(r.toEntity())) filtered.add(r.toEntity());
            java.util.Map<Integer, com.solarized.firedown.utils.GroupAggregate> old =
                    new java.util.HashMap<>(com.solarized.firedown.utils.DownloadAggregator.aggregate(filtered, sort));
            // The running block states its count only (its sizes trail the live
            // progress): the one deliberate difference.
            com.solarized.firedown.utils.GroupAggregate active = old.get(DownloadSortOrganizer.ACTIVE_CATEGORY);
            if (active != null) {
                old.put(DownloadSortOrganizer.ACTIVE_CATEGORY, new com.solarized.firedown.utils.GroupAggregate(active.count, 0));
            }
            assertEquals("sort " + sort, old, totals);
        }
    }
}
