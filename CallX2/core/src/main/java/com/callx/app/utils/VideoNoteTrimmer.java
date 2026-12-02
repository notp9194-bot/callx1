package com.callx.app.utils;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;

import androidx.annotation.NonNull;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Lossless (no re-encode) trim of a LOCAL mp4 file. Pure demux/mux, so a
 * 60s 480p note trims in ~100-200ms and costs no encoder/decoder at all.
 *
 * - Works straight on the file path (the old ChatVideoTrimActivity copied
 *   the whole source to a temp file first — skipped here).
 * - Single interleaved pass over all tracks (no per-track re-seek).
 * - Keeps the container rotation via setOrientationHint (the old mux trim
 *   dropped it, which turns a portrait CameraX clip sideways).
 * - Starts at the previous keyframe so the clip never opens on a broken
 *   (non-key) frame; start can therefore be up to one GOP early.
 * - Full range requested -> returns the source file untouched (no work).
 *
 * Call from a background thread.
 */
public final class VideoNoteTrimmer {

    private VideoNoteTrimmer() {}

    @NonNull
    public static File trim(@NonNull Context ctx, @NonNull File src,
                            long startMs, long endMs, long totalMs) throws IOException {
        if (startMs <= 150 && endMs >= totalMs - 150) return src;

        final long startUs = Math.max(0, startMs) * 1000L;
        final long endUs = Math.max(startMs + 1, endMs) * 1000L;

        int rotation = 0;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(src.getAbsolutePath());
            String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (r != null) rotation = Integer.parseInt(r.trim());
        } catch (Exception ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }

        File dir = new File(ctx.getCacheDir(), "videonote");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File out = new File(dir, "vn_trim_" + System.nanoTime() + ".mp4");

        MediaExtractor ex = new MediaExtractor();
        MediaMuxer mux = null;
        boolean muxStarted = false;
        try {
            ex.setDataSource(src.getAbsolutePath());
            final int n = ex.getTrackCount();
            final int[] map = new int[n];
            java.util.Arrays.fill(map, -1);
            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation != 0) mux.setOrientationHint(rotation);
            int maxIn = 256 * 1024;
            for (int i = 0; i < n; i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && (mime.startsWith("video/") || mime.startsWith("audio/"))) {
                    map[i] = mux.addTrack(f);
                    ex.selectTrack(i);
                    if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxIn = Math.max(maxIn, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
                    }
                }
            }
            mux.start();
            muxStarted = true;

            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            final ByteBuffer buf = ByteBuffer.allocateDirect(Math.min(maxIn, 4 * 1024 * 1024));
            final android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
            long baseUs = -1;
            while (true) {
                int ti = ex.getSampleTrackIndex();
                if (ti < 0) break;
                long t = ex.getSampleTime();
                if (t < 0 || t > endUs) break;
                buf.clear();
                int size = ex.readSampleData(buf, 0);
                if (size < 0) break;
                if (baseUs < 0) baseUs = t;
                if (map[ti] >= 0) {
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = Math.max(0, t - baseUs);
                    info.flags = ex.getSampleFlags();
                    mux.writeSampleData(map[ti], buf, info);
                }
                ex.advance();
            }
        } catch (RuntimeException e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new IOException("trim failed", e);
        } finally {
            try { ex.release(); } catch (Exception ignored) {}
            if (mux != null) {
                try { if (muxStarted) mux.stop(); } catch (Exception ignored) {}
                try { mux.release(); } catch (Exception ignored) {}
            }
        }
        return out;
    }
}
