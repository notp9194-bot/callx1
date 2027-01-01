package com.callx.app.utils;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.dao.LinkPreviewCacheDao;
import com.callx.app.db.entity.LinkPreviewCacheEntity;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LinkPreviewFetcher — URL detect karo, OG tags fetch karo, cache karo.
 *
 * Special handling:
 *   • YouTube / youtu.be  → oEmbed API (no key needed, reliable title + thumbnail)
 *   • All other URLs      → raw HTML OG tag parse
 *
 * Usage:
 *   String url = LinkPreviewFetcher.extractFirstUrl(text);
 *   if (url != null) {
 *       LinkPreviewFetcher.fetch(url, result -> { /* bind to views *\/ });
 *   }
 */
public class LinkPreviewFetcher {

    public static final class Result {
        public final String url;
        public final String title;
        public final String domain;
        public final String imageUrl;
        public final String description;

        public Result(String url, String title, String domain,
                      String imageUrl, String description) {
            this.url         = url;
            this.title       = title;
            this.domain      = domain;
            this.imageUrl    = imageUrl;
            this.description = description;
        }
    }

    public interface Callback {
        void onResult(Result result);
        void onError(String url);
    }

    // ── URL detection ─────────────────────────────────────────────────────
    private static final Pattern URL_PATTERN = Pattern.compile(
            "https?://[\\w\\-._~:/?#\\[\\]@!$&'()*+,;=%]+",
            Pattern.CASE_INSENSITIVE);

    // YouTube video ID patterns
    private static final Pattern YT_LONG  = Pattern.compile(
            "(?:youtube\\.com/watch\\?.*v=)([\\w\\-]{11})", Pattern.CASE_INSENSITIVE);
    private static final Pattern YT_SHORT = Pattern.compile(
            "(?:youtu\\.be/)([\\w\\-]{11})", Pattern.CASE_INSENSITIVE);

    private static final Pattern YT_PATH  = Pattern.compile(
            "(?:youtube\\.com/(?:shorts|live|embed)/)([\\w\\-]{11})", Pattern.CASE_INSENSITIVE);

    // Short TTL: long enough to stop refetch-on-every-bind, short enough to recover after offline.
    private static final long FAIL_TTL_MS = 2L * 60 * 1000;
    @SuppressWarnings("serial")
    private static final Map<String, Long> failed = new LinkedHashMap<String, Long>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
            return size() > 100;
        }
    };

    private static final int MAX_CACHE      = 200;
    private static final int TIMEOUT_MS     = 10000;  // 10s — Instagram/WhatsApp slow
    private static final int MAX_HTML_BYTES = 131072; // 128 KB — OG tags sometimes deep

    private static final ExecutorService executor    = Executors.newFixedThreadPool(3);
    // Disk reads/writes never queue behind slow (10s timeout) network fetches.
    private static final ExecutorService diskExecutor = Executors.newSingleThreadExecutor();
    private static final java.util.Set<String> warming = new java.util.HashSet<>(); // main thread only
    private static final Handler         mainHandler = new Handler(Looper.getMainLooper());

    // ── PERF FIX (disk-persisted cache) ─────────────────────────────────────
    // The in-memory `cache` map below is the only thing that ever backed
    // this fetcher — an LRU capped at 200 entries, living purely in process
    // memory. Every single one of those entries was gone the instant the
    // app process died, so reopening the app (or just returning to it after
    // Android killed it in the background — extremely common) meant the
    // very same link, in the very same chat, paid a full network round-trip
    // (OG scrape or YouTube oEmbed call) all over again, even though the
    // linked page's title/image/description almost never actually changes
    // that fast. `diskDao` mirrors the same Result data into Room so a cold
    // app open can paint a previously-seen preview instantly from disk
    // instead of waiting on the network — call init() once (e.g. from
    // ChatActivity/GroupChatActivity onCreate) to wire it up; every method
    // below degrades to memory-only behavior (today's behavior) if init()
    // was never called, so this is purely additive.
    private static volatile LinkPreviewCacheDao diskDao;

    // A page's OG tags CAN change (title edits, a new thumbnail) even though
    // this isn't a live subscription, so unlike the in-memory cache this
    // disk copy needs a TTL rather than living forever — 7 days matches the
    // "this rarely changes but isn't permanent" tier used elsewhere in this
    // codebase (compare ReelThumbCacheManager's 14 days / TrendingAudioCacheManager's 3).
    private static final long DISK_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;

    /** Call once (safe to call repeatedly) — e.g. from ChatActivity/GroupChatActivity
     *  onCreate — to enable the disk-persisted cache described above. */
    public static void init(Context context) {
        if (diskDao != null || context == null) return;
        Context appCtx = context.getApplicationContext();
        diskDao = AppDatabase.getInstance(appCtx).linkPreviewCacheDao();
        // Fire-and-forget prune of stale rows — cheap single DELETE, doesn't
        // need to block anything init() is called from.
        diskExecutor.execute(() -> {
            try {
                diskDao.pruneOlderThan(System.currentTimeMillis() - DISK_MAX_AGE_MS);
            } catch (Exception ignored) {
                // Non-critical housekeeping — worst case a few stale rows linger.
            }
        });
    }

    @SuppressWarnings("serial")
    private static final Map<String, Result> cache =
            new LinkedHashMap<String, Result>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Result> e) {
                    return size() > MAX_CACHE;
                }
            };

    // FIX #4: In-flight deduplication — same URL pe concurrent multiple fetches prevent karo.
    // Without this, if 3 messages share the same URL and are bound in quick succession,
    // 3 identical HTTP requests fire in parallel. Now: first fetch goes out, subsequent
    // callers queue their callbacks and get notified when the first completes.
    private static final Map<String, java.util.List<Callback>> inFlight =
            new java.util.HashMap<>();

    // FIX: Scroll guard — during a fast fling/drag the adapter binds dozens of rows per
    // second; every newly-bound link-preview row used to fire a fresh fetch() immediately,
    // which meant a burst of HTTP connections opening for rows that will scroll past
    // before the response even returns. Cold (non-cached) fetches are now queued while
    // scrollGuardActive is true and flushed the moment scrolling settles. Cache hits are
    // NOT held back since they cost no network/IO — only a map lookup.
    private static volatile boolean scrollGuardActive = false;
    private static final java.util.List<Runnable> pendingFetches = new java.util.ArrayList<>();

    /** Call from the RecyclerView's onScrollStateChanged: true while DRAGGING/SETTLING,
     *  false on IDLE. Flushes any deferred cold fetches once scrolling stops. */
    public static void setScrolling(boolean scrolling) {
        boolean wasScrolling = scrollGuardActive;
        scrollGuardActive = scrolling;
        if (wasScrolling && !scrolling) flushPending();
    }

    private static void flushPending() {
        java.util.List<Runnable> toRun;
        synchronized (pendingFetches) {
            if (pendingFetches.isEmpty()) return;
            toRun = new java.util.ArrayList<>(pendingFetches);
            pendingFetches.clear();
        }
        for (Runnable r : toRun) mainHandler.post(r);
    }

    private LinkPreviewFetcher() {}

    // ── Public API ────────────────────────────────────────────────────────

    /** Returns first HTTP/HTTPS URL in text, or null. */
    public static String extractFirstUrl(String text) {
        if (text == null || text.isEmpty()) return null;
        // PERF: this runs on every keystroke of the compose box (via
        // ComposeLinkPreviewController.onTextChanged) and on every bind of a
        // sent text bubble. The overwhelming majority of both calls have no
        // "http" anywhere in them, so a plain substring scan — no regex
        // engine, no Matcher allocation — skips the expensive part entirely
        // for the common case. Case-insensitive check since the pattern is too.
        if (!containsIgnoreCaseHttp(text)) return null;
        Matcher m = URL_PATTERN.matcher(text);
        return m.find() ? m.group() : null;
    }

    private static boolean containsIgnoreCaseHttp(String text) {
        int len = text.length();
        for (int i = 0; i <= len - 4; i++) {
            char c0 = text.charAt(i);
            if (c0 != 'h' && c0 != 'H') continue;
            if ((text.charAt(i + 1) | 0x20) == 't'
                    && (text.charAt(i + 2) | 0x20) == 't'
                    && (text.charAt(i + 3) | 0x20) == 'p') {
                return true;
            }
        }
        return false;
    }

    /** Fetch preview async. Callback always fires on main thread.
     *  FIX #4: Multiple callers for the same URL share a single HTTP request. */
    public static void fetch(String url, Callback callback) {
        if (url == null || callback == null) return;
        synchronized (cache) {
            // Cache hit — deliver immediately, regardless of scroll state (no network cost)
            Result cached = cache.get(url);
            if (cached != null) {
                // NOTE: this branch runs synchronously on the caller's
                // thread, which is the UI thread for a normal bind-time
                // cache-hit peek (see MessagePagingAdapter#bindLinkPreviewResult's
                // javadoc) — so precompute must NOT be called here, only
                // from the genuine background path in executor.execute()
                // below, or we'd just move the StaticLayout build back onto
                // the UI thread we're trying to get it off of.
                mainHandler.post(() -> callback.onResult(cached));
                return;
            }
        }
        if (isFailed(url)) {
            mainHandler.post(() -> callback.onError(url));
            return;
        }
        synchronized (cache) {
            // In-flight — queue this callback; the active fetch will notify all waiters
            if (inFlight.containsKey(url)) {
                inFlight.get(url).add(callback);
                return;
            }
            // New request — register in-flight list
            java.util.List<Callback> waiters = new java.util.ArrayList<>();
            waiters.add(callback);
            inFlight.put(url, waiters);
        }
        // Disk first, even mid-scroll (no network cost). Only a real miss is scroll-guarded.
        diskExecutor.execute(() -> {
            Result disk = readFromDisk(url);
            if (disk != null) {
                deliver(url, disk);
                return;
            }
            Runnable network = () -> executor.execute(() -> {
                Result result = fetchSync(url);
                if (result != null) diskExecutor.execute(() -> writeToDisk(url, result));
                deliver(url, result);
            });
            // Cold fetch during an active scroll/fling — defer until the list settles.
            synchronized (pendingFetches) {
                if (scrollGuardActive) {
                    pendingFetches.add(network);
                    return;
                }
            }
            network.run();
        });
    }

    /** Background threads only. Caches the outcome and notifies every waiter on the main thread. */
    private static void deliver(String url, Result r) {
        // StaticLayout for the title is built here, off the UI thread.
        if (r != null) {
            com.callx.app.conversation.canvas.MessageBubbleCanvasView
                    .precomputeLinkTitleLayoutIfPossible(r.title);
        }
        final java.util.List<Callback> waiters;
        synchronized (cache) {
            if (r != null) cache.put(url, r);
            else failed.put(url, android.os.SystemClock.elapsedRealtime());
            waiters = inFlight.remove(url);
        }
        if (waiters == null) return;
        mainHandler.post(() -> {
            for (Callback cb : waiters) {
                if (r != null) cb.onResult(r);
                else           cb.onError(url);
            }
        });
    }

    /** Prefetch: disk → memory only, never network. Call on the main thread; onWarm runs there too. */
    public static void warm(String url, Callback onWarm) {
        if (url == null || diskDao == null || !warming.add(url)) return;
        diskExecutor.execute(() -> {
            Result r = readFromDisk(url);
            if (r != null) {
                synchronized (cache) { cache.put(url, r); }
                com.callx.app.conversation.canvas.MessageBubbleCanvasView
                        .precomputeLinkTitleLayoutIfPossible(r.title);
            }
            mainHandler.post(() -> {
                warming.remove(url);
                if (r != null) onWarm.onResult(r);
            });
        });
    }

    public static void invalidate(String url) {
        synchronized (cache) { cache.remove(url); failed.remove(url); }
        // Keep the disk copy consistent with the in-memory one — otherwise
        // a future cold app open would resurrect the stale row via
        // readFromDisk() even though the caller just explicitly invalidated it.
        if (diskDao != null && url != null) {
            final String u = url;
            diskExecutor.execute(() -> {
                try {
                    diskDao.deleteByUrl(u);
                } catch (Exception ignored) { /* best-effort */ }
            });
        }
    }

    /**
     * FIX (chat-list flicker on every send/receive once a link message
     * exists): synchronous, cache-only lookup — no network, no executor
     * hop, no mainHandler.post(). fetch() always delivers its callback a
     * frame later (via mainHandler.post()) even on a cache hit, which is
     * fine for a first-time bind but meant every REBIND of an
     * already-resolved link-preview row had to briefly clear/collapse the
     * card before that posted callback landed. Row-bind code should call
     * this first and only fall back to fetch() when it returns null.
     * Returns null if url is null or nothing is cached for it yet.
     */
    public static Result peek(String url) {
        if (url == null) return null;
        synchronized (cache) {
            return cache.get(url);
        }
    }

    // ── Internal ──────────────────────────────────────────────────────────

    /** Runs on `diskExecutor` — never call from the main thread.
     *  Returns null on a miss, a stale row, or if init() was never called. */
    private static Result readFromDisk(String url) {
        if (diskDao == null) return null;
        try {
            LinkPreviewCacheEntity e = diskDao.getByUrl(url);
            if (e == null) return null;
            if (System.currentTimeMillis() - e.cachedAt > DISK_MAX_AGE_MS) return null; // stale — refetch
            return new Result(url, e.title, e.domain, e.imageUrl, e.description);
        } catch (Exception ex) {
            return null; // corrupt row / DB error — fall through to network like a normal miss
        }
    }

    /** Runs on `diskExecutor` — never call from the main thread. */
    private static void writeToDisk(String url, Result result) {
        if (diskDao == null) return;
        try {
            LinkPreviewCacheEntity e = new LinkPreviewCacheEntity();
            e.url         = url;
            e.title       = result.title;
            e.domain      = result.domain;
            e.imageUrl    = result.imageUrl;
            e.description = result.description;
            e.cachedAt    = System.currentTimeMillis();
            diskDao.insert(e);
        } catch (Exception ignored) {
            // Non-critical — worst case this URL just misses the disk cache next cold start.
        }
    }

    private static Result fetchSync(String rawUrl) {
        // YouTube? Use oEmbed — much more reliable than OG parsing
        String ytId = extractYouTubeId(rawUrl);
        if (ytId != null) return fetchYouTubeOEmbed(rawUrl, ytId);
        return fetchGenericOG(rawUrl);
    }

    // ── YouTube oEmbed ────────────────────────────────────────────────────

    public static boolean isYouTube(String url) {
        return url != null && extractYouTubeId(url) != null;
    }

    /** Thumbnail URL from the video ID alone (no metadata round-trip), or null. */
    public static String youTubeThumbUrl(String url) {
        String id = url != null ? extractYouTubeId(url) : null;
        return id != null ? "https://img.youtube.com/vi/" + id + "/hqdefault.jpg" : null;
    }

    /** True if this URL failed recently — don't show a skeleton or hit the network again yet. */
    public static boolean isFailed(String url) {
        synchronized (cache) {
            Long at = failed.get(url);
            if (at == null) return false;
            if (android.os.SystemClock.elapsedRealtime() - at < FAIL_TTL_MS) return true;
            failed.remove(url);
            return false;
        }
    }

    private static String extractYouTubeId(String url) {
        Matcher m = YT_SHORT.matcher(url);
        if (m.find()) return m.group(1);
        m = YT_PATH.matcher(url);
        if (m.find()) return m.group(1);
        m = YT_LONG.matcher(url);
        if (m.find()) return m.group(1);
        return null;
    }

    /**
     * YouTube oEmbed JSON endpoint — free, no API key, always works.
     * Returns: title, author_name, thumbnail_url
     * Doc: https://oembed.com / https://www.youtube.com/oembed
     */
    private static Result fetchYouTubeOEmbed(String originalUrl, String videoId) {
        try {
            String oEmbedUrl = "https://www.youtube.com/oembed?url="
                    + java.net.URLEncoder.encode("https://www.youtube.com/watch?v=" + videoId, "UTF-8")
                    + "&format=json";
            URL url = new URL(oEmbedUrl);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; CallX/1.0)");
            conn.connect();
            if (conn.getResponseCode() != 200) return null;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            conn.disconnect();

            JSONObject json = new JSONObject(sb.toString());
            String title     = json.optString("title", null);
            String author    = json.optString("author_name", null);
            String thumbUrl  = json.optString("thumbnail_url", null);

            if (title == null || title.isEmpty()) return null;

            // Use maxresdefault thumbnail for higher resolution
            String hiResThumb = "https://img.youtube.com/vi/" + videoId + "/hqdefault.jpg";

            String description = author != null ? "by " + author : null;
            return new Result(originalUrl, title, "youtube.com", hiResThumb, description);

        } catch (Exception e) {
            return null;
        }
    }

    // ── Generic OG tag fetch ──────────────────────────────────────────────

    private static Result fetchGenericOG(String rawUrl) {
        try {
            URL url = new URL(rawUrl);
            String domain = url.getHost();
            if (domain.startsWith("www.")) domain = domain.substring(4);

            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
            conn.setRequestProperty("Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            conn.setRequestProperty("Accept-Encoding", "identity"); // no gzip — easier to parse
            conn.setInstanceFollowRedirects(true);
            conn.connect();

            int code = conn.getResponseCode();
            if (code < 200 || code >= 400) return null;

            String contentType = conn.getContentType();
            if (contentType == null || !contentType.contains("text/html")) return null;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                char[] buf = new char[4096];
                int total = 0, n;
                boolean headSeen = false;
                while (total < MAX_HTML_BYTES && (n = reader.read(buf)) != -1) {
                    sb.append(buf, 0, n);
                    total += n;
                    if (!headSeen) {
                        // overlap of 7 chars catches a tag split across two reads
                        for (int i = Math.max(0, sb.length() - n - 7); i <= sb.length() - 7; i++) {
                            if (sb.charAt(i) != '<' || sb.charAt(i + 1) != '/') continue;
                            if (!"head>".equalsIgnoreCase(sb.substring(i + 2, i + 7))) continue;
                            headSeen = true;
                            break;
                        }
                        // OG tags outside <head> → keep reading to the cap.
                        if (headSeen && sb.indexOf("og:title") >= 0 && sb.indexOf("og:image") >= 0) break;
                    }
                }
            }
            conn.disconnect();

            String html        = sb.toString();
            String title       = extractMeta(html, "og:title");
            String image       = extractMeta(html, "og:image");
            String description = extractMeta(html, "og:description");

            // Fallback: twitter:image if og:image missing
            if (image == null || image.isEmpty()) {
                image = extractMeta(html, "twitter:image");
            }
            // Fallback: twitter:title
            if (title == null || title.isEmpty()) {
                title = extractMeta(html, "twitter:title");
            }
            if (title == null) title = extractTitle(html);
            if (title == null || title.isEmpty()) return null;

            // Handle relative image URLs
            if (image != null && !image.isEmpty() && image.startsWith("/")) {
                String scheme = url.getProtocol();
                String host   = url.getHost();
                image = scheme + "://" + host + image;
            }

            return new Result(rawUrl, title.trim(), domain, image, description);

        } catch (Exception e) {
            return null;
        }
    }

    // ── HTML parsing helpers ──────────────────────────────────────────────

    // PERF: compiled once per meta property (a handful of og:/twitter: keys) instead of
    // two Pattern.compile() calls on every extractMeta() call.
    private static final java.util.concurrent.ConcurrentHashMap<String, Pattern[]> META_PATTERNS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Pattern TITLE_PATTERN = Pattern.compile("<title[^>]*>([^<]+)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static Pattern[] metaPatterns(String property) {
        Pattern[] ps = META_PATTERNS.get(property);
        if (ps == null) {
            ps = new Pattern[] {
                    Pattern.compile(
                            "<meta[^>]+property=[\"']" + Pattern.quote(property)
                            + "[\"'][^>]+content=[\"']([^\"']*)[\"']",
                            Pattern.CASE_INSENSITIVE | Pattern.DOTALL),
                    Pattern.compile(
                            "<meta[^>]+content=[\"']([^\"']*)[\"'][^>]+property=[\"']"
                            + Pattern.quote(property) + "[\"']",
                            Pattern.CASE_INSENSITIVE | Pattern.DOTALL)
            };
            META_PATTERNS.put(property, ps);
        }
        return ps;
    }

    private static String extractMeta(String html, String property) {
        final Pattern[] ps = metaPatterns(property);
        Matcher m = ps[0].matcher(html);
        if (m.find()) return htmlDecode(m.group(1));

        m = ps[1].matcher(html);
        if (m.find()) return htmlDecode(m.group(1));
        return null;
    }

    private static String extractTitle(String html) {
        Matcher m = TITLE_PATTERN.matcher(html);
        return m.find() ? htmlDecode(m.group(1)) : null;
    }

    private static String htmlDecode(String s) {
        if (s == null) return null;
        return s.replace("&amp;", "&")
                .replace("&lt;",  "<")
                .replace("&gt;",  ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ");
    }
}
