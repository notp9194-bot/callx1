package com.callx.app.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;
import java.security.MessageDigest;

/**
 * Opened media-key envelopes, looked up by the hash of their encrypted form. A ratchet envelope can be opened
 * only once per install (never by its sender), so this is what lets photos, voice and video be backed up.
 */
public final class KeyArchive {
    private static SharedPreferences prefs;

    private static synchronized SharedPreferences prefs(Context c) throws Exception {
        if (prefs == null) {
            c = c.getApplicationContext();
            prefs = EncryptedSharedPreferences.create(c, "media_key_archive",
                    new MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM);
        }
        return prefs;
    }

    private static String id(String wire) throws Exception {
        return Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(wire.getBytes("UTF-8")),
                Base64.NO_WRAP);
    }

    public static boolean isMediaKeyId(String messageId) {
        return messageId != null && messageId.endsWith(":mk");
    }

    /** 3: open the encrypted file early, off the main thread. */
    public static void warm(Context c) {
        try { prefs(c); } catch (Exception ignored) {}
    }

    /** 2: one write for a whole restore. Map is encrypted envelope to opened envelope. */
    public static void noteAll(Context c, java.util.Map<String, String> items) {
        if (items.isEmpty()) return;
        try {
            SharedPreferences.Editor e = prefs(c).edit();
            for (java.util.Map.Entry<String, String> i : items.entrySet()) e.putString(id(i.getKey()), i.getValue());
            e.apply();
        } catch (Exception ignored) {}
    }

    /** Stores only key envelopes: ordinary message text is ignored. */
    public static void note(Context c, String wire, String plain) {
        if (wire == null || plain == null || !plain.startsWith("{")) return;
        try {
            if (MediaE2ECrypto.parseKeyEnvelopeJson(plain) == null) return;
            String name = id(wire);
            if (prefs(c).contains(name)) return;
            prefs(c).edit().putString(name, plain).apply();
        } catch (Exception ignored) {}
    }

    public static String find(Context c, String wire) {
        if (wire == null) return null;
        try { return prefs(c).getString(id(wire), null); }
        catch (Exception e) { return null; }
    }
}
