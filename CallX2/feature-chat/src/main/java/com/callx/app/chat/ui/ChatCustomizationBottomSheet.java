package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.bottomsheet.BottomSheetDialogFragment;

/**
 * ChatCustomizationBottomSheet — wallpaper: change (gallery image),
 * solid color (fast/low-cost), or remove.
 */
public class ChatCustomizationBottomSheet extends BottomSheetDialogFragment {

    public static final String TAG = "ChatCustomizationBottomSheet";
    public static final int OPTION_WALLPAPER    = 0;
    public static final int OPTION_SOLID_COLOR  = 1;
    public static final int OPTION_REMOVE       = 2;

    public interface OnOptionSelectedListener {
        void onOptionSelected(int option);
    }

    private OnOptionSelectedListener listener;

    // v942: resolved ONCE per sheet (was ~3 ContextCompat.getColor lookups + 2 fresh GradientDrawables per row)
    private int cText, cSub, cHint;
    private android.graphics.drawable.Drawable.ConstantState rowBgState, iconBgState;

    public static ChatCustomizationBottomSheet newInstance() {
        return new ChatCustomizationBottomSheet();
    }

    public void setOnOptionSelectedListener(OnOptionSelectedListener l) {
        this.listener = l;
    }

    /** v810: called after the "Show avatars" switch changes (setting already saved). */
    private Runnable avatarsToggledListener;
    public void setOnAvatarsToggledListener(Runnable r) {
        this.avatarsToggledListener = r;
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setStyle(STYLE_NORMAL,
                com.google.android.material.R.style.Theme_Material3_Light_BottomSheetDialog);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater,
                             @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        Context ctx = requireContext();
        cText = tc(com.callx.app.core.R.color.sheet_text_primary);
        cSub  = tc(com.callx.app.core.R.color.sheet_text_secondary);
        cHint = tc(com.callx.app.core.R.color.sheet_text_hint);
        // v942: warm the prefs file here, before any row reads it on the main thread
        com.callx.app.conversation.ChatAvatarPrefs.ensureLoaded(ctx);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(buildSheetBackground());

        // Drag handle
        FrameLayout handleBar = new FrameLayout(ctx);
        handleBar.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(32)));
        View handle = new View(ctx);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(dp(40), dp(4));
        hp.gravity = Gravity.CENTER;
        handle.setLayoutParams(hp);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(tc(com.callx.app.core.R.color.sheet_drag_handle));
        handleBg.setCornerRadius(dp(2));
        handle.setBackground(handleBg);
        handleBar.addView(handle);
        root.addView(handleBar);

        // Header
        TextView header = new TextView(ctx);
        LinearLayout.LayoutParams hp2 = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hp2.setMargins(dp(20), 0, dp(20), dp(16));
        header.setLayoutParams(hp2);
        header.setText("Chat Customization");
        header.setTextSize(17f);
        header.setTextColor(cText);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        root.addView(header);

        addRow(ctx, root, com.callx.app.chat.R.drawable.ic_gallery, "Change Wallpaper", "Pick an image from gallery",
                dp(16), OPTION_WALLPAPER);
        addRow(ctx, root, com.callx.app.chat.R.drawable.ic_wp_palette, "Solid Color", "Fast — low CPU/GPU, no image decode",
                dp(16), OPTION_SOLID_COLOR);
        addRow(ctx, root, com.callx.app.chat.R.drawable.ic_delete, "Remove Wallpaper", "Back to default chat background",
                dp(16), OPTION_REMOVE);
        addBubbleColourRow(ctx, root);
        addAvatarToggleRow(ctx, root);

        return root;
    }

    private void addRow(Context ctx, LinearLayout root, int icon, String title,
                         String desc, int bottomMarginPx, int option) {
        LinearLayout card = buildRow(ctx, icon, title, desc);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cp.setMargins(dp(12), 0, dp(12), bottomMarginPx);
        card.setLayoutParams(cp);
        card.setOnClickListener(v -> {
            dismiss();
            if (listener != null) listener.onOptionSelected(option);
        });
        root.addView(card);
    }

    /** v927: opens the bubble-colour picker (screen 1 of 2). */
    private void addBubbleColourRow(Context ctx, LinearLayout root) {
        LinearLayout card = buildRow(ctx, com.callx.app.chat.R.drawable.ic_message_notification, "Bubble colour", "Choose send / receive bubble colours");
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cp.setMargins(dp(12), 0, dp(12), dp(16));
        card.setLayoutParams(cp);
        card.setOnClickListener(v -> {
            dismiss();
            ctx.startActivity(new android.content.Intent(ctx,
                    com.callx.app.chat.bubblecolor.BubbleColourActivity.class));
        });
        root.addView(card);
    }

    /** v810: "Show avatars" switch. Off = no avatar beside bubbles and no reserved column. */
    private void addAvatarToggleRow(Context ctx, LinearLayout root) {
        LinearLayout card = buildRow(ctx, com.callx.app.chat.R.drawable.ic_person, "Show avatars",
                "Profile photo beside bubbles. Turn off for wider bubbles");
        card.removeViewAt(card.getChildCount() - 1); // drop the "›" arrow, a switch replaces it
        final androidx.appcompat.widget.SwitchCompat sw = new androidx.appcompat.widget.SwitchCompat(ctx);
        card.addView(sw);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cp.setMargins(dp(12), 0, dp(12), dp(20));
        card.setLayoutParams(cp);
        sw.setChecked(com.callx.app.conversation.ChatAvatarPrefs.isShowAvatars());   // prefs already loaded in onCreateView
        sw.setOnCheckedChangeListener((b, checked) -> {
            com.callx.app.conversation.ChatAvatarPrefs.set(ctx, checked);
            if (avatarsToggledListener != null) avatarsToggledListener.run();
        });
        card.setOnClickListener(v -> sw.toggle());
        root.addView(card);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        if (getDialog() instanceof BottomSheetDialog) {
            BottomSheetDialog d = (BottomSheetDialog) getDialog();
            BottomSheetBehavior<FrameLayout> behavior = d.getBehavior();
            int height = (int) (getResources().getDisplayMetrics().heightPixels * 0.8f);
            behavior.setPeekHeight(height, false);
            behavior.setMaxHeight(height);
            behavior.setState(BottomSheetBehavior.STATE_COLLAPSED);
            behavior.setHideable(true);
            behavior.setDraggable(true);
        }
    }

    private LinearLayout buildRow(Context ctx, int icon, String title, String desc) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setClickable(true);
        card.setFocusable(true);
        if (rowBgState == null) {
            GradientDrawable bg = new GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{0x220EA5E9, 0x116366F1});
            bg.setStroke(dp(1), 0x330EA5E9);
            bg.setCornerRadius(dp(14));
            rowBgState = bg.getConstantState();
        }
        card.setBackground(rowBgState.newDrawable());
        card.setMinimumHeight(dp(72));

        FrameLayout iconFrame = new FrameLayout(ctx);
        LinearLayout.LayoutParams ifLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        ifLp.setMarginEnd(dp(16));
        iconFrame.setLayoutParams(ifLp);
        if (iconBgState == null) {
            GradientDrawable ifBg = new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0xFF0EA5E9, 0xFF6366F1});
            ifBg.setCornerRadius(dp(14));
            iconBgState = ifBg.getConstantState();
        }
        iconFrame.setBackground(iconBgState.newDrawable());

        TextView iconTv = new TextView(ctx);
        FrameLayout.LayoutParams itLp = new FrameLayout.LayoutParams(
                dp(24),
                dp(24));
        itLp.gravity = Gravity.CENTER;
        iconTv.setLayoutParams(itLp);
        iconTv.setTextColor(0xFFFFFFFF);
        MenuScroll.center(iconTv, icon);
        iconTv.setTextSize(22f);
        iconFrame.addView(iconTv);

        LinearLayout textBlock = new LinearLayout(ctx);
        textBlock.setOrientation(LinearLayout.VERTICAL);
        textBlock.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView nameTv = new TextView(ctx);
        nameTv.setText(title);
        nameTv.setTextSize(15f);
        nameTv.setTextColor(cText);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));

        TextView descTv = new TextView(ctx);
        descTv.setText(desc);
        descTv.setTextSize(11.5f);
        descTv.setTextColor(cSub);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = dp(3);
        descTv.setLayoutParams(descLp);

        textBlock.addView(nameTv);
        textBlock.addView(descTv);

        TextView arrow = new TextView(ctx);
        arrow.setText("›");
        arrow.setTextSize(24f);
        arrow.setTextColor(cHint);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.setMarginStart(dp(8));
        arrow.setLayoutParams(arLp);

        card.addView(iconFrame);
        card.addView(textBlock);
        card.addView(arrow);

        return card;
    }

    private GradientDrawable buildSheetBackground() {
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{tc(com.callx.app.core.R.color.sheet_grad_start), tc(com.callx.app.core.R.color.sheet_grad_end)});
        gd.setCornerRadii(new float[]{dp(24), dp(24), dp(24), dp(24), 0, 0, 0, 0});
        return gd;
    }

    /** Theme-aware colour lookup (values / values-night in :core). */
    private int tc(int resId) {
        return androidx.core.content.ContextCompat.getColor(requireContext(), resId);
    }

    private int dp(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }
}
