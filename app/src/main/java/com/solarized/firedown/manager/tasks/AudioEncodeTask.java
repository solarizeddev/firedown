package com.solarized.firedown.manager.tasks;

import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.R;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.RestoredFileAccess;
import com.solarized.firedown.data.TaskEvent;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.hls.AudioExtractor;
import com.solarized.firedown.manager.ServiceActions;
import com.solarized.firedown.manager.UrlParser;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.GalleryPublisher;
import com.solarized.firedown.utils.MediaTags;
import com.solarized.firedown.utils.Utils;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;

/**
 * Extract audio: a downloaded video's sound copied out as its own file, with
 * no re-encoding and no FFmpeg ({@link AudioExtractor}). The new file sits
 * beside the video (a Safe Folder video's stays in the Safe Folder), named
 * after it with the extension its codec plays in.
 */
public class AudioEncodeTask extends TaskRunnable {

    private static final String TAG = "AudioExtract";

    /* Built on the worker, stopped from the main thread. */
    private volatile AudioExtractor mExtractor;

    private final DownloadDataRepository mDownloadRepository;
    private final TaskManager mTaskManager;

    public AudioEncodeTask(TaskManager taskManager, DownloadDataRepository downloadDataRepository) {
        super(taskManager);
        mTaskManager = taskManager;
        mDownloadRepository = downloadDataRepository;
    }

