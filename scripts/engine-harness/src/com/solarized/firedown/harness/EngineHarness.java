package com.solarized.firedown.harness;

import android.content.Context;
import android.content.Intent;
import android.os.Looper;

import com.solarized.firedown.IntentActions;
import com.solarized.firedown.Keys;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.DownloadProgress;
import com.solarized.firedown.data.TaskEvent;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.data.repository.TaskRepository;
import com.solarized.firedown.geckoview.GeckoRuntimeHelper;
import com.solarized.firedown.manager.DownloadEngine;
import com.solarized.firedown.manager.DownloadIntents;
import com.solarized.firedown.manager.ItemLists;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.manager.DownloadRunnable;
import com.solarized.firedown.manager.DownloadTask;
import com.solarized.firedown.utils.GalleryPublisher;
import com.solarized.firedown.utils.MessageHelper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

/**
 * Drives the REAL DownloadEngine through its intent surface and observes it
 * through the Host callbacks, the recording repositories and the scripted
 * download runnables. See run.sh for the case list.
 */
public class EngineHarness {
    static int pass = 0, fail = 0;
    static void check(String n, boolean ok, String d) {
        if (ok) { pass++; System.out.println("PASS  " + n + (d.isEmpty() ? "" : "  [" + d + "]")); }
        else    { fail++; System.out.println("FAIL  " + n + "  [" + d + "]"); }
    }

    /** Pool size the engine derives — the queue tests are written against it. */
    static final int POOL = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
    static final long WAIT_MS = 4000;

    /** Recording host: every callback becomes one line, in delivery order. */
    static final class Host implements DownloadEngine.Host {
        final LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        final List<String> all = new ArrayList<>();
        volatile Thread callbackThread;
        private void emit(String s) { callbackThread = Thread.currentThread(); all.add(s); events.add(s); }
        @Override public void onForegroundNeeded(int safe, int regular) { emit("fg:" + safe + "/" + regular); }
        @Override public void onDownloadFinished(DownloadTask task) { emit("finished:" + task.getFileId() + ":" + task.getFileStatus()); }
        @Override public void onIdle(int lastProcessedStartId) { emit("idle " + lastProcessedStartId); }

        /** Next event whose text starts with {@code prefix}, discarding others; null on timeout. */
        String await(String prefix) throws InterruptedException {
            long deadline = System.currentTimeMillis() + WAIT_MS;
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return null;
                String e = events.poll(left, TimeUnit.MILLISECONDS);
                if (e == null) return null;
                if (e.startsWith(prefix)) return e;
            }
        }
        /** Drain for a quiet period; returns what arrived. */
        List<String> settle() throws InterruptedException {
            List<String> got = new ArrayList<>();
            String e;
            while ((e = events.poll(300, TimeUnit.MILLISECONDS)) != null) got.add(e);
            return got;
        }
        int count(String prefix) { int c = 0; for (String s : all) if (s.startsWith(prefix)) c++; return c; }
    }

    static Host host;
    static DownloadDataRepository repo;
    static TaskRepository taskRepo;
    static DownloadEngine engine;
    static Thread engineThread;

    static void freshEngine() {
        host = new Host();
        repo = new DownloadDataRepository();
        taskRepo = new TaskRepository();
        if (engine != null) {
            engine.shutdown(); // the service's onDestroy contract, per instance
        }
        engine = new DownloadEngine(new Context(), host, repo, taskRepo, new OkHttpClient(), new GeckoRuntimeHelper());
    }

    static Intent start(String url, String name, boolean vault) {
        Intent i = new Intent(IntentActions.DOWNLOAD_START);
        i.putExtra(Keys.DOWNLOAD_REQUEST, new DownloadRequest(url, name, "video/mp4", vault));
        return i;
    }
    static Intent legacyStart(String url, String name) {
        Intent i = new Intent(IntentActions.DOWNLOAD_START);
        i.putExtra(Keys.ITEM_ID, new BrowserDownloadEntity(url, name, "video/mp4"));
        return i;
    }
    static Intent withEntity(String action, DownloadEntity e) {
        Intent i = new Intent(action);
        i.putExtra(Keys.ITEM_ID, e);
        return i;
    }
    static Intent withEntities(String action, List<DownloadEntity> es) {
        Intent i = new Intent(action);
        i.putExtra(Keys.ITEM_LIST_ID, new ArrayList<>(es));
        return i;
    }

    /** Dispatches a start and waits for the download thread's MSG_STARTED to land. */
    static DownloadTask startAndWait(String url, String name, boolean vault) throws InterruptedException {
        int before = DownloadTask.ALL.size();
        int runnablesBefore = DownloadRunnable.ALL.size();
        engine.dispatch(start(url, name, vault), 1);
        // The task object may be a recycled one, so find it by the runnable it created.
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (DownloadRunnable.ALL.size() == runnablesBefore && System.currentTimeMillis() < deadline) Thread.sleep(5);
        DownloadRunnable r = DownloadRunnable.ALL.get(DownloadRunnable.ALL.size() - 1);
        deadline = System.currentTimeMillis() + WAIT_MS;
        while (!r.started && System.currentTimeMillis() < deadline) Thread.sleep(5);
        // and the engine to have processed MSG_STARTED (it emits fg: on it)
        host.await("fg:");
        return taskOf(r);
    }
    static DownloadTask taskOf(DownloadRunnable r) {
        synchronized (DownloadTask.ALL) {
            for (DownloadTask t : DownloadTask.ALL) if (t.getRunnable() == r) return t;
        }
        return null;
    }
    static DownloadRunnable lastRunnable() { return DownloadRunnable.ALL.get(DownloadRunnable.ALL.size() - 1); }
    static boolean inLists(int id) { for (DownloadTask t : engine.getTasks()) if (t.getFileId() == id) return true; return false; }
    static boolean waitUntil(java.util.function.BooleanSupplier c) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (!c.getAsBoolean()) { if (System.currentTimeMillis() > deadline) return false; Thread.sleep(5); }
        return true;
    }

    public static void main(String[] a) {
        // A harness exception must be a reported failure, never a hang: the
        // engine's pool threads are non-daemon, so a main() that dies with a
        // blocked download thread still alive would keep the JVM up forever.
        try {
            run();
        } catch (Throwable t) {
            System.out.println("ABORT  " + t);
            t.printStackTrace(System.out);
            fail++;
        }
        System.out.println();
        System.out.println(pass + " passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    static void run() throws Exception {
        File dir = Files.createTempDirectory("engine-harness").toFile();
        StoragePaths.downloadDir = dir.getAbsolutePath();
        File safe = new File(dir, "safe");
        safe.mkdirs();
        StoragePaths.safeDir = safe.getAbsolutePath();
        System.out.println("pool size " + POOL + " (cores/2)");

        // ── 1. one download: start → active → foreground; natural finish → idle ─
        freshEngine();
        DownloadTask t1 = startAndWait("https://cdn.example/a/clip.mp4", "clip.mp4", false);
        check("1a start lands as an active PROGRESS row",
                t1 != null && repo.latest(t1.getFileId()) != null
                        && repo.latest(t1.getFileId()).getFileStatus() == Download.PROGRESS && inLists(t1.getFileId()),
                "id=" + (t1 == null ? "?" : t1.getFileId()));
        check("1b host asked to go foreground with the regular split",
                host.count("fg:0/1") >= 1, "events=" + host.all);
        check("1c host callbacks arrive on the engine thread, never the caller's",
                host.callbackThread != null && host.callbackThread != Thread.currentThread()
                        && "RunnableManagerArguments".equals(host.callbackThread.getName()),
                String.valueOf(host.callbackThread));
        check("1d TaskRepository badge count published (regular=1, safe=0)",
                taskRepo.lastCount() != null && taskRepo.lastCount().regular == 1 && taskRepo.lastCount().safe == 0, "");
        check("1e path registered in the queued-path set",
                engine.mQueuedFileTasks.contains(t1.getFilePath()), t1.getFilePath());
        DownloadRunnable r1 = t1.getRunnable();
        r1.finishNaturally();
        String fin = host.await("finished:");
        check("1f natural finish → onDownloadFinished with FINISHED",
                fin != null && fin.equals("finished:" + t1.getFileId() + ":" + Download.FINISHED), String.valueOf(fin));
        String idle = host.await("idle");
        check("1g … then onIdle once the lists are empty",
                idle != null && engine.getTasks().isEmpty(), "tasks=" + engine.getTasks().size());
        check("1h repository history reads PROGRESS … FINISHED and the path is released",
                repo.statuses(t1.getFileId()).get(0) == Download.PROGRESS
                        && repo.latest(t1.getFileId()).getFileStatus() == Download.FINISHED
                        && !engine.mQueuedFileTasks.contains(t1.getFilePath()),
                repo.statuses(t1.getFileId()).toString());

        // ── 2. the pool bound: POOL active, the next one QUEUED, promoted on a finish ─
        freshEngine();
        List<DownloadTask> active = new ArrayList<>();
        for (int i = 0; i < POOL; i++) active.add(startAndWait("https://cdn.example/q/" + i + ".mp4", "q" + i + ".mp4", false));
        int runnablesBefore = DownloadRunnable.ALL.size();
        engine.dispatch(start("https://cdn.example/q/extra.mp4", "extra.mp4", false), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > runnablesBefore);
        DownloadRunnable extraR = lastRunnable();
        DownloadTask extra = taskOf(extraR);
        boolean queued = waitUntil(() -> extra != null && repo.latest(extra.getFileId()) != null
                && repo.latest(extra.getFileId()).getFileStatus() == Download.QUEUED);
        check("2a the (POOL+1)th download is written QUEUED, not PROGRESS",
                queued && !extraR.started, "status=" + (extra == null ? "?" : repo.latest(extra.getFileId())));
        host.settle();
        check("2b badge count = POOL+1 while it waits",
                taskRepo.lastCount().regular == POOL + 1, "regular=" + taskRepo.lastCount().regular);
        active.get(0).getRunnable().finishNaturally();
        boolean promoted = waitUntil(() -> extraR.started
                && repo.latest(extra.getFileId()).getFileStatus() == Download.PROGRESS);
        check("2c a finish frees a slot: the queued task starts and is re-written PROGRESS",
                promoted, repo.statuses(extra.getFileId()).toString());
        check("2d QUEUED → PROGRESS is the recorded transition",
                repo.statuses(extra.getFileId()).contains(Download.QUEUED)
                        && repo.latest(extra.getFileId()).getFileStatus() == Download.PROGRESS, "");
        for (int i = 1; i < POOL; i++) active.get(i).getRunnable().finishNaturally();
        extraR.finishNaturally();
        check("2e everything finishes → idle", host.await("idle") != null && engine.getTasks().isEmpty(), "");

        // ── 3. user Finish on an active download keeps the partial file as FINISHED ─
        freshEngine();
        DownloadTask t3 = startAndWait("https://cdn.example/f/clip.mp4", "fclip.mp4", false);
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_FINISH, new DownloadEntity(t3.entity())), 1);
        DownloadRunnable r3 = t3.getRunnable();
        boolean stopped3 = waitUntil(() -> r3.stopped);
        check("3a Finish stops the runnable (stop, not delete)", stopped3 && !r3.deleted, "");
        String fin3 = host.await("finished:");
        check("3b … the thread unwinds and reports FINISHED",
                fin3 != null && fin3.endsWith(":" + Download.FINISHED)
                        && repo.latest(t3.getFileId()).getFileStatus() == Download.FINISHED, String.valueOf(fin3));
        check("3c … and the engine goes idle", host.await("idle") != null, "");

        // ── 4. delete an ACTIVE download: cancel + batch-delete + Deleted event ─
        freshEngine();
        DownloadTask t4 = startAndWait("https://cdn.example/d/clip.mp4", "dclip.mp4", false);
        DownloadRunnable r4 = t4.getRunnable();
        List<DownloadEntity> del = new ArrayList<>();
        del.add(new DownloadEntity(t4.entity()));
        engine.dispatch(withEntities(IntentActions.DOWNLOAD_DELETE, del), 1);
        boolean deleted4 = waitUntil(() -> r4.deleted && (r4.interrupted || r4.completed));
        check("4a delete marks the runnable deleted and interrupts its thread", deleted4, "");
        check("4b a LIVE task is not batch-deleted: the batch gets only orphans (empty here) and the engine deletes the row at recycle",
                waitUntil(() -> repo.batchDeletes.size() == 1 && repo.batchDeletes.get(0).isEmpty()
                        && repo.isDeleted(t4.getFileId())), "batches=" + repo.batchDeletes.size());
        check("4c TaskEvent.Deleted(1) published",
                waitUntil(() -> !taskRepo.events.isEmpty() && taskRepo.events.get(0) instanceof TaskEvent.Deleted
                        && ((TaskEvent.Deleted) taskRepo.events.get(0)).getCount() == 1), "events=" + taskRepo.events.size());
        check("4d path released", waitUntil(() -> !engine.mQueuedFileTasks.contains(t4.getFilePath())), "");
        check("4e the thread's unwind deletes the row (not re-adds it) and the engine goes idle",
                host.await("idle") != null && !repo.deleted.isEmpty() && repo.deleted.get(0).getId() == t4.getFileId()
                        && engine.getTasks().isEmpty(), "");

        // ── 5. delete a QUEUED download: never starts, recycled immediately ─
        freshEngine();
        List<DownloadTask> act5 = new ArrayList<>();
        for (int i = 0; i < POOL; i++) act5.add(startAndWait("https://cdn.example/dq/" + i + ".mp4", "dq" + i + ".mp4", false));
        int rb5 = DownloadRunnable.ALL.size();
        engine.dispatch(start("https://cdn.example/dq/extra.mp4", "dqextra.mp4", false), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb5);
        DownloadRunnable qr = lastRunnable();
        DownloadTask qt = taskOf(qr);
        waitUntil(() -> repo.latest(qt.getFileId()) != null && repo.latest(qt.getFileId()).getFileStatus() == Download.QUEUED);
        List<DownloadEntity> del5 = new ArrayList<>();
        del5.add(new DownloadEntity(qt.entity()));
        int qid = qt.getFileId();
        engine.dispatch(withEntities(IntentActions.DOWNLOAD_DELETE, del5), 1);
        check("5a a queued task is dropped from the lists without ever running",
                waitUntil(() -> !inLists(qid)) && !qr.started, "started=" + qr.started);
        for (DownloadTask t : act5) t.getRunnable().finishNaturally();
        check("5b the actives finish → idle; the deleted one never ran", host.await("idle") != null && !qr.started, "");

        // ── 6. restart an ERROR row resumes it ─
        freshEngine();
        DownloadEntity errored = new DownloadEntity();
        errored.setId(777);
        errored.setFileUrl("https://cdn.example/r/clip.mp4");
        errored.setFileName("rclip.mp4");
        errored.setFilePath(dir.getAbsolutePath() + "/rclip.mp4");
        errored.setFileStatus(Download.ERROR);
        errored.setFileErrorType(MessageHelper.SYSTEM_TIMEOUT);
        repo.add(errored);   // a restart is of a row that EXISTS
        int rb6 = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, errored), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb6);
        DownloadRunnable r6 = lastRunnable();
        check("6a restart re-runs the SAME row id as PROGRESS",
                waitUntil(() -> r6.started) && host.await("fg:") != null
                        && repo.latest(777) != null && repo.latest(777).getFileStatus() == Download.PROGRESS, String.valueOf(repo.latest(777)));
        r6.finishNaturally();
        check("6b … and it can finish normally", host.await("idle") != null
                && repo.latest(777).getFileStatus() == Download.FINISHED, "");

        // ── 7. a strategy error: MSG_ERROR once, no duplicate MSG_FINISH ─
        freshEngine();
        DownloadTask t7 = startAndWait("https://cdn.example/e/clip.mp4", "eclip.mp4", false);
        DownloadRunnable r7 = t7.getRunnable();
        t7.onError(MessageHelper.IOEXCEPTION);
        String fin7 = host.await("finished:");
        check("7a onError → onDownloadFinished with ERROR",
                fin7 != null && fin7.equals("finished:" + t7.getFileId() + ":" + Download.ERROR), String.valueOf(fin7));
        r7.finishNaturally();  // the thread now unwinds, as after a strategy throw
        host.await("idle");
        List<String> extraEv = host.settle();
        check("7b the unwind does NOT report a second terminal (terminalMessageSent)",
                host.count("finished:") == 1 && extraEv.isEmpty(), "finished=" + host.count("finished:"));
        check("7c the row stays ERROR/IOEXCEPTION — the sealed status survives the unwind's write",
                repo.latest(t7.getFileId()).getFileStatus() == Download.ERROR
                        && repo.latest(t7.getFileId()).getFileErrorType() == MessageHelper.IOEXCEPTION, "");

        // ── 8. the FGS-timeout seal: ERROR + SYSTEM_TIMEOUT, and cancelAll must not undo it ─
        freshEngine();
        List<DownloadTask> act8 = new ArrayList<>();
        for (int i = 0; i < POOL; i++) act8.add(startAndWait("https://cdn.example/t/" + i + ".mp4", "t" + i + ".mp4", false));
        int rb8 = DownloadRunnable.ALL.size();
        engine.dispatch(start("https://cdn.example/t/extra.mp4", "textra.mp4", false), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb8);
        DownloadRunnable qr8 = lastRunnable();
        DownloadTask qt8 = taskOf(qr8);
        waitUntil(() -> repo.latest(qt8.getFileId()) != null && repo.latest(qt8.getFileId()).getFileStatus() == Download.QUEUED);
        host.settle();
        // Capture the runnables now: once a sealed thread unwinds, the engine
        // recycles its task and getRunnable() goes null (as in the real class).
        List<DownloadRunnable> act8R = new ArrayList<>();
        for (DownloadTask t : act8) act8R.add(t.getRunnable());
        // The service calls this from the platform's onTimeout — the MAIN thread, not the engine's.
        engine.sealTasksAsSystemStopped();
        boolean allSealed = true;
        StringBuilder why = new StringBuilder();
        List<DownloadTask> all8 = new ArrayList<>(act8);
        all8.add(qt8);
        for (DownloadTask t : all8) {
            DownloadEntity e = repo.latest(t.getFileId());
            boolean ok = t.isSealed() && e.getFileStatus() == Download.ERROR && e.getFileErrorType() == MessageHelper.SYSTEM_TIMEOUT;
            if (!ok) { allSealed = false; why.append(e).append(' '); }
        }
        check("8a every active AND queued task is written ERROR/SYSTEM_TIMEOUT synchronously",
                allSealed, why.toString());
        boolean stoppedAll = true;
        for (DownloadRunnable r : act8R) stoppedAll &= r.stopped;
        check("8b active runnables are stopped (retryable stop, not delete)",
                stoppedAll && !act8R.get(0).deleted, "");
        check("8c the queued runnable never starts (pulled from the pool)", !qr8.started, "");
        check("8d the path set is emptied", engine.mQueuedFileTasks.isEmpty(), engine.mQueuedFileTasks.toString());
        // Now the service's onDestroy runs cancelAll, which must not stamp FINISHED over the seal.
        engine.cancelAll();
        boolean stillError = true;
        for (DownloadTask t : all8) stillError &= t.getFileStatus() == Download.ERROR;
        check("8e cancelAll after the seal leaves the ERROR seal alone (no FINISHED partial files)",
                stillError, "");
        boolean unwound = true;
        for (DownloadRunnable r : act8R) unwound &= r.awaitDone(WAIT_MS);
        check("8f the active threads unwind …", unwound, "");
        boolean finalRows = true;
        for (DownloadTask t : act8) finalRows &= repo.latest(t.getFileId()).getFileStatus() == Download.ERROR
                && repo.latest(t.getFileId()).getFileErrorType() == MessageHelper.SYSTEM_TIMEOUT;
        check("8g … and their final repository write is still ERROR/SYSTEM_TIMEOUT", finalRows, "");

        // ── 8h. the timeout on a LIVE recording: what it recorded is the download ─
        freshEngine();
        DownloadTask live8 = startAndWait("https://cdn.example/l/live.mp4", "live.mp4", false);
        DownloadTask vod8 = startAndWait("https://cdn.example/l/vod.mp4", "vod.mp4", false);
        live8.liveRecording = true;
        live8.entity().setFilelive(true);
        vod8.entity().setFilelive(true);   // unknown length (no Content-Length): NOT a recording
        DownloadRunnable liveR8 = live8.getRunnable(), vodR8 = vod8.getRunnable();
        engine.sealTasksAsSystemStopped();
        check("8h a live recording is sealed FINISHED by the timeout (a user Finish); a download of unknown length is still ERROR/SYSTEM_TIMEOUT",
                live8.getFileStatus() == Download.FINISHED && vod8.getFileStatus() == Download.ERROR
                        && liveR8.stopped && !liveR8.deleted,
                "live=" + live8.getFileStatus() + " vod=" + vod8.getFileStatus());
        engine.cancelAll();
        boolean unwound8h = liveR8.awaitDone(WAIT_MS) & vodR8.awaitDone(WAIT_MS);
        check("8i … and after the unwind its row is FINISHED (the partial kept), the other's ERROR",
                unwound8h && repo.latest(live8.getFileId()).getFileStatus() == Download.FINISHED
                        && repo.latest(vod8.getFileId()).getFileStatus() == Download.ERROR,
                "live=" + repo.latest(live8.getFileId()) + " vod=" + repo.latest(vod8.getFileId()));

        // ── 9. cancelAll on UNSEALED tasks: the destroy-path behaviour, pinned as-is ─
        freshEngine();
        DownloadTask t9 = startAndWait("https://cdn.example/c/clip.mp4", "cclip.mp4", false);
        DownloadRunnable r9 = t9.getRunnable();
        engine.cancelAll();
        check("9a plain cancelAll seals an unsealed active task FINISHED (pre-existing destroy semantics)",
                t9.isSealed() && t9.getFileStatus() == Download.FINISHED && r9.stopped, "");
        r9.awaitDone(WAIT_MS);

        // ── 10. vault split drives the notification target ─
        freshEngine();
        DownloadTask tv = startAndWait("https://cdn.example/v/clip.mp4", "vclip.mp4", true);
        check("10a a vault-only queue reports safe=1/regular=0", host.count("fg:1/0") >= 1, "events=" + host.all);
        DownloadTask tr = startAndWait("https://cdn.example/v/clip2.mp4", "vclip2.mp4", false);
        check("10b mixed reports safe=1/regular=1", host.count("fg:1/1") >= 1 || waitUntil(() -> host.count("fg:1/1") >= 1), "events=" + host.all);
        check("10c a vault download's path is in the safe folder, a regular one's in the download folder",
                StoragePaths.safeDir.equals(new File(tv.getFilePath()).getParent())
                        && StoragePaths.downloadDir.equals(new File(tr.getFilePath()).getParent()),
                tv.getFilePath() + " vs " + tr.getFilePath());
        tv.getRunnable().finishNaturally();
        tr.getRunnable().finishNaturally();
        host.await("idle");

        // ── 11. filename collision: same name twice → distinct paths ─
        freshEngine();
        DownloadTask c1 = startAndWait("https://cdn.example/x/same.mp4", "same.mp4", false);
        DownloadTask c2 = startAndWait("https://cdn.example/y/same.mp4", "same.mp4", false);
        check("11a a second download with the same name gets a different path",
                !c1.getFilePath().equals(c2.getFilePath()) && c2.getFilePath().contains("same-1"),
                c1.getFilePath() + " vs " + c2.getFilePath());
        repo.byPath.put(dir.getAbsolutePath() + "/owned.mp4", new DownloadEntity());
        DownloadTask c3 = startAndWait("https://cdn.example/z/owned.mp4", "owned.mp4", false);
        check("11b a path an existing DB row owns (an errored download) is skipped too",
                c3.getFilePath().endsWith("owned-1.mp4"), c3.getFilePath());
        c1.getRunnable().finishNaturally(); c2.getRunnable().finishNaturally(); c3.getRunnable().finishNaturally();
        host.await("idle");

        // ── 12. legacy intent shape + unknown action ─
        freshEngine();
        engine.dispatch(new Intent("com.solarized.firedown.BOGUS"), 1);
        int rb12 = DownloadRunnable.ALL.size();
        engine.dispatch(legacyStart("https://cdn.example/l/clip.mp4", "lclip.mp4"), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb12);
        DownloadRunnable r12 = lastRunnable();
        check("12a an unknown action is ignored and the legacy BrowserDownloadEntity shape still starts",
                waitUntil(() -> r12.started) && host.await("fg:") != null, "");
        r12.finishNaturally();
        host.await("idle");

        // ── 13. DownloadIntents: the request rides the Intent while small, is parked in-process past the cap ─
        freshEngine();
        Context ctx = new Context();
        Context.STARTED.clear();
        DownloadIntents.start(ctx, new DownloadRequest("https://cdn.example/di/one.mp4", "one.mp4", "video/mp4", false));
        Intent small = Context.STARTED.get(0);
        check("13a a plain request rides the Intent as DOWNLOAD_REQUEST, no token",
                small.hasExtra(Keys.DOWNLOAD_REQUEST) && !small.hasExtra(Keys.DOWNLOAD_REQUEST_TOKEN), "");
        int rb13a = DownloadRunnable.ALL.size();
        engine.dispatch(small, 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb13a);
        DownloadRunnable r13a = lastRunnable();
        check("13b and the engine starts it", waitUntil(() -> r13a.started) && host.await("fg:") != null, "");
        r13a.finishNaturally();
        host.await("idle");

        Context.STARTED.clear();
        List<DownloadRequest> two = new ArrayList<>();
        two.add(new DownloadRequest("https://cdn.example/di/a.mp4", "a.mp4", "video/mp4", false));
        two.add(new DownloadRequest("https://cdn.example/di/b.mp4", "b.mp4", "video/mp4", false));
        DownloadIntents.start(ctx, two);
        Intent listed = Context.STARTED.get(0);
        int rb13c = DownloadRunnable.ALL.size();
        engine.dispatch(listed, 1);
        check("13c two requests ride as DOWNLOAD_REQUEST_LIST and both are taken",
                listed.hasExtra(Keys.DOWNLOAD_REQUEST_LIST) && !listed.hasExtra(Keys.DOWNLOAD_REQUEST_TOKEN)
                        && waitUntil(() -> DownloadRunnable.ALL.size() == rb13c + 2), "");
        for (int k = rb13c; k < rb13c + 2; k++) {
            DownloadRunnable r = DownloadRunnable.ALL.get(k);
            waitUntil(() -> r.started);   // POOL may be 1: the second starts when the first ends
            r.finishNaturally();
        }
        host.await("idle");

        // A URL past the inline cap (a data: image IS its URL): 400 KB of UTF-16 in the parcel.
        StringBuilder bigUrl = new StringBuilder("https://cdn.example/di/");
        for (int k = 0; k < 200_000; k++) bigUrl.append('x');
        String big = bigUrl.append(".mp4").toString();
        Context.STARTED.clear();
        DownloadIntents.start(ctx, new DownloadRequest(big, "big.mp4", "video/mp4", false));
        Intent tokened = Context.STARTED.get(0);
        check("13d a request past the inline cap rides as a token only",
                tokened.hasExtra(Keys.DOWNLOAD_REQUEST_TOKEN) && !tokened.hasExtra(Keys.DOWNLOAD_REQUEST)
                        && !tokened.hasExtra(Keys.DOWNLOAD_REQUEST_LIST), "");
        int rb13d = DownloadRunnable.ALL.size();
        engine.dispatch(tokened, 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb13d);
        DownloadRunnable r13d = lastRunnable();
        check("13e the engine takes the parked request and starts it",
                waitUntil(() -> r13d.started) && "big.mp4".equals(taskOf(r13d).getName()), taskOf(r13d).getName());
        r13d.finishNaturally();
        host.await("idle");

        // The same token again (a start redelivered into a new process): nothing parked, nothing runs, the service stops.
        int rb13f = DownloadRunnable.ALL.size();
        engine.dispatch(tokened, 1);
        check("13f a token read once is gone: nothing starts and the engine reports idle",
                host.await("idle") != null && DownloadRunnable.ALL.size() == rb13f, "");

        // A Restart / Finish that changes nothing must still end with an idle
        // check: one arriving just as the queue empties outranks the stop
        // already decided (stopSelfResult), and with no MSG_STOP after it the
        // service stayed up with no work (DownloadEngineStressTest "foreground
        // leak" on a device).
        host.settle();
        DownloadEntity gone = new DownloadEntity();
        gone.setId(9131);
        gone.setFileUrl("https://cdn.example/gone.mp4");
        gone.setFileName("gone.mp4");
        gone.setFilePath(dir.getAbsolutePath() + "/gone.mp4");
        gone.setFileStatus(Download.ERROR);   // a Retry of a row deleted meanwhile: never added to the repo
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, gone), 7);
        check("13o a Restart that starts nothing (row deleted) still reports idle",
                host.await("idle") != null && engine.getTasks().isEmpty(), "");
        DownloadEntity done = new DownloadEntity(gone);
        done.setFileStatus(Download.FINISHED);
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_FINISH, done), 8);
        check("13p a Finish of a download that already ended still reports idle",
                host.await("idle") != null && engine.getTasks().isEmpty(), "");

        // The idle stop carries the id of the newest command HANDLED: a start
        // queued BEHIND an idle check already posted must not be outranked by
        // it (the service used to stop with the newest id RECEIVED, so the
        // system tore it down with the user's start still in the queue).
        host.settle();
        Looper.pauseAfter(1);   // handle the Finish (it posts its idle check), then hold
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_FINISH, done), 40);
        waitUntil(() -> Looper.held);
        int rb13q = DownloadRunnable.ALL.size();
        engine.dispatch(start("https://cdn.example/behind.mp4", "behind.mp4", false), 41);   // queued behind the idle check
        Looper.resumeLoop();
        String idle13q = host.await("idle");
        check("13q an idle decided before a queued start stops with the HANDLED id (40), not the received one (41)",
                "idle 40".equals(idle13q), String.valueOf(idle13q));
        waitUntil(() -> DownloadRunnable.ALL.size() > rb13q);
        DownloadRunnable r13q = DownloadRunnable.ALL.size() > rb13q ? lastRunnable() : null;
        check("13r … and the queued start runs", r13q != null && waitUntil(() -> r13q.started), "");
        if (r13q != null) r13q.finishNaturally();
        check("13s … and ends with its own idle stop, now with id 41", "idle 41".equals(host.await("idle")), "");
        host.settle();
        engine.dispatch(new Intent(), 50);   // a sticky restart's null intent / no action
        check("13t a command with no action is handled as a no-op and stops with ITS id",
                "idle 50".equals(host.await("idle")), "");

        // A start the system refuses rethrows and leaves nothing parked behind it.
        Context.STARTED.clear();
        Context.refuseStarts = true;
        boolean refused = false;
        try {
            DownloadIntents.start(ctx, new DownloadRequest(big, "refused.mp4", "video/mp4", false));
        } catch (IllegalStateException e) {
            refused = true;
        }
        Context.refuseStarts = false;
        Intent refusedIntent = Context.STARTED.get(0);
        int rb13g = DownloadRunnable.ALL.size();
        engine.dispatch(refusedIntent, 1);
        check("13g a refused startService rethrows and its batch is un-parked",
                refused && host.await("idle") != null && DownloadRunnable.ALL.size() == rb13g, "");

        // Eviction: the park is bounded in count; the oldest batch nobody collected goes first.
        Context.STARTED.clear();
        for (int k = 0; k < 17; k++) {
            DownloadIntents.start(ctx, new DownloadRequest(big, "park" + k + ".mp4", "video/mp4", false));
        }
        int rb13h = DownloadRunnable.ALL.size();
        engine.dispatch(Context.STARTED.get(0), 1);
        check("13h the 17th park evicts the first: its token starts nothing",
                host.await("idle") != null && DownloadRunnable.ALL.size() == rb13h, "");
        engine.dispatch(Context.STARTED.get(16), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb13h);
        DownloadRunnable r13h = lastRunnable();
        check("13i the newest park is still there", waitUntil(() -> r13h.started) && "park16.mp4".equals(taskOf(r13h).getName()), "");
        r13h.finishNaturally();
        host.await("idle");
        // the 15 batches still parked would be collected by their starts in a real run; drop them here
        for (int k = 1; k < 16; k++) engine.dispatch(Context.STARTED.get(k), 1);
        for (int k = 1; k < 16; k++) { waitUntil(() -> DownloadRunnable.ALL.size() > rb13h + 1); }
        waitUntil(() -> DownloadRunnable.ALL.size() == rb13h + 16);
        for (int k = rb13h + 1; k < rb13h + 16; k++) {
            DownloadRunnable r = DownloadRunnable.ALL.get(k);
            waitUntil(() -> r.started);
            r.finishNaturally();
        }
        host.await("idle");

        // ── 13j. ItemLists: a multi-select list past the inline cap travels as a token ─
        // (shipped: TransactionTooLargeException, a parcel of 1872632 bytes, from a Lock of many rows)
        freshEngine();
        List<DownloadEntity> many = new ArrayList<>();
        StringBuilder longDir = new StringBuilder(dir.getAbsolutePath()).append('/');
        for (int k = 0; k < 2_000; k++) longDir.append('d');
        for (int k = 0; k < 200; k++) {
            DownloadEntity e = new DownloadEntity();
            e.setId(90_000 + k);
            e.setFileName("many" + k + ".mp4");
            e.setFilePath(longDir + "/many" + k + ".mp4");
            e.setFileStatus(Download.FINISHED);
            many.add(e);
        }
        Intent smallDelete = new Intent(IntentActions.DOWNLOAD_DELETE);
        ItemLists.put(smallDelete, new ArrayList<>(many.subList(0, 2)));
        check("13j a small list rides inline as ITEM_LIST_ID, no token",
                smallDelete.hasExtra(Keys.ITEM_LIST_ID) && !smallDelete.hasExtra(Keys.ITEM_LIST_TOKEN), "");
        Intent bigDelete = new Intent(IntentActions.DOWNLOAD_DELETE);
        ItemLists.put(bigDelete, new ArrayList<>(many));
        check("13k a list past the cap rides as a token only",
                bigDelete.hasExtra(Keys.ITEM_LIST_TOKEN) && !bigDelete.hasExtra(Keys.ITEM_LIST_ID), "");
        Intent forwarded = new Intent(IntentActions.DOWNLOAD_DELETE);
        ItemLists.forward(bigDelete, forwarded);
        check("13l a forwarded token reads the same list, twice (reads do not consume)",
                ItemLists.<DownloadEntity>read(forwarded).size() == many.size()
                        && ItemLists.<DownloadEntity>read(bigDelete).size() == many.size(), "");
        int batches13 = repo.batchDeletes.size();
        engine.dispatch(forwarded, 1);
        check("13m the engine takes the parked list and batch-deletes every row",
                waitUntil(() -> repo.batchDeletes.size() > batches13)
                        && repo.batchDeletes.get(batches13).size() == many.size(),
                repo.batchDeletes.size() > batches13 ? "" + repo.batchDeletes.get(batches13).size() : "none");
        check("13n and releases it: the token reads empty afterwards",
                ItemLists.<DownloadEntity>read(bigDelete).isEmpty(), "");
        host.await("idle");

        // ── 16. the bottom bar's ring: one group per mode ─
        freshEngine();
        DownloadTask p1 = startAndWait("https://cdn.example/p/1.mp4", "p1.mp4", false);
        check("16a a download that has not moved yet shows no percentage (the turning arc), not 0%",
                waitUntil(() -> DownloadProgress.indeterminate(1).equals(taskRepo.regularProgress)),
                String.valueOf(taskRepo.regularProgress));
        p1.reportBarProgress(40);
        check("16b its percentage reaches the ring",
                waitUntil(() -> DownloadProgress.determinate(40, 1).equals(taskRepo.regularProgress)),
                String.valueOf(taskRepo.regularProgress));
        DownloadTask p2 = POOL > 1 ? startAndWait("https://cdn.example/p/2.mp4", "p2.mp4", false) : null;
        if (p2 != null) {
            check("16c a second download joins the group as an equal share, (40 + 0) / 2, and the count is 2",
                    waitUntil(() -> DownloadProgress.determinate(20, 2).equals(taskRepo.regularProgress)),
                    String.valueOf(taskRepo.regularProgress));
            p1.getRunnable().finishNaturally();
            host.await("finished:");
            check("16c2 a finished one counts as moved, (100 + 0) / 2, and no longer in the count",
                    waitUntil(() -> DownloadProgress.determinate(50, 1).equals(taskRepo.regularProgress)),
                    String.valueOf(taskRepo.regularProgress));
            p2.reportBarProgress(50);
            check("16d a finished one stays in the group at 100%: (100 + 50) / 2",
                    waitUntil(() -> DownloadProgress.determinate(75, 1).equals(taskRepo.regularProgress)),
                    String.valueOf(taskRepo.regularProgress));
            p2.reportBarProgress(-1);
            check("16e no running download knows its total → indeterminate, not the finished one's 100%",
                    waitUntil(() -> DownloadProgress.indeterminate(1).equals(taskRepo.regularProgress)),
                    String.valueOf(taskRepo.regularProgress));
            p2.getRunnable().finishNaturally();
        } else {
            p1.getRunnable().finishNaturally();
        }
        check("16f the group ends with its last download finished → finished",
                waitUntil(() -> taskRepo.regularProgress.isFinished()),
                String.valueOf(taskRepo.regularProgress));
        host.await("idle");
        check("16f2 idle does not replace a finished mark; a new download does",
                DownloadProgress.next(DownloadProgress.finished(), DownloadProgress.NONE).isFinished()
                        && DownloadProgress.next(DownloadProgress.finished(), DownloadProgress.indeterminate(1)).isActive()
                        && !DownloadProgress.next(DownloadProgress.determinate(40, 1), DownloadProgress.NONE).isActive(),
                "");
        check("16g the safe ring never moved for regular downloads",
                DownloadProgress.NONE.equals(taskRepo.safeProgress), String.valueOf(taskRepo.safeProgress));

        DownloadTask p3 = startAndWait("https://cdn.example/p/3.mp4", "p3.mp4", true);
        // Starting it publishes the regular group again (empty, so idle): the
        // finished mark must survive that report.
        check("16h a vault download moves the safe ring only, and the regular finished mark stays",
                waitUntil(() -> DownloadProgress.indeterminate(1).equals(taskRepo.safeProgress))
                        && taskRepo.regularProgress.isFinished(),
                taskRepo.safeProgress + " / " + taskRepo.regularProgress);
        p3.reportBarProgress(30);
        waitUntil(() -> DownloadProgress.determinate(30, 1).equals(taskRepo.safeProgress));
        engine.dispatch(withEntities(IntentActions.DOWNLOAD_DELETE, List.of(new DownloadEntity(p3.entity()))), 1);
        check("16i a group whose last download is deleted ends idle, not finished",
                waitUntil(() -> DownloadProgress.NONE.equals(taskRepo.safeProgress)),
                String.valueOf(taskRepo.safeProgress));
        host.await("idle");

        // ── 18. a Retry never writes over a live recording ─
        // A recording whose file holds media is finished as it is and the
        // Retry records into a new row and file; anything else resumes the
        // same row, as before.
        freshEngine();
        byte[] indexed = mp4(true);
        File recFile = new File(dir, "live.mp4");
        Files.write(recFile.toPath(), indexed);
        DownloadEntity rec = erroredRow(1801, "https://live.example/a/index.m3u8", recFile, true, true);
        GalleryPublisher.PUBLISHED.clear();
        int rb18 = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, rec), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb18);
        DownloadTask t18 = taskOf(lastRunnable());
        DownloadEntity old18 = repo.latest(1801);
        check("18a the recording's row is FINISHED with its file's size",
                old18 != null && old18.getFileStatus() == Download.FINISHED
                        && old18.getFileSize() == indexed.length && old18.getFileErrorType() == 0, String.valueOf(old18));
        check("18b its file is untouched",
                Arrays.equals(Files.readAllBytes(recFile.toPath()), indexed), "");
        check("18b2 the kept recording's length is read from its file",
                repo.durationRefreshes.contains(1801), String.valueOf(repo.durationRefreshes));
        check("18c the Retry records into a NEW row and a new file beside it",
                t18.getFileId() != 1801 && !recFile.getAbsolutePath().equals(t18.getFilePath())
                        && new File(t18.getFilePath()).getParent().equals(recFile.getParent())
                        && new File(t18.getFilePath()).getName().equals(t18.getName()),
                "id=" + t18.getFileId() + " path=" + t18.getFilePath() + " name=" + t18.getName());
        check("18d the new row starts afresh: not a recording until the strategy says so, no size",
                !t18.entity().isFileRecording() && t18.entity().getFileSize() == 0
                        && t18.entity().getFileStatus() == Download.PROGRESS, String.valueOf(t18.entity()));
        check("18e the kept recording goes to the gallery like a finished download",
                GalleryPublisher.PUBLISHED.contains(recFile.getAbsolutePath()), GalleryPublisher.PUBLISHED.toString());
        int rb18b = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, rec), 2);
        host.settle();
        check("18f a second Retry of the same (stale) copy starts nothing",
                DownloadRunnable.ALL.size() == rb18b, "runnables+" + (DownloadRunnable.ALL.size() - rb18b));
        lastRunnableOf(t18).finishNaturally();
        host.await("idle");

        // An MP4 with no index (killed before its first checkpoint) holds
        // nothing playable: recorded over on the same row.
        freshEngine();
        File noIndex = new File(dir, "noindex.mp4");
        Files.write(noIndex.toPath(), mp4(false));
        DownloadEntity rec2 = erroredRow(1802, "https://live.example/b/index.m3u8", noIndex, true, true);
        int rb18c = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, rec2), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb18c);
        DownloadTask t18c = taskOf(lastRunnable());
        check("18g a recording with no index is recorded over on the same row",
                t18c.getFileId() == 1802 && noIndex.getAbsolutePath().equals(t18c.getFilePath()),
                "id=" + t18c.getFileId() + " path=" + t18c.getFilePath());
        lastRunnableOf(t18c).finishNaturally();
        host.await("idle");

        // Another container holds media once it holds a byte (an ICY MP3).
        freshEngine();
        File ts = new File(dir, "radio.mp3");
        Files.write(ts.toPath(), new byte[]{(byte) 0xFF, (byte) 0xFB, 0x50, 0x00});
        DownloadEntity rec3 = erroredRow(1803, "https://radio.example/stream", ts, true, true);
        int rb18d = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, rec3), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb18d);
        DownloadTask t18d = taskOf(lastRunnable());
        check("18h a recorded MP3 is kept too: a new row records",
                t18d.getFileId() != 1803 && repo.latest(1803).getFileStatus() == Download.FINISHED, "");
        lastRunnableOf(t18d).finishNaturally();
        host.await("idle");

        // A download of unknown length carries file_live but is no recording:
        // its partial is resumed on the same row.
        freshEngine();
        File partial = new File(dir, "nolength.bin");
        Files.write(partial.toPath(), new byte[1000]);
        DownloadEntity unknown = erroredRow(1804, "https://cdn.example/nolength.bin", partial, true, false);
        int rb18e = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, unknown), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb18e);
        DownloadTask t18e = taskOf(lastRunnable());
        check("18i an unknown-length file (live flag, no recording) resumes on its own row",
                t18e.getFileId() == 1804 && partial.getAbsolutePath().equals(t18e.getFilePath())
                        && repo.latest(1804).getFileStatus() == Download.PROGRESS, String.valueOf(repo.latest(1804)));
        lastRunnableOf(t18e).finishNaturally();
        host.await("idle");

        // A Safe Folder recording: the new file stays in the Safe Folder, and
        // nothing goes to the gallery.
        freshEngine();
        File safeDir = new File(dir, "safe");
        safeDir.mkdirs();
        File safeRec = new File(safeDir, "vlive.mp4");
        Files.write(safeRec.toPath(), indexed);
        DownloadEntity rec5 = erroredRow(1805, "https://live.example/c/index.m3u8", safeRec, true, true);
        rec5.setFileSafe(true);
        repo.add(rec5);
        GalleryPublisher.PUBLISHED.clear();
        int rb18f = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, rec5), 1);
        waitUntil(() -> DownloadRunnable.ALL.size() > rb18f);
        DownloadTask t18f = taskOf(lastRunnable());
        check("18j a Safe Folder recording's new file stays in the Safe Folder, not in the gallery",
                new File(t18f.getFilePath()).getParent().equals(safeDir.getAbsolutePath())
                        && GalleryPublisher.PUBLISHED.isEmpty(), t18f.getFilePath() + " " + GalleryPublisher.PUBLISHED);
        lastRunnableOf(t18f).finishNaturally();
        host.await("idle");

        // A Retry of a row that is not errored (a stale copy of one finished
        // or running again) starts nothing.
        freshEngine();
        DownloadEntity done18 = erroredRow(1806, "https://cdn.example/d.mp4", new File(dir, "d18.mp4"), false, false);
        DownloadEntity stale = new DownloadEntity(done18);
        done18.setFileStatus(Download.FINISHED);
        repo.add(done18);
        int rb18g = DownloadRunnable.ALL.size();
        engine.dispatch(withEntity(IntentActions.DOWNLOAD_RESTART, stale), 1);
        check("18k a Retry of a row no longer errored starts nothing",
                host.await("idle") != null && DownloadRunnable.ALL.size() == rb18g
                        && repo.latest(1806).getFileStatus() == Download.FINISHED, "");

        // ── 14. filePathInTasks refuses the main thread ─
        final boolean[] threw = {false};
        Thread main = new Thread(() -> {
            Looper.bindMainToCurrentThread();
            try { engine.filePathInTasks("/nope"); } catch (IllegalStateException e) { threw[0] = true; }
        });
        main.start(); main.join();
        check("14a filePathInTasks throws on the main thread (it does DB IO)", threw[0], "");

        // ── 15. leak sweep ─
        int startedNotDone = 0;
        for (DownloadRunnable r : DownloadRunnable.ALL) if (r.started && !r.completed) startedNotDone++;
        check("15a every download thread that started has unwound", startedNotDone == 0, "stuck=" + startedNotDone);
        check("15b no handler exception was swallowed on the engine thread",
                Looper.UNCAUGHT.isEmpty(), Looper.UNCAUGHT.toString());
        // The service's onDestroy runs cancelAll then shutdown; every engine
        // this suite built (freshEngine per section) must end its thread, or
        // each start/idle cycle of the download service parks one more
        // HandlerThread for the life of the process.
        engine.cancelAll();
        engine.shutdown();
        check("15c shutdown ends the engine thread", awaitNoEngineThreads(WAIT_MS),
                "alive=" + liveEngineThreads());
    }

    /** An errored row the repository holds; {@code recording} is file_recording, {@code live} file_live. */
    static DownloadEntity erroredRow(int id, String url, File f, boolean live, boolean recording) {
        DownloadEntity e = new DownloadEntity();
        e.setId(id);
        e.setFileUrl(url);
        e.setFileName(f.getName());
        e.setFilePath(f.getAbsolutePath());
        e.setFileStatus(Download.ERROR);
        e.setFileErrorType(MessageHelper.IOEXCEPTION);
        e.setFilelive(live);
        e.setFileRecording(recording);
        e.setFileSize(f.length());
        repo.add(e);
        return e;
    }

    /** A minimal MP4: ftyp and mdat, then a moov when {@code index}. */
    static byte[] mp4(boolean index) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        box(out, "ftyp", new byte[]{'i', 's', 'o', 'm', 0, 0, 2, 0});
        box(out, "mdat", new byte[64]);
        if (index) {
            box(out, "moov", new byte[16]);
        }
        return out.toByteArray();
    }

    static void box(ByteArrayOutputStream out, String type, byte[] body) {
        int size = 8 + body.length;
        out.write(size >>> 24);
        out.write(size >>> 16);
        out.write(size >>> 8);
        out.write(size);
        out.write(type.getBytes(StandardCharsets.ISO_8859_1), 0, 4);
        out.write(body, 0, body.length);
    }

    static DownloadRunnable lastRunnableOf(DownloadTask t) { return t.getRunnable(); }

    static int liveEngineThreads() {
        int n = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if ("RunnableManagerArguments".equals(t.getName()) && t.isAlive()) n++;
        }
        return n;
    }

    static boolean awaitNoEngineThreads(long ms) throws InterruptedException {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            if (liveEngineThreads() == 0) return true;
            Thread.sleep(20);
        }
        return liveEngineThreads() == 0;
    }
}
