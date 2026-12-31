package com.solarized.firedown.data;
import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;
/** The harness's files are all this process's own: by path, never through a
 *  restore grant (there is none here). Same contracts as the real class:
 *  readablePath gives the path when it can be read, openInputStream null
 *  when nothing opens, deleteViaGrant false with no grant. */
public final class RestoredFileAccess {
    private RestoredFileAccess() {}
    public static String readablePath(Context context, String absPath, File scratchDir, BooleanSupplier cancelled) {
        if (absPath == null || absPath.isEmpty()) return null;
        return new File(absPath).canRead() ? absPath : null;
    }
    public static InputStream openInputStream(Context context, String absPath) {
        if (absPath == null || absPath.isEmpty()) return null;
        try {
            return new FileInputStream(absPath);
        } catch (FileNotFoundException e) {
            return null;
        }
    }
    public static boolean deleteViaGrant(Context context, String absPath) { return false; }
}
