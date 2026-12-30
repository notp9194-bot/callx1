package com.callx.app.conversation.controllers;

import android.app.AlertDialog;
import android.net.Uri;
import android.view.View;

import com.callx.app.chat.databinding.ActivityChatBinding;
import com.callx.app.chat.ui.ChatCustomizationBottomSheet;
import com.callx.app.chat.ui.ChatPrivacyBottomSheet;
import com.callx.app.chat.ui.ChatSecurityBottomSheet;
import com.callx.app.utils.ChatPrivacyManager;
import com.callx.app.utils.ChatThemeManager;
import com.callx.app.utils.ChatWallpaperManager;

import android.widget.Toast;

/**
 * Handles chat screen theme (static), wallpaper, and privacy/security dialogs.
 * Theme/bubble/font/typing customization removed — clean fast chat system.
 */
public class ChatThemeController {

    private final ChatActivityDelegate delegate;

    public ChatThemeController(ChatActivityDelegate delegate) {
        this.delegate = delegate;
    }

    // ── Screen theme (static, no picker) ─────────────────────────────────

    public void applyScreenTheme() {
        applyScreenTheme(true);
    }

    /** v834: day/night flip path — wallpaper is theme-independent, so skip the Glide reload/ColorDrawable churn. */
    public void applyScreenThemeForNightFlip() {
        applyScreenTheme(false);
    }

    private void applyScreenTheme(boolean reloadWallpaper) {
        ActivityChatBinding binding = delegate.getBinding();
        ChatThemeManager mgr = ChatThemeManager.get(delegate.getActivity());

        View root = binding.getRoot();
        View replyName = root.findViewById(com.callx.app.chat.R.id.tv_reply_bar_name);
        if (replyName instanceof android.widget.TextView) {
            ((android.widget.TextView) replyName).setTextColor(mgr.getPrimaryColor());
        }

        mgr.applyScreenTheme(
                binding.toolbar,
                root,
                binding.cvInputCapsule,
                binding.fabBackToLatest,
                root.findViewById(com.callx.app.chat.R.id.view_reply_accent));
        // POLISH #2: the "new messages" chip used to be a fixed blue while the FAB below it
        // follows the theme/brand colour. Re-use the FAB's freshly applied tint so the two
        // always match (and recolour together on every theme change).
        if (binding.tvNewMessagesIndicator != null && binding.fabBackToLatest != null) {
            // PERF #5: applyScreenTheme() runs on every theme/night flip; setBackgroundTintList()
            // invalidates (re-records) the chip each time even for an identical colour, so only
            // touch it when the colour really changed.
            android.content.res.ColorStateList fabTint =
                    binding.fabBackToLatest.getBackgroundTintList();
            android.content.res.ColorStateList chipTint =
                    binding.tvNewMessagesIndicator.getBackgroundTintList();
            if (fabTint != null && (chipTint == null
                    || chipTint.getDefaultColor() != fabTint.getDefaultColor())) {
                binding.tvNewMessagesIndicator.setBackgroundTintList(fabTint);
            }
        }
        binding.chatIconBar.setAccentColor(
                com.callx.app.chat.ui.ChatIconBarView.accentFor(delegate.getActivity()));

        if (reloadWallpaper) applyWallpaper();
        else com.callx.app.chat.ui.WallpaperApplier.reassertRootBackground(binding.ivChatWallpaper);
    }

    // ── Wallpaper ─────────────────────────────────────────────────────────

    /** v1072: single shared painter (tag-compare dedupe, no crossfade, no disk-cache copy for baked files). */
    public void applyWallpaper() {
        ActivityChatBinding binding = delegate.getBinding();
        com.callx.app.chat.ui.WallpaperApplier.apply(
                delegate.getActivity(), binding.ivChatWallpaper, delegate.getChatId());
    }

    public void showWallpaperPicker() {
        delegate.launchWallpaperPicker();
    }

