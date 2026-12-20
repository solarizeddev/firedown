package com.solarized.firedown.data.repository;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.paging.ListenableFuturePagingSource;
import androidx.paging.PagingState;
import androidx.room.InvalidationTracker;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.solarized.firedown.Sorting;
import com.solarized.firedown.data.DownloadDatabase;
import com.solarized.firedown.data.dao.DownloadDao;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.DownloadIndexRow;
import com.solarized.firedown.utils.DownloadSortOrganizer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Predicate;

/**
 * The Downloads (and vault) list, section headers included, with ABSOLUTE
 * positions.
 *
 * <p>Why: the list used to be Room's LIMIT/OFFSET source + a client-side
 * chip filter + {@code insertSeparators}. Paging inserts a separator only
 * between LOADED rows, so a refresh (every write to the download table: a
 * regenerated thumbnail, a progress tick) reloaded a window around the user
 * and dropped the headers of everything else — the count and every
 * position below them moved (222 → 219 on a Galaxy A42), and in the
 * two-column grid an odd shift reflowed every tile: the row a "Regenerate
 * thumbnail" was tapped on left the screen ("nothing happened").
 *
 * <p>How: each generation reads the list's INDEX once — every row's id and
 * the few columns its order, header and chip read (DownloadDao.index*,
 * {@link DownloadIndexRow}) — applies the chip filter and the headers in
 * memory exactly as the old pipeline did ({@link DownloadSortOrganizer}:
 * a header before the first row and wherever the category changes), and so
 * knows the final list: header or row id at every position. A page is a
 * slice of it, its rows fetched by id. Keys are positions in that final
 * list, {@code itemsBefore}/{@code itemsAfter} count headers too, so the
 * count and positions are the same in every generation that has the same
 * rows, and a jump lands exactly where the fling did.
 *
 * <p>Invalidated by Room's tracker on any write to {@code download} (and by
 * the repository's direct-invalidation belt, which registers every source).
 * A row deleted between the index and its page → {@link LoadResult.Invalid}
 * (the next generation has the new index).
 */
public class DownloadListPagingSource extends ListenableFuturePagingSource<Integer, Object> {

    private final DownloadDao mDao;
    private final ListeningExecutorService mExecutor;
    private final int mSortType;
    private final boolean mSafe;
    private final Predicate<DownloadEntity> mFilter;
    private final InvalidationTracker mTracker;
    private final InvalidationTracker.Observer mObserver;
    /** Receives this generation's section-header totals (count + bytes per
     *  category, chip applied) once its layout is built — from the SAME pass
     *  that places the headers, so a header and its numbers always describe
     *  one snapshot. Replaces a second full read of every row (SELECT *) that
     *  re-ran on every write. Called on the executor; null: not wanted. */
    @Nullable private final java.util.function.Consumer<Map<Integer, com.solarized.firedown.utils.GroupAggregate>> mOnAggregates;

    /** The final list of this generation: an Integer row id, or a header. */
    private List<Object> mLayout;

    /**
     * A generation lives at least this long. A write that would invalidate a
     * younger one is deferred to that age — one trailing invalidation, never
     * dropped — so a burst of writes (ten downloads starting, a batch
     * finishing) costs about one list generation per window instead of one
     * per write, while a write to a quiet list still refreshes at once.
     */
    static final long MIN_LIFETIME_MS = 300;
    private static final java.util.concurrent.ScheduledExecutorService DEFERRED =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "paging-invalidate");
                t.setDaemon(true);
                return t;
            });
    private final long mCreatedAt = System.nanoTime() / 1_000_000L;
    /** When this generation's layout was built (0 = not yet): the minimum
     *  lifetime counts from it, so a slow index read on a huge library still
     *  leaves the generation time to be presented. */
    private volatile long mLaidOutAt;
    /** A request that came while the layout was still being built: the end of
     *  layout() schedules it (a slow index read on a huge library must not let
     *  a stream of writes replace every generation before it is shown). */
    private final java.util.concurrent.atomic.AtomicBoolean mPendingInvalidate = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean mDeferred = new java.util.concurrent.atomic.AtomicBoolean();
    /** Registered on the executor at the first load, never on the thread
     *  that built the source: adding the first observer of a table syncs
     *  Room's triggers (database I/O). A source never loaded never registers. */
    private boolean mObserving;

    public DownloadListPagingSource(@NonNull DownloadDatabase database, @NonNull Executor executor,
                                    int sortType, boolean safe, @NonNull Predicate<DownloadEntity> filter,
                                    @Nullable java.util.function.Consumer<Map<Integer, com.solarized.firedown.utils.GroupAggregate>> onAggregates) {
        this(database.downloadDao(), database.getInvalidationTracker(), executor, sortType, safe, filter, onAggregates);
    }

    /** {@code tracker} null: no self-invalidation (the JVM test's DAO fake). */
    DownloadListPagingSource(@NonNull DownloadDao dao, @Nullable InvalidationTracker tracker,
                             @NonNull Executor executor, int sortType, boolean safe,
                             @NonNull Predicate<DownloadEntity> filter) {
        this(dao, tracker, executor, sortType, safe, filter, null);
    }

    DownloadListPagingSource(@NonNull DownloadDao dao, @Nullable InvalidationTracker tracker,
                             @NonNull Executor executor, int sortType, boolean safe,
                             @NonNull Predicate<DownloadEntity> filter,
                             @Nullable java.util.function.Consumer<Map<Integer, com.solarized.firedown.utils.GroupAggregate>> onAggregates) {
        mOnAggregates = onAggregates;
        mDao = dao;
        mExecutor = MoreExecutors.listeningDecorator(executor instanceof java.util.concurrent.ExecutorService es
                ? es : new java.util.concurrent.AbstractExecutorService() {
                    // Room's query executor is a plain Executor: adapt it.
                    private volatile boolean shut;
                    @Override public void shutdown() { shut = true; }
                    @NonNull @Override public List<Runnable> shutdownNow() { shut = true; return Collections.emptyList(); }
                    @Override public boolean isShutdown() { return shut; }
                    @Override public boolean isTerminated() { return shut; }
                    @Override public boolean awaitTermination(long t, @NonNull java.util.concurrent.TimeUnit u) { return true; }
                    @Override public void execute(@NonNull Runnable r) { executor.execute(r); }
                });
        mSortType = sortType;
        mSafe = safe;
        mFilter = filter;
        mTracker = tracker;
        mObserver = new InvalidationTracker.Observer("download") {
            @Override
            public void onInvalidated(@NonNull Set<String> tables) {
                requestInvalidate();
            }
        };
        registerInvalidatedCallback(() -> {
            // Called on whatever thread invalidates (often main): the removal
            // (database I/O when it is the table's last observer) goes to the
            // executor.
            mExecutor.execute(this::stopObserving);
            return kotlin.Unit.INSTANCE;
        });
    }

    /** {@link #invalidate()}, now if this generation is at least
     *  {@link #MIN_LIFETIME_MS} old, else once it is (see there). */
    public void requestInvalidate() {
        if (mLaidOutAt == 0) {
            // Not laid out yet: the end of layout() schedules it.
            mPendingInvalidate.set(true);
            if (mLaidOutAt == 0) return;   // else layout just ended: decide now
        }
        long wait = mLaidOutAt + MIN_LIFETIME_MS - System.nanoTime() / 1_000_000L;
        if (wait <= 0) {
            invalidate();
        } else if (mDeferred.compareAndSet(false, true)) {
            DEFERRED.schedule(this::invalidate, wait, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public boolean getJumpingSupported() {
        return true;
    }

    @NonNull
    @Override
    public ListenableFuture<LoadResult<Integer, Object>> loadFuture(@NonNull LoadParams<Integer> params) {
        return mExecutor.submit(() -> load(params));
    }

    private synchronized void stopObserving() {
        if (mObserving && mTracker != null) {
            mTracker.removeObserver(mObserver);
            mObserving = false;
        }
    }

    private LoadResult<Integer, Object> load(LoadParams<Integer> params) {
        // A throw here would reach the Paging collector and crash the app
        // (ListenableFuturePagingSource does not catch): report it instead,
        // as Room's own source does.
        try {
            return loadOrThrow(params);
        } catch (RuntimeException e) {
            return new LoadResult.Error<>(e);
        }
    }

    private LoadResult<Integer, Object> loadOrThrow(LoadParams<Integer> params) {
        List<Object> layout = layout();
        int total = layout.size();
        int[] bounds = bounds(params instanceof LoadParams.Prepend, params instanceof LoadParams.Refresh,
                params.getKey(), params.getLoadSize(), total);
        int start = bounds[0];
        int end = bounds[1];

        List<Integer> ids = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            if (layout.get(i) instanceof Integer id) ids.add(id);
        }
        Map<Integer, DownloadEntity> rows = new HashMap<>(ids.size() * 2);
        if (!ids.isEmpty()) {
            com.solarized.firedown.utils.Tracing.begin("paging:rows");
            try {
                for (DownloadEntity e : mDao.findByIds(ids)) rows.put(e.getId(), e);
            } finally { com.solarized.firedown.utils.Tracing.end(); }
        }
        List<Object> data = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            Object slot = layout.get(i);
            if (slot instanceof Integer id) {
                DownloadEntity e = rows.get(id);
                if (e == null) return new LoadResult.Invalid<>();   // deleted since the index
                data.add(e);
            } else {
                data.add(slot);
            }
        }
        return new LoadResult.Page<>(data,
                start > 0 ? start : null,
                end < total ? end : null,
                start, total - end);
    }

    /** [start, end) of a page: a prepend ends at its key; an append starts
     *  at its key; a refresh starts at its key, pulled back so a refresh
     *  near the end still loads a full page. Clamped to [0, total]. */
    static int[] bounds(boolean prepend, boolean refresh, @Nullable Integer key, int size, int total) {
        int start;
        int end;
        if (prepend) {
            end = Math.max(0, Math.min(key == null ? 0 : key, total));
            start = Math.max(0, end - size);
        } else {
            start = key == null ? 0 : Math.max(0, Math.min(key, total));
            if (refresh && start + size > total) start = Math.max(0, total - size);
            end = Math.min(total, start + size);
        }
        return new int[]{start, end};
    }

    /** The final list of this generation, read once (synchronized: Paging
     *  may load a prepend and an append concurrently). */
    private synchronized List<Object> layout() {
        if (mLayout != null) return mLayout;
        // Observe BEFORE reading the index, so no write after the read is missed.
        if (!mObserving && mTracker != null) {
            mTracker.addObserver(mObserver);
            mObserving = true;
            if (getInvalid()) stopObserving();   // invalidated meanwhile
        }
        List<DownloadIndexRow> index;
        com.solarized.firedown.utils.Tracing.begin("paging:index");
        try {
            index = switch (mSortType) {
                case Sorting.SORT_SIZE -> mDao.indexBySize(mSafe);
                case Sorting.SORT_ALPHABET -> mDao.indexByName(mSafe);
                case Sorting.SORT_DOMAIN -> mDao.indexByDomain(mSafe);
                default -> mDao.indexByDate(mSafe);
            };
        } finally { com.solarized.firedown.utils.Tracing.end(); }
        Map<Integer, com.solarized.firedown.utils.GroupAggregate> totals = new HashMap<>();
        com.solarized.firedown.utils.Tracing.begin("paging:layout");
        try {
            mLayout = buildLayout(index, new DownloadSortOrganizer(mSortType), mFilter,
                    mSortType == Sorting.SORT_DOMAIN ? NEWEST_FIRST : null, totals);
        } finally { com.solarized.firedown.utils.Tracing.end(); }
        mLaidOutAt = System.nanoTime() / 1_000_000L;
        if (mPendingInvalidate.getAndSet(false) && mDeferred.compareAndSet(false, true)) {
            DEFERRED.schedule(this::invalidate, MIN_LIFETIME_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        // A generation already replaced publishes nothing (the newer one does).
        if (mOnAggregates != null && !getInvalid()) mOnAggregates.accept(totals);
        return mLayout;
    }

    /** The domain sort's order inside one domain (the index orders by the
     *  full origin URL, so one domain's rows can come in several runs). */
    static final java.util.Comparator<DownloadIndexRow> NEWEST_FIRST =
            (a, b) -> Long.compare(b.fileDate, a.fileDate);

    static List<Object> buildLayout(@NonNull List<DownloadIndexRow> index,
                                    @NonNull DownloadSortOrganizer organizer,
                                    @NonNull Predicate<DownloadEntity> filter) {
        return buildLayout(index, organizer, filter, null, null);
    }

    static List<Object> buildLayout(@NonNull List<DownloadIndexRow> index,
                                    @NonNull DownloadSortOrganizer organizer,
                                    @NonNull Predicate<DownloadEntity> filter,
                                    @Nullable java.util.Comparator<DownloadIndexRow> withinCategory) {
        return buildLayout(index, organizer, filter, withinCategory, null);
    }

    /** The index, filtered, each category as ONE block under one header, the
     *  blocks in the order their first row comes in the index, the rows of a
     *  block in index order (or {@code withinCategory}'s, when given).
     *
     *  <p>Why one block per category rather than a header at each change:
     *  the SQL order and the header's category are not the same key. Name
     *  sort groups by the upper-case first letter, but SQL orders the names
     *  (also with NOCASE: "_x" sits between "Z…" and "a…", "~x" and emoji
     *  after "z…", all of them "#"); domain sort groups by the domain while
     *  SQL orders by the whole origin URL (www.x.com and x.com, http and
     *  https). A header at each change gave a letter or a domain two
     *  headers, each with the whole category's count. Size and date sort
     *  are already contiguous, so this keeps them as they were. */
    /** As {@link #buildLayout(List, DownloadSortOrganizer, Predicate, java.util.Comparator)},
     *  also filling {@code totalsOut} (when given) with each category's row
     *  count and total bytes — the section headers' numbers. */
    static List<Object> buildLayout(@NonNull List<DownloadIndexRow> index,
                                    @NonNull DownloadSortOrganizer organizer,
                                    @NonNull Predicate<DownloadEntity> filter,
                                    @Nullable java.util.Comparator<DownloadIndexRow> withinCategory,
                                    @Nullable Map<Integer, com.solarized.firedown.utils.GroupAggregate> totalsOut) {
        java.util.LinkedHashMap<Integer, List<DownloadIndexRow>> blocks = new java.util.LinkedHashMap<>();
        int rows = 0;
        for (DownloadIndexRow row : index) {
            DownloadEntity e = row.toEntity();
            if (!filter.test(e)) continue;
            blocks.computeIfAbsent(organizer.getCategory(e), k -> new ArrayList<>()).add(row);
            rows++;
        }
        List<Object> layout = new ArrayList<>(rows + blocks.size());
        for (Map.Entry<Integer, List<DownloadIndexRow>> block : blocks.entrySet()) {
            List<DownloadIndexRow> members = block.getValue();
            if (withinCategory != null) members.sort(withinCategory);   // stable
            layout.add(organizer.createSeparator(block.getKey()));
            long bytes = 0;
            for (DownloadIndexRow row : members) {
                layout.add(row.uid);
                bytes += row.fileSize;
            }
            if (totalsOut != null) {
                // The running block states its count only: its rows' sizes are
                // a checkpoint behind the live progress (LiveProgressStore), and
                // a moving total is what rewrote that header on every tick.
                // (formatGroupSubtitle prints "N files" alone for 0 bytes.)
                if (block.getKey() == DownloadSortOrganizer.ACTIVE_CATEGORY) bytes = 0;
                totalsOut.put(block.getKey(), new com.solarized.firedown.utils.GroupAggregate(members.size(), bytes));
            }
        }
        return layout;
    }

    @Nullable
    @Override
    public Integer getRefreshKey(@NonNull PagingState<Integer, Object> state) {
        Integer anchor = state.getAnchorPosition();
        if (anchor == null) return null;
        return Math.max(0, anchor - state.getConfig().initialLoadSize / 2);
    }
}
