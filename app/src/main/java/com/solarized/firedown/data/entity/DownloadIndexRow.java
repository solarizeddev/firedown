package com.solarized.firedown.data.entity;

import androidx.room.ColumnInfo;

/**
 * One row of the Downloads list's INDEX (DownloadListPagingSource): only
 * the columns the list's order, its section headers (DownloadSortOrganizer)
 * and the chip filter (Sorting.getPredicateDownloads) read, never the
 * row's big columns (headers, img, title).
 */
public class DownloadIndexRow {
    @ColumnInfo(name = "uid") public int uid;
    @ColumnInfo(name = "file_status") public int fileStatus;
    @ColumnInfo(name = "file_size") public long fileSize;
    @ColumnInfo(name = "file_name") public String fileName;
    @ColumnInfo(name = "file_origin_url") public String fileOriginUrl;
    @ColumnInfo(name = "file_url") public String fileUrl;
    @ColumnInfo(name = "file_date") public long fileDate;
    @ColumnInfo(name = "file_mime_type") public String fileMimeType;

    /** As an entity carrying just these fields, for the organizer and the
     *  chip predicate (which take a DownloadEntity). */
    public DownloadEntity toEntity() {
        DownloadEntity e = new DownloadEntity();
        e.setId(uid);
        e.setFileStatus(fileStatus);
        e.setFileSize(fileSize);
        e.setFileName(fileName);
        e.setFileOriginUrl(fileOriginUrl);
        e.setFileUrl(fileUrl);
        e.setFileDate(fileDate);
        e.setFileMimeType(fileMimeType);
        return e;
    }
}
