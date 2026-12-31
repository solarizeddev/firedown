package com.solarized.firedown.hls;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * A file on the phone, read by position through a {@link FileChannel} (a
 * download's own path, or the descriptor of a restored file the app does not
 * own). Positional reads leave the channel's own position alone, so
 * {@link #another()} shares the channel. The channel is the caller's to close.
 */
@OptIn(markerClass = UnstableApi.class)
final class LocalBytes implements TrackBytes {

    private final FileChannel channel;
    private final long length;
    private long position;
    private long bytesRead;
    private volatile boolean stopped;

    LocalBytes(FileChannel channel) throws IOException {
        this.channel = channel;
        this.length = channel.size();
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
            return new LocalBytes(channel);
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
        int n = channel.read(ByteBuffer.wrap(buffer, offset, want), position);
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
