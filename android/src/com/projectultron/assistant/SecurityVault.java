package com.projectultron.assistant;

import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cryptographic vault utilities (Blueprint Part 7, SEC-07):
 * - Salted PBKDF2-HMAC-SHA256 + AES-256-GCM encrypted backup & restore
 * - Salted SHA-256 PIN verification (never stores plaintext PINs)
 */
public final class SecurityVault {
    private static final byte[] MAGIC = "ULTRONANDROID1".getBytes(StandardCharsets.UTF_8);
    private static final int ITERATIONS = 100_000;
    private static final int SALT_LEN = 16;
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;

    private SecurityVault() {}

    private static byte[] deriveKey(String passphrase, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, 256);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return skf.generateSecret(spec).getEncoded();
    }

    public static byte[] encryptBackup(String jsonPayload, String passphrase) throws Exception {
        if (passphrase == null || passphrase.length() < 4) {
            throw new IllegalArgumentException("Backup passphrase must be at least 4 characters.");
        }
        SecureRandom rng = new SecureRandom();
        byte[] salt = new byte[SALT_LEN];
        byte[] iv = new byte[IV_LEN];
        rng.nextBytes(salt);
        rng.nextBytes(iv);

        byte[] key = deriveKey(passphrase, salt);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(MAGIC);
        byte[] ct = cipher.doFinal(jsonPayload.getBytes(StandardCharsets.UTF_8));

        byte[] out = new byte[MAGIC.length + SALT_LEN + IV_LEN + ct.length];
        int pos = 0;
        System.arraycopy(MAGIC, 0, out, pos, MAGIC.length); pos += MAGIC.length;
        System.arraycopy(salt, 0, out, pos, SALT_LEN); pos += SALT_LEN;
        System.arraycopy(iv, 0, out, pos, IV_LEN); pos += IV_LEN;
        System.arraycopy(ct, 0, out, pos, ct.length);
        return out;
    }

    public static String decryptBackup(byte[] blob, String passphrase) throws Exception {
        if (blob == null || blob.length < MAGIC.length + SALT_LEN + IV_LEN + 16) {
            throw new IllegalArgumentException("Invalid or truncated backup file.");
        }
        byte[] header = Arrays.copyOfRange(blob, 0, MAGIC.length);
        if (!Arrays.equals(header, MAGIC)) {
            throw new IllegalArgumentException("Not a valid Project Ultron encrypted backup.");
        }
        int pos = MAGIC.length;
        byte[] salt = Arrays.copyOfRange(blob, pos, pos + SALT_LEN); pos += SALT_LEN;
        byte[] iv = Arrays.copyOfRange(blob, pos, pos + IV_LEN); pos += IV_LEN;
        byte[] ct = Arrays.copyOfRange(blob, pos, blob.length);

        byte[] key = deriveKey(passphrase, salt);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(MAGIC);
        byte[] pt = cipher.doFinal(ct);
        return new String(pt, StandardCharsets.UTF_8);
    }

    public static String makeSaltedPinHash(String pin) throws Exception {
        SecureRandom rng = new SecureRandom();
        byte[] salt = new byte[16];
        rng.nextBytes(salt);
        String digest = sha256Hex(salt, pin);
        return Base64.encodeToString(salt, Base64.NO_WRAP) + ":" + digest;
    }

    public static boolean verifyPin(String pin, String stored) {
        if (pin == null || stored == null || !stored.contains(":")) return false;
        try {
            String[] parts = stored.split(":", 2);
            byte[] salt = Base64.decode(parts[0], Base64.NO_WRAP);
            String candidate = sha256Hex(salt, pin);
            return MessageDigest.isEqual(
                candidate.getBytes(StandardCharsets.UTF_8),
                parts[1].getBytes(StandardCharsets.UTF_8)
            );
        } catch (Exception e) {
            return false;
        }
    }

    private static String sha256Hex(byte[] salt, String value) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(salt);
        byte[] hash = md.digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
