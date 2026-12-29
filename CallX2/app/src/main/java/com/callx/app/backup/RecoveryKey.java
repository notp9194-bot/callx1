package com.callx.app.backup;

import android.util.Base64;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** A random 128-bit key the user writes down; it can unlock the password-derived backup key. */
final class RecoveryKey {
    static String create() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02X", x & 0xff));
        return s.toString();
    }

    static String clean(String typed) { return typed.replaceAll("[\\s-]", "").toUpperCase(java.util.Locale.ROOT); }

    static boolean looksLike(String typed) { return clean(typed).matches("[0-9A-F]{32}"); }

    static String grouped(String key) { return key.replaceAll("(.{4})(?!$)", "$1-"); }

    private static Cipher cipher(int mode, String recovery, byte[] iv) throws Exception {
        byte[] k = MessageDigest.getInstance("SHA-256").digest(clean(recovery).getBytes("UTF-8"));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(k, "AES"), new GCMParameterSpec(128, iv));
        return c;
    }

    /** iv | AES-GCM(backup key), stored next to the backup file in Drive. */
    static String wrap(byte[] backupKey, String recovery) throws Exception {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        byte[] sealed = cipher(Cipher.ENCRYPT_MODE, recovery, iv).doFinal(backupKey);
        byte[] out = new byte[12 + sealed.length];
        System.arraycopy(iv, 0, out, 0, 12);
        System.arraycopy(sealed, 0, out, 12, sealed.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    static byte[] unwrap(String stored, String recovery) throws Exception {
        byte[] all = Base64.decode(stored, Base64.NO_WRAP);
        byte[] iv = java.util.Arrays.copyOf(all, 12);
        return cipher(Cipher.DECRYPT_MODE, recovery, iv).doFinal(all, 12, all.length - 12);
    }
}
