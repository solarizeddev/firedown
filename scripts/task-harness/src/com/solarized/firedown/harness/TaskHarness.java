package com.solarized.firedown.harness;

import static com.solarized.firedown.harness.W.*;

import android.app.Notification;
import android.app.Sys;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;

import com.solarized.firedown.App;
import com.solarized.firedown.Keys;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.TaskEvent;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.RestoredFileAccess;
import com.solarized.firedown.hls.AudioExtractor;
import com.solarized.firedown.hls.FakeExtractor;
import com.solarized.firedown.manager.UrlParser;
import com.solarized.firedown.manager.tasks.HarnessAccess;
import com.solarized.firedown.utils.MediaTags;
import android.os.ParcelFileDescriptor;
import com.solarized.firedown.manager.ServiceActions;
import com.solarized.firedown.manager.ItemLists;
import com.solarized.firedown.manager.tasks.TaskManager;
import com.solarized.firedown.phone.DownloadsActivity;
import com.solarized.firedown.utils.GalleryPublisher;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.LinkedHashSet;
import java.util.concurrent.TimeUnit;

/**
 * The REAL TaskManager, TaskRunnable and the three tasks, driven through
 * intents delivered by a model of ActivityManager (android.app.Sys) and
 * observed through the real TaskRepository, the recording repositories, the
 * foreground notification and the fake AudioExtractor (stub/, hls). One
 * group per JVM (run.sh).
 */
public class TaskHarness {

    static final long WAIT = 8000;

    /** Per-case bookkeeping: everything created from here on is this case's. */
    static final class Case {
        final String id;
        final int recIdx, extractorIdx, pfdIdx, crash0;
        Case(String id) {
            quiesce(WAIT);
            this.id = id;
            dirs(id);
            resetFakes();
            clearLog();
            recIdx = sys.records.size();
            extractorIdx = FakeExtractor.ALL.size();
            pfdIdx = ParcelFileDescriptor.ALL.size();
            crash0 = crashCount();
        }
        Sys.Record rec() { return recordAt(recIdx); }
        Sys.Record rec(int n) { return recordAt(recIdx + n); }
        int records() { return sys.records.size() - recIdx; }
        List<FakeExtractor.State> extractors() { return FakeExtractor.since(extractorIdx); }
        List<ParcelFileDescriptor> descriptors() { return ParcelFileDescriptor.since(pfdIdx); }
        String newCrashes() {
            List<String> all = new ArrayList<>();
            synchronized (Looper.UNCAUGHT) { all.addAll(Looper.UNCAUGHT); }
            synchronized (sys.crashes) { all.addAll(sys.crashes); }
            if (all.size() <= crash0) return "";
            String first = all.get(crash0);
            String[] lines = first.split("\n");
            return (all.size() - crash0) + " exception(s): " + lines[0] + (lines.length > 1 ? " " + lines[1].trim() : "")
                    + (lines.length > 2 ? " " + lines[2].trim() : "");
        }
        boolean clean() { return crashCount() == crash0; }

        /** The state every case must end in. */
        void endState() { endState(true); }

        /** {@code checkExceptions} false: the case asserted them itself. */
        void endState(boolean checkExceptions) {
            boolean settled = quiesce(WAIT);
            Sys.Record r = rec();
            check(id + ".in-flight-cleared", !taskRepo.isTaskInFlight(), "isTaskInFlight=" + taskRepo.isTaskInFlight());
            check(id + ".running-task-cleared", taskRepo.getRunningTask().getValue() == null,
                    "a screen opened now would show a bar for a task that ended");
            check(id + ".foreground-left", r != null && !anyForeground() && r.notification == null,
                    String.valueOf(r));
            check(id + ".wake-lock-released", !PowerManager.anyHeld(), "held=" + PowerManager.anyHeld());
            List<String> open = new ArrayList<>();
            for (ParcelFileDescriptor d : descriptors()) if (!d.closed) open.add(new File(d.path).getName());
            List<String> unclosed = new ArrayList<>();
            for (FakeExtractor.State x : extractors()) if (!x.closed) unclosed.add(x.toString());
            check(id + ".source-descriptors-and-extractors-closed", open.isEmpty() && unclosed.isEmpty(),
                    "descriptors open: " + open + ", extractors not closed: " + unclosed);
            boolean allStopped = true;
            for (int i = 0; i < records(); i++) if (!rec(i).destroyed) allStopped = false;
            check(id + ".service-stopped", settled && allStopped, records() + " instance(s): " + recordsText());
            if (checkExceptions) check(id + ".no-exception", clean(), newCrashes());
        }
        String recordsText() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < records(); i++) sb.append(rec(i)).append(' ');
            return sb.toString().trim();
        }
    }

    static Ev first(Class<? extends TaskEvent> type) {
        for (Ev e : evs()) if (type.isInstance(e.e())) return e;
        return null;
    }

    static List<Ev> all(Class<? extends TaskEvent> type) {
        List<Ev> out = new ArrayList<>();
        for (Ev e : evs()) if (type.isInstance(e.e())) out.add(e);
        return out;
    }

    static String notificationProblems(Sys.Record r, K k, Plan plan) {
        List<String> p = new ArrayList<>();
        if (r == null || r.notifications.isEmpty()) return "never went foreground";
        Notification n = r.notifications.get(0);
        if (!k.title.equals(String.valueOf(n.title))) p.add("title=" + n.title + " want " + k.title);
        // Every re-post, not just the first: tasks rename the entities they
        // are handed, and the line must not follow them mid-task.
        String text = expectedText(k, plan.entities);
        synchronized (r.notifications) {
            for (Notification each : r.notifications) {
                if (!text.equals(String.valueOf(each.text))) p.add("text=" + each.text + " want " + text);
            }
        }
        if (n.smallIcon != res("drawable", k.icon)) p.add("icon=0x" + Integer.toHexString(n.smallIcon) + " want " + k.icon);
        if (!App.DOWNLOADS_NOTIFICATION_ID.equals(n.channelId)) p.add("channel=" + n.channelId);
        if (!n.ongoing) p.add("not ongoing");
        boolean cancel = false;
        for (Notification.Action a : n.actions) {
            if (a.intent != null && "service".equals(a.intent.kind) && a.intent.intent != null
                    && CANCEL_CURRENT.equals(a.intent.intent.getAction())
                    && a.intent.intent.getComponentClass() == TaskManager.class) cancel = true;
        }
        if (!cancel) p.add("no Cancel action starting TaskManager with " + CANCEL_CURRENT);
        if (n.contentIntent == null || !"activity".equals(n.contentIntent.kind)
                || n.contentIntent.intent.getComponentClass() != DownloadsActivity.class) p.add("tap does not open DownloadsActivity");
        // The Downloads screen already in the task, never a second copy
        // stacked over whatever shows (SINGLE_TOP alone did that).
        int reuse = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP;
        if (n.contentIntent != null && (n.contentIntent.intent.getFlags() & reuse) != reuse) p.add("tap does not reuse the Downloads screen in the task (flags " + Integer.toHexString(n.contentIntent.intent.getFlags()) + ")");
        for (int t : new ArrayList<>(r.fgTypes)) if (t != k.fgType()) p.add("fgType=0x" + Integer.toHexString(t) + " want 0x" + Integer.toHexString(k.fgType()));
        return String.join("; ", new LinkedHashSetList(p));
    }

    /** The file's name for one ordinary file; the count for several, and
     *  for anything in or bound for the Safe Folder, whose names never go
     *  to the shade. */
    static String expectedText(K k, List<DownloadEntity> entities) {
        boolean secret = k.vault();
        for (DownloadEntity e : entities) if (e.isFileSafe()) secret = true;
        if (entities.size() == 1 && !secret) return entities.get(0).getFileName();
        return "downloads_group_files:" + entities.size();
    }

    /** Dedup for problem lists. */
    static final class LinkedHashSetList extends ArrayList<String> {
        LinkedHashSetList(List<String> in) { super(new LinkedHashSet<>(in)); }
    }

    static boolean sameBytes(File f, byte[] want) {
        try { return f.isFile() && Arrays.equals(Files.readAllBytes(f.toPath()), want); } catch (IOException e) { return false; }
    }

    /** "" when the success outputs are right. */
    static String successProblems(Case c, Plan p, Ev fin) {
        List<String> pr = new ArrayList<>();
        Object res = fin.result();
        switch (p.k) {
            case AUDIO -> {
                if (!(res instanceof DownloadEntity e)) { pr.add("result " + res + " is not an entity"); break; }
                pr.addAll(audioRowProblems(c, p, e, p.outputs.get(0), FakeExtractor.CFG.kind));
                File out = p.outputs.get(0);
                if (!out.isFile() || out.length() == 0) pr.add("output missing or empty");
                if (repo.added.size() != 1 || !out.getAbsolutePath().equals(repo.added.get(0).getFilePath())) pr.add("repo rows " + repo.added);
                boolean safeSource = p.entities.get(0).isFileSafe();
                boolean published = GalleryPublisher.PUBLISHED.contains(out.getAbsolutePath());
                if (published == safeSource) pr.add(safeSource ? "a Safe Folder file published to the gallery" : "not published to the gallery");
                if (!sameBytes(p.inputs.get(0), p.inputBytes.get(0))) pr.add("source removed or changed");
                List<FakeExtractor.State> st = c.extractors();
                if (st.size() != 1) { pr.add(st.size() + " extractors"); break; }
                FakeExtractor.State s = st.get(0);
                if (!Arrays.equals(p.inputBytes.get(0), s.inBytes)) pr.add("the extractor read another file than the source");
                if (!out.getAbsolutePath().equals(s.out)) pr.add("extractor output " + s.out);
                if (!s.completed) pr.add("extraction did not complete: " + s);
                if (s.openCalls != 1 || s.extractCalls != 1) pr.add("open=" + s.openCalls + " extract=" + s.extractCalls);
                File scratch = new File(cache, "audio-extract");
                if (!scratch.getAbsolutePath().equals(s.scratch) || !scratch.isDirectory()) pr.add("scratch " + s.scratch + " want " + scratch);
                DownloadEntity src = p.entities.get(0);
                Object want = MediaTags.of(src.getFileTitle(), src.getFileDescription(), out.getAbsolutePath());
                if (want == null || !want.equals(s.tags)) pr.add("tags " + s.tags + " want " + want);
                if (!"TaskManager".equals(s.extractThread)) pr.add("extracted on " + s.extractThread);
            }
            case LOCK, UNLOCK -> {
                if (!Integer.valueOf(p.outputs.size()).equals(res)) pr.add("result " + res + " want " + p.outputs.size());
                for (int i = 0; i < p.outputs.size(); i++) {
                    if (!sameBytes(p.outputs.get(i), p.inputBytes.get(i))) pr.add(p.outputs.get(i) + " missing/differs");
                    if (p.inputs.get(i).exists()) pr.add("source " + p.inputs.get(i).getName() + " still there");
                }
                if (repo.added.size() != p.outputs.size()) pr.add("repo rows " + repo.added.size());
                for (DownloadEntity e : repo.added) {
                    if (e.isFileSafe() != (p.k == K.LOCK)) pr.add("row safe=" + e.isFileSafe());
                    if (!e.getFilePath().startsWith((p.k == K.LOCK ? safe : dl).getAbsolutePath())) pr.add("row path " + e.getFilePath());
                }
                if (p.k == K.LOCK) {
                    for (File f : p.inputs) if (!GalleryPublisher.FORGOTTEN.contains(f.getAbsolutePath())) pr.add("gallery not told to forget " + f.getName());
                } else if (GalleryPublisher.PUBLISHED.size() != p.outputs.size()) {
                    pr.add("published " + GalleryPublisher.PUBLISHED.size());
                }
            }
        }
        return String.join("; ", pr);
    }

    /** "" problems when {@code e} is the new audio row a successful (or cut
     *  short) extraction writes: a NEW row copied from the source, at the
     *  output, named after it, typed by the Kind; the source row untouched. */
    static List<String> audioRowProblems(Case c, Plan p, DownloadEntity e, File out, AudioExtractor.Kind kind) {
        return audioRowProblems(c, p, e, out, kind, false);
    }

    /** {@code cutShort}: the row of a source cut short, whose length is not
     *  the video's (none); a whole extraction keeps the video's. */
    static List<String> audioRowProblems(Case c, Plan p, DownloadEntity e, File out, AudioExtractor.Kind kind, boolean cutShort) {
        List<String> pr = new ArrayList<>();
        DownloadEntity src = p.entities.get(0);
        if (!out.getAbsolutePath().equals(e.getFilePath())) pr.add("path " + e.getFilePath() + " want " + out);
        if (!out.getName().equals(e.getFileName())) pr.add("name " + e.getFileName() + " want " + out.getName());
        if (e.getFileSize() != out.length()) pr.add("size " + e.getFileSize() + " vs file " + out.length());
        if (e.getFileStatus() != Download.FINISHED) pr.add("status " + e.getFileStatus());
        if (!kind.mimeType.equals(e.getFileMimeType())) pr.add("mime " + e.getFileMimeType() + " want " + kind.mimeType);
        if (e.getId() == src.getId()) pr.add("the source row's id reused: the video's row would be replaced");
        if (e.getFileTitle() != null) pr.add("title " + e.getFileTitle());
        if (e.getFileImg() != null) pr.add("img " + e.getFileImg());
        if (e.getFileResolution() != null) pr.add("resolution " + e.getFileResolution());
        if (e.isFileSafe() != src.isFileSafe()) pr.add("safe=" + e.isFileSafe() + " source safe=" + src.isFileSafe());
        if (!String.valueOf(src.getOriginUrl()).equals(String.valueOf(e.getOriginUrl()))) pr.add("origin " + e.getOriginUrl());
        if (cutShort) {
            if (e.getDuration() != 0 || e.getDurationFormatted() != null) pr.add("a cut-short row claims the video's length "
                    + e.getDuration() + " / " + e.getDurationFormatted());
        } else if (e.getDuration() != src.getDuration()
                || !String.valueOf(src.getDurationFormatted()).equals(String.valueOf(e.getDurationFormatted()))) {
            pr.add("duration " + e.getDuration() + " / " + e.getDurationFormatted() + " want the source's " + src.getDuration());
        }
        if (!String.valueOf(src.getFileDescription()).equals(String.valueOf(e.getFileDescription()))) pr.add("description " + e.getFileDescription());
        for (DownloadEntity row : new ArrayList<>(repo.added)) {
            if (row.getId() == src.getId() || src.getFilePath().equals(row.getFilePath())) pr.add("the source row was rewritten: " + row);
        }
        return pr;
    }

    /* ── 1. happy path ─────────────────────────────────────────────────── */

    static void group1() throws Exception {
        for (K k : K.values()) happy(k, 35, false);
        happy(K.AUDIO, 34, false);
        // A Safe Folder file's name must not reach the notification: a task
        // on a vault file, and moving ONE file in or out (two show a count
        // either way).
        happy(K.AUDIO, 35, true);
        happy(K.LOCK, 35, false, 1);
        happy(K.UNLOCK, 35, false, 1);
        audioKind(AudioExtractor.Kind.MP3);
        audioKind(AudioExtractor.Kind.OPUS);
        audioNameTaken();
    }

    /** The output's extension and the row's mime are the Kind the
     *  extractor answers, never a fixed .aac / audio/aac. */
    static void audioKind(AudioExtractor.Kind kind) throws Exception {
        Case c = new Case("1k.audio." + kind.extension);
        FakeExtractor.CFG.kind = kind;
        Plan p = plan(K.AUDIO, "k", 1, 24 * 1024);
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        File out = p.outputs.get(0);
        List<String> pr = fin != null && fin.result() instanceof DownloadEntity e
                ? audioRowProblems(c, p, e, out, kind) : List.of("result " + fin);
        check(c.id + ".named-and-typed-by-kind", fin != null && fin.action() == K.AUDIO.ok && out.isFile() && pr.isEmpty(),
                String.join("; ", pr) + " " + files(dl));
        c.endState();
    }

    /** The output's name is taken, on disk and by a row (an errored
     *  download still owns its path): the next free name, asked of both. */
    static void audioNameTaken() throws Exception {
        Case c = new Case("1n.audio.name-taken");
        Plan p = plan(K.AUDIO, "nt", 1, 24 * 1024);
        File first = p.outputs.get(0);
        byte[] stranger = bytes(100);
        file(dl, first.getName(), stranger);
        String second = UrlParser.parseFilePath(first.getAbsolutePath());
        repo.owned.add(second);
        File want = new File(UrlParser.parseFilePath(second));
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        List<String> pr = fin != null && fin.result() instanceof DownloadEntity e
                ? audioRowProblems(c, p, e, want, FakeExtractor.CFG.kind) : List.of("result " + fin);
        check(c.id + ".next-free-name", fin != null && fin.action() == K.AUDIO.ok && want.isFile() && pr.isEmpty(),
                String.join("; ", pr) + " " + files(dl));
        check(c.id + ".taken-file-untouched", sameBytes(first, stranger), files(dl));
        check(c.id + ".row-owned-path-not-written", !new File(second).exists(), files(dl));
        check(c.id + ".asked-the-rows", repo.lookups.contains(second), "lookups " + repo.lookups);
        c.endState();
    }

    static void happy(K k, int sdk, boolean vaultSource) throws Exception {
        happy(k, sdk, vaultSource, 2);
    }

    static void happy(K k, int sdk, boolean vaultSource, int files) throws Exception {
        Case c = new Case("1." + k.tag + (sdk != 35 ? ".sdk" + sdk : "") + (vaultSource ? ".vault-source" : "")
                + (files != 2 ? ".files" + files : ""));
        Build.VERSION.SDK_INT = sdk;
        Plan p = plan(k, "h", files, 48 * 1024);
        if (vaultSource) for (DownloadEntity e : p.entities) e.setFileSafe(true);
        // The service-side entities renamed at the first Progress, as a task
        // changing the entities it was handed would: the notification's line
        // is the one computed when the start was accepted (M6).
        AtomicReference<Integer> renamed = new AtomicReference<>(0);
        if (k == K.AUDIO) {
            onEvent = once(e -> e instanceof TaskEvent.Progress,
                    () -> renamed.set(HarnessAccess.renameCurrentJobEntities("renamed-mid-task.mp4")));
        }
        start(p);
        boolean done = awaitFinished(1, WAIT);
        quiesce(WAIT);
        List<Ev> ev = evs();
        Ev st = first(TaskEvent.Started.class), fin = first(TaskEvent.Finished.class);
        long fins = count(Ev::finished), progress = count(Ev::progress);
        String id = c.id;
        check(id + ".events", done && st != null && fin != null && ev.indexOf(st) < ev.indexOf(fin) && fins == 1
                        && st.action() == k.ok && fin.action() == k.ok && (!k.progress || progress >= 1) && (k.progress || progress == 0),
                seq(ev));
        if (fin != null) check(id + ".result", successProblems(c, p, fin).isEmpty(), successProblems(c, p, fin) + " result=" + resultText(fin.result()));
        check(id + ".in-flight-during", st != null && st.inFlight() && fin != null && fin.inFlight(), "at Started=" + (st != null && st.inFlight()));
        check(id + ".wake-lock-during", st != null && st.wake() && fin != null && fin.wake(), "held at Started=" + (st != null && st.wake()));
        PowerManager.WakeLock wl = PowerManager.ALL.isEmpty() ? null : PowerManager.ALL.get(PowerManager.ALL.size() - 1);
        check(id + ".wake-lock-shape", wl != null && wl.flags == PowerManager.PARTIAL_WAKE_LOCK && wl.lastTimeoutMs > 0
                        && wl.lastTimeoutMs <= 6L * 3600_000L && wl.threads.stream().allMatch("TaskManager"::equals),
                wl == null ? "none" : "timeout=" + wl.lastTimeoutMs + " threads=" + new HashSet<>(wl.threads));
        Sys.Record r = c.rec();
        String np = notificationProblems(r, k, p);
        check(id + ".foreground", r != null && r.everForeground && st != null && st.fg() && np.isEmpty()
                && (k != K.AUDIO || renamed.get() == 1), np + (k == K.AUDIO ? " renamed=" + renamed.get() : ""));
        if (k.progress) {
            boolean determinate = false;
            if (r != null) synchronized (r.notifications) { for (Notification n : r.notifications) if (n.hasProgress && !n.progressIndeterminate) determinate = true; }
            check(id + ".notification-progress", determinate, r == null ? "" : r.notifications.toString());
        }
        check(id + ".stopped-by-stopSelfResult", r != null && r.destroyed && ("stopSelfResult(" + p.startId + ")").equals(r.stopReason),
                String.valueOf(r));
        c.endState();
    }

    /* ── 2. cancel mid-work ────────────────────────────────────────────── */

    static void group2() throws Exception {
        for (K k : K.values()) {
            cancelMidWork(k, false);
            cancelMidWork(k, true);
        }
        // 2e: the failures that are not a cancel, each with its own message.
        errorResult("2e.audio.no-audio-track", "task_audio_no_track", true,
                () -> FakeExtractor.CFG.refuseAtOpen = AudioExtractor.Refused.NO_AUDIO);
        errorResult("2e.audio.unsupported-codec", "task_audio_unsupported", true,
                () -> FakeExtractor.CFG.refuseAtOpen = AudioExtractor.Refused.UNSUPPORTED);
        errorResult("2e.audio.unsupported-mid-file", "task_audio_unsupported", true,
                () -> FakeExtractor.CFG.refuseAtStep = 3);
        errorResult("2e.audio.empty-track", "task_audio_no_track", true,
                () -> FakeExtractor.CFG.emptyTrack = true);
        errorResult("2e.audio.open-io-error", "task_audio_read_failed", true,
                () -> FakeExtractor.CFG.openFailure = "read failed: EIO (I/O error)");
        errorResult("2e.audio.constructor-io-error", "task_audio_read_failed", true,
                () -> FakeExtractor.CFG.constructorFailure = "bad descriptor");
        errorResult("2e.audio.read-error-before-a-sample", "task_audio_read_failed", true,
                () -> FakeExtractor.CFG.failAtStep = 1);
        // A failed write after samples is the output's: no file kept, not "cut short".
        errorResult("2e.audio.write-error-mid-file", "task_audio_failed", true, () -> {
            FakeExtractor.CFG.failAtStep = 3;
            FakeExtractor.CFG.failMessage = "write failed: EIO (I/O error)";
        });
        errorResult("2e.audio.no-space", "error_no_space_left", true, () -> {
            FakeExtractor.CFG.failAtStep = 1;
            FakeExtractor.CFG.failMessage = "write failed: ENOSPC (No space left on device)";
        });
        // 2g: the source cannot be opened (a restored file with no grant):
        // no extractor is built at all.
        errorResult("2g.audio.unreadable-source", "task_audio_read_failed", false,
                () -> RestoredFileAccess.UNREADABLE.add(new File(dl, "e.mp4").getAbsolutePath()));
        // 2i: the video's folder takes no new file (a dangling symlink at the
        // free name: exists() false, every open fails): the generic message,
        // and nothing extracted.
        errorResult("2i.audio.folder-takes-no-file", "task_audio_failed", true, () -> {
            try {
                Files.createSymbolicLink(new File(dl, "e." + FakeExtractor.CFG.kind.extension).toPath(),
                        new File(dl, "no-such-dir/x").toPath());
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        });
        // 2h: an encrypted Safe Folder file: its bytes are not the video.
        errorResult("2h.audio.encrypted-source", "task_audio_failed", false, null);
        cutShort();
    }

    /** A failure that is not a cancel: ONE Finished(ERROR) carrying the
     *  message, no output left, no row, the source as it was. {@code built}:
     *  whether an extractor is expected to exist (and be closed). */
    static void errorResult(String id, String message, boolean built, Runnable script) throws Exception {
        Case c = new Case(id);
        if (script != null) script.run();
        Plan p = plan(K.AUDIO, "e", 1, 32 * 1024);
        if (id.startsWith("2h.")) p.entities.get(0).setFileEncrypted(true);
        p.intent.putParcelableArrayListExtra(Keys.ITEM_LIST_ID, new ArrayList<>(p.entities));
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        List<Ev> fins = all(TaskEvent.Finished.class);
        Ev fin = fins.isEmpty() ? null : fins.get(0);
        check(c.id + ".one-error-result", fins.size() == 1 && fin.action() == K.AUDIO.error, seq(evs()));
        check(c.id + ".message", fin != null && Integer.valueOf(res("string", message)).equals(fin.result()),
                "result " + (fin == null ? "-" : resultText(fin.result())) + " want R.string." + message
                        + " (" + res("string", message) + ")");
        List<String> left = new ArrayList<>();
        for (File o : p.outputs) if (o.exists()) left.add(o.getName());
        check(c.id + ".partial-output-deleted", left.isEmpty() && repo.added.isEmpty() && GalleryPublisher.PUBLISHED.isEmpty(),
                "left " + left + " rows " + repo.added.size() + " published " + GalleryPublisher.PUBLISHED);
        check(c.id + ".source-intact", sameBytes(p.inputs.get(0), p.inputBytes.get(0)), files(dl));
        List<FakeExtractor.State> st = c.extractors();
        check(c.id + ".extractor", built ? st.size() <= 1 : st.isEmpty(), st.toString());
        if (id.startsWith("2i.")) {
            check(c.id + ".nothing-extracted", st.size() == 1 && st.get(0).extractCalls == 0, st.toString());
        }
        c.endState();
    }

    /** The source ends inside its data after some audio was written: the
     *  output is kept and listed (it plays), and the failure is said, ONE
     *  Finished(ERROR) with task_audio_cut_short, no success event. */
    static void cutShort() throws Exception {
        Case c = new Case("2f.audio.cut-short");
        FakeExtractor.CFG.failAtStep = 4;
        Plan p = plan(K.AUDIO, "cs", 1, 32 * 1024);
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        List<Ev> fins = all(TaskEvent.Finished.class);
        Ev fin = fins.isEmpty() ? null : fins.get(0);
        check(c.id + ".one-error-result", fins.size() == 1 && fin.action() == K.AUDIO.error, seq(evs()));
        check(c.id + ".message", fin != null && Integer.valueOf(res("string", "task_audio_cut_short")).equals(fin.result()),
                "result " + (fin == null ? "-" : resultText(fin.result())));
        File out = p.outputs.get(0);
        List<FakeExtractor.State> st = c.extractors();
        check(c.id + ".extractor-cut-short", st.size() == 1 && st.get(0).cutShort && !st.get(0).completed, st.toString());
        check(c.id + ".output-kept", out.isFile() && out.length() > 0, files(dl));
        List<String> pr = repo.added.size() == 1 ? audioRowProblems(c, p, repo.added.get(0), out, FakeExtractor.CFG.kind, true)
                : List.of(repo.added.size() + " rows: " + repo.added);
        check(c.id + ".row-inserted", pr.isEmpty(), String.join("; ", pr));
        check(c.id + ".published", GalleryPublisher.PUBLISHED.contains(out.getAbsolutePath()), GalleryPublisher.PUBLISHED.toString());
        check(c.id + ".source-intact", sameBytes(p.inputs.get(0), p.inputBytes.get(0)), files(dl));
        c.endState();
    }

    static void longWork() {
        FakeExtractor.CFG.steps = 200; FakeExtractor.CFG.stepMs = 10;
    }

    static void cancelMidWork(K k, boolean viaNotification) throws Exception {
        Case c = new Case("2." + k.tag + (viaNotification ? ".notification-cancel" : ".own-cancel"));
        longWork();
        Plan p = plan(k, "c", 2, 96 * 1024);
        AtomicLong cancelAt = new AtomicLong();
        AtomicReference<List<String>> fdsAtCancel = new AtomicReference<>(List.of());
        Runnable cancel = () -> {
            cancelAt.set(cancelAndWait(k.cancel, viaNotification));
        };
        onEvent = once(e -> e instanceof TaskEvent.Progress, cancel);
        start(p);
        boolean done = awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        long ms = fin != null && cancelAt.get() > 0 ? (fin.t() - cancelAt.get()) / 1_000_000L : -1;
        String id = c.id;
        if (k.vault()) {
            check(id + ".result-action", fin != null && fin.action() == k.ok, fin + " (vault tasks have no cancel result)");
            check(id + ".reports-no-file-done", fin != null && Integer.valueOf(0).equals(fin.result()),
                    "Finished count=" + (fin == null ? "-" : fin.result()) + ", files moved: "
                            + p.outputs.stream().filter(File::exists).count());
        } else {
            check(id + ".result", done && fin != null && fin.action() == k.cancelled, fin + " via " + lastCancelRoute);
        }
        check(id + ".prompt", fin != null && cancelAt.get() > 0 && ms >= 0 && ms < 1500, ms + " ms from cancel to Finished");
        if (viaNotification) check(id + ".sent-by-the-notification-action", "notification".equals(lastCancelRoute), lastCancelRoute);
        List<String> left = new ArrayList<>();
        for (File o : p.outputs) if (o.exists()) left.add(o.getName());
        check(id + ".partial-output-deleted", left.isEmpty(), "left: " + left + " dl=" + files(dl) + " safe=" + files(safe));
        boolean sources = true;
        for (File in : p.inputs) if (!in.isFile()) sources = false;
        check(id + ".sources-intact", sources, "dl=" + files(dl) + " safe=" + files(safe));
        check(id + ".no-row-written", repo.added.isEmpty(), repo.added.toString());
        if (k == K.AUDIO) {
            List<FakeExtractor.State> st = c.extractors();
            boolean ok = st.size() == 1 && st.get(0).stopCalls >= 1 && st.get(0).sawStop && !st.get(0).completed
                    && st.get(0).closed;
            check(id + ".extractor-stopped-and-closed", ok, st.toString());
        }
        List<String> fds = fdsUnder(new File(dl.getParentFile().getParentFile(), ""));
        check(id + ".no-open-file-descriptors", fds.isEmpty(), "open: " + fds);
        c.endState();
    }

    /* ── 3. cancel in the windows before the work starts ────────────────── */

    static void group3() throws Exception {
        for (K k : K.values()) cancelBeforeRun(k);
        for (K k : K.values()) cancelAtStarted(k);
        cancelInExtractor(K.AUDIO, false);
        cancelInExtractor(K.AUDIO, true);
        for (K k : K.values()) emptyList(k);
    }

    /** A start with no entities: the task returns at once and run() still
     *  calls stop() (AudioEncodeTask.stop() must not touch a null extractor). */
    static void emptyList(K k) throws Exception {
        Case c = new Case("3d." + k.tag + ".empty-list");
        Intent i = new Intent(ctx, TaskManager.class).setAction(k.start);
        i.putParcelableArrayListExtra(Keys.ITEM_LIST_ID, new ArrayList<DownloadEntity>());
        sys.startService(i, false);
        quiesce(WAIT);
        check(c.id + ".no-exception", c.clean(), c.newCrashes());
        if (!evs().isEmpty()) info(c.id, "events: " + seq(evs()));
        c.endState(false);
    }

    static boolean endedCancelled(K k, Ev fin) {
        if (fin == null) return false;
        if (k.vault()) return fin.action() == k.ok && Integer.valueOf(0).equals(fin.result());
        return fin.action() == k.cancelled;
    }

    /** "" when nothing of the task's work was done. */
    static String workDone(Case c, Plan p) {
        List<String> w = new ArrayList<>();
        for (FakeExtractor.State s : c.extractors()) if (s.completed || s.stepsDone > 0 || s.extractCalls > 0) w.add("extractor ran " + s.stepsDone + " step(s), completed=" + s.completed);
        for (File o : p.outputs) if (o.exists()) w.add(o.getName() + " written");
        for (File in : p.inputs) if (!in.exists()) w.add(in.getName() + " moved");
        if (!repo.added.isEmpty()) w.add(repo.added.size() + " row(s)");
        return String.join("; ", w);
    }

    /** The window between "this is the current task" and run(): the cancel
     *  lands while runJob takes the wake lock. */
    static void cancelBeforeRun(K k) throws Exception {
        Case c = new Case("3a." + k.tag);
        longWork();
        Plan p = plan(k, "w", 1, 64 * 1024);
        PowerManager.onAcquire = wl -> {
            PowerManager.onAcquire = null;
            cancelAndWait(k.cancel, false);
        };
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        check(c.id + ".ends-cancelled", endedCancelled(k, fin), seq(evs()));
        String w = workDone(c, p);
        check(c.id + ".not-run-to-completion", w.isEmpty(), w);
        c.endState();
    }

    /** Before the extractor exists: AudioEncodeTask.stop() must not touch
     *  its null field (the NPE shipped once, with the FFmpeg encoder). */
    static void cancelAtStarted(K k) throws Exception {
        Case c = new Case("3b." + k.tag);
        longWork();
        Plan p = plan(k, "s", 1, 64 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Started, () -> cancelAndWait(k.cancel, false));
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        check(c.id + ".no-exception-on-stop", c.clean(), c.newCrashes());
        check(c.id + ".ends-cancelled", endedCancelled(k, fin), seq(evs()));
        check(c.id + ".no-extraction", c.extractors().isEmpty() || workDone(c, p).isEmpty(), c.extractors().toString());
        c.endState(false);
    }

    /** The cancel lands while the task builds its extractor ({@code inOpen}
     *  false: inside AudioExtractor's constructor, the task's isStopped()
     *  check already passed and its field still null, so stop() has nothing
     *  to stop and the task must see the flag right after storing it), or
     *  while the extractor reads the file up to its format ({@code inOpen}
     *  true: the field is set, stop() reaches the extractor, open() throws
     *  InterruptedIOException). */
    static void cancelInExtractor(K k, boolean inOpen) throws Exception {
        Case c = new Case("3c." + k.tag + (inOpen ? ".in-open" : ".in-constructor"));
        FakeExtractor.Config cfg = FakeExtractor.CFG;
        cfg.steps = 100; cfg.stepMs = 10;
        Plan p = plan(k, "n", 1, 64 * 1024);
        AtomicLong cancelAt = new AtomicLong();
        Runnable hook = () -> {
            cfg.onInit = null;
            cfg.onOpen = null;
            cancelAt.set(cancelAndWait(k.cancel, false));
        };
        if (inOpen) cfg.onOpen = hook;
        else cfg.onInit = hook;
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        long ms = fin != null && cancelAt.get() > 0 ? (fin.t() - cancelAt.get()) / 1_000_000L : -1;
        List<FakeExtractor.State> st = c.extractors();
        check(c.id + ".ends-cancelled", endedCancelled(k, fin) && count(Ev::finished) == 1, seq(evs()));
        check(c.id + ".output-deleted", !p.outputs.get(0).exists(), files(dl));
        check(c.id + ".extraction-skipped", st.size() == 1 && st.get(0).extractCalls == 0 && st.get(0).stepsDone == 0,
                st + " (the whole " + cfg.steps * cfg.stepMs + " ms extraction ran after the cancel)");
        if (inOpen) {
            check(c.id + ".stop-reaches-the-extractor", st.size() == 1 && st.get(0).stopCalls >= 1 && st.get(0).sawStop, st.toString());
        }
        check(c.id + ".no-row", repo.added.isEmpty(), repo.added.toString());
        check(c.id + ".prompt", ms >= 0 && ms < 300, ms + " ms from cancel to Finished");
        c.endState();
    }

    /* ── 4. input snapshots ────────────────────────────────────────────── */

    static void group4() throws Exception {
        snapshotAudio();
        snapshotLock();
        snapshotMidCopy();
        cancelStopsCurrentNotQueued();
    }

    /** Runs on the worker as runJob takes the wake lock: the second start is
     *  accepted after the first is the current task and before it reads its
     *  file list. */
    static void startOnAcquire(Plan second) {
        PowerManager.onAcquire = wl -> {
            PowerManager.onAcquire = null;
            start(second);
            try { sys.awaitMainIdle(3000); } catch (InterruptedException ignored) { }
        };
    }

    static void snapshotAudio() throws Exception {
        Case c = new Case("4a.audio");
        Plan a = plan(K.AUDIO, "snapA", 1, 32 * 1024);
        Plan b = plan(K.AUDIO, "snapB", 1, 32 * 1024);
        startOnAcquire(b);
        start(a);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        List<FakeExtractor.State> st = c.extractors();
        FakeExtractor.State sa = st.size() > 0 ? st.get(0) : null, sb = st.size() > 1 ? st.get(1) : null;
        check(c.id + ".A-own-input", sa != null && Arrays.equals(a.inputBytes.get(0), sa.inBytes)
                        && a.outputs.get(0).getAbsolutePath().equals(sa.out),
                sa == null ? "no extractor" : "A read " + inputName(sa, a, b) + " -> " + sa.out);
        check(c.id + ".B-own-input", sb != null && Arrays.equals(b.inputBytes.get(0), sb.inBytes)
                        && b.outputs.get(0).getAbsolutePath().equals(sb.out),
                sb == null ? "no extractor" : "B read " + inputName(sb, a, b) + " -> " + sb.out);
        List<Ev> fins = all(TaskEvent.Finished.class);
        check(c.id + ".each-result-its-own", fins.size() == 2
                        && fins.get(0).result() instanceof DownloadEntity ea && ea.getFilePath().equals(a.outputs.get(0).getAbsolutePath())
                        && fins.get(1).result() instanceof DownloadEntity eb && eb.getFilePath().equals(b.outputs.get(0).getAbsolutePath())
                        && a.outputs.get(0).isFile() && b.outputs.get(0).isFile(),
                seq(evs()));
        c.endState();
    }

    /** Which plan's source an extractor read (it gets a channel, no path). */
    static String inputName(FakeExtractor.State s, Plan... plans) {
        for (Plan p : plans) if (Arrays.equals(p.inputBytes.get(0), s.inBytes)) return p.inputs.get(0).getName();
        return s.inBytes == null ? "nothing" : "an unknown file";
    }

    static String movedText(Plan p) {
        long in = p.inputs.stream().filter(File::exists).count();
        long out = p.outputs.stream().filter(File::isFile).count();
        return p.tag + ": " + out + "/" + p.outputs.size() + " moved, " + in + " source(s) left";
    }

    static boolean allMoved(Plan p) {
        for (int i = 0; i < p.outputs.size(); i++) {
            if (!sameBytes(p.outputs.get(i), p.inputBytes.get(i)) || p.inputs.get(i).exists()) return false;
        }
        return true;
    }

    static void snapshotLock() throws Exception {
        Case c = new Case("4b.lock");
        Plan a = plan(K.LOCK, "lA", 2, 32 * 1024);
        Plan b = plan(K.LOCK, "lB", 1, 32 * 1024);
        startOnAcquire(b);
        start(a);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        List<Ev> fins = all(TaskEvent.Finished.class);
        check(c.id + ".A-locks-its-own-files", fins.size() == 2 && Integer.valueOf(2).equals(fins.get(0).result()) && allMoved(a),
                seq(evs()) + "; " + movedText(a));
        check(c.id + ".B-locks-its-own-file", fins.size() == 2 && Integer.valueOf(1).equals(fins.get(1).result()) && allMoved(b),
                seq(evs()) + "; " + movedText(b));
        c.endState();
    }

    /** The second start while the first already copies. */
    static void snapshotMidCopy() throws Exception {
        Case c = new Case("4c.unlock");
        Plan a = plan(K.UNLOCK, "uA", 2, 96 * 1024);
        Plan b = plan(K.UNLOCK, "uB", 1, 32 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> {
            start(b);
            try { sys.awaitMainIdle(3000); } catch (InterruptedException ignored) { }
        });
        start(a);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        List<Ev> fins = all(TaskEvent.Finished.class);
        check(c.id + ".each-unlocks-its-own-files", fins.size() == 2 && Integer.valueOf(2).equals(fins.get(0).result())
                        && Integer.valueOf(1).equals(fins.get(1).result()) && allMoved(a) && allMoved(b),
                seq(evs()) + "; " + movedText(a) + "; " + movedText(b));
        c.endState();
    }

    static void cancelStopsCurrentNotQueued() throws Exception {
        Case c = new Case("4d.audio");
        FakeExtractor.CFG.steps = 100; FakeExtractor.CFG.stepMs = 10;
        Plan a = plan(K.AUDIO, "qA", 1, 32 * 1024);
        Plan b = plan(K.AUDIO, "qB", 1, 32 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> cancelAndWait(K.AUDIO.cancel, false));
        start(a);
        start(b);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        List<Ev> fins = all(TaskEvent.Finished.class);
        check(c.id + ".cancel-stops-the-running-task", fins.size() >= 1 && fins.get(0).action() == ServiceActions.CANCEL_AUDIO_ENCODE, seq(evs()));
        boolean bOk = fins.size() == 2 && fins.get(1).action() == ServiceActions.AUDIO_ENCODE
                && fins.get(1).result() instanceof DownloadEntity e && e.getFilePath().equals(b.outputs.get(0).getAbsolutePath());
        List<FakeExtractor.State> st = c.extractors();
        FakeExtractor.State sb = st.size() > 1 ? st.get(1) : null;
        check(c.id + ".queued-task-runs-with-its-own-inputs", bOk && sb != null && Arrays.equals(b.inputBytes.get(0), sb.inBytes) && sb.completed,
                seq(evs()) + " B extractor=" + sb);
        check(c.id + ".cancelled-output-deleted", !a.outputs.get(0).exists() && a.inputs.get(0).isFile(), files(dl));
        c.endState();
    }

    /* ── 5. the orphan scenarios ───────────────────────────────────────── */

    static void group5() throws Exception {
        systemDestroysRunningService();
        secondInstanceCancels(false);
        secondInstanceCancels(true);
        newInstanceWhileOldTaskUnwinds();
    }

    /** S1 (a plain started service: its startForeground was refused) is
     *  destroyed by the system while its task is still in a step it cannot
     *  be interrupted in (building the extractor). The user taps a new
     *  task: Android creates S2. S2's onStartCommand sees the old runnable
     *  still current; that runnable's notification died with S1, so S2 must
     *  ask for the foreground now, while the app is on screen, and not only
     *  from the worker after the old task unwinds, when the user has left. */
    static void newInstanceWhileOldTaskUnwinds() throws Exception {
        Case c = new Case("5d.audio-then-lock");
        sys.refuseForeground = -1;
        Plan a = plan(K.AUDIO, "uA", 1, 32 * 1024);
        Plan b = plan(K.LOCK, "uB", 1, 32 * 1024);
        FakeExtractor.CFG.onInit = () -> {
            FakeExtractor.CFG.onInit = null;
            sys.systemStop(c.rec());
            try { sys.awaitMainIdle(3000); } catch (InterruptedException ignored) { }
            sys.refuseForeground = 0;       // the app is on screen: S2 may go foreground
            start(b);
            try { sys.awaitMainIdle(3000); } catch (InterruptedException ignored) { }
            sys.appInBackground = true;     // the user leaves while the old task unwinds
        };
        start(a);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        Sys.Record s2 = c.rec(1);
        List<Ev> fins = all(TaskEvent.Finished.class);
        check(c.id + ".new-task-completes", fins.size() == 2 && fins.get(1).action() == ServiceActions.ENCRYPTION
                && Integer.valueOf(1).equals(fins.get(1).result()), seq(evs()));
        check(c.id + ".new-instance-goes-foreground-while-the-app-is-on-screen", s2 != null && s2.everForeground,
                s2 == null ? "no second instance" : "S2 startForeground calls from " + s2.fgThreads + ", refused " + s2.refusedForegroundCalls + "x"
                        + (s2.everForeground ? "" : ": it never asked while the app was on screen, and ran as a plain background service (Android stops those about a minute after the app leaves)"));
        c.endState();
        sys.appInBackground = false;
    }

    static void systemDestroysRunningService() throws Exception {
        Case c = new Case("5a.audio");
        longWork();
        sys.refuseForeground = -1; // a plain started service: what Android stops in the background
        Plan a = plan(K.AUDIO, "oA", 1, 32 * 1024);
        Plan b = plan(K.LOCK, "oB", 1, 32 * 1024);
        AtomicLong destroyedAt = new AtomicLong();
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> {
            sys.systemStop(c.rec());
            try { sys.awaitMainIdle(3000); } catch (InterruptedException ignored) { }
            destroyedAt.set(System.nanoTime());
        });
        start(a);
        start(b);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        long ms = fin != null && destroyedAt.get() > 0 ? (fin.t() - destroyedAt.get()) / 1_000_000L : -1;
        check(c.id + ".task-ends-with-the-service", fin != null && fin.action() == ServiceActions.CANCEL_AUDIO_ENCODE && ms >= 0 && ms < 1500,
                fin + " " + ms + " ms after onDestroy");
        check(c.id + ".output-deleted", !a.outputs.get(0).exists(), files(dl));
        long started = count(Ev::started);
        info(c.id, "the start queued behind it on the destroyed instance (" + K.LOCK.tag + "): "
                + (started == 1 ? "skipped, with no Started or Finished event and no notification (the user's request vanishes silently)" : "ran: " + seq(evs())));
        check(c.id + ".queued-start-not-run-on-dead-instance", started == 1 && !b.outputs.get(0).exists() && b.inputs.get(0).isFile(), seq(evs()));
        Sys.Record r = c.rec();
        info(c.id, "after onDestroy the worker still called stopSelfResult on the dead instance: " + (r == null ? "-" : r.stopSelfCalls)
                + "; startForeground on it ignored " + (r == null ? 0 : r.deadServiceCalls) + "x");
        c.endState();
        // The next start gets a new instance and the same single worker.
        Case c2 = new Case("5a.next-start");
        Plan d = plan(K.AUDIO, "oD", 1, 32 * 1024);
        start(d);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev f2 = first(TaskEvent.Finished.class);
        long workers = HandlerThread.ALL.stream().filter(t -> "TaskManager".equals(t.getName())).count();
        check(c2.id + ".runs-on-a-new-instance", f2 != null && f2.action() == ServiceActions.AUDIO_ENCODE && c2.records() == 1 && workers == 1,
                f2 + " instances=" + c2.records() + " workers=" + workers);
        c2.endState();
    }

    static void secondInstanceCancels(boolean viaNotification) throws Exception {
        Case c = new Case("5" + (viaNotification ? "c" : "b") + ".audio");
        longWork();
        Plan a = plan(K.AUDIO, "iA", 1, 32 * 1024);
        AtomicLong cancelAt = new AtomicLong();
        AtomicReference<String> how = new AtomicReference<>("");
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> {
            Sys.Record s2 = sys.forceNewInstance();
            try { s2.created.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            if (viaNotification) how.set(cancelViaNotification());
            else sys.startService(cancelIntent(K.AUDIO.cancel), false);
            try { sys.awaitMainIdle(3000); } catch (InterruptedException ignored) { }
            cancelAt.set(System.nanoTime());
        });
        start(a);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        long ms = fin != null && cancelAt.get() > 0 ? (fin.t() - cancelAt.get()) / 1_000_000L : -1;
        Sys.Record s1 = c.rec(0), s2 = c.rec(1);
        check(c.id + ".second-instance-cancel-stops-task",
                fin != null && fin.action() == ServiceActions.CANCEL_AUDIO_ENCODE && ms >= 0 && ms < 1500,
                fin + " " + ms + " ms after the cancel reached S2" + (viaNotification ? " via " + how.get() : ""));
        check(c.id + ".second-instance-stops-itself", s2 != null && s2.destroyed && s2.stopReason != null && s2.stopReason.startsWith("stopSelfResult"),
                String.valueOf(s2));
        check(c.id + ".first-instance-stops-after-the-task", s1 != null && s1.destroyed && s1.stopReason != null && s1.stopReason.startsWith("stopSelfResult"),
                String.valueOf(s1));
        c.endState();
    }

    /* ── 6. the daily foreground-service timeout ───────────────────────── */

    static void group6() throws Exception {
        timeout(35);
        timeout(34);
        timeoutWithQueued();
    }

    static void timeout(int sdk) throws Exception {
        Case c = new Case("6a.sdk" + sdk);
        Build.VERSION.SDK_INT = sdk;
        longWork();
        Plan a = plan(K.AUDIO, "tA", 1, 32 * 1024);
        AtomicLong at = new AtomicLong();
        AtomicReference<String> after = new AtomicReference<>("");
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> {
            try {
                boolean ran = sys.timeout(c.rec(), K.AUDIO.fgType(), 3000);
                Sys.Record r = c.rec();
                after.set("ran=" + ran + " fg=" + r.foreground + " stopping=" + r.stopping);
            } catch (InterruptedException ignored) { }
            at.set(System.nanoTime());
        });
        start(a);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        long ms = fin != null && at.get() > 0 ? (fin.t() - at.get()) / 1_000_000L : -1;
        check(c.id + ".onTimeout-leaves-foreground-at-once", after.get().contains("fg=false"), after.get());
        check(c.id + ".onTimeout-stops-service", after.get().contains("stopping=true") && c.rec().destroyed, after.get() + " " + c.rec());
        check(c.id + ".task-stopped", fin != null && fin.action() == ServiceActions.CANCEL_AUDIO_ENCODE && ms >= 0 && ms < 1500, fin + " " + ms + " ms");
        check(c.id + ".output-deleted", !a.outputs.get(0).exists(), files(dl));
        c.endState();
        Case c2 = new Case("6b.sdk" + sdk + ".after-timeout");
        Build.VERSION.SDK_INT = sdk;
        Plan d = plan(K.AUDIO, "tD", 1, 32 * 1024);
        start(d);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev f2 = first(TaskEvent.Finished.class);
        check(c2.id + ".next-task-runs", f2 != null && f2.action() == ServiceActions.AUDIO_ENCODE, String.valueOf(f2));
        c2.endState();
    }

    static void timeoutWithQueued() throws Exception {
        Case c = new Case("6c.queued");
        longWork();
        Plan a = plan(K.AUDIO, "qA", 1, 32 * 1024);
        Plan b = plan(K.LOCK, "qB", 1, 32 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> {
            try { sys.timeout(c.rec(), K.AUDIO.fgType(), 3000); } catch (InterruptedException ignored) { }
        });
        start(a);
        start(b);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        long started = count(Ev::started);
        info(c.id, "a lock queued behind a task stopped by onTimeout: " + (started == 1
                ? "dropped (the instance is destroyed), no Started/Finished event; the file stays unlocked and the user is not told"
                : "ran: " + seq(evs())));
        check(c.id + ".queued-files-untouched", b.inputs.get(0).isFile() || b.outputs.get(0).isFile(), files(dl) + files(safe));
        c.endState();
    }

    /* ── 7. startForeground refused ────────────────────────────────────── */

    static void group7() throws Exception {
        refused(-1, "7a.refused-always");
        refused(1, "7b.refused-at-start");
        backgroundMidTask();
        backgroundWithQueued();
    }

    static void refused(int refuse, String name) throws Exception {
        Case c = new Case(name);
        sys.refuseForeground = refuse;
        Plan p = plan(K.AUDIO, "r", 1, 32 * 1024);
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        check(c.id + ".task-completes", fin != null && fin.action() == ServiceActions.AUDIO_ENCODE && p.outputs.get(0).isFile(), seq(evs()));
        Sys.Record r = c.rec();
        if (refuse < 0) {
            check(c.id + ".never-foreground", r != null && !r.everForeground && r.refusedForegroundCalls >= 1,
                    r == null ? "-" : "refused " + r.refusedForegroundCalls + "x");
        } else {
            boolean fromWorker = r != null && r.fgThreads.contains("TaskManager") && r.everForeground;
            check(c.id + ".foreground-from-the-worker", fromWorker, r == null ? "-" : "threads " + r.fgThreads + " refused=" + r.refusedForegroundCalls);
        }
        c.endState();
    }

    static void backgroundMidTask() throws Exception {
        Case c = new Case("7c.background-mid-task");
        FakeExtractor.CFG.steps = 40; FakeExtractor.CFG.stepMs = 10;
        Plan p = plan(K.AUDIO, "bg", 1, 32 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> sys.appInBackground = true);
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Sys.Record r = c.rec();
        Ev fin = first(TaskEvent.Finished.class);
        check(c.id + ".task-completes", fin != null && fin.action() == ServiceActions.AUDIO_ENCODE, seq(evs()));
        check(c.id + ".no-refused-update", r != null && r.refusedForegroundCalls == 0, r == null ? "-" : "refused=" + r.refusedForegroundCalls);
        c.endState();
        sys.appInBackground = false;
    }

    static void backgroundWithQueued() throws Exception {
        Case c = new Case("7d.background-queued");
        FakeExtractor.CFG.steps = 40; FakeExtractor.CFG.stepMs = 10;
        Plan a = plan(K.AUDIO, "bA", 1, 32 * 1024);
        Plan b = plan(K.LOCK, "bB", 1, 32 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> sys.appInBackground = true);
        start(a);
        start(b);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        Sys.Record r = c.rec();
        List<Ev> fins = all(TaskEvent.Finished.class);
        Ev bStart = null;
        for (Ev e : evs()) if (e.started() && e.action() == ServiceActions.ENCRYPTION) bStart = e;
        check(c.id + ".queued-task-runs-foreground-from-background",
                fins.size() == 2 && fins.get(1).action() == ServiceActions.ENCRYPTION && bStart != null && bStart.fg()
                        && r != null && r.refusedForegroundCalls == 0,
                seq(evs()) + " refused=" + (r == null ? "-" : r.refusedForegroundCalls));
        c.endState();
        sys.appInBackground = false;
    }

    /* ── 8. service lifetime ───────────────────────────────────────────── */

    static void group8() throws Exception {
        startWhileFinishing();
        idleIntent("8b.cancel-idle", cancelIntent(CANCEL_CURRENT));
        idleIntent("8c.own-cancel-idle", cancelIntent(K.LOCK.cancel));
        idleIntent("8d.null-intent", null);
        idleIntent("8e.unknown-action", cancelIntent("com.example.NOT_A_TASK_ACTION"));
        otherIntentDuringTask();
        twoStarts();
        crossCancel();
    }

    static void crossCancel() throws Exception {
        Case c = new Case("8h.cross-cancel");
        FakeExtractor.CFG.steps = 50; FakeExtractor.CFG.stepMs = 10;
        Plan a = plan(K.AUDIO, "x", 1, 32 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> cancelAndWait(K.LOCK.cancel, false));
        start(a);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        // A task's own Cancel stops only its kind of task; the notification's
        // CANCEL_CURRENT is the one that stops whatever runs (group 2).
        check(c.id + ".other-kind-cancel-leaves-the-task-running",
                fin != null && fin.action() == ServiceActions.AUDIO_ENCODE, seq(evs()));
        c.endState();
    }

    static void startWhileFinishing() throws Exception {
        Case c = new Case("8a.start-while-finishing");
        Plan a = plan(K.AUDIO, "fa", 1, 32 * 1024);
        Plan b = plan(K.AUDIO, "fb", 1, 32 * 1024);
        AtomicReference<CountDownLatch> hold = new AtomicReference<>();
        onEvent = once(e -> e instanceof TaskEvent.Finished, () -> {
            try { hold.set(sys.holdMain()); } catch (InterruptedException ignored) { }
            start(b); // startId handed out now; onStartCommand waits behind the held main thread
        });
        start(a);
        Sys.Record r = null;
        boolean kept = waitUntil(() -> c.rec() != null && !c.rec().stopSelfCalls.isEmpty(), WAIT);
        r = c.rec();
        String calls = r == null ? "-" : r.stopSelfCalls.toString();
        boolean stoppingBeforeB = r != null && r.stopping;
        if (hold.get() != null) hold.get().countDown();
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        check(c.id + ".older-startId-does-not-stop", kept && !stoppingBeforeB && calls.contains(a.startId + ":kept"), calls);
        List<Ev> fins = all(TaskEvent.Finished.class);
        check(c.id + ".queued-start-runs-on-the-same-instance", fins.size() == 2 && fins.get(1).action() == ServiceActions.AUDIO_ENCODE && c.records() == 1,
                seq(evs()) + " instances=" + c.records());
        check(c.id + ".stops-on-the-newest-startId", r != null && r.destroyed && ("stopSelfResult(" + b.startId + ")").equals(r.stopReason), String.valueOf(r));
        c.endState();
    }

    static void idleIntent(String name, Intent intent) throws Exception {
        Case c = new Case(name);
        if (intent == null) sys.startNull();
        else sys.startService(intent, false);
        quiesce(WAIT);
        Sys.Record r = c.rec();
        check(c.id + ".stops-the-service", r != null && r.destroyed && !r.everForeground && evs().isEmpty(),
                String.valueOf(r) + " events=" + seq(evs()));
        c.endState();
    }

    static void otherIntentDuringTask() throws Exception {
        Case c = new Case("8f.other-intent-during-task");
        FakeExtractor.CFG.steps = 30; FakeExtractor.CFG.stepMs = 10;
        Plan a = plan(K.AUDIO, "oi", 1, 32 * 1024);
        AtomicReference<String> state = new AtomicReference<>("");
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> {
            sys.startService(cancelIntent("com.example.NOT_A_TASK_ACTION"), false);
            sys.startNull();
            try { sys.awaitMainIdle(3000); } catch (InterruptedException ignored) { }
            Sys.Record r = c.rec();
            state.set("stopping=" + r.stopping + " fg=" + r.foreground);
        });
        start(a);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        check(c.id + ".service-kept-while-task-runs", state.get().equals("stopping=false fg=true"), state.get());
        check(c.id + ".task-completes", fin != null && fin.action() == ServiceActions.AUDIO_ENCODE, seq(evs()));
        c.endState();
    }

    static void twoStarts() throws Exception {
        Case c = new Case("8g.two-starts");
        Plan a = plan(K.LOCK, "ta", 1, 32 * 1024);
        Plan b = plan(K.UNLOCK, "tb", 1, 32 * 1024);
        start(a);
        start(b);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        Sys.Record r = c.rec();
        List<Ev> fins = all(TaskEvent.Finished.class);
        long stops = r == null ? 0 : r.stopSelfCalls.stream().filter(s -> s.contains(":stopped")).count();
        check(c.id + ".both-run-one-stop", fins.size() == 2 && fins.get(0).action() == ServiceActions.ENCRYPTION
                        && fins.get(1).action() == ServiceActions.DECRYPTION && c.records() == 1 && stops == 1
                        && ("stopSelfResult(" + b.startId + ")").equals(r.stopReason),
                seq(evs()) + " stopSelf=" + (r == null ? "-" : r.stopSelfCalls));
        c.endState();
    }

    /* ── 11. what the UI receives, and hostile inputs ──────────────────── */

    static void group11() throws Exception {
        startedReachesUi();
        finishedReachesUi();
        nullEntity();
        lockMissingSource();
        lockManyByToken();
        readErrorMidCopy(K.LOCK);
        readErrorMidCopy(K.UNLOCK);
        runningTask();
    }

    /** The running task a screen reads when it comes up mid-task (the app
     *  left and reopened). Sent mid-task: the Cancelled the browser posts
     *  when Downloads closes, which is not the task's. */
    static void runningTask() throws Exception {
        Case c = new Case("11g.audio-running-task");
        FakeExtractor.CFG.steps = 30; FakeExtractor.CFG.stepMs = 10;
        Plan p = plan(K.AUDIO, "rt", 1, 32 * 1024);
        timeline.clear();
        onEvent = once(e -> e instanceof TaskEvent.Progress, () -> taskRepo.sendEvent(new TaskEvent.Cancelled()));
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        List<String> t;
        synchronized (timeline) { t = new ArrayList<>(timeline); }
        String text = String.join(" ", t);
        int finished = t.indexOf("ev:Finished");
        int cancelled = t.indexOf("ev:Cancelled");
        int firstRun = -1;
        for (int i = 0; i < t.size(); i++) if (t.get(i).startsWith("run:AUDIO_ENCODE:")) { firstRun = i; break; }
        check(c.id + ".running-during", firstRun >= 0 && (finished < 0 || firstRun < finished), text);
        boolean kept = cancelled >= 0 && finished > cancelled && !t.subList(cancelled, finished).contains("run:null");
        check(c.id + ".ui-cancelled-keeps-it", kept, text);
        int lastNull = t.lastIndexOf("run:null");
        check(c.id + ".gone-after-finished", finished >= 0 && lastNull > finished, text);
        c.endState();
    }

    /** A read that fails after the open (a bad sector, a card pulled): the
     *  source is a symlink to /proc/self/mem, which opens and then answers
     *  EIO. The task has already created its output file. */
    static void readErrorMidCopy(K k) throws Exception {
        Case c = new Case("11" + (k == K.LOCK ? "e" : "f") + "." + k.tag + "-read-error");
        File from = k == K.LOCK ? dl : safe;
        File to = k == K.LOCK ? safe : dl;
        File link = new File(from, "io-1.mp4");
        Files.createSymbolicLink(link.toPath(), new File("/proc/self/mem").toPath());
        DownloadEntity e = entity(link, "video/mp4", k == K.UNLOCK);
        e.setFileSize(64 * 1024);
        Intent i = new Intent(ctx, TaskManager.class).setAction(k.start);
        ArrayList<DownloadEntity> list = new ArrayList<>();
        list.add(e);
        i.putParcelableArrayListExtra(Keys.ITEM_LIST_ID, list);
        sys.startService(i, false);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        File partial = new File(to, "io-1.mp4");
        Ev fin = first(TaskEvent.Finished.class);
        String where = partial.getParentFile().getName() + "/" + partial.getName();
        check(c.id + ".no-partial-file-left", !partial.exists(),
                "after " + fin + ": " + (!partial.exists() ? "no " + where
                        : where + " left behind, " + partial.length() + " bytes, no row for it"
                        + (k == K.UNLOCK ? " (in the PUBLIC download folder)" : " (in the app-private safe folder)")));
        c.endState();
    }

    /** The main thread busy for a moment (a frame, a list bind) right when a
     *  task starts. */
    static void startedReachesUi() throws Exception {
        Case c = new Case("11a.lock");
        Plan p = plan(K.LOCK, "u", 1, 256 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Started, () -> sys.main.post(() -> {
            try { Thread.sleep(30); } catch (InterruptedException ignored) { }
        }));
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        boolean uiStarted = new ArrayList<>(ui).stream().anyMatch(e -> e instanceof TaskEvent.Started);
        check(c.id + ".ui-receives-Started", uiStarted, "produced: " + seq(evs()) + " | UI observer got: " + uiText());
        c.endState();
    }

    static void finishedReachesUi() throws Exception {
        Case c = new Case("11b.lock-then-audio");
        Plan a = plan(K.LOCK, "ua", 1, 32 * 1024);
        Plan b = plan(K.AUDIO, "ub", 1, 32 * 1024);
        onEvent = once(e -> e instanceof TaskEvent.Finished, () -> sys.main.post(() -> {
            try { Thread.sleep(30); } catch (InterruptedException ignored) { }
        }));
        start(a);
        start(b);
        awaitFinished(2, WAIT);
        quiesce(WAIT);
        boolean got = new ArrayList<>(ui).stream().anyMatch(e -> e instanceof TaskEvent.Finished f && f.getAction() == ServiceActions.ENCRYPTION);
        check(c.id + ".ui-receives-first-Finished", got, "produced: " + seq(evs()) + " | UI observer got: " + uiText());
        c.endState();
    }

    static String uiText() {
        List<String> s = new ArrayList<>();
        for (TaskEvent e : new ArrayList<>(ui)) s.add(new Ev(e, "", 0, false, false, false).toString());
        return String.join(" ", s);
    }

    /** What BaseDownloadFragment's vault bar Cancel sends (START_DECRYPTION
     *  with a list holding one null entity). */
    static void nullEntity() throws Exception {
        Case c = new Case("11c.unlock-null-entity");
        Intent i = new Intent(ctx, TaskManager.class).setAction(K.UNLOCK.start);
        ArrayList<DownloadEntity> list = new ArrayList<>();
        list.add(null);
        i.putParcelableArrayListExtra(Keys.ITEM_LIST_ID, list);
        sys.startService(i, false);
        quiesce(WAIT);
        check(c.id + ".no-exception-on-the-worker", c.clean(), c.newCrashes() + " (on Android: an uncaught exception on the TaskManager HandlerThread ends the process)");
        c.endState(false);
    }

    static void lockMissingSource() throws Exception {
        Case c = new Case("11d.lock-missing-source");
        Plan p = plan(K.LOCK, "m", 2, 32 * 1024);
        Files.delete(p.inputs.get(0).toPath());
        start(p);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        long locked = p.outputs.stream().filter(File::isFile).count();
        check(c.id + ".count-matches-files-locked", fin != null && Integer.valueOf((int) locked).equals(fin.result()),
                "Finished(" + (fin == null ? "-" : fin.action() + "," + fin.result()) + "), " + locked + " file(s) locked");
        info(c.id, "second file " + (p.inputs.get(1).isFile() ? "never attempted (the first IOException ends the batch)" : "locked"));
        c.endState();
    }

    /** A multi-select Lock of many rows: the list past Binder's reach travels
     *  as an ItemLists token (shipped: TransactionTooLargeException, 1872632
     *  bytes), and the task still locks every file. */
    static void lockManyByToken() throws Exception {
        Case c = new Case("11i.lock-many-by-token");
        Plan p = plan(K.LOCK, "tk", 800, 512);
        Intent i = new Intent(ctx, TaskManager.class).setAction(K.LOCK.start);
        ItemLists.put(i, new ArrayList<>(p.entities));
        check(c.id + ".travels-as-a-token", i.hasExtra(Keys.ITEM_LIST_TOKEN) && !i.hasExtra(Keys.ITEM_LIST_ID), "");
        sys.startService(i, false);
        awaitFinished(1, WAIT);
        quiesce(WAIT);
        Ev fin = first(TaskEvent.Finished.class);
        long locked = p.outputs.stream().filter(File::isFile).count();
        check(c.id + ".every-file-locked", locked == p.outputs.size() && fin != null
                        && Integer.valueOf((int) locked).equals(fin.result()),
                locked + "/" + p.outputs.size() + " locked, " + fin);
        c.endState();
    }

    /* ── main ──────────────────────────────────────────────────────────── */

    static Set<Thread> baseline;

    public static void main(String[] args) {
        String group = args.length > 0 ? args[0] : "1";
        try {
            baseline = new HashSet<>(Thread.getAllStackTraces().keySet());
            boot();
            switch (group) {
                case "1" -> group1();
                case "2" -> group2();
                case "3" -> group3();
                case "4" -> group4();
                case "5" -> group5();
                case "6" -> group6();
                case "7" -> group7();
                case "8" -> group8();
                case "9" -> TaskStress.run(args.length > 1 ? Integer.parseInt(args[1]) : 3, args.length > 2 ? Long.parseLong(args[2]) : 1L, "9");
                case "11" -> group11();
                default -> throw new IllegalArgumentException("unknown group " + group);
            }
            threadSweep(group);
        } catch (Throwable t) {
            System.out.println("FAIL  " + group + ".abort  [" + t + "]");
            t.printStackTrace(System.out);
            fail++;
        }
        System.out.println("RESULT group " + group + ": " + pass + " passed, " + fail + " failed");
        System.out.flush();
        System.exit(fail == 0 ? 0 : 1);
    }

    /** Every thread the run started is accounted for: the system's main
     *  looper and ONE TaskManager worker (never quit, by design), both idle. */
    static void threadSweep(String group) {
        quiesce(WAIT);
        List<String> unexpected = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (!t.isAlive() || baseline.contains(t) || t == Thread.currentThread()) continue;
            if (t instanceof HandlerThread && ("main".equals(t.getName()) || "TaskManager".equals(t.getName()))) continue;
            ThreadGroup g = t.getThreadGroup();
            if (g != null && ("system".equals(g.getName()) || "InnocuousThreadGroup".equals(g.getName()))) continue;
            unexpected.add(t.getName() + "(" + t.getState() + ")");
        }
        long workers = HandlerThread.ALL.stream().filter(t -> "TaskManager".equals(t.getName())).count();
        check(group + ".threads-accounted", unexpected.isEmpty() && workers <= 1 && workerIdle(),
                "workers=" + workers + " idle=" + workerIdle() + " unexpected=" + unexpected);
    }
}
