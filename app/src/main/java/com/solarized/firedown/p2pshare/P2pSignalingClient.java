package com.solarized.firedown.p2pshare;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * The mailbox at api.firedown.app/v1/p2p: the sender leaves its offer there
 * (what a short link points at) and waits for the receiver's answer. About a
 * kilobyte each, kept in memory for 15 minutes; the file never goes there.
 *
 * <p>Results arrive on OkHttp's threads. One instance per share;
 * {@link #cancel()} stops the wait.
 */
final class P2pSignalingClient {

    private static final String TAG = "P2pSignaling";

    private static final MediaType TEXT = MediaType.parse("text/plain; charset=utf-8");
    /** The server keeps an offer this long ({@code offerTTL} in firedown-api),
     *  so an answer can come until then. */
    private static final long POLL_DEADLINE_MS = 15 * 60 * 1000;
    /** Backoff after a transient poll failure before retrying. */
    private static final long POLL_RETRY_MS = 1_500;
    private static final long POLL_RETRY_MAX_MS = 15_000;
    private static final int FETCH_TRIES = 3;

    private final OkHttpClient mClient;
    private volatile boolean mStopped;
    private volatile Call mActiveCall;

    P2pSignalingClient(@NonNull OkHttpClient base) {
        // The answer long-poll parks ~25 s server-side; give reads headroom.
        mClient = base.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(35, TimeUnit.SECONDS)
                .callTimeout(40, TimeUnit.SECONDS)
                .build();
    }

    /** A fresh 128-bit rendezvous id (base64url), minted by the sender. */
    @NonNull
    static String mintId() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(22);
        for (byte b : bytes) {
            sb.append(B64URL.charAt((b >> 2) & 0x3f)); // 6 bits/char is fine for an id;
            sb.append(B64URL.charAt(b & 0x0f));         // 12 chars, url-safe, plenty unique
        }
        return sb.toString();
    }

    private static final String B64URL =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    interface Result {
        /** {@code value} is the body on success, or null on failure. */
        void done(@Nullable String value);
    }

    /** Sender: PUT the offer under {@code id}. */
    void uploadOffer(@NonNull String base, @NonNull String id, @NonNull String offer,
                     @NonNull Result cb) {
        post(base + "/o/" + id, offer, cb);
    }

    /**
     * Receiver: fetch the offer for {@code id}: "" when the mailbox has none
     * (any more), null when it could not be asked, after {@link #FETCH_TRIES}.
     */
    void fetchOffer(@NonNull String base, @NonNull String id, @NonNull Result cb) {
        fetchOffer(new Request.Builder().url(base + "/o/" + id).get().build(), 1, cb);
    }

    private void fetchOffer(Request request, int attempt, Result cb) {
        enqueue(request, body -> {
            if (body != null || attempt >= FETCH_TRIES || mStopped) {
                cb.done(body);
                return;
            }
            try {
                Thread.sleep(POLL_RETRY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cb.done(null);
                return;
            }
            fetchOffer(request, attempt + 1, cb);
        }, false);
    }

    /**
     * Sender: long-poll for the answer under {@code id} until it arrives, the
     * deadline passes, or {@link #cancel()} is called. {@code cb} fires exactly
     * once — with the answer, or null if it never came.
     */
    void pollAnswer(@NonNull String base, @NonNull String id, @NonNull Result cb) {
        pollAnswerUntil(base, id, System.currentTimeMillis() + POLL_DEADLINE_MS, 0, cb);
    }

    private void pollAnswerUntil(String base, String id, long deadline, int failures,
                                 Result cb) {
        if (mStopped || System.currentTimeMillis() >= deadline) {
            cb.done(null);
            return;
        }
        Request request = new Request.Builder().url(base + "/a/" + id + "?wait=1").get().build();
        Call call = mClient.newCall(request);
        mActiveCall = call;
        call.enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call c, @NonNull IOException e) {
                if (mStopped) { cb.done(null); return; }
                retry(base, id, deadline, failures, cb);
            }

            @Override
            public void onResponse(@NonNull Call c, @NonNull Response response) {
                try (Response r = response) {
                    int code = r.code();
                    String body = code == 200 && r.body() != null ? r.body().string().trim() : "";
                    if (!body.isEmpty()) {
                        cb.done(body);
                    } else if (code == 204) {
                        // The long poll ended with no answer yet.
                        pollAnswerUntil(base, id, deadline, 0, cb);
                    } else {
                        // A busy server, a deploy, a proxy in between: the
                        // answer can still come, and this is often its only
                        // way back.
                        retry(base, id, deadline, failures, cb);
                    }
                } catch (IOException e) {
                    if (mStopped) { cb.done(null); } else { retry(base, id, deadline, failures, cb); }
                }
            }
        });
    }

    private void retry(String base, String id, long deadline, int failures, Result cb) {
        try {
            Thread.sleep(Math.min(POLL_RETRY_MAX_MS, POLL_RETRY_MS << Math.min(failures, 4)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cb.done(null);
            return;
        }
        pollAnswerUntil(base, id, deadline, failures + 1, cb);
    }

    private void post(String url, String body, Result cb) {
        Request request = new Request.Builder()
                .url(url)
                .post(RequestBody.create(body, TEXT))
                .build();
        enqueue(request, cb, true);
    }

    private void enqueue(Request request, Result cb, boolean statusOnly) {
        mClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call c, @NonNull IOException e) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "call failed: " + e.getMessage());
                }
                cb.done(null);
            }

            @Override
            public void onResponse(@NonNull Call c, @NonNull Response response) {
                try (Response r = response) {
                    if (statusOnly) {
                        cb.done(r.isSuccessful() ? "ok" : null);
                    } else if (r.isSuccessful()) {
                        cb.done(r.body() != null ? r.body().string().trim() : "");
                    } else {
                        // 4xx: no such id. Anything else may pass.
                        cb.done(r.code() / 100 == 4 && r.code() != 429 ? "" : null);
                    }
                } catch (IOException e) {
                    cb.done(null);
                }
            }
        });
    }

    /** Stop the long-poll and any in-flight call. Idempotent. */
    void cancel() {
        mStopped = true;
        Call call = mActiveCall;
        if (call != null) {
            call.cancel();
        }
    }
}
