package com.solarized.firedown.manager;

import android.os.Parcel;
import android.os.Parcelable;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.FFmpegTagEntity;
import com.solarized.firedown.ffmpegutils.FFmpegEntity;
import com.solarized.firedown.ffmpegutils.FFmpegUtils;
import com.solarized.firedown.hls.PageClearKeys;
import com.solarized.firedown.utils.FileUriHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable download request — carries only what the download pipeline needs.
 * Built from BrowserDownloadEntity at the moment the user taps "Download".
 * Replaces the pattern of parcelling the entire BrowserDownloadEntity through Intents.
 */
public class DownloadRequest implements Parcelable {

    private final String url;
    @Nullable private final String audioUrl;
    private final String name;
    private final String description;
    @Nullable private final String language;
    @Nullable private final String resolution;
    private final String origin;
    private final String mimeType;
    private final String headers;
    @Nullable private final String cookieHeader;
    private final int fileType;
    private final int videoNumber;
    private final int audioNumber;
    private final long fileLength;
    private final long durationTime;
    @Nullable private final String durationFormatted;
    private final boolean fileNameForced;
    /** The name is a capture's title (a page or a parser gave it), not one a
     *  person chose: the engine may shorten it (FileUriHelper.shortenTitle). */
    private final boolean titleFromCapture;
    /** The capture's full title (the row's file_title), kept apart from the
     *  name: the name may be shortened, or replaced by one the person typed
     *  in the Save dialog, and the title must survive both. */
    @Nullable private final String title;
    private final int sessionId;

    // SABR fields — shared (URL + config + PO token from BrowserDownloadEntity)
    @Nullable private final String sabrUrl;
    @Nullable private final String sabrConfig;
    @Nullable private final String sabrPoToken;
    @Nullable private final String sabrClientVersion;
    @Nullable private final String sabrVideoId;
    @Nullable private final String sabrVisitorData;

    // SABR fields — per-variant (from selected FFmpegEntity)
    private final int sabrVideoItag;
    @Nullable private final String sabrVideoLastModified;
    @Nullable private final String sabrVideoXtags;
    private final int sabrAudioItag;
    @Nullable private final String sabrAudioLastModified;
    @Nullable private final String sabrAudioXtags;
    @Nullable private final String sabrAudioTrackId;
    private final int sabrTargetHeight;
    private final boolean saveToVault;
    /** A WebVTT subtitle playlist muxed into the MP4 (the Java HLS path), or null. */
    @Nullable private final String subtitleUrl;
    /** Its language (BCP 47, "en"), or null. */
    @Nullable private final String subtitleLanguage;
    /**
     * The capture's picture (a poster URL, or a capture-frame: key), written
     * as an audio-only file's cover art; null for none.
     */
    @Nullable private final String coverUrl;
    /**
     * ClearKey keys the capture's page gave its player (KID hex to key hex),
     * copied from {@link PageClearKeys} when the download is queued: empty
     * when it gave none. Memory only (parcelled within the process).
     */
    private final HashMap<String, String> pageClearKeys;

    private DownloadRequest(Builder builder) {
        this.url = builder.url;
        this.audioUrl = builder.audioUrl;
        this.name = builder.name;
        this.description = builder.description;
        this.language = builder.language;
        this.resolution = builder.resolution;
        this.origin = builder.origin;
        this.mimeType = builder.mimeType;
        this.headers = builder.headers;
        this.cookieHeader = builder.cookieHeader;
        this.fileType = builder.fileType;
        this.videoNumber = builder.videoNumber;
        this.audioNumber = builder.audioNumber;
        this.fileLength = builder.fileLength;
        this.durationTime = builder.durationTime;
        this.durationFormatted = builder.durationFormatted;
        this.fileNameForced = builder.fileNameForced;
        this.titleFromCapture = builder.titleFromCapture;
        this.title = builder.title;
        this.sessionId = builder.sessionId;
        this.sabrUrl = builder.sabrUrl;
        this.sabrConfig = builder.sabrConfig;
        this.sabrPoToken = builder.sabrPoToken;
        this.sabrClientVersion = builder.sabrClientVersion;
        this.sabrVideoId = builder.sabrVideoId;
        this.sabrVisitorData = builder.sabrVisitorData;
        this.sabrVideoItag = builder.sabrVideoItag;
        this.sabrVideoLastModified = builder.sabrVideoLastModified;
        this.sabrVideoXtags = builder.sabrVideoXtags;
        this.sabrAudioItag = builder.sabrAudioItag;
        this.sabrAudioLastModified = builder.sabrAudioLastModified;
        this.sabrAudioXtags = builder.sabrAudioXtags;
        this.sabrAudioTrackId = builder.sabrAudioTrackId;
        this.sabrTargetHeight = builder.sabrTargetHeight;
        this.saveToVault = builder.saveToVault;
        this.subtitleUrl = builder.subtitleUrl;
        this.subtitleLanguage = builder.subtitleLanguage;
        this.coverUrl = builder.coverUrl;
        this.pageClearKeys = builder.pageClearKeys != null ? builder.pageClearKeys : new HashMap<>();
    }

