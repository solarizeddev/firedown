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
import android.view.InputDevice;
import android.view.LayoutInflater;
import android.view.MotionEvent;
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
import com.solarized.firedown.data.capture.CaptureMark;
import com.solarized.firedown.data.di.RepositoryEntryPoint;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.MediaTagEntity;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.data.repository.BrowserDownloadRepository;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.media.StreamInfo;
import com.solarized.firedown.geckoview.GeckoState;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.manager.ReplaceDownload;
import com.solarized.firedown.manager.UrlType;
import com.solarized.firedown.phone.dialogs.BrowserOptionFragment;
import com.solarized.firedown.phone.dialogs.BrowserOptionVariantsFragment;
import com.solarized.firedown.ui.LCEERecyclerView;
import com.solarized.firedown.ui.OnItemClickListener;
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
 * sentence says it too, a tile's caret opens its options, and while it
 * downloads replaces that download, never a live one; real touches around the
 * caret; and the sheet's margins. Captures are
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
        assertEquals("the sentence", sentence("1080p", true), text(R.id.capture_choice));
        assertTrue("a caret where there is a choice", caret("Snow") && caret("Forest") && caret("Orbit"));
        assertFalse("and nowhere else", caret("City") || caret("Unknown"));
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
        assertTrue("how far it is", facts("Forest").matches("720p · .*\\d+.?%.*"));
        waitFor("each may still be changed", () -> caret("Forest") && caret("Orbit") && caret("Snow"));
        shot("2-downloading");
    }

    /** Two run: each caret replaces its own, whichever was tapped last. */
    @Test
    public void eachRunningDownloadIsReplacedByItsOwnCaret() {
        choose(1080, false);
        openPage();
        seedMixed();
        openSheet();
        tap("Orbit");
        tap("Snow");
        waitFor("both run", () -> runs("Orbit") && runs("Snow"));
        openCaret("Orbit");
        assertEquals("it says it replaces", mApp().getString(R.string.capture_replace), button());
        onMain(() -> pickQuality("720p"));
        press();
        waitFor("its 720p", () -> rows("orbit-720p").size() == 1);
        assertEquals("its 1080p is gone", 0, rows("orbit-1080p").size());
        assertEquals("the other one runs on", 1, rows("snow-1080p").size());
    }

    /** Fingers: 48dp around the caret open the options, a touch beside it
     *  downloads, and none does both. */
    @Test
    public void aTouchOnTheCaretNeverDownloads() {
        choose(720, false);
        openPage();
        seedMixed();
        openSheet();
        float d = mApp.getResources().getDisplayMetrics().density;
        for (float[] at : new float[][]{{18, 18}, {44, 18}, {18, 44}, {44, 44}, {5, 5}}) {
            touch("Snow", at[0] * d, at[1] * d);
            waitFor("the options at " + at[0] + "," + at[1], () -> options() != null && options().getView() != null);
            assertEquals("nothing runs: Download", mApp().getString(R.string.download), button());
            onMain(() -> options().requireView().findViewById(R.id.cancel_button).performClick());
            waitFor("back", () -> options() == null);
            SystemClock.sleep(700);
        }
        assertEquals("no download from the caret", 0, rows("").size());
        touch("Snow", 60 * d, 60 * d);
        waitFor("the tile's own tap", () -> rows("snow-720p").size() == 1);
        assertTrue("and no options", options() == null);
    }

    /** The page's only video: its arrow has a word, on the facts' own baseline
     *  and clear of them; a finger on the word opens the options, one beside
     *  it downloads; "Change" while that runs. A second video, and both are
     *  small tiles again with the small caption and no word. */
    @Test
    public void theOnlyVideoSaysOptions() {
        choose(1080, true);
        openPage();
        seedOne();
        openSheet();
        assertEquals(mApp().getString(R.string.capture_options), word("Snow"));
        float wide = titleSize("Snow");
        float d = mApp.getResources().getDisplayMetrics().density;
        View options = tile("Snow").itemView.findViewById(R.id.tile_options);
        assertTrue("48dp to tap", options.getHeight() >= 48 * d - 1 && options.getWidth() >= 48 * d - 1);
        for (float[] at : new float[][]{{16, 18}, {options.getWidth() / d - 6, 20}, {options.getWidth() / d - 6, 44}}) {
            touch("Snow", at[0] * d, at[1] * d);
            waitFor("the options at " + at[0] + "," + at[1], () -> options() != null && options().getView() != null);
            onMain(() -> options().requireView().findViewById(R.id.cancel_button).performClick());
            waitFor("back", () -> options() == null);
            SystemClock.sleep(700);
        }
        assertEquals("no download from the word", 0, rows("").size());
        touch("Snow", options.getWidth() + 12 * d, 20 * d);
        waitFor("the tile's own tap", () -> rows("snow-1080p").size() == 1);
        waitFor("it runs", () -> runs("Snow"));
        assertEquals(mApp().getString(R.string.capture_change), word("Snow"));
        video("Forest", "forest", 0xFF5B8A6C, 720, 360);
        waitFor("two videos", () -> tile("Forest") != null && caret("Forest"));
        waitFor("a small tile, no word", () -> word("Snow").isEmpty() && word("Forest").isEmpty());
        assertTrue("the small caption", titleSize("Snow") < wide && titleSize("Forest") == titleSize("Snow"));
        SystemClock.sleep(900);
        shot("12-second-video");
    }

    /** A name on two lines, over a pale picture and with none (the mime
     *  placeholder); nothing to choose: no word. */
    @Test
    public void theOnlyVideosName() {
        String name = "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film";
        choose(0, false);
        openPage();
        video(name, "long", 0xFFFFFFFF, 2160, 1080);
        waitFor("the capture", () -> captures() >= 1);
        openSheet(name);
        assertEquals(mApp().getString(R.string.capture_options), word(name));
        onMain(() -> assertEquals("all of it", 2, ((TextView) mTile.itemView.findViewById(R.id.file_name)).getLineCount()));
        SystemClock.sleep(600);
        shot("11-long");
    }

    @Test
    public void theOnlyVideoWithoutAChoice() {
        choose(0, false);
        openPage();
        video("City", "nopicture", 0, 2160);
        waitFor("the capture", () -> captures() >= 1);
        openSheet("City");
        facts("City");
        assertFalse(caret("City"));
        SystemClock.sleep(600);
        shot("13-nothing-to-choose");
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
        assertEquals(sentence(null, false), text(R.id.capture_choice));
        onMain(() -> sheet().requireView().findViewById(R.id.capture_choice).performClick());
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
        waitFor("it runs", () -> runs("Snow"));
        shot("5-one-downloading");
        String first = new File(rows("snow-1080p").get(0).getFilePath()).getName();
        openCaret("Snow");
        SystemClock.sleep(900);
        shot("6-options");
        AtomicReference<View> message = new AtomicReference<>();
        onMain(() -> message.set(mOptions.requireView().getRootView().findViewById(com.google.android.material.R.id.snackbar_text)));
        assertTrue("the message stands over the buttons", message.get() == null || !message.get().isShown());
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
        waitFor("it runs", () -> runs("Snow"));
        openCaret("Snow");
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

    /** Changed at once, before it has said a percentage: the caret is there
     *  from the start, a finger on it never starts a second download, and the
     *  first one still goes. */
    @Test
    public void replacedBeforeItSaysHowFarItIs() {
        mServer.silence = 6_000;
        choose(1080, false);
        openPage();
        seedMixed();
        openSheet();
        float d = mApp.getResources().getDisplayMetrics().density;
        tap("Snow");
        waitFor("its row", () -> rows("snow-1080p").size() == 1);
        SystemClock.sleep(700);
        assertFalse("nothing known yet", facts("Snow").matches(".*[1-9]\\d*.?%.*"));
        assertTrue("the caret stays", caret("Snow"));
        touch("Snow", 18 * d, 16 * d);
        waitFor("the options page", () -> options() != null && options().getView() != null);
        assertEquals(mApp().getString(R.string.capture_replace), button());
        assertEquals("the touch started nothing", 1, rows("").size());
        onMain(() -> pickQuality("480p"));
        press();
        waitFor("the 480p file", () -> rows("snow-480p").size() == 1);
        assertEquals("the first one is gone", 0, rows("snow-1080p").size());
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
            assertFalse("options on a live recording", caret("Live"));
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
        onMain(() -> {
            mSheet.requireView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            list().getAdapter().notifyDataSetChanged();
        });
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

    /** While selecting, a tile is only to tick: no caret, and it stays put. */
    @Test
    public void selectingHidesTheCarets() {
        choose(720, false);
        openPage();
        seedMixed();
        openSheet();
        int top = topOf("Snow");
        onMain(() -> tile("Snow").itemView.findViewById(R.id.item).performLongClick());
        SystemClock.sleep(600);
        assertEquals("the tile stays under the finger", top, topOf("Snow"));
        assertFalse(caret("Snow") || caret("Forest"));
        shot("8-select");
        onMain(() -> toolbar().getMenu().performIdentifierAction(R.id.action_download, 0));
        waitFor("a batch saves by the same rule", () -> rows("snow-720p").size() == 1);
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
            int cell = Math.round(411 * d), high = Math.round(130 * d);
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
                    MaterialButton choice = root.findViewById(R.id.capture_choice);
                    choice.setText(context.getString(R.string.capture_tap_downloads, longest
                            ? context.getString(R.string.capture_quality_up_to, "1080p") + " + "
                                    + context.getString(R.string.capture_caption_language, locale.getLanguage().toUpperCase(Locale.ROOT))
                            : context.getString(R.string.capture_tap_best)));
                    ((Toolbar) root.findViewById(R.id.toolbar)).setContentInsetsRelative(Math.round(16 * d), 0);
                    choice.setVisibility(View.VISIBLE);
                    int width = Math.round(c[0] * d);
                    for (int pass = 0; pass < 2; pass++) {
                        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(high, View.MeasureSpec.EXACTLY));
                        root.layout(0, 0, width, high);
                    }
                    int rows = choice.getLineCount();
                    lines.append(rows).append(' ');
                    for (int l = 0; choice.getLayout() != null && l < rows; l++) {
                        if (choice.getLayout().getEllipsisCount(l) > 0) cut.append(tags[i]).append(' ').append(choice.getText()).append("; ");
                    }
                    if (!longest && rows > 1) cut.append(tags[i]).append(" default on two lines; ");
                    if (c[0] == 411) {
                        canvas.save();
                        canvas.translate((i % 4) * cell, (i / 4) * high);
                        root.draw(canvas);
                        canvas.restore();
                    }
                }
                Log.i(TAG, "language " + tags[i] + ": lines of the sentence (411, 360, 360 default, 360 large, 384 at 1.15) " + lines);
            }
            save(all, "9-languages");
            assertEquals("cut or wrapped", "", cut.toString());
        });
    }

    /** The phone turned with the sheet open, and back: the arrow still opens
     *  the options, its word level and clear of the facts. */
    @Test
    public void turnedWithTheSheetOpen() {
        choose(1080, true);
        openPage();
        seedOne();
        openSheet();
        BrowserMainActivity a = browser();
        AtomicReference<AccessibilityNodeInfo> node = new AtomicReference<>();
        RecyclerView.ViewHolder snow = tile("Snow");
        onMain(() -> node.set(snow.itemView.findViewById(R.id.tile_options).createAccessibilityNodeInfo()));
        assertEquals("a button to a screen reader", "android.widget.Button", String.valueOf(node.get().getClassName()));
        try {
            onMain(() -> a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            waitFor("landscape", () -> a.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE);
            SystemClock.sleep(1800);
            shot("15-turned");
            assertTrue("the tile is there", tile("Snow") != null && caret("Snow"));
            Log.i(TAG, "turned: " + facts("Snow") + " | word " + word("Snow"));
        } finally {
            onMain(() -> a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
            waitFor("portrait", () -> a.getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT);
            SystemClock.sleep(1500);
            shot("16-turned-back");
            onMain(() -> a.setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
        }
        assertEquals(mApp().getString(R.string.capture_options), word("Snow"));
        openCaret("Snow");
        assertEquals("nothing was downloaded", 0, rows("").size());
    }

    /** The page's only video in every language, at three widths and font
     *  sizes: no fact is cut, and the word is whole and clear of them, or
     *  gone. Draws one of each language. */
    @Test
    public void theOnlyVideoInEveryLanguage() {
        choose(1080, true);
        openPage();
        seedOne();
        openSheet();
        String[] tags = {"en", "bg", "cs", "de", "es", "et", "fi", "fr", "hi", "in", "ja", "nl", "pl", "pt", "ru", "tr", "uk", "vi", "zh-CN", "ar"};
        BrowserMainActivity a = browser();
        onMain(() -> {
            float d = a.getResources().getDisplayMetrics().density;
            List<CaptureItem> items = new ArrayList<>(((BrowserOptionAdapter) list().getAdapter()).getCurrentList());
            int cell = Math.round(384 * d), high = Math.round(225 * d);
            Bitmap all = Bitmap.createBitmap(cell * 4, high * 5, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(all);
            canvas.drawColor(0xFF6A7F8C);
            StringBuilder wrong = new StringBuilder();
            for (int i = 0; i < tags.length; i++) {
                StringBuilder words = new StringBuilder();
                for (float[] c : new float[][]{{384, 1.15f}, {360, 1f}, {360, 1.3f}, {320, 1.3f}, {360, 2f}}) {
                    Configuration config = new Configuration(a.getResources().getConfiguration());
                    config.setLocale(Locale.forLanguageTag(tags[i]));
                    config.fontScale = c[1];
                    Context context = new ContextThemeWrapper(a.createConfigurationContext(config), R.style.Theme_FireDown);
                    RecyclerView rv = new RecyclerView(context);
                    rv.setItemAnimator(null); // it would draw the tile before its fade in
                    rv.setLayoutDirection(config.getLayoutDirection());
                    rv.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(context));
                    BrowserOptionAdapter adapter = new BrowserOptionAdapter(context, (OnItemClickListener) mSheet);
                    rv.setAdapter(adapter);
                    int width = Math.round((c[0] - 32) * d);
                    // The list binds knowing its width, as the sheet's does.
                    for (int pass = 0; pass < 2; pass++) {
                        rv.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(high, View.MeasureSpec.EXACTLY));
                        rv.layout(0, 0, width, high);
                        if (pass == 0) adapter.submitList(items);
                    }
                    View tile = rv.getChildAt(0);
                    TextView word = tile.findViewById(R.id.tile_options), meta = tile.findViewById(R.id.mime_duration);
                    View row = tile.findViewById(R.id.row_mime);
                    String at = tags[i] + " " + c[0] + " x" + c[1] + " ";
                    boolean rtl = rv.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                    // Not in a window: positions within the list.
                    android.graphics.Rect w = new android.graphics.Rect(), m = new android.graphics.Rect();
                    rv.offsetDescendantRectToMyCoords(word, w);
                    rv.offsetDescendantRectToMyCoords(meta, m);
                    float gap = (rtl ? m.left - (w.left + word.getWidth() - word.getPaddingStart())
                            : w.left + word.getPaddingStart() - (m.left + meta.getWidth())) / d;
                    float clear = row.getPaddingEnd() / d;
                    if (meta.getLayout().getEllipsisCount(0) > 0 || meta.getLayout().getLineWidth(0) > meta.getWidth() + 1) wrong.append(at).append("cut; ");
                    if (word.length() > 0 && gap < 8) wrong.append(at).append("word on the facts: ").append(gap).append("; ");
                    if (Math.abs(w.top + word.getTranslationY() + word.getBaseline() - m.top - meta.getBaseline()) > 1 && word.length() > 0) wrong.append(at).append("baseline ").append(w.top + word.getTranslationY() + word.getBaseline() - m.top - meta.getBaseline()).append("; ");
                    if (c[1] == 1f && word.length() == 0) wrong.append(at).append("no word; ");
                    if (word.getLayout().getWidth() > word.getWidth()) wrong.append(at).append("word out of sight; ");
                    words.append(word.length() > 0 ? word.getText() : "-").append(String.format(Locale.ROOT, "(%.0f) ", clear));
                    if (c[0] == 384) {
                        canvas.save();
                        canvas.translate((i % 4) * cell + 16 * d, (i / 4) * high + 8 * d);
                        rv.draw(canvas);
                        canvas.restore();
                    }
                    rv.setAdapter(null);
                }
                Log.i(TAG, "word " + tags[i] + " (384 x1.15, 360 x1, x1.3, 320 x1.3, 360 x2): " + words);
            }
            save(all, "14-languages-wide");
            assertEquals("", wrong.toString());
        });
    }

    /** The earlier pages' captures: a few rows and a line of pictures, the rest
     *  behind "Show all 9" and the covered picture, which opens and never
     *  downloads; a row downloads and has its options; what can't be seen is
     *  never selected. */
    @Test
    public void earlierFilesAreRows() {
        choose(720, false);
        openPage();
        int line = mApp.getResources().getInteger(R.integer.capture_columns);
        mEarlier = true;
        for (int i = 0; i < line + 2; i++) picture("Picture " + i, "pic" + i, 0xFF406080 + i * 0x101008);
        video("Forest", "forest", 0xFF5B8A6C, 720, 360);
        video("City", "city", 0xFF16243D, 2160);
        video("Orbit", "orbit", 0xFF1D1826, 1080, 720);
        video("Unknown", "unknown", 0xFF8FB39A);
        mEarlier = false;
        seedOne();
        int all = line + 2 + 4;
        waitFor("the captures", () -> captures() >= all + 2);
        openSheet();
        BrowserOptionAdapter adapter = (BrowserOptionAdapter) list().getAdapter();
        assertEquals("the page's own stays big", mApp().getString(R.string.capture_options), word("Snow"));
        assertEquals("three rows and a line of pictures", 1 + 1 + 3 + line, count(adapter));
        String show = mApp().getString(R.string.capture_show_all, all), less = mApp().getString(R.string.capture_show_less);
        assertEquals(show, toggle(adapter));
        shot("17-earlier");

        // Selecting: what is under the cover is not taken, and nothing opens.
        RecyclerView.ViewHolder snow = tile("Snow");
        onMain(() -> snow.itemView.findViewById(R.id.item).performLongClick());
        AtomicReference<Integer> taken = new AtomicReference<>();
        onMain(() -> {
            adapter.selectAll();
            taken.set(adapter.getSelectedSize());
        });
        assertEquals("what can be seen", 1 + 3 + line - 1, (int) taken.get());
        SystemClock.sleep(500);
        shot("18-earlier-selecting");
        press(cover(adapter));
        SystemClock.sleep(500);
        assertEquals("the list holds still", 1 + 1 + 3 + line, count(adapter));
        onMain(() -> ((BrowserOptionFragment) mSheet).invalidateActionMode());
        SystemClock.sleep(700);

        // The covered picture: everything is there, nothing was downloaded.
        press(cover(adapter));
        waitFor("all of them", () -> count(adapter) == 1 + 1 + 4 + 1 + line + 2);
        SystemClock.sleep(900);
        assertEquals(less, toggle(adapter));
        assertEquals("no cover left", -1, coverAt(adapter));
        assertEquals("no download", 0, rows("").size());
        shot("19-earlier-all");
        onMain(() -> list().scrollToPosition(1));
        SystemClock.sleep(500);
        AtomicReference<View> button = new AtomicReference<>();
        onMain(() -> button.set(list().findViewHolderForAdapterPosition(1).itemView.findViewById(R.id.section_toggle)));
        press(button.get());
        waitFor("the few again", () -> count(adapter) == 1 + 1 + 3 + line);
        SystemClock.sleep(700);

        // A row: its facts are what its tap saves, its arrow opens its options.
        assertEquals("720p · 0:40", facts("Forest"));
        openCaret("Forest");
        onMain(() -> options().requireView().findViewById(R.id.cancel_button).performClick());
        waitFor("back", () -> options() == null);
        SystemClock.sleep(700);
        assertEquals("no download from the arrow", 0, rows("").size());
        tap("Forest");
        waitFor("the row's own tap", () -> rows("forest-720p").size() == 1);
        waitFor("how far it is", () -> facts("Forest").matches("720p · .*\\d+.?%.*"));
        shot("20-earlier-downloading");
    }

    private int count(BrowserOptionAdapter adapter) {
        AtomicReference<Integer> out = new AtomicReference<>();
        onMain(() -> out.set(adapter.getItemCount()));
        return out.get();
    }

    /** What the earlier heading's button says. */
    private String toggle(BrowserOptionAdapter adapter) {
        AtomicReference<String> out = new AtomicReference<>();
        onMain(() -> {
            for (int i = 0; i < adapter.getItemCount(); i++) {
                CaptureItem item = adapter.getItemAt(i);
                if (item.type == CaptureItem.TYPE_EARLIER) {
                    out.set(mApp().getString(item.open ? R.string.capture_show_less : R.string.capture_show_all, item.count));
                    RecyclerView.ViewHolder h = list().findViewHolderForAdapterPosition(i);
                    if (h != null) out.set(((TextView) h.itemView.findViewById(R.id.section_toggle)).getText().toString());
                }
            }
        });
        return out.get();
    }

    private int coverAt(BrowserOptionAdapter adapter) {
        AtomicReference<Integer> out = new AtomicReference<>(-1);
        onMain(() -> {
            for (int i = 0; i < adapter.getItemCount(); i++) if (adapter.getItemAt(i).more > 0) out.set(i);
        });
        return out.get();
    }

    private View cover(BrowserOptionAdapter adapter) {
        int at = coverAt(adapter);
        assertTrue("a covered picture", at >= 0);
        onMain(() -> list().scrollToPosition(at));
        SystemClock.sleep(500);
        AtomicReference<View> out = new AtomicReference<>();
        onMain(() -> {
            TextView cover = list().findViewHolderForAdapterPosition(at).itemView.findViewById(R.id.square_more);
            assertTrue("seen: " + cover.getText(), cover.isShown() && cover.getText().toString().contains("3"));
            out.set(cover);
        });
        return out.get();
    }

    /** A finger in the middle of a view. */
    private void press(View v) {
        int[] at = new int[2];
        onMain(() -> v.getLocationOnScreen(at));
        long down = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    at[0] + v.getWidth() / 2f, at[1] + v.getHeight() / 2f, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            assertTrue(InstrumentationRegistry.getInstrumentation().getUiAutomation().injectInputEvent(e, true));
            e.recycle();
            SystemClock.sleep(60);
        }
    }

    /** The heading and its rows (at rest, downloading, a sound, one naming its
     *  site) in every language, at several widths and font sizes: no fact, no
     *  button and no heading is cut, and a row's words end before its arrow.
     *  Draws one of each language. */
    @Test
    public void earlierRowsInEveryLanguage() {
        choose(1080, true);
        openPage();
        seedOne();
        openSheet();
        String[] tags = {"en", "bg", "cs", "de", "es", "et", "fi", "fr", "hi", "in", "ja", "nl", "pl", "pt", "ru", "tr", "uk", "vi", "zh-CN", "ar"};
        BrowserMainActivity a = browser();
        onMain(() -> {
            float d = a.getResources().getDisplayMetrics().density;
            CaptureItem big = ((BrowserOptionAdapter) list().getAdapter()).getItemAt(0);
            List<CaptureItem> items = new ArrayList<>();
            items.add(CaptureItem.earlier(34, false, true, true, List.of("example.com", "radio.example")));
            CaptureMark[] marks = {null, CaptureMark.fromRow(Download.PROGRESS, 42, false, 0, "1920x1080"),
                    CaptureMark.fromRow(Download.FINISHED, 100, false, 0, "1920x1080")};
            for (int i = 0; i < marks.length; i++) {
                BrowserDownloadEntity e = new BrowserDownloadEntity(big.entity);
                e.setUid(i + 1);
                e.setFileName(i == 0 ? "Interview at sunrise above the valley, the whole conversation" : "Backstage");
                items.add(CaptureItem.row(e, i == 2, big.choice, marks[i]));
            }
            items.add(CaptureItem.earlier(34, true, true, true, List.of("example.com", "radio.example")));
            int cell = Math.round(384 * d), high = Math.round(320 * d), tall = Math.round(480 * d);
            Bitmap all = Bitmap.createBitmap(cell * 4, high * 5, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(all);
            canvas.drawColor(MaterialColors.getColor(a, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.WHITE));
            StringBuilder wrong = new StringBuilder();
            for (int i = 0; i < tags.length; i++) {
                for (float[] c : new float[][]{{384, 1.15f}, {360, 1f}, {360, 1.3f}, {320, 1.15f}, {411, 1.15f}}) {
                    Configuration config = new Configuration(a.getResources().getConfiguration());
                    config.setLocale(Locale.forLanguageTag(tags[i]));
                    config.fontScale = c[1];
                    Context context = new ContextThemeWrapper(a.createConfigurationContext(config), R.style.Theme_FireDown);
                    RecyclerView rv = new RecyclerView(context);
                    rv.setItemAnimator(null);
                    rv.setLayoutDirection(config.getLayoutDirection());
                    rv.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(context));
                    BrowserOptionAdapter adapter = new BrowserOptionAdapter(context, (OnItemClickListener) mSheet);
                    com.solarized.firedown.ui.CaptureSpacingDecoration.attach(rv);
                    rv.setAdapter(adapter);
                    int width = Math.round(c[0] * d);
                    for (int pass = 0; pass < 2; pass++) {
                        rv.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(tall, View.MeasureSpec.EXACTLY));
                        rv.layout(0, 0, width, tall);
                        if (pass == 0) adapter.submitList(items);
                    }
                    boolean rtl = rv.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                    if (rv.getChildCount() != items.size()) wrong.append(tags[i]).append(" not all laid out; ");
                    for (int k = 0; k < rv.getChildCount(); k++) {
                        View v = rv.getChildAt(k);
                        String at = tags[i] + " " + c[0] + " x" + c[1] + " #" + k + " ";
                        if (k == 0 || k == items.size() - 1) {
                            for (int id : new int[]{R.id.section_title, R.id.section_toggle}) {
                                TextView t = v.findViewById(id);
                                if (t.getLayout().getEllipsisCount(t.getLayout().getLineCount() - 1) > 0
                                        || t.getLayout().getLineMax(0) > t.getWidth() + 1) wrong.append(at).append("cut: ").append(t.getText()).append("; ");
                            }
                            continue;
                        }
                        TextView meta = v.findViewById(R.id.mime_duration);
                        View words = v.findViewById(R.id.bottom_block), arrow = v.findViewById(R.id.tile_options), image = v.findViewById(R.id.image);
                        if (meta.getLayout().getEllipsisCount(0) > 0 || meta.getRight() > ((View) meta.getParent()).getWidth()) wrong.append(at).append("cut: ").append(meta.getText()).append("; ");
                        // The arrow's ink is in the 28dp at its end.
                        float clear = (rtl ? words.getLeft() - arrow.getLeft() : arrow.getRight() - words.getRight()) / d;
                        if (clear < 32) wrong.append(at).append("words under the arrow; ");
                        float start = (rtl ? width - v.getRight() : v.getLeft()) / d + 4;
                        if (Math.abs(start - 16) > 0.6f) wrong.append(at).append("picture at ").append(start).append("; ");
                        if (image.getHeight() < 60 * d - 1 || v.getHeight() < 68 * d - 1) wrong.append(at).append("low; ");
                        // Hindi, Japanese and Chinese lines are taller (Android 15).
                        if (c[1] <= 1.15f && v.getHeight() > 78 * d) wrong.append(at).append("tall ").append(v.getHeight() / d).append("; ");
                    }
                    if (c[0] == 384) {
                        canvas.save();
                        canvas.translate((i % 4) * cell, (i / 4) * high);
                        canvas.clipRect(0, 0, cell, high);
                        rv.draw(canvas);
                        canvas.restore();
                    }
                    rv.setAdapter(null);
                }
            }
            save(all, "15-languages-rows");
            assertEquals("", wrong.toString());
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
        ArrayList<StreamEntity> streams = new ArrayList<>();
        for (int side : sides) {
            StreamEntity s = new StreamEntity();
            s.setCodecType(StreamInfo.CodecType.VIDEO.getValue());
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
        ArrayList<MediaTagEntity> tags = new ArrayList<>();
        tags.add(new MediaTagEntity(e.getUid(), "00:00:40", MediaTagEntity.TYPE_DURATION));
        e.setTags(tags);
        add(e);
    }

    /** What is added now belongs to another page of the tab. */
    private boolean mEarlier;

    private void picture(String name, String key, int color) {
        mServer.pictures.put(key, color);
        BrowserDownloadEntity e = entity(name, key);
        e.setMimeType("image/png");
        e.setType(UrlType.IMAGE.getValue());
        e.setFileUrl(mServer.url("/pic/" + key));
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
        e.setCreationTime(System.currentTimeMillis() - (mNextUid - 1_820_000_000) * 10_000L); // the first added is the newest
        AtomicReference<GeckoState> tab = new AtomicReference<>();
        onMain(() -> tab.set(mEntry.getGeckoStateDataRepository().peekCurrentGeckoState()));
        e.setVisitId(tab.get().getVisitId() + (mEarlier ? 1000 : 0));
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

    private void openSheet() { openSheet("Snow", "Live"); }

    private void openSheet(String... anyOf) {
        BrowserMainActivity a = browser();
        onMain(() -> a.findViewById(R.id.download_button).performClick());
        waitFor("the sheet", () -> sheet() != null && sheet().getView() != null && tile(anyOf) != null);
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
        View more = h.itemView.findViewById(R.id.item_download_action);
        assertTrue("no ⋮ on " + name, more == null || more.getVisibility() == View.GONE);
        return out.get();
    }

    private void tap(String name) {
        RecyclerView.ViewHolder h = tile(name);
        assertNotNull(name, h);
        onMain(() -> h.itemView.findViewById(R.id.item).performClick());
    }

    /** The tile shows its caret. */
    private boolean caret(String name) {
        RecyclerView.ViewHolder h = tile(name);
        AtomicReference<Boolean> out = new AtomicReference<>(false);
        if (h != null) onMain(() -> out.set(h.itemView.findViewById(R.id.tile_options).isShown()));
        return out.get();
    }

    private RecyclerView.ViewHolder mTile;

    /** The arrow's word, "" for none; seen whole, level with the facts and
     *  clear of them. */
    private String word(String name) {
        mTile = tile(name);
        if (mTile == null) return "?";
        AtomicReference<String> out = new AtomicReference<>();
        onMain(() -> {
            TextView w = mTile.itemView.findViewById(R.id.tile_options), meta = mTile.itemView.findViewById(R.id.mime_duration);
            out.set(w.getText().toString());
            if (w.length() == 0 || !w.isLaidOut() || w.isLayoutRequested()) return;
            int[] a = new int[2], b = new int[2];
            w.getLocationOnScreen(a);
            meta.getLocationOnScreen(b);
            float d = mApp.getResources().getDisplayMetrics().density;
            float gap = (a[0] + w.getPaddingStart() - b[0] - meta.getWidth()) / d;
            Log.i(TAG, String.format(Locale.ROOT, "word %s: baseline off by %d px, %.1f dp after the facts, %.0f dp wide to tap",
                    w.getText(), a[1] + w.getBaseline() - b[1] - meta.getBaseline(), gap, w.getWidth() / d));
            assertEquals("one baseline", b[1] + meta.getBaseline(), a[1] + w.getBaseline(), 1.01);
            assertTrue("clear of the facts: " + gap, gap >= 8);
            assertEquals("whole", 0, w.getLayout().getEllipsisCount(0));
        });
        return out.get();
    }

    private float titleSize(String name) {
        RecyclerView.ViewHolder h = tile(name);
        return h == null ? 0 : ((TextView) h.itemView.findViewById(R.id.file_name)).getTextSize();
    }

    /** Some of it is here, and its caret with it. */
    private boolean runs(String name) {
        return facts(name).matches(".*[1-9]\\d*.?%.*") && caret(name);
    }

    private void openCaret(String name) {
        assertTrue("a finger could reach it", caret(name));
        RecyclerView.ViewHolder h = tile(name);
        onMain(() -> h.itemView.findViewById(R.id.tile_options).performClick());
        waitFor("the options page", () -> options() != null && options().getView() != null);
    }

    /** What the options page's button says. */
    private String button() {
        options();
        AtomicReference<String> out = new AtomicReference<>();
        onMain(() -> out.set(((TextView) mOptions.requireView().findViewById(R.id.button)).getText().toString()));
        return out.get();
    }

    private void press() {
        options();
        onMain(() -> mOptions.requireView().findViewById(R.id.button).performClick());
    }

    /** A finger, this far from the tile's bottom end corner. */
    private void touch(String name, float fromEnd, float fromBottom) {
        View card = tile(name).itemView.findViewById(R.id.item);
        int[] at = new int[2];
        card.getLocationOnScreen(at);
        float x = at[0] + card.getWidth() - fromEnd, y = at[1] + card.getHeight() - fromBottom;
        long down = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            assertTrue(InstrumentationRegistry.getInstrumentation().getUiAutomation().injectInputEvent(e, true));
            e.recycle();
            SystemClock.sleep(60);
        }
    }

    private String sentence(String max, boolean captions) {
        Context c = mApp();
        return c.getString(R.string.capture_tap_downloads, (max == null ? c.getString(R.string.capture_tap_best)
                : c.getString(R.string.capture_quality_up_to, max)) + (captions ? " + " + c.getString(
                        R.string.capture_caption_language, Locale.getDefault().getLanguage().toUpperCase(Locale.ROOT)) : ""));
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

    /** The sheet's 16dp gutter: the title, the sentence and the first tile
     *  start on it, and the sentence is one line. */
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
            TextView choice = root.findViewById(R.id.capture_choice);
            choice.getLocationOnScreen(at);
            float words = (at[0] - sheet[0] + choice.getPaddingStart()) / d;
            float lineBottom = (at[1] + choice.getHeight()) / d;
            Log.i(TAG, String.format(Locale.ROOT, "margins %s: title %.1f, words %.1f, tile %.1f, line->next %.1f, sentence %.1f wide, %d line(s), font %.2f",
                    what, title, words, tileX, tileY - lineBottom, choice.getWidth() / d, choice.getLineCount(),
                    root.getResources().getConfiguration().fontScale));
            assertEquals("the title starts on the gutter", 16, title, 0.6);
            assertEquals("the words start on the gutter", 16, words, 0.6);
            assertEquals("the sentence on one line", 1, choice.getLineCount());
            assertEquals("the tile starts on the gutter", 16, tileX, 0.6);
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
        /** How long a file says nothing after its headers. */
        volatile long silence;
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
                    out.flush();
                    SystemClock.sleep(silence);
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