    /** Called by ChatMediaController once the user actually picks a gallery image. */
    public void onWallpaperImagePicked(Uri uri) {
        // v1072: open the shared preview screen (wallpaper behind the sample chat, drag/zoom to crop,
        // change bubble colours, scope chips, Apply) instead of a blind scope dialog + auto centre-crop.
        delegate.getActivity().startActivity(
                com.callx.app.chat.bubblecolor.BubblePreviewActivity.wallpaperImageIntent(
                        delegate.getActivity(), uri, delegate.getChatId()));
    }

    public void showSolidColorPicker() {
        com.callx.app.utils.ChatWallpaperColorPicker.pick(delegate.getActivity(), color ->
                delegate.getActivity().startActivity(
                        com.callx.app.chat.bubblecolor.BubblePreviewActivity.wallpaperColorIntent(
                                delegate.getActivity(), color, delegate.getChatId())));
    }

    /** True when this chat currently shows a wallpaper (own or global) — gates the "Edit Wallpaper" menu row. */
    public boolean hasWallpaper() {
        return ChatWallpaperManager.get(delegate.getActivity()).getEffectiveWallpaper(delegate.getChatId()) != null;
    }

    /** 3-dot menu → "Edit Wallpaper": preview screen opens on the CURRENT wallpaper (text / draw / emoji editing there). */
    public void openWallpaperEditor() {
        android.content.Intent i = com.callx.app.chat.bubblecolor.BubblePreviewActivity
                .editWallpaperIntent(delegate.getActivity(), delegate.getChatId());
        if (i == null) {
            Toast.makeText(delegate.getActivity(), "No wallpaper set", Toast.LENGTH_SHORT).show();
            return;
        }
        delegate.getActivity().startActivity(i);
    }

    public void removeWallpaper() {
        ChatWallpaperManager wm = ChatWallpaperManager.get(delegate.getActivity());
        wm.clearWallpaper(delegate.getChatId());
        wm.clearGlobalWallpaper();
        applyWallpaper();
        Toast.makeText(delegate.getActivity(), "Wallpaper removed", Toast.LENGTH_SHORT).show();
    }

    // ── Customization menu (wallpaper only) ───────────────────────────────

    public void showChatCustomizationMenu() {
        ChatCustomizationBottomSheet sheet = ChatCustomizationBottomSheet.newInstance();
        sheet.setOnOptionSelectedListener(option -> {
            if (option == ChatCustomizationBottomSheet.OPTION_WALLPAPER) {
                showWallpaperPicker();
            } else if (option == ChatCustomizationBottomSheet.OPTION_SOLID_COLOR) {
                showSolidColorPicker();
            } else if (option == ChatCustomizationBottomSheet.OPTION_REMOVE) {
                removeWallpaper();
            }
        });
        sheet.setOnAvatarsToggledListener(() -> {
            com.callx.app.conversation.MessagePagingAdapter ad = delegate.getPagingAdapter();
            if (ad != null) ad.onAvatarSettingChanged();
        });
        sheet.show(delegate.getSupportFragmentManager(), ChatCustomizationBottomSheet.TAG);
    }

    // ── Security / privacy sheets ─────────────────────────────────────────

    public void showChatSecuritySheet() {
        ChatSecurityBottomSheet sheet = ChatSecurityBottomSheet.newInstance(
                delegate.getPartnerUid(), delegate.getPartnerName());
        sheet.show(delegate.getSupportFragmentManager(), ChatSecurityBottomSheet.TAG);
    }

