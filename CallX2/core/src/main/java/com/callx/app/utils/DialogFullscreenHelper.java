package com.callx.app.utils;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.RequestOptions;
import com.callx.app.core.R;
import com.github.chrisbanes.photoview.PhotoView;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ValueEventListener;

/**
 * DIALOG FULLSCREEN HELPER — common "avatar zoom" full-screen dialog
 * ──────────────────────────────────────────────────────────────────────
 * Yeh exactly wahi 7 jagah repeat ho rahe showAvatarZoom() ko consolidate
 * karta hai:
 *   - UserProfileActivity, ProfileActivity, CallsFragment, ChatsFragment,
 *     ReelUserProfileSheet, UserReelsActivity, ChatListAdapter.
 *
 * Build karta hai: fullscreen Dialog + dim background FrameLayout +
 * pinch-zoom PhotoView (Glide se load) + top-right close button +
 * (optional) bottom-center name label.
 *
 * TELEGRAM-STYLE DOCK ANIMATION (reused from MediaViewerActivity's
 * MEDIA_VIEWER_TELEGRAM_CLOSE feature — same MediaSwipeReplyCloseHelper +
 * MediaViewerSourceRect machinery, no gesture/animation code duplicated):
 *   - OPEN: agar caller ek `sourceView` (jis avatar ImageView par tap hua
 *     tha) pass karta hai, photo us view ke exact on-screen rect se
 *     shuru hoke ek CIRCLE ke roop me hi expand hoti hai — chhoti avatar
 *     circle se ek bade, screen-center pe fixed-size circle tak (kabhi
 *     square me "un-round" nahi hoti) — WhatsApp/Instagram profile-photo
 *     viewer jaisa exact feel.
 *   - CLOSE: close button / back-press / outside-tap / swipe (up ya down,
 *     dono) — sab isi ek `closeToSource()` path se hote hain, jo photo ko
 *     wapas usi avatar ke gol (circular) rect ki taraf shrink karta hai
 *     taaki band hote hi wahi "chipak" jaye jaha se woh khuli thi.
 *   - `sourceView` na diya jaye (ya abhi layout na hua ho) to purana
 *     plain instant show/dismiss hi chalta hai — safe no-op fallback,
 *     kabhi crash nahi karta (jaise ReelCommentsAdapter ka comment-image
 *     tap, jo sirf Context overload use karta hai).
 *
 * Drawable resource ids har module ka apna R class use karta hai
 * (app / feature-chat / feature-reels / feature-calls sab alag R hain),
 * isliye yeh caller se liye jaate hain — hardcode nahi kiye.
 */
public final class DialogFullscreenHelper {

    private DialogFullscreenHelper() {
        // no instances
    }

    /** Dim scrim's resting alpha (0-255) — matches the old fixed 0xEE background. */
    private static final int SCRIM_ALPHA = 0xFF;
    private static final long DOCK_ANIM_BASE_MS = 300L;
    private static final long DOCK_ANIM_MIN_MS = 170L;
    private static final Interpolator DOCK_EASE = new PathInterpolator(0.2f, 0f, 0f, 1f);
    /**
     * WHATSAPP/INSTAGRAM-STYLE FULLSCREEN CIRCLE: the resting (fully open)
     * avatar photo diameter, as a fraction of the screen's shorter side.
     * Unlike the old behaviour (un-round to a full-bleed square), the photo
     * now stops growing at this fixed circular size and stays a circle for
     * the whole time it's open — matching WhatsApp/Instagram's profile
     * photo viewer, not the chat-media viewer's square dock.
     */
    private static final float AVATAR_FULLSCREEN_CIRCLE_RATIO = 0.65f;
    /** Landscape: smaller, so the circle clears the top pill and the bottom bar. */
    private static final float AVATAR_LANDSCAPE_CIRCLE_RATIO = 0.55f;
    /** Dark surface of the name pill, close button and action bar. */
    private static final int CHROME_COLOR = 0xFF17171C;

    /**
     * Re-entry guard: the avatar-zoom dialog that is currently on screen (all callers share
     * this helper). A second tap while it is open/closing returns the same dialog instead of
     * stacking another fullscreen window on top.
     */
    private static java.lang.ref.WeakReference<Dialog> sActiveAvatarZoom;

    /**
     * Where the dock-back animation should land. Re-measured from the live source view at
     * CLOSE time (the open-time rect goes stale if the header collapsed, the list scrolled or
     * the layout changed while the dialog was up); falls back to the open-time rect when the
     * view is gone / detached / not laid out.
     */
    private static Rect liveTarget(java.lang.ref.WeakReference<View> ref, Rect fallback) {
        View v = ref != null ? ref.get() : null;
        if (v != null && v.isAttachedToWindow()) {
            Rect r = MediaViewerSourceRect.ofView(v);
            if (r != null) return r;
        }
        return fallback;
    }

