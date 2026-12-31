package com.solarized.firedown.data.repository;
import com.solarized.firedown.data.entity.DownloadEntity;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
/** Records every row the tasks write (a snapshot, and the writing thread).
 *  findByFilePath answers for the rows written and for {@link #owned}, the
 *  paths other rows (an errored download) already hold. */
public class DownloadDataRepository {
    public final List<DownloadEntity> added = Collections.synchronizedList(new ArrayList<>());
    public final List<String> threads = Collections.synchronizedList(new ArrayList<>());
    public final Set<String> owned = Collections.synchronizedSet(new HashSet<>());
    public final List<String> lookups = Collections.synchronizedList(new ArrayList<>());
    public void addSync(DownloadEntity e) {
        added.add(new DownloadEntity(e));
        threads.add(Thread.currentThread().getName());
    }
    public DownloadEntity findByFilePath(String filePath) {
        lookups.add(filePath);
        if (filePath == null) return null;
        synchronized (added) {
            for (DownloadEntity e : added) if (filePath.equals(e.getFilePath())) return new DownloadEntity(e);
        }
        if (owned.contains(filePath)) {
            DownloadEntity e = new DownloadEntity();
            e.setFilePath(filePath);
            return e;
        }
        return null;
    }
    public void clear() { added.clear(); threads.clear(); owned.clear(); lookups.clear(); }
}
