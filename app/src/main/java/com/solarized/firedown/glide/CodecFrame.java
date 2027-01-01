package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.MediaFormatUtil;
import androidx.media3.common.util.UnstableApi;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.hls.IntraPicture;
import com.solarized.firedown.hls.Keyframe;
import com.solarized.firedown.hls.YuvFrame;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A keyframe given to the phone's video decoders themselves, for what its
 * MediaMetadataRetriever has no picture of though it plays: it turns no 10-bit
 * frame into a bitmap on many phones (4K HDR), and asks one decoder only. The
 * planes come back to us and {@link YuvFrame} makes the pixels.
 */
@OptIn(markerClass = UnstableApi.class)
final class CodecFrame {

    private static final String TAG = "CodecFrame";
    /** For all the decoders asked together. */
    private static final long DEADLINE_MS = 3_000;
    private static final int MAX_DECODERS = 3;
    private static final long POLL_US = 20_000;

    private CodecFrame() {}

    /** The picture, at least twice {@code maxWidth} wide where it is that large; not turned. One at a time. */
    @Nullable
    static synchronized Bitmap decode(Keyframe k, int maxWidth) {
        String mime = baseMime(k.format);
        if (mime == null || k.format.width <= 0 || k.format.height <= 0) {
            return null;
        }
        MediaFormat format = MediaFormatUtil.createMediaFormatFromFormat(
                k.format.buildUpon().setSampleMimeType(mime).setRotationDegrees(0).build());
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, k.data.length);
        // Not in a hurry: a page's own player comes first.
        format.setInteger(MediaFormat.KEY_PRIORITY, 1);
        long deadline = SystemClock.elapsedRealtime() + DEADLINE_MS;
        for (MediaCodecInfo info : decoders(mime)) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                break;
            }
            try {
                Bitmap b = decode(info, mime, format, k, maxWidth, deadline);
                if (b != null) {
                    return b;
                }
                log(info.getName() + ": no frame of " + k);
            } catch (IOException | RuntimeException e) {
                // Not its profile or size, or no instance free.
                log(info.getName() + ": " + e + " for " + k);
            }
        }
        return null;
    }

    @Nullable
    private static Bitmap decode(MediaCodecInfo info, String mime, MediaFormat format, Keyframe k, int maxWidth,
                                 long deadline) throws IOException {
        boolean tenBits = isTenBits(k.format) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && lists(info.getCapabilitiesForType(mime), MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, tenBits
                ? MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
                : MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        MediaCodec codec = MediaCodec.createByCodecName(info.getName());
        try {
            codec.configure(format, null, null, 0);
            codec.start();
            // The frame, then an empty end: some decoders answer a buffer that is both with no picture.
            int queued = 0;
            MediaCodec.BufferInfo out = new MediaCodec.BufferInfo();
            while (SystemClock.elapsedRealtime() < deadline) {
                if (queued < 2) {
                    int in = codec.dequeueInputBuffer(POLL_US);
                    if (in >= 0 && queued == 1) {
                        codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        queued = 2;
                    } else if (in >= 0) {
                        ByteBuffer b = codec.getInputBuffer(in);
                        if (b == null || b.capacity() < k.data.length) {
                            return null;
                        }
                        b.clear();
                        b.put(k.data);
                        codec.queueInputBuffer(in, 0, k.data.length, 0, 0);
                        queued = 1;
                    }
                }
                int i = codec.dequeueOutputBuffer(out, POLL_US);
                if (i < 0) {
                    continue;
                }
                if (out.size > 0) {
                    Image image = codec.getOutputImage(i);
                    return image != null ? pixels(image, codec.getOutputFormat(i), k.format, maxWidth) : null;
                }
                codec.releaseOutputBuffer(i, false);
                if ((out.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return null;
                }
            }
            return null;
        } finally {
            codec.release();
        }
    }

    @Nullable
    private static Bitmap pixels(Image image, MediaFormat out, Format source, int maxWidth) {
        boolean wide = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && image.getFormat() == ImageFormat.YCBCR_P010;
        Image.Plane[] p = image.getPlanes();
        if (!wide && image.getFormat() != ImageFormat.YUV_420_888 || p.length != 3) {
            return null;
        }
        ColorInfo color = source.colorInfo;
        YuvFrame f = new YuvFrame();
        f.y = p[0].getBuffer();
        f.u = p[1].getBuffer();
        f.v = p[2].getBuffer();
        f.yRow = p[0].getRowStride();
        f.uRow = p[1].getRowStride();
        f.vRow = p[2].getRowStride();
        f.yPixel = p[0].getPixelStride();
        f.uPixel = p[1].getPixelStride();
        f.vPixel = p[2].getPixelStride();
        f.wide = wide;
        Rect crop = image.getCropRect();
        f.left = crop.left;
        f.top = crop.top;
        f.width = crop.width();
        f.height = crop.height();
        int standard = value(out, MediaFormat.KEY_COLOR_STANDARD, color != null ? color.colorSpace : 0);
        f.matrix = standard == MediaFormat.COLOR_STANDARD_BT2020 ? YuvFrame.BT2020
                : standard == MediaFormat.COLOR_STANDARD_BT709 ? YuvFrame.BT709
                : standard > 0 || f.height < 720 ? YuvFrame.BT601 : YuvFrame.BT709;
        f.fullRange = value(out, MediaFormat.KEY_COLOR_RANGE, color != null ? color.colorRange : 0)
                == MediaFormat.COLOR_RANGE_FULL;
        f.pq = value(out, MediaFormat.KEY_COLOR_TRANSFER, color != null ? color.colorTransfer : 0)
                == MediaFormat.COLOR_TRANSFER_ST2084;
        int step = ClipFrame.step(f.width, maxWidth);
        return Bitmap.createBitmap(f.argb(step), IntraPicture.sampled(f.width, step),
                IntraPicture.sampled(f.height, step), Bitmap.Config.ARGB_8888);
    }

    /** What the decoder says, else what the file does ({@link ColorInfo}'s values are MediaFormat's). */
    private static int value(MediaFormat out, String key, int stated) {
        int v = out.containsKey(key) ? out.getInteger(key) : 0;
        return v > 0 ? v : stated;
    }

    private static boolean isTenBits(Format f) {
        ColorInfo c = f.colorInfo;
        return c != null && (c.lumaBitdepth > 8 || c.colorTransfer == C.COLOR_TRANSFER_ST2084
                || c.colorTransfer == C.COLOR_TRANSFER_HLG);
    }

    private static boolean lists(MediaCodecInfo.CodecCapabilities c, int colorFormat) {
        for (int f : c.colorFormats) {
            if (f == colorFormat) {
                return true;
            }
        }
        return false;
    }

    /** The phone's decoders of a type in its own order, those for protected video left out. */
    private static List<MediaCodecInfo> decoders(String mime) {
        List<MediaCodecInfo> out = new ArrayList<>();
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || out.size() >= MAX_DECODERS
                    || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias()) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mime) && !info.getCapabilitiesForType(type)
                        .isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)) {
                    out.add(info);
                }
            }
        }
        return out;
    }

    /**
     * The codec a decoder is asked for. Dolby Vision's base layer is a plain
     * picture, except in profile 5, whose colours are its own.
     */
    @Nullable
    private static String baseMime(Format f) {
        if (!MimeTypes.VIDEO_DOLBY_VISION.equals(f.sampleMimeType)) {
            return f.sampleMimeType;
        }
        String codecs = f.codecs != null ? f.codecs : "";
        if (codecs.startsWith("dvav") || codecs.startsWith("dva1")) {
            return MimeTypes.VIDEO_H264;
        }
        if (codecs.startsWith("dav1")) {
            return MimeTypes.VIDEO_AV1;
        }
        return codecs.startsWith("dvhe.05") || codecs.startsWith("dvh1.05") ? null : MimeTypes.VIDEO_H265;
    }

    private static void log(String m) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, m);
        }
    }
}
