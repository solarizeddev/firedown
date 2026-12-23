package com.solarized.firedown.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.UiAutomation;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.TextView;

import androidx.appcompat.view.ContextThemeWrapper;
import androidx.appcompat.widget.Toolbar;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.color.MaterialColors;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.R;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.capture.CaptureItem;
import com.solarized.firedown.data.di.RepositoryEntryPoint;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.FFmpegTagEntity;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.data.repository.BrowserDownloadRepository;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.ffmpegutils.FFmpegEntity;
import com.solarized.firedown.ffmpegutils.FFmpegStreamInfo;
import com.solarized.firedown.geckoview.GeckoState;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.manager.ReplaceDownload;
import com.solarized.firedown.manager.UrlType;
import com.solarized.firedown.phone.dialogs.BrowserOptionFragment;
import com.solarized.firedown.phone.dialogs.BrowserOptionVariantsFragment;
import com.solarized.firedown.ui.LCEERecyclerView;
import com.solarized.firedown.ui.adapters.BrowserOptionAdapter;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import dagger.hilt.android.EntryPointAccessors;

/**
 * The Captured sheet's standing choice in the real sheet, over a loopback
 * page: what each tile states is what its tap downloads (the rows' URLs), the
 * line shows only what applies, Change replaces the running download, never a
 * live one, Options while selecting, and the sheet's margins. Captures are
 * put in the repository as the pipeline puts them; the downloads are real.
 *
 * <p>Needs the phone unlocked. Opens one tab and closes it; deletes what it
 * downloads; restores the choice. Screenshots land in the app's
 * {@code files/capture-choice}. Logcat tag {@code CaptureChoice}.
 */
@RunWith(AndroidJUnit4.class)
public class CaptureChoiceDeviceTest {

    private static final String TAG = "CaptureChoice";

    private Context mApp;
    private RepositoryEntryPoint mEntry;
    private BrowserDownloadRepository mCaptures;
    private DownloadDataRepository mDownloads;
    private SharedPreferences mPrefs;
    private Server mServer;
    private int mSavedQuality;
    private boolean mSavedCaptions, mSavedAsk;
    private int mNextUid = 1_820_000_000;
    private String mLang;

    @Before
    public void setUp() throws Exception {
        mApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        assertFalse("the phone is locked: unlock it before running this test",
                mApp.getSystemService(KeyguardManager.class).isKeyguardLocked());
        mEntry = EntryPointAccessors.fromApplication(mApp, RepositoryEntryPoint.class);
        mPrefs = mEntry.getSharedPreferences();
        mSavedQuality = mPrefs.getInt(Preferences.CAPTURE_MAX_QUALITY, 0);
        mSavedCaptions = mPrefs.getBoolean(Preferences.CAPTURE_CAPTIONS, false);
        mSavedAsk = mPrefs.getBoolean(Preferences.SETTINGS_SAVE_ASK, false);
        mPrefs.edit().putBoolean(Preferences.SETTINGS_SAVE_ASK, false).commit();
        mLang = Locale.getDefault().getLanguage();
        mServer = new Server();
        mDownloads = mEntry.getDownloadDataRepository();
    }

    @After
    public void cleanUp() {
        if (mPrefs == null) return;
        mPrefs.edit().putInt(Preferences.CAPTURE_MAX_QUALITY, mSavedQuality)
                .putBoolean(Preferences.CAPTURE_CAPTIONS, mSavedCaptions)
                .putBoolean(Preferences.SETTINGS_SAVE_ASK, mSavedAsk).commit();
        List<DownloadEntity> left = rows("");
        if (!left.isEmpty()) {
            onMain(() -> mEntry.getTaskRepository().requestDelete(mApp, new ArrayList<>(left)));
            long until = SystemClock.uptimeMillis() + 15_000;
            while (SystemClock.uptimeMillis() < until && !rows("").isEmpty()) SystemClock.sleep(200);
        }
        onMain(() -> {
            GeckoState tab = mEntry.getGeckoStateDataRepository().peekCurrentGeckoState();
            if (tab != null && tab.getEntityUri() != null && tab.getEntityUri().startsWith(mServer.url(""))) {
                mEntry.getGeckoStateDataRepository().closeGeckoState(tab);
            }
        });
        BrowserMainActivity a = browser();
        if (a != null) onMain(a::finish);
        mServer.stop();
        Log.i(TAG, "cleanup: rows left " + rows("").size());
    }

