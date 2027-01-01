package com.solarized.firedown.data.entity;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

import com.solarized.firedown.data.Download;

/**
 * Indices match the actual paging query shapes in DownloadDao:
 *
 * <ul>
 *   <li>(file_safe, file_date) — getDownloads / getSafe, the default
 *       sort. Also the filter the per-group aggregator walks.</li>
 *   <li>(file_safe, file_status) — the (file_status IN (0,2)) DESC
 *       expression in every paging ORDER BY (SQLite can use the
 *       leading (file_safe, file_status) pair to pre-partition rows
 *       before the secondary sort).</li>
 * </ul>
 *
 * Other sort orderings (name / size / origin_url) still fall back to
 * sort-on-scan within each (file_safe, file_status) partition. Not
 * worth a third / fourth composite index for write-rare sort modes
 * — the partition is already small enough after the first two
 * columns.
 */
@Entity(tableName = "download",
        indices = {
                @Index(value = {"file_safe", "file_date"}),
                @Index(value = {"file_safe", "file_status"})
        })
public class DownloadEntity implements Download, Parcelable {

    @PrimaryKey
    public int uid;

    @ColumnInfo(name = "file_parent_id")
    public int fileParentId;

    @ColumnInfo(name = "file_headers")
    public String fileHeaders;

    @ColumnInfo(name = "file_type")
    public int fileType;

    @ColumnInfo(name = "file_url")
    public String fileUrl;

    @ColumnInfo(name = "file_name")
    public String fileName;

    @ColumnInfo(name = "file_img")
    public String fileImg;

    @ColumnInfo(name = "file_desc")
    public String fileDescription;

    @ColumnInfo(name = "file_path")
    public String filePath;

    @ColumnInfo(name = "file_mime_type")
    public String fileMimeType;

    @ColumnInfo(name = "file_origin_url")
    public String fileOriginUrl;

    @ColumnInfo(name = "file_progress")
    public int fileProgress;

    @ColumnInfo(name = "file_date")
    public long fileDate;

    @ColumnInfo(name = "file_size")
    public long fileSize;

    @ColumnInfo(name = "file_live")
    public boolean fileLive;

    @ColumnInfo(name = "file_error_message")
    public int fileErrorType;

    @ColumnInfo(name = "file_status")
    public int fileStatus;

    @ColumnInfo(name = "file_encrypted")
    public boolean fileEncrypted;

    @ColumnInfo(name = "file_thumbnail_duration")
    public long fileThumbnailDuration;

    @ColumnInfo(name = "file_duration")
    public long fileDuration;

    @ColumnInfo(name = "file_duration_formatted")
    public String fileDurationFormatted;

    @ColumnInfo(name = "file_safe", defaultValue = "0")
    public boolean fileSafe;

    /**
     * Negative cache for the Glide thumbnail pipeline. Set to true once
     * every decoder in the chain has failed for a completed file —
     * audio with no embedded cover, video with no decodable frame at t=0,
     * mp4 with no video track, corrupt media, anything no decoder here reads.
     *
     * <p>When true, {@code GlideHelper.load} short-circuits to the static
     * mime-type icon without spinning up {@code MediaMetadataRetriever}
     * again. Previously each paging access
     * re-ran the whole failing chain (binder + Stagefright init) for hundreds of milliseconds of wasted work and matching
     * GC pressure that pauses the UI.</p>
     *
     * <p>Only set when {@code fileStatus == Download.STATUS_COMPLETE}
     * so an in-flight download isn't permanently poisoned by a failure
     * caused by a partial file.</p>
     */
    @ColumnInfo(name = "file_thumbnail_unavailable", defaultValue = "0")
    public boolean fileThumbnailUnavailable;

    // Humanised subtitle language (e.g. "English", "English (auto)"), carried
    // from the capture's TYPE_LANGUAGE tag. Null for non-subtitle downloads.
    @ColumnInfo(name = "file_language")
    public String fileLanguage;

    // Image resolution ("1920x1080"), carried from the capture's TYPE_RESOLUTION
    // tag. Null for non-image downloads.
    @ColumnInfo(name = "file_resolution")
    public String fileResolution;

    // The capture's full title (an X post's whole text), when a page or a
    // parser named the download: the file name is cut to fit
    // (FileUriHelper.shortenTitle), this is not. Searched with the name and
    // shown in the Info sheet. Null when the name was typed, a server's or
    // the URL's.
    @ColumnInfo(name = "file_title")
    public String fileTitle;

    // A live RECORDING: set only when a strategy said so (onLiveStream).
    // Not file_live, which also marks any download of unknown length, whose
    // partial a Retry resumes. A Retry never writes over a recording's file
    // (DownloadEngine.resumeDownloadTaskToExecutor). Rows from before v16 read 0.
    @ColumnInfo(name = "file_recording", defaultValue = "0")
    public boolean fileRecording;

