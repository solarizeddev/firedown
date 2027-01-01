package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * A file on the phone, read by position through a {@link FileChannel} (the
 * descriptor of a restored file the app does not own) or a
 * {@link RandomAccessFile} (a path). Positional reads leave the channel's own
 * position alone, so {@link #another()} shares the channel; the file's reads
 * are a seek and a read under its own lock. Either is the caller's to close.
 *
 * <p>Prefer the RandomAccessFile for a path: a FileChannel is interruptible,
 * and a thread interrupt (the download engine's Finish, a system timeout)
 * closes it under the read, while a RandomAccessFile's read ignores it.
 */
@OptIn(markerClass = UnstableApi.class)
final class LocalBytes implements TrackBytes {

    @Nullable private final FileChannel channel;
    @Nullable private final RandomAccessFile file;
    private final long length;
    private long position;
    private long bytesRead;
    private volatile boolean stopped;

    LocalBytes(FileChannel channel) throws IOException {
        this.channel = channel;
        this.file = null;
        this.length = channel.size();
    }

    LocalBytes(RandomAccessFile file) throws IOException {
        this.channel = null;
        this.file = file;
        this.length = file.length();
    }

    @Override
    public void open(long offset) throws IOException {
        if (stopped) {
            throw new InterruptedIOException("stopped");
        }
        position = offset;
    }

    @Override
    public void parkAt(long offset) {
        position = offset;
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public long length() {
        return length;
    }

    @Override
    public long bytesRead() {
        return bytesRead;
    }

    @Override
    public void waitOutages() {
        // A local file has no outages.
    }

    @Override
    public void stop() {
        stopped = true;
    }

    @Override
    public TrackBytes another() {
        try {
            return channel != null ? new LocalBytes(channel) : new LocalBytes(file);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int read(byte[] buffer, int offset, int len) throws IOException {
        if (stopped) {
            throw new InterruptedIOException("stopped");
        }
        if (len == 0) {
            return 0;
        }
        if (position >= length) {
            return C.RESULT_END_OF_INPUT;
        }
        int want = (int) Math.min(len, length - position);
        int n;
        if (channel != null) {
            n = channel.read(ByteBuffer.wrap(buffer, offset, want), position);
        } else {
            synchronized (file) {
                file.seek(position);
                n = file.read(buffer, offset, want);
            }
        }
        if (n < 0) {
            return C.RESULT_END_OF_INPUT;
        }
        position += n;
        bytesRead += n;
        return n;
    }

    @Override
    public void close() {
        // The channel is the caller's.
    }
}
