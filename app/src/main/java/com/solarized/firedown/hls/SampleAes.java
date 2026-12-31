package com.solarized.firedown.hls;

import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Apple's SAMPLE-AES ("MPEG-2 Stream Encryption Format for HTTP Live
 * Streaming"), decrypted sample by sample after Media3's TS readers have
 * cut the samples: AES-128-CBC with the segment's key and IV, no padding,
 * the chain starting over at each protected block.
 *
 * <ul>
 *   <li>H.264: NAL units of type 1 and 5 longer than 48 bytes, encrypted on
 *       the stream as it was (emulation prevention already applied), then
 *       escaped again. So the decryption removes emulation prevention, then
 *       leaves the NAL type byte and the 31 bytes after it clear and
 *       decrypts one 16-byte block in ten from there (16 encrypted, up to
 *       144 clear; a last block of 16 bytes or less is clear). What comes
 *       out is the original escaped NAL: it is not escaped again.</li>
 *   <li>AAC (a raw frame: Media3's ADTS reader has taken the header off) and
 *       AC-3 (a whole sync frame): 16 bytes clear, then every whole 16-byte
 *       block, the rest clear.</li>
 *   <li>E-AC-3: the same per sync frame, but the chain goes on across the
 *       sync frames of one audio frame (six audio blocks, with their
 *       dependent substreams) and starts over at the next.</li>
 * </ul>
 *
 * <p>The clear bytes hold what the readers parse (NAL headers, slice header
 * starts, ADTS and sync-frame headers), which is why decrypting after them
 * works. Pure Java.
 */
public final class SampleAes {

    /** SAMPLE-AES stream types in the PMT, and the clear type each stands for. */
    public static final int STREAM_TYPE_H264 = 0xDB;
    public static final int STREAM_TYPE_AAC = 0xCF;
    public static final int STREAM_TYPE_AC3 = 0xC1;
    public static final int STREAM_TYPE_E_AC3 = 0xC2;

    private static final int[] EAC3_BLOCKS = {1, 2, 3, 6};

    private final SecretKeySpec key;
    private final byte[] iv;
    private final Cipher cipher;
    private byte[] chainIv;
    /** Audio blocks of the E-AC-3 audio frame decrypted so far; 0 = the next one starts a frame. */
    private int eac3Blocks;

    public SampleAes(byte[] key, byte[] iv) {
        this.key = new SecretKeySpec(key, "AES");
        this.iv = iv.clone();
        this.chainIv = this.iv.clone();
        try {
            cipher = Cipher.getInstance("AES/CBC/NoPadding");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The clear stream type for a SAMPLE-AES one, or the type itself. */
    public static int clearStreamType(int streamType) {
        switch (streamType) {
            case STREAM_TYPE_H264:
                return 0x1B;
            case STREAM_TYPE_AAC:
                return 0x0F;
            case STREAM_TYPE_AC3:
                return 0x81;
            case STREAM_TYPE_E_AC3:
                return 0x87;
            default:
                return streamType;
        }
    }

    public static boolean isEncryptedStreamType(int streamType) {
        return clearStreamType(streamType) != streamType;
    }

    /** An AAC raw frame or an AC-3 sync frame, decrypted in place. */
    public void decryptAudio(byte[] data, int offset, int length) {
        chainIv = iv.clone();
        decryptBlocks(data, offset + 16, (length - 16) / 16);
    }

    /** An E-AC-3 sync frame, decrypted in place, the chain carried through its audio frame. */
    public void decryptEac3(byte[] data, int offset, int length) {
        if (length < 6) {
            return;
        }
        boolean dependent = ((data[offset + 2] & 0xC0) >> 6) == 1;
        int fscod = (data[offset + 4] & 0xC0) >> 6;
        int blocks = fscod == 3 ? 6 : EAC3_BLOCKS[(data[offset + 4] & 0x30) >> 4];
        if (!dependent && eac3Blocks == 0) {
            chainIv = iv.clone();
        }
        decryptBlocks(data, offset + 16, (length - 16) / 16);
        if (!dependent) {
            eac3Blocks += blocks;
            if (eac3Blocks >= 6) {
                // The dependent substreams after it still belong to this frame.
                eac3Blocks = 0;
            }
        }
    }

    /**
     * An H.264 access unit (Annex B), decrypted. The result is shorter when
     * an encrypted NAL carried emulation prevention bytes.
     */
    public byte[] decryptH264(byte[] data, int offset, int length) {
        int end = offset + length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(length);
        int i = offset;
        // Bytes before the first start code (none in a well-formed sample) are kept.
        int first = nextStartCode(data, i, end);
        if (first < 0) {
            return Arrays.copyOfRange(data, offset, end);
        }
        out.write(data, i, first - i);
        i = first;
        while (i < end) {
            int scLen = startCodeLength(data, i, end);
            int nalStart = i + scLen;
            int next = nextStartCode(data, nalStart, end);
            int nalEnd = next < 0 ? end : next;
            // Trailing zero bytes belong to the next start code (zero_byte), not the NAL.
            int trimmed = nalEnd;
            while (next >= 0 && trimmed > nalStart && data[trimmed - 1] == 0) {
                trimmed--;
            }
            out.write(data, i, scLen);
            if (trimmed > nalStart) {
                int type = data[nalStart] & 0x1F;
                if ((type == 1 || type == 5) && trimmed - nalStart > 48) {
                    byte[] nal = unescape(data, nalStart, trimmed);
                    decryptNal(nal);
                    out.write(nal, 0, nal.length);
                } else {
                    out.write(data, nalStart, trimmed - nalStart);
                }
            }
            out.write(data, trimmed, nalEnd - trimmed);
            i = nalEnd;
        }
        return out.toByteArray();
    }

    /**
     * A Common Encryption (ISO/IEC 23001-7) sample of an fMP4 segment, as
     * Media3's FragmentedMp4Extractor hands it: an encryption prefix (a
     * signal byte with the IV size and the subsample flag, the IV, then
     * subsample count and (clear, encrypted) sizes) before the sample, which
     * is decrypted in place. {@code ctr}: AES-CTR (cenc, cens), the keystream
     * running on through the sample's encrypted ranges; else AES-CBC (cbcs,
     * cbc1), cbcs starting over from the IV at each subsample. A pattern of
     * {@code cryptBlocks}:{@code skipBlocks} 16-byte blocks applies within
     * each encrypted range (0:0 = every block); a last partial block is
     * clear in CBC. The key is the playlist's (KEYFORMAT identity).
     *
     * @return the offset of the sample's first byte, past the prefix
     */
    public int decryptCommon(byte[] data, int offset, int length, boolean ctr,
                             int cryptBlocks, int skipBlocks, boolean restartPerSubsample) {
        int p = offset;
        int end = offset + length;
        int signal = data[p++] & 0xFF;
        int ivSize = signal & 0x7F;
        if (ivSize > 16 || p + ivSize > end) {
            throw new IllegalStateException("sample encryption IV of " + ivSize + " bytes");
        }
        byte[] sampleIv = new byte[16];
        System.arraycopy(data, p, sampleIv, 0, ivSize);
        p += ivSize;
        int[] clear;
        long[] encrypted;
        if ((signal & 0x80) != 0) {
            int count = ((data[p] & 0xFF) << 8) | (data[p + 1] & 0xFF);
            p += 2;
            clear = new int[count];
            encrypted = new long[count];
            for (int i = 0; i < count; i++) {
                clear[i] = ((data[p] & 0xFF) << 8) | (data[p + 1] & 0xFF);
                encrypted[i] = ((data[p + 2] & 0xFFL) << 24) | ((data[p + 3] & 0xFFL) << 16)
                        | ((data[p + 4] & 0xFFL) << 8) | (data[p + 5] & 0xFFL);
                p += 6;
            }
        } else {
            clear = new int[] {0};
            encrypted = new long[] {end - p};
        }
        int sample = p;
        try {
            Cipher c = Cipher.getInstance(ctr ? "AES/CTR/NoPadding" : "AES/CBC/NoPadding");
            if (ctr) {
                c.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(sampleIv));
            }
            byte[] chain = sampleIv.clone();
            for (int i = 0; i < clear.length; i++) {
                p += clear[i];
                int range = (int) Math.min(encrypted[i], end - p);
                if (range <= 0) {
                    continue;
                }
                if (!ctr && (restartPerSubsample || i == 0)) {
                    chain = sampleIv.clone();
                }
                chain = decryptRange(c, ctr, chain, data, p, range, cryptBlocks, skipBlocks);
                p += range;
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        return sample;
    }

    /** One encrypted range by its pattern; returns the CBC chain value after it. */
    private byte[] decryptRange(Cipher c, boolean ctr, byte[] chain, byte[] d, int p, int len,
                                int cryptBlocks, int skipBlocks) throws GeneralSecurityException {
        boolean pattern = cryptBlocks > 0 || skipBlocks > 0;
        int q = p;
        int end = p + len;
        if (ctr && !pattern) {
            // The whole range, partial block included.
            byte[] clear = c.update(d, q, len);
            System.arraycopy(clear, 0, d, q, clear.length);
            return chain;
        }
        while (end - q >= 16) {
            int n = pattern ? cryptBlocks : Integer.MAX_VALUE;
            int blocks = Math.min(n, (end - q) / 16);
            if (blocks > 0) {
                int bytes = blocks * 16;
                if (ctr) {
                    byte[] clear = c.update(d, q, bytes);
                    System.arraycopy(clear, 0, d, q, bytes);
                } else {
                    byte[] last = Arrays.copyOfRange(d, q + bytes - 16, q + bytes);
                    c.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(chain));
                    byte[] clear = c.doFinal(d, q, bytes);
                    System.arraycopy(clear, 0, d, q, bytes);
                    chain = last;
                }
                q += bytes;
            }
            if (!pattern) {
                break;
            }
            q += Math.min((long) skipBlocks * 16, end - q);
        }
        // A last block under 16 bytes is clear (CBC; CTR with a pattern).
        return chain;
    }

    /** One NAL without the escape bytes: 32 clear, then 16 encrypted and up to 144 clear, repeated. */
    void decryptNal(byte[] nal) {
        chainIv = iv.clone();
        int p = 32;
        int rem = nal.length - 32;
        while (rem > 0) {
            if (rem > 16) {
                decryptBlocks(nal, p, 1);
                p += 16;
                rem -= 16;
            }
            int skip = Math.min(144, rem);
            p += skip;
            rem -= skip;
        }
    }

    /** Whole blocks in place, CBC continuing from the last ciphertext block. */
    private void decryptBlocks(byte[] d, int p, int blocks) {
        if (blocks <= 0) {
            return;
        }
        int len = blocks * 16;
        byte[] last = Arrays.copyOfRange(d, p + len - 16, p + len);
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(chainIv));
            byte[] clear = cipher.doFinal(d, p, len);
            System.arraycopy(clear, 0, d, p, len);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        chainIv = last;
    }

    // ---- Annex B helpers ------------------------------------------------------

    static int nextStartCode(byte[] d, int from, int end) {
        for (int i = from; i + 2 < end; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                return i > from && d[i - 1] == 0 ? i - 1 : i;
            }
        }
        return -1;
    }

    private static int startCodeLength(byte[] d, int i, int end) {
        return i + 3 < end && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1 ? 4 : 3;
    }

    /** Removes emulation prevention bytes (00 00 03 → 00 00). */
    static byte[] unescape(byte[] d, int from, int to) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(to - from);
        int zeros = 0;
        for (int i = from; i < to; i++) {
            int b = d[i] & 0xFF;
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }
}