    /**
     * The video's request with the caption chosen for it muxed in as a text
     * track, when the caption is an HLS subtitle rendition the Java HLS path
     * can read (the caption is still saved as its own .vtt as well: players
     * differ in what they show). Any other caption leaves the request as it is.
     */
    public static DownloadRequest withMuxedCaption(DownloadRequest video,
                                                   @Nullable BrowserDownloadEntity caption) {
        if (caption == null || caption.getType() != UrlType.HLS_SUBTITLE.getValue()
                || TextUtils.isEmpty(caption.getFileUrl())) {
            return video;
        }
        return video.toBuilder()
                .subtitleUrl(caption.getFileUrl())
                .subtitleLanguage(bracketedLanguage(caption.getFileName()))
                .build();
    }

    /** The "[en]" a subtitle's name ends with, or null. */
    @Nullable
    static String bracketedLanguage(@Nullable String name) {
        if (name == null) return null;
        int close = name.lastIndexOf(']');
        int open = close > 0 ? name.lastIndexOf('[', close) : -1;
        if (open < 0 || close - open < 2) return null;
        return name.substring(open + 1, close).trim();
    }

    // ========================================================================
    // Factory — build from BrowserDownloadEntity with selected stream
    // ========================================================================

    /**
     * Whether the download keeps the name the capture brought: a name the user
     * set (Save dialog, Mega's decrypted name), or one a parser or the page
     * gave THIS clip (an X post's text, a video's own title) — not a generic
     * page title. A server's Content-Disposition or a redirect's URL then never
     * replaces it; they only name a download that has no better name.
     */
    /**
     * Whether the entity's name is a TITLE a page or a parser gave (an X post's
     * text), which the engine may shorten (FileUriHelper.shortenTitle) — not a
     * name a person chose (fileNameForced), nor one from a server's
     * Content-Disposition or the URL (not namedByPage), nor a subtitle's
     * "title [lang]" (its title was shortened before the tag went on, and a cut
     * here would drop the tag that tells the tracks apart).
     */
    public static boolean titleFromCapture(BrowserDownloadEntity entity) {
        int type = entity.getType();
        return entity.isNamedByPage() && !entity.isFileNameForced()
                && type != UrlType.SUBTITLE.getValue() && type != UrlType.TIMEDTEXT.getValue()
                && type != UrlType.HLS_SUBTITLE.getValue();
    }

    static boolean keepsCapturedName(BrowserDownloadEntity entity) {
        return entity.isFileNameForced() || (entity.isNamedByPage() && !entity.isPageTitled());
    }

