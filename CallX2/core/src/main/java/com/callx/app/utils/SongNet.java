package com.callx.app.utils;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * v1498 PERF: ONE shared OkHttp client for all song Range traffic (stream init, prefetch windows, resume).
 * v1499 PERF: HEAD PREFETCH - {@link #prefetchHead} fetches the first {@link #HEAD_BYTES} of a song into memory (touch-down on a
 * not-yet-local song, or bind of the newest received songs on an unmetered network). The stream's first Range request
 * ({@code bytes=0-...}) is then answered from that memory (or joins the request that is still in flight), so the tap pays
 * no network round trip before the first sound. The head is ciphertext for E2E songs and is only ever held in RAM.
 */
public final class SongNet {

    /** First request of a stream needs <= 512 KB (plain: 2 x 256 KB; E2E: header + 4 x 64 KB frames). */
    public static final int HEAD_BYTES = 512 * 1024;
    private static final long HEAD_TTL_MS = 5 * 60_000L;
    private static final int HEAD_MAX_ENTRIES = 12;   // v1502: was 6 - bind-time warm now covers every visible un-cached song on Wi-Fi (12 x ~0.9 MB max)
    /** v1500: a head that is still in flight is joined for at most this long, then the tap sends its own request. */
    private static final long HEAD_WAIT_MS = 1_500L;
    /** v1500: last bytes of the song, prefetched next to the head once a stream was seen to read its tail while preparing. */
    public static final int TAIL_BYTES = 384 * 1024;
    private static volatile boolean sTailSeen;
    // v1502: the tail-learning flag survives the process (SharedPreferences), so the FIRST song of a new session is already tail-prefetched.
    private static final String PREFS = "song_net";
    private static final String PREF_TAIL = "tail_seen";
    private static volatile boolean sInit;
    private static volatile android.content.Context sApp;

    private static volatile OkHttpClient sClient;

    private static final class HeadEntry {
        final long at = android.os.SystemClock.elapsedRealtime();
        final CountDownLatch done = new CountDownLatch(1);
        volatile byte[] data;
        volatile long total = -1;
        volatile boolean ok;
        // v1500: tail
        final CountDownLatch tailDone = new CountDownLatch(1);
        volatile boolean tailPending;
        volatile byte[] tail;
        volatile long tailStart = -1;
    }
    private static final ConcurrentHashMap<String, HeadEntry> HEADS = new ConcurrentHashMap<>();

    private SongNet() {}

