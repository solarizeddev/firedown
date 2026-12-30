package com.solarized.firedown.harness;

import com.solarized.firedown.IntentActions;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.manager.DownloadRunnable;
import com.solarized.firedown.manager.DownloadTask;
import com.solarized.firedown.utils.MessageHelper;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static com.solarized.firedown.harness.EngineHarness.*;

/** Section 17 candidate: an intent carrying a STALE parcel must never write a row the engine deleted. */
public class StaleIntentRepro {
    public static void main(String[] a) throws Exception {
        try { run(); } catch (Throwable t) { System.out.println("ABORT " + t); t.printStackTrace(System.out); fail++; }
        System.out.println(pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static void run() throws Exception {
        File dir = Files.createTempDirectory("engine-harness").toFile();
        StoragePaths.downloadDir = dir.getAbsolutePath();
        File safe = new File(dir, "safe"); safe.mkdirs();
        StoragePaths.safeDir = safe.getAbsolutePath();

        // 17a-b. Delete of a running download, then a Finish whose parcel was
        // read while the row was still PROGRESS (the UI row / the stress
        // test's snapshot), arriving after the task was recycled.
        freshEngine();
        DownloadTask t = startAndWait("https://cdn.example/s/clip.mp4", "sclip.mp4", false);
        int id = t.getFileId();
        DownloadEntity stale = new DownloadEntity(t.entity());          // PROGRESS snapshot
        List<DownloadEntity> del = new ArrayList<>();
        del.add(new DownloadEntity(stale));
        engine.dispatch(withEntities(IntentActions.DOWNLOAD_DELETE, del), 1);
        check("17a the row is deleted at recycle", waitUntil(() -> repo.isDeleted(id) && !inLists(id)), "");
        host.await("idle");
        int writes = repo.statuses(id).size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_FINISH, stale), 1);
        host.settle();
        check("17b a stale Finish after the delete writes nothing (no FINISHED row resurrected)",
                repo.statuses(id).size() == writes, "history=" + repo.statuses(id));

        // 17c. Same for a stale Restart of a row the batch deleted.
        freshEngine();
        DownloadEntity errored = new DownloadEntity();
        errored.setId(778);
        errored.setFileUrl("https://cdn.example/s/gone.mp4");
        errored.setFileName("sgone.mp4");
        errored.setFilePath(dir.getAbsolutePath() + "/sgone.mp4");
        errored.setFileStatus(Download.ERROR);
        errored.setFileErrorType(MessageHelper.FILE_NOT_FOUND);
        repo.add(errored);
        List<DownloadEntity> del2 = new ArrayList<>();
        del2.add(new DownloadEntity(errored));
        int rb = DownloadRunnable.ALL.size();
        engine.dispatch(withEntities(IntentActions.DOWNLOAD_DELETE, del2), 1);
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, new DownloadEntity(errored)), 1);
        host.settle();
        check("17c a stale Restart after the delete starts nothing and writes nothing",
                DownloadRunnable.ALL.size() == rb && repo.statuses(778).size() == 1 && engine.getTasks().isEmpty(),
                "runnables+" + (DownloadRunnable.ALL.size() - rb) + " history=" + repo.statuses(778));
        for (int i = rb; i < DownloadRunnable.ALL.size(); i++) DownloadRunnable.ALL.get(i).finishNaturally();

        // 17d. A Finish landing just after the download finished by itself
        // must not overwrite the final row with the intent's older copy.
        freshEngine();
        DownloadTask n = startAndWait("https://cdn.example/s/done.mp4", "sdone.mp4", false);
        DownloadEntity before = new DownloadEntity(n.entity());         // PROGRESS, progress 0
        n.getRunnable().finishNaturally();
        host.await("idle");
        int w = repo.statuses(n.getFileId()).size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_FINISH, before), 1);
        host.settle();
        check("17d a Finish after a natural finish leaves the final row alone",
                repo.statuses(n.getFileId()).size() == w && repo.latest(n.getFileId()).getFileProgress() == 100,
                "history=" + repo.statuses(n.getFileId()) + " progress=" + repo.latest(n.getFileId()).getFileProgress());

        // 17e. The orphan Finish still does its job: a PROGRESS row with no task becomes FINISHED.
        freshEngine();
        DownloadEntity orphan = new DownloadEntity();
        orphan.setId(779);
        orphan.setFileUrl("https://cdn.example/s/orphan.mp4");
        orphan.setFileName("sorphan.mp4");
        orphan.setFilePath(dir.getAbsolutePath() + "/sorphan.mp4");
        orphan.setFileStatus(Download.PROGRESS);
        repo.add(orphan);
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_FINISH, new DownloadEntity(orphan)), 1);
        check("17e a PROGRESS row with no task is still finished by an orphan Finish",
                waitUntil(() -> repo.latest(779).getFileStatus() == Download.FINISHED), "history=" + repo.statuses(779));
        engine.cancelAll(); engine.shutdown();
    }
}
