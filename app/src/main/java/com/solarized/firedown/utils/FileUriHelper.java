package com.solarized.firedown.utils;

import android.content.Context;
import android.text.InputFilter;
import android.text.TextUtils;
import android.util.Log;
import android.webkit.MimeTypeMap;

import com.solarized.firedown.R;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.io.File;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import okhttp3.MediaType;

public class FileUriHelper {

    private static final String TAG = FileUriHelper.class.getSimpleName();

    private static final int MAX_FILENAME_LENGTH = 150;
    /** Bytes kept free for a collision counter, "(n)" (up to "(99999)"). */
    private static final int NAME_COUNTER_RESERVE_BYTES = 7;
    /** Bytes kept free for an extension added after sanitizing (".mp4", ".webm", ".m3u8": up to 10). */
    private static final int NAME_EXTENSION_RESERVE_BYTES = 10;

    private static final Pattern URL_ENCODED = Pattern.compile("%[0-9A-Fa-f]{2}");

    /**
     * Characters a filename may not contain, and the ONE definition of that in
     * this app — {@link #sanitizeFileName}, the title-to-filename shaping in
     * {@code WebUtils.sanitizeTitleForFilename}, and the rename/save dialogs'
     * input filter all resolve here. They used to carry three different sets
     * that disagreed with each other.
     *
     * This is the FAT/exFAT ∪ Windows set, which is a superset of what ext4
     * forbids (only '/' and NUL): downloads land in shared storage that may be
     * an SD card, and get shared to other devices, so the strictest common
     * denominator is the right target.
     *
     * Deliberately NOT included: {@code + [ ] # $ % ! = € @ ^ & ~ `}. Those are
     * legal on every filesystem this app writes to, and stripping them mangled
     * real titles — "Rock &amp; Roll #1 (100% Live!)" came out as
     * "Rock  Roll 1 (100 Live)". A filename cleaner exists to make names valid,
     * not to censor punctuation. ('%' is safe to keep: {@link #decodeName} runs
     * BEFORE sanitizing at both call sites, so a literal '%' left in a name is
     * never re-decoded afterwards.)
     */
    private static final String ILLEGAL_CHARS = "[\\\\/:*?\"<>|]";

    /**
     * Characters that are REMOVED rather than replaced, because they carry no
     * width and a space in their place would be noise: C0/C1 controls and DEL
     * ({@code \p{Cntrl}} — this covers CR and LF), lone surrogates, the
     * replacement char (a decoding artefact, never content), zero-width
     * space/joiners, word joiner, BOM, soft hyphen, and the bidi
     * embedding/override/isolate controls (which can visually reverse a
     * filename).
     *
     * {@code \p{Cs}} is exactly the right guard for broken UTF-16 and NOTHING
     * more: Java regex matches by CODE POINT, so a well-formed surrogate PAIR
     * is one supplementary code point (category Lo/So/…) and never matches —
     * only an UNPAIRED surrogate, which is not a character at all, does. That
     * is why there is no separate "strip everything outside the BMP" rule
     * here; see {@link #stripInvisible}.
     */
    private static final String INVISIBLE_CHARS =
            "[\\p{Cntrl}\\p{Cs}\uFFFD\u200B-\u200D\u2060\uFEFF\u00AD\u202A-\u202E\u2066-\u2069]";

    public static final String MIMETYPE_VTT = "text/vtt";

    public static final String MIMETYPE_SRT = "text/srt";

    public static final String MIMETYPE_TXT = "text/plain";

    public static final String MIMETYPE_MP4 = "video/mp4";

    public static final String MIMETYPE_AUDIO_MP4 = "audio/mp4";

    public static final String MIMETYPE_WEBM = "video/webm";

    public static final String MIMETYPE_WEBM_AUDIO = "audio/webm";

    public static final String MIMETYPE_TS = "video/mp2t";

    public static final String MIMETYPE_MKV = "video/mkv";

    public static final String MIMETYPE_M4S = "video/iso.segment";

    public static final String MIMETYPE_TS_2 = "video/MP2T";

    public static final String MIMETYPE_HTML = "text/html";

    public static final String MIMETYPE_BMP = "image/bmp";
    public static final String MIMETYPE_TIFF = "image/tiff";

    public static final String MIMETYPE_3GP_VIDEO = "video/3gpp";

    public static final String MIMETYPE_3GP_AUDIO = "audio/3gpp";

    public static final String MIMETYPE_3GP2_VIDEO = "video/3gpp2";

    public static final String MIMETYPE_3GP2_AUDIO = "audio/3gpp2";

    public static final String MIMETYPE_OGG = "application/ogg";

    public static final String MIMETYPE_VIDEO_OGG = "video/ogg";

    public static final String MIMETYPE_AUDIO_OGG = "audio/ogg";

    public static final String MIMETYPE_JPG = "image/jpg";

    public static final String MIMETYPE_JPEG = "image/jpeg";

    public static final String MIMETYPE_PNG = "image/png";

    public static final String MIMETYPE_A_PNG = "image/apng";

    public static final String MIMETYPE_WEBP = "image/webp";

    public static final String MIMETYPE_GIF = "image/gif";

    public static final String MIMETYPE_AVIF = "image/avif";

    public static final String MIMETYPE_JXL = "image/jxl";

    public static final String MIMETYPE_HEIC = "image/heic";

    public static final String MIMETYPE_HEIF = "image/heif";

    public static final String MIMETYPE_MPD = "application/dash+xml";

    public static final String MIMETYPE_M3U8 = "application/vnd.apple.mpegurl";

    public static final String MIMETYPE_APPLICATION_X_MPGEURL = "application/x-mpegURL";

    public static final String MIMETYPE_APPLICATION_X_MPGEURL_2 = "application/x-mpegurl";

    public static final String MIMETYPE_AUDIO_X_MPGEURL = "audio/MP2T";

    public static final String MIMETYPE_TORRENT = "application/x-bittorrent";

    public static final String MIMETYPE_MAGNET = "application/x-bittorrent;x-scheme-handler/magnet;";

    public static final String MIMETYPE_PHP = "application/php";

    public static final String MIMETYPE_X_PHP = "x/php";

    public static final String MIMETYPE_APK = "application/vnd.android.package-archive";

    public static final String MIMETYPE_X_APK = "application/xapk-package-archive";

    public static final String MIMETYPE_M_APK = "application/vnd.apkm";

    public static final String MIMETYPE_SVG = "image/svg+xml";

    public static final String MIMETYPE_EXE = "application/x-msdownload";

    public static final String MIMETYPE_PDF = "application/pdf";

    public static final String MIMETYPE_X_PDF = "application/x-pdf";

    public static final String MIMETYPE_MATROSKA = "video/x-matroska";

    public static final String MIMETYPE_AUDIO_MATROSKA = "audio/x-matroska";

    public static final String MIMETYPE_UNKNOWN = "application/octet-stream";

    public static final String MIMETYPE_UNKNOWN_2 = "binary/octet-stream";

