package com.solarized.firedown.data.entity;


import android.os.Parcel;
import android.os.Parcelable;
import android.text.TextUtils;
import android.util.Log;
import android.webkit.URLUtil;

import androidx.annotation.NonNull;
import com.solarized.firedown.ffmpegutils.FFmpegEntity;
import com.solarized.firedown.ffmpegutils.FFmpegUtils;
import com.solarized.firedown.geckoview.GeckoState;
import com.solarized.firedown.manager.UrlType;
import com.solarized.firedown.utils.BrowserHeaders;
import com.solarized.firedown.utils.DataUris;
import com.solarized.firedown.utils.Utils;
import com.solarized.firedown.utils.WebUtils;

import org.apache.commons.collections4.CollectionUtils;
import org.mozilla.geckoview.WebResponse;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;


public class BrowserDownloadEntity implements Parcelable, Comparable<BrowserDownloadEntity> {

    private static final String TAG = BrowserDownloadEntity.class.getSimpleName();

    int uid;

    int sessionId;

    int tabId;

    /** Navigation-visit id at capture time, assigned by the browser's own
     *  onLocationChange (see GeckoState#getVisitId). Identifies which page
     *  visit within a tab this capture belongs to, independent of how any
     *  extension spelled the origin URL — the unified anchor for the
     *  session-aware Captured view. 0 = unknown/never stamped. */
    int visitId;

    /** Load sequence pending in the tab when this was captured (0 = none):
     *  a capture that arrived BEFORE the navigation committed, whose
     *  {@link #visitId} is therefore the previous page's. Resolved by
     *  BrowserDownloadRepository.resolvePendingVisit once the commit moves
     *  the id — see GeckoState.mLoadSeq. */
    int pendingLoadSeq;

    int fileType;

    int videoNumber;

    int audioNumber;

    long fileLength;

    long updateTime;

    long creationTime;

    long durationTime;

    String requestId;

    String fileDescription;

    String fileDuration;

    String fileName;

    String fileUrl;

    String fileTitle;

    String mimeType;

    String fileOrigin;

    String fileHeaders;

    String fileThumbnail;

    String cookieHeader;

    // SABR shared data (same for all variants of a video)
    String sabrUrl;
    String sabrConfig;
    String sabrPoToken;
    String sabrClientVersion;
    String sabrVideoId;
    String sabrVisitorData;

    ArrayList<FFmpegEntity> mStreams;

    ArrayList<FFmpegTagEntity> mTags;

    /** Selectable audio tracks of a multi-audio-track video (YouTube
     *  auto-dubbing). Null/empty for everything else — the variant picker's
     *  audio-track section hides. Shared across all quality variants. */
    ArrayList<AudioTrackEntity> mAudioTracks;

    boolean fileNameForced;

    /** The name came from the page or a parser (the emit's name), not from
     *  the URL. A later capture of the same image that the page names gives
     *  its name to one that only had the URL's (see
     *  {@code BrowserDownloadRepository#adoptPageName}). */
    boolean namedByPage;

    /** The name is the PAGE's title, not one that names this clip (the
     *  catcher or the page-state bridge found nothing better). A later
     *  capture of the same media that names the clip itself renames it
     *  (see {@code BrowserDownloadRepository#adoptPageName}). */
    boolean pageTitled;
    /** A subtitle track: the uid of the video whose playlist lists it; 0 when unknown. */
    int captionOf;

    /** Files of this same clip the emit folded beside its URL (a player's
     *  progressive renditions beside the HLS master it plays). A single
     *  capture of one of them is this capture (see
     *  {@code CaptureRenditions#listsUrl}). Null for most captures. */
    ArrayList<String> siblingUrls;

    boolean hasVariants;

    boolean isAudio;

    /** Perceptual (dHash) signature of the image content, 0 when unknown.
     *  Drives content-based de-duplication of images (see
     *  {@code BrowserDownloadRepository#isPresent}). */
    long pHash;

    // Transient — not parcelled. Set right before download starts.
    int selectedStreamIndex = -1;

    boolean incognito;


    public BrowserDownloadEntity(GeckoState geckoState){
        WebResponse response = geckoState.getWebResponse();
        String origin = geckoState.getEntityUri();
        int sessionId = geckoState.getEntityId();
        boolean isGecko = response.body != null;
        String mimeType = response.headers.get(BrowserHeaders.CONTENT_TYPE);
        String contentDisposition = response.headers.get(BrowserHeaders.CONTENT_DISPOSITION);
        // A data: URL is the file; the entity keeps its header only (DataUris).
        // The body stream carries the bytes, and the whole URL would otherwise
        // ride every Parcel and row this entity reaches.
        String uri = DataUris.stripPayload(response.uri);
        String fileName = WebUtils.getFileNameFromURL(uri);
        String contentName = WebUtils.getFileNameFromDisposition(contentDisposition);
        String contentLength = response.headers.get(BrowserHeaders.CONTENT_LENGTH);
        long length = WebUtils.getLengthFromHeaders(contentLength);
        setSessionId(sessionId);
        setUid(UUID.randomUUID().hashCode());
        setFileName(TextUtils.isEmpty(contentName) ? fileName : contentName);
        setFileLength(length);
        setMimeType(mimeType);
        setFileUrl(uri);
        setHeaders(response.headers);
        setType(isGecko ? UrlType.GECKO.getValue() : UrlType.FILE.getValue());
        setFileOrigin(origin);
    }


    public BrowserDownloadEntity(){
        audioNumber = -1;
        videoNumber = -1;
        mTags = new ArrayList<>();
        mStreams = new ArrayList<>();
        creationTime = System.currentTimeMillis();
    }


    protected BrowserDownloadEntity(Parcel in) {
        uid = in.readInt();
        sessionId = in.readInt();
        tabId = in.readInt();
        visitId = in.readInt();
        pendingLoadSeq = in.readInt();
        fileType = in.readInt();
        videoNumber = in.readInt();
        audioNumber = in.readInt();
        fileLength = in.readLong();
        updateTime = in.readLong();
        creationTime = in.readLong();
        durationTime = in.readLong();
        requestId = in.readString();
        fileDescription = in.readString();
        fileDuration = in.readString();
        fileName = in.readString();
        fileUrl = in.readString();
        fileTitle = in.readString();
        mimeType = in.readString();
        fileOrigin = in.readString();
        fileHeaders = in.readString();
        fileThumbnail = in.readString();
        mStreams = in.createTypedArrayList(FFmpegEntity.CREATOR);
        mTags = in.createTypedArrayList(FFmpegTagEntity.CREATOR);
        fileNameForced = in.readByte() != 0;
        hasVariants = in.readByte() != 0;
        isAudio= in.readByte() != 0;
        cookieHeader = in.readString();
        sabrUrl = in.readString();
        sabrConfig = in.readString();
        sabrPoToken = in.readString();
        sabrClientVersion = in.readString();
        sabrVideoId = in.readString();
        sabrVisitorData = in.readString();
        incognito = in.readByte() != 0;
        pHash = in.readLong();
        mAudioTracks = in.createTypedArrayList(AudioTrackEntity.CREATOR);
        namedByPage = in.readByte() != 0;
        pageTitled = in.readByte() != 0;
        siblingUrls = in.createStringArrayList();
        captionOf = in.readInt();
    }

    public static final Creator<BrowserDownloadEntity> CREATOR = new Creator<>() {
        @Override
        public BrowserDownloadEntity createFromParcel(Parcel in) {
            return new BrowserDownloadEntity(in);
        }

        @Override
        public BrowserDownloadEntity[] newArray(int size) {
            return new BrowserDownloadEntity[size];
        }
    };


    public String getFileTitle() {
        return fileTitle;
    }

    public void setFileTitle(String fileTitle) {
        this.fileTitle = fileTitle;
    }

    public long getFileLength() {return fileLength;}

    public int getAudioNumber(){
        return audioNumber;
    }

    public int getVideoNumber(){
        return videoNumber;
    }

    public String getFileOrigin() {
        return fileOrigin;
    }

    public String getFileThumbnail() {
        return fileThumbnail;
    }

    public long getDurationTime() {
        return durationTime;
    }

    public long getCreationTime() {
        return creationTime;
    }

    public String getFileName() {
        return fileName;
    }

    public String getMimeType() {
        return mimeType;
    }

    public int getSessionId() {
        return sessionId;
    }

    public String getFileUrl() {
        return fileUrl;
    }

    public String getFileDuration() {
        return fileDuration;
    }

    public String getFileHeaders() {
        return fileHeaders;
    }

    public int getType() {
        return fileType;
    }


    public String getCookieHeader() {
        return cookieHeader;
    }

    public void setCookieHeader(String cookieHeader) {
        this.cookieHeader = cookieHeader;
    }

    public void setFileDescription(String fileDescription) {
        this.fileDescription = fileDescription;
    }

    public String getFileDescription() {
        return fileDescription;
    }

    public void setCreationTime(long creationTime) {
        this.creationTime = creationTime;
    }

    public void setFileThumbnail(String fileThumbnail) {
        this.fileThumbnail = fileThumbnail;
    }

    public void setFileNameForced(boolean fileNameForced) {
        this.fileNameForced = fileNameForced;
    }

    public boolean isFileNameForced() {
        return fileNameForced;
    }

    public void setNamedByPage(boolean namedByPage) {
        this.namedByPage = namedByPage;
    }

    public boolean isNamedByPage() {
        return namedByPage;
    }

    public int getCaptionOf() {
        return captionOf;
    }

    public void setCaptionOf(int uid) {
        this.captionOf = uid;
    }

    public void setPageTitled(boolean pageTitled) {
        this.pageTitled = pageTitled;
    }

    public boolean isPageTitled() {
        return pageTitled;
    }

    public void setSiblingUrls(ArrayList<String> siblingUrls) {
        this.siblingUrls = siblingUrls;
    }

    public ArrayList<String> getSiblingUrls() {
        return siblingUrls;
    }

    public void setDurationTime(long durationTime) {
        this.durationTime = durationTime;
    }

    public ArrayList<FFmpegTagEntity> getTags() {
        return mTags;
    }

    public void setTags(ArrayList<FFmpegTagEntity> mTags) {
        this.mTags = mTags;
    }

    public ArrayList<FFmpegEntity> getStreams() {
        return mStreams;
    }

    public void setStreams(ArrayList<FFmpegEntity> mStreams) {
        this.mStreams = mStreams;
    }

    public ArrayList<AudioTrackEntity> getAudioTracks() {
        return mAudioTracks;
    }

    public void setAudioTracks(ArrayList<AudioTrackEntity> audioTracks) {
        this.mAudioTracks = audioTracks;
    }

    public void setSelectedStreamIndex(int index) {
        this.selectedStreamIndex = index;
    }

    public int getSelectedStreamIndex() {
        return selectedStreamIndex;
    }

    /**
     * Returns the FFmpegEntity the user selected in the variant picker.
     * Falls back to the first stream when variants exist but no explicit
     * selection was made (e.g. direct download without opening the picker).
     * Returns null for single-stream downloads with no variants.
     */
    public FFmpegEntity getSelectedStream() {
        if (mStreams == null || mStreams.isEmpty()) return null;
        if (selectedStreamIndex >= 0 && selectedStreamIndex < mStreams.size()) {
            return mStreams.get(selectedStreamIndex);
        }
        // Default to first (best quality — already sorted by VariantProcessor/adapter)
        if (hasVariants || mStreams.size() > 0) {
            return mStreams.get(0);
        }
        return null;
    }

    public void setFileDuration(long durationUs){
        Log.d(TAG, "setFileDuration: " + durationUs);
        // All callers feed microseconds — FFprobe natively, and the JS path
        // (background.js → JsonHelper → GeckoInspectTask) after the ms→µs
        // conversion. The formatter takes microseconds too; consumers that
        // need milliseconds should divide getDurationTime() by 1000.
        setDurationTime(durationUs);
        if (durationUs > 0) {
            fileDuration = FFmpegUtils.getFileDuration(durationUs);
        }
    }

    public void setAudio(boolean audio) {
        isAudio = audio;
    }

    public boolean isAudio() {
        return isAudio;
    }

    public void setVideoNumber(int number){
        videoNumber = number;
    }

    public void setAudioNumber(int number){
        audioNumber = number;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public boolean getHasVariants() {
        return hasVariants;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setSessionId(int sessionId) {
        this.sessionId = sessionId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public void setFileUrl(String fileUrl) {
        this.fileUrl = fileUrl;
    }

    public int getUid() {
        return uid;
    }


    public void setUid(int id) {
        this.uid = id;
    }

    public void setHeaders(Map<String, String> headers) {
        this.fileHeaders = Utils.mapToString(headers);
    }

    public void setHasVariants(boolean hasVariants) {
        this.hasVariants = hasVariants;
    }

    public void setMimeType(String mimeType) { this.mimeType = mimeType; }

    public long getPHash() { return pHash; }

    public void setPHash(long pHash) { this.pHash = pHash; }

    public void setFileLength(long length){
        this.fileLength = length;
    }

    public void setFileOrigin(String origin){
        this.fileOrigin = origin;
    }

    public void setUpdateTime(long updateTime) {
        this.updateTime = updateTime;
    }

    public long getUpdateTime() {
        return updateTime;
    }

    public void setType(int type){
        this.fileType = type;
    }

    public void setTabId(int sessionId) {
        this.tabId = sessionId;
    }

    public int getTabId() {
        return tabId;
    }

    public void setVisitId(int visitId) {
        this.visitId = visitId;
    }

    public int getVisitId() {
        return visitId;
    }

    public void setPendingLoadSeq(int pendingLoadSeq) {
        this.pendingLoadSeq = pendingLoadSeq;
    }

    public int getPendingLoadSeq() {
        return pendingLoadSeq;
    }

    // SABR getters/setters

    public String getSabrUrl() {
        return sabrUrl;
    }

    public void setSabrUrl(String sabrUrl) {
        this.sabrUrl = sabrUrl;
    }

    public String getSabrConfig() {
        return sabrConfig;
    }

    public void setSabrConfig(String sabrConfig) {
        this.sabrConfig = sabrConfig;
    }

    public String getSabrPoToken() {
        return sabrPoToken;
    }

    public void setSabrPoToken(String sabrPoToken) {
        this.sabrPoToken = sabrPoToken;
    }

    public String getSabrClientVersion() {
        return sabrClientVersion;
    }

    public void setSabrClientVersion(String v) {
        this.sabrClientVersion = v;
    }

    public String getSabrVideoId() {
        return sabrVideoId;
    }

    public void setSabrVideoId(String v) {
        this.sabrVideoId = v;
    }

    public String getSabrVisitorData() {
        return sabrVisitorData;
    }

    public void setSabrVisitorData(String v) {
        this.sabrVisitorData = v;
    }

    public boolean isIncognito() { return incognito; }

    public void setIncognito(boolean incognito) { this.incognito = incognito; }


    public BrowserDownloadEntity(BrowserDownloadEntity entity){
        this.uid = entity.getUid();
        this.sessionId = entity.getSessionId();
        this.fileType = entity.getType();
        this.fileName = entity.getFileName();
        this.mimeType = entity.getMimeType();
        this.fileUrl = entity.getFileUrl();
        this.fileDescription = entity.getFileDescription();
        this.fileTitle = entity.getFileTitle();
        this.fileLength = entity.getFileLength();
        this.fileHeaders = entity.getFileHeaders();
        this.fileOrigin = entity.getFileOrigin();
        this.fileDuration = entity.getFileDuration();
        this.mStreams = entity.getStreams() != null
                ? new ArrayList<>(entity.getStreams()) : new ArrayList<>();
        this.audioNumber = entity.getAudioNumber();
        this.videoNumber = entity.getVideoNumber();
        this.hasVariants = entity.getHasVariants();
        this.tabId = entity.getTabId();
        this.visitId = entity.getVisitId();
        this.pendingLoadSeq = entity.getPendingLoadSeq();
        this.requestId = entity.getRequestId();
        this.updateTime = entity.getUpdateTime();
        this.creationTime = entity.getCreationTime();
        this.durationTime = entity.getDurationTime();
        this.fileNameForced = entity.isFileNameForced();
        this.namedByPage = entity.isNamedByPage();
        this.pageTitled = entity.isPageTitled();
        this.siblingUrls = entity.getSiblingUrls() != null
                ? new ArrayList<>(entity.getSiblingUrls()) : null;
        this.captionOf = entity.getCaptionOf();
        this.fileThumbnail = entity.getFileThumbnail();
        this.mTags = entity.getTags();
        this.isAudio = entity.isAudio();
        this.cookieHeader = entity.getCookieHeader();
        this.sabrUrl = entity.getSabrUrl();
        this.sabrConfig = entity.getSabrConfig();
        this.sabrPoToken = entity.getSabrPoToken();
        this.sabrClientVersion = entity.getSabrClientVersion();
        this.sabrVideoId = entity.getSabrVideoId();
        this.sabrVisitorData = entity.getSabrVisitorData();
        this.incognito = entity.isIncognito();
        this.pHash = entity.getPHash();
        this.mAudioTracks = entity.getAudioTracks() != null
                ? new ArrayList<>(entity.getAudioTracks()) : null;
    }


    public boolean isEmpty(){
        String url = getFileUrl();
        return TextUtils.isEmpty(url) || !URLUtil.isValidUrl(url);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeInt(uid);
        dest.writeInt(sessionId);
        dest.writeInt(tabId);
        dest.writeInt(visitId);
        dest.writeInt(pendingLoadSeq);
        dest.writeInt(fileType);
        dest.writeInt(videoNumber);
        dest.writeInt(audioNumber);
        dest.writeLong(fileLength);
        dest.writeLong(updateTime);
        dest.writeLong(creationTime);
        dest.writeLong(durationTime);
        dest.writeString(requestId);
        dest.writeString(fileDescription);
        dest.writeString(fileDuration);
        dest.writeString(fileName);
        dest.writeString(fileUrl);
        dest.writeString(fileTitle);
        dest.writeString(mimeType);
        dest.writeString(fileOrigin);
        dest.writeString(fileHeaders);
        dest.writeString(fileThumbnail);
        dest.writeTypedList(mStreams);
        dest.writeTypedList(mTags);
        dest.writeByte((byte) (fileNameForced ? 1 : 0));
        dest.writeByte((byte) (hasVariants ? 1 : 0));
        dest.writeByte((byte) (isAudio ? 1 : 0));
        dest.writeString(cookieHeader);
        dest.writeString(sabrUrl);
        dest.writeString(sabrConfig);
        dest.writeString(sabrPoToken);
        dest.writeString(sabrClientVersion);
        dest.writeString(sabrVideoId);
        dest.writeString(sabrVisitorData);
        dest.writeByte((byte) (incognito ? 1 : 0));
        dest.writeLong(pHash);
        dest.writeTypedList(mAudioTracks);
        dest.writeByte((byte) (namedByPage ? 1 : 0));
        dest.writeByte((byte) (pageTitled ? 1 : 0));
        dest.writeStringList(siblingUrls);
        dest.writeInt(captionOf);
    }

    public static boolean isEqual(BrowserDownloadEntity oldItem, BrowserDownloadEntity newItem){

        if(oldItem == null && newItem == null) {
            return true;
        } else if(oldItem != null && newItem != null){
            return oldItem.getFileName() != null && oldItem.getFileName().equals(newItem.getFileName())
                    && oldItem.getFileUrl() != null && oldItem.getFileUrl().equals(newItem.getFileUrl())
                    && oldItem.getFileTitle() != null && oldItem.getFileTitle().equals(newItem.getFileTitle())
                    && oldItem.getFileOrigin() != null && oldItem.getFileOrigin().equals(newItem.getFileOrigin())
                    && oldItem.getFileDescription() != null && oldItem.getFileDescription().equals(newItem.getFileDescription())
                    && oldItem.getFileDuration() != null && oldItem.getFileDuration().equals(newItem.getFileDuration())
                    && oldItem.getMimeType() != null && oldItem.getMimeType().equals(newItem.getMimeType())
                    && oldItem.getStreams() != null && newItem.getStreams() != null && CollectionUtils.isEqualCollection(oldItem.getStreams(), newItem.getStreams())
                    && oldItem.getTags() != null && newItem.getTags() != null && CollectionUtils.isEqualCollection(oldItem.getTags(), newItem.getTags())
                    && oldItem.getFileHeaders() != null && (oldItem.getFileHeaders().equals(newItem.getFileHeaders()));
        } else{
            return false;
        }
    }

    @Override
    public int compareTo(BrowserDownloadEntity o) {
        return Long.compare(creationTime, (o).getCreationTime());
    }
}