    /**
     * Creates a DownloadRequest from a BrowserDownloadEntity.
     * Applies the selected stream variant (or first variant if none selected).
     */
    public static DownloadRequest from(BrowserDownloadEntity entity) {
        Builder builder = new Builder(entity.getFileUrl())
                .name(entity.getFileName())
                .description(entity.getFileDescription())
                .language(tagText(entity, FFmpegTagEntity.TYPE_LANGUAGE))
                .resolution(tagText(entity, FFmpegTagEntity.TYPE_RESOLUTION))
                .origin(entity.getFileOrigin())
                .mimeType(entity.getMimeType())
                .headers(entity.getFileHeaders())
                .cookieHeader(entity.getCookieHeader())
                .fileType(entity.getType())
                .fileLength(entity.getFileLength())
                .durationTime(entity.getDurationTime())
                .durationFormatted(entity.getFileDuration())
                .fileNameForced(keepsCapturedName(entity))
                .titleFromCapture(titleFromCapture(entity))
                .title(titleFromCapture(entity) && !entity.isPageTitled() ? entity.getFileName() : null)
                .sessionId(entity.getSessionId())
                .saveToVault(entity.isIncognito())
                .sabrUrl(entity.getSabrUrl())
                .sabrConfig(entity.getSabrConfig())
                .sabrPoToken(entity.getSabrPoToken())
                .sabrClientVersion(entity.getSabrClientVersion())
                .sabrVideoId(entity.getSabrVideoId())
                .sabrVisitorData(entity.getSabrVisitorData())
                .coverUrl(entity.getFileThumbnail())
                .pageClearKeys(PageClearKeys.forTab(entity.getTabId()));

        // Apply best stream — sort by quality descending, pick first
        ArrayList<FFmpegEntity> streams = entity.getStreams();
        FFmpegEntity selected;
        if (streams != null && !streams.isEmpty()) {
            streams.sort(FFmpegUtils.FFmpegEntityComparator);
            selected = streams.get(0);
        } else {
            selected = entity.getSelectedStream();
        }
        if (selected != null) {
            applySabrFields(builder, selected);
            applyStreamResolution(builder, selected);
            String streamUrl = selected.getStreamUrl();
            if (!TextUtils.isEmpty(streamUrl)) {
                builder.url(streamUrl);
            }
            builder.audioUrl(selected.getStreamAudioUrl())
                    .videoNumber(selected.getVideoStreamNumber())
                    .audioNumber(selected.getAudioStreamNumber());
        } else {
            builder.videoNumber(entity.getVideoNumber())
                    .audioNumber(entity.getAudioNumber());
        }

        return builder.build();
    }

    /**
     * Creates a DownloadRequest for a specific variant selection.
     */
    public static DownloadRequest from(BrowserDownloadEntity entity, FFmpegEntity selectedStream) {
        Builder builder = new Builder(entity.getFileUrl())
                .name(entity.getFileName())
                .description(entity.getFileDescription())
                .language(tagText(entity, FFmpegTagEntity.TYPE_LANGUAGE))
                .resolution(tagText(entity, FFmpegTagEntity.TYPE_RESOLUTION))
                .origin(entity.getFileOrigin())
                .mimeType(entity.getMimeType())
                .headers(entity.getFileHeaders())
                .cookieHeader(entity.getCookieHeader())
                .fileType(entity.getType())
                .fileLength(entity.getFileLength())
                .durationTime(entity.getDurationTime())
                .durationFormatted(entity.getFileDuration())
                .fileNameForced(keepsCapturedName(entity))
                .titleFromCapture(titleFromCapture(entity))
                .title(titleFromCapture(entity) && !entity.isPageTitled() ? entity.getFileName() : null)
                .saveToVault(entity.isIncognito())
                .sessionId(entity.getSessionId())
                .sabrUrl(entity.getSabrUrl())
                .sabrConfig(entity.getSabrConfig())
                .sabrPoToken(entity.getSabrPoToken())
                .sabrClientVersion(entity.getSabrClientVersion())
                .sabrVideoId(entity.getSabrVideoId())
                .sabrVisitorData(entity.getSabrVisitorData())
                .coverUrl(entity.getFileThumbnail())
                .pageClearKeys(PageClearKeys.forTab(entity.getTabId()));

        if (selectedStream != null) {
            applySabrFields(builder, selectedStream);
            applyStreamResolution(builder, selectedStream);
            String streamUrl = selectedStream.getStreamUrl();
            if (!TextUtils.isEmpty(streamUrl)) {
                builder.url(streamUrl);
            }
            builder.audioUrl(selectedStream.getStreamAudioUrl())
                    .videoNumber(selectedStream.getVideoStreamNumber())
                    .audioNumber(selectedStream.getAudioStreamNumber());

            // The entity mime is video/mp4 (it represents the whole capture,
            // dominated by its video renditions). When the *selected* variant
            // is audio-only (no video stream), the
            // download is an audio file, so stamp it with an audio mime; the
            // output container/extension and the library row then read as audio
            // rather than video.
            if (selectedStream.isAudioOnly()) {
                builder.mimeType(FileUriHelper.MIMETYPE_AUDIO_MP4);
            }
        }

        return builder.build();
    }