    public static final String MIMETYPE_UNKNOWN_3 = "text/plain";

    public static final String MIMETYPE_UNKNOWN_4 = "text/plain; charset=utf-8";

    public static final String MIMETYPE_UNKNOWN_5 = "text/plain;charset=UTF-8";

    public static final String MIMETYPE_AUDIO_AAC = "audio/aac";

    public static final String MIMETYPE_AUDIO_MPEGURL = "audio/mpegurl";

    public static final String MIMETYPE_AUDIO_X_MPEGURL = "audio/x-mpegurl";
    public static final String MIMETYPE_AUDIO_WAV = "audio/wav";
    public static final String MIMETYPE_AUDIO_FLAC = "audio/flac";

    public static final String MIMETYPE_APPLICATION_MPEGURL = "application/mpegurl";

    public static final String MIMETYPE_APPLICATION_M3U = "application/m3u";

    public static final String MIMETYPE_APPLICATION_M3U8 = "application/m3u8";

    public static final String MIMETYPE_XPI = "application/x-xpinstall";

    public static final String MIMETYPE_AUDIO_M3U = "audio/m3u";

    public static final String MIMETYPE_AUDIO_X_M3U = "audio/x-m3u";

    public static final String MIMETYPE_DASH = "application/dash+xml";

    public static final String MIMETYPE_BINARY = "application/octet-stream";

    public static final String MIMETYPE_ISO = "application/x-iso9660-image";

    public static final String MIMETYPE_CD_IMAGE = "application/x-cd-image";

    public static final String AUDIO_AAC = "audio/aac";

    public static final String AUDIO_MP3 = "audio/mpeg";

    public static final String AUDIO_MP3_2 = "audio/x-mpeg-3";

    public static final String AUDIO_MP3_3 = "audio/mp3";

    public static final String AUDIO_MP3_4 = "audio/mpeg3";

    public static final String AUDIO_MP3_5 = "audio/x-mpeg";

    public static final String AUDIO_MP3_6 = "application/x-mpeg";

    public static final String MIMETYPE_X_FLV = "video/x-flv";

    public static final String MIMETYPE_RAR = "application/x-rar-compressed";

    public static final String MIMETYPE_RAR_2 = "application/rar";

    public static final String MIMETYPE_RAR_3 = "application/x-rar";

    public static final String MIMETYPE_ZIP = "application/x-zip-compressed";

    public static final String MIMETYPE_ZIP_2 = "application/zip";

    public static final String MIMETYPE_ZIP_3 = "application/x-zip";

    public static final String MIMETYPE_7Z = "application/x-7z-compressed";

    public static final String MIMETYPE_BZ = "application/x-bzip";

    public static final String MIMETYPE_BZ2 = "application/x-bzip2";

    public static final String MIMETYPE_GZ = "application/gzip";

    public static final String MIMETYPE_ICO = "image/vnd.microsoft.icon";

    public static final String MIMETYPE_JSON = "application/json";

    public static final String MIMETYPE_QUICKTIME = "video/quicktime";

    public static final String MIMETYPE_AVI = "video/x-msvideo";

    public static final String MIMETYPE_WMV = "video/x-ms-wmv";

    public static final String MIMETYPE_WMA = "audio/x-ms-wma";

    public static final String MIMETYPE_AIFF = "audio/x-aiff";

    public static final String MIMETYPE_CAF = "audio/x-caf";

    public static final String MIMETYPE_DAT = "zz-application/zz-winassoc-dat";

    public static final String MIMETYPE_3GP = "video/3gpp";

    public static final String MIMETYPE_NFO = "text/x-nfo";

    public static final String MIMETYPE_SFV = "text/x-sfv";

    public static final String MIMETYPE_JAVASCRIPT = "application/javascript ";

    public static final String MIMETYPE_BINARY_M3U8 = "application/octet-stream-m3u8";

    public static final String MIMETYPE_BINARY_OCTET = "binary/octet-stream";

    public static final String MIMETYPE_FORCED = "application/force-download";

    public static final String MIMETYPE_CSO = "application/x-cso";

    public static final String MIMETYPE_M3U8_CAPITAL = "application/vnd.apple.mpegURL";

    public static final int MIN_LENGTH = 1024; //1KB

    private static final List<String> MIMETYPES_FFMPEG = Arrays.asList(MIMETYPE_APPLICATION_X_MPGEURL,
            MIMETYPE_APPLICATION_X_MPGEURL_2,
            MIMETYPE_M3U8,
            MIMETYPE_M3U8_CAPITAL,
            MIMETYPE_TS,
            MIMETYPE_TS_2,
            MIMETYPE_MPD,
            MIMETYPE_AUDIO_MPEGURL,
            MIMETYPE_AUDIO_X_MPEGURL,
            MIMETYPE_APPLICATION_MPEGURL,
            MIMETYPE_APPLICATION_M3U,
            MIMETYPE_APPLICATION_M3U8,
            MIMETYPE_AUDIO_M3U,
            MIMETYPE_DASH,
            MIMETYPE_AUDIO_X_M3U,
            MIMETYPE_BINARY,
            MIMETYPE_BINARY_M3U8,
            MIMETYPE_HTML);


    private static final List<String> MIMETYPES_UNKNOWN = Arrays.asList(MIMETYPE_UNKNOWN,
            MIMETYPE_UNKNOWN_2,
            MIMETYPE_UNKNOWN_3,
            MIMETYPE_UNKNOWN_4,
            MIMETYPE_UNKNOWN_5);

    private static final List<String> MIMETYPES_ANDROID = Arrays.asList(MIMETYPE_BINARY,
            MIMETYPE_BINARY_OCTET,
            MIMETYPE_APK,
            MIMETYPE_X_APK,
            MIMETYPE_M_APK);

    private static final List<String> MIMETYPES_BINARY = Arrays.asList(MIMETYPE_BINARY,
            MIMETYPE_BINARY_OCTET);

    private static final List<String> MIMETYPES_FORCED = Arrays.asList(MIMETYPE_BINARY,
            MIMETYPE_HTML,
            MIMETYPE_BINARY_OCTET,
            MIMETYPE_FORCED);

    private static final List<String> MIMETYPES_HTML = Collections.singletonList(MIMETYPE_HTML);

    private static final List<String> MIMETYPES_AUDIO = Arrays.asList(AUDIO_MP3,
            AUDIO_MP3_2,
            AUDIO_MP3_3,
            AUDIO_MP3_4,
            AUDIO_MP3_5,
            AUDIO_MP3_6,
            AUDIO_AAC);


