package com.callx.app.utils;

import androidx.annotation.Nullable;

/**
 * v1247: compact real waveform for voice notes.
 *
 * The recorder already samples the mic level ~10x/second (ChatMediaController#ampBuf). Instead of drawing a random
 * URL-seeded shape in the bubble, the sender shrinks that history to {@link #BARS} levels, encodes each level as ONE
 * character (64-level alphabet) and ships the 28-char string in {@code Message#wave}. The receiver decodes it back
 * to bar heights. 28 chars ~ 28 bytes on the wire: no extra upload, nothing to download, nothing to decode off-thread.
 *
 * Pure functions, no Android types, safe to call on any thread.
 */
public final class VoiceWave {
    private VoiceWave() {}

    /** One char per bubble bar (MessageBubbleCanvasView.AUDIO_BAR_COUNT). decode() resamples if that ever changes. */
    public static final int BARS = 28;
    /** Prefix that tells the bubble "this seed is an encoded waveform, not a URL". */
    public static final String SEED_PREFIX = "w|";

    private static final String ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";   // 64 levels: index = level

    /** v1248: char -> level lookup (-1 = not in alphabet). decode()/isValid() run per bubble bind; this replaces a
     *  String.indexOf scan (up to 64 compares) per char with one array read. */
    private static final byte[] LEVEL = new byte[128];
    static {
        java.util.Arrays.fill(LEVEL, (byte) -1);
        for (int i = 0; i < ALPHABET.length(); i++) LEVEL[ALPHABET.charAt(i)] = (byte) i;
    }

    /**
     * Shrinks amplitude samples (0..1, any length) to BARS levels.
     *
     * @param samples  amplitude history, one value per recorder tick
     * @param count    valid samples in {@code samples}
     * @param fromFrac start of the kept range (0..1) - the trim start handle
     * @param toFrac   end of the kept range (0..1) - the trim end handle
     * @return BARS-char string, or null when there is not enough signal to be worth showing
     */
    @Nullable
    public static String encode(@Nullable float[] samples, int count, float fromFrac, float toFrac) {
        if (samples == null || count < 4) return null;
        count = Math.min(count, samples.length);
        int from = Math.max(0, Math.min(count - 1, (int) Math.floor(fromFrac * count)));
        int to = Math.max(from + 1, Math.min(count, (int) Math.ceil(toFrac * count)));
        int n = to - from;
        if (n < 2) return null;

        float[] bars = new float[BARS];
        float max = 0f, min = 1f;
        for (int b = 0; b < BARS; b++) {
            int s = from + (int) ((long) b * n / BARS);
            int e = from + (int) ((long) (b + 1) * n / BARS);
            if (e <= s) e = Math.min(to, s + 1);
            float peak = 0f;
            for (int i = s; i < e && i < count; i++) if (samples[i] > peak) peak = samples[i];   // peak keeps speech bursts visible
            bars[b] = peak;
            if (peak > max) max = peak;
            if (peak < min) min = peak;
        }
        // Flat signal (silence / constant hum): nothing meaningful to draw, let the bubble use its fallback shape.
        if (max - min < 0.04f) return null;

        StringBuilder sb = new StringBuilder(BARS);
        for (int b = 0; b < BARS; b++) {
            float v = (bars[b] - min) / (max - min);          // stretch so the loudest bar is full height
            int level = Math.round(Math.max(0f, Math.min(1f, v)) * 63f);
            sb.append(ALPHABET.charAt(level));
        }
        return sb.toString();
    }

    /** True when {@code wave} is a well-formed encoded waveform (right length, only alphabet chars). */
    public static boolean isValid(@Nullable String wave) {
        if (wave == null || wave.length() != BARS) return false;
        for (int i = 0; i < wave.length(); i++) {
            char c = wave.charAt(i);
            if (c >= 128 || LEVEL[c] < 0) return false;
        }
        return true;
    }

    /**
     * Decodes to {@code count} bar heights in 0..1 (nearest-sample resample when count != BARS).
     * Returns null for a malformed string so the caller can fall back instead of drawing garbage.
     */
    @Nullable
    public static float[] decode(@Nullable String wave, int count) {
        if (!isValid(wave) || count <= 0) return null;
        float[] out = new float[count];
        for (int i = 0; i < count; i++) {
            int src = count == BARS ? i : Math.min(BARS - 1, (int) ((long) i * BARS / count));
            out[i] = LEVEL[wave.charAt(src)] / 63f;   // isValid() above guarantees an ASCII alphabet char
        }
        return out;
    }
}