    /** Text of the capture's tag of the given {@link FFmpegTagEntity} type, if any
     *  — e.g. TYPE_LANGUAGE ("English") for subtitles, TYPE_RESOLUTION
     *  ("1920x1080") for images. */
    @Nullable
    private static String tagText(BrowserDownloadEntity entity, int tagType) {
        ArrayList<FFmpegTagEntity> tags = entity.getTags();
        if (tags == null) {
            return null;
        }
        for (FFmpegTagEntity tag : tags) {
            if (tag != null && tag.getType() == tagType) {
                return tag.getText();
            }
        }
        return null;
    }

    /**
     * The picked video rendition's frame size as the download's resolution
     * ("1280x720", the images' format): the Captured sheet names the quality
     * of a running download from it, and the Downloads info sheet lists it.
     * A capture's own resolution tag (an image's, an SVG's encoded size)
     * wins; an audio-only rendition has none.
     */
    private static void applyStreamResolution(Builder builder, FFmpegEntity stream) {
        if (!TextUtils.isEmpty(builder.resolution)) {
            return;
        }
        if (stream.isAudioOnly() || stream.getWidth() <= 0 || stream.getHeight() <= 0) {
            return;
        }
        builder.resolution(String.format(Locale.US, "%dx%d", stream.getWidth(), stream.getHeight()));
    }

    /** Copy SABR per-variant fields from FFmpegEntity to builder */
    private static void applySabrFields(Builder builder, FFmpegEntity stream) {
        if (stream.hasSabrData()) {
            builder.sabrVideoItag(stream.getSabrVideoItag())
                    .sabrVideoLastModified(stream.getSabrVideoLastModified())
                    .sabrVideoXtags(stream.getSabrVideoXtags())
                    .sabrAudioItag(stream.getSabrAudioItag())
                    .sabrAudioLastModified(stream.getSabrAudioLastModified())
                    .sabrAudioXtags(stream.getSabrAudioXtags())
                    .sabrAudioTrackId(stream.getSabrAudioTrackId())
                    .sabrTargetHeight(stream.getSabrTargetHeight());
        }
    }

    /**
     * Returns a Builder pre-populated with this request's fields, so a
     * caller can produce a near-identical copy with one or two fields
     * overridden. Used by SaveFileDialog to apply the user's filename
     * edit on top of a request built upstream from a selected variant —
     * rebuilding via {@link #from} would lose stream selection.
     */
    public Builder toBuilder() {
        return new Builder(url)
                .audioUrl(audioUrl)
                .name(name)
                .description(description)
                .language(language)
                .resolution(resolution)
                .origin(origin)
                .mimeType(mimeType)
                .headers(headers)
                .cookieHeader(cookieHeader)
                .fileType(fileType)
                .videoNumber(videoNumber)
                .audioNumber(audioNumber)
                .fileLength(fileLength)
                .durationTime(durationTime)
                .durationFormatted(durationFormatted)
                .fileNameForced(fileNameForced)
                .titleFromCapture(titleFromCapture)
                .title(title)
                .sessionId(sessionId)
                .sabrUrl(sabrUrl)
                .sabrConfig(sabrConfig)
                .sabrPoToken(sabrPoToken)
                .sabrClientVersion(sabrClientVersion)
                .sabrVideoId(sabrVideoId)
                .sabrVisitorData(sabrVisitorData)
                .sabrVideoItag(sabrVideoItag)
                .sabrVideoLastModified(sabrVideoLastModified)
                .sabrVideoXtags(sabrVideoXtags)
                .sabrAudioItag(sabrAudioItag)
                .sabrAudioLastModified(sabrAudioLastModified)
                .sabrAudioXtags(sabrAudioXtags)
                .sabrAudioTrackId(sabrAudioTrackId)
                .sabrTargetHeight(sabrTargetHeight)
                .saveToVault(saveToVault)
                .subtitleUrl(subtitleUrl)
                .subtitleLanguage(subtitleLanguage)
                .coverUrl(coverUrl)
                .pageClearKeys(new HashMap<>(pageClearKeys));
    }

