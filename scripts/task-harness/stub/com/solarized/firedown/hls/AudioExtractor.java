package com.solarized.firedown.hls;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.HashMap;
import java.util.Map;

/**
 * The harness's AudioExtractor: the real class's public API, with the
 * contract AudioEncodeTask relies on and nothing of Media3. Scripted by
 * {@link FakeExtractor#CFG}, recorded in {@link FakeExtractor#ALL}.
 * <ul>
 * <li>the constructor takes the channel and reads nothing (LocalBytes reads
 *     by position later); {@code onInit} runs inside it, before the task can
 *     store the object in its field;</li>
 * <li>{@link #open()} reads the whole source by position (so the harness can
 *     tell WHICH file was read), runs {@code onOpen}, then sees a stop as an
 *     {@link InterruptedIOException} (the real one checks while it reads up
 *     to the track's format), then refuses or answers the scripted Kind;</li>
 * <li>{@link #extract} writes the output in steps, calling the progress
 *     callback after each; a stop throws {@link InterruptedIOException} and
 *     deletes the output; a scripted failure before any sample deletes it
 *     and rethrows, one after a sample closes it and throws
 *     {@link CutShort} (the real one's rule); a Refused mid-file, or for a
 *     track with no samples, deletes;</li>
 * <li>{@link #stop()} only sets a flag (any thread); {@link #close()}
 *     closes.</li>
 * </ul>
 */
public final class AudioExtractor implements Closeable {

    /** The file the audio is written as (the real values). */
    public enum Kind {
        M4A("m4a", "audio/mp4"),
        OPUS("opus", "audio/ogg"),
        OGG("ogg", "audio/ogg"),
        MP3("mp3", "audio/mpeg"),
        FLAC("flac", "audio/flac");

        public final String extension;
        public final String mimeType;

        Kind(String extension, String mimeType) {
            this.extension = extension;
            this.mimeType = mimeType;
        }
    }

    public static final class Refused extends Exception {
        public static final int NO_AUDIO = 1;
        public static final int UNSUPPORTED = 2;

        public final int reason;

        Refused(int reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    /** As the real class: reading the source failed (not writing the output). */
    public static final class ReadException extends IOException {
        ReadException(String message) {
            super(message);
        }
    }

    public static final class CutShort extends IOException {
        CutShort(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    public interface Progress {
        void onProgress(long doneUs, long totalUs);
    }

    private final FileChannel channel;
    private final FakeExtractor.State state;
    private final FakeExtractor.Config cfg;
    private volatile boolean stopped;
    private Kind kind;
    private long samplesWritten;

    public AudioExtractor(FileChannel channel) throws IOException {
        cfg = FakeExtractor.CFG;
        Runnable hook = cfg.onInit;
        if (hook != null) hook.run();
        if (cfg.constructorFailure != null) throw new ReadException(cfg.constructorFailure);
        this.channel = channel;
        state = new FakeExtractor.State(Thread.currentThread().getName());
        FakeExtractor.ALL.add(state);
    }

    public Kind open() throws IOException, Refused {
        state.openCalls++;
        if (!channel.isOpen()) throw new IOException("channel closed");
        long size = channel.size();
        ByteBuffer b = ByteBuffer.allocate((int) Math.min(size, Integer.MAX_VALUE));
        long pos = 0;
        while (b.hasRemaining()) {
            int n = channel.read(b, pos);
            if (n < 0) break;
            pos += n;
        }
        state.inBytes = b.array();
        Runnable hook = cfg.onOpen;
        if (hook != null) hook.run();
        checkStopped();
        if (cfg.openFailure != null) throw new ReadException(cfg.openFailure);
        if (cfg.refuseAtOpen != 0) throw new Refused(cfg.refuseAtOpen, "scripted refusal");
        kind = cfg.kind;
        return kind;
    }

    public long durationUs() {
        return cfg.steps * 1000L;
    }

    public long samplesWritten() {
        return samplesWritten;
    }

    public void extract(File output, File scratchDir, Map<String, String> tags, Progress progress)
            throws IOException, Refused {
        if (kind == null) throw new IllegalStateException("not open");
        state.extractCalls++;
        state.extractThread = Thread.currentThread().getName();
        state.out = output.getAbsolutePath();
        state.scratch = scratchDir == null ? null : scratchDir.getAbsolutePath();
        state.tags = tags == null ? null : new HashMap<>(tags);
        boolean closed = false;
        FileOutputStream fos = new FileOutputStream(output);
        try {
            fos.write(new byte[]{'F', 'D', (byte) kind.extension.charAt(0)});
            if (cfg.emptyTrack) throw new Refused(Refused.NO_AUDIO, "the audio track holds no samples");
            int steps = cfg.steps;
            for (int i = 1; i <= steps; i++) {
                checkStopped();
                if (!sleepStep(cfg.stepMs)) checkStopped();
                if (i == cfg.refuseAtStep) throw new Refused(Refused.UNSUPPORTED, "scripted mid-file refusal");
                if (i == cfg.failAtStep) {
                    // A scripted write failure ("write ...") is the output's; any
                    // other is a read of the source, as in the real class.
                    IOException e = cfg.failMessage != null && cfg.failMessage.startsWith("write")
                            ? new IOException(cfg.failMessage) : new ReadException(cfg.failMessage);
                    if (!stopped && samplesWritten > 0 && e instanceof ReadException) {
                        fos.close();
                        closed = true;
                        state.cutShort = true;
                        throw new CutShort(e);
                    }
                    throw e;
                }
                fos.write(new byte[256]);
                samplesWritten++;
                state.stepsDone = i;
                if (progress != null) progress.onProgress(i * 1000L, steps * 1000L);
            }
            fos.write(';');
            fos.close();
            closed = true;
            state.completed = true;
        } finally {
            if (!closed) {
                try { fos.close(); } catch (IOException ignored) { }
                if (output.exists() && !output.delete()) output.deleteOnExit();
            }
        }
    }

    public void stop() {
        state.stopCalls++;
        if (state.closed) state.stopAfterClose++;
        stopped = true;
    }

    @Override
    public void close() {
        state.closeCalls++;
        state.closed = true;
    }

    private void checkStopped() throws InterruptedIOException {
        if (stopped) {
            state.sawStop = true;
            throw new InterruptedIOException("stopped");
        }
    }

    private boolean sleepStep(long ms) {
        long end = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < end) {
            if (stopped) return false;
            try { Thread.sleep(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return !stopped;
    }
}