    private static final List<String> MIMETYPES_VIDEO = Arrays.asList(MIMETYPE_M3U8,
            MIMETYPE_APPLICATION_M3U,
            MIMETYPE_APPLICATION_M3U8,
            MIMETYPE_BINARY_M3U8,
            MIMETYPE_APPLICATION_X_MPGEURL,
            MIMETYPE_APPLICATION_X_MPGEURL_2,
            MIMETYPE_AUDIO_MPEGURL,
            MIMETYPE_AUDIO_M3U,
            MIMETYPE_AUDIO_X_M3U,
            MIMETYPE_AUDIO_X_MPEGURL,
            MIMETYPE_APPLICATION_MPEGURL,
            MIMETYPE_MPD);

    private static final List<String> MIMETYPES_HLS = Arrays.asList(MIMETYPE_M3U8,
            MIMETYPE_APPLICATION_M3U,
            MIMETYPE_APPLICATION_M3U8,
            MIMETYPE_BINARY_M3U8,
            MIMETYPE_APPLICATION_X_MPGEURL,
            MIMETYPE_APPLICATION_X_MPGEURL_2,
            MIMETYPE_AUDIO_MPEGURL,
            MIMETYPE_AUDIO_M3U,
            MIMETYPE_AUDIO_X_M3U,
            MIMETYPE_BINARY_OCTET,
            MIMETYPE_UNKNOWN,
            MIMETYPE_HTML,
            MIMETYPE_AUDIO_X_MPEGURL);


    private static final List<String> MIMETYPES_DASH = List.of(MIMETYPE_DASH);


    public static boolean isSize(long length) {
        if (length < 0)
            return true;
        return length >= MIN_LENGTH;
    }