    // ========================================================================
    // Getters
    // ========================================================================

    public String getUrl()                  { return url; }
    @Nullable public String getAudioUrl()   { return audioUrl; }
    public String getName()                 { return name; }
    public String getDescription()          { return description; }
    @Nullable public String getLanguage()   { return language; }
    @Nullable public String getResolution() { return resolution; }
    public String getOrigin()               { return origin; }
    public String getMimeType()             { return mimeType; }
    public String getHeaders()              { return headers; }
    @Nullable public String getCookieHeader() { return cookieHeader; }
    public int getFileType()                { return fileType; }
    public int getVideoNumber()             { return videoNumber; }
    public int getAudioNumber()             { return audioNumber; }
    public long getFileLength()             { return fileLength; }
    public long getDurationTime()           { return durationTime; }
    @Nullable public String getDurationFormatted() { return durationFormatted; }
    public boolean isFileNameForced()       { return fileNameForced; }
    public boolean isTitleFromCapture()     { return titleFromCapture; }
    @Nullable public String getTitle()      { return title; }    public int getSessionId()               { return sessionId; }
    public boolean isSaveToVault() { return saveToVault; }
    @Nullable public String getSubtitleUrl() { return subtitleUrl; }
    @Nullable public String getSubtitleLanguage() { return subtitleLanguage; }
    @Nullable public String getCoverUrl()       { return coverUrl; }
    public HashMap<String, String> getPageClearKeys() { return pageClearKeys; }

    // SABR getters
    @Nullable public String getSabrUrl()                { return sabrUrl; }
    @Nullable public String getSabrConfig()             { return sabrConfig; }
    @Nullable public String getSabrPoToken()            { return sabrPoToken; }
    @Nullable public String getSabrClientVersion()      { return sabrClientVersion; }
    @Nullable public String getSabrVideoId()            { return sabrVideoId; }
    @Nullable public String getSabrVisitorData()        { return sabrVisitorData; }
    public int getSabrVideoItag()                       { return sabrVideoItag; }
    @Nullable public String getSabrVideoLastModified()  { return sabrVideoLastModified; }
    @Nullable public String getSabrVideoXtags()         { return sabrVideoXtags; }
    public int getSabrAudioItag()                       { return sabrAudioItag; }
    @Nullable public String getSabrAudioLastModified()  { return sabrAudioLastModified; }
    @Nullable public String getSabrAudioXtags()         { return sabrAudioXtags; }
    @Nullable public String getSabrAudioTrackId()       { return sabrAudioTrackId; }
    public int getSabrTargetHeight()                    { return sabrTargetHeight; }

    public boolean hasAudioUrl() {
        return audioUrl != null && !audioUrl.isEmpty();
    }

    public boolean hasSabrData() {
        return sabrUrl != null && !sabrUrl.isEmpty()
                && sabrConfig != null && !sabrConfig.isEmpty()
                && sabrVideoItag > 0 && sabrAudioItag > 0;
    }

    public StreamSelection toStreamSelection() {
        return new StreamSelection(videoNumber, audioNumber, audioUrl);
    }

    // ========================================================================
    // Builder
    // ========================================================================

