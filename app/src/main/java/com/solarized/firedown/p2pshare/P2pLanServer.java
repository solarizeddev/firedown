package com.solarized.firedown.p2pshare;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The one thing Firedown ever listens for on a LAN interface, and only while
 * it is sending: a token-gated {@code POST /answer} of a ~1–2 KB code. The
 * offer names this address, so a receiver on the same network answers without
 * any server in between. A body of {@code declined} is the receiver saying no.
 * File bytes never come this way.
 *
 * <p>{@link Handler} decides at once: true = 204, false = 409 (an answer was
 * taken already). It is called from several workers ({@link #MAX_CONCURRENT}).
 *
 * <p><b>Every connection has an overall deadline</b> ({@link #CONNECTION_DEADLINE_MS})
 * on top of the per-read timeout: the head is read a byte at a time, and a
 * client trickling bytes would otherwise hold a worker for hours. Connections
 * beyond the pool are closed at once.
 *
 * <p>Prefers a wlan* site-local IPv4, so an active VPN's address, which the
 * other phone cannot reach, is not the one offered.
 */
public class P2pLanServer {

    private static final String TAG = "P2pLanServer";

    /** A signaling code is ~1-2 KB; anything bigger is a protocol violation. */
    private static final int MAX_BODY = 16 * 1024;

    /** The receiver's decline, POSTed to the sender's {@code /answer}. */
    public static final String DECLINED_BODY = "declined";

    /** Whole-connection budget: head + a 16 KB body from a phone on the LAN. */
    static final long CONNECTION_DEADLINE_MS = 10_000;

    /** Connections handled at once; more are closed (a phone or two is the real load). */
    static final int MAX_CONCURRENT = 4;

    public interface Handler {
        /** An {@code FDR1.} answer, or {@link #DECLINED_BODY}. */
        boolean onAnswer(@NonNull String body);
    }

    private final Handler mHandler;
    private final String mToken;

    private final byte[] mTokenBytes;

    private volatile ServerSocket mServerSocket;
    private volatile boolean mRunning;
    private ThreadPoolExecutor mWorkers;
    private String mBaseUrl;
    // The harness shortens it to test the deadline in milliseconds.
    long mDeadlineMs = CONNECTION_DEADLINE_MS;

    public P2pLanServer(@NonNull Handler handler) {
        mHandler = handler;
        byte[] tokenBytes = new byte[16];
        new SecureRandom().nextBytes(tokenBytes);
        StringBuilder token = new StringBuilder(tokenBytes.length * 2);
        for (byte b : tokenBytes) {
            token.append(String.format(Locale.US, "%02x", b));
        }
        mToken = token.toString();
        mTokenBytes = mToken.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Bind to the device's LAN address. Returns false (and stays inert) when
     * there is no usable site-local IPv4; the offer then names no address.
     */
    public boolean start() {
        return start(findLanAddress());
    }

    /**
     * Bind to {@code lanAddress} (the harness's door — it binds the loopback;
     * production goes through {@link #start()} and the LAN pick).
     */
    boolean start(@Nullable InetAddress lanAddress) {
        if (lanAddress == null) {
            return false;
        }
        try {
            mServerSocket = new ServerSocket(0, 4, lanAddress);
        } catch (IOException e) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "bind failed: " + e.getMessage());
            }
            return false;
        }
        mBaseUrl = "http://" + lanAddress.getHostAddress() + ":" + mServerSocket.getLocalPort();
        mWorkers = new ThreadPoolExecutor(0, MAX_CONCURRENT, 30, TimeUnit.SECONDS,
                new SynchronousQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "P2pLanWorker");
                    thread.setDaemon(true);
                    return thread;
                });
        mRunning = true;
        Thread acceptThread = new Thread(this::acceptLoop, "P2pLan");
        acceptThread.start();
        return true;
    }

    /** The sender's answer-return URL (embedded in the offer as {@code ans}). */
    @Nullable
    public String getAnswerUrl() {
        return mBaseUrl == null ? null : mBaseUrl + "/answer?t=" + mToken;
    }

    public void stop() {
        mRunning = false;
        ThreadPoolExecutor workers = mWorkers;
        if (workers != null) {
            workers.shutdownNow();
        }
        ServerSocket socket = mServerSocket;
        mServerSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                // Best-effort; the accept loop exits on the error.
            }
        }
    }

    private void acceptLoop() {
        while (mRunning) {
            Socket client;
            try {
                ServerSocket socket = mServerSocket;
                if (socket == null) {
                    return;
                }
                client = socket.accept();
            } catch (Exception e) {
                // Closed by stop(), or a teardown race — never crash the thread.
                return;
            }
            final Socket accepted = client;
            try {
                mWorkers.execute(() -> {
                    try {
                        handleConnection(accepted);
                    } catch (Exception e) {
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "lan connection: " + e.getMessage());
                        }
                    }
                });
            } catch (RejectedExecutionException e) {
                // Pool full (or stopping): drop it rather than queue behind
                // whatever is holding the workers.
                closeQuietly(accepted);
            }
        }
    }

    private void handleConnection(Socket client) throws IOException {
        try {
            long deadline = System.currentTimeMillis() + mDeadlineMs;
            InputStream in = new DeadlineInputStream(client, deadline);
            OutputStream out = client.getOutputStream();

            P2pHttp.RequestHead head = P2pHttp.readHead(in);
            if (head == null) {
                P2pHttp.sendStatus(out, 400, "Bad Request");
                return;
            }
            if (!tokenMatches(head.query.get("t"))) {
                P2pHttp.sendStatus(out, 403, "Forbidden");
                return;
            }
            if (!"POST".equals(head.method) || !"/answer".equals(head.path)) {
                P2pHttp.sendStatus(out, 404, "Not Found");
                return;
            }
            byte[] body = P2pHttp.readBody(in, P2pHttp.contentLength(head), MAX_BODY);
            if (body == null) {
                P2pHttp.sendStatus(out, 400, "Bad Request");
                return;
            }
            String text = new String(body, StandardCharsets.UTF_8).trim();
            if (mHandler.onAnswer(text)) {
                P2pHttp.sendStatus(out, 204, "No Content");
            } else {
                P2pHttp.sendStatus(out, 409, "Conflict");
            }
            out.flush();
        } finally {
            closeQuietly(client);
        }
    }

    /** Constant-time compare (the token travels in the offer, but still). */
    private boolean tokenMatches(@Nullable String presented) {
        if (presented == null) {
            return false;
        }
        return MessageDigest.isEqual(mTokenBytes, presented.getBytes(StandardCharsets.US_ASCII));
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // Best-effort.
        }
    }

    /**
     * Input stream with ONE deadline for the whole connection: before every
     * read the socket timeout is set to the time left, and a read past the
     * deadline fails. A per-read timeout alone resets on every byte.
     */
    static final class DeadlineInputStream extends FilterInputStream {
        private final Socket mSocket;
        private final long mDeadline;

        DeadlineInputStream(@NonNull Socket socket, long deadline) throws IOException {
            super(socket.getInputStream());
            mSocket = socket;
            mDeadline = deadline;
        }

        private void arm() throws IOException {
            long left = mDeadline - System.currentTimeMillis();
            if (left <= 0) {
                throw new SocketTimeoutException("connection deadline");
            }
            mSocket.setSoTimeout((int) Math.min(left, Integer.MAX_VALUE));
        }

        @Override
        public int read() throws IOException {
            arm();
            return super.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            arm();
            return super.read(buffer, offset, length);
        }
    }

    /**
     * The device's LAN IPv4. wlan* interfaces are preferred so an active VPN's
     * tun address (site-local too, but unreachable by the peer) isn't picked
     * when Wi-Fi is also up; otherwise the first up, non-loopback site-local
     * IPv4 wins. Null when the device has no LAN address at all.
     */
    @Nullable
    private static InetAddress findLanAddress() {
        try {
            List<NetworkInterface> interfaces =
                    Collections.list(NetworkInterface.getNetworkInterfaces());
            InetAddress fallback = null;
            for (NetworkInterface networkInterface : interfaces) {
                if (!networkInterface.isUp() || networkInterface.isLoopback()) {
                    continue;
                }
                for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                    boolean siteLocalV4 = address instanceof Inet4Address
                            && address.isSiteLocalAddress();
                    if (!siteLocalV4) {
                        continue;
                    }
                    String name = networkInterface.getName();
                    if (name != null && name.startsWith("wlan")) {
                        return address;
                    }
                    if (fallback == null) {
                        fallback = address;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }
}
