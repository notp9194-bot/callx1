package com.callx.app.utils;

import android.media.MediaDataSource;
import android.util.LruCache;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.GeneralSecurityException;

/**
 * v1255 PERF: plays an E2E-encrypted song WHILE it downloads.
 *
 * Before: a tapped song was downloaded + decrypted completely (several MB) before MediaPlayer even started.
 * Now: MediaPlayer pulls decrypted bytes through {@link #readAt}; only the 64 KB GCM chunks it actually needs
 * (plus a small read-ahead window) are fetched with HTTP Range requests and decrypted on demand, so playback starts
 * after ~the first 700 KB and seeking jumps straight to the wanted chunk.
 *
 * Wire format is MediaE2ECrypto's: [magic+nonce] then chunks [len][ct+tag] (all full 64 KB plaintext except the
 * last), then [END sentinel + tag]. Every chunk is independently GCM-authenticated with its index in IV+AAD, so a
 * tampered / reordered chunk still fails. (The whole-file SHA-256 + END-marker check is skipped here, exactly like
 * the existing audio path, which never passed a digest either; the complete verified copy is cached afterwards.)
 *
 * {@link #init()} MUST be called off the main thread first: it throws IOException when the server does not honour
 * Range requests / the blob is not an encrypted stream, so the caller can fall back to the classic full download.
 */
@RequiresApi(23)
public final class E2eStreamingAudioSource extends MediaDataSource {

    /** Chunks fetched per HTTP request (~0.78 MB). */
    static final int READ_AHEAD_CHUNKS = 12;
    /** v1257 PERF: the very first request only needs the header + a few chunks (~0.26 MB) -> sound starts sooner;
     *  later cache misses still fetch READ_AHEAD_CHUNKS at once. */
    static final int INITIAL_CHUNKS = 4;
    private static final int CHUNK = MediaE2ECrypto.CHUNK_SIZE;

    /** Small seam so the logic can be unit-tested without a network. */
    public interface RangeFetcher {
        /** Fetches bytes [start, endInclusive]. {@code totalOut[0]} receives the full resource size. */
        byte[] fetch(long start, long endInclusive, long[] totalOut) throws IOException;
    }

    private final byte[] key;
    private final RangeFetcher fetcher;
    private final LruCache<Integer, byte[]> chunks = new LruCache<>(40);   // 40 x 64 KB = 2.5 MB
    private byte[] nonce;
    private long totalCipher = -1;
    private long plainSize = -1;
    private int chunkCount = 0;
    private volatile boolean closed;

    public E2eStreamingAudioSource(@NonNull final String url, @NonNull byte[] key) {
        this(new HttpRangeFetcher(url), key);
    }

    public E2eStreamingAudioSource(@NonNull RangeFetcher fetcher, @NonNull byte[] key) {
        this.fetcher = fetcher;
        this.key = key;
    }

    /** First request: header + the first chunks. Throws if streaming is not possible. */
    public synchronized void init() throws IOException {
        if (plainSize >= 0) return;
        final long[] total = {-1};
        final long want = MediaE2ECrypto.STREAM_HEADER_LEN + (long) INITIAL_CHUNKS * MediaE2ECrypto.FULL_FRAME_LEN;
        final byte[] head = fetcher.fetch(0, want - 1, total);
        if (head == null || head.length < MediaE2ECrypto.STREAM_HEADER_LEN || !MediaE2ECrypto.hasMagic(head)) {
            throw new IOException("not an encrypted-media stream");
        }
        if (total[0] <= 0) throw new IOException("unknown resource size (no Range support)");
        totalCipher = total[0];
        nonce = MediaE2ECrypto.nonceOf(head);
        final long dataBytes = totalCipher - MediaE2ECrypto.STREAM_HEADER_LEN - MediaE2ECrypto.END_MARKER_LEN;
        if (dataBytes < 0) throw new IOException("implausible size " + totalCipher);
        final long full = dataBytes / MediaE2ECrypto.FULL_FRAME_LEN;
        final long rem = dataBytes % MediaE2ECrypto.FULL_FRAME_LEN;
        if (rem != 0 && rem <= MediaE2ECrypto.FRAME_OVERHEAD) throw new IOException("implausible tail " + rem);
        plainSize = full * CHUNK + (rem == 0 ? 0 : rem - MediaE2ECrypto.FRAME_OVERHEAD);
        chunkCount = (int) (full + (rem == 0 ? 0 : 1));
        decodeFrames(head, MediaE2ECrypto.STREAM_HEADER_LEN, 0);
        if (plainSize > 0 && chunks.get(0) == null) throw new IOException("first chunk missing");
    }