    /** Several videos of different qualities and captions: each tile states
     *  what its tap saves, and the tap saves that. */
    @Test
    public void eachTileStatesWhatItsTapSaves() {
        choose(1080, true);
        openPage();
        seedMixed();
        openSheet();
        assertEquals("1080p · 0:40 · CC " + mLang.toUpperCase(Locale.ROOT), facts("Snow"));
        assertEquals("720p · 0:40", facts("Forest"));
        assertEquals("2160p · 0:40", facts("City"));
        assertEquals("1080p · 0:40 · " + mApp().getString(R.string.capture_no_captions), facts("Orbit"));
        assertEquals("0:40", facts("Unknown"));
        assertTrue(shown(R.id.capture_quality) && shown(R.id.capture_captions));
        margins("mixed");
        shot("1-mixed");

        tap("Forest");
        waitFor("the 720p file", () -> rows("forest-720p").size() == 1);
        tap("Orbit");
        waitFor("the 1080p file", () -> rows("orbit-1080p").size() == 1);
        tap("Snow");
        waitFor("the 1080p file", () -> rows("snow-1080p").size() == 1);
        waitFor("with its captions", () -> rows("snow-cc-" + mLang).size() == 1);
        SystemClock.sleep(1000);
        assertEquals("nothing else was saved", 4, rows("").size());
        waitFor("the card", () -> shown(R.id.capture_started_card));
        assertEquals(mApp().getString(R.string.capture_downloading_in, "1080p"), text(R.id.capture_started_text));
        assertEquals("the card names the last one tapped", "Snow", text(R.id.capture_started_name));
        waitFor("Change", () -> shown(R.id.capture_started_change));
        SystemClock.sleep(600);
        margins("card");
        assertTrue("how far it is", facts("Forest").matches("720p · .*\\d+.?%.*"));
        shot("2-card");
    }

    /** The menus: picked in the sheet, stated at once, kept. */
    @Test
    public void aNewChoiceIsStatedAtOnce_andBestIsAsBefore() {
        choose(0, false);
        openPage();
        seedMixed();
        openSheet();
        margins("best");
        assertEquals("best, no captions: as before", "2160p · 0:40", facts("Snow"));
        assertEquals("1080p · 0:40", facts("Orbit"));
        onMain(() -> sheet().requireView().findViewById(R.id.capture_quality).performClick());
        SystemClock.sleep(700);
        shot("3-menu");
        String entry = mApp().getString(R.string.capture_quality_up_to, "480p");
        assertTrue("the menu's 480p", tapText(entry.substring(0, 1).toUpperCase(Locale.getDefault()) + entry.substring(1)));
        waitFor("the tile follows", () -> "480p · 0:40".equals(facts("Snow")));
        assertEquals("the closest below", "360p · 0:40", facts("Forest"));
        assertEquals("above it, but its lowest", "720p · 0:40", facts("Orbit"));
        assertEquals(480, mPrefs.getInt(Preferences.CAPTURE_MAX_QUALITY, 0));
    }

    /** Change: the running download gives way to the one picked, under the
     *  same name, and its captions are not saved twice. */
    @Test
    public void changeReplacesTheRunningDownload() {
        choose(1080, true);
        openPage();
        seedOne();
        openSheet();
        margins("one");
        shot("4-one");
        tap("Snow");
        waitFor("Change", () -> shown(R.id.capture_started_change));
        shot("5-one-card");
        String first = new File(rows("snow-1080p").get(0).getFilePath()).getName();
        onMain(() -> sheet().requireView().findViewById(R.id.capture_started_change).performClick());
        waitFor("the options page", () -> options() != null && options().getView() != null);
        SystemClock.sleep(900);
        shot("6-options");
        onMain(() -> assertEquals("it says it replaces", mApp().getString(R.string.capture_replace),
                ((TextView) mOptions.requireView().findViewById(R.id.button)).getText().toString()));
        onMain(() -> pickQuality("480p"));
        SystemClock.sleep(300);
        long at = SystemClock.uptimeMillis();
        onMain(() -> options().requireView().findViewById(R.id.button).performClick());
        waitFor("the 480p file", () -> rows("snow-480p").size() == 1);
        Log.i(TAG, "replaced in " + (SystemClock.uptimeMillis() - at) + " ms");
        assertEquals("the 1080p one is gone", 0, rows("snow-1080p").size());
        assertEquals("captions once", 1, rows("snow-cc-" + mLang).size());
        waitFor("the file's name", () -> rows("snow-480p").get(0).getFilePath() != null);
        assertEquals("under the same name", first, new File(rows("snow-480p").get(0).getFilePath()).getName());
        waitFor("the card says so", () -> mApp().getString(R.string.capture_downloading_in, "480p")
                .equals(text(R.id.capture_started_text)));
    }