    public static class Builder {
        private String url;
        private String audioUrl;
        private String name = "";
        private String description = "";
        private String language;
        private String resolution;
        private String origin = "";
        private String mimeType = "";
        private String headers = "";
        private String cookieHeader;
        private int fileType;
        private int videoNumber = -1;
        private int audioNumber = -1;
        private long fileLength;
        private long durationTime;
        private String durationFormatted;
        private boolean fileNameForced;
        private boolean titleFromCapture;
        private String title;
        private int sessionId;
        private String sabrUrl;
        private String sabrConfig;
        private String sabrPoToken;
        private String sabrClientVersion;
        private String sabrVideoId;
        private String sabrVisitorData;
        private int sabrVideoItag;
        private String sabrVideoLastModified;
        private String sabrVideoXtags;
        private int sabrAudioItag;
        private String sabrAudioLastModified;
        private String sabrAudioXtags;
        private String sabrAudioTrackId;
        private int sabrTargetHeight;
        private boolean saveToVault;
        private String subtitleUrl;
        private String subtitleLanguage;
        private String coverUrl;
        private HashMap<String, String> pageClearKeys;

        public Builder(String url) {
            this.url = url;
        }

        public Builder url(String url)                      { this.url = url; return this; }
        public Builder audioUrl(String audioUrl)            { this.audioUrl = audioUrl; return this; }
        public Builder name(String name)                    { this.name = name; return this; }
        public Builder description(String description)      { this.description = description; return this; }
        public Builder language(String language)            { this.language = language; return this; }
        public Builder resolution(String resolution)        { this.resolution = resolution; return this; }
        public Builder origin(String origin)                { this.origin = origin; return this; }
        public Builder mimeType(String mimeType)            { this.mimeType = mimeType; return this; }
        public Builder headers(String headers)              { this.headers = headers; return this; }
        public Builder cookieHeader(String cookieHeader)    { this.cookieHeader = cookieHeader; return this; }
        public Builder fileType(int fileType)               { this.fileType = fileType; return this; }
        public Builder videoNumber(int videoNumber)         { this.videoNumber = videoNumber; return this; }
        public Builder audioNumber(int audioNumber)         { this.audioNumber = audioNumber; return this; }
        public Builder fileLength(long fileLength)          { this.fileLength = fileLength; return this; }
        public Builder durationTime(long durationTime)      { this.durationTime = durationTime; return this; }
        public Builder durationFormatted(String formatted)  { this.durationFormatted = formatted; return this; }
        public Builder fileNameForced(boolean forced)       { this.fileNameForced = forced; return this; }
        public Builder titleFromCapture(boolean fromCapture) { this.titleFromCapture = fromCapture; return this; }
        public Builder title(String title)                  { this.title = title; return this; }
        public Builder sessionId(int sessionId)             { this.sessionId = sessionId; return this; }
        public Builder sabrUrl(String url)                  { this.sabrUrl = url; return this; }
        public Builder sabrConfig(String config)            { this.sabrConfig = config; return this; }
        public Builder sabrPoToken(String token)            { this.sabrPoToken = token; return this; }
        public Builder sabrClientVersion(String v)         { this.sabrClientVersion = v; return this; }
        public Builder sabrVideoId(String v)                { this.sabrVideoId = v; return this; }
        public Builder sabrVisitorData(String v)            { this.sabrVisitorData = v; return this; }
        public Builder sabrVideoItag(int itag)              { this.sabrVideoItag = itag; return this; }
        public Builder sabrVideoLastModified(String lmt)    { this.sabrVideoLastModified = lmt; return this; }
        public Builder sabrVideoXtags(String xtags)         { this.sabrVideoXtags = xtags; return this; }
        public Builder sabrAudioItag(int itag)              { this.sabrAudioItag = itag; return this; }
        public Builder sabrAudioLastModified(String lmt)    { this.sabrAudioLastModified = lmt; return this; }
        public Builder sabrAudioXtags(String xtags)         { this.sabrAudioXtags = xtags; return this; }
        public Builder sabrAudioTrackId(String id)          { this.sabrAudioTrackId = id; return this; }
        public Builder sabrTargetHeight(int height)         { this.sabrTargetHeight = height; return this; }