    @Override public synchronized long getSize() throws IOException {
        if (plainSize < 0) init();
        return plainSize;
    }

    @Override public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (closed) throw new IOException("closed");
        if (plainSize < 0) init();
        if (position < 0 || position >= plainSize) return -1;
        if (size <= 0) return 0;
        int done = 0;
        long pos = position;
        while (done < size && pos < plainSize) {
            final int idx = (int) (pos / CHUNK);
            byte[] c = chunks.get(idx);
            if (c == null) { load(idx); c = chunks.get(idx); }
            if (c == null) throw new IOException("chunk " + idx + " unavailable");
            final int inChunk = (int) (pos - (long) idx * CHUNK);
            final int n = Math.min(size - done, c.length - inChunk);
            if (n <= 0) break;
            System.arraycopy(c, inChunk, buffer, offset + done, n);
            done += n;
            pos += n;
        }
        return done == 0 ? -1 : done;
    }

    @Override public synchronized void close() {
        closed = true;
        chunks.evictAll();
    }

    /** Fetch + decrypt chunk {@code idx} and the next READ_AHEAD_CHUNKS-1 chunks in one Range request. */
    private void load(int idx) throws IOException {
        final long start = MediaE2ECrypto.STREAM_HEADER_LEN + (long) idx * MediaE2ECrypto.FULL_FRAME_LEN;
        final int last = Math.min(chunkCount - 1, idx + READ_AHEAD_CHUNKS - 1);
        long end = MediaE2ECrypto.STREAM_HEADER_LEN + (long) (last + 1) * MediaE2ECrypto.FULL_FRAME_LEN - 1;
        end = Math.min(end, totalCipher - 1);
        final byte[] data = fetcher.fetch(start, end, new long[1]);
        if (data == null) throw new IOException("empty range");
        decodeFrames(data, 0, idx);
    }

    /** Decodes consecutive frames starting at {@code off} (first frame = chunk {@code firstIdx}); a partial tail is ignored. */
    private void decodeFrames(byte[] data, int off, int firstIdx) throws IOException {
        int idx = firstIdx;
        int p = off;
        while (p + 4 <= data.length) {
            final int len = ((data[p] & 0xFF) << 24) | ((data[p + 1] & 0xFF) << 16)
                    | ((data[p + 2] & 0xFF) << 8) | (data[p + 3] & 0xFF);
            if (len == MediaE2ECrypto.END_SENTINEL) break;
            if (len < MediaE2ECrypto.FRAME_OVERHEAD - 4 || len > CHUNK + (MediaE2ECrypto.FRAME_OVERHEAD - 4)) {
                throw new IOException("implausible chunk length " + len);
            }
            if (p + 4 + len > data.length) break;
            final byte[] ct = new byte[len];
            System.arraycopy(data, p + 4, ct, 0, len);
            try {
                chunks.put(idx, MediaE2ECrypto.decryptChunk(key, nonce, idx, ct));
            } catch (GeneralSecurityException e) {
                throw new IOException("chunk " + idx + " failed authentication", e);
            }
            idx++;
            p += 4 + len;
        }
    }

    /** HTTP Range fetcher. A server that ignores Range (200 instead of 206) is an error -> caller falls back. */
    static final class HttpRangeFetcher implements RangeFetcher {
        private final String url;
        HttpRangeFetcher(String url) { this.url = url; }

        @Override public byte[] fetch(long start, long endInclusive, long[] totalOut) throws IOException {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(30_000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("Range", "bytes=" + start + "-" + endInclusive);
                conn.connect();
                final int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException("HTTP " + code + " (Range not honoured)");
                }
                final String cr = conn.getHeaderField("Content-Range");   // "bytes a-b/total"
                if (cr != null) {
                    final int slash = cr.lastIndexOf('/');
                    if (slash > 0) {
                        try { totalOut[0] = Long.parseLong(cr.substring(slash + 1).trim()); } catch (NumberFormatException ignored) {}
                    }
                }
                final int expect = (int) Math.min(Integer.MAX_VALUE, endInclusive - start + 1);
                final ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(expect, 1024));
                final byte[] buf = new byte[65536];
                try (InputStream in = conn.getInputStream()) {
                    int n;
                    while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }
}
