package com.callx.app.conversation;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.view.View;

import androidx.annotation.Nullable;

import com.callx.app.models.Message;
import com.callx.app.models.ReelModel;
import com.callx.app.utils.Constants;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ValueEventListener;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Chat-side adapter for the existing Reels peek player.
 *
 * feature-chat cannot directly depend on feature-reels because feature-status
 * already depends on feature-chat. The shared reel preview therefore remains
 * the single implementation in feature-reels and is reached here through a
 * tiny runtime bridge. This keeps chat and the Reels grid on the exact same
 * popup/player/ABR implementation instead of creating a second mini-player.
 */
public final class ReelSharePeekBridge {

    private static final String CONTROLLER_CLASS =
            "com.callx.app.profile.ReelPeekPreviewController";

    // ── Chat-only size/position tweak ────────────────────────────────────
    // UX FIX: this used to reuse MessageBubbleCanvasView.REEL_CARD_WIDTH_DP
    // (165dp) directly, so the "preview" was pixel-identical to the static
    // inline bubble — too small to actually watch, it just looked like the
    // same bubble again. Now sized as a fraction of the CURRENT screen
    // (not a fixed dp), same 9:16 aspect, capped so it never dominates a
    // small device: width = 50% of screen width, height capped at 60% of
    // screen height (if 50%-width-at-9:16 would exceed that, shrink to fit
    // the height cap instead, keeping the aspect ratio). See
    // computeCardSizePx() below. The popup is, instead of the shared
    // centered position, anchored directly above the reel-share bubble via
    // the controller's anchorAboveSource flag. Both are passed through the
    // 7-arg show() overload below; every other screen keeps calling (or
    // falling back to) the plain 4-arg show(), so this only ever affects
    // the chat screen.
    private static final float WIDTH_FRACTION_OF_SCREEN  = 0.50f;
    private static final float MAX_HEIGHT_FRACTION_OF_SCREEN = 0.60f;
    // 9:16 — same aspect as the static reel-share bubble card.
    private static final float ASPECT_W = 9f;
    private static final float ASPECT_H = 16f;

    /**
     * Returns {widthPx, heightPx} for the peek player, sized relative to
     * the current screen rather than a fixed dp value (see doc above).
     */
    private static int[] computeCardSizePx(Context context) {
        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int screenWidthPx  = dm.widthPixels;
        int screenHeightPx = dm.heightPixels;

        int widthPx  = Math.round(screenWidthPx * WIDTH_FRACTION_OF_SCREEN);
        int heightPx = Math.round(widthPx * (ASPECT_H / ASPECT_W));

        int maxHeightPx = Math.round(screenHeightPx * MAX_HEIGHT_FRACTION_OF_SCREEN);
        if (heightPx > maxHeightPx) {
            heightPx = maxHeightPx;
            widthPx  = Math.round(heightPx * (ASPECT_W / ASPECT_H));
        }
        return new int[]{widthPx, heightPx};
    }

    // v1360: per-activity controller + ONE reusable callback proxy (was a new Proxy on every long press).
    private static final class Holder {
        Object controller;
        Object callback;
        volatile String reelId;
        volatile String fallbackUrl;
    }

    private static final Map<Activity, Holder> CONTROLLERS =
            Collections.synchronizedMap(new WeakHashMap<>());

    // v1360: reflection resolved once per process (was Class.forName x2 + getMethod x2 on every long press).
    private static final class Refl {
        final Class<?> controllerType, callbackType;
        final Constructor<?> ctor;
        final Method show7, show4, dismiss, preload;
        Refl(Class<?> ct, Class<?> cb, Constructor<?> ctor, Method show7, Method show4, Method dismiss, Method preload) {
            this.controllerType = ct; this.callbackType = cb; this.ctor = ctor;
            this.show7 = show7; this.show4 = show4; this.dismiss = dismiss; this.preload = preload;
        }
    }
    private static volatile Refl sRefl;

    private static Refl refl() throws Exception {
        Refl r = sRefl;
        if (r != null) return r;
        final Class<?> ct = Class.forName(CONTROLLER_CLASS);
        final Class<?> cb = Class.forName(CONTROLLER_CLASS + "$Callback");
        Method s7 = null;
        try {
            s7 = ct.getMethod("show", ReelModel.class, List.class, cb, View.class,
                    Integer.class, Integer.class, boolean.class);
        } catch (NoSuchMethodException ignored) { /* older feature-reels build: 4-arg fallback */ }
        final Method s4 = ct.getMethod("show", ReelModel.class, List.class, cb, View.class);
        Method pre = null;
        try { pre = ct.getMethod("preloadPreview", Context.class, ReelModel.class); }
        catch (NoSuchMethodException ignored) { /* older feature-reels build: no byte preload */ }
        r = new Refl(ct, cb, ct.getConstructor(Activity.class), s7, s4, ct.getMethod("dismiss"), pre);
        sRefl = r;
        return r;
    }