    @Override
    public void stoppableRun() {
        ArrayList<DownloadEntity> queue = getQueueList();
        if (queue == null || queue.isEmpty()) {
            Log.w(TAG, "Empty Queue");
            return;
        }
        deliverMessage(new TaskEvent.Started(ServiceActions.AUDIO_ENCODE));

        DownloadEntity source = queue.get(0);
        File outFile = null;
        boolean finished = false;
        int error = R.string.task_audio_failed;
        ParcelFileDescriptor pfd = null;
        try {
            String sourcePath = source.getFilePath();
            if (sourcePath == null || source.isFileEncrypted()) {
                // An encrypted Safe Folder file: its bytes are not the video.
                return;
            }
            if (isStopped()) {
                return;
            }
            /* After a reinstall the app doesn't own a restored file in the
             * public Download folder; RestoredFileAccess reads it through the
             * restore grant. The extractor reads by position, no copy. */
            pfd = RestoredFileAccess.openReadOnly(mTaskManager, sourcePath);
            if (pfd == null) {
                Log.w(TAG, "Source not readable");
                error = R.string.task_audio_read_failed;
                return;
            }
            try (FileInputStream in = new FileInputStream(pfd.getFileDescriptor());
                 FileChannel channel = in.getChannel();
                 AudioExtractor extractor = new AudioExtractor(channel)) {
                mExtractor = extractor;
                if (isStopped()) {
                    return;
                }
                AudioExtractor.Kind kind = extractor.open();
                File sourceFile = new File(sourcePath);
                String base = FileUriHelper.baseNameOf(sourceFile.getName());
                outFile = freePath(new File(sourceFile.getParentFile(), base + "." + kind.extension));
                if (outFile == null) {
                    Log.w(TAG, "The video's folder takes no new file");
                    return;
                }
                Map<String, String> tags = MediaTags.of(source.getFileTitle(), source.getFileDescription(),
                        outFile.getAbsolutePath());
                File scratch = new File(mTaskManager.getCacheDir(), "audio-extract");
                if (!scratch.isDirectory() && !scratch.mkdirs()) {
                    Log.w(TAG, "No scratch directory");
                }
                if (isStopped()) {
                    return;
                }
                try {
                    extractor.extract(outFile, scratch, tags,
                            (doneUs, totalUs) -> publishProgress(Math.min(doneUs, totalUs), totalUs));
                } catch (AudioExtractor.CutShort e) {
                    // What was read before the cut plays: listed, and the
                    // failure said (one event: the error's).
                    if (BuildConfig.DEBUG) Log.w(TAG, "source cut short", e);
                    finish(source, outFile, kind, false);
                    finished = true;
                    deliverMessage(new TaskEvent.Finished(ServiceActions.ERROR_AUDIO_ENCODE,
                            R.string.task_audio_cut_short));
                    return;
                }
                finish(source, outFile, kind, true);
                finished = true;
            }
        } catch (AudioExtractor.Refused e) {
            if (BuildConfig.DEBUG) Log.w(TAG, "refused: " + e.getMessage());
            error = e.reason == AudioExtractor.Refused.NO_AUDIO
                    ? R.string.task_audio_no_track : R.string.task_audio_unsupported;
        } catch (InterruptedIOException e) {
            if (BuildConfig.DEBUG) Log.d(TAG, "stopped");
        } catch (AudioExtractor.ReadException e) {
            if (BuildConfig.DEBUG) Log.w(TAG, "reading the video failed", e);
            error = R.string.task_audio_read_failed;
        } catch (IOException | RuntimeException e) {
            // Writing the output, or a bug: not the video's fault.
            if (BuildConfig.DEBUG) Log.w(TAG, "extraction failed", e);
            error = noSpace(e) ? R.string.error_no_space_left : R.string.task_audio_failed;
        } finally {
            mExtractor = null;
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (IOException ignored) {
                    // Read only.
                }
            }
            if (!finished) {
                if (outFile != null && outFile.exists() && !outFile.delete()) {
                    Log.w(TAG, "Output not deleted");
                }
                deliverMessage(new TaskEvent.Finished(isStopped()
                        ? ServiceActions.CANCEL_AUDIO_ENCODE : ServiceActions.ERROR_AUDIO_ENCODE, error));
            }
        }
    }

    /** The new row: the video's, as an audio file of its own. */
    private void finish(DownloadEntity source, File outFile, AudioExtractor.Kind kind, boolean announce) {
        DownloadEntity audio = new DownloadEntity(source);
        audio.setId(UUID.randomUUID().hashCode());
        audio.setFileDate(System.currentTimeMillis());
        audio.setFilePath(outFile.getAbsolutePath());
        audio.setFileName(outFile.getName());
        audio.setFileMimeType(kind.mimeType);
        audio.setFileImg(null);
        audio.setFileResolution(null);
        audio.setFileTitle(null);
        audio.setFileSize(outFile.length());
        if (!announce) {
            // Cut short: the video's length is not this file's.
            audio.setFileDuration(0);
            audio.setFileDurationFormatted(null);
        }
        audio.setFileStatus(Download.FINISHED);
        mDownloadRepository.addSync(audio);
        if (!audio.isFileSafe()) {
            // Best effort: the row is written, a failure here must not take
            // its file away (the caller deletes the output when this throws).
            try {
                GalleryPublisher.publishIfEnabled(mTaskManager, audio.getFilePath(), audio.getFileMimeType());
            } catch (RuntimeException e) {
                Log.w(TAG, "gallery publish failed", e);
            }
        }
        if (announce) {
            // The extracted audio may be hidden by a video filter: the UI
            // offers a View that opens it directly.
            deliverMessage(new TaskEvent.Finished(ServiceActions.AUDIO_ENCODE, audio));
        }
    }

    /**
     * A path no file and no row holds (an errored row still owns its path),
     * or null when the folder takes no new file: tried once, on the first
     * free name, not on every candidate.
     */
    @Nullable
    private File freePath(File wanted) {
        synchronized (mTaskManager) {
            String path = wanted.getAbsolutePath();
            File f = new File(path);
            for (int i = 0; i < 9999 && (f.exists()
                    || mDownloadRepository.findByFilePath(path) != null); i++) {
                path = UrlParser.parseFilePath(path);
                f = new File(path);
            }
            if (f.exists() || !Utils.isFileWriteable(f)) {
                return null;
            }
            return f;
        }
    }

    private static boolean noSpace(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && (m.contains("ENOSPC") || m.contains("No space left"))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void stop() {
        super.stop();
        AudioExtractor extractor = mExtractor;
        if (extractor != null) {
            extractor.stop();
        }
    }
}
