package android.os;
import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
/** A read-only descriptor over a real file, recorded so the harness can
 *  tell whether every one the tasks opened was closed. */
public class ParcelFileDescriptor implements Closeable {
    public static final int MODE_READ_ONLY = 0x10000000;
    public static final List<ParcelFileDescriptor> ALL = Collections.synchronizedList(new ArrayList<>());
    public final String path;
    private final RandomAccessFile raf;
    public volatile boolean closed;
    private ParcelFileDescriptor(File f) throws FileNotFoundException {
        path = f.getAbsolutePath();
        raf = new RandomAccessFile(f, "r");
        ALL.add(this);
    }
    public static ParcelFileDescriptor open(File file, int mode) throws FileNotFoundException {
        if (mode != MODE_READ_ONLY) throw new IllegalArgumentException("only MODE_READ_ONLY in the harness");
        return new ParcelFileDescriptor(file);
    }
    public FileDescriptor getFileDescriptor() {
        try {
            return raf.getFD();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
    @Override public void close() throws IOException {
        closed = true;
        raf.close();
    }
    public static List<ParcelFileDescriptor> since(int index) {
        synchronized (ALL) { return new ArrayList<>(ALL.subList(Math.min(index, ALL.size()), ALL.size())); }
    }
}