    // v1360: resolved reel records are cached (and prefetched on touch-down), so the long-press peek no longer
    // waits for a Firebase round-trip before the popup can open.
    private static final class CachedReel {
        final ReelModel reel; final long at;
        CachedReel(ReelModel reel, long at) { this.reel = reel; this.at = at; }
    }
    private static final long REEL_CACHE_TTL_MS = 5L * 60L * 1000L;
    private static final android.util.LruCache<String, CachedReel> REEL_CACHE = new android.util.LruCache<>(32);
    private interface ReelReady { void onReady(ReelModel reel); }
    private static final Map<String, List<ReelReady>> IN_FLIGHT = new java.util.HashMap<>();

    private ReelSharePeekBridge() {}

    /** v1360: called when a finger rests on a reel card (before the long-press fires) to warm the reel record;
     *  v1361: and, once it is known, the first bytes of its preview video. */
    static void prefetch(@Nullable Context context, @Nullable Message message, final boolean withBytes) {
        if (message == null || context == null) return;
        final String reelId = trim(message.reelId);
        if (reelId.isEmpty()) return;
        final Context app = context.getApplicationContext();
        resolveReel(message, reelId, reel -> {
            try {
                final Refl r = refl();
                if (withBytes && r.preload != null) r.preload.invoke(null, app, reel);
            } catch (Throwable ignored) { /* best effort */ }
        });
    }

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final long SHOW_TIMEOUT_MS = 3000L;        // give up on a peek whose reel record never arrives (offline)
    private static final long IN_FLIGHT_TIMEOUT_MS = 8000L;   // drop a request that never completes so later peeks refetch