    // The separate sound of a download made of two tracks (fileUrl is the
    // video's): a Retry needs both. Null for everything else, and for rows
    // from before v17.
    @ColumnInfo(name = "file_audio_url")
    public String fileAudioUrl;


    protected DownloadEntity(Parcel in) {
        uid = in.readInt();
        fileParentId = in.readInt();
        fileHeaders = in.readString();
        fileType = in.readInt();
        fileUrl = in.readString();
        fileName = in.readString();
        fileImg = in.readString();
        fileDescription = in.readString();
        filePath = in.readString();
        fileMimeType = in.readString();
        fileOriginUrl = in.readString();
        fileProgress = in.readInt();
        fileDate = in.readLong();
        fileSize = in.readLong();
        fileLive = in.readByte() != 0;
        fileErrorType = in.readInt();
        fileStatus = in.readInt();
        fileEncrypted = in.readByte() != 0;
        fileSafe = in.readByte() != 0;
        fileThumbnailDuration = in.readLong();
        fileDuration = in.readLong();
        fileDurationFormatted = in.readString();
        fileThumbnailUnavailable = in.readByte() != 0;
        fileLanguage = in.readString();
        fileResolution = in.readString();
        fileTitle = in.readString();
        fileRecording = in.readByte() != 0;
        fileAudioUrl = in.readString();
    }

    public static final Creator<DownloadEntity> CREATOR = new Creator<>() {
        @Override
        public DownloadEntity createFromParcel(Parcel in) {
            return new DownloadEntity(in);
        }

        @Override
        public DownloadEntity[] newArray(int size) {
            return new DownloadEntity[size];
        }
    };

    public int getId(){
        return uid;
    }

    @Override
    public int getParentId() {
        return fileParentId;
    }

    /** The video a subtitle was added to from the player (0 = none). */
    public void setParentId(int parentId) {
        fileParentId = parentId;
    }


    public void setId(int id){
        uid = id;
    }

    public int getFileErrorType(){
        return fileErrorType;
    }

    @Override
    public int getFileType() {
        return fileType;
    }

    public void setFileType(int type) {
        fileType = type;
    }

    @Override
    public String getOriginUrl() {
        return fileOriginUrl;
    }

    public void setFileOriginUrl(String origin) {
        fileOriginUrl = origin;
    }

    @Override
    public String getDurationFormatted() {
        return fileDurationFormatted;
    }

    @Override
    public int hashCode() {
        return uid;
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        if(obj instanceof DownloadEntity newEntity) {
            return uid == newEntity.getId();
        }
        return super.equals(obj);
    }


    @Override
    public String getFileHeaders() {
        return fileHeaders;
    }

    public void setFileHeaders(String headers) {
        fileHeaders = headers;
    }

    @Override
    public int getFileStatus() {
        return fileStatus;
    }

    public String getFileStatusDescription() {
        return switch (fileStatus) {
            case Download.ERROR -> "ERROR";
            case Download.FINISHED -> "FINISHED";
            case Download.PROGRESS -> "PROGRESS";
            case Download.QUEUED -> "QUEUED";
            default -> "UNKNOWN";
        };
    }

    public void setFileStatus(int status) {
        fileStatus = status;
    }

    public void setFileErrorType(int type){
        fileErrorType = type;
    }

    public String getFileUrl(){
        return fileUrl;
    }

    public void setFileUrl(String url){
        fileUrl = url;
    }

    public String getFileName(){
        return fileName;
    }

    public void setFileName(String name){
        fileName = name;
    }

    public String getFileImg(){
        return fileImg;
    }

    public void setFileImg(String img){
        fileImg = img;
    }

    public String getFileDescription(){
        return fileDescription;
    }

    public void setFileDescription(String desc){
        fileDescription = desc;
    }

    public String getFileMimeType(){
        return fileMimeType;
    }

    public void setFileMimeType(String mimeType){
        fileMimeType = mimeType;
    }

    public boolean getFileIsLive(){
        return fileLive;
    }

    public void setFilelive(boolean live){
        fileLive = live;
    }

    public String getFilePath(){
        return filePath;
    }

    public void setFilePath(String path){
        filePath = path;
    }

    public int getFileProgress(){
        return fileProgress;
    }

    public void setFileProgress(int progress){
        fileProgress = progress;
    }

    public long getFileDate(){
        return fileDate;
    }

    public void setFileDate(long date){
        fileDate = date;
    }

    public long getFileSize(){
        return fileSize;
    }

    public void setFileSize(long size){
        fileSize = size;
    }

    public void setFileEncrypted(boolean encrypted){
        fileEncrypted = encrypted;
    }

