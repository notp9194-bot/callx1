package com.callx.app.conversation.canvas;

/**
 * Click/interaction callback used by {@link MessageBubbleCanvasView} — every
 * tappable region on any bubble type reports through this single listener,
 * set via {@code MessageBubbleCanvasView.setOnBubbleClickListener()}.
 *
 * Extracted verbatim from MessageBubbleCanvasView (feature-based file split,
 * no behavior change).
 */
public interface OnBubbleClickListener {

    void onBubbleClick();
    void onBubbleLongClick();
    /** Returns true if a link at (x,y) was hit and handled — caller should not treat as a normal click. */
    default boolean onLinkClick(String url) { return false; }
    /** Tapped the reply-preview strip — caller should scroll/jump to the quoted message. */
    default void onReplyPreviewClick() {}
    /** Tapped the image itself (media bubbles only) — caller should open the full-screen media viewer. */
    default void onImageClick() {}
    /** Tapped the single-media download gate pill (setMediaDownloadGate) while idle (not yet downloading) —
     *  caller should start the manual download and drive setMediaDownloadProgress() as it reports progress. */
    default void onMediaDownloadClick() {}
    /** Tapped the pill of a single-media bubble that is UPLOADING and cancelable (setMediaUploadCancelable) —
     *  caller should cancel that upload; the bubble then flips to the failed/"Tap to retry" gate. */
    default void onMediaCancelClick() {}
    /** Tapped cell `index` inside a media-group grid (bindMediaGroup only) — caller should open the gallery viewer at that index. */
    default void onMediaCellClick(int index) {}
    /** Tapped the master "Download N photos" pill on a RECEIVED group — caller should start every pending cell's download (view has already dismissed the pill locally). */
    default void onGroupDownloadAllClick() {}
    /** Tapped an individual still-pending cell directly (gate already dismissed) — caller should start that one cell's download. */
    default void onGroupCellDownloadClick(int index) {}
    /** Tapped a cell of a SENT group whose upload failed (setGroupUploadState state 2) — caller should
     *  retry the failed items of that group. */
    default void onGroupCellRetryClick(int index) {}
    /** Tapped the reaction badge — caller should open the reaction-details/picker sheet (same as ll_reactions' click listener on the legacy path). */
    default void onReactionsClick() {}
    /** Tapped the play/pause button on an audio bubble (bindAudio only) — caller should toggle MediaPlayer playback for this message. */
    default void onAudioPlayPauseClick() {}
    /** v1271 PERF: finger just went DOWN on an idle audio bubble's play zone - the tap's UP follows ~60-120 ms later. */
    default void onAudioPlayDown() {}
    /** v1277 PERF: the touch that started with onAudioPlayDown turned into a scroll / drag / cancel (or ended) - drop the pending prepare-on-touch. */
    default void onAudioPlayCancel() {}
    /** Feature: Voice Caption on Photo (Canvas). Tapped the play/pause badge overlaid on an image
     *  bubble that also carries an attached voice note (setVoiceCaption only) — caller should
     *  toggle MediaPlayer playback for this message's voiceUrl, same as onAudioPlayPauseClick does
     *  for a standalone audio bubble. */
    default void onVoiceCaptionPlayPauseClick() {}

    /** Tapped the speed chip on a voice-caption-on-photo badge (bindMedia
     *  with voiceUrl set only) — caller should cycle playback speed the
     *  same way the standalone audio bubble's btnAudioSpeed chip does. */
    default void onVoiceCaptionSpeedClick() {}
    /** Feature: Save-audio button on a voice-caption-on-photo badge (setVoiceCaption with voiceUrl set only) —
     *  caller should download/decrypt just the attached voice clip and save it to the device (independently
     *  of saving the photo itself), same pattern as MediaViewerActivity's Save-to-gallery for the image/video. */
    default void onVoiceCaptionDownloadClick() {}
    /** Dragged/tapped the waveform on an audio bubble (bindAudio only) — fraction is 0..1 of the track; caller should seek MediaPlayer to it. The view already updated its own progress bar optimistically. */
    default void onAudioSeek(float fraction) {}
    /** Tapped the playback-speed pill on an audio bubble (only visible while it plays) — caller cycles 1x -> 1.5x -> 2x -> 0.5x and applies it to the MediaPlayer. */
    default void onAudioSpeedClick() {}
    /** v1349: song bubble loop toggle. */
    default void onAudioLoopClick() {}
    /** Tapped the "View Contact" row on a contact card (bindContact only) — caller should open the system Contacts app / dialer for this contact's phone number, same as the legacy btnViewContact click listener. */
    default void onContactViewClick() {}
    /** Tapped the "Open in Maps" row on a location card (bindLocation only) — caller should launch a maps app (or geo: intent) for this location's coordinates, same as the legacy btnOpenMaps click listener. */
    default void onLocationOpenMapsClick() {}
    /** Tapped a GIF thumbnail — caller should open the full-screen GIF viewer / start GIF playback. */
    default void onGifClick() {}
    /** Tapped the ⬇ download button on an uncached file bubble — caller should start the file download. */
    default void onFileDownloadClick() {}
    /** Tapped the ⬗ open button on a cached file bubble — caller should open the file via FileProvider. */
    default void onFileOpenClick() {}
    default void onPollOptionClick(int optionIndex) {}
    /** Tapped the "✏️ edited" tag inside the footer timestamp — caller should show the edit-history sheet for this message. */
    default void onEditedTagClick() {}
    /** Tapped a view-once bubble (bindViewOnce only). Fires for every variant — the caller should
     *  ignore it for VIEW_ONCE_WAITING/VIEW_ONCE_EXPIRED (mirrors the legacy path's null click
     *  listener on those two states) and open the view-once viewer only for VIEW_ONCE_RECEIVED. */
    default void onViewOnceClick() {}
    /** Tapped a shared reel card (v1362: was long-press) — caller should show
     *  the existing Reels mini-player without navigating away from chat. */
    default void onReelPeekPreview(android.view.View sourceView) {}
    /** v1360: finger rested on a reel card (before the long-press fires) - warm the reel record. */
    default void onReelPeekPrefetch(boolean withBytes) {}
    /** Tapped a "watched your reel" / "seen your status" system bubble (bindSeenBubble only) —
     *  caller should open the reel or the status viewer, same as the legacy tap listeners on
     *  ll_bubble/fl_reel_seen_thumb / fl_status_seen_thumb (whole card and thumbnail both open it). */
    default void onSeenBubbleClick() {}
    /** Tapped the quick-forward icon button that sits just outside the bubble
     *  (setQuickForwardVisible only) — caller should forward this message,
     *  same as the legacy btn_quick_forward click listener. */
    default void onForwardClick() {}
    /** v1451: the quick-forward tap just started its neon animation (the forward itself fires at its end, 1.6 s later):
     *  caller can warm the forward target list during the animation. */
    default void onForwardTapStart() {}

    /** Feature: Group sender-avatar tap. Tapped the WhatsApp-style 20dp
     *  sender-avatar circle beside a received group bubble (setGroupSender
     *  + setGroupSenderAvatarBitmap only, avatar-tail bubble of the run) —
     *  caller should open the full-screen avatar viewer for that sender. */
    default void onGroupSenderAvatarClick() {}
    /** Feature: Group sender-avatar long-press. Long-pressed the same
     *  20dp sender-avatar circle described above — caller should insert an
     *  "@Name " mention for that sender into the compose box. */
    default void onGroupSenderAvatarLongClick() {}

    /** Group sender-NAME row tap (the name label at the top of a received group bubble).
     *  Return true if handled (opens the same member sheet as the avatar tap); return
     *  false to let the tap fall through to the normal bubble click (e.g. multi-select). */
    default boolean onGroupSenderNameClick() { return false; }

    /** Feature: "Seen by" avatar strip tap. Tapped the small overlapping reader
     *  circles under one of MY sent group bubbles (setSeenBy only) — caller
     *  should open the readers list (GroupReadByActivity) for this message. */
    default void onSeenByClick() {}

    /** Feature: poll-voters strip tap. Tapped the small voter avatars in a group poll's
     *  "N votes" footer (setPollVoters only — never shown for anonymous polls) — caller
     *  should show who voted for which option. */
    default void onPollVotersClick() {}
}