    private static void resolveReel(final Message message, final String reelId, @Nullable final ReelReady cb) {
        final CachedReel c = REEL_CACHE.get(reelId);
        if (c != null && android.os.SystemClock.elapsedRealtime() - c.at < REEL_CACHE_TTL_MS) {
            if (cb != null) cb.onReady(c.reel);
            return;
        }
        synchronized (IN_FLIGHT) {
            List<ReelReady> waiters = IN_FLIGHT.get(reelId);
            if (waiters != null) { if (cb != null) waiters.add(cb); return; }
            waiters = new java.util.ArrayList<>(2);
            if (cb != null) waiters.add(cb);
            IN_FLIGHT.put(reelId, waiters);
            final List<ReelReady> mine = waiters;
            MAIN.postDelayed(() -> {
                synchronized (IN_FLIGHT) { if (IN_FLIGHT.get(reelId) == mine) IN_FLIGHT.remove(reelId); }
            }, IN_FLIGHT_TIMEOUT_MS);
        }
        FirebaseUtils.getReelsRef().child(reelId)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(DataSnapshot snapshot) {
                        ReelModel reel = snapshot.getValue(ReelModel.class);
                        if (reel == null) reel = new ReelModel();

                        // The chat payload is intentionally used as a fallback
                        // for fields that may be absent on older reel records.
                        if (trim(reel.reelId).isEmpty()) reel.reelId = reelId;
                        if (trim(reel.caption).isEmpty()) reel.caption = message.reelShareCaption;
                        if (trim(reel.ownerName).isEmpty()) reel.ownerName = message.reelShareUsername;
                        if (trim(reel.ownerPhoto).isEmpty()) reel.ownerPhoto = message.reelShareOwnerPhoto;
                        if (trim(reel.effectiveThumbUrl()).isEmpty()) reel.thumbUrl = message.reelShareThumb;

                        REEL_CACHE.put(reelId, new CachedReel(reel, android.os.SystemClock.elapsedRealtime()));
                        final List<ReelReady> waiters;
                        synchronized (IN_FLIGHT) { waiters = IN_FLIGHT.remove(reelId); }
                        if (waiters != null) for (ReelReady w : waiters) w.onReady(reel);
                    }

                    @Override
                    public void onCancelled(DatabaseError error) {
                        // The full-card tap remains available; do not show a
                        // broken/empty popup when the reel record is unavailable.
                        synchronized (IN_FLIGHT) { IN_FLIGHT.remove(reelId); }
                    }
                });
    }

    static void show(@Nullable Context context, @Nullable Message message,
                     @Nullable View sourceView) {
        if (message == null || sourceView == null) return;

        final Activity activity = findActivity(context != null ? context : sourceView.getContext());
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        final String reelId = trim(message.reelId);
        // v1444 FIX: a tap must never be a silent no-op. No reel id (e.g. a plain reel link) -> open the share URL
        // directly, exactly like the old card tap (deep link, no network call of our own).
        if (reelId.isEmpty()) { openFullReel(activity, "", message.reelShareUrl); return; }

        // v1361: a late reply (offline -> back online) must not pop a peek the user long forgot about.
        // v1444: ...but if the record never arrives in time (offline / read denied) fall back to opening the reel.
        final java.util.concurrent.atomic.AtomicBoolean live = new java.util.concurrent.atomic.AtomicBoolean(true);
        MAIN.postDelayed(() -> {
            if (live.getAndSet(false)) openFullReel(activity, reelId, message.reelShareUrl);
        }, SHOW_TIMEOUT_MS);
        resolveReel(message, reelId, reel -> {
            if (!live.getAndSet(false)) return;
            activity.runOnUiThread(() -> invokeController(activity, reel, message, sourceView));
        });
        prefetch(activity, message, true);   // no-op fetch when cached; just makes sure the first bytes are warming
    }

    private static void invokeController(Activity activity, ReelModel reel,
                                         Message message, View sourceView) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        try {
            final Refl r = refl();
            Holder h = CONTROLLERS.get(activity);
            if (h == null) {
                final Holder nh = new Holder();
                nh.controller = r.ctor.newInstance(activity);
                nh.callback = Proxy.newProxyInstance(
                        r.callbackType.getClassLoader(),
                        new Class<?>[]{r.callbackType},
                        (proxy, method, args) -> {
                            final String name = method.getName();
                            if ("onWatchFull".equals(name)) {
                                openFullReel(activity, nh.reelId, nh.fallbackUrl);
                            } else if ("hashCode".equals(name)) {
                                return System.identityHashCode(proxy);
                            } else if ("equals".equals(name)) {
                                return proxy == args[0];
                            } else if ("toString".equals(name)) {
                                return "ReelPeekCallback";
                            }
                            return null;
                        });
                CONTROLLERS.put(activity, nh);
                h = nh;
            }
            h.reelId = message.reelId;
            h.fallbackUrl = message.reelShareUrl;

            // Card sized relative to the screen, anchored above the bubble (7-arg overload);
            // falls back to the plain centered 4-arg show() on an older feature-reels build.
            if (r.show7 != null) {
                final int[] sizePx = computeCardSizePx(sourceView.getContext());
                r.show7.invoke(h.controller, reel, null, h.callback, sourceView,
                        sizePx[0], sizePx[1], true);
            } else {
                r.show4.invoke(h.controller, reel, null, h.callback, sourceView);
            }
        } catch (Throwable t) {
            // v1444 FIX: peek controller missing / renamed by R8 / reflection mismatch -> this used to swallow the tap
            // silently ("reel card pe click karne par kuch nahi hota"). Open the full reel instead.
            openFullReel(activity, message.reelId, message.reelShareUrl);
        }
    }

    /**
     * BUG FIX: dismisses this activity's reel-peek popup (if any) and releases its ExoPlayer — call from the
     * hosting chat screen's onPause()/onStop()/onDestroy(). A PopupWindow is NOT auto-dismissed by the Android
     * lifecycle, so without this the ExoPlayer keeps playing audio invisibly after the chat is left.
     */
    public static void dismiss(@Nullable Activity activity) {
        if (activity == null) return;
        final Holder h = CONTROLLERS.remove(activity);
        if (h == null || h.controller == null) return;
        try {
            refl().dismiss.invoke(h.controller);
        } catch (Throwable ignored) {
            // Best-effort — an older/mismatched feature-reels build on the
            // classpath should never crash the chat screen's onPause().
        }
    }

    private static void openFullReel(Activity activity, String reelId, String fallbackUrl) {
        String id = trim(reelId);
        String target = !id.isEmpty()
                ? Constants.DEEP_LINK_BASE_URL + "/reel/" + id
                : trim(fallbackUrl);
        if (target.isEmpty()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
            intent.setPackage(activity.getPackageName());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);   // v1362: identical to the card-tap deep link that is known to work
            activity.startActivity(intent);
        } catch (Exception ignored) {}
    }

    @Nullable
    private static Activity findActivity(@Nullable Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) return (Activity) current;
            Context base = ((ContextWrapper) current).getBaseContext();
            if (base == current) break;
            current = base;
        }
        return current instanceof Activity ? (Activity) current : null;
    }

    private static String trim(@Nullable String value) {
        return value == null ? "" : value.trim();
    }
}