    /** A fast connection: the first one is done before "Replace" is pressed.
     *  It still goes, file and row, and the page had ticked the generated
     *  captions the tile promised. */
    @Test
    public void replaceKeepsItsWordWhenTheFirstOneFinished() {
        mServer.rate = 6;
        choose(1080, true);
        openPage();
        video("Snow", "snow", 0xFFEEF3F8, 1080, 720, 480);
        track("Snow", "snow", mLang + "-auto");
        waitFor("the captures", () -> captures() >= 2);
        openSheet();
        assertTrue(facts("Snow"), facts("Snow").contains(" · CC "));
        tap("Snow");
        waitFor("Change", () -> shown(R.id.capture_started_change));
        onMain(() -> sheet().requireView().findViewById(R.id.capture_started_change).performClick());
        waitFor("the options page", () -> options() != null && options().getView() != null);
        onMain(() -> assertTrue("the captions a tap saves are ticked", ((Chip) ((ViewGroup) mOptions.requireView()
                .findViewById(R.id.captions_chips)).getChildAt(0)).isChecked()));
        waitFor("it finished", () -> rows("snow-1080p").get(0).getFileStatus() == Download.FINISHED);
        SystemClock.sleep(1500);
        String first = rows("snow-1080p").get(0).getFilePath();
        assertTrue(new File(first).exists());
        onMain(() -> pickQuality("480p"));
        onMain(() -> options().requireView().findViewById(R.id.button).performClick());
        waitFor("the 480p file", () -> rows("snow-480p").size() == 1);
        assertEquals("the first one is gone", 0, rows("snow-1080p").size());
        assertEquals("captions once", 1, rows("snow-cc-").size());
        waitFor("its name is free for the new one", () -> first.equals(rows("snow-480p").get(0).getFilePath()));
    }

