package com.solarized.firedown.utils;

import com.solarized.firedown.R;

import java.net.HttpURLConnection;

public class MessageHelper {

    public static final int NO_ERROR = 0;

    public static final int IOEXCEPTION = 1;

    public static final int MALFORMED_URL = 2;

    public static final int NOSPACELEFT = 3;

    public static final int CHECK_INTERNET_CONNECTION = 4;

    public static final int EXTERNAL_STORAGE = 5;

    public static final int BAD_REQUEST = 6;

    public static final int NEEDS_LOGIN = 7;

    public static final int LOCAL_IOEXCEPTION = 8;

    public static final int SECURITY_EXCEPTION = 9;

    public static final int CIPHER_EXCEPTION = 10;

    public static final int SECURITY_IO_EXCEPTION = 11;

    public static final int FILE_NOT_FOUND = 12;

    public static final int ENOSPC = 13;

    public static final int EEXIST = 14;

    /**
     * The system stopped the download — not the server, not the file. Today
     * this is the Android 15+ cumulative timeout on a {@code dataSync}
     * foreground service (see {@code RunnableManager.onTimeout}): the partial
     * file is intact and a retry resumes it, so the row must say so rather
     * than wear a generic I/O error.
     */
    public static final int SYSTEM_TIMEOUT = 15;

    /**
     * The media server refused the captured stream URL itself (a URL past
     * its expiry, or one it will not serve). Retrying the same URL cannot
     * help: the page has to be opened again for a new capture.
     */
    public static final int STREAM_REFUSED = 16;

    /**
     * YouTube's own player would not play the video in the hidden page that
     * hands a download its stream (age or region restriction, a private or
     * removed video, an offline live stream). A retry gets the same answer.
     */
    public static final int YOUTUBE_UNAVAILABLE = 17;

    /**
     * The user closed every private tab while a private download was still
     * waiting for its YouTube session (the private hidden page closes with
     * them). A retry opens a new one.
     */
    public static final int PRIVATE_TABS_CLOSED = 18;

    /** The stream is DRM-protected (a key system's key, not a key at a URL). */
    public static final int DRM_PROTECTED = 19;

    /** A stream in a format or codec no downloader here reads. */
    public static final int STREAM_UNSUPPORTED = 20;

    /** A subtitle track whose pieces hold no text. */
    public static final int NO_CAPTIONS = 21;

    public static int getResourceIdFromCode(int error) {
        return switch (error) {
            case BAD_REQUEST, HttpURLConnection.HTTP_BAD_REQUEST -> R.string.error_http_400;
            case HttpURLConnection.HTTP_UNAUTHORIZED -> R.string.error_http_401;
            case HttpURLConnection.HTTP_FORBIDDEN -> R.string.error_http_403;
            case HttpURLConnection.HTTP_NOT_FOUND -> R.string.error_http_404;
            case HttpURLConnection.HTTP_CLIENT_TIMEOUT -> R.string.error_http_408;
            case HttpURLConnection.HTTP_INTERNAL_ERROR -> R.string.error_http_500;
            case HttpURLConnection.HTTP_BAD_GATEWAY -> R.string.error_http_502;
            case HttpURLConnection.HTTP_UNAVAILABLE -> R.string.error_http_503;
            case NOSPACELEFT, ENOSPC -> R.string.error_no_space_left;
            case MALFORMED_URL -> R.string.error_malformed_url;
            case IOEXCEPTION -> R.string.error_io_exception;
            case EEXIST -> R.string.error_file_exists;
            case CHECK_INTERNET_CONNECTION -> R.string.error_check_internet_connection;
            case EXTERNAL_STORAGE -> R.string.error_external_storage;
            case LOCAL_IOEXCEPTION -> R.string.error_opening_file;
            case SECURITY_EXCEPTION -> R.string.error_security;
            case CIPHER_EXCEPTION -> R.string.error_cipher;
            case SECURITY_IO_EXCEPTION -> R.string.error_security_io_exception;
            case FILE_NOT_FOUND -> R.string.error_file_not_found;
            case NEEDS_LOGIN -> R.string.error_needs_login;
            case SYSTEM_TIMEOUT -> R.string.error_system_timeout;
            case STREAM_REFUSED -> R.string.error_stream_refused;
            case NO_CAPTIONS -> R.string.error_no_captions;
            case YOUTUBE_UNAVAILABLE -> R.string.error_youtube_unavailable;
            case PRIVATE_TABS_CLOSED -> R.string.error_private_tabs_closed;
            case DRM_PROTECTED -> R.string.error_drm_protected;
            case STREAM_UNSUPPORTED -> R.string.error_stream_unsupported;
            default -> R.string.error_http_400;
        };

    }


}
