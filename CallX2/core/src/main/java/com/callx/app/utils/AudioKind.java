package com.callx.app.utils;

import androidx.annotation.Nullable;

/**
 * v1251: voice note vs music (picked audio file) for messages of type "audio".
 * Both share one message type and one playback engine; only the bubble look differs (WhatsApp-style).
 * <ul>
 *   <li>voice note  : has a valid recorded waveform ({@code wave}), or - for old notes without one - the recorder's
 *       own file name ({@code vm_*.m4a} / {@code voice.m4a});</li>
 *   <li>music       : everything else that carries a real file name (a picked song / audio file).</li>
 * </ul>
 * Pure string checks, no allocation - safe to call on every bind and from background threads.
 */
public final class AudioKind {
    private AudioKind() {}

    public static boolean isMusic(@Nullable String type, @Nullable String wave, @Nullable String fileName) {
        if (!"audio".equals(type)) return false;
        if (VoiceWave.isValid(wave)) return false;
        if (fileName == null || fileName.isEmpty()) return false;
        return !(fileName.startsWith("vm_") || fileName.startsWith("voice."));
    }

    /** Song title for display: the file name without its extension. */
    public static String title(@Nullable String fileName) {
        if (fileName == null) return "";
        final int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
