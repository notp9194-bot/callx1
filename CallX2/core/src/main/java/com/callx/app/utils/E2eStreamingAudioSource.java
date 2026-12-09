package com.callx.app.utils;

import android.media.MediaDataSource;
import android.util.LruCache;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.util.BitSet;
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
    private volatile boolean prefetching;

    // v1257 PERF: "tee" - every decrypted chunk is also written (positionally) into a temp file; when ALL chunks have been
    // seen (user listened through / seeked around) the complete plaintext file is handed over for the media cache, so
    // no second network download of the same song is ever needed.
    private File teeFile;
    private RandomAccessFile teeRaf;
    private BitSet teeSeen;
    private Runnable teeDone;
    private boolean teeFinished;

    /** Call before {@link #init()}. {@code onComplete} runs (once, on the decoding thread) with the temp file fully written. */
    public synchronized void enableTee(@NonNull File tmp, @NonNull Runnable onComplete) {
        teeFile = tmp;
        teeDone = onComplete;
    }

    private synchronized void teeWrite(int idx, byte[] plain) {
        if (teeFile == null || teeFinished || closed) return;
        try {
            if (teeRaf == null) {
                teeRaf = new RandomAccessFile(teeFile, "rw");
                teeRaf.setLength(plainSize);
                teeSeen = new BitSet(chunkCount);
            }
            if (teeSeen.get(idx)) return;
            teeRaf.seek((long) idx * CHUNK);
            teeRaf.write(plain, 0, plain.length);
            teeSeen.set(idx);
            if (teeSeen.cardinality() == chunkCount) {
                teeFinished = true;
                teeRaf.close();
                teeRaf = null;
                final Runnable r = teeDone;
                if (r != null) r.run();
            }
        } catch (IOException e) {
            teeAbort();
        }
    }

    private void teeAbort() {
        teeFinished = true;
        try { if (teeRaf != null) teeRaf.close(); } catch (IOException ignored) { }
        teeRaf = null;
        if (teeFile != null) teeFile.delete();
    }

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

    @Override public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (closed) throw new IOException("closed");
        if (plainSize < 0) init();
        if (position < 0 || position >= plainSize) return -1;
        if (size <= 0) return 0;
        int done = 0;
        long pos = position;
        int lastIdx = -1;
        while (done < size && pos < plainSize) {
            final int idx = (int) (pos / CHUNK);
            lastIdx = idx;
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
        if (lastIdx >= 0) maybePrefetch(lastIdx);
        return done == 0 ? -1 : done;
    }

    /** v1257 PERF: when fewer than 4 decoded chunks lie ahead of the reader, fetch the next window on a background
     *  thread (network I/O runs WITHOUT holding any lock, so cached reads never wait behind it). */
    private void maybePrefetch(final int lastIdx) {
        final int ahead = lastIdx + 4;
        if (prefetching || closed || lastIdx + 1 >= chunkCount) return;
        if (ahead < chunkCount && chunks.get(ahead) != null) return;
        int next = lastIdx + 1;
        while (next < chunkCount && chunks.get(next) != null) next++;   // first missing chunk after the reader
        if (next >= chunkCount) return;
        final int from = next;
        prefetching = true;
        AppBgExecutor.execute(() -> {
            try { if (!closed) load(from); }
            catch (Exception ignored) { /* the reader retries on its own miss and reports the real error */ }
            finally { prefetching = false; }
        });
    }

    @Override public synchronized void close() {
        closed = true;
        chunks.evictAll();
        if (teeFile != null && !teeFinished) teeAbort();
    }

    /** Fetch + decrypt chunk {@code idx} and the next READ_AHEAD_CHUNKS-1 chunks in one Range request (no lock held on the network call). */
    private void load(int idx) throws IOException {
        final long start = MediaE2ECrypto.STREAM_HEADER_LEN + (long) idx * MediaE2ECrypto.FULL_FRAME_LEN;
        final int last = Math.min(chunkCount - 1, idx + READ_AHEAD_CHUNKS - 1);
        long end = MediaE2ECrypto.STREAM_HEADER_LEN + (long) (last + 1) * MediaE2ECrypto.FULL_FRAME_LEN - 1;
        end = Math.min(end, totalCipher - 1);
        final byte[] data = fetcher.fetch(start, end, new long[1]);
        if (data == null) throw new IOException("empty range");
        if (closed) throw new IOException("closed");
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
                final byte[] plain = MediaE2ECrypto.decryptChunk(key, nonce, idx, ct);
                chunks.put(idx, plain);
                if (teeFile != null) teeWrite(idx, plain);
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
            boolean ok = false;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(15_000);
                conn.setReadTimeout(30_000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("Range", "bytes=" + start + "-" + endInclusive);
                conn.setRequestProperty("Accept-Encoding", "identity");   // ranges of a gzip body would be meaningless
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
                ok = true;
                return bos.toByteArray();
            } finally {
                // v1257 PERF: a fully-read response is NOT disconnected -> the keep-alive socket (and its TLS session)
                // is reused by the next Range request instead of paying a fresh handshake every ~0.8 MB.
                if (conn != null && !ok) conn.disconnect();
            }
        }
    }
}
