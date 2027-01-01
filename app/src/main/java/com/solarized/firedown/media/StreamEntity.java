package com.solarized.firedown.media;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;



public class StreamEntity implements Parcelable {

    /** A stream number not known: the reader picks (FFmpeg's -1, "auto"). */
    public static final int UNKNOWN_STREAM = -1;

    int codecType;

    int videoNumber;

    int audioNumber;

    /** Bits per second (ffmpeg's bit_rate, an HLS BANDWIDTH, a parser's
     *  bitrate field), or -1 / 0 when unknown. With the capture's duration it
     *  gives the size ESTIMATE the quality picker shows when no exact size is
     *  known (see CaptureFacts). */
    int bitrate;

    /** The rendition's frame size in pixels, 0 when unknown. */
    int width;
    int height;

    /** The download's size in bytes when the source states it exactly
     *  (YouTube's contentLength, TikTok's DataSize), else 0. */
    long size;

    String streamDescription;

    String streamUrl;

    String info;

    String videoCodec;

    String audioCodec;

    String streamAudioUrl;

    // SABR FormatId fields — per-variant (each quality has its own itag/lmt/xtags)
    int sabrVideoItag;
    String sabrVideoLastModified;
    String sabrVideoXtags;
    int sabrAudioItag;
    String sabrAudioLastModified;
    String sabrAudioXtags;
    String sabrAudioTrackId;
    int sabrTargetHeight;

    public StreamEntity(){
        videoNumber = UNKNOWN_STREAM;
        audioNumber = UNKNOWN_STREAM;
        bitrate = -1;
    }

    /** A copy — every field the Parcel carries, so the two stay in step. */
    public StreamEntity(@NonNull StreamEntity other) {
        codecType = other.codecType;
        videoNumber = other.videoNumber;
        audioNumber = other.audioNumber;
        streamDescription = other.streamDescription;
        streamUrl = other.streamUrl;
        info = other.info;
        videoCodec = other.videoCodec;
        audioCodec = other.audioCodec;
        bitrate = other.bitrate;
        streamAudioUrl = other.streamAudioUrl;
        sabrVideoItag = other.sabrVideoItag;
        sabrVideoLastModified = other.sabrVideoLastModified;
        sabrVideoXtags = other.sabrVideoXtags;
        sabrAudioItag = other.sabrAudioItag;
        sabrAudioLastModified = other.sabrAudioLastModified;
        sabrAudioXtags = other.sabrAudioXtags;
        sabrAudioTrackId = other.sabrAudioTrackId;
        sabrTargetHeight = other.sabrTargetHeight;
        width = other.width;
        height = other.height;
        size = other.size;
    }

    protected StreamEntity(Parcel in) {
        codecType = in.readInt();
        videoNumber = in.readInt();
        audioNumber = in.readInt();
        streamDescription = in.readString();
        streamUrl = in.readString();
        info = in.readString();
        videoCodec = in.readString();
        audioCodec = in.readString();
        bitrate = in.readInt();
        streamAudioUrl = in.readString();
        sabrVideoItag = in.readInt();
        sabrVideoLastModified = in.readString();
        sabrVideoXtags = in.readString();
        sabrAudioItag = in.readInt();
        sabrAudioLastModified = in.readString();
        sabrAudioXtags = in.readString();
        sabrAudioTrackId = in.readString();
        sabrTargetHeight = in.readInt();
        width = in.readInt();
        height = in.readInt();
        size = in.readLong();
    }

    public static final Creator<StreamEntity> CREATOR = new Creator<>() {
        @Override
        public StreamEntity createFromParcel(Parcel in) {
            return new StreamEntity(in);
        }

        @Override
        public StreamEntity[] newArray(int size) {
            return new StreamEntity[size];
        }
    };

    public int getVideoStreamNumber(){
        return videoNumber;
    }

    public int getAudioStreamNumber(){
        return audioNumber;
    }

    /**
     * No video. A stream number of -1 says so for FFmpeg's entries and the
     * parsers' (JsonHelper), but the Java probe numbers no stream (its
     * indices are not FFmpeg's): its video rows are VIDEO with a frame size.
     */
    public boolean isAudioOnly(){
        return videoNumber == UNKNOWN_STREAM
                && !(codecType == StreamInfo.CodecType.VIDEO.getValue() && width > 0 && height > 0);
    }

    /** A video stream with no audio paired to it (never said of the Java probe's unnumbered rows). */
    public boolean isVideoOnly(){
        return audioNumber == UNKNOWN_STREAM && videoNumber != UNKNOWN_STREAM;
    }