    public static boolean isHls(String mimetype) {
        for (String mime : MIMETYPES_HLS) {
            if (mimetype.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isDash(String mimetype) {
        for (String mime : MIMETYPES_DASH) {
            if (mimetype.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }


    public static boolean isPackageAndroid(String mimetype) {
        for (String mime : MIMETYPES_ANDROID) {
            if (mimetype.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }


    public static boolean isUnkown(String mimetype) {
        if(mimetype == null)
            return false;
        for (String mime : MIMETYPES_UNKNOWN) {
            if (mimetype.contains(mime)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isFFmpeg(String mimetype) {
        if(mimetype == null)
            return false;
        for (String mime : MIMETYPES_FFMPEG) {
            if (mimetype.contains(mime)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isMimeTypeFiltered(String mimetype) {
        return switch (mimetype) {
            case FileUriHelper.MIMETYPE_M4S -> true;
            case FileUriHelper.MIMETYPE_TS -> true;
            case FileUriHelper.MIMETYPE_TS_2 -> true;
            default -> false;
        };
    }


    public static boolean isBinary(String mimetype) {
        for (String mime : MIMETYPES_BINARY) {
            if (mimetype.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isMimeTypeForced(String mimetype) {
        for (String mime : MIMETYPES_FORCED) {
            if (mimetype.contains(mime)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isVideo(String mimetype) {
        if (mimetype == null)
            return false;
        if (mimetype.contains("video"))
            return true;
        for (String mime : MIMETYPES_VIDEO) {
            if (mimetype.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }


    public static boolean isPng(String mimetype) {
        if (mimetype == null)
            return false;
        return mimetype.equalsIgnoreCase(MIMETYPE_PNG);
    }
    public static boolean isPhp(String mimetype) {
        if (mimetype == null)
            return false;
        return mimetype.contains(MIMETYPE_PHP) || mimetype.contains(MIMETYPE_X_PHP);
    }

    public static boolean isPdf(String mimetype) {
        if (mimetype == null)
            return false;
        return mimetype.contains(MIMETYPE_PDF) || mimetype.contains(MIMETYPE_X_PDF);
    }

    public static boolean isAudio(String mimetype) {
        if (mimetype == null)
            return false;
        if (mimetype.contains("audio"))
            return true;
        for (String mime : MIMETYPES_AUDIO) {
            if (mimetype.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True for the zip mime variants we can extract natively (java.util.zip).
     * Deliberately narrow — rar/7z are not extractable without native libs,
     * so the Extract action is only offered for genuine zips.
     */
    public static boolean isZip(String mimetype) {
        if (mimetype == null)
            return false;
        return mimetype.contains(MIMETYPE_ZIP)
                || mimetype.contains(MIMETYPE_ZIP_2)
                || mimetype.contains(MIMETYPE_ZIP_3);
    }

    /**
     * Returns false for audio mime types that cannot carry embedded cover art —
     * raw ADTS (audio/aac) and MIDI. Callers can use this to short-circuit
     * FFmpeg's attached-picture extraction, which would always fail for these
     * formats and waste a network fetch or decode just to render the same
     * mime-type icon we can produce instantly.
     *
     * <p>Returns true for everything else, including playlist mimes
     * (audio/mpegurl, audio/m3u, audio/x-m3u) — those can resolve to either
     * audio or video streams and FFmpeg may extract a frame from the
     * underlying media. Also true for null/unknown mimes (preserve current
     * behavior, let FFmpeg try).
     *
     * <p>Coverage of the formats kept on the FFmpeg path: MP3 (ID3v2 APIC),
     * MP4/M4A (covr atom), FLAC (PICTURE block), Ogg/Opus
     * (METADATA_BLOCK_PICTURE), WMA (WM/Picture).
     */
    public static boolean canHaveEmbeddedArt(String mimeType) {
        if (mimeType == null) return true;
        // Raw ADTS — no container, no metadata atoms. Includes the older
        // x-aac alias and aacp (HE-AAC over ADTS, common in HLS music).
        if (mimeType.equalsIgnoreCase(MIMETYPE_AUDIO_AAC)) return false;
        if (mimeType.equalsIgnoreCase("audio/x-aac")) return false;
        if (mimeType.equalsIgnoreCase("audio/aacp")) return false;
        if (mimeType.equalsIgnoreCase("audio/midi")) return false;
        if (mimeType.equalsIgnoreCase("audio/x-midi")) return false;
        return true;
    }

    public static boolean isHtml(String mimetype) {
        for (String mime : MIMETYPES_HTML) {
            if (mimetype.equalsIgnoreCase(mime)) {
                return true;
            }
        }
        return false;
    }


    public static List<String> splitFilePath(final File f) {
        if (f == null) {
            throw new NullPointerException();
        }
        final List<String> result = new ArrayList<String>();
        File temp = f.getAbsoluteFile();
        while (temp != null) {
            result.add(0, temp.getName());
            temp = temp.getParentFile();
        }
        return result;
    }


    public static String getMimeTypeFromFile(String url) {
        String mimeType = MIMETYPE_BINARY;
        String extension = "";
        int paramsIndex = url.indexOf("?");
        if (paramsIndex > 0)
            url = url.substring(0, paramsIndex);
        int dotIndex = url.lastIndexOf(".");
        if (dotIndex >= 0) {
            extension = url.substring(dotIndex + 1);
            if (extension.contains("html")) {
                mimeType = MIMETYPE_HTML;
            } else if (extension.contains("php")) {
                mimeType = MIMETYPE_PHP;
            } else if (extension.contains("lrc")) {
                mimeType = MIMETYPE_TXT;
            } else if (extension.contains("exe")) {
                mimeType = MIMETYPE_EXE;
            } else if (extension.contains("bin")) {
                mimeType = MIMETYPE_BINARY;
            } else if (extension.contains("ogg")) {
                mimeType = MIMETYPE_OGG;
            } else if (extension.contains("mkv")) {
                mimeType = MIMETYPE_MATROSKA;
            } else if (extension.contains("pdf")) {
                mimeType = MIMETYPE_PDF;
            } else if (extension.contains("mp4")) {
                mimeType = MIMETYPE_MP4;
            } else if (extension.contains("iso")) {
                mimeType = MIMETYPE_ISO;
            } else if (extension.contains("mp3")) {
                mimeType = AUDIO_MP3;
            } else if (extension.contains("7z")) {
                mimeType = MIMETYPE_7Z;
            } else if (extension.contains("bz")) {
                mimeType = MIMETYPE_BZ;
            } else if (extension.contains("vtt")) {
                mimeType = MIMETYPE_VTT;
            } else if (extension.contains("srt")) {
                mimeType = MIMETYPE_SRT;
            } else if (extension.contains("bz2")) {
                mimeType = MIMETYPE_BZ2;
            } else if (extension.contains("gz")) {
                mimeType = MIMETYPE_GZ;
            } else if (extension.contains("ico")) {
                mimeType = MIMETYPE_ICO;
            } else if (extension.contains("gif")) {
                mimeType = MIMETYPE_GIF;
            } else if (extension.contains("heic")) {
                mimeType = MIMETYPE_HEIC;
            } else if (extension.contains("heif") || extension.contains("hif")
                    || extension.contains("avci") || extension.contains("avcs")) {
                mimeType = MIMETYPE_HEIF;
            } else if (extension.contains("avif")) {
                mimeType = MIMETYPE_AVIF;
            } else if (extension.contains("jxl")) {
                mimeType = MIMETYPE_JXL;
            } else if (extension.contains("webp")) {
                mimeType = MIMETYPE_WEBP;
            } else if (extension.contains("js")) {
                mimeType = MIMETYPE_JAVASCRIPT;
            } else if (extension.contains("json")) {
                mimeType = MIMETYPE_JSON;
            } else if (extension.contains("flv")) {
                mimeType = MIMETYPE_X_FLV;
            } else if (extension.contains("mov")) {
                mimeType = MIMETYPE_QUICKTIME;
            } else if (extension.contains("avi")) {
                mimeType = MIMETYPE_AVI;
            } else if (extension.contains("wmv")) {
                mimeType = MIMETYPE_WMV;
            } else if (extension.contains("wma")) {
                mimeType = MIMETYPE_WMA;
            } else if (extension.contains("aif")) {
                mimeType = MIMETYPE_AIFF;
            } else if (extension.equals("caf")) {
                mimeType = MIMETYPE_CAF;
            } else if (extension.contains("dat")) {
                mimeType = MIMETYPE_DAT;
            } else if (extension.contains("3gp")) {
                mimeType = MIMETYPE_3GP;
            } else if (extension.contains("jpeg")) {
                mimeType = MIMETYPE_JPEG;
            } else if (extension.contains("jpg")) {
                mimeType = MIMETYPE_JPG;
            } else if (extension.contains("m3u8")) {
                mimeType = MIMETYPE_M3U8;
            } else if (extension.contains("rar")) {
                mimeType = MIMETYPE_RAR;
            } else if (extension.contains("zip")) {
                // IANA canonical, so every producer emits the same zip
                // mime string. The
                // x-zip / x-zip-compressed variants stay around in
                // isZip() to recognise external sources that send them.
                mimeType = MIMETYPE_ZIP_2;
            } else if (extension.contains("mpd")) {
                mimeType = MIMETYPE_MPD;
            } else if (extension.contains("apk")) {
                mimeType = MIMETYPE_APK;
            } else if (extension.contains("xapk")) {
                mimeType = MIMETYPE_X_APK;
            } else if (extension.contains("xapkn")) {
                mimeType = MIMETYPE_M_APK;
            } else if (extension.contains("ts")) {
                mimeType = MIMETYPE_TS;
            } else if (extension.contains("nfo")) {
                mimeType = MIMETYPE_NFO;
            } else if (extension.contains("sfv")) {
                mimeType = MIMETYPE_SFV;
            } else if (extension.contains("cso")) {
                mimeType = MIMETYPE_CSO;
            } else if (extension.contains("xpi")) {
                mimeType = MIMETYPE_XPI;
            } else if (extension.contains("wav")) {
                mimeType = MIMETYPE_AUDIO_WAV;
            } else if (extension.contains("weba")) {
                mimeType = MIMETYPE_WEBM_AUDIO;
            } else if (extension.contains("bmp")) {
                mimeType = MIMETYPE_BMP;
            } else if (extension.contains("3gp")) {
                mimeType = MIMETYPE_3GP_VIDEO;
            } else if (extension.contains("3g2")) {
                mimeType = MIMETYPE_3GP2_VIDEO;
            } else if (extension.contains("apng")) {
                mimeType = MIMETYPE_A_PNG;
            } else {
                Log.d(TAG, "getMimeTypeFromFile extension: " + extension + " mimetype: " + MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension));
                mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
                if (mimeType == null) {
                    mimeType = MIMETYPE_BINARY;
                }
            }

        }
        return mimeType;
    }

    public static String deleteNameCounter(String fileName) {
        if (TextUtils.isEmpty(fileName)) {
            return fileName;
        }
        return fileName.replaceAll(" ?\\(\\d+\\)", "");
    }

    public static String getShortMimeText(String mime) {
        if (TextUtils.isEmpty(mime)) {
            return "bin";
        }
        String ext = getFileExtensionFromMimeType(mime);
        if (!ext.equals("bin") && !ext.equals("txt")) {
            return ext;
        }
        int max_length = 5;
        String short_mime = mime;
        int slashIndex = mime.lastIndexOf("/");
        if (slashIndex > 0)
            short_mime = mime.substring(slashIndex + 1);
        if (short_mime.length() > max_length)
            short_mime = short_mime.substring(0, max_length);
        return short_mime;
    }

    public static String getLongMimeText(Context context, String mime) {
        if(isImage(mime) && !isSVG(mime) && !isGIF(mime)){
            return context.getString(R.string.media_type_image);
        }else if(isVideo(mime)){
            return context.getString(R.string.media_type_video);
        }else if(isAudio(mime)){
            return context.getString(R.string.media_type_audio);
        }else if(isGIF(mime)){
            return context.getString(R.string.media_type_gif);
        }else if(isSVG(mime)){
            return context.getString(R.string.media_type_svg);
        }else if(isApk(mime)){
            return context.getString(R.string.media_type_apk);
        }else if(isCompressed(mime)){
            return context.getString(R.string.media_type_zip);
        }else{
            return String.format("%s %s", getShortMimeText(mime).toUpperCase(), context.getString(R.string.media_type_file));
        }
    }

    //https://android.googlesource.com/platform/frameworks/base/+/7b2f8b8/core/jni/android/graphics/BitmapFactory.cpp
    public static boolean isImage(String mimeType) {
        return Strings.CI.containsAny(mimeType, "image");
    }

    public static boolean isImage(MediaType mediaType) {
        return mediaType != null && Strings.CI.containsAny(mediaType.toString(), "image");
    }

    public static boolean isCompressed(String mimeType) {
        return mimeType != null && (mimeType.contains("zip")
                || mimeType.contains("rar")
                || mimeType.contains("compressed")
                || mimeType.contains("application/tar")
                || mimeType.contains("application/x-xz")
                || mimeType.contains("gzip"));
    }

    public static boolean isDoc(String mimeType) {
        return mimeType != null && (mimeType.contains("text")
                || mimeType.contains("csv")
                || mimeType.contains("pdf")
                || mimeType.contains("msword")
                || mimeType.contains("openxmlformats")
                || mimeType.contains("ms-")
                || mimeType.contains("epub")
                || mimeType.contains("calendar")
                || mimeType.contains("vnd.ms")
                || mimeType.contains("xml")
                || mimeType.contains("officedocument"));
    }

    public static boolean isGIF(String mimeType) {
        return Strings.CI.containsAny(mimeType, "image/gif");
    }

    public static boolean isCaption(String mimeType) {
        return Strings.CI.containsAny(mimeType, "text/vtt") || Strings.CI.containsAny(mimeType, "text/plain");
    }

    public static boolean isSVG(String mimeType) {
        return Strings.CI.containsAny(mimeType, "svg+xml");
    }

    public static boolean isSubtitle(String mimeType) {
        return Strings.CI.containsAny(mimeType, "text/vtt") ||
                Strings.CI.containsAny(mimeType, "text/srt") ||
                Strings.CI.containsAny(mimeType, "application/vtt") ||
                Strings.CI.containsAny(mimeType, "application/x-subrip");
    }

    public static boolean isWEP(String mimeType) {
        return Strings.CI.containsAny(mimeType, "image/webp");
    }

    public static boolean isMimeTypeUnknown(String mimeType) {
        return mimeType != null && (mimeType.equals(FileUriHelper.MIMETYPE_UNKNOWN)
                || mimeType.equals(FileUriHelper.MIMETYPE_UNKNOWN_2)
                || mimeType.equals(FileUriHelper.MIMETYPE_UNKNOWN_3)
                || mimeType.equals(FileUriHelper.MIMETYPE_UNKNOWN_4));
    }

    public static boolean isMimeTypeMedia(String mimeType) {
        return mimeType != null && (mimeType.contains("application/dash")
                || mimeType.contains("mpeg")
                || mimeType.contains("m3u")
                || mimeType.contains("flv")
                || mimeType.contains("dash+xml")
                || mimeType.contains("video/")
                || mimeType.contains("audio/"));
    }

    public static String getFileExtensionFromData(String url){
        String mediaType = DataUris.mediaType(url);
        if (mediaType == null) {
            return "txt";
        }
        return getFileExtensionFromMimeType(mediaType);
    }

    public static String getFileExtensionFromMimeType(String mime) {
        String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
        if (extension == null) {
            //This list will be long
            if (mime == null) {
                extension = "bin";
            } else {
                if (mime.contains(MIMETYPE_HTML)) {
                    extension = "html";
                } else if (mime.contains(MIMETYPE_PHP) || mime.contains(MIMETYPE_X_PHP)) {
                    extension = "php";
                } else if (mime.contains(MIMETYPE_EXE)) {
                    extension = "exe";
                } else if (mime.contains(MIMETYPE_VTT)) {
                    extension = "vtt";
                } else if (mime.contains(MIMETYPE_SRT)) {
                    extension = "srt";
                } else if (mime.contains(MIMETYPE_OGG) || mime.contains(MIMETYPE_AUDIO_OGG) || mime.contains(MIMETYPE_VIDEO_OGG)) {
                    extension = "ogg";
                } else if (mime.contains(MIMETYPE_MATROSKA) || mime.contains(MIMETYPE_MKV)) {
                    extension = "mkv";
                } else if (mime.contains(MIMETYPE_PDF)) {
                    extension = "pdf";
                } else if (mime.contains(MIMETYPE_APPLICATION_X_MPGEURL) || (mime.contains(MIMETYPE_APPLICATION_X_MPGEURL_2) || mime.contains(MIMETYPE_M4S) || mime.contains(MIMETYPE_MP4))) {
                    extension = "mp4";
                } else if (mime.contains(MIMETYPE_AUDIO_X_MPEGURL) || mime.contains(MIMETYPE_AUDIO_MPEGURL)) {
                    extension = "m3u";
                } else if (mime.contains(MIMETYPE_ISO) || mime.contains(MIMETYPE_CD_IMAGE)) {
                    extension = "iso";
                } else if (mime.contains(AUDIO_MP3) || mime.contains(AUDIO_MP3_2) || mime.contains(AUDIO_MP3_3) || mime.contains(AUDIO_MP3_4) || mime.contains(AUDIO_MP3_5) || mime.contains(AUDIO_MP3_6)) {
                    extension = "mp3";
                } else if (mime.contains(MIMETYPE_7Z)) {
                    extension = "7z";
                } else if (mime.contains(MIMETYPE_BZ)) {
                    extension = "bz";
                } else if (mime.contains(MIMETYPE_BZ2)) {
                    extension = "bz2";
                } else if (mime.contains(MIMETYPE_GZ)) {
                    extension = "gz";
                } else if (mime.contains(MIMETYPE_ICO)) {
                    extension = "ico";
                } else if (mime.contains(MIMETYPE_GIF)) {
                    extension = "gif";
                } else if (mime.contains(MIMETYPE_AVIF)) {
                    extension = "avif";
                } else if (mime.contains(MIMETYPE_JXL)) {
                    extension = "jxl";
                } else if (mime.contains(MIMETYPE_JAVASCRIPT)) {
                    extension = "js";
                } else if (mime.contains(MIMETYPE_JSON)) {
                    extension = "json";
                } else if (mime.contains(MIMETYPE_X_FLV)) {
                    extension = "flv";
                } else if (mime.contains(MIMETYPE_QUICKTIME)) {
                    extension = "mov";
                } else if (mime.contains(MIMETYPE_AVI)) {
                    extension = "avi";
                } else if (mime.contains(MIMETYPE_WMV)) {
                    extension = "wmv";
                } else if (mime.contains(MIMETYPE_WMA)) {
                    extension = "wma";
                } else if (mime.contains(MIMETYPE_AIFF)) {
                    extension = "aiff";
                } else if (mime.contains(MIMETYPE_CAF)) {
                    extension = "caf";
                } else if (mime.contains(MIMETYPE_DAT)) {
                    extension = "dat";
                } else if (mime.contains(MIMETYPE_3GP)) {
                    extension = "3gp";
                } else if (mime.contains(MIMETYPE_JPEG)) {
                    extension = "jpeg";
                } else if (mime.contains(MIMETYPE_JPG)) {
                    extension = "jpg";
                } else if (mime.contains(MIMETYPE_WEBP)) {
                    extension = "webp";
                } else if (mime.contains(MIMETYPE_M3U8) || mime.contains(MIMETYPE_APPLICATION_M3U8) || mime.contains(MIMETYPE_BINARY_M3U8)) {
                    extension = "m3u8";
                } else if (mime.contains(MIMETYPE_RAR) || mime.contains(MIMETYPE_RAR_2) || mime.contains(MIMETYPE_RAR_3)) {
                    extension = "rar";
                } else if (mime.contains(MIMETYPE_ZIP) || mime.contains(MIMETYPE_ZIP_2) || mime.contains(MIMETYPE_ZIP_3)) {
                    extension = "zip";
                } else if (mime.contains(MIMETYPE_MPD)) {
                    extension = "mpd";
                } else if (mime.contains(MIMETYPE_APK)) {
                    extension = "apk";
                } else if (mime.contains(MIMETYPE_X_APK)) {
                    extension = "xapk";
                } else if (mime.contains(MIMETYPE_M_APK)) {
                    extension = "apkm";
                } else if (mime.contains(MIMETYPE_TS)) {
                    extension = "ts";
                } else if (mime.contains(MIMETYPE_NFO)) {
                    extension = "nfo";
                } else if (mime.contains(MIMETYPE_SFV)) {
                    extension = "sfv";
                } else if (mime.contains(MIMETYPE_UNKNOWN)) {
                    extension = "bin";
                } else if (mime.contains(MIMETYPE_CSO)) {
                    extension = "cso";
                } else if (mime.contains(MIMETYPE_XPI)) {
                    extension = "xpi";
                }else if (mime.contains(MIMETYPE_AUDIO_WAV)) {
                    extension = "wav";
                } else if (mime.contains(MIMETYPE_AUDIO_FLAC)) {
                    extension = "flac";
                } else if (mime.contains(MIMETYPE_WEBM_AUDIO)) {
                    extension = "weba";
                } else if (mime.contains(MIMETYPE_BMP)) {
                    extension = "bmp";
                } else if (mime.contains(MIMETYPE_3GP)) {
                    extension = "3gp";
                } else if (mime.contains(MIMETYPE_3GP2_VIDEO)) {
                    extension = "3g2";
                } else if (mime.contains(MIMETYPE_A_PNG)) {
                    extension = "apng";
                } else if (mime.contains(MIMETYPE_AUDIO_AAC)) {
                    extension = "aac";
                } else {
                    extension = "bin";
                }
            }
        }
        return extension;
    }


    public static boolean isApk(String mimeType) {
        return mimeType != null && mimeType.equals(MIMETYPE_APK);
    }

    public static boolean isText(String mimeType) {
        return mimeType != null && (mimeType.contains(MIMETYPE_TXT) || mimeType.contains(MIMETYPE_VTT));
    }


    public static boolean isXapk(String mimeType) {
        return mimeType != null && mimeType.equals(MIMETYPE_X_APK);
    }

    public static boolean isMagnetOrTorrent(String mimeType) {
        return mimeType != null && mimeType.contains("x-bittorrent");
    }

    public static boolean isApkM(String mimeType) {
        return mimeType != null && mimeType.equals(MIMETYPE_M_APK);
    }

    public static int getMimeTypeIcon(String mimeType) {

        if (TextUtils.isEmpty(mimeType) || !mimeType.contains("/"))
            return R.drawable.ic_baseline_insert_drive_file_24;

        //split mimetype
        String type = mimeType.substring(0, mimeType.indexOf("/"));
        String subtype = mimeType.substring(mimeType.indexOf("/") + 1);


        return switch (type) {
            case "image" -> R.drawable.ic_baseline_image_24;
            case "audio" -> R.drawable.ic_baseline_audiotrack_24;
            case "video" -> R.drawable.ic_movie_24;
            case "text" -> {
                if ("calendar".equals(subtype)) {
                    yield R.drawable.ic_baseline_calendar_today_24;
                }
                yield R.drawable.ic_baseline_text_snippet_24;
            }
            case "application" -> switch (subtype) {
                case "x-iso9660-image", "x-cd-image" -> R.drawable.ic_baseline_archive_24;
                case "x-bittorrent", "x-bittorrent;x-scheme-handler/magnet;" ->
                        R.drawable.ic_magnet_24;
                case "pdf" -> R.drawable.ic_baseline_picture_as_pdf_24;
                case "zip", "gz", "tar", "rar", "gzip" -> R.drawable.ic_baseline_archive_24;
                case "json", "xml", "txt", "msexcel", "mspowerpoint", "msword", "xlsx", "docx",
                     "odp", "ods", "odt", "htm", "html", "shtml", "xhtml" ->
                        R.drawable.ic_baseline_text_snippet_24;
                case "vnd.android.package-archive", "xapk-package-archive" ->
                        R.drawable.baseline_android_24;
                default -> R.drawable.ic_baseline_insert_drive_file_24;
            };
            default -> R.drawable.ic_baseline_insert_drive_file_24;
        };
    }


    public static boolean isRemote(String filePath){
        return filePath != null
                && (filePath.startsWith("http://") || filePath.startsWith("https://")
                || filePath.startsWith("rtmp://") || filePath.startsWith("rtsp://")
                || filePath.startsWith("mmsh://") || filePath.startsWith("mmst://")
                || filePath.startsWith("hls://"));
    }

    /**
     * Remove characters that must never appear in a name at all — invisible
     * controls and broken UTF-16. Shared with the title-shaping in
     * {@code WebUtils.sanitizeTitleForFilename} so both agree on what "not
     * really a character" means.
     *
     * <p><b>Supplementary-plane characters are KEPT, and stripping them is a
     * bug — do not reintroduce it.</b> A rule here that deleted
     * every code point above U+FFFF took emoji, CJK Extension B, and
     * the Mathematical Alphanumerics (U+1D400) that styled titles are written
     * in: a title written in them lost its whole meaningful part. No filesystem
     * this app writes to has that limitation: ext4 stores filenames as opaque
     * UTF-8 bytes, and FAT32/exFAT store UTF-16 and accept surrogate pairs.
     * The genuinely-invalid case is a LONE surrogate, which
     * {@link #INVISIBLE_CHARS}'s {@code \p{Cs}} already catches on its own.</p>
     */
    public static String stripInvisible(String text) {
        if (TextUtils.isEmpty(text)) return text;
        // Whitespace controls (tab, LF, VT, FF, CR) SEPARATE words, so they
        // become a space; deleting them turned "a\r\nb" into "ab". Everything
        // else in INVISIBLE_CHARS is zero-width and is removed outright.
        String out = text.replaceAll("[\\t\\n\\x0B\\f\\r]", " ");
        return out.replaceAll(INVISIBLE_CHARS, "");
    }

    /**
     * Shorten to at most {@code maxChars} UTF-16 units WITHOUT splitting a
     * surrogate pair.
     *
     * <p>A supplementary code point occupies TWO units, so a blind
     * {@code substring} at the limit can leave a LONE surrogate as the last
     * character — not a character at all, and encoded as U+FFFD by the time it
     * reaches the filesystem. {@link #stripInvisible} would have removed it,
     * but it runs BEFORE this, so the damage would survive into the name. Both
     * length passes in {@link #sanitizeFileName} go through here for that
     * reason; this replaced a bare {@code StringUtils.truncate}, which is
     * unit-based and has no such guard.</p>
     *
     * <p>Package-visible so {@code WebUtils.sanitizeTitleForFilename}'s own
     * length cap shares this one definition rather than growing a second copy
     * that can drift out of step with it.</p>
     */
    /** Longest name a capture's TITLE (an X post's text, a page title) keeps
     *  as a file name; the hard cap of {@link #sanitizeFileName} is for every
     *  other name (typed, received, a server's). */
    public static final int MAX_TITLE_NAME_LENGTH = 100;

    /**
     * A capture's title made a file name: cut to {@link #MAX_TITLE_NAME_LENGTH}
     * at a sentence end or a word ({@link #shortenAtWord}), a real extension
     * kept. Not for a name a person chose — only for one a page gave.
     */
    public static String shortenTitle(String name) {
        if (name == null || name.length() <= MAX_TITLE_NAME_LENGTH) return name;
        String base = baseNameOf(name);
        String suffix = name.substring(base.length());   // "" or ".ext"
        return shortenAtWord(base, MAX_TITLE_NAME_LENGTH - suffix.length()) + suffix;
    }

    /**
     * {@code text} cut to at most {@code maxChars}, where a reader would cut
     * it: after the last sentence in the last 40%, else at the last space in
     * the second half, else on a whole character. Trailing punctuation and
     * spaces the cut leaves behind ("okay," "interview.") are dropped. Why: a
     * blind cut left "…a developer working on qua" (an X post, 2026-12).
     */
    public static String shortenAtWord(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) return text;
        String cut = truncateWholeChars(text, maxChars);
        int end = -1;
        for (int i = cut.length() - 1; i >= maxChars * 6 / 10; i--) {
            if (isSentenceEnd(text, i)) {
                end = i + 1;
                break;
            }
        }
        if (end < 0) {
            // The character right after the cut ends a word (a space, or
            // punctuation): the cut is already on a word boundary.
            char next = text.charAt(cut.length());
            if (Character.isWhitespace(next) || ".,;:!?\u2026)".indexOf(next) >= 0) {
                end = cut.length();
            } else {
                int space = cut.lastIndexOf(' ');
                end = space > maxChars / 2 ? space : cut.length();
            }
        }
        String out = cut.substring(0, end).replaceAll("[\\s.,;:\\-\u2013\u2014]+$", "");
        return out.isEmpty() ? cut : out;
    }

    /** Abbreviations whose full stop does not end a sentence ("Dr. Andrew",
     *  "feat. Another Artist"). Lower case, without the dot. */
    private static final java.util.Set<String> NOT_SENTENCE_ENDS = new java.util.HashSet<>(
            java.util.Arrays.asList("dr", "mr", "mrs", "ms", "prof", "st", "jr", "sr", "vs",
                    "feat", "ft", "vol", "ep", "pt", "no", "nr", "etc", "approx", "inc", "ltd",
                    "co", "sra", "dra", "av", "prod", "ver", "min", "fig", "jan", "feb", "mar",
                    "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec"));

    /** Whether {@code text}'s char at {@code i} ends a sentence: '!', '?' or
     *  '…' followed by a space; or a '.' followed by a space and then an upper
     *  case letter or a digit, after a word that is not a single letter (an
     *  initial) or a known abbreviation. */
    private static boolean isSentenceEnd(String text, int i) {
        char c = text.charAt(i);
        if (i + 1 >= text.length() || !Character.isWhitespace(text.charAt(i + 1))) return false;
        if (c == '!' || c == '?' || c == '\u2026') return true;
        if (c != '.') return false;
        int j = i + 1;
        while (j < text.length() && Character.isWhitespace(text.charAt(j))) j++;
        if (j >= text.length()) return true;
        int next = text.codePointAt(j);
        if (!Character.isUpperCase(next) && !Character.isDigit(next)) return false;
        int k = i;
        while (k > 0 && Character.isLetter(text.charAt(k - 1))) k--;
        String word = text.substring(k, i).toLowerCase(java.util.Locale.ROOT);
        // No word before the dot: a sentence ending in a number or a bracket
        // ("…in 2024. Then", "…(live). Next") still ends there.
        if (word.isEmpty()) return i > 0 && (Character.isDigit(text.charAt(i - 1)) || ")]\"'\u201D".indexOf(text.charAt(i - 1)) >= 0);
        return word.length() > 1 && !NOT_SENTENCE_ENDS.contains(word);
    }

    static String truncateWholeChars(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            // The pair's low half is being cut off — drop its high half too.
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * Replace filesystem-illegal characters with a SPACE, never with nothing.
     * Removing them jams words together ("A|B" → "AB"); a space keeps the
     * boundary and is collapsed away later if it was already beside one.
     */
    public static String replaceIllegalChars(String text) {
        if (TextUtils.isEmpty(text)) return text;
        return text.replaceAll(ILLEGAL_CHARS, " ");
    }

    /** Whether {@code c} may not appear in a filename. */
    public static boolean isIllegalFilenameChar(char c) {
        return "\\/:*?\"<>|".indexOf(c) >= 0;
    }

    /**
     * The input filter for every filename field (Save-file and Rename dialogs).
     *
     * It drops EVERY illegal character in the inserted range. The two
     * hand-rolled copies this replaces inspected only the LAST character of
     * {@code source}, which made them near-useless: they caught a single typed
     * key, but a paste — or the programmatic {@code setText} that pre-fills
     * both dialogs, which is also filtered — sailed through with its illegal
     * characters intact whenever it did not happen to END with one. They also
     * used their own reserved set, different from the one the sanitizer
     * enforced moments later.
     *
     * Returning null means "accept as-is", which is the common path.
     */
    public static InputFilter filenameInputFilter() {
        return (source, start, end, dest, dstart, dend) -> {
            StringBuilder kept = null;
            for (int i = start; i < end; i++) {
                char c = source.charAt(i);
                if (isIllegalFilenameChar(c)) {
                    if (kept == null) {
                        kept = new StringBuilder(end - start);
                        kept.append(source, start, i);
                    }
                } else if (kept != null) {
                    kept.append(c);
                }
            }
            return kept == null ? null : kept.toString();
        };
    }

    /**
     * Make {@code fileName} safe to write, without discarding more of it than
     * necessary.
     *
     * Order is load-bearing: invisibles go first (one hiding between two spaces
     * would otherwise survive the whitespace collapse), then illegal characters
     * become spaces, and only then is whitespace collapsed and trimmed — so a
     * name that was "A | B" ends up "A B" rather than "A  B".
     */
    public static String sanitizeFileName(String fileName) {
        if (TextUtils.isEmpty(fileName))
            return fileName;

        String cleaned = stripInvisible(fileName);
        // Path separators are part of ILLEGAL_CHARS, so a sanitized name cannot
        // reintroduce directory components downstream.
        cleaned = replaceIllegalChars(cleaned);
        cleaned = cleaned.replaceAll("\\s{2,}", " ").trim();
        // A leading dot hides the file; a trailing dot or space is silently
        // dropped by FAT/Windows, so two names that differ only there would
        // collide.
        cleaned = cleaned.replaceAll("^[.\\s]+|[.\\s]+$", "");
        // Collapse interior dot runs so traversal-flavored remnants (e.g.
        // "foo..bar") cannot survive sanitization as a single component.
        cleaned = cleaned.replaceAll("\\.{2,}", ".");

        // Only a tail that looks like an extension is one (the rule
        // checkFileExtension uses). A title with a full stop in it ("…new
        // interview. Andrew is a developer …") used to be split there: the
        // second sentence became a 150-byte "extension", the TITLE was cut to
        // fit 255 bytes around it, and checkFileExtension then appended ".mp4"
        // — 259 bytes, which no Android filesystem accepts, so the path
        // resolver gave up and named the download "download_<time>" (an X post
        // on a device, 2026-12).
        String extension = FilenameUtils.getExtension(cleaned);
        boolean realExtension = isFileExtension(extension);
        String name = realExtension ? FilenameUtils.getBaseName(cleaned) : cleaned;
        String suffix = realExtension ? "." + extension : "";

        name = truncateWholeChars(name, MAX_FILENAME_LENGTH);

        // Leave room for what the later steps add, within the 255-byte limit of
        // a file NAME: the "(n)" a name collision gets (UrlParser.parseFilePath),
        // and the extension checkFileExtension appends from the mime type — to a
        // name with none, or in place of a short one (a ".5" swapped for ".webm").
        int suffixBytes = suffix.getBytes(StandardCharsets.UTF_8).length;
        int reserve = NAME_COUNTER_RESERVE_BYTES + NAME_EXTENSION_RESERVE_BYTES;
        int maxNameBytes = 255 - suffixBytes - reserve;
        while (name.getBytes(StandardCharsets.UTF_8).length > maxNameBytes && name.length() > 1) {
            name = truncateWholeChars(name, name.length() - 1);
        }

        name = StringUtils.trim(name);

        if (name.isEmpty()) {
            name = "download_" + System.currentTimeMillis();
        }

        return name + suffix;
    }

    public static String checkFileExtension(String fileName, String mimeType){
        String extName = FilenameUtils.getExtension(fileName);
        String extensionFromMimeType = FileUriHelper.getFileExtensionFromMimeType(mimeType);
        // FilenameUtils splits on the last dot, but a title like "156. Valero y
        // Juan" (or "Ep. 5") has no real extension — the text after the dot just
        // happens to follow one. Treating it as an extension truncated the name
        // to its first segment ("156"). Only honour the tail as an extension when
        // it actually looks like one (1–4 chars, letters/digits, no spaces);
        // otherwise keep the whole title as the base and give it the mime-derived
        // extension.
        boolean hasRealExt = isPlausibleExtension(extName);
        String baseName = hasRealExt ? FilenameUtils.getBaseName(fileName) : fileName;
        if(!extensionFromMimeType.equals("bin")){
            // Known mime → give the (base or whole) name its proper extension.
            return baseName + "." + extensionFromMimeType;
        }else if(hasRealExt){
            // Unknown mime, but the name already ended in a real extension → keep it.
            return baseName + "." + extName;
        }else{
            // Unknown mime and no real extension → leave the name untouched
            // (don't append a bogus ".bin").
            return fileName;
        }
    }

    /**
     * Whether a name's tail after its last dot is a file extension, for
     * splitting a name into base + extension: up to 10 letters/digits, no
     * whitespace (".torrent", ".xhtml", ".woff2" are extensions; " Andrew is a
     * developer…" after a sentence's full stop is not). Wider than
     * {@link #isPlausibleExtension}, which decides whether checkFileExtension
     * may REPLACE the tail with the mime type's extension.
     */
    static boolean isFileExtension(String ext){
        return ext != null && ext.matches("[A-Za-z0-9]{1,10}");
    }

    /**
     * A file name without its extension, where only a real one counts
     * ({@link #isFileExtension}): "Title. More words" stays whole, which a
     * plain FilenameUtils.getBaseName cut at the full stop.
     */
    public static String baseNameOf(String fileName){
        if (fileName == null) return null;
        return isFileExtension(FilenameUtils.getExtension(fileName))
                ? FilenameUtils.getBaseName(fileName) : fileName;
    }

    /**
     * The name a downloaded file gets once its mime type is known: the base
     * ({@link #baseNameOf}) plus the mime's extension. For a mime that says
     * nothing about the content ({@link #isMimeTypeForced}: octet-stream,
     * force-download), a name that already has a dot keeps its own tail
     * untouched — re-adding that tail to {@code baseNameOf}'s base doubled it
     * ("Title. More words" + " More words") whenever the tail was not an
     * extension. HttpDownloadStrategy.
     */
    public static String nameForMime(String fileName, String mimeType){
        String own = FilenameUtils.getExtension(fileName);
        if (mimeType != null && isMimeTypeForced(mimeType) && own != null && !own.isEmpty()) {
            return fileName;
        }
        String ext = getFileExtensionFromMimeType(mimeType);
        return baseNameOf(fileName) + "." + ext;
    }

    /**
     * Whether {@code ext} (the text after the last dot in a filename) plausibly
     * is a real file extension rather than part of a title that merely contains a
     * period. Real extensions in this app are short and alphanumeric with no
     * whitespace (mp3, mp4, m4a, webm, m3u8, jpg, …); a podcast title tail like
     * " Valero y Juan" is not.
     */
    private static boolean isPlausibleExtension(String ext){
        return ext != null && ext.matches("[A-Za-z0-9]{1,4}");
    }

    public static String decodeName(String name) {
        if (name == null || !URL_ENCODED.matcher(name).find()) {
            return name;
        }
        try {
            // URLDecoder is FORM decoding, where '+' means a space; in a file
            // name or a URL path segment it is a literal plus ("C++%20tutorial").
            return URLDecoder.decode(name.replace("+", "%2B"), "UTF-8");
        } catch (UnsupportedEncodingException | IllegalArgumentException e) {
            Log.e(TAG, "decodeName", e);
        }
        return name;
    }

}
