package com.vaultsync.crypto;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The vault's encryption, byte for byte as in src/crypto/VaultCrypto.ts, which describes the
 * format and the reasons for it. Both are held to test/vectors/crypto-v1.json.
 */
public final class VaultCrypto {

    public static final int KEY_LENGTH = 32;

    private static final byte[] HEADER = {'V', 'S', 'E', 1};
    private static final int NONCE_LENGTH = 12;
    private static final int TAG_LENGTH = 16;
    private static final byte[] PATH_AAD = utf8("vault-path");
    private static final byte PATH_NONCE_DOMAIN = (byte) 0xfe;
    private static final String BASE32 = "abcdefghijklmnopqrstuvwxyz234567";
    private static final int MAX_NAME = 200;
    private static final int NAME_CHUNK = 180;
    private static final Pattern SPLIT_NAME = Pattern.compile("8(\\d{1,4})-(.*)");

    private VaultCrypto() {
    }

    public static byte[] encryptBlob(byte[] key, String path, byte[] plain) {
        byte[] pathBytes = utf8(path);
        byte[] nonceInput = ByteBuffer.allocate(5 + pathBytes.length + plain.length).order(ByteOrder.LITTLE_ENDIAN)
                .put(HEADER[3]).putInt(pathBytes.length).put(pathBytes).put(plain).array();
        byte[] nonce = Arrays.copyOf(hmac(key, nonceInput), NONCE_LENGTH);
        byte[] sealed = seal(key, nonce, pathBytes, plain);
        return ByteBuffer.allocate(HEADER.length + NONCE_LENGTH + sealed.length).put(HEADER).put(nonce).put(sealed).array();
    }

    /** @throws UndecryptableException when the bytes are not a blob of this key at this path */
    public static byte[] decryptBlob(byte[] key, String path, byte[] blob) {
        int start = HEADER.length + NONCE_LENGTH;
        if (blob.length < start + TAG_LENGTH || !Arrays.equals(HEADER, Arrays.copyOf(blob, HEADER.length))) {
            throw new UndecryptableException();
        }
        return open(key, Arrays.copyOfRange(blob, HEADER.length, start), utf8(path), Arrays.copyOfRange(blob, start, blob.length));
    }

    public static String encryptPath(byte[] key, String path) {
        List<String> out = new ArrayList<>();
        for (String name : path.split("/", -1)) {
            String encrypted = name.isEmpty() ? "" : encryptName(key, name);
            if (encrypted.length() <= MAX_NAME) {
                out.add(encrypted);
                continue;
            }
            int chunks = (encrypted.length() + NAME_CHUNK - 1) / NAME_CHUNK;
            for (int i = 0; i < chunks; i++) {
                String chunk = encrypted.substring(i * NAME_CHUNK, Math.min(encrypted.length(), (i + 1) * NAME_CHUNK));
                out.add(i == 0 ? "8" + chunks + "-" + chunk : chunk);
            }
        }
        return String.join("/", out);
    }

    /** @throws UndecryptableException when the path was not encrypted with this key */
    public static String decryptPath(byte[] key, String encrypted) {
        String[] parts = encrypted.split("/", -1);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) {
            Matcher split = SPLIT_NAME.matcher(parts[i]);
            if (!split.matches()) {
                out.add(parts[i].isEmpty() ? "" : decryptName(key, parts[i]));
                continue;
            }
            StringBuilder name = new StringBuilder(split.group(2));
            for (int left = Integer.parseInt(split.group(1)) - 1; left > 0 && i + 1 < parts.length; left--) name.append(parts[++i]);
            out.add(decryptName(key, name.toString()));
        }
        return String.join("/", out);
    }

    /** A key holder's proof of a deletion; see deletionProof in VaultCrypto.ts. */
    public static String deletionProof(byte[] key, String encryptedPath, String blobHash) {
        return hex(hmac(key, utf8("cipher-sync/delete/v1\0" + encryptedPath + "\0" + blobHash)));
    }

    /** The MAC of a version stamp; see versionMac in VaultCrypto.ts. */
    public static String versionMac(byte[] key, String encryptedPath, String blobHash, long version) {
        return hex(hmac(key, utf8("cipher-sync/version/v1\0" + encryptedPath + "\0" + blobHash + "\0" + version)));
    }

    /** Raised for content or a path this key does not open. Says nothing about either. */
    public static class UndecryptableException extends RuntimeException {
        UndecryptableException() {
            super("not encrypted with the vault key");
        }
    }

    private static String encryptName(byte[] key, String name) {
        byte[] plain = utf8(name);
        byte[] nonceInput = ByteBuffer.allocate(1 + plain.length).put(PATH_NONCE_DOMAIN).put(plain).array();
        byte[] nonce = Arrays.copyOf(hmac(key, nonceInput), NONCE_LENGTH);
        byte[] sealed = seal(key, nonce, PATH_AAD, plain);
        return base32(ByteBuffer.allocate(NONCE_LENGTH + sealed.length).put(nonce).put(sealed).array());
    }

    private static String decryptName(byte[] key, String encrypted) {
        byte[] data = fromBase32(encrypted);
        if (data.length < NONCE_LENGTH + TAG_LENGTH) throw new UndecryptableException();
        byte[] plain = open(key, Arrays.copyOf(data, NONCE_LENGTH), PATH_AAD, Arrays.copyOfRange(data, NONCE_LENGTH, data.length));
        return new String(plain, StandardCharsets.UTF_8);
    }

    private static byte[] seal(byte[] key, byte[] nonce, byte[] aad, byte[] plain) {
        try {
            return gcm(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plain);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM is not available", e);
        }
    }

    private static byte[] open(byte[] key, byte[] nonce, byte[] aad, byte[] sealed) {
        try {
            return gcm(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(sealed);
        } catch (GeneralSecurityException e) {
            throw new UndecryptableException();
        }
    }

    private static Cipher gcm(int mode, byte[] key, byte[] nonce, byte[] aad) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LENGTH * 8, nonce));
        cipher.updateAAD(aad);
        return cipher;
    }

    private static byte[] hmac(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    private static String base32(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        int bits = 0;
        int value = 0;
        for (byte b : bytes) {
            value = (value << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32.charAt((value >>> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0) out.append(BASE32.charAt((value << (5 - bits)) & 31));
        return out.toString();
    }

    private static byte[] fromBase32(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int bits = 0;
        int value = 0;
        for (char c : text.toCharArray()) {
            int index = BASE32.indexOf(c);
            if (index < 0) throw new UndecryptableException();
            value = (value << 5) | index;
            bits += 5;
            if (bits >= 8) {
                out.write((value >>> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
