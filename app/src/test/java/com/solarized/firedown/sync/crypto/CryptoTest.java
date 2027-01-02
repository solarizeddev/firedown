package com.solarized.firedown.sync.crypto;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * JVM unit tests for the sync crypto primitives. The Crockford
 * and HKDF cases are pinned: a drift here would give every existing recovery
 * code another account directory and other keys.
 */
public class CryptoTest {

    private static byte[] hex(String s) {
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return b;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16));
            sb.append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }

    // ---- Crockford (matches crockford.json) ----

    @Test
    public void crockfordSpecExampleBytesEncodeTo26Chars() {
        // Spec §3 example BYTES -> the correct 26-char MSB-first encoding (the
        // spec's printed 28-char string is illustrative/wrong).
        byte[] bytes = hex("018d7e4a1c9f0eb547236bfa02d4c891");
        String enc = Crockford.encode(bytes);
        assertEquals("066QWJGWKW7BAHS3DFX05N68J4", enc);
        assertEquals(26, enc.length());
        assertArrayEquals(bytes, Crockford.decode(enc));
    }

    @Test
    public void crockfordCaseInsensitiveAndHyphenTolerant() {
        byte[] raw = hex("000102030405060708090a0b0c0d0e0f");
        String enc = Crockford.encode(raw);
        assertArrayEquals(raw, Crockford.decode(enc.toLowerCase()));
        assertArrayEquals(raw, Crockford.decode(enc.substring(0, 4) + "-" + enc.substring(4)));
    }

    @Test(expected = IllegalArgumentException.class)
    public void crockfordRejectsU() {
        Crockford.decode("UUUU");
    }

    // ---- HKDF (RFC 5869 test case 1) ----

    @Test
    public void hkdfRfc5869Case1() {
        byte[] ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] salt = hex("000102030405060708090a0b0c");
        byte[] info = hex("f0f1f2f3f4f5f6f7f8f9");
        byte[] prk = Hkdf.extract(salt, ikm);
        assertEquals("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5", hex(prk));
        byte[] okm = Hkdf.expand(prk, info, 42);
        assertEquals(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
                hex(okm));
    }

    // ---- PoW ----

    @Test
    public void powSolveAndVerify() {
        byte[] account = hex("018d7e4a1c9f0eb547236bfa02d4c891");
        byte[] challenge = new byte[32];
        int k = 12; // cheap for a test
        byte[] nonce = Pow.solve(account, challenge, k);
        assertTrue(Pow.verify(account, challenge, nonce, k));
    }

    @Test
    public void leadingZeroBits() {
        assertEquals(0, Pow.leadingZeroBits(new byte[]{(byte) 0xff}));
        assertEquals(7, Pow.leadingZeroBits(new byte[]{0x01}));
        assertEquals(16, Pow.leadingZeroBits(new byte[]{0x00, 0x00, (byte) 0x80}));
    }

    // ---- identity ----

    @Test
    public void identityIsDeterministicAndShaped() {
        byte[] code = new byte[32];
        for (int i = 0; i < 32; i++) {
            code[i] = (byte) (i * 7);
        }
        SyncIdentity a = SyncIdentity.fromCode(code);
        SyncIdentity b = SyncIdentity.fromCode(code.clone());
        // Deterministic: same code -> same identity on any device.
        assertEquals(a.accountBase32(), b.accountBase32());
        assertArrayEquals(a.fileKey(), b.fileKey());
        assertEquals(16, a.accountId().length);
        assertEquals(26, a.accountBase32().length());
        assertEquals(32, a.fileKey().length);
        // Pinned: this names the directory existing backups are in.
        assertEquals("69XRD6YA4AQCX05XE1M52WZQZW", a.accountBase32());
        assertEquals("3866ae3c97d90547392a19d20d5323bf4fa471d3f0b5ab0bd49424abc200c3a0", hex(a.fileKey()));
    }

    @Test
    public void recoveryCodeRoundTrip() {
        byte[] code = SyncIdentity.generateRecoveryCode();
        assertEquals(32, code.length);
        String enc = SyncIdentity.encodeRecoveryCode(code);
        assertArrayEquals(code, SyncIdentity.decodeRecoveryCode(enc));
        // Grouped display is hyphen-tolerant on decode.
        assertArrayEquals(code, SyncIdentity.decodeRecoveryCode(SyncIdentity.grouped(enc)));
    }

    // ---- Blob round-trip ----

    @Test
    public void blobEncryptDecryptRoundTrip() throws Exception {
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) {
            key[i] = (byte) (i + 1);
        }
        String json = "{\"v\":1,\"bookmarks\":[],\"tombstones\":[]}";
        byte[] blob = BookmarkBlob.encrypt(json, key);
        assertEquals(json, BookmarkBlob.decrypt(blob, key));

        // Wrong key must fail AEAD.
        byte[] wrong = key.clone();
        wrong[0] ^= 0xff;
        try {
            BookmarkBlob.decrypt(blob, wrong);
            throw new AssertionError("decrypt with wrong key should fail");
        } catch (java.security.GeneralSecurityException expected) {
            // ok
        }
        // Ciphertext is not the plaintext.
        assertNotEquals(json, hex(blob));
    }
}