    public int getCodecType(){
        return codecType;
    }

    public void setCodecType(int codecType) {
        this.codecType = codecType;
    }

    public String getStreamDescription(){
        return streamDescription;
    }

    public void setVideoStreamNumber(int number){
        this.videoNumber = number;
    }

    public void setAudioStreamNumber(int number){
        this.audioNumber = number;
    }

    public void setStreamDescription(String description){
        this.streamDescription = description;
    }

    public void setStreamUrl(String streamUrl){
        this.streamUrl = streamUrl;
    }

    public String getStreamUrl() {
        return streamUrl;
    }

    public void setStreamAudioUrl(String streamAudioUrl) {
        this.streamAudioUrl = streamAudioUrl;
    }

    public String getStreamAudioUrl() {
        return streamAudioUrl;
    }

    public String getInfo(){
        return info;
    }

    public void setInfo(String info){
        this.info = info;
    }

    public String getVideoCodec() {
        return videoCodec;
    }

    public void setVideoCodec(String videoCodec) {
        this.videoCodec = videoCodec;
    }

    public String getAudioCodec() {
        return audioCodec;
    }

    public void setAudioCodec(String audioCodec) {
        this.audioCodec = audioCodec;
    }

    public int getBitrate() {
        return bitrate;
    }

    public void setBitrate(int bitrate) {
        this.bitrate = bitrate;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public void setDimensions(int width, int height) {
        this.width = width;
        this.height = height;
    }

    public long getByteSize() {
        return size;
    }

    public void setByteSize(long size) {
        this.size = size;
    }

    // SABR getters/setters

    public int getSabrVideoItag() { return sabrVideoItag; }
    public void setSabrVideoItag(int itag) { this.sabrVideoItag = itag; }

    public String getSabrVideoLastModified() { return sabrVideoLastModified; }
    public void setSabrVideoLastModified(String lmt) { this.sabrVideoLastModified = lmt; }

    public String getSabrVideoXtags() { return sabrVideoXtags; }
    public void setSabrVideoXtags(String xtags) { this.sabrVideoXtags = xtags; }

    public int getSabrAudioItag() { return sabrAudioItag; }
    public void setSabrAudioItag(int itag) { this.sabrAudioItag = itag; }

    public String getSabrAudioLastModified() { return sabrAudioLastModified; }
    public void setSabrAudioLastModified(String lmt) { this.sabrAudioLastModified = lmt; }

    public String getSabrAudioXtags() { return sabrAudioXtags; }
    public void setSabrAudioXtags(String xtags) { this.sabrAudioXtags = xtags; }

    public String getSabrAudioTrackId() { return sabrAudioTrackId; }
    public void setSabrAudioTrackId(String id) { this.sabrAudioTrackId = id; }

    public int getSabrTargetHeight() { return sabrTargetHeight; }
    public void setSabrTargetHeight(int height) { this.sabrTargetHeight = height; }

    public boolean hasSabrData() {
        return sabrVideoItag > 0 && sabrAudioItag > 0;
    }

    /**
     * Builds a human-readable codec label from the available codec fields.
     * Returns null if no codec info is available.
     *
     * Examples: "H.264 / AAC", "VP9", "Opus". The bitrate is not part of it:
     * it is an input to the size estimate, not a fact the picker shows (it
     * once rode here as "• N kbps" with N in bits per second).
     */
    public String getCodecLabel() {
        StringBuilder sb = new StringBuilder();
        if (videoCodec != null && !videoCodec.isEmpty()) {
            sb.append(videoCodec);
        }
        if (audioCodec != null && !audioCodec.isEmpty()) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(audioCodec);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }


    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeInt(codecType);
        dest.writeInt(videoNumber);
        dest.writeInt(audioNumber);
        dest.writeString(streamDescription);
        dest.writeString(streamUrl);
        dest.writeString(info);
        dest.writeString(videoCodec);
        dest.writeString(audioCodec);
        dest.writeInt(bitrate);
        dest.writeString(streamAudioUrl);
        dest.writeInt(sabrVideoItag);
        dest.writeString(sabrVideoLastModified);
        dest.writeString(sabrVideoXtags);
        dest.writeInt(sabrAudioItag);
        dest.writeString(sabrAudioLastModified);
        dest.writeString(sabrAudioXtags);
        dest.writeString(sabrAudioTrackId);
        dest.writeInt(sabrTargetHeight);
        dest.writeInt(width);
        dest.writeInt(height);
        dest.writeLong(size);
    }
}