    /** A live recording finished while its options were open is the only copy
     *  there is: whatever the page was told to replace, it stays. */
    @Test
    public void aFinishedLiveRecordingIsNeverReplaced() throws Exception {
        String url = mServer.url("/f/live-kept.mp4");
        StoragePaths.ensureDownloadPath(mApp);
        File file = new File(StoragePaths.getDownloadPath(mApp), "capture-choice-live.mp4");
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(new byte[]{1}); }
        DownloadEntity row = new DownloadEntity();
        row.setId(1_830_000_000);
        row.setFileName(file.getName());
        row.setFilePath(file.getAbsolutePath());
        row.setFileUrl(url);
        row.setFileOriginUrl(mServer.url("/v/live"));
        row.setFileMimeType("video/mp4");
        row.setFileStatus(Download.FINISHED);
        row.setFileSize(1);
        row.setFileDate(System.currentTimeMillis());
        row.setFilelive(true);
        mDownloads.addSync(row);
        waitFor("the row", () -> rows("live-kept").size() == 1);
        BrowserDownloadEntity next = new BrowserDownloadEntity();
        next.setUid(mNextUid++);
        next.setFileName("Next");
        next.setHeaders(new java.util.HashMap<>());
        next.setMimeType("video/mp4");
        next.setType(UrlType.FILE.getValue());
        next.setFileOrigin(mServer.url("/v/live"));
        next.setFileUrl(mServer.url("/f/next.mp4"));
        openPage();
        ReplaceDownload.start(mApp, mDownloads, mEntry.getTaskRepository(),
                new OptionEntity.Replaced(row.getId(), url), List.of(DownloadRequest.from(next)));
        waitFor("the new one starts", () -> rows("next").size() == 1);
        SystemClock.sleep(1500);
        assertEquals("the recording stays", 1, rows("live-kept").size());
        assertTrue(file.exists());
    }

    /** A stream with no end: restarted, its beginning would be lost. */
    @Test
    public void aLiveStreamOffersNoChange() {
        choose(1080, false);
        openPage();
        seedLive();
        openSheet();
        tap("Live");
        waitFor("it records", () -> rows("live-1080p").size() == 1 && rows("live-1080p").get(0).getFileIsLive());
        long until = SystemClock.uptimeMillis() + 6_000;
        while (SystemClock.uptimeMillis() < until) {
            assertFalse("Change on a live stream", shown(R.id.capture_started_change));
            SystemClock.sleep(100);
        }
        shot("7-live");
    }

    /** Right to left, in the live sheet: the title is there, on its gutter. */
    @Test
    public void rightToLeft() {
        choose(1080, true);
        openPage();
        seedOne();
        openSheet();
        onMain(() -> mSheet.requireView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL));
        SystemClock.sleep(800);
        shot("10-rtl");
        onMain(() -> {
            float d = mApp.getResources().getDisplayMetrics().density;
            Toolbar bar = mSheet.requireView().findViewById(R.id.toolbar);
            for (int i = 0; i < bar.getChildCount(); i++) {
                if (bar.getChildAt(i) instanceof TextView t && t.getText().length() > 0) {
                    assertEquals("the title's gutter", 16, (bar.getWidth() - t.getRight()) / d, 0.6);
                    return;
                }
            }
            throw new AssertionError("no title");
        });
    }

    /** Options is there for one capture that has any, and only then. */
    @Test
    public void optionsWhileSelectingOne() {
        choose(720, false);
        openPage();
        seedMixed();
        openSheet();
        int top = topOf("Snow");
        onMain(() -> tile("Snow").itemView.findViewById(R.id.item).performLongClick());
        SystemClock.sleep(600);
        assertEquals("the tile stays under the finger", top, topOf("Snow"));
        assertTrue(menuShows(R.id.action_options));
        shot("8-select");
        onMain(() -> tile("Forest").itemView.findViewById(R.id.item).performClick());
        assertFalse("two selected", menuShows(R.id.action_options));
        onMain(() -> tile("Snow").itemView.findViewById(R.id.item).performClick());
        assertTrue(menuShows(R.id.action_options));
        onMain(() -> tile("Forest").itemView.findViewById(R.id.item).performClick());
        onMain(() -> tile("Unknown").itemView.findViewById(R.id.item).performClick());
        assertFalse("nothing to choose", menuShows(R.id.action_options));
        onMain(() -> tile("Unknown").itemView.findViewById(R.id.item).performClick());
        onMain(() -> tile("Snow").itemView.findViewById(R.id.item).performClick());
        onMain(() -> toolbar().getMenu().performIdentifierAction(R.id.action_options, 0));
        waitFor("the options page", () -> options() != null && options().getView() != null);
        SystemClock.sleep(600);
        assertEquals("opens on what a tap saves", "720p", pickedQuality());
        assertEquals("nothing started by itself", 0, rows("").size());
    }

    /** The real layout in every language the app is translated to, and one
     *  right to left: the longest choice on a 411dp and a 360dp phone, the
     *  default on 360dp, and a large font. Nothing may be cut; two lines are
     *  allowed only for the longest. Draws them all into one picture. */
    @Test
    public void everyLanguageFits() {
        openPage();
        String[] tags = {"en", "bg", "cs", "de", "es", "et", "fi", "fr", "hi", "in", "ja", "nl", "pl", "pt", "ru", "tr", "uk", "vi", "zh-CN", "ar"};
        BrowserMainActivity a = browser();
        onMain(() -> {
            float d = a.getResources().getDisplayMetrics().density;
            int cell = Math.round(411 * d), high = Math.round(170 * d);
            Bitmap all = Bitmap.createBitmap(cell * 4, high * 5, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(all);
            canvas.drawColor(MaterialColors.getColor(a, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.WHITE));
            StringBuilder cut = new StringBuilder();
            for (int i = 0; i < tags.length; i++) {
                Locale locale = Locale.forLanguageTag(tags[i]);
                StringBuilder lines = new StringBuilder();
                for (float[] c : new float[][]{{411, 1f, 1}, {360, 1f, 1}, {360, 1f, 0}, {360, 1.3f, 1}, {384, 1.15f, 1}}) {
                    Configuration config = new Configuration(a.getResources().getConfiguration());
                    config.setLocale(locale);
                    config.fontScale = c[1];
                    Context context = new ContextThemeWrapper(a.createConfigurationContext(config), R.style.Theme_FireDown);
                    View root = LayoutInflater.from(context).inflate(R.layout.fragment_dialog_browser_options, null, false);
                    root.setLayoutDirection(config.getLayoutDirection());
                    boolean longest = c[2] == 1;
                    MaterialButton quality = root.findViewById(R.id.capture_quality), captions = root.findViewById(R.id.capture_captions);
                    quality.setText(context.getString(R.string.capture_quality_line, longest
                            ? context.getString(R.string.capture_quality_up_to, "1080p") : context.getString(R.string.capture_quality_best)));
                    captions.setText(context.getString(R.string.capture_captions_line,
                            longest ? locale.getDisplayLanguage(locale) : context.getString(R.string.capture_captions_off)));
                    ((Toolbar) root.findViewById(R.id.toolbar)).setContentInsetsRelative(Math.round(16 * d), 0);
                    root.findViewById(R.id.capture_choices).setVisibility(View.VISIBLE);
                    root.findViewById(R.id.capture_started_card).setVisibility(View.VISIBLE);
                    ((TextView) root.findViewById(R.id.capture_started_name)).setText("A walk in the forest");
                    TextView said = root.findViewById(R.id.capture_started_text);
                    said.setText(context.getString(R.string.capture_downloading_in, "1080p"));
                    root.findViewById(R.id.capture_started_change).setVisibility(View.VISIBLE);
                    int width = Math.round(c[0] * d);
                    for (int pass = 0; pass < 2; pass++) {   // Flow settles on the second
                        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(high, View.MeasureSpec.EXACTLY));
                        root.layout(0, 0, width, high);
                    }
                    int rows = quality.getTop() == captions.getTop() ? 1 : 2;
                    lines.append(rows).append(said.getLineCount()).append(' ');
                    for (TextView t : new TextView[]{quality, captions, said}) {
                        for (int l = 0; t.getLayout() != null && l < t.getLineCount(); l++) {
                            if (t.getLayout().getEllipsisCount(l) > 0) cut.append(tags[i]).append(' ').append(t.getText()).append("; ");
                        }
                    }
                    if (!longest && rows > 1) cut.append(tags[i]).append(" default on two lines; ");
                    if (c[0] == 411) {
                        canvas.save();
                        canvas.translate((i % 4) * cell, (i / 4) * high);
                        root.draw(canvas);
                        canvas.restore();
                    }
                }
                Log.i(TAG, "language " + tags[i] + ": rows of menus, of card text (411, 360, 360 default, 360 large, 384 at 1.15) " + lines);
            }
            save(all, "9-languages");
            assertEquals("cut or wrapped", "", cut.toString());
        });
    }

    // ── The captures ─────────────────────────────────────────────────────

    private void seedMixed() {
        String other = "es".equals(mLang) ? "en" : "es";
        video("Snow", "snow", 0xFFEEF3F8, 2160, 1080, 720, 480);
        track("Snow", "snow", mLang);
        track("Snow", "snow", other);
        video("Forest", "forest", 0xFF5B8A6C, 720, 360);
        video("City", "city", 0xFF16243D, 2160);
        video("Orbit", "orbit", 0xFF1D1826, 1080, 720);
        track("Orbit", "orbit", other);
        video("Unknown", "unknown", 0xFF8FB39A);
        waitFor("the captures", () -> captures() >= 8);
    }

    private void seedOne() {
        video("Snow", "snow", 0xFFEEF3F8, 2160, 1080, 720, 480);
        track("Snow", "snow", mLang);
        waitFor("the captures", () -> captures() >= 2);
    }

    private void seedLive() {
        video("Live", "live", 0xFF1D1826, 1080, 720);
        waitFor("the capture", () -> captures() >= 1);
    }

    private void video(String name, String key, int color, int... sides) {
        mServer.pictures.put(key, color);
        BrowserDownloadEntity e = entity(name, key);
        e.setMimeType("video/mp4");
        e.setType(UrlType.FILE.getValue());
        e.setDurationTime(40_000_000L);
        e.setFileDuration(40_000_000L);
        e.setFileThumbnail(mServer.url("/pic/" + key));
        ArrayList<FFmpegEntity> streams = new ArrayList<>();
        for (int side : sides) {
            FFmpegEntity s = new FFmpegEntity();
            s.setCodecType(FFmpegStreamInfo.CodecType.VIDEO.getValue());
            s.setVideoStreamNumber(0);
            s.setInfo(side + "p");
            s.setStreamDescription(side + "p (" + side * 16 / 9 + " x " + side + ")");
            s.setByteSize(9L << 20);
            s.setDimensions(side * 16 / 9, side);
            s.setStreamUrl(mServer.url("/f/" + key + "-" + side + "p.mp4"));
            streams.add(s);
        }
        e.setFileUrl(sides.length > 0 ? streams.get(0).getStreamUrl() : mServer.url("/f/" + key + ".mp4"));
        e.setStreams(streams);
        e.setHasVariants(streams.size() > 1);
        ArrayList<FFmpegTagEntity> tags = new ArrayList<>();
        tags.add(new FFmpegTagEntity(e.getUid(), "00:00:40", FFmpegTagEntity.TYPE_DURATION));
        e.setTags(tags);
        add(e);
    }

    private void track(String name, String key, String lang) {
        BrowserDownloadEntity e = entity(name + " [" + lang + "]", key);
        e.setMimeType("text/vtt");
        e.setType(UrlType.SUBTITLE.getValue());
        e.setFileUrl(mServer.url("/f/" + key + "-cc-" + lang + ".vtt"));
        add(e);
    }

    private BrowserDownloadEntity entity(String name, String key) {
        BrowserDownloadEntity e = new BrowserDownloadEntity();
        e.setUid(mNextUid++);
        e.setFileName(name);
        e.setNamedByPage(true);
        e.setHeaders(new java.util.HashMap<>());   // the pipeline always sets them
        e.setFileOrigin(mServer.url("/v/" + key));
        e.setCreationTime(System.currentTimeMillis() - (mNextUid - 1_820_000_000) * 10L);
        AtomicReference<GeckoState> tab = new AtomicReference<>();
        onMain(() -> tab.set(mEntry.getGeckoStateDataRepository().peekCurrentGeckoState()));
        e.setVisitId(tab.get().getVisitId());
        onMain(() -> e.setTabId(mEntry.getGeckoRuntimeHelper().getTabId()));
        return e;
    }

    private void add(BrowserDownloadEntity e) {
        onMain(() -> {
            mCaptures = mEntry.getBrowserDownloadRepository();
            mCaptures.addValue(e);
        });
    }

    private int captures() {
        int n = 0;
        List<BrowserDownloadEntity> all = mCaptures.getData().getValue();
        if (all != null) for (BrowserDownloadEntity e : all) if (String.valueOf(e.getFileOrigin()).startsWith(mServer.url("/v/"))) n++;
        return n;
    }

    // ── The sheet ────────────────────────────────────────────────────────

    private void choose(int quality, boolean captions) {
        mPrefs.edit().putInt(Preferences.CAPTURE_MAX_QUALITY, quality).putBoolean(Preferences.CAPTURE_CAPTIONS, captions).commit();
    }

    private void openPage() {
        // As another app opens a link: ActivityScenario can't follow a
        // singleTask activity that takes over an existing task.
        try (ParcelFileDescriptor out = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .executeShellCommand("am start -W -a android.intent.action.VIEW -d " + mServer.url("/")
                        + " -n " + mApp.getPackageName() + "/" + BrowserMainActivity.class.getName())) {
            byte[] sink = new byte[4096];
            try (ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(out)) {
                while (in.read(sink) > 0) { }
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        waitFor("the browser", () -> browser() != null);
        waitFor("the page", () -> {
            AtomicReference<GeckoState> tab = new AtomicReference<>();
            onMain(() -> tab.set(mEntry.getGeckoStateDataRepository().peekCurrentGeckoState()));
            return tab.get() != null && !tab.get().isHome() && tab.get().getVisitId() > 0
                    && String.valueOf(tab.get().getEntityUri()).startsWith(mServer.url("")) && mServer.pageServed;
        });
        SystemClock.sleep(1500);
    }

    private void openSheet() {
        BrowserMainActivity a = browser();
        onMain(() -> a.findViewById(R.id.download_button).performClick());
        waitFor("the sheet", () -> sheet() != null && sheet().getView() != null && tile("Snow", "Live") != null);
        SystemClock.sleep(1500);
    }

    private BrowserMainActivity browser() {
        AtomicReference<BrowserMainActivity> out = new AtomicReference<>();
        onMain(() -> {
            for (Activity a : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)) {
                if (a instanceof BrowserMainActivity b) out.set(b);
            }
        });
        return out.get();
    }

    private Fragment find(Class<?> type) {
        AtomicReference<Fragment> out = new AtomicReference<>();
        BrowserMainActivity a = browser();
        if (a != null) onMain(() -> out.set(find(a.getSupportFragmentManager().getFragments(), type)));
        return out.get();
    }

    private static Fragment find(List<Fragment> in, Class<?> type) {
        for (Fragment f : in) {
            if (type.isInstance(f)) return f;
            Fragment deeper = f.isAdded() ? find(f.getChildFragmentManager().getFragments(), type) : null;
            if (deeper != null) return deeper;
        }
        return null;
    }

    private Fragment mSheet;

    private Fragment sheet() {
        if (isMain()) return mSheet;
        Fragment f = find(BrowserOptionFragment.class);
        if (f != null) mSheet = f;
        return mSheet;
    }

    private Fragment mOptions;

    private Fragment options() {
        if (!isMain()) mOptions = find(BrowserOptionVariantsFragment.class);
        return mOptions;
    }

    private RecyclerView list() {
        return ((LCEERecyclerView) sheet().requireView().findViewById(R.id.list_recycler_lcee)).getRecyclerView();
    }

    private Toolbar toolbar() { return sheet().requireView().findViewById(R.id.toolbar); }

    private RecyclerView.ViewHolder tile(String... names) {
        AtomicReference<RecyclerView.ViewHolder> out = new AtomicReference<>();
        sheet();
        onMain(() -> {
            RecyclerView rv = list();
            BrowserOptionAdapter adapter = (BrowserOptionAdapter) rv.getAdapter();
            for (int i = 0; adapter != null && i < adapter.getItemCount(); i++) {
                CaptureItem item = adapter.getItemAt(i);
                for (String name : names) {
                    if (item != null && item.isCapture() && name.equals(item.entity.getFileName())) {
                        out.set(rv.findViewHolderForAdapterPosition(i));
                    }
                }
            }
        });
        return out.get();
    }

    /** What the tile says after its VIDEO label. */
    private String facts(String name) {
        RecyclerView.ViewHolder h = tile(name);
        if (h == null) return null;
        AtomicReference<String> out = new AtomicReference<>();
        onMain(() -> out.set(((TextView) h.itemView.findViewById(R.id.mime_duration)).getText().toString()
                .replaceFirst("^ · ", "").trim()));
        // Said, and seen: a fact behind an ellipsis was not stated.
        onMain(() -> {
            TextView meta = h.itemView.findViewById(R.id.mime_duration);
            View row = h.itemView.findViewById(R.id.row_mime);
            assertTrue(name + " cut: " + meta.getText(), meta.getLayout() != null && meta.getLayout().getEllipsisCount(0) == 0
                    && meta.getRight() <= row.getWidth());
        });
        assertEquals("no ⋮ on " + name, View.GONE, h.itemView.findViewById(R.id.item_download_action).getVisibility());
        return out.get();
    }

    private void tap(String name) {
        RecyclerView.ViewHolder h = tile(name);
        assertNotNull(name, h);
        onMain(() -> h.itemView.findViewById(R.id.item).performClick());
    }

    private int topOf(String name) {
        int[] at = new int[2];
        tile(name).itemView.getLocationOnScreen(at);
        return at[1];
    }

    private boolean shown(int id) {
        sheet();
        AtomicReference<Boolean> out = new AtomicReference<>(false);
        onMain(() -> {
            View root = mSheet != null ? mSheet.getView() : null;
            View v = root != null ? root.findViewById(id) : null;
            out.set(v != null && v.isShown());
        });
        return out.get();
    }

    private String text(int id) {
        sheet();
        AtomicReference<String> out = new AtomicReference<>();
        onMain(() -> {
            View root = mSheet.getView();
            if (root != null) out.set(((TextView) root.findViewById(id)).getText().toString());
        });
        return out.get();
    }

    private boolean menuShows(int id) {
        sheet();
        AtomicReference<Boolean> out = new AtomicReference<>(false);
        onMain(() -> out.set(toolbar().getMenu().findItem(id) != null && toolbar().getMenu().findItem(id).isVisible()));
        return out.get();
    }

    private void pickQuality(String quality) {
        RecyclerView rv = mOptions.requireView().findViewById(R.id.recycler_view);
        for (int i = 0; i < rv.getChildCount(); i++) {
            if (quality.contentEquals(((TextView) rv.getChildAt(i).findViewById(R.id.stream_title)).getText())) {
                rv.getChildAt(i).findViewById(R.id.file_variants_item).performClick();
            }
        }
    }

    private String pickedQuality() {
        options();
        AtomicReference<String> out = new AtomicReference<>();
        onMain(() -> {
            RecyclerView rv = mOptions.requireView().findViewById(R.id.recycler_view);
            for (int i = 0; i < rv.getChildCount(); i++) {
                if (rv.getChildAt(i).findViewById(R.id.file_variants_item).isActivated()) {
                    out.set(((TextView) rv.getChildAt(i).findViewById(R.id.stream_title)).getText().toString());
                }
            }
        });
        return out.get();
    }

    /** The sheet's 16dp gutter: the words of the line, the card and the first
     *  tile start on it, the card and the tile end on it, 16dp under the card. */
    private void margins(String what) {
        sheet();
        onMain(() -> {
            RecyclerView.ViewHolder first = list().findViewHolderForAdapterPosition(0);
            float d = mApp.getResources().getDisplayMetrics().density;
            View root = mSheet.requireView();
            int[] sheet = new int[2], at = new int[2];
            root.getLocationOnScreen(sheet);
            View tile = first.itemView;
            tile.getLocationOnScreen(at);
            float tileX = (at[0] - sheet[0]) / d, tileY = at[1] / d;
            Toolbar bar = root.findViewById(R.id.toolbar);
            float title = 0;
            for (int i = 0; i < bar.getChildCount(); i++) {
                if (bar.getChildAt(i) instanceof TextView t && t.getText().length() > 0 && title == 0) title = t.getLeft() / d;
            }
            TextView quality = root.findViewById(R.id.capture_quality);
            quality.getLocationOnScreen(at);
            float words = (at[0] - sheet[0] + quality.getPaddingStart()) / d;
            float lineBottom = (at[1] + quality.getHeight()) / d;
            View card = root.findViewById(R.id.capture_started_card);
            boolean cardShown = card.isShown();
            card.getLocationOnScreen(at);
            float cardX = (at[0] - sheet[0]) / d, cardTop = at[1] / d, cardBottom = (at[1] + card.getHeight()) / d;
            float cardEnd = (root.getWidth() - (at[0] - sheet[0]) - card.getWidth()) / d;
                Log.i(TAG, "menus: " + quality.getWidth() / d + " + " + root.findViewById(R.id.capture_captions).getWidth() / d
                    + " of " + root.getWidth() / d + "dp, font " + root.getResources().getConfiguration().fontScale);
            Log.i(TAG, String.format(Locale.ROOT, "margins %s: title %.1f, words %.1f, tile %.1f, line->next %.1f%s", what, title, words, tileX,
                    (cardShown ? cardTop : tileY) - lineBottom,
                    cardShown ? String.format(Locale.ROOT, ", card %.1f/%.1f high %.1f, card->tile %.1f", cardX, cardEnd, cardBottom - cardTop, tileY - cardBottom) : ""));
            assertEquals("the title starts on the gutter", 16, title, 0.6);
            assertEquals("the words start on the gutter", 16, words, 0.6);
            View captions = root.findViewById(R.id.capture_captions);
            if (quality.isShown() && captions.isShown()) {
                assertEquals("both menus on one line", quality.getTop(), captions.getTop());
            }
            assertEquals("the tile starts on the gutter", 16, tileX, 0.6);
            if (cardShown) {
                assertEquals("the card starts on the gutter", 16, cardX, 0.6);
                assertEquals("the card ends on the gutter", 16, cardEnd, 0.6);
                assertEquals("16dp under the card", 16, tileY - cardBottom, 0.6);
            }
        });
    }

    private void shot(String name) {
        UiAutomation ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        Bitmap b = ui.takeScreenshot();
        if (b != null) save(b, name);
    }

    private void save(Bitmap b, String name) {
        File dir = new File(mApp.getFilesDir(), "capture-choice");
        dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "no screenshot", e);
        }
    }

    private boolean tapText(String text) {
        // A popup is its own window: every window is searched.
        UiAutomation ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        AccessibilityServiceInfo info = ui.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(info);
        for (AccessibilityWindowInfo window : ui.getWindows()) {
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) continue;
            for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(text)) {
                if (n.getText() == null || !text.contentEquals(n.getText())) continue;
                for (AccessibilityNodeInfo up = n; up != null; up = up.getParent()) {
                    if (up.isClickable()) return up.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
            }
        }
        return false;
    }

    // ── Plumbing ─────────────────────────────────────────────────────────

    private Context mApp() {
        return browser();
    }

    private List<DownloadEntity> rows(String part) {
        List<DownloadEntity> out = new ArrayList<>();
        for (DownloadEntity e : mDownloads.getAllRawList()) {
            if (e.getFileUrl() != null && e.getFileUrl().startsWith(mServer.url("/f/")) && e.getFileUrl().contains(part)) out.add(e);
        }
        return out;
    }

    private static boolean isMain() {
        return android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
    }

    private static void onMain(Runnable r) {
        if (isMain()) r.run();
        else InstrumentationRegistry.getInstrumentation().runOnMainSync(r);
    }

    private interface Condition { boolean holds(); }

    private static void waitFor(String what, Condition condition) {
        long until = SystemClock.uptimeMillis() + 25_000;
        while (SystemClock.uptimeMillis() < until) {
            if (condition.holds()) return;
            SystemClock.sleep(100);
        }
        assertTrue(what, condition.holds());
    }

    /** A page, pictures of one colour, files of 9 MB at ~300 KB/s, and a
     *  stream that states no length and doesn't end. */
    private static final class Server {
        final java.util.Map<String, Integer> pictures = new java.util.concurrent.ConcurrentHashMap<>();
        volatile boolean pageServed;
        /** Times the ordinary 300 KB/s. */
        volatile int rate = 1;
        private final ServerSocket mSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        private volatile boolean mStopped;

        Server() throws IOException {
            new Thread(() -> {
                while (!mStopped) {
                    try {
                        Socket s = mSocket.accept();
                        new Thread(() -> serve(s)).start();
                    } catch (IOException e) {
                        return;
                    }
                }
            }).start();
        }

        String url(String path) { return "http://127.0.0.1:" + mSocket.getLocalPort() + path; }

        void stop() {
            mStopped = true;
            try { mSocket.close(); } catch (IOException ignored) { }
        }

        private void serve(Socket s) {
            try (Socket socket = s) {
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                String line = in.readLine();
                if (line == null) return;
                String path = line.split(" ")[1];
                for (String h = in.readLine(); h != null && !h.isEmpty(); ) h = in.readLine();
                OutputStream out = socket.getOutputStream();
                if (path.startsWith("/pic/")) {
                    respond(out, "image/png", picture(pictures.getOrDefault(path.substring(5), Color.GRAY)));
                } else if (path.endsWith(".vtt")) {
                    respond(out, "text/vtt", "WEBVTT\n\n00:00.000 --> 00:02.000\nHello\n".getBytes());
                } else if (path.startsWith("/f/")) {
                    boolean live = path.contains("live");
                    int size = 9 << 20;
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nConnection: close\r\n"
                            + (live ? "" : "Content-Length: " + size + "\r\n") + "\r\n").getBytes());
                    byte[] chunk = new byte[30 << 10];
                    for (int sent = 0; !mStopped && (live || sent < size); sent += chunk.length) {
                        out.write(chunk, 0, live ? chunk.length : Math.min(chunk.length, size - sent));
                        out.flush();
                        SystemClock.sleep(100 / rate);
                    }
                } else if (path.equals("/")) {
                    respond(out, "text/html", ("<!doctype html><meta name=viewport content='width=device-width'>"
                            + "<title>Capture choice</title><body>Capture choice").getBytes());
                    pageServed = true;
                } else {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes());
                }
            } catch (IOException ignored) {
            }
        }

        private static void respond(OutputStream out, String type, byte[] body) throws IOException {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes());
            out.write(body);
        }

        private static byte[] picture(int color) {
            Bitmap b = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.drawColor(color);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.argb(60, 128, 160, 200));
            c.drawCircle(320, 210, 130, p);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
            return out.toByteArray();
        }
    }
}