    private static android.app.Activity unwrapActivity(Context ctx) {
        while (ctx instanceof android.content.ContextWrapper) {
            if (ctx instanceof android.app.Activity) return (android.app.Activity) ctx;
            ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }

    /** Resting (fully open) circle radius in px — shared by idle-state config and the open animation's end target. */
    private static float avatarRestingRadiusPx(Context ctx) {
        android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        float ratio = dm.widthPixels > dm.heightPixels
            ? AVATAR_LANDSCAPE_CIRCLE_RATIO : AVATAR_FULLSCREEN_CIRCLE_RATIO;
        return Math.min(dm.widthPixels, dm.heightPixels) * ratio / 2f;
    }

    // ── Public entry points (backward compatible — no sourceView) ──────────

    /** Avatar zoom dialog — bina name label ke, bina dock animation ke (no source view). */
    public static Dialog showAvatarZoom(Context ctx, String photoUrl,
                                         int icPersonRes, int icCloseRes) {
        return showAvatarZoom(ctx, null, photoUrl, null, icPersonRes, icCloseRes);
    }

    /** Avatar zoom dialog — optional name label ke saath, bina dock animation ke (no source view). */
    public static Dialog showAvatarZoom(Context ctx, String photoUrl, String name,
                                         int icPersonRes, int icCloseRes) {
        return showAvatarZoom(ctx, null, photoUrl, name, icPersonRes, icCloseRes);
    }

    // ── New entry points — WITH sourceView (Telegram-style dock animation) ─

    /** Avatar zoom dialog — Telegram/Instagram-style circular dock animation, bina name label ke. */
    public static Dialog showAvatarZoom(Context ctx, View sourceView, String photoUrl,
                                         int icPersonRes, int icCloseRes) {
        return showAvatarZoom(ctx, sourceView, photoUrl, null, icPersonRes, icCloseRes);
    }

    /**
     * Avatar zoom dialog — Telegram/Instagram-style circular dock animation +
     * optional name label ke saath.
     *
     * @param sourceView the tapped avatar View (nullable) — its current
     *                    on-screen rect drives the open/close dock animation.
     */
    public static Dialog showAvatarZoom(Context ctx, View sourceView, String photoUrl, String name,
                                         int icPersonRes, int icCloseRes) {
        return showAvatarZoom(ctx, sourceView, photoUrl, name, icPersonRes, icCloseRes, null);
    }

    /**
     * Optional config for the Follow / Share-profile row shown under the
     * avatar. Passing null (any of the overloads above) keeps the dialog
     * exactly as it was for the other 6 existing call sites — this row is
     * opt-in per caller, not a global change to the shared avatar-zoom
     * dialog.
     *
     * Follow behavior/style here intentionally mirrors
     * FollowConnectionsActivity's per-row action button (same pill shape,
     * same Follow / Following states, same reel-follow Firebase writes) so
     * the two feel like one reused component even though this one lives in
     * :core and that one in :feature-reels.
     */
    public static final class ProfileActionsConfig {
        public final String targetUid;
        public final String myUid;
        public final int brandColorArgb;
        public final Runnable onShareProfile;

        public ProfileActionsConfig(String targetUid, String myUid, int brandColorArgb, Runnable onShareProfile) {
            this.targetUid = targetUid;
            this.myUid = myUid;
            this.brandColorArgb = brandColorArgb;
            this.onShareProfile = onShareProfile;
        }
    }

    /**
     * Avatar zoom dialog — same as the 6-arg overload above, plus an
     * optional Follow + Share-profile row docked under the avatar
     * (Instagram profile-photo-viewer style). Only pass a non-null
     * {@code profileActions} where that row should actually appear.
     */
    public static Dialog showAvatarZoom(Context ctx, View sourceView, String photoUrl, String name,
                                         int icPersonRes, int icCloseRes, ProfileActionsConfig profileActions) {
        return show(ctx, sourceView, photoUrl, name, false, icPersonRes, icCloseRes, profileActions);
    }

    /**
     * For callers that already hold the contact's presence in memory. {@code online} only
     * shows the "Online" line in the name pill; this dialog never reads presence itself.
     */
    public static Dialog showAvatarZoom(Context ctx, View sourceView, String photoUrl, String name,
                                         boolean online, int icPersonRes, int icCloseRes) {
        return show(ctx, sourceView, photoUrl, name, online, icPersonRes, icCloseRes, null);
    }

    private static Dialog show(Context ctx, View sourceView, String photoUrl, String name, boolean online,
                               int icPersonRes, int icCloseRes, ProfileActionsConfig profileActions) {
        if (ctx == null) return null;

        // (1) Re-entry guard — a second tap must not stack another dialog.
        Dialog existing = sActiveAvatarZoom != null ? sActiveAvatarZoom.get() : null;
        if (existing != null && existing.isShowing()) return existing;

        // (4) Never build a window on an Activity that is already going away.
        final android.app.Activity hostActivity = unwrapActivity(ctx);
        if (hostActivity != null && (hostActivity.isFinishing() || hostActivity.isDestroyed())) return null;

        final Rect srcRect = MediaViewerSourceRect.ofView(sourceView);
        final java.lang.ref.WeakReference<View> sourceRef = new java.lang.ref.WeakReference<>(sourceView);
        final float sourceOrigAlpha = sourceView != null ? sourceView.getAlpha() : 1f;

        Dialog dialog = new Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        SwipeAwareRoot root = new SwipeAwareRoot(ctx);
        // (5) ONE ColorDrawable for the whole open/drag/close lifetime; every frame only
        // changes its alpha instead of building a new background colour each time.
        final ColorDrawable scrim = new ColorDrawable(Color.BLACK);
        scrim.setAlpha(srcRect != null ? 0 : SCRIM_ALPHA);
        root.setBackground(scrim);

        float dp = ctx.getResources().getDisplayMetrics().density;

        PhotoView photoView = new PhotoView(ctx);
        int avatarSizePx = Math.round(avatarRestingRadiusPx(ctx) * 2f);
        FrameLayout.LayoutParams ivLp = new FrameLayout.LayoutParams(
            avatarSizePx, avatarSizePx, Gravity.CENTER);
        photoView.setLayoutParams(ivLp);
        photoView.setMinimumScale(1f);
        photoView.setMediumScale(2f);
        photoView.setMaximumScale(5f);
        photoView.setOnPhotoTapListener((v, x, y) -> { /* prevent dismiss on photo tap */ });

        ImageButton btnClose = new ImageButton(ctx);
        // (9) 48dp minimum touch target; the extra 8dp is padding so the icon keeps its old
        // ~40dp visual size, and the margins shrink by the same 4dp so the icon doesn't move.
        int closeSizePx = (int) (48 * dp);
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(closeSizePx, closeSizePx);
        closeLp.gravity = Gravity.TOP | Gravity.END;
        closeLp.topMargin = (int) (36 * dp);
        closeLp.rightMargin = (int) (12 * dp);
        btnClose.setLayoutParams(closeLp);
        btnClose.setImageResource(icCloseRes);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setShape(GradientDrawable.OVAL);
        closeBg.setColor(CHROME_COLOR);
        btnClose.setBackground(closeBg);
        btnClose.setColorFilter(Color.WHITE);
        btnClose.setPadding((int) (10 * dp), (int) (10 * dp), (int) (10 * dp), (int) (10 * dp));
        btnClose.setScaleType(ImageView.ScaleType.FIT_CENTER);
        btnClose.setContentDescription(ctx.getString(R.string.avatar_zoom_close_desc));

        final TextView tvName = (name != null && !name.isEmpty())
            ? buildNamePill(ctx, name, online) : null;

        // Bottom column: optional Follow / Share-profile row (opt-in per caller), then the
        // Share / Download / Set as wallpaper bar (needs a photo to act on).
        LinearLayout bottomColumn = new LinearLayout(ctx);
        bottomColumn.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams columnLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        columnLp.leftMargin = columnLp.rightMargin = (int) (24 * dp);
        columnLp.bottomMargin = (int) (32 * dp);
        bottomColumn.setLayoutParams(columnLp);
        if (profileActions != null && profileActions.targetUid != null
                && !profileActions.targetUid.equals(profileActions.myUid)) {
            bottomColumn.addView(buildProfileActionsRow(ctx, profileActions));
        }
        if (photoUrl != null && !photoUrl.isEmpty()) {
            bottomColumn.addView(buildActionBar(ctx, photoUrl));
        }
        final LinearLayout finalProfileActionsRow =
            bottomColumn.getChildCount() > 0 ? bottomColumn : null;

        // Same interactive live-drag + spring-back + fling-to-dismiss gesture
        // MediaViewerActivity uses for chat media (see MEDIA_VIEWER_TELEGRAM_CLOSE
        // docs) — reused as-is, nothing gesture-related is reimplemented here.
        final TextView finalTvName = tvName;
        MediaSwipeReplyCloseHelper[] swipeHelperRef = new MediaSwipeReplyCloseHelper[1];
        MediaSwipeReplyCloseHelper swipeHelper = new MediaSwipeReplyCloseHelper(
            ctx, photoView, root, null,
            () -> PhotoViewZoomUtils.isZoomedIn(photoView),
            new MediaSwipeReplyCloseHelper.Callback() {
                @Override public void onSwipeUpReply() { /* retired — both directions close, see helper class doc */ }
                @Override public void onSwipeDownClose(float velocityY) {
                    closeToSource(dialog, root, photoView, liveTarget(sourceRef, srcRect), velocityY, btnClose, finalTvName, finalProfileActionsRow, swipeHelperRef[0]);
                }
            });
        swipeHelperRef[0] = swipeHelper;
        {
            java.util.List<View> chrome = new java.util.ArrayList<>();
            chrome.add(btnClose);
            if (finalTvName != null) chrome.add(finalTvName);
            if (finalProfileActionsRow != null) chrome.add(finalProfileActionsRow);
            swipeHelper.setChromeViews(chrome.toArray(new View[0]));
        }
        root.swipeHelper = swipeHelper;
        // BUG FIX: without this, the shared gesture helper assumes the old
        // media-viewer baseline (scale=1, radius=0, full-view-rect rounded
        // corners) — the instant a swipe-to-close drag started, radius/scale
        // snapped to that wrong baseline, which is what made the photo pop
        // to a near-full rectangle on the very first drag frame. Also
        // switches the outline to an inset-square clip, since a rounded-rect
        // spanning the FULL (non-square, full-screen) view only ever reads
        // as a circle when the view itself happens to be square.
        swipeHelper.configureIdleState(1f, avatarRestingRadiusPx(ctx), true);
        swipeHelper.setScrimDrawable(scrim, SCRIM_ALPHA);

        photoView.setOnOutsidePhotoTapListener(v ->
            closeToSource(dialog, root, photoView, liveTarget(sourceRef, srcRect), 0f, btnClose, finalTvName, finalProfileActionsRow, swipeHelper));
        btnClose.setOnClickListener(v ->
            closeToSource(dialog, root, photoView, liveTarget(sourceRef, srcRect), 0f, btnClose, finalTvName, finalProfileActionsRow, swipeHelper));
        // Now that the resting photo is a circle smaller than the screen
        // (not a full-bleed square), tapping the dark area *around* the
        // circle lands on `root` itself, not on photoView — wire that up
        // as an outside-tap close too (WhatsApp/Instagram behaviour).
        root.setOnClickListener(v ->
            closeToSource(dialog, root, photoView, liveTarget(sourceRef, srcRect), 0f, btnClose, finalTvName, finalProfileActionsRow, swipeHelper));

        // PERF (ultra-advanced pass): if the tapped avatar view already has
        // a decoded bitmap in it (the normal case — every call site here
        // taps an ImageView that just showed the small circle avatar),
        // reuse THAT as the placeholder instead of the generic ic_person
        // icon. getConstantState().newDrawable().mutate() takes a fresh
        // copy rather than the live Drawable instance, so it's safe to hand
        // to a second ImageView (a shared Drawable instance carries its own
        // bounds/callback state and showing it in two views at once can
        // visually glitch one of them). Net effect: the dock-open animation
        // starts on real pixels immediately — no generic-icon "pop" once the
        // full-res 720x720 load lands a moment later, at zero extra decode
        // cost since the source drawable was already decoded.
        Drawable instantPlaceholder = null;
        if (sourceView instanceof ImageView) {
            Drawable d = ((ImageView) sourceView).getDrawable();
            if (d != null && d.getConstantState() != null) {
                instantPlaceholder = d.getConstantState().newDrawable(ctx.getResources()).mutate();
            }
        } else if (sourceView instanceof AvatarZoomPlaceholderSource) {
            // PERF: canvas avatar views (e.g. the chat-list row avatar) are not ImageViews, so they used to fall
            // through to the generic icon. Wrap their already-decoded bitmap (read-only, no copy, no decode).
            final android.graphics.Bitmap b = ((AvatarZoomPlaceholderSource) sourceView).getZoomPlaceholderBitmap();
            if (b != null && !b.isRecycled()) {
                instantPlaceholder = new android.graphics.drawable.BitmapDrawable(ctx.getResources(), b);
            }
        }
        if (instantPlaceholder != null) {
            GlideLoader.load(ctx, photoUrl, photoView, instantPlaceholder, icPersonRes);
        } else {
            GlideLoader.load(ctx, photoUrl, photoView, icPersonRes, icPersonRes);
        }

        root.addView(photoView);
        if (tvName != null) root.addView(tvName);
        if (finalProfileActionsRow != null) root.addView(finalProfileActionsRow);
        root.addView(btnClose);
        dialog.setContentView(root);

        // Back press → same dock-to-avatar close instead of the default
        // instant Dialog dismiss.
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                closeToSource(dialog, root, photoView, liveTarget(sourceRef, srcRect), 0f, btnClose, finalTvName, finalProfileActionsRow, swipeHelper);
                return true;
            }
            return false;
        });

        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.MATCH_PARENT);
            // We drive our own open/close transform — disable the system
            // dialog show/hide animation so it can't fight it.
            w.setWindowAnimations(0);
            // MEDIA_VIEWER_TELEGRAM_CLOSE — Theme_Black_NoTitleBar_Fullscreen's
            // own windowBackground paints solid opaque black at the Window
            // level, underneath `root`. Without clearing it, MediaSwipeReply-
            // CloseHelper's live-drag scrim fade (root's background alpha
            // going 255→0 as the user drags) has nothing real to reveal — it
            // just fades from black to the theme's own black. Making the
            // Window itself transparent means the actual screen behind this
            // dialog (already fully resumed, since a Dialog never stops its
            // host Activity) becomes visible immediately as the drag starts,
            // and progressively more visible as the drag continues — same
            // live "peek behind" feel Telegram's avatar viewer has.
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        // (4) Lifecycle: dismiss with the host Activity (rotation / finish) so the window can
        // never leak. Observer is removed again when the dialog is dismissed.
        final androidx.lifecycle.Lifecycle hostLifecycle =
            hostActivity instanceof androidx.lifecycle.LifecycleOwner
                ? ((androidx.lifecycle.LifecycleOwner) hostActivity).getLifecycle() : null;
        final androidx.lifecycle.LifecycleEventObserver destroyObserver = (src, ev) -> {
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_DESTROY && dialog.isShowing()) dialog.dismiss();
        };
        if (hostLifecycle != null) hostLifecycle.addObserver(destroyObserver);

        // (3) The real avatar stays visible underneath the transparent dialog window, so the
        // flying photo looked doubled. Hide it from the dialog's first drawn frame and give it
        // back on ANY dismiss path (dock-close end, back, lifecycle).
        dialog.setOnDismissListener(d -> {
            View sv = sourceRef.get();
            if (sv != null) sv.setAlpha(sourceOrigAlpha);
            if (hostLifecycle != null) hostLifecycle.removeObserver(destroyObserver);
            if (sActiveAvatarZoom != null && sActiveAvatarZoom.get() == dialog) sActiveAvatarZoom = null;
        });
        if (srcRect != null && sourceView != null) {
            root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    if (root.getViewTreeObserver().isAlive()) root.getViewTreeObserver().removeOnPreDrawListener(this);
                    View sv = sourceRef.get();
                    if (sv != null && dialog.isShowing()) sv.setAlpha(0f);
                    return true;
                }
            });
        }

        dialog.show();
        sActiveAvatarZoom = new java.lang.ref.WeakReference<>(dialog);

        if (srcRect != null) {
            animateOpenFromSource(root, photoView, srcRect, btnClose, tvName, finalProfileActionsRow, swipeHelper);
        }

        return dialog;
    }

    // ── Name pill and Share / Download / Wallpaper bar ─────────────────────

    /** One TextView: person icon, name and (only when known online) a green-dot second line. */
    private static TextView buildNamePill(Context ctx, String name, boolean online) {
        float dp = ctx.getResources().getDisplayMetrics().density;
        TextView pill = new TextView(ctx);

        CharSequence label = name;
        if (online) {
            String status = ctx.getString(R.string.avatar_zoom_online);
            android.text.SpannableString text =
                new android.text.SpannableString(name + "\n\u25CF " + status);
            int line2 = name.length() + 1;
            text.setSpan(new android.text.style.RelativeSizeSpan(0.75f), line2, text.length(), 0);
            text.setSpan(new android.text.style.ForegroundColorSpan(0xFF22DD55), line2, line2 + 1, 0);
            label = text;
        }
        pill.setText(label);
        pill.setTextColor(Color.WHITE);
        pill.setTextSize(17f);
        pill.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        pill.setMaxLines(2);
        pill.setEllipsize(android.text.TextUtils.TruncateAt.END);
        pill.setMaxWidth((int) (240 * dp));
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setMinHeight((int) (48 * dp));

        Drawable icon = chromeIcon(ctx, R.drawable.ic_person, (int) (28 * dp));
        pill.setCompoundDrawablesRelative(icon, null, null, null);
        pill.setCompoundDrawablePadding((int) (14 * dp));
        pill.setPadding((int) (16 * dp), (int) (6 * dp), (int) (22 * dp), (int) (6 * dp));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CHROME_COLOR);
        bg.setCornerRadius(40 * dp);
        pill.setBackground(bg);
        pill.setClickable(true); // a tap on the pill must not count as an outside tap

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        lp.topMargin = (int) (36 * dp);
        lp.leftMargin = (int) (12 * dp);
        pill.setLayoutParams(lp);
        return pill;
    }

    private static LinearLayout buildActionBar(Context ctx, String photoUrl) {
        float dp = ctx.getResources().getDisplayMetrics().density;
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CHROME_COLOR);
        bg.setCornerRadius(40 * dp);
        bar.setBackground(bg);
        GradientDrawable divider = new GradientDrawable();
        divider.setColor(0x33FFFFFF);
        divider.setSize(Math.max(1, (int) dp), 0);
        bar.setDividerDrawable(divider);
        bar.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        bar.setDividerPadding((int) (16 * dp));
        bar.setClickable(true); // gaps between actions must not close the dialog

        addAction(ctx, bar, R.drawable.ic_share_reel, R.string.avatar_zoom_share,
            v -> AvatarPhotoActions.share(ctx, photoUrl));
        addAction(ctx, bar, R.drawable.ic_download_reel, R.string.avatar_zoom_download,
            v -> AvatarPhotoActions.download(ctx, photoUrl));
        addAction(ctx, bar, R.drawable.ic_gallery, R.string.avatar_zoom_wallpaper,
            v -> AvatarPhotoActions.setAsWallpaper(ctx, photoUrl));
        return bar;
    }

    private static void addAction(Context ctx, LinearLayout bar, int iconRes, int labelRes,
                                  View.OnClickListener onClick) {
        float dp = ctx.getResources().getDisplayMetrics().density;
        TextView action = new TextView(ctx);
        action.setText(labelRes);
        action.setTextColor(Color.WHITE);
        action.setTextSize(13f);
        action.setGravity(Gravity.CENTER);
        action.setCompoundDrawablesRelative(null, chromeIcon(ctx, iconRes, (int) (26 * dp)), null, null);
        action.setCompoundDrawablePadding((int) (6 * dp));
        action.setPadding((int) (4 * dp), (int) (12 * dp), (int) (4 * dp), (int) (12 * dp));
        action.setFocusable(true);
        action.setOnClickListener(onClick);
        bar.addView(action, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
    }

    /** Existing app vector, forced white (some carry theme tints meant for light surfaces). */
    private static Drawable chromeIcon(Context ctx, int res, int sizePx) {
        Drawable d = androidx.appcompat.content.res.AppCompatResources.getDrawable(ctx, res);
        if (d == null) return null;
        d = d.mutate();
        d.setTint(Color.WHITE);
        d.setBounds(0, 0, sizePx, sizePx);
        return d;
    }

    // ── Follow / Share-profile row (avatar-zoom dialog only, opt-in) ───────

    /**
     * Builds the Follow + "Share profile" row shown under the avatar when
     * {@link ProfileActionsConfig} is passed. Deliberately self-contained —
     * reads/writes reel-follow state directly via FirebaseUtils and doesn't
     * touch the host Activity — same freestanding pattern as
     * FollowConnectionsActivity's per-row follow button (pill shape, brand
     * color when filled, "Follow" / "Following" text swap), just rebuilt
     * here since :core can't reference a :feature-reels class.
     */
    private static LinearLayout buildProfileActionsRow(Context ctx, ProfileActionsConfig cfg) {
        float dp = ctx.getResources().getDisplayMetrics().density;

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_HORIZONTAL);

        Button btnFollow = new Button(ctx, null, android.R.attr.borderlessButtonStyle);
        btnFollow.setAllCaps(false);
        btnFollow.setTextSize(14.5f);
        btnFollow.setPadding(0, 0, 0, 0);
        btnFollow.setMinWidth(0);
        btnFollow.setMinimumWidth(0);
        LinearLayout.LayoutParams followLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (int) (44 * dp));
        btnFollow.setLayoutParams(followLp);

        TextView tvShare = new TextView(ctx);
        tvShare.setText(R.string.avatar_zoom_share_profile);
        tvShare.setTextColor(Color.WHITE);
        tvShare.setTextSize(14f);
        tvShare.setGravity(Gravity.CENTER);
        tvShare.setPadding(0, (int) (14 * dp), 0, 0);
        tvShare.setMinHeight((int) (48 * dp)); // (9) 48dp touch target
        tvShare.setBackground(null);
        tvShare.setClickable(true);
        tvShare.setFocusable(true);

        row.addView(btnFollow);
        row.addView(tvShare);

        // (6) Follow state lives in a boolean, never read back from the button text
        // (text is localised / restyled). `busy` blocks taps while the write is in flight and
        // while the initial Firebase check hasn't answered yet, so a double tap can't race.
        final boolean[] following = {false};
        final boolean[] busy = {cfg.myUid != null};

        // Initial style is a neutral "Follow" until the live Firebase check
        // below resolves — avoids ever flashing the wrong state.
        styleFollowButton(ctx, btnFollow, false, cfg.brandColorArgb);

        if (cfg.myUid != null) {
            FirebaseUtils.getReelFollowsRef(cfg.myUid).child(cfg.targetUid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(@NonNull DataSnapshot snap) {
                        following[0] = snap.exists();
                        busy[0] = false;
                        styleFollowButton(ctx, btnFollow, following[0], cfg.brandColorArgb);
                    }
                    @Override public void onCancelled(@NonNull DatabaseError error) {
                        busy[0] = false; // keep default "Follow" state
                    }
                });
        }

        btnFollow.setOnClickListener(v -> {
            if (cfg.myUid == null || busy[0]) return;
            final boolean previous = following[0];
            final boolean next = !previous;
            // Optimistic flip, reverted below if the write fails.
            busy[0] = true;
            following[0] = next;
            styleFollowButton(ctx, btnFollow, next, cfg.brandColorArgb);
            // (7) one shared multi-path write (FirebaseUtils.setFollowState) — both sides of the
            // follow graph land together or not at all; FollowConnectionsActivity uses the same call.
            FirebaseUtils.setFollowState(cfg.myUid, cfg.targetUid, next, (error, ref) -> {
                busy[0] = false;
                if (error != null) {
                    following[0] = previous;
                    styleFollowButton(ctx, btnFollow, previous, cfg.brandColorArgb);
                    android.widget.Toast.makeText(ctx, R.string.avatar_zoom_follow_failed,
                        android.widget.Toast.LENGTH_SHORT).show();
                }
            });
        });

        if (cfg.onShareProfile != null) {
            tvShare.setOnClickListener(v -> cfg.onShareProfile.run());
        }

        return row;
    }

    /** Same look as the shared follow action: filled blue for "Follow",
     * translucent white for "Following". */
    private static void styleFollowButton(Context ctx, Button btn, boolean following, int brandColorArgb) {
        float r = 8f * ctx.getResources().getDisplayMetrics().density; // rounded-rect, not a full pill — matches styleBtn()
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(r);
        if (following) {
            btn.setText(R.string.avatar_zoom_following);
            bg.setColor(Color.argb(0x33, 255, 255, 255));
            btn.setBackgroundTintList(null);
            btn.setTextColor(Color.WHITE);
        } else {
            btn.setText(R.string.avatar_zoom_follow);
            bg.setColor(FollowButtonStyler.primaryColor(ctx));
            btn.setBackgroundTintList(FollowButtonStyler.primaryStateList(ctx));
            btn.setTextColor(FollowButtonStyler.textColor(ctx));
        }
        btn.setBackground(bg);
    }

    // ── Comment photo zoom — small centered popup, own aspect ratio ────────

    /**
     * Comment photo attachment size in item_reel_comment.xml (150dp square
     * thumbnail). Kept here (not just in ReelCommentsAdapter) so the popup's
     * "70% bigger than the thumbnail" sizing stays tied to the real thumbnail
     * size instead of a separately-hardcoded number.
     */
    private static final int COMMENT_PHOTO_THUMB_DP = 150;

    /** How much bigger than the thumbnail the popup opens at — 70% bigger, not fullscreen. */
    private static final float COMMENT_PHOTO_ZOOM_FACTOR = 1.7f;

    /**
     * Small centered zoom popup for a reel-comment photo attachment.
     * Deliberately NOT {@link #showAvatarZoom}: that one is a fullscreen
     * dialog that always ends up a circle (right for avatars, wrong for a
     * photo someone attached to a comment). This one:
     *   - opens at a modest size — the 150dp thumbnail × 1.7, not fullscreen
     *   - keeps the photo's own aspect ratio (fitCenter, no crop, no circle)
     *   - decodes at that same popup size (Glide `.override(...)`), so a
     *     tap never triggers a full-resolution decode just to show ~250dp
     *     on screen
     * Dismisses on tap anywhere (scrim or photo) or back press.
     */
    public static Dialog showCommentPhotoZoom(Context ctx, String photoUrl) {
        if (ctx == null || photoUrl == null || photoUrl.isEmpty()) return null;

        float dp = ctx.getResources().getDisplayMetrics().density;
        int boxPx = Math.round(COMMENT_PHOTO_THUMB_DP * COMMENT_PHOTO_ZOOM_FACTOR * dp);

        Dialog dialog = new Dialog(ctx, android.R.style.Theme_Translucent_NoTitleBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        FrameLayout root = new FrameLayout(ctx);
        root.setBackgroundColor(Color.argb(SCRIM_ALPHA, 0, 0, 0));

        ImageView iv = new ImageView(ctx);
        iv.setAdjustViewBounds(true);
        iv.setMaxWidth(boxPx);
        iv.setMaxHeight(boxPx);
        // fitCenter, not centerCrop/circleCrop — shows the photo in its own
        // ratio (portrait stays a tall rect, landscape a wide rect, etc.)
        // instead of being force-cropped into a square/circle.
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams ivLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        ivLp.gravity = Gravity.CENTER;
        iv.setLayoutParams(ivLp);
        root.addView(iv);

        Glide.with(ctx).load(photoUrl)
            .apply(new RequestOptions().override(boxPx, boxPx).fitCenter())
            .into(iv);

        root.setOnClickListener(v -> dialog.dismiss());
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                dialog.dismiss();
                return true;
            }
            return false;
        });

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        dialog.show();
        return dialog;
    }

    /**
     * Shrinks+moves `photoView` from its current on-screen spot (which may
     * already be mid-drag) into the avatar's `target` rect as a circle,
     * then dismisses. Same single-ValueAnimator-drives-everything approach
     * as MediaViewerActivity#animateCloseToSource — position, scale,
     * corner radius, content alpha, chrome alpha and scrim never drift out
     * of sync. Falls back to an instant dismiss when there's no target rect.
     */
    private static void closeToSource(Dialog dialog, View root, View photoView, Rect target,
                                       float velocityY, ImageButton btnClose, TextView tvName,
                                       View profileActionsRow, MediaSwipeReplyCloseHelper swipeHelper) {
        if (dialog == null || !dialog.isShowing()) return;

        if (target == null) {
            dialog.dismiss();
            return;
        }

        photoView.animate().cancel();
        // PERF: same GPU-layer caching trick as the live drag (see
        // MediaSwipeReplyCloseHelper#enableHardwareLayerForGesture) — this
        // dock-close animator drives scale+translate+alpha+outline-clip
        // together every frame too, so cache the content once instead of
        // re-drawing+re-clipping it ~18 times over the animation. Released
        // in the animator's onAnimationEnd below, right before the dialog
        // (and this whole view tree) is torn down anyway.
        if (photoView.getLayerType() != View.LAYER_TYPE_HARDWARE) {
            photoView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        }

        int[] loc = new int[2];
        photoView.getLocationOnScreen(loc);
        float startScaleX = photoView.getScaleX();
        float startScaleY = photoView.getScaleY();
        float curCenterX = loc[0] + (photoView.getWidth() * startScaleX) / 2f;
        float curCenterY = loc[1] + (photoView.getHeight() * startScaleY) / 2f;
        float targetCenterX = target.left + target.width() / 2f;
        float targetCenterY = target.top + target.height() / 2f;

        float startTx = photoView.getTranslationX();
        float startTy = photoView.getTranslationY();
        float endTx = startTx + (targetCenterX - curCenterX);
        float endTy = startTy + (targetCenterY - curCenterY);
        // Scale always relaxes back to 1 (never shrinks the view itself) —
        // sizing is handled entirely by the shrinking circular clip radius
        // below, same reasoning as animateOpenFromSource.
        float endScaleX = 1f;
        float endScaleY = 1f;

        float startAlpha = photoView.getAlpha();
        float startBgAlpha = currentBgAlpha(root);
        float startCloseAlpha = btnClose.getAlpha();
        float startNameAlpha = tvName != null ? tvName.getAlpha() : 0f;
        float startActionsAlpha = profileActionsRow != null ? profileActionsRow.getAlpha() : 0f;
        float startOnScreenRadius = swipeHelper.getCurrentOnScreenRadiusPx();
        // Avatars are circular — dock back into a full circle sized to the
        // (roughly square) source rect, Instagram-style.
        float endOnScreenRadius = Math.min(target.width(), target.height()) / 2f;

        long duration = velocityAdjustedDuration(velocityY, photoView.getResources().getDisplayMetrics().density);

        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(duration);
        anim.setInterpolator(DOCK_EASE);
        anim.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            photoView.setTranslationX(lerp(startTx, endTx, t));
            photoView.setTranslationY(lerp(startTy, endTy, t));
            float sx = lerp(startScaleX, endScaleX, t);
            float sy = lerp(startScaleY, endScaleY, t);
            photoView.setScaleX(sx);
            photoView.setScaleY(sy);
            photoView.setAlpha(lerp(startAlpha, 1f, t));
            swipeHelper.setLiveCornerRadius(lerp(startOnScreenRadius, endOnScreenRadius, t), sx);
            setScrimAlpha(root, Math.round(lerp(startBgAlpha, 0f, t)));
            btnClose.setAlpha(lerp(startCloseAlpha, 0f, t));
            if (tvName != null) tvName.setAlpha(lerp(startNameAlpha, 0f, t));
            if (profileActionsRow != null) profileActionsRow.setAlpha(lerp(startActionsAlpha, 0f, t));
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                photoView.setLayerType(View.LAYER_TYPE_NONE, null);
                if (dialog.isShowing()) dialog.dismiss();
            }
        });
        anim.start();
    }

    /** Starts `photoView` scaled/positioned/rounded to look like `source`, then docks up to a centered, fixed-size WhatsApp/Instagram-style circle (never un-rounds to a square). */
    private static void animateOpenFromSource(View root, View photoView, Rect source,
                                               ImageButton btnClose, TextView tvName,
                                               View profileActionsRow,
                                               MediaSwipeReplyCloseHelper swipeHelper) {
        photoView.post(() -> {
            if (photoView.getWidth() == 0 || photoView.getHeight() == 0) {
                // Layout never happened (e.g. dialog dismissed instantly) — just
                // make sure the scrim is visible instead of leaving it transparent.
                setScrimAlpha(root, SCRIM_ALPHA);
                return;
            }
            int[] loc = new int[2];
            photoView.getLocationOnScreen(loc);
            // photoView itself NEVER changes size (stays match_parent /
            // scale=1 for the whole open→resting→close lifecycle) — only
            // its TRANSLATION (position) and its circular CLIP RADIUS
            // change. This is deliberate: photoView's real width/height is
            // the full (rectangular) screen, not a square, and a
            // rounded-rect outline only ever reads as a true circle when
            // it's clipping a SQUARE region — trying to also scale the
            // view anisotropically (different X/Y factors, since a
            // rectangle can't become a square via uniform scale) is what
            // previously made the "circle" render as a warped oval/pill.
            // Position+radius-only animation sidesteps that entirely, and
            // is also exactly how a real circular avatar aperture behaves:
            // the photo underneath doesn't resize, just how much of it is
            // revealed through the growing/shrinking circular window.
            float targetCenterX = loc[0] + photoView.getWidth() / 2f;
            float targetCenterY = loc[1] + photoView.getHeight() / 2f;
            float srcCenterX = source.left + source.width() / 2f;
            float srcCenterY = source.top + source.height() / 2f;

            float startTx = srcCenterX - targetCenterX;
            float startTy = srcCenterY - targetCenterY;
            // Circular at the source spot — matches an avatar's own round shape.
            float startOnScreenRadius = Math.min(source.width(), source.height()) / 2f;
            float endOnScreenRadius = avatarRestingRadiusPx(photoView.getContext());

            photoView.setScaleX(1f);
            photoView.setScaleY(1f);
            photoView.setTranslationX(startTx);
            photoView.setTranslationY(startTy);
            swipeHelper.setLiveCornerRadius(startOnScreenRadius, 1f);
            // PERF: see closeToSource's identical comment — cache the view
            // into a GPU layer for the open animation's duration too.
            if (photoView.getLayerType() != View.LAYER_TYPE_HARDWARE) {
                photoView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            }

            setScrimAlpha(root, 0);
            btnClose.setAlpha(0f);
            if (tvName != null) tvName.setAlpha(0f);
            if (profileActionsRow != null) profileActionsRow.setAlpha(0f);

            ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(DOCK_ANIM_BASE_MS);
            anim.setInterpolator(DOCK_EASE);
            anim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    // Open dock finished — the view is now static (idle,
                    // pinch-zoomable) until the user next drags/closes it,
                    // so release the GPU layer; MediaSwipeReplyCloseHelper
                    // re-acquires it itself the moment a new drag starts.
                    photoView.setLayerType(View.LAYER_TYPE_NONE, null);
                }
            });
            anim.addUpdateListener(a -> {
                float t = (float) a.getAnimatedValue();
                photoView.setTranslationX(lerp(startTx, 0f, t));
                photoView.setTranslationY(lerp(startTy, 0f, t));
                // Grows from the small avatar circle to the bigger resting
                // circle — stays round the whole way, never un-rounds to a
                // square (WhatsApp/Instagram profile-photo viewer feel).
                swipeHelper.setLiveCornerRadius(lerp(startOnScreenRadius, endOnScreenRadius, t), 1f);
                setScrimAlpha(root, Math.round(lerp(0f, SCRIM_ALPHA, t)));
            });
            anim.start();
            // Chrome (close button / name label) eases in slightly after the
            // content starts moving — never leads, matches the media viewer.
            btnClose.animate().alpha(1f).setDuration(220).setStartDelay(90).start();
            if (tvName != null) tvName.animate().alpha(1f).setDuration(220).setStartDelay(90).start();
            if (profileActionsRow != null) profileActionsRow.animate().alpha(1f).setDuration(220).setStartDelay(90).start();
        });
    }

    private static long velocityAdjustedDuration(float velocityY, float density) {
        float speedDpPerSec = Math.abs(velocityY) / density;
        float speedFactor = Math.min(1f, speedDpPerSec / 2500f);
        long duration = Math.round(lerp(DOCK_ANIM_BASE_MS, DOCK_ANIM_MIN_MS, speedFactor));
        return Math.max(DOCK_ANIM_MIN_MS, duration);
    }

    private static float currentBgAlpha(View root) {
        Drawable bg = root.getBackground();
        if (bg instanceof ColorDrawable) return ((ColorDrawable) bg).getAlpha();
        return 255f;
    }

    /** (5) Scrim fade without allocating: alpha on the one shared ColorDrawable. */
    private static void setScrimAlpha(View root, int alpha) {
        Drawable bg = root.getBackground();
        if (bg instanceof ColorDrawable) bg.setAlpha(alpha);
        else root.setBackgroundColor(Color.argb(alpha, 0, 0, 0));
    }

    private static float lerp(float start, float end, float t) {
        return start + (end - start) * t;
    }

    /**
     * Root FrameLayout that forwards every touch event to the
     * MediaSwipeReplyCloseHelper first (same pattern MediaViewerActivity
     * uses via dispatchTouchEvent) so the live-drag gesture can intercept
     * before PhotoView's own pan/zoom handling sees it.
     */
    private static class SwipeAwareRoot extends FrameLayout {
        MediaSwipeReplyCloseHelper swipeHelper;

        SwipeAwareRoot(Context ctx) {
            super(ctx);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (swipeHelper != null && swipeHelper.onTouch(ev)) return true;
            return super.dispatchTouchEvent(ev);
        }
    }
}
