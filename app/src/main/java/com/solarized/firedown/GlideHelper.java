package com.solarized.firedown;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatImageView;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.HttpException;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.engine.GlideException;

import java.io.File;
import java.io.FileNotFoundException;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.LazyHeaders;
import com.bumptech.glide.load.resource.bitmap.VideoDecoder;
import com.bumptech.glide.request.FutureTarget;
import com.bumptech.glide.request.RequestListener;
import com.bumptech.glide.request.RequestOptions;
import com.bumptech.glide.request.target.Target;
import com.bumptech.glide.signature.ObjectKey;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.RestoredFileAccess;
import com.solarized.firedown.data.CaptureFrameStore;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.data.FaviconStore;
import com.solarized.firedown.glide.DomainThumbnail;
import com.solarized.firedown.glide.FaviconModel;
import com.solarized.firedown.glide.MimeTypeThumbnail;
import com.solarized.firedown.glide.GeckoImageFallback;
import com.solarized.firedown.glide.ThumbnailStrikes;
import com.solarized.firedown.manager.UrlType;
import com.solarized.firedown.utils.BrowserHeaders;
import com.solarized.firedown.okhttp.SafeHeaders;
import com.solarized.firedown.utils.CredentialHeaders;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.Utils;

import dagger.hilt.EntryPoint;
import dagger.hilt.InstallIn;
import dagger.hilt.android.EntryPointAccessors;
import dagger.hilt.components.SingletonComponent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class GlideHelper {

    // A literal, not GlideHelper.class.getSimpleName(): R8 renames the class in
    // a release build, so the diagnostic build's thumbnail lines were logged
    // under an obfuscated tag that `adb logcat -s GlideHelper:*` filtered out.
    private static final String TAG = "GlideHelper";

    /**
     * Fixed decode size for DownloadEntity thumbnails.
     * Using a single size across list and grid modes means the memory cache key
     * is identical in both modes — toggling view mode hits the cache instead of
     * re-decoding. 16:10 matches the grid cell aspect ratio so centerCrop doesn't
     * discard pixels there; the list's ~1:1 thumbnail crops the sides, which is
     * fine at 78dp where fine detail isn't visible anyway.
     */
    private static final int THUMB_WIDTH  = 512;
    private static final int THUMB_HEIGHT = 320;

    /** When a download has no explicitly chosen thumbnail position
     *  ({@code thumbnailDuration == 0}), seek this far in (µs) and take the
     *  first keyframe at/after it (OPTION_NEXT_SYNC) — videos open on a
     *  black/blank frame, so {@code .frame(0)} yields a black thumbnail. Small
     *  on purpose: NEXT_SYNC lands on the first keyframe past this offset, so it
     *  only needs to clear the opening, and a large offset would clamp the many
     *  short clips this app captures to the head. Applied only to video;
     *  audio renders embedded cover art (frame position irrelevant) and
     *  images have none. */
    private static final long DEFAULT_THUMBNAIL_FRAME_US = 2_000_000L;

    private GlideHelper() {}

    /** The frame a thumbnail view last asked for, per file (view tag
     *  {@code R.id.glide_thumb_frame}). */
    private record ThumbFrame(int id, int urlHash, long interval) {
        boolean isOtherFrameOf(int otherId, int otherUrlHash, long otherInterval) {
            return id == otherId && urlHash == otherUrlHash && interval != otherInterval;
        }
    }

    /** The transformation {@code into(ImageView)} adds for the view's scale
     *  type — to the MAIN request only, never to a thumbnail request, and it
     *  is part of the cache key: a thumbnail reading the bind's memory-cache
     *  entry must add it itself (Glide's RequestBuilder.into, same table). */
    private static RequestOptions withViewScale(RequestOptions options, ImageView view) {
        if (options.isTransformationSet() || !options.isTransformationAllowed()
                || view.getScaleType() == null) {
            return options;
        }
        return switch (view.getScaleType()) {
            case CENTER_CROP -> options.optionalCenterCrop();
            case CENTER_INSIDE, FIT_XY -> options.optionalCenterInside();
            case FIT_CENTER, FIT_START, FIT_END -> options.optionalFitCenter();
            default -> options;
        };
    }

    /** The decode options of one frame of a Downloads thumbnail, shared by
     *  the bind, the preloader and the Regenerate hold (the previous frame):
     *  their cache keys must be identical. */
    private static RequestOptions frameOptions(RequestOptions requestOptions, long interval,
                                               String mimeType, String filePath) {
        // clone() so we don't mutate the caller's shared RequestOptions —
        // .frame()/.override()/.set() return `this` (in-place mutation),
        // and the adapter / preloader both reuse a single options instance
        // across every call, so without the clone the most-recent item's
        // mime/filepath/frame leak into every prior in-flight request.
        RequestOptions options = requestOptions.clone()
                .frame(interval)
                // Take the first keyframe AT OR AFTER `interval` (NEXT_SYNC).
                // The default OPTION_CLOSEST_SYNC can snap back to the black t=0
                // keyframe on a sparse GOP; OPTION_CLOSEST would decode the exact
                // frame but walks the whole GOP (too heavy for a scrolling list).
                // NEXT_SYNC is a single-keyframe decode that's always past the
                // (small) offset — so past the black intro and never t=0.
                .set(VideoDecoder.FRAME_OPTION, MediaMetadataRetriever.OPTION_NEXT_SYNC)
                .override(THUMB_WIDTH, THUMB_HEIGHT)
                .set(GlideRequestOptions.FRAME, interval);
        return withFileOptions(options, mimeType, filePath);
    }

    /** The loading thumbnail's ground: a ColorDrawable equal to another of
     *  the same colour (see {@link #load(DownloadEntity, RequestOptions, AppCompatImageView)}). */
    private static final class GroundDrawable extends android.graphics.drawable.ColorDrawable {
        GroundDrawable(int color) {
            super(color);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof GroundDrawable g && g.getColor() == getColor();
        }

        @Override
        public int hashCode() {
            return getColor();
        }
    }

    /**
     * Effective frame position for a download thumbnail: the user-chosen
     * position when set, otherwise {@link #DEFAULT_THUMBNAIL_FRAME_US} for video
     * (skip the black opening frame), otherwise 0. Used by both {@link #load}
     * and {@link #preloadDownload} so the {@code .frame()} value AND the cache
     * signature stay identical between the two paths.
     */
    /**
     * Public view of {@link #effectiveThumbnailFrame}: the exact frame position
     * (µs) the Downloads list renders for this entity. Backup reuses it so a
     * backed-up file's stored preview is the SAME frame as the list thumbnail
     * (precise + never the black opening frame), instead of guessing an offset.
     */
    public static long thumbnailFrameUs(DownloadEntity entity) {
        return effectiveThumbnailFrame(entity);
    }

    private static long effectiveThumbnailFrame(DownloadEntity entity) {
        long interval = entity.getThumbnailDuration();
        if (interval > 0) {
            return interval;                 // user-chosen position (e.g. regenerate)
        }
        if (!FileUriHelper.isVideo(entity.getFileMimeType())) {
            return interval;                 // 0 — audio uses cover art, images have none
        }
        long duration = entity.getDuration();   // µs, 0 when unknown
        // Offset a few seconds in to skip the black opening frame — but only
        // when the clip is long enough to contain it. A clip shorter than the
        // offset just decodes the head: frame 0 is fine for a short clip, same
        // as the decode-error fallback. Unknown duration assumes a normal-length
        // video (a clip shorter than that fails the seek and keeps the glyph).
        if (duration > 0 && duration <= DEFAULT_THUMBNAIL_FRAME_US) {
            return 0;
        }
        return DEFAULT_THUMBNAIL_FRAME_US;
    }


    // ── Safe clear for onViewRecycled ────────────────────────────────────

    /**
     * Clears Glide load on the given ImageViews using application context.
     * Safe to call during activity destruction — never crashes.
     * Use this in onViewRecycled() instead of Glide.with(view).clear().
     */
    public static void clearSafe(@NonNull ImageView... views) {
        for (ImageView view : views) {
            if (view == null) continue;
            try {
                Glide.with(view).clear(view);
            } catch (IllegalArgumentException ignored) {
                Log.w(TAG, "clearSafe", ignored);
            }
        }
    }


    private static Drawable generateThumbnail(@NonNull String mimeType,
                                              @NonNull AppCompatImageView image) {
        // Vector-style drawable: paints the tinted card + centred icon
        // straight to the host's canvas at its current bounds, so the
        // result is crisp at any view size (grid / list / sw600 / sw720)
        // without per-size raster caches or first-frame blur from a
        // raster scaled into a larger cell. Fills the whole rounded
        // thumbnail slot (a centred 16:10 card would float with
        // transparent bands and never reach the rounded corners) with ONE
        // opaque ground per theme — the selection wash, see
        // MimeTypeThumbnail.groundColor.
        // The grid caption's ink follows the ground (FallbackInks), which is
        // what the FallbackCallback exists to signal.
        return MimeTypeThumbnail.generateDrawable(image.getContext(), mimeType, true);
    }

    private static <T> RequestListener<T> fallbackListener(@NonNull String mimeType,
                                                           @NonNull AppCompatImageView image) {
        return fallbackListener(mimeType, image, null);
    }

    /**
     * Tells a grid adapter whether its thumbnail slot ended up showing the
     * generated mime placeholder ({@code true}) or a real picture
     * ({@code false}), so the tile's caption can take the matching ink
     * ({@code FallbackInks}): a photo gets white over the scrim, the
     * placeholder gets the ink the {@code mime_fallback_*} resources declare —
     * dark on the light theme's cream. Called synchronously when the load
     * short-circuits to the glyph, else from Glide's listener when the request
     * resolves, so the adapter must check the holder is still bound to the
     * same item before acting.
     */
    public interface FallbackCallback {
        void onFallback(boolean fallback);
    }

    private static <T> RequestListener<T> fallbackListener(@NonNull String mimeType,
                                                           @NonNull AppCompatImageView image,
                                                           @Nullable FallbackCallback callback) {
        return fallbackListener(mimeType, image, callback, "thumbnail", null);
    }

    /**
     * {@code what} names the request in the diagnostic log; {@code refusedKey},
     * when set, is the poster URL to remember if the server refuses it (see
     * {@link #sRefusedPosters}).
     */
    private static <T> RequestListener<T> fallbackListener(@NonNull String mimeType,
                                                           @NonNull AppCompatImageView image,
                                                           @Nullable FallbackCallback callback,
                                                           @NonNull String what,
                                                           @Nullable String refusedKey) {
        return new RequestListener<>() {
            @Override
            public boolean onLoadFailed(GlideException e, Object model,
                                        @NonNull Target<T> target, boolean isFirstResource) {
                logThumbnailFailure(what, model, e);
                rememberIfRefused(refusedKey, e);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                if (callback != null) {
                    callback.onFallback(true);
                }
                return true; // handled
            }

            @Override
            public boolean onResourceReady(@NonNull T resource, @NonNull Object model,
                                           Target<T> target, @NonNull DataSource dataSource,
                                           boolean isFirstResource) {
                logThumbnailLoaded(what, model, dataSource);
                if (callback != null) {
                    callback.onFallback(false);
                }
                return false; // let Glide handle it
            }
        };
    }

    /**
     * Capture posters a server refused with a 4xx, by URL, with the time of
     * the refusal. Glide caches what loads, never what fails, so every bind
     * of a tile whose poster is refused would fetch it again (a live page
     * rebinds its tiles several times a second), each bind a round trip
     * before the glyph could show. For {@link #REFUSED_POSTER_TTL_MS} a
     * refused poster goes straight to the glyph. A 408,
     * a 429, a 5xx or a network error is not remembered: those can clear on
     * the next try. Main thread only (load and the Glide listeners run there).
     */
    private static final LruCache<String, Long> sRefusedPosters = new LruCache<>(256);
    private static final long REFUSED_POSTER_TTL_MS = TimeUnit.MINUTES.toMillis(10);

    private static boolean posterRefused(@NonNull String url) {
        Long at = sRefusedPosters.get(url);
        if (at == null) {
            return false;
        }
        if (SystemClock.elapsedRealtime() - at > REFUSED_POSTER_TTL_MS) {
            sRefusedPosters.remove(url);
            return false;
        }
        return true;
    }

    private static void rememberIfRefused(@Nullable String url, @Nullable GlideException e) {
        if (url == null || e == null) {
            return;
        }
        for (Throwable cause : e.getRootCauses()) {
            if (cause instanceof HttpException http) {
                int status = http.getStatusCode();
                if (status >= 400 && status < 500 && status != 408 && status != 429) {
                    sRefusedPosters.put(url, SystemClock.elapsedRealtime());
                }
                return;
            }
        }
    }

    /**
     * Whether thumbnail loads are logged: debug builds, and a release built
     * with {@code -Pfiredown.diagnostic=true}, which also keeps
     * {@code android.util.Log} through R8 (app/build.gradle). Both are
     * compile-time constants, so in a published build every log below is
     * dead code R8 removes. {@code adb logcat -s GlideHelper:*}.
     */
    private static boolean logThumbnails() {
        return BuildConfig.DEBUG || BuildConfig.DIAGNOSTIC;
    }

    /**
     * Diagnosis of a thumbnail that fell back to the mime glyph: the model
     * Glide was handed (a poster GlideUrl, a data: URI or a file)
     * and every root cause (an HTTP status, an UnknownHost, a decoder that
     * declined). Without it a glyph on a row says nothing about WHICH fetch
     * failed — the JW Player report (a poster host the device could not
     * reach) took a HAR to attribute. {@code what} names the request.
     */
    private static void logThumbnailFailure(@NonNull String what, @Nullable Object model,
                                            @Nullable GlideException e) {
        if (!logThumbnails()) {
            return;
        }
        StringBuilder sb = new StringBuilder(what).append(" failed: model=").append(model);
        if (e != null) {
            sb.append(" message=").append(e.getMessage());
            for (Throwable cause : e.getRootCauses()) {
                sb.append(" | cause=").append(cause.getClass().getSimpleName())
                        .append(": ").append(cause.getMessage());
            }
        }
        Log.w(TAG, sb.toString());
    }

    /**
     * The other half of {@link #logThumbnailFailure}: which model a picture
     * came from. A thumbnail that loads but shows the wrong thing (a black
     * frame) is not a failure, and only this line says which model it was
     * read from. A memory-cache hit (every
     * rebind of a row already shown) is skipped: it says nothing new.
     */
    private static void logThumbnailLoaded(@NonNull String what, @Nullable Object model,
                                           @Nullable DataSource source) {
        if (!logThumbnails() || source == DataSource.MEMORY_CACHE) {
            return;
        }
        Log.i(TAG, what + " loaded: model=" + model + " source=" + source);
    }

    /**
     * The third outcome: a capture whose slot gets the mime glyph without any
     * Glide request at all (no URL, a mime outside video/image/audio, audio
     * with no possible cover art, a Mega handle). Neither listener runs on
     * those paths, so without this line a glyph there logged nothing and
     * could not be told apart from a load that never happened.
     */
    private static void logThumbnailGlyph(@NonNull String reason,
                                          @NonNull BrowserDownloadEntity entity) {
        if (!logThumbnails()) {
            return;
        }
        Log.i(TAG, "thumbnail glyph: " + reason + " mime=" + entity.getMimeType()
                + " type=" + entity.getType() + " url=" + entity.getFileUrl()
                + " thumb=" + entity.getFileThumbnail());
    }

    /** A poster not fetched because the server refused it moments ago. */
    private static void logPosterSkipped(@NonNull String poster) {
        if (!logThumbnails()) {
            return;
        }
        Log.i(TAG, "poster skipped, refused recently: " + poster + " -> glyph");
    }

    /**
     * Variant of {@link #fallbackListener} for the audio/video branch
     * that ALSO persists a negative-cache flag on the entity once every
     * decoder fails for a {@link Download#FINISHED} file. Subsequent
     * paging accesses then short-circuit the whole Glide chain via
     * {@link DownloadEntity#isFileThumbnailUnavailable()} instead of
     * re-running {@code MediaMetadataRetriever} (one binder round-trip + one
     * Stagefright init each) per scroll past the row.
     *
     * <p>Gated on {@code STATUS_COMPLETE} so an in-flight download that
     * fails a probe on a partial file isn't permanently poisoned.</p>
     */
    private static <T> RequestListener<T> negativeCachingFallbackListener(
            @NonNull DownloadEntity entity,
            @NonNull String mimeType,
            @NonNull AppCompatImageView image) {
        return new RequestListener<>() {
            @Override
            public boolean onLoadFailed(GlideException e, Object model,
                                        @NonNull Target<T> target, boolean isFirstResource) {
                logThumbnailFailure("download thumbnail", model, e);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                // Only negative-cache a GENUINE decode failure (file opened,
                // no extractable frame). An ACCESS failure
                // (FileNotFoundException / EACCES) is transient — e.g. a
                // RESTORED foreign-owned file before its SAF grant resolves,
                // or shared storage before the permission is held. Poisoning
                // on that would permanently stick the mime icon even once the
                // file becomes readable (the short-circuit at the top of
                // load() never retries). Same "trust is per path" stance as
                // MediaListenerWorker.
                // A failure only STRIKES the row: one file can crash the
                // phone's media service and fail every decode running at that
                // moment, so the mark waits for a check of this file alone
                // (ThumbnailStrikes, checkStruck).
                if (entity.getFileStatus() == Download.FINISHED
                        && !entity.isFileThumbnailUnavailable()
                        && !isAccessFailure(e)) {
                    strikeAndCheck(entity);
                }
                return true; // handled
            }

            @Override
            public boolean onResourceReady(@NonNull T resource, @NonNull Object model,
                                           Target<T> target, @NonNull DataSource dataSource,
                                           boolean isFirstResource) {
                return false; // let Glide handle it
            }
        };
    }

    // ── Two strikes before a thumbnail is marked unavailable ────────────

    /** Longer than the media service takes to restart after a crash: a
     *  check starts this long after the last strike or failed check, so it
     *  never decodes into the same crash. */
    private static final long STRIKE_CHECK_PAUSE_MS = 3000;

    /** Checks of one row whose result was spoiled by another failure. */
    private static final int STRIKE_CHECK_RETRIES = 2;

    private static final ExecutorService STRIKE_CHECKS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "thumb-strike-check");
        t.setDaemon(true);
        return t;
    });

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Uptime of the last strike or failed check (written on both threads). */
    private static volatile long sLastFailureAt;

    private static final MutableLiveData<Long> THUMBNAIL_RECOVERED = new MutableLiveData<>();
    private static long sRecoveredGeneration;

    /** The generation each recovered row recovered at (main thread, the
     *  newest few hundred): the list rebinds what recovered since it last
     *  looked, whether or not its row was bound struck. */
    private static final LinkedHashMap<Integer, Long> RECOVERED_AT = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Long> eldest) {
            return size() > 512;
        }
    };

    /** The current recovery generation. Main thread. */
    public static long recoveredGeneration() {
        return sRecoveredGeneration;
    }

    /** Whether this row's thumbnail recovered after {@code generation}. Main thread. */
    public static boolean recoveredSince(int id, long generation) {
        Long at = RECOVERED_AT.get(id);
        return at != null && at > generation;
    }

    /** Moves when a struck download's check decoded a thumbnail: the list
     *  rebinds the rows that recovered since it last looked
     *  ({@link #recoveredSince}; a struck row shows the glyph and is not
     *  decoded in a bind). A counter, not an id: several can recover while
     *  the list is stopped. Main thread. */
    public static LiveData<Long> thumbnailRecovered() {
        return THUMBNAIL_RECOVERED;
    }

    private static void strikeAndCheck(@NonNull DownloadEntity entity) {
        sLastFailureAt = SystemClock.uptimeMillis();
        if (!ThumbnailStrikes.SHARED.strike(entity.getId())) {
            return;
        }
        DownloadEntity copy = new DownloadEntity(entity);
        STRIKE_CHECKS.execute(() -> checkStruck(copy, 0));
    }

    /**
     * The second opinion, alone: the list's own request (its keys, so a
     * decoded thumbnail is in the cache for the rebind), after the pause,
     * with no other check running. Decoded: the strike goes and the list
     * rebinds. Failed while no other row was struck: marked, and the strike
     * stays until the marked row reaches the list. Failed while another row
     * failed beside it: checked again later, twice at most, then left
     * undecided. Access failure
     * (the file became unreadable or went): the strike goes, binds retry as
     * before. Timeout or interrupt: undecided, the strike stays, so the row is
     * not decoded again this session.
     */
    private static void checkStruck(@NonNull DownloadEntity entity, int attempt) {
        int id = entity.getId();
        try {
            // Again after each sleep: a strike during it moves the deadline.
            long wait = sLastFailureAt + STRIKE_CHECK_PAUSE_MS - SystemClock.uptimeMillis();
            while (wait > 0) {
                Thread.sleep(wait);
                wait = sLastFailureAt + STRIKE_CHECK_PAUSE_MS - SystemClock.uptimeMillis();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!ThumbnailStrikes.SHARED.isStruck(id)) {
            return;   // Regenerate cleared it
        }
        long strikesBefore = ThumbnailStrikes.SHARED.strikeCount();
        Context context = App.getAppContext();
        RequestManager glide = Glide.with(context);
        FutureTarget<?> future = null;
        boolean decoded = false;
        boolean failed = false;
        boolean access = false;
        try {
            future = videoAudioRequest(glide, entity, new RequestOptions().optionalCenterCrop()).submit();
            future.get(SYNC_THUMB_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            decoded = true;
        } catch (ExecutionException e) {
            failed = true;
            access = e.getCause() instanceof GlideException g && isAccessFailure(g);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | RuntimeException e) {
            // undecided
        } finally {
            if (future != null) {
                glide.clear(future);
            }
        }
        boolean spoiled = ThumbnailStrikes.SHARED.strikeCount() != strikesBefore;
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "strike check id=" + id + " decoded=" + decoded + " failed=" + failed
                    + " access=" + access + " spoiled=" + spoiled + " attempt=" + attempt);
        }
        if (decoded) {
            ThumbnailStrikes.SHARED.clear(id);
            MAIN.post(() -> {
                sRecoveredGeneration++;
                RECOVERED_AT.remove(id);
                RECOVERED_AT.put(id, sRecoveredGeneration);
                THUMBNAIL_RECOVERED.setValue(sRecoveredGeneration);
            });
        } else if (access) {
            ThumbnailStrikes.SHARED.clear(id);
        } else if (failed) {
            sLastFailureAt = SystemClock.uptimeMillis();
            if (!spoiled) {
                markThumbnailUnavailableAsync(context, entity);
            } else if (attempt < STRIKE_CHECK_RETRIES) {
                STRIKE_CHECKS.execute(() -> checkStruck(entity, attempt + 1));
            }
            // Spoiled every time: undecided, never a mark on that evidence.
        }
    }

    /**
     * Whether a Glide load failed because the file couldn't be OPENED (an
     * access error: {@link FileNotFoundException}, which is how an EACCES on a
     * foreign-owned restored file surfaces) rather than because it decoded to
     * nothing. Access failures are transient and must not poison the
     * negative-cache. Walks the GlideException root causes since the real
     * cause is nested under the per-decoder wrapper exceptions.
     */
    private static boolean isAccessFailure(GlideException e) {
        if (e == null) {
            return false;
        }
        for (Throwable cause : e.getRootCauses()) {
            // Gecko's decoder busy or not ready yet says nothing about the file either.
            if (cause instanceof FileNotFoundException || cause instanceof GeckoImageFallback.Busy) {
                return true;
            }
        }
        return false;
    }

    /**
     * Hilt EntryPoint so this static helper can reach the singleton
     * {@link DownloadDataRepository} from a Glide listener callback, and the
     * {@link FaviconStore} from a favicon bind — same pattern
     * {@link GlideModule} uses for OkHttpClient.
     */
    @EntryPoint
    @InstallIn(SingletonComponent.class)
    interface RepositoryEntryPoint {
        DownloadDataRepository getDownloadRepository();

        FaviconStore getFaviconStore();
    }

    /**
     * Mark the entity's row as "Glide decoders exhausted for this file."
     * The repo dispatches the Room write on its own disk executor, never
     * the main thread. Updates the in-memory entity too so subsequent
     * binds on the same instance short-circuit instantly without waiting
     * for the next PagingSource invalidation.
     */
    private static void markThumbnailUnavailableAsync(@NonNull Context context,
                                                      @NonNull DownloadEntity entity) {
        entity.setFileThumbnailUnavailable(true);
        try {
            RepositoryEntryPoint entryPoint = EntryPointAccessors.fromApplication(
                    context.getApplicationContext(), RepositoryEntryPoint.class);
            entryPoint.getDownloadRepository().setThumbnailUnavailable(entity.getId(), true);
        } catch (IllegalStateException e) {
            // Not in a Hilt context (shouldn't happen in app code, but guard
            // for tests / preview renders so a failed Glide load still
            // shows the icon).
            Log.w(TAG, "markThumbnailUnavailable: no Hilt entry point", e);
        }
    }


    public static void load(String icon, AppCompatImageView image,
                            RequestOptions options, int placeholder) {
        Glide.with(image).load(icon)
                .placeholder(placeholder)
                .fallback(placeholder)
                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                .apply(options)
                .into(image);
    }


    // ── Favicon / icon loading ──────────────────────────────────────────

    public static void load(String icon, String url,
                            AppCompatImageView image, RequestOptions options) {
        load(icon, url, image, options, true);
    }

    /**
     * A page favicon. {@code persist} is false on a surface that can show a
     * PRIVATE tab (tab grid, browser popup, security sheet, autocomplete in a
     * private tab): a stored icon is still read, but one fetched to fill a gap
     * is never written to the favicon store — the file would be a record of a
     * private visit.
     */
    public static void load(String icon, String url,
                            AppCompatImageView image, RequestOptions options, boolean persist) {

        RequestListener<Drawable> listener = domainFallbackListener(url, image);

        if (TextUtils.isEmpty(icon)) {
            image.setImageDrawable(generateDomainThumbnail(url, image));
            return;
        }

        // Data URI — load directly as String, not as GlideUrl (DataUriModelLoader
        // decodes it — Base64 or percent-encoded). An SVG data URI (incl. the
        // common emoji favicon "data:image/svg+xml,<url-encoded svg>") must flag
        // an SVG mime so SvgDecoder engages — its handles() gates on the mime,
        // and a data URI has no .svg path to sniff.
        if (icon.startsWith("data:")) {
            RequestOptions dataOptions = icon.regionMatches(true, 0, "data:image/svg", 0, 14)
                    ? options.clone().set(GlideRequestOptions.MIMETYPE, "image/svg+xml")
                    : options;
            Glide.with(image).load(icon)
                    .listener(listener)
                    .diskCacheStrategy(DiskCacheStrategy.NONE)
                    .apply(dataOptions)
                    .into(image);
            return;
        }

        // Externalized icon file (TabIconStore — a data: favicon persisted as a
        // sidecar file, referenced by absolute path in the sessions file) or any
        // other local path. Load the File directly — the network branch below
        // would try it as a URL and fail. An .svg path needs the SVG mime flag
        // for SvgDecoder, same as the data: branch; DiskCacheStrategy.NONE
        // because the source already IS a local file.
        if (icon.startsWith("/")) {
            RequestOptions fileOptions = icon.regionMatches(true, icon.length() - 4, ".svg", 0, 4)
                    ? options.clone().set(GlideRequestOptions.MIMETYPE, "image/svg+xml")
                    : options;
            Glide.with(image).load(new File(icon))
                    .listener(listener)
                    .diskCacheStrategy(DiskCacheStrategy.NONE)
                    .apply(fileOptions)
                    .into(image);
            return;
        }

        // http(s): Firedown's own favicon store (FaviconStore) — the stored
        // bytes, never the network, when we have them; one fetch (stored
        // unless ephemeral) when we don't. Refreshing a stale icon happens on a
        // page VISIT (IconsRepository), not here. DiskCacheStrategy.NONE: the
        // store is the disk cache, and a Glide copy would survive the history
        // clear that empties the store. The model's cache version changes when
        // the stored bytes change, so the memory cache can't keep an old
        // bitmap. Cloned options: the caller's RequestOptions are shared across
        // a list's rows, and set() mutates.
        RequestOptions netOptions = options.clone().set(GlideRequestOptions.FILEPATH, icon);
        String version = faviconStore(image.getContext()).cacheVersion(icon);

        Glide.with(image).load(new FaviconModel(icon, url, persist, version))
                .listener(listener)
                .diskCacheStrategy(DiskCacheStrategy.NONE)
                .apply(netOptions)
                .into(image);
    }

    /** The favicon store, for the cache version a favicon bind needs: this
     *  helper is static, so it reaches the Hilt singleton through the entry
     *  point, the way the thumbnail path reaches the download repository. */
    private static FaviconStore faviconStore(@NonNull Context context) {
        return EntryPointAccessors.fromApplication(
                context.getApplicationContext(), RepositoryEntryPoint.class).getFaviconStore();
    }

    private static BitmapDrawable generateDomainThumbnail(String url,
                                                          @NonNull AppCompatImageView image) {
        Context ctx = image.getContext();
        String domain = url != null ? Uri.parse(url).getHost() : null;
        if (TextUtils.isEmpty(domain)) domain = "#";
        int size = (int) (ctx.getResources().getDisplayMetrics().density * 48);
        return new BitmapDrawable(image.getResources(),
                DomainThumbnail.generate(ctx, domain, size));
    }

    private static RequestListener<Drawable> domainFallbackListener(String url,
                                                                    @NonNull AppCompatImageView image) {
        return new RequestListener<>() {
            @Override
            public boolean onLoadFailed(GlideException e, Object model,
                                        @NonNull Target<Drawable> target, boolean isFirstResource) {
                image.setImageDrawable(generateDomainThumbnail(url, image));
                return true;
            }

            @Override
            public boolean onResourceReady(@NonNull Drawable resource, @NonNull Object model,
                                           Target<Drawable> target, @NonNull DataSource dataSource,
                                           boolean isFirstResource) {
                return false;
            }
        };
    }


    /**
     * Sets a row's mime type and path on Glide options, leaving out a null.
     * Glide's {@code set} refuses null, and a row can lack either column (a
     * restored backup, an imported download list, a file another app opened
     * with no type); an unset option reads as its declared default
     * (octet-stream / ""), which every decoder already handles.
     */
    public static RequestOptions withFileOptions(RequestOptions options,
                                                 @Nullable String mimeType,
                                                 @Nullable String filePath) {
        if (mimeType != null) {
            options = options.set(GlideRequestOptions.MIMETYPE, mimeType);
        }
        if (filePath != null) {
            options = options.set(GlideRequestOptions.FILEPATH, filePath);
        }
        return options;
    }

    // ── DownloadEntity thumbnail fallback ────────────────────────────────────────

    /**
     * Sets the generated mime-type thumbnail directly on the view, without going
     * through Glide. Used during PROGRESS / QUEUED / ERROR states where there is
     * no real thumbnail to load — the drawable is generated synchronously, so
     * routing it through Glide would cause flicker on each rebind (every progress
     * tick) as Glide treats the freshly-generated BitmapDrawable as a new model
     * and re-runs its placeholder → resource transition.
     *
     * Cancels any in-flight Glide request on the view first, otherwise a late
     * completion from a previous bind could paint over the fallback.
     */
    public static void loadFallback(DownloadEntity entity,
                                    AppCompatImageView image) {
        clearSafe(image);
        image.setTag(R.id.glide_thumb_frame, null);
        image.setImageDrawable(generateThumbnail(entity.getFileMimeType(), image));
    }

    // ── DownloadEntity thumbnail ────────────────────────────────────────

    public static void load(DownloadEntity entity, RequestOptions requestOptions,
                            AppCompatImageView image) {

        String mimeType = entity.getFileMimeType();
        long interval = effectiveThumbnailFrame(entity);
        // The frame this view held (set again below only by the video/audio
        // frame branch): any other branch leaves it cleared.
        ThumbFrame previous = image.getTag(R.id.glide_thumb_frame) instanceof ThumbFrame f ? f : null;
        image.setTag(R.id.glide_thumb_frame, null);

        RequestOptions options = frameOptions(requestOptions, interval, mimeType, entity.getFilePath());
        // While it decodes, the slot shows the card's own grey
        // (colorSurfaceContainerHigh, the skeleton rows' colour), not nothing:
        // an empty slot read as a missing or black thumbnail, worst in list
        // mode (no card behind). NOT the coral wash of
        // MimeTypeThumbnail.groundColor: that is the ground of a tile with NO
        // picture (audio, an unreadable frame), so a tile still loading read
        // as "no thumbnail" and changed colour twice (skeleton grey → coral →
        // picture); now it goes grey → picture.
        // (A drawable EQUAL by colour: Glide compares placeholders when it
        // decides whether a rebind is the same request — a plain ColorDrawable
        // is equal only to itself, so every rebind restarted the load.)
        // (The three-argument form cannot throw: an unresolved attribute
        // gives the old empty slot, never a crash in bind.)
        options = options.placeholder(new GroundDrawable(com.google.android.material.color.MaterialColors.getColor(
                image.getContext(), com.google.android.material.R.attr.colorSurfaceContainerHigh,
                android.graphics.Color.TRANSPARENT)));

        if (FileUriHelper.isGIF(mimeType) || FileUriHelper.isWEP(mimeType) || FileUriHelper.isSVG(mimeType)) {
            Glide.with(image).load(RestoredFileAccess.openableUri(App.getAppContext(), entity.getFilePath()))
                    .listener(fallbackListener(mimeType, image))
                    .apply(options)
                    .into(image);

        } else if (FileUriHelper.isImage(mimeType) || FileUriHelper.isPdf(mimeType)) {
            Glide.with(image).load(entity)
                    .listener(fallbackListener(mimeType, image))
                    .apply(options)
                    .into(image);

        } else if (FileUriHelper.isVideo(mimeType) || FileUriHelper.isAudio(mimeType)) {
            // Audio joins the video branch: AudioArtDecoder reads the
            // embedded cover art (ID3 APIC, M4A covr, FLAC PICTURE) through
            // MediaMetadataRetriever. Files with no embedded art fail decode
            // and the fallbackListener renders the generic mime icon.
            //
            // Short-circuit raw audio formats with no possible embedded
            // art (raw ADTS, MIDI) — avoids paying for a guaranteed-
            // failing decode just to land on the same mime icon.
            if (FileUriHelper.isAudio(mimeType)
                    && !FileUriHelper.canHaveEmbeddedArt(mimeType)) {
                clearSafe(image);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                return;
            }
            // Persistent negative cache: the entity remembers when every
            // decoder in the Glide chain has already failed for this
            // file. Skip the whole MediaMetadataRetriever round and
            // render the mime icon directly.
            // Without this, every paging scroll past an audio-without-
            // cover-art row spends ~50-200ms on a guaranteed-failing
            // pipeline plus the GC pressure from churn.
            if (entity.isFileThumbnailUnavailable()) {
                clearSafe(image);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                return;
            }
            // Failed once this session: the glyph until its check decides
            // (decoding again could crash the media service again).
            if (ThumbnailStrikes.SHARED.isStruck(entity.getId())) {
                clearSafe(image);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                return;
            }
            int urlHash = urlSignatureHash(entity);
            image.setTag(R.id.glide_thumb_frame, new ThumbFrame(entity.getId(), urlHash, interval));
            RequestBuilder<Drawable> request = Glide.with(image).load(entity)
                    .signature(new ObjectKey(interval + urlHash))
                    .listener(negativeCachingFallbackListener(entity, mimeType, image))
                    .apply(options);
            if (previous != null && previous.isOtherFrameOf(entity.getId(), urlHash, interval)) {
                // The same file at another frame (Regenerate): the frame on
                // screen stays until the new one decodes — read from the
                // caches only (memory, synchronously, the usual case; else
                // the disk cache), never decoded again; a thumbnail request,
                // so Glide owns its bitmap. A miss costs nothing and the slot
                // shows the grey. Without it the tile flashed old → grey → new.
                request = request.thumbnail(Glide.with(image).load(entity)
                        .signature(new ObjectKey(previous.interval() + urlHash))
                        .apply(withViewScale(frameOptions(requestOptions, previous.interval(), mimeType,
                                entity.getFilePath()), image))
                        .onlyRetrieveFromCache(true));
            }
            request.into(image);

        } else if (FileUriHelper.isApk(mimeType)) {
            Glide.with(image).load(RestoredFileAccess.openableUri(App.getAppContext(), entity.getFilePath()))
                    .signature(new ObjectKey(entity.getId()))
                    .listener(fallbackListener(mimeType, image))
                    .apply(options)
                    .into(image);

        } else {
            image.setImageDrawable(generateThumbnail(mimeType, image));
        }
    }

    /**
     * Null-safe source for the video/audio thumbnail signature. A FINISHED row
     * can carry a NULL {@code file_url} — a mirror-restored/imported row whose
     * snapshot predates the column, or any insert that never had a source URL —
     * and {@code getFileUrl().hashCode()} on one crashed the Downloads list
     * mid-layout (shipped 1.1.91 NPE, bindFinished → load()). Falls back to the
     * row id: stable per file, unique where the url is absent. Shared by
     * {@link #load} and {@link #preloadDownload} because their request keys must
     * stay IDENTICAL for the scroll preload to actually serve the bind.
     */
    private static int urlSignatureHash(DownloadEntity entity) {
        String url = entity.getFileUrl();
        if (url != null) {
            return url.hashCode();
        }
        return entity.getId();
    }

    /**
     * Whether {@link #load(DownloadEntity, RequestOptions, AppCompatImageView)}
     * will paint the generated {@link MimeTypeThumbnail} FALLBACK tile
     * for this entity RIGHT NOW (as opposed to a real image / video frame /
     * cover art / apk icon). This is the single synchronous source of truth for
     * "is this thumbnail slot a flat generated ground or a photo" — it mirrors
     * {@code load()}'s branch logic exactly and MUST be kept in lockstep with it.
     *
     * <p>Load-bearing subtlety: audio is NOT always a fallback. An audio file
     * with embedded cover art (ID3 APIC / M4A covr / FLAC PICTURE …) decodes to
     * a real picture, so a mime-only "audio ⇒ pastel" guess is wrong. Only audio
     * that CANNOT hold art ({@code !canHaveEmbeddedArt} — raw ADTS / MIDI), or an
     * audio/video whose decoders have already been exhausted (the persistent
     * {@code isFileThumbnailUnavailable} negative cache), is known-pastel here;
     * an as-yet-undecoded art-capable audio/video returns {@code false} (assume a
     * real tile — the safe default) until the negative cache confirms otherwise.
     * So a cover-art audio keeps the photo treatment and an art-less one converges
     * to the card treatment once its decode fails, matching what actually renders.
     */
    public static boolean rendersMimeFallback(@NonNull DownloadEntity entity) {
        String mimeType = entity.getFileMimeType();
        if (FileUriHelper.isGIF(mimeType) || FileUriHelper.isWEP(mimeType)
                || FileUriHelper.isSVG(mimeType)) {
            return false;
        }
        if (FileUriHelper.isImage(mimeType) || FileUriHelper.isPdf(mimeType)) {
            return false;
        }
        if (FileUriHelper.isVideo(mimeType) || FileUriHelper.isAudio(mimeType)) {
            if (FileUriHelper.isAudio(mimeType)
                    && !FileUriHelper.canHaveEmbeddedArt(mimeType)) {
                return true;
            }
            return isThumbnailUnreadable(entity);
        }
        if (FileUriHelper.isApk(mimeType)) {
            return false;
        }
        // else branch of load(): doc / subtitle / archive / unknown → mime tile.
        return true;
    }


    /**
     * Mirror of {@link #load(DownloadEntity, RequestOptions, AppCompatImageView)}'s
     * Glide setup but without an ImageView target — for warming Glide's
     * memory cache via RecyclerViewPreloader. Returns {@code null} when
     * the load path renders a static drawable instead of a thumbnail
     * (nothing to preload).
     *
     * Cache key + signature must match the load path exactly so the
     * subsequent bind hits the warmed bitmap. Listener is omitted —
     * preloads have no ImageView to apply a fallback drawable to.
     */
    @Nullable
    public static RequestBuilder<?> preloadDownload(@NonNull RequestManager glide,
                                                    @NonNull DownloadEntity entity,
                                                    @NonNull RequestOptions requestOptions) {

        String mimeType = entity.getFileMimeType();
        long interval = effectiveThumbnailFrame(entity);

        RequestOptions options = frameOptions(requestOptions, interval, mimeType, entity.getFilePath());

        if (FileUriHelper.isGIF(mimeType) || FileUriHelper.isWEP(mimeType) || FileUriHelper.isSVG(mimeType)) {
            return glide.load(RestoredFileAccess.openableUri(App.getAppContext(), entity.getFilePath())).apply(options);
        }

        if (FileUriHelper.isImage(mimeType) || FileUriHelper.isPdf(mimeType)) {
            return glide.load(entity).apply(options);
        }

        if (FileUriHelper.isVideo(mimeType) || FileUriHelper.isAudio(mimeType)) {
            // Mirror the load() audio+video branch — the embedded cover
            // art for audio files that have one, the generic icon
            // otherwise. Raw audio
            // with no possible art bypasses Glide entirely in load(),
            // so nothing to preload either.
            if (FileUriHelper.isAudio(mimeType)
                    && !FileUriHelper.canHaveEmbeddedArt(mimeType)) {
                return null;
            }
            // Same negative-cache gate as load() — no point preloading
            // a chain we know will fail.
            if (isThumbnailUnreadable(entity)) {
                return null;
            }
            return videoAudioRequest(glide, entity, requestOptions);
        }

        if (FileUriHelper.isApk(mimeType)) {
            return glide.load(RestoredFileAccess.openableUri(App.getAppContext(), entity.getFilePath()))
                    .signature(new ObjectKey(entity.getId()))
                    .apply(options);
        }

        return null;
    }


    /**
     * Whether this download's file is not to be opened for a picture: marked
     * as having none, or failed once this session and not yet checked. Other
     * readers of the file (the player's poster and size probe, the backup
     * preview) ask this too: a file that crashes the phone's media service
     * crashes it on every open.
     */
    public static boolean isThumbnailUnreadable(@NonNull DownloadEntity entity) {
        return entity.isFileThumbnailUnavailable()
                || ThumbnailStrikes.SHARED.isStruck(entity.getId());
    }

    /** The audio/video thumbnail request with the list's keys, for the
     *  preloader and the strike check. */
    private static RequestBuilder<?> videoAudioRequest(@NonNull RequestManager glide,
                                                       @NonNull DownloadEntity entity,
                                                       @NonNull RequestOptions requestOptions) {
        long interval = effectiveThumbnailFrame(entity);
        return glide.load(entity)
                .signature(new ObjectKey(interval + urlSignatureHash(entity)))
                .apply(frameOptions(requestOptions, interval, entity.getFileMimeType(),
                        entity.getFilePath()));
    }

    /** Bound on {@link #downloadThumbSync}'s blocking wait — a wedged
     *  MediaMetadataRetriever decode must not pin the caller's executor
     *  lane forever; the finally-clear cancels the load on timeout. */
    private static final long SYNC_THUMB_TIMEOUT_SECONDS = 20;

    /**
     * Synchronously decodes the SAME thumbnail the Downloads list renders for
     * this entity, through the SAME Glide pipeline and cache keys as
     * {@link #load(DownloadEntity, RequestOptions, AppCompatImageView)} — the
     * request is built by {@link #preloadDownload} with the adapter's bare
     * {@code RequestOptions}, so signature + options + override match the list
     * byte-for-byte. A file ever shown in Downloads is therefore served straight
     * from Glide's memory/disk cache instead of re-extracting a video frame, and
     * a cold miss populates that cache FOR the list. Background threads only
     * ({@code FutureTarget.get()} blocks).
     *
     * <p>The returned bitmap is scaled/copied to at most {@code maxDim} longest
     * side and is OWNED by the caller. The copy is mandatory, not an
     * optimisation: the Glide resource is released back to the bitmap pool in
     * the finally-clear, and a pooled bitmap's pixels can be reused under
     * anyone still holding it.
     *
     * <p>Null when the load path yields no bitmap — a mime with no thumbnail, a
     * negative-cached entity ({@code preloadDownload} returns null), a decode
     * failure, or a non-bitmap drawable (GIF/SVG); callers fall back to their
     * own decoder / the mime glyph.
     */
    @Nullable
    public static Bitmap downloadThumbSync(@NonNull Context context,
                                           @NonNull DownloadEntity entity,
                                           int maxDim) {
        RequestManager glide = Glide.with(context.getApplicationContext());
        FutureTarget<?> future = null;
        try {
            RequestBuilder<?> builder = preloadDownload(glide, entity, new RequestOptions());
            if (builder == null) {
                return null;
            }
            future = builder.submit();
            Object resource = future.get(SYNC_THUMB_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!(resource instanceof BitmapDrawable)) {
                return null;
            }
            Bitmap pooled = ((BitmapDrawable) resource).getBitmap();
            if (pooled == null || pooled.isRecycled()) {
                return null;
            }
            return copyScaled(pooled, maxDim);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (future != null) {
                // Releases the resource back to Glide (pool + cache). Documented
                // as safe from background threads for a FutureTarget.
                glide.clear(future);
            }
        }
    }

    /** A pool-detached copy of {@code src}, downscaled so its longest side is at
     *  most {@code maxDim} (createScaledBitmap/copy both allocate fresh pixels). */
    private static Bitmap copyScaled(@NonNull Bitmap src, int maxDim) {
        int longest = Math.max(src.getWidth(), src.getHeight());
        if (longest > maxDim) {
            float ratio = (float) maxDim / longest;
            int nw = Math.max(1, Math.round(src.getWidth() * ratio));
            int nh = Math.max(1, Math.round(src.getHeight() * ratio));
            return Bitmap.createScaledBitmap(src, nw, nh, true);
        }
        Bitmap.Config config = src.getConfig() != null ? src.getConfig() : Bitmap.Config.ARGB_8888;
        return src.copy(config, false);
    }

    public static int downloadThumbWidth() {
        return THUMB_WIDTH;
    }

    public static int downloadThumbHeight() {
        return THUMB_HEIGHT;
    }

    // ── BrowserDownloadEntity thumbnail ─────────────────────────────────

    public static void load(BrowserDownloadEntity entity, RequestOptions requestOptions,
                            AppCompatImageView image) {
        load(entity, requestOptions, image, null);
    }

    /**
     * As {@link #load(BrowserDownloadEntity, RequestOptions, AppCompatImageView)},
     * reporting through {@code callback} whether the slot shows the mime
     * placeholder — see {@link FallbackCallback}. Every path that paints the
     * glyph directly reports {@code true} synchronously; the Glide paths report
     * from their listener.
     */
    public static void load(BrowserDownloadEntity entity, RequestOptions requestOptions,
                            AppCompatImageView image, @Nullable FallbackCallback callback) {

        String mimeType = entity.getMimeType();
        ObjectKey signature = new ObjectKey(entity.getUid());

        // A capture with no URL at all has nothing fetchable — render the mime
        // tile instead of handing Glide a null/empty model (GlideUrl's ctor
        // THROWS on one, and the source.startsWith model selection below NPEs).
        // Same defect class as the DownloadEntity null-file_url signature crash
        // (see urlSignatureHash); guarded here for the same reason even though a
        // capture normally always carries its URL.
        if (TextUtils.isEmpty(entity.getFileUrl())
                && TextUtils.isEmpty(entity.getFileThumbnail())) {
            logThumbnailGlyph("no url", entity);
            clearSafe(image);
            image.setImageDrawable(generateThumbnail(mimeType, image));
            reportFallback(callback);
            return;
        }

        if (FileUriHelper.isGIF(mimeType) || FileUriHelper.isSVG(mimeType) || FileUriHelper.isWEP(mimeType)) {
            // buildGlideUrl reads the file URL specifically (not the thumbnail),
            // so this branch needs the URL itself to be present.
            if (TextUtils.isEmpty(entity.getFileUrl())) {
                logThumbnailGlyph("no file url", entity);
                clearSafe(image);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                reportFallback(callback);
                return;
            }
            GlideUrl url = buildGlideUrl(entity);
            RequestBuilder<?> builder = inMemoryIfPrivate(entity, Glide.with(image).load(url))
                    .signature(signature)
                    .listener(fallbackListener(mimeType, image, callback));
            if (FileUriHelper.isSVG(mimeType)) {
                builder.apply(requestOptions).fitCenter().into(image);
            } else {
                builder.into(image);
            }

        } else if (FileUriHelper.isVideo(mimeType) || FileUriHelper.isImage(mimeType)
                || FileUriHelper.isAudio(mimeType)) {
            String thumbnail = entity.getFileThumbnail();
            boolean hasThumbnail = !TextUtils.isEmpty(thumbnail);
            // A video or audio capture the page gave no picture is its type's
            // glyph here. The callback then has one frame of the file read
            // (GeckoInspectTask.onTileBare); Glide never opens the stream
            // itself, which took more requests for every tile.
            if (!hasThumbnail && !FileUriHelper.isImage(mimeType)) {
                logThumbnailGlyph("no poster", entity);
                clearSafe(image);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                reportFallback(callback);
                return;
            }
            // A Mega capture's URL is a synthetic, un-fetchable handle and the
            // media bytes are AES-CTR ciphertext, so there's no frame to decode
            // from it. When the capture couldn't attach Mega's stored thumbnail
            // (a data: URI), render the mime tile directly rather than firing a
            // doomed network fetch that just errors and falls back anyway.
            if (!hasThumbnail && entity.getType() == UrlType.MEGA.getValue()) {
                logThumbnailGlyph("mega handle", entity);
                clearSafe(image);
                image.setImageDrawable(generateThumbnail(mimeType, image));
                reportFallback(callback);
                return;
            }
            if (hasThumbnail && CaptureFrameStore.isKey(thumbnail)) {
                // A frame of the stream, decoded at capture time (the page
                // gave no poster): in memory only, never in Glide's disk cache.
                byte[] jpeg = CaptureFrameStore.get(thumbnail);
                if (jpeg == null) {
                    logThumbnailGlyph("capture frame gone", entity);
                    clearSafe(image);
                    image.setImageDrawable(generateThumbnail(mimeType, image));
                    reportFallback(callback);
                    return;
                }
                Glide.with(image).load(jpeg)
                        .override(THUMB_WIDTH, THUMB_HEIGHT)
                        .signature(new ObjectKey(thumbnail))
                        .diskCacheStrategy(DiskCacheStrategy.NONE)
                        .listener(fallbackListener(mimeType, image, callback))
                        .apply(requestOptions).centerCrop()
                        .into(image);
                return;
            }
            String source = hasThumbnail ? thumbnail : entity.getFileUrl();
            // Model selection:
            // - data: URI (Mega's stored thumbnail JPEG) must load via the
            //   String model so Glide's DataUrlLoader decodes it.
            // - A remote image fetch — a parser-supplied thumbnail URL, or an
            //   image capture's own URL — goes through GlideUrl so the
            //   capture's headers + a backfilled Referer ride along
            //   (buildGlideUrl): a hotlink-protecting CDN 403s a bare Uri
            //   fetch.
            boolean plainImageFetch = source.startsWith("http");
            RequestBuilder<Drawable> request;
            RequestListener<Drawable> listener;
            if (source.startsWith("data:")) {
                request = Glide.with(image).load(source);
                listener = fallbackListener(mimeType, image, callback);
            } else if (plainImageFetch) {
                if (posterRefused(source)) {
                    // Refused moments ago (sRefusedPosters): don't ask again.
                    logPosterSkipped(source);
                    clearSafe(image);
                    image.setImageDrawable(generateThumbnail(mimeType, image));
                    reportFallback(callback);
                    return;
                }
                request = Glide.with(image).load(buildGlideUrl(entity, source));
                listener = fallbackListener(mimeType, image, callback, "thumbnail", source);
            } else {
                request = Glide.with(image).load(Uri.parse(source));
                listener = fallbackListener(mimeType, image, callback);
            }
            // Optional: an animated WebP or AVIF poster (Giphy's videos) is an
            // AnimatedImageDrawable, and a required crop fails the whole load.
            request = request.override(THUMB_WIDTH, THUMB_HEIGHT)
                    .signature(signature)
                    .listener(listener)
                    .apply(requestOptions).optionalCenterCrop();
            inMemoryIfPrivate(entity, request).into(image);

        } else {
            logThumbnailGlyph("mime is not video, image or audio", entity);
            image.setImageDrawable(generateThumbnail(mimeType, image));
            reportFallback(callback);
        }
    }

    private static void reportFallback(@Nullable FallbackCallback callback) {
        if (callback != null) {
            callback.onFallback(true);
        }
    }


    /**
     * Mirror of {@link #load(BrowserDownloadEntity, RequestOptions, AppCompatImageView)}'s
     * Glide setup but without an ImageView target — for warming Glide's
     * memory cache via RecyclerViewPreloader. Returns {@code null} for
     * mime types that don't have a thumbnail (the load path renders a
     * static drawable for those, nothing to preload).
     *
     * Cache key + signature must match the load path exactly so the
     * subsequent bind hits the warmed bitmap. Listener is omitted —
     * preloads have no ImageView to apply a fallback drawable to.
     */
    @Nullable
    public static RequestBuilder<?> preloadBrowser(@NonNull RequestManager glide,
                                                   @NonNull BrowserDownloadEntity entity,
                                                   @NonNull RequestOptions requestOptions) {

        String mimeType = entity.getMimeType();
        ObjectKey signature = new ObjectKey(entity.getUid());

        // Mirror load()'s no-URL guard — a null/empty model would throw in
        // GlideUrl's ctor / NPE in the source model selection, and load()
        // renders the static mime tile for these, so there is nothing to
        // preload either.
        if (TextUtils.isEmpty(entity.getFileUrl())
                && TextUtils.isEmpty(entity.getFileThumbnail())) {
            return null;
        }

        if (FileUriHelper.isGIF(mimeType) || FileUriHelper.isSVG(mimeType) || FileUriHelper.isWEP(mimeType)) {
            if (TextUtils.isEmpty(entity.getFileUrl())) {
                return null;
            }
            GlideUrl url = buildGlideUrl(entity);
            RequestBuilder<?> builder = inMemoryIfPrivate(entity, glide.load(url)).signature(signature);
            if (FileUriHelper.isSVG(mimeType)) {
                return builder.apply(requestOptions).fitCenter();
            }
            return builder;
        }

        if (FileUriHelper.isVideo(mimeType) || FileUriHelper.isImage(mimeType)
                || FileUriHelper.isAudio(mimeType)) {
            // Mirror the load() branch: a video or audio capture with no
            // poster is a glyph there, so there is nothing to preload.
            String thumbnail = entity.getFileThumbnail();
            boolean hasThumbnail = !TextUtils.isEmpty(thumbnail);
            if (!hasThumbnail && !FileUriHelper.isImage(mimeType)) {
                return null;
            }
            // Mega capture with no stored thumbnail renders a static mime tile in
            // load() — nothing to preload (mirror the load() short-circuit).
            if (!hasThumbnail && entity.getType() == UrlType.MEGA.getValue()) {
                return null;
            }
            if (hasThumbnail && CaptureFrameStore.isKey(thumbnail)) {
                // In memory already: nothing to fetch ahead.
                return null;
            }
            String source = hasThumbnail ? thumbnail : entity.getFileUrl();
            // Mirror load()'s model selection (data: / headered GlideUrl for
            // remote image fetches / Uri otherwise) so the preload's cache key
            // matches the bind exactly.
            boolean plainImageFetch = source.startsWith("http");
            RequestBuilder<?> request;
            if (source.startsWith("data:")) {
                request = glide.load(source);
            } else if (plainImageFetch) {
                request = glide.load(buildGlideUrl(entity, source));
            } else {
                request = glide.load(Uri.parse(source));
            }
            return inMemoryIfPrivate(entity, request
                    .override(THUMB_WIDTH, THUMB_HEIGHT)
                    .signature(signature)
                    .apply(requestOptions).optionalCenterCrop());
        }

        return null;
    }


    public static int browserThumbWidth() {
        return THUMB_WIDTH;
    }

    public static int browserThumbHeight() {
        return THUMB_HEIGHT;
    }

    /**
     * A private tab's picture is not written to Glide's disk cache: nothing of
     * the tab is to be left when it closes. Glide's memory cache is bounded, so
     * the cost is a fetch after an eviction. Called last, after a caller's
     * options.
     */
    private static <T> RequestBuilder<T> inMemoryIfPrivate(@NonNull BrowserDownloadEntity entity,
                                                           @NonNull RequestBuilder<T> request) {
        return entity.isIncognito() ? request.diskCacheStrategy(DiskCacheStrategy.NONE) : request;
    }

    private static GlideUrl buildGlideUrl(@NonNull BrowserDownloadEntity entity) {
        return buildGlideUrl(entity, entity.getFileUrl());
    }

    /**
     * GlideUrl for an http(s) source fetched as a plain image stream, carrying
     * the capture's cached request headers. A missing {@code Referer} is
     * backfilled from the capture's page origin (origin-only, trailing slash —
     * what a browser sends cross-origin): hotlink-protecting image CDNs 403
     * a bare fetch, the same check the page render and the save-image
     * download already reproduce. The backfill matters for parser-supplied
     * thumbnail URLs
     * (never seen on the wire, so no cached headers) and captures made before
     * headers were cached.
     */
    private static GlideUrl buildGlideUrl(@NonNull BrowserDownloadEntity entity,
                                          @NonNull String source) {
        Map<String, String> headers = Utils.stringToMap(entity.getFileHeaders());
        LazyHeaders.Builder builder = new LazyHeaders.Builder();
        boolean hasReferer = false;
        // The stored headers are the MEDIA's. A Cookie or Authorization among
        // them was read for the media host (a parser's session cookie: Google
        // Drive's is the whole Google account), so a thumbnail on any other
        // host (Drive's is on lh3.googleusercontent.com) is fetched without it.
        boolean credentialsAllowed = CredentialHeaders.sameHost(source, entity.getFileUrl());
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (!credentialsAllowed && CredentialHeaders.isCredential(entry.getKey())
                    || SafeHeaders.isPartial(entry.getKey())) {
                continue;
            }
            builder.addHeader(entry.getKey(), entry.getValue());
            if (BrowserHeaders.REFERER.equalsIgnoreCase(entry.getKey())) {
                hasReferer = true;
            }
        }
        if (!hasReferer) {
            String referer = BrowserHeaders.originWithSlash(entity.getFileOrigin());
            if (referer != null) {
                builder.addHeader(BrowserHeaders.REFERER, referer);
            }
        }
        return new GlideUrl(source, builder.build());
    }
}