    public void showChatPrivacySheet() {
        String displayName = delegate.getPartnerName() != null ? delegate.getPartnerName() : "Chat";
        ChatPrivacyManager pm = new ChatPrivacyManager(delegate.getActivity(), delegate.getChatId(), false);

        String[] options = {
                "Disappearing Messages  [" + pm.getDisappearingLabel() + "]",
                "Message Timer  [" + pm.getMsgTimerLabel() + "]",
                "Auto-Delete Old Messages  [" + pm.getAutoDeleteLabel() + "]"
        };
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(delegate.getActivity())
                .setTitle("Chat Privacy — " + displayName)
                .setAdapter(new android.widget.ArrayAdapter<String>(delegate.getActivity(),
                        android.R.layout.simple_list_item_1, options) {
                    @Override public android.view.View getView(int i, android.view.View old, android.view.ViewGroup parent) {
                        android.widget.TextView row = (android.widget.TextView) super.getView(i, old, parent);
                        com.callx.app.chat.ui.MenuScroll.style(row, i == 0 ? com.callx.app.chat.R.drawable.ic_timer
                                : i == 1 ? com.callx.app.chat.R.drawable.ic_schedule : com.callx.app.chat.R.drawable.ic_delete, false);
                        return row;
                    }
                }, (d, which) -> {
                    if (which == 0) showDisappearingDialog(pm);
                    else if (which == 1) showMsgTimerDialog(pm);
                    else showAutoDeleteDialog(pm);
                })
                .setNegativeButton("Close", null)
        .create());
    }

    public void showDisappearingDialog(ChatPrivacyManager pm) {
        String[] labels = {"Off", "24 hours", "7 days", "30 days"};
        long[] values = {
                ChatPrivacyManager.DISAPPEAR_OFF,
                ChatPrivacyManager.DISAPPEAR_24H,
                ChatPrivacyManager.DISAPPEAR_7D,
                ChatPrivacyManager.DISAPPEAR_30D
        };
        long cur = pm.getDisappearingMs();
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == cur) { checked = i; break; }
        final int[] sel = {checked};
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(delegate.getActivity())
                .setTitle("Disappearing Messages")
                .setSingleChoiceItems(labels, checked, (d, w) -> sel[0] = w)
                .setPositiveButton("Set", (d, w) -> {
                    pm.setDisappearingMs(values[sel[0]]);
                    Toast.makeText(delegate.getActivity(),
                            "Disappearing: " + labels[sel[0]], Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create());
    }

    public void showMsgTimerDialog(ChatPrivacyManager pm) {
        String[] labels = {"Off", "10 seconds", "30 seconds", "1 minute", "5 minutes", "1 hour"};
        long[] values = {
                ChatPrivacyManager.MSG_TIMER_OFF,
                ChatPrivacyManager.MSG_TIMER_10S,
                ChatPrivacyManager.MSG_TIMER_30S,
                ChatPrivacyManager.MSG_TIMER_1M,
                ChatPrivacyManager.MSG_TIMER_5M,
                ChatPrivacyManager.MSG_TIMER_1H
        };
        long cur = pm.getMsgTimerMs();
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == cur) { checked = i; break; }
        final int[] sel = {checked};
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(delegate.getActivity())
                .setTitle("Message Timer")
                .setSingleChoiceItems(labels, checked, (d, w) -> sel[0] = w)
                .setPositiveButton("Set", (d, w) -> {
                    pm.setMsgTimerMs(values[sel[0]]);
                    Toast.makeText(delegate.getActivity(),
                            "Timer: " + labels[sel[0]], Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create());
    }

    public void showAutoDeleteDialog(ChatPrivacyManager pm) {
        String[] labels = {"Never", "After 7 days", "After 30 days", "After 90 days", "After 6 months"};
        long[] values = {
                ChatPrivacyManager.AUTO_DELETE_OFF,
                ChatPrivacyManager.AUTO_DELETE_7D,
                ChatPrivacyManager.AUTO_DELETE_30D,
                ChatPrivacyManager.AUTO_DELETE_90D,
                ChatPrivacyManager.AUTO_DELETE_180D
        };
        long cur = pm.getAutoDeleteDays();
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == cur) { checked = i; break; }
        final int[] sel = {checked};
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(delegate.getActivity())
                .setTitle("Auto-Delete Old Messages")
                .setSingleChoiceItems(labels, checked, (d, w) -> sel[0] = w)
                .setPositiveButton("Set", (d, w) -> {
                    pm.setAutoDeleteDays(values[sel[0]]);
                    Toast.makeText(delegate.getActivity(),
                            "Auto-delete: " + labels[sel[0]], Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create());
    }
}