    @Override
    public boolean isFileEncrypted() {
        return fileEncrypted;
    }

    @Override
    public boolean isFileSafe() {
        return fileSafe;
    }

    @Override
    public long getThumbnailDuration() {
        return fileThumbnailDuration;
    }

    @Override
    public long getDuration() {
        return fileDuration;
    }

    public void setFileDurationFormatted(String fileDurationFormatted) {
        this.fileDurationFormatted = fileDurationFormatted;
    }

    public void setFileSafe(boolean fileSafe) {
        this.fileSafe = fileSafe;
    }

    public boolean isFileThumbnailUnavailable() {
        return fileThumbnailUnavailable;
    }

    public void setFileThumbnailUnavailable(boolean value) {
        this.fileThumbnailUnavailable = value;
    }

    public void setFileThumbnailDuration(long duration) {
        this.fileThumbnailDuration = duration;
    }

    public void setFileDuration(long duration) {
        this.fileDuration = duration;
    }

    @Override
    public String getFileLanguage() {
        return fileLanguage;
    }

    public void setFileLanguage(String language) {
        this.fileLanguage = language;
    }

    @Override
    public String getFileResolution() {
        return fileResolution;
    }

    public void setFileResolution(String resolution) {
        this.fileResolution = resolution;
    }

    @Override
    public String getFileTitle() {
        return fileTitle;
    }

    public void setFileTitle(String title) {
        this.fileTitle = title;
    }

    @Override
    public boolean isFileRecording() {
        return fileRecording;
    }

    public void setFileRecording(boolean recording) {
        this.fileRecording = recording;
    }

    @Override
    public String getFileAudioUrl() {
        return fileAudioUrl;
    }

    public void setFileAudioUrl(String audioUrl) {
        this.fileAudioUrl = audioUrl;
    }

    public DownloadEntity(Download download){
        parseDownload(download);
    }

    public void parseDownload(Download download){
        this.uid = download.getId();
        this.fileParentId = download.getParentId();
        this.fileType = download.getFileType();
        this.fileUrl = download.getFileUrl();
        this.fileName = download.getFileName();
        this.fileDescription = download.getFileDescription();
        this.fileImg = download.getFileImg();
        this.filePath = download.getFilePath();
        this.fileErrorType = download.getFileErrorType();
        this.fileProgress = download.getFileProgress();
        this.fileStatus = download.getFileStatus();
        this.fileDate = download.getFileDate();
        this.fileSize = download.getFileSize();
        this.fileLive = download.getFileIsLive();
        this.fileMimeType = download.getFileMimeType();
        this.fileHeaders = download.getFileHeaders();
        this.fileOriginUrl = download.getOriginUrl();
        this.fileEncrypted = download.isFileEncrypted();
        this.fileThumbnailDuration = download.getThumbnailDuration();
        this.fileDuration = download.getDuration();
        this.fileDurationFormatted = download.getDurationFormatted();
        this.fileSafe = download.isFileSafe();
        this.fileThumbnailUnavailable = download.isFileThumbnailUnavailable();
        this.fileLanguage = download.getFileLanguage();
        this.fileResolution = download.getFileResolution();
        this.fileTitle = download.getFileTitle();
        this.fileRecording = download.isFileRecording();
        this.fileAudioUrl = download.getFileAudioUrl();
    }

    public DownloadEntity(){

    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel parcel, int i) {
        parcel.writeInt(uid);
        parcel.writeInt(fileParentId);
        parcel.writeString(fileHeaders);
        parcel.writeInt(fileType);
        parcel.writeString(fileUrl);
        parcel.writeString(fileName);
        parcel.writeString(fileImg);
        parcel.writeString(fileDescription);
        parcel.writeString(filePath);
        parcel.writeString(fileMimeType);
        parcel.writeString(fileOriginUrl);
        parcel.writeInt(fileProgress);
        parcel.writeLong(fileDate);
        parcel.writeLong(fileSize);
        parcel.writeByte((byte) (fileLive ? 1 : 0));
        parcel.writeInt(fileErrorType);
        parcel.writeInt(fileStatus);
        parcel.writeByte((byte) (fileEncrypted ? 1 : 0));
        parcel.writeByte((byte) (fileSafe ? 1 : 0));
        parcel.writeLong(fileThumbnailDuration);
        parcel.writeLong(fileDuration);
        parcel.writeString(fileDurationFormatted);
        parcel.writeByte((byte) (fileThumbnailUnavailable ? 1 : 0));
        parcel.writeString(fileLanguage);
        parcel.writeString(fileResolution);
        parcel.writeString(fileTitle);
        parcel.writeByte((byte) (fileRecording ? 1 : 0));
        parcel.writeString(fileAudioUrl);
    }


}
