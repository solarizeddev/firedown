package com.solarized.firedown.data.entity;
import com.solarized.firedown.data.Download;
import android.os.Parcelable;
/** The fields the engine and the fake task read/write. Snapshot-copyable like the Room entity. */
public class DownloadEntity implements Parcelable {
    private int id;
    private String fileUrl = "", fileName = "", filePath, mimeType = "";
    private int fileStatus = Download.PROGRESS, fileErrorType, fileProgress;
    private boolean fileSafe, fileLive, fileRecording;
    private long fileSize, fileDate, fileDuration;
    private String fileImg, fileDurationFormatted;
    public boolean isFileRecording() { return fileRecording; }
    public void setFileRecording(boolean r) { fileRecording = r; }
    public long getFileSize() { return fileSize; }
    public void setFileSize(long s) { fileSize = s; }
    public long getFileDate() { return fileDate; }
    public void setFileDate(long d) { fileDate = d; }
    public String getFileImg() { return fileImg; }
    public void setFileImg(String i) { fileImg = i; }
    public long getFileDuration() { return fileDuration; }
    public void setFileDuration(long d) { fileDuration = d; }
    public String getFileDurationFormatted() { return fileDurationFormatted; }
    public void setFileDurationFormatted(String d) { fileDurationFormatted = d; }
    public boolean getFileIsLive() { return fileLive; }
    public void setFilelive(boolean l) { fileLive = l; }
    public DownloadEntity() {}
    public DownloadEntity(DownloadEntity o) { parseDownload(o); }
    public void parseDownload(DownloadEntity o) {
        id = o.id; fileUrl = o.fileUrl; fileName = o.fileName; filePath = o.filePath; mimeType = o.mimeType;
        fileStatus = o.fileStatus; fileErrorType = o.fileErrorType; fileProgress = o.fileProgress; fileSafe = o.fileSafe; fileLive = o.fileLive;
        fileRecording = o.fileRecording; fileSize = o.fileSize; fileDate = o.fileDate; fileImg = o.fileImg;
        fileDuration = o.fileDuration; fileDurationFormatted = o.fileDurationFormatted;
    }
    public int getId() { return id; }
    public void setId(int id) { this.id = id; }
    public String getFileUrl() { return fileUrl; }
    public void setFileUrl(String u) { fileUrl = u; }
    public String getFileName() { return fileName; }
    public void setFileName(String n) { fileName = n; }
    public String getFilePath() { return filePath; }
    public void setFilePath(String p) { filePath = p; }
    public String getFileMimeType() { return mimeType; }
    public void setFileMimeType(String m) { mimeType = m; }
    public int getFileStatus() { return fileStatus; }
    public void setFileStatus(int s) { fileStatus = s; }
    public int getFileErrorType() { return fileErrorType; }
    public void setFileErrorType(int t) { fileErrorType = t; }
    public int getFileProgress() { return fileProgress; }
    public void setFileProgress(int p) { fileProgress = p; }
    public boolean isFileSafe() { return fileSafe; }
    public void setFileSafe(boolean s) { fileSafe = s; }
    @Override public String toString() { return "Entity#" + id + "{status=" + fileStatus + ",err=" + fileErrorType + ",path=" + filePath + "}"; }
}