    @NonNull
    static OkHttpClient client() {
        OkHttpClient c = sClient;
        if (c != null) return c;
        synchronized (SongNet.class) {
            if (sClient == null) {
                final List<Protocol> protos = Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1);
                sClient = new OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                        .writeTimeout(15, TimeUnit.SECONDS)
                        .followRedirects(true)
                        .followSslRedirects(true)
                        .retryOnConnectionFailure(true)
                        .protocols(protos)
                        .connectionPool(new ConnectionPool(5, 5, TimeUnit.MINUTES))
                        .build();
            }
            return sClient;
        }
    }

    /**
     * A stream read the END of the song while MediaPlayer was preparing (m4a moov atom, MP3 ID3v1 / Xing ...). From now on
     * {@link #prefetchHead} also fetches the last {@link #TAIL_BYTES}, so that read is answered from memory too. In-memory per process:
     * the first such song of a session pays one round trip, every later song does not.
     */
    public static void noteTailRead() {
        if (sTailSeen) return;
        sTailSeen = true;
        android.util.Log.d("SongNet", "prepare reads the song tail -> tail prefetch on");
        final android.content.Context app = sApp;
        if (app != null) persistTail(app);
    }

    private static void persistTail(@NonNull android.content.Context app) {
        try { app.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putBoolean(PREF_TAIL, true).apply(); }
        catch (Throwable ignored) { /* best effort */ }
    }

    /** v1502: call once from a background thread (song pool) before the first prefetch / stream; cheap and idempotent afterwards. */
    public static void ensureInit(@NonNull android.content.Context ctx) {
        if (sInit) return;
        synchronized (SongNet.class) {
            if (sInit) return;
            final android.content.Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            sApp = app;
            try {
                if (app.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getBoolean(PREF_TAIL, false)) sTailSeen = true;
                else if (sTailSeen) persistTail(app);   // learned before init (a stream ran first)
            } catch (Throwable ignored) { /* keep the in-memory value */ }
            sInit = true;
        }
    }

    private static boolean isHttp(String url) {
        return url != null && (url.startsWith("https://") || url.startsWith("http://"));
    }

    /**
     * Starts (once per url per 5 min) a background fetch of the first {@link #HEAD_BYTES} of the song. Any thread, never
     * blocks, failures are ignored. Also warms DNS + TLS for the host, so even a miss still helps.
     */
    public static void prefetchHead(String url) {
        if (!isHttp(url)) return;
        final long now = android.os.SystemClock.elapsedRealtime();
        final HeadEntry old = HEADS.get(url);
        if (old != null && now - old.at < HEAD_TTL_MS) return;
        trimHeads(now);
        final HeadEntry e = new HeadEntry();
        HEADS.put(url, e);
        try {
            final Request req = new Request.Builder().url(url)
                    .header("Range", "bytes=0-" + (HEAD_BYTES - 1))
                    .header("Accept-Encoding", "identity")
                    .build();
            client().newCall(req).enqueue(new Callback() {
                @Override public void onFailure(@NonNull Call call, @NonNull IOException ex) { failHead(url, e); }
                @Override public void onResponse(@NonNull Call call, @NonNull Response response) {
                    try (Response r = response) {
                        final long[] total = {-1};
                        final byte[] d = readPartial(r, 0, HEAD_BYTES - 1, total);
                        if (d.length == 0) { failHead(url, e); return; }
                        e.data = d;
                        e.total = total[0];
                        e.ok = true;
                        e.done.countDown();
                        startTail(url, e);
                    } catch (Throwable t) {
                        failHead(url, e);
                    }
                }
            });
        } catch (Throwable t) {
            failHead(url, e);
        }
    }

    private static void failHead(String url, HeadEntry e) {
        e.ok = false;
        HEADS.remove(url, e);
        e.done.countDown();
        e.tailDone.countDown();
    }

    /** v1500: tail prefetch (only after noteTailRead() and only when the song is longer than head + tail). */
    private static void startTail(@NonNull final String url, @NonNull final HeadEntry e) {
        final long total = e.total;
        if (!sTailSeen || total <= HEAD_BYTES + TAIL_BYTES) { e.tailDone.countDown(); return; }
        final long ts = total - TAIL_BYTES;
        e.tailPending = true;
        try {
            final Request req = new Request.Builder().url(url)
                    .header("Range", "bytes=" + ts + "-" + (total - 1))
                    .header("Accept-Encoding", "identity")
                    .build();
            client().newCall(req).enqueue(new Callback() {
                @Override public void onFailure(@NonNull Call call, @NonNull IOException ex) { e.tailDone.countDown(); }
                @Override public void onResponse(@NonNull Call call, @NonNull Response response) {
                    try (Response r = response) {
                        final byte[] d = readPartial(r, ts, total - 1, new long[1]);
                        if (d.length == TAIL_BYTES) { e.tail = d; e.tailStart = ts; }
                    } catch (Throwable t) {
                        /* best effort */
                    } finally {
                        e.tailDone.countDown();
                    }
                }
            });
        } catch (Throwable t) {
            e.tailDone.countDown();
        }
    }

    /** v1500: bytes [start, endInclusive] from the prefetched tail, or null. Joins a tail fetch that is still in flight (short wait). */
    private static byte[] tailFor(@NonNull String url, long start, long endInclusive, long[] totalOut) {
        final HeadEntry e = HEADS.get(url);
        if (e == null || !e.ok || !e.tailPending) return null;
        if (e.tailDone.getCount() > 0) {
            try { if (!e.tailDone.await(HEAD_WAIT_MS, TimeUnit.MILLISECONDS)) return null; }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
        }
        final byte[] t = e.tail;
        final long ts = e.tailStart;
        if (t == null || ts < 0 || start < ts || endInclusive >= ts + t.length) return null;
        if (totalOut != null && totalOut.length > 0 && e.total > 0) totalOut[0] = e.total;
        return Arrays.copyOfRange(t, (int) (start - ts), (int) (endInclusive - ts + 1));
    }

    private static void trimHeads(long now) {
        if (HEADS.size() < HEAD_MAX_ENTRIES) return;
        String oldestKey = null;
        long oldestAt = Long.MAX_VALUE;
        for (Map.Entry<String, HeadEntry> en : HEADS.entrySet()) {
            final long at = en.getValue().at;
            if (now - at >= HEAD_TTL_MS) { HEADS.remove(en.getKey(), en.getValue()); continue; }
            if (at < oldestAt) { oldestAt = at; oldestKey = en.getKey(); }
        }
        if (HEADS.size() >= HEAD_MAX_ENTRIES && oldestKey != null) HEADS.remove(oldestKey);
    }

    /**
     * Bytes [0, endInclusive] from the prefetched head, or null (no head / failed / too short). Waits up to 4 s when the
     * prefetch is still in flight (so the tap joins it instead of sending a duplicate request).
     */
    private static byte[] headFor(@NonNull String url, long endInclusive, long[] totalOut) {
        final HeadEntry e = HEADS.get(url);
        if (e == null) return null;
        if (android.os.SystemClock.elapsedRealtime() - e.at > HEAD_TTL_MS) { HEADS.remove(url, e); return null; }
        if (e.done.getCount() > 0) {
            try { if (!e.done.await(HEAD_WAIT_MS, TimeUnit.MILLISECONDS)) return null; }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
        }
        final byte[] d = e.data;
        if (!e.ok || d == null || d.length == 0) return null;
        final long total = e.total;
        final int want = (int) Math.min(endInclusive + 1, Integer.MAX_VALUE - 8);
        if (d.length < want && !(total > 0 && d.length >= total)) return null;   // head too short for this request
        if (totalOut != null && totalOut.length > 0 && total > 0) totalOut[0] = total;
        final int n = Math.min(want, d.length);
        return n == d.length ? d : Arrays.copyOf(d, n);
    }

    /**
     * Fetches bytes [start, endInclusive]. {@code totalOut[0]} receives the full size from Content-Range.
     * 206 required: 5xx / 429 are transient IOExceptions, anything else is a {@link E2eStreamingAudioSource.FatalStreamException}.
     * A request that starts at 0 and fits into the prefetched head is answered from memory.
     */
    static byte[] fetchRange(@NonNull String url, long start, long endInclusive, long[] totalOut) throws IOException {
        if (start == 0) {
            final byte[] h = headFor(url, endInclusive, totalOut);
            if (h != null) return h;
        } else if (sTailSeen) {
            final byte[] t = tailFor(url, start, endInclusive, totalOut);   // v1500
            if (t != null) return t;
        }
        final Request req = new Request.Builder().url(url)
                .header("Range", "bytes=" + start + "-" + endInclusive)
                .header("Accept-Encoding", "identity")   // ranges of a gzip body would be meaningless
                .build();
        try (Response resp = client().newCall(req).execute()) {
            return readPartial(resp, start, endInclusive, totalOut);
        }
    }

    /** Validates a 206 response and reads its body into one exact-size array. The caller closes {@code resp}. */
    private static byte[] readPartial(@NonNull Response resp, long start, long endInclusive, long[] totalOut) throws IOException {
        final int code = resp.code();
        if (code != 206) {
            final String m = "HTTP " + code + " (Range not honoured)";
            if (code >= 500 || code == 429) throw new IOException(m);   // transient
            throw new E2eStreamingAudioSource.FatalStreamException(m);
        }
        final String cr = resp.header("Content-Range");   // "bytes a-b/total"
        if (cr != null && totalOut != null && totalOut.length > 0) {
            final int slash = cr.lastIndexOf('/');
            if (slash > 0) {
                try { totalOut[0] = Long.parseLong(cr.substring(slash + 1).trim()); } catch (NumberFormatException ignored) { }
            }
        }
        final ResponseBody body = resp.body();
        if (body == null) throw new IOException("empty body");
        final int expect = (int) Math.min(Integer.MAX_VALUE - 8, endInclusive - start + 1);
        final long clen = body.contentLength();   // -1 when unknown
        final int cap = clen > 0 ? (int) Math.min(clen, expect) : expect;
        final byte[] buf = new byte[Math.max(cap, 1)];
        int got = 0;
        try (InputStream in = body.byteStream()) {
            int n;
            while (got < buf.length && (n = in.read(buf, got, buf.length - got)) != -1) got += n;
        }
        return got == buf.length ? buf : Arrays.copyOf(buf, got);
    }
}