        public Builder saveToVault(boolean vault) { this.saveToVault = vault; return this; }
        public Builder subtitleUrl(String url) { this.subtitleUrl = url; return this; }
        public Builder subtitleLanguage(String language) { this.subtitleLanguage = language; return this; }
        public Builder coverUrl(String cover) { this.coverUrl = cover; return this; }
        public Builder pageClearKeys(HashMap<String, String> keys) { this.pageClearKeys = keys; return this; }

        public DownloadRequest build() {
            return new DownloadRequest(this);
        }
    }

    // ========================================================================
    // Parcelable
    // ========================================================================

    protected DownloadRequest(Parcel in) {
        url = in.readString();
        audioUrl = in.readString();
        name = in.readString();
        description = in.readString();
        language = in.readString();
        resolution = in.readString();
        origin = in.readString();
        mimeType = in.readString();
        headers = in.readString();
        cookieHeader = in.readString();
        fileType = in.readInt();
        videoNumber = in.readInt();
        audioNumber = in.readInt();
        fileLength = in.readLong();
        durationTime = in.readLong();
        durationFormatted = in.readString();
        fileNameForced = in.readByte() != 0;
        titleFromCapture = in.readByte() != 0;
        title = in.readString();
        sessionId = in.readInt();
        sabrUrl = in.readString();
        sabrConfig = in.readString();
        sabrPoToken = in.readString();
        sabrClientVersion = in.readString();
        sabrVideoId = in.readString();
        sabrVisitorData = in.readString();
        sabrVideoItag = in.readInt();
        sabrVideoLastModified = in.readString();
        sabrVideoXtags = in.readString();
        sabrAudioItag = in.readInt();
        sabrAudioLastModified = in.readString();
        sabrAudioXtags = in.readString();
        sabrAudioTrackId = in.readString();
        sabrTargetHeight = in.readInt();
        saveToVault = in.readByte() != 0;
        subtitleUrl = in.readString();
        subtitleLanguage = in.readString();
        coverUrl = in.readString();
        pageClearKeys = new HashMap<>();
        int keys = in.readInt();
        for (int i = 0; i < keys; i++) {
            pageClearKeys.put(in.readString(), in.readString());
        }
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeString(url);
        dest.writeString(audioUrl);
        dest.writeString(name);
        dest.writeString(description);
        dest.writeString(language);
        dest.writeString(resolution);
        dest.writeString(origin);
        dest.writeString(mimeType);
        dest.writeString(headers);
        dest.writeString(cookieHeader);
        dest.writeInt(fileType);
        dest.writeInt(videoNumber);
        dest.writeInt(audioNumber);
        dest.writeLong(fileLength);
        dest.writeLong(durationTime);
        dest.writeString(durationFormatted);
        dest.writeByte((byte) (fileNameForced ? 1 : 0));
        dest.writeByte((byte) (titleFromCapture ? 1 : 0));
        dest.writeString(title);
        dest.writeInt(sessionId);
        dest.writeString(sabrUrl);
        dest.writeString(sabrConfig);
        dest.writeString(sabrPoToken);
        dest.writeString(sabrClientVersion);
        dest.writeString(sabrVideoId);
        dest.writeString(sabrVisitorData);
        dest.writeInt(sabrVideoItag);
        dest.writeString(sabrVideoLastModified);
        dest.writeString(sabrVideoXtags);
        dest.writeInt(sabrAudioItag);
        dest.writeString(sabrAudioLastModified);
        dest.writeString(sabrAudioXtags);
        dest.writeString(sabrAudioTrackId);
        dest.writeInt(sabrTargetHeight);
        dest.writeByte((byte) (saveToVault ? 1 : 0));
        dest.writeString(subtitleUrl);
        dest.writeString(subtitleLanguage);
        dest.writeString(coverUrl);
        dest.writeInt(pageClearKeys.size());
        for (Map.Entry<String, String> e : pageClearKeys.entrySet()) {
            dest.writeString(e.getKey());
            dest.writeString(e.getValue());
        }
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<DownloadRequest> CREATOR = new Creator<>() {
        @Override
        public DownloadRequest createFromParcel(Parcel in) {
            return new DownloadRequest(in);
        }

        @Override
        public DownloadRequest[] newArray(int size) {
            return new DownloadRequest[size];
        }
    };
}