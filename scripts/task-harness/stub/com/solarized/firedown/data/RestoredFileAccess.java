package com.solarized.firedown.data;
import android.content.Context;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
/** The harness's files are all this process's own: by path, never through a
 *  restore grant (there is none here). Same contracts as the real class:
 *  readablePath gives the path when it can be read, openInputStream /
 *  openReadOnly null when nothing opens, deleteViaGrant false with no grant.
 *  {@link #UNREADABLE}: paths that answer as a foreign-owned file with no
 *  grant would (the harness runs as root, where canRead is always true). */
public final class RestoredFileAccess {
    public static final Set<String> UNREADABLE = Collections.synchronizedSet(new HashSet<>());
    private RestoredFileAccess() {}
    public static String readablePath(Context context, String absPath, File scratchDir, BooleanSupplier cancelled) {
        if (absPath == null || absPath.isEmpty() || UNREADABLE.contains(absPath)) return null;
        return new File(absPath).canRead() ? absPath : null;
    }
    public static InputStream openInputStream(Context context, String absPath) {
        if (absPath == null || absPath.isEmpty() || UNREADABLE.contains(absPath)) return null;
        try {
            return new FileInputStream(absPath);
        } catch (FileNotFoundException e) {
            return null;
        }
    }
    public static ParcelFileDescriptor openReadOnly(Context context, String absPath) {
        if (absPath == null || absPath.isEmpty() || UNREADABLE.contains(absPath)) return null;
        File file = new File(absPath);
        if (!file.canRead()) return null;
        try {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (Exception e) {
            return null;
        }
    }
    public static boolean deleteViaGrant(Context context, String absPath) { return false; }
}
