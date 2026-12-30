package com.solarized.firedown.hls;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.SeekableMuxerOutput;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;

/**
 * The MP4 writer's output over {@link RandomAccessFile}'s own read and write
 * calls, never its channel. A {@code FileChannel} is interruptible: an
 * interrupt of the writing thread closes it, and Finish interrupts the
 * download thread to unblock a socket read. Through a channel the muxer's
 * next write, and the index it writes on close, would fail, and the file the
 * user asked to keep would have no index and play nowhere.
 */
@OptIn(markerClass = UnstableApi.class)
final class FileMuxerOutput implements SeekableMuxerOutput {

    private final RandomAccessFile file;
    private byte[] chunk = new byte[64 * 1024];
    private boolean open = true;

    FileMuxerOutput(File path) throws IOException {
        file = new RandomAccessFile(path, "rw");
        file.setLength(0);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        ensureOpen();
        int total = src.remaining();
        if (src.hasArray()) {
            file.write(src.array(), src.arrayOffset() + src.position(), total);
            src.position(src.limit());
            return total;
        }
        while (src.hasRemaining()) {
            int n = Math.min(chunk.length, src.remaining());
            src.get(chunk, 0, n);
            file.write(chunk, 0, n);
        }
        return total;
    }

    @Override
    public long getPosition() throws IOException {
        ensureOpen();
        return file.getFilePointer();
    }

    @Override
    public void setPosition(long position) throws IOException {
        ensureOpen();
        file.seek(position);
    }

    @Override
    public long getSize() throws IOException {
        ensureOpen();
        return file.length();
    }

    @Override
    public void truncate(long size) throws IOException {
        ensureOpen();
        long pos = file.getFilePointer();
        file.setLength(size);
        if (pos > size) {
            file.seek(size);
        }
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() throws IOException {
        if (!open) {
            return;
        }
        open = false;
        chunk = new byte[0];
        file.close();
    }

    private void ensureOpen() throws IOException {
        if (!open) {
            throw new ClosedChannelException();
        }
    }
}
