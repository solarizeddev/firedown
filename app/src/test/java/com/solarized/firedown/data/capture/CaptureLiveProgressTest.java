package com.solarized.firedown.data.capture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.CaptureDownloadState;
import com.solarized.firedown.data.repository.LiveProgressStore;

import org.junit.Test;

import java.util.Collections;
import java.util.Map;

/** The Captured sheet's marks take a running download's live progress
 *  (LiveProgressStore), since a tick no longer writes the row. */
public class CaptureLiveProgressTest {

    private static CaptureDownloadState row(int status, int progress) {
        CaptureDownloadState r = new CaptureDownloadState();
        r.uid = 42;
        r.url = "https://cdn.example/v.mp4";
        r.status = status;
        r.progress = progress;
        return r;
    }

    @Test
    public void aRunningDownload_showsTheLivePercentage() {
        LiveProgressStore store = new LiveProgressStore();
        store.put(42, new LiveProgressStore.Live(63, 5_000, false));
        Map<String, CaptureMark> marks = CaptureSections.marksByUrl(
                Collections.singletonList(row(Download.PROGRESS, 0)), store);
        CaptureMark m = marks.get("https://cdn.example/v.mp4");
        assertEquals(CaptureMark.PROGRESS, m.state);
        assertEquals(63, m.percent);
    }

    @Test
    public void finishing_winsOverTheLastTick() {
        LiveProgressStore store = new LiveProgressStore();
        store.put(42, new LiveProgressStore.Live(97, 5_000, false));
        CaptureMark m = CaptureSections.marksByUrl(
                Collections.singletonList(row(Download.PROGRESS, Download.PROCESSING_PROGRESS)), store)
                .get("https://cdn.example/v.mp4");
        assertTrue(m.finishing);
    }

    @Test
    public void aFinishedRow_ignoresALeftoverEntry() {
        LiveProgressStore store = new LiveProgressStore();
        store.put(42, new LiveProgressStore.Live(10, 5_000, false));
        CaptureMark m = CaptureSections.marksByUrl(
                Collections.singletonList(row(Download.FINISHED, 100)), store)
                .get("https://cdn.example/v.mp4");
        assertEquals(CaptureMark.SAVED, m.state);
    }

    @Test
    public void aLiveRecording_isIndeterminate() {
        LiveProgressStore store = new LiveProgressStore();
        store.put(42, new LiveProgressStore.Live(0, 9_000_000, true));
        CaptureMark m = CaptureSections.marksByUrl(
                Collections.singletonList(row(Download.PROGRESS, 0)), store)
                .get("https://cdn.example/v.mp4");
        assertTrue(m.indeterminate);
    }
}
