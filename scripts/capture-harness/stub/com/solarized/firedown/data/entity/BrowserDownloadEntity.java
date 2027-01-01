package com.solarized.firedown.data.entity;
import com.solarized.firedown.media.StreamEntity;
import java.util.ArrayList;
/** Test stand-in: just the accessors the Captured-sheet logic and the capture
 *  repository read and write. */
public class BrowserDownloadEntity implements Comparable<BrowserDownloadEntity> {
  static long clock;
  public int captionOf; public int getCaptionOf() { return captionOf; } public void setCaptionOf(int v) { captionOf = v; }
  public int uid, tabId, visitId, pendingLoadSeq, type; public String mime, url, origin, name = "n", description, thumbnail; public boolean audio, incognito, variants, namedByPage, pageTitled, forced; public long fileLength, durationUs, pHash;
  public long creationTime = ++clock;
  public ArrayList<StreamEntity> streams = new ArrayList<>(); public ArrayList<MediaTagEntity> tags = new ArrayList<>();
  public ArrayList<String> siblings;
  public BrowserDownloadEntity(int uid, String mime, String url, String origin) { this.uid = uid; this.mime = mime; this.url = url; this.origin = origin; }
  public BrowserDownloadEntity(BrowserDownloadEntity o) {
    captionOf = o.captionOf; uid = o.uid; tabId = o.tabId; visitId = o.visitId; pendingLoadSeq = o.pendingLoadSeq; type = o.type; mime = o.mime; url = o.url;
    origin = o.origin; name = o.name; description = o.description; thumbnail = o.thumbnail; namedByPage = o.namedByPage; pageTitled = o.pageTitled; forced = o.forced; audio = o.audio; incognito = o.incognito; variants = o.variants; fileLength = o.fileLength;
    durationUs = o.durationUs; pHash = o.pHash; creationTime = o.creationTime; streams = new ArrayList<>(o.streams); tags = o.tags;
    siblings = o.siblings != null ? new ArrayList<>(o.siblings) : null;
  }
  public int getUid() { return uid; } public String getMimeType() { return mime; } public String getFileUrl() { return url; }
  public String getFileOrigin() { return origin; } public boolean isAudio() { return audio; } public boolean isIncognito() { return incognito; }
  public ArrayList<StreamEntity> getStreams() { return streams; } public ArrayList<MediaTagEntity> getTags() { return tags; }
  public String getFileName() { return name; } public String getFileDuration() { return null; } public long getDurationTime() { return durationUs; }
  public long getFileLength() { return fileLength; }
  public String getFileHeaders() { return null; } public boolean getHasVariants() { return variants; }
  public int getTabId() { return tabId; } public int getType() { return type; } public long getPHash() { return pHash; }
  public int getVisitId() { return visitId; } public void setVisitId(int v) { visitId = v; } public int getPendingLoadSeq() { return pendingLoadSeq; } public void setPendingLoadSeq(int v) { pendingLoadSeq = v; }
  public void setFileOrigin(String o) { origin = o; }
  public long getCreationTime() { return creationTime; }
  public void setFileName(String n) { name = n; } public String getFileDescription() { return description; }
  public void setFileDescription(String d) { description = d; } public boolean isNamedByPage() { return namedByPage; }
  public void setNamedByPage(boolean b) { namedByPage = b; } public boolean isFileNameForced() { return forced; }
  public boolean isPageTitled() { return pageTitled; } public void setPageTitled(boolean b) { pageTitled = b; }
  public ArrayList<String> getSiblingUrls() { return siblings; } public void setSiblingUrls(ArrayList<String> s) { siblings = s; }
  public String getFileThumbnail() { return thumbnail; } public void setFileThumbnail(String t) { thumbnail = t; }
  public void setStreams(ArrayList<StreamEntity> s) { streams = s; } public void setHasVariants(boolean v) { variants = v; }
  public void setFileLength(long l) { fileLength = l; } public void setTags(ArrayList<MediaTagEntity> t) { tags = t; }
  public String sabrUrl, sabrConfig, sabrClientVersion, sabrPoToken, sabrVisitorData; public long updateTime;
  public String getSabrUrl() { return sabrUrl; } public void setSabrUrl(String v) { sabrUrl = v; }
  public String getSabrConfig() { return sabrConfig; } public void setSabrConfig(String v) { sabrConfig = v; }
  public String getSabrClientVersion() { return sabrClientVersion; } public void setSabrClientVersion(String v) { sabrClientVersion = v; }
  public String getSabrPoToken() { return sabrPoToken; } public void setSabrPoToken(String v) { sabrPoToken = v; }
  public String getSabrVisitorData() { return sabrVisitorData; } public void setSabrVisitorData(String v) { sabrVisitorData = v; }
  public long getUpdateTime() { return updateTime; } public void setUpdateTime(long v) { updateTime = v; }
  @Override public int compareTo(BrowserDownloadEntity o) { return Long.compare(creationTime, o.creationTime); }
}
