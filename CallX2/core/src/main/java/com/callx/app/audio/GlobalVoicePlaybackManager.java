package com.callx.app.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * WhatsApp-level persistent voice-note playback.
 *
 * ChatActivity's MessagePagingAdapter still owns the actual MediaPlayer
 * creation/prepare/E2E-decrypt logic for a chat-bubble voice note — this
 * class does NOT duplicate any of that. What it does is hold a SECOND,
 * app-scoped strong reference to whichever MediaPlayer is currently
 * playing (via {@link #notifyStarted}), plus a tiny metadata snapshot
 * (who, which chat, playing/paused). Because that reference lives here —
 * not inside the Activity/Adapter — the MediaPlayer object is never
 * garbage-collected or released just because ChatActivity is destroyed:
 * leaving the chat screen simply means the Activity drops ITS OWN copy of
 * the reference (see MessagePagingAdapter#onDetachedFromRecyclerView),
 * while this singleton keeps the audio playing.
 *
 * MainActivity listens via {@link Listener} and renders the small green
 * "mini player" strip above the toolbar (▶/❚❚, avatar, name, ✕) exactly
 * like WhatsApp's own voice-note-still-playing bar. Tapping ✕ or letting
 * the clip finish calls {@link #stopAndClear()}, which is the only path
 * that actually stops/releases the MediaPlayer.
 */
public final class GlobalVoicePlaybackManager {

    private static GlobalVoicePlaybackManager instance;

    public static synchronized GlobalVoicePlaybackManager getInstance() {
        if (instance == null) instance = new GlobalVoicePlaybackManager();
        return instance;
    }

    private GlobalVoicePlaybackManager() {}

    public interface Listener {
        /** New voice note became the active one (or metadata changed while active). */
        void onPlaybackStarted(String messageId, String chatId, String partnerUid,
                                String displayName, String avatarUrl, boolean outgoing);
        /** Same active message, just paused/resumed. */
        void onPlaybackToggled(String messageId, boolean playing);
        /** Active message finished, errored, or was explicitly stopped — nothing playing now. */
        void onPlaybackStopped(String messageId);
    }

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Looper mainLooper = Looper.getMainLooper();

    private MediaPlayer activePlayer;
    private String messageId;
    private String chatId;
    private String partnerUid;
    private String displayName;
    private String avatarUrl;
    private boolean outgoing;
    private boolean music;     // v1490: song (strip shows headphone badge + title instead of the voice mic)
    private long messageTs;    // v1490: timestamp of the playing message -> strip tap builds the Room cursor without a lookup
    private String title;      // v1490: song title (null for voice notes)
    private boolean group;   // v1489: playing from a GROUP chat -> chatId is the groupId, strip tap opens GroupChatActivity

    // PERF: mirrors activePlayer.isPlaying() so hot paths (mini player
    // re-renders on every onResume/tab-switch, plus any future per-frame
    // callers) never cross into a MediaPlayer binder/JNI call just to read
    // play state. Kept in lockstep by every call site that changes
    // playback state below — isPlaying() itself never touches activePlayer.
    private volatile boolean cachedPlaying;

    // ── v1270: audio focus ───────────────────────────────────────────────
    // Voice notes used to play over calls / music. Held only while a clip is audibly playing: requested right before
    // start()/resume, abandoned on pause / stop / completion. Transient loss (call ring, nav prompt) pauses and
    // auto-resumes on GAIN; a permanent loss (another media app) pauses for good; "can duck" lowers the volume.
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;      // API 26+
    private boolean hasFocus;
    private boolean pausedByFocusLoss;
    private boolean ducked;
    private boolean focusMusic;   // v1277: songs request MUSIC / permanent GAIN, voice notes keep SPEECH / GAIN_TRANSIENT

    /** v1277: call before {@link #requestFocus()}. A song must not use the transient speech request - other apps' music would be
     *  paused and then resumed on every play/pause of ours. A change of kind re-requests focus with the right attributes. */
    public void setFocusMusic(boolean music) {
        if (music == focusMusic) return;
        if (hasFocus) abandonFocus();   // uses the OLD request object, so it must run before the request is dropped
        focusMusic = music;
        focusRequest = null;
    }

    /** Adapter hands over an application context once; no focus handling until then. */
    public void attachContext(Context ctx) {
        if (audioManager != null || ctx == null) return;
        try { audioManager = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE); }
        catch (Throwable ignored) { }
    }

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        final MediaPlayer mp = activePlayer;
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                pausedByFocusLoss = false;
                pauseForFocus(mp);
                abandonFocus();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                pausedByFocusLoss = pauseForFocus(mp);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (mp != null && cachedPlaying) { try { mp.setVolume(0.2f, 0.2f); ducked = true; } catch (Exception ignored) { } }
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                if (ducked && mp != null) { try { mp.setVolume(1f, 1f); } catch (Exception ignored) { } }
                ducked = false;
                if (pausedByFocusLoss && mp != null && messageId != null) {
                    pausedByFocusLoss = false;
                    try { mp.start(); } catch (Exception e) { return; }
                    applyToggled(true, false);
                }
                break;
            default: break;
        }
    };

    /** @return true if a playing clip was paused. Keeps focus bookkeeping to the caller. */
    private boolean pauseForFocus(MediaPlayer mp) {
        if (mp == null || messageId == null || !cachedPlaying) return false;
        try { mp.pause(); } catch (Exception e) { return false; }
        applyToggled(false, false);
        return true;
    }

    /** Call right before start()/resume. Never blocks playback if the request is refused. */
    public void requestFocus() {
        final AudioManager am = audioManager;
        if (am == null || hasFocus) return;
        try {
            int r;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(focusMusic ? AudioManager.AUDIOFOCUS_GAIN : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(focusMusic ? AudioAttributes.CONTENT_TYPE_MUSIC : AudioAttributes.CONTENT_TYPE_SPEECH).build())
                            .setOnAudioFocusChangeListener(focusListener, mainHandler)
                            .build();
                }
                r = am.requestAudioFocus(focusRequest);
            } else {
                r = am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, focusMusic ? AudioManager.AUDIOFOCUS_GAIN : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
            }
            hasFocus = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (Throwable ignored) { }
    }

    private void abandonFocus() {
        pausedByFocusLoss = false;
        if (ducked) { ducked = false; }
        final AudioManager am = audioManager;
        if (am == null || !hasFocus) return;
        hasFocus = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) { if (focusRequest != null) am.abandonAudioFocusRequest(focusRequest); }
            else am.abandonAudioFocus(focusListener);
        } catch (Throwable ignored) { }
    }

    private static void releaseAsync(final MediaPlayer p) {
        try { p.setOnCompletionListener(null); p.setOnErrorListener(null); p.setOnPreparedListener(null); } catch (Throwable ignored) { }
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try { p.stop(); } catch (Exception ignored) { }
            try { p.release(); } catch (Exception ignored) { }
        });
    }

    /** Dispatches to every listener on the main thread, regardless of which thread the state change originated on (defensive — MediaPlayer callbacks are normally already on the main Looper, but this removes the assumption). */
    private void dispatchOnMain(Runnable r) {
        if (Looper.myLooper() == mainLooper) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        if (l != null) listeners.remove(l);
    }

    // ── State queried by the mini player / chat bubble UI ───────────────

    public boolean hasActiveMessage() {
        return messageId != null;
    }

    public boolean isActiveMessage(String mid) {
        return mid != null && mid.equals(messageId);
    }

    public boolean isPlaying() {
        // PERF: cached flag, not a MediaPlayer call — see cachedPlaying javadoc.
        return activePlayer != null && cachedPlaying;
    }

    public boolean isPlayingMessage(String mid) {
        return isActiveMessage(mid) && isPlaying();
    }

    public String getCurrentMessageId() { return messageId; }
    /** v1347: the live MediaPlayer, so a re-opened chat can take it over instead of starting a second one. */
    public MediaPlayer getActivePlayer() { return activePlayer; }
    public String getCurrentChatId()    { return chatId; }
    public String getCurrentPartnerUid(){ return partnerUid; }
    public String getDisplayName()      { return displayName; }
    public String getAvatarUrl()        { return avatarUrl; }
    public boolean isOutgoing()         { return outgoing; }
    public boolean isGroup()            { return group; }
    public boolean isMusic()            { return music; }
    public long getCurrentMessageTs()   { return messageTs; }
    public String getTitle()            { return title; }

    // ── Called by MessagePagingAdapter whenever ITS OWN MediaPlayer for a
    //    voice-note bubble starts/pauses/stops. See call sites in
    //    playAudioFromPath()/toggleAudio(). ──────────────────────────────

    /** A brand-new (or restarted) voice note began playing — takes over as the active one. */
    public void notifyStarted(MediaPlayer player, String messageId, String chatId, String partnerUid,
                               String displayName, String avatarUrl, boolean outgoing) {
        notifyStarted(player, messageId, chatId, partnerUid, displayName, avatarUrl, outgoing, false);
    }

    /** v1489: {@code group}=true -> {@code chatId} must be the groupId (partnerUid is null in groups). */
    public void notifyStarted(MediaPlayer player, String messageId, String chatId, String partnerUid,
                               String displayName, String avatarUrl, boolean outgoing, boolean group) {
        notifyStarted(player, messageId, chatId, partnerUid, displayName, avatarUrl, outgoing, group, false, 0L, null);
    }

    /** v1490: also records song flag / title / message timestamp for the mini-player strip. */
    public void notifyStarted(MediaPlayer player, String messageId, String chatId, String partnerUid,
                               String displayName, String avatarUrl, boolean outgoing, boolean group,
                               boolean music, long messageTs, String title) {
        // v1347: a DIFFERENT player was still active (song of a closed chat) -> silence it; before, only the reference was
        // replaced and the old clip kept sounding underneath the new one.
        final MediaPlayer old = this.activePlayer;
        if (old != null && old != player) releaseAsync(old);
        this.activePlayer = player;
        this.messageId = messageId;
        this.chatId = chatId;
        this.partnerUid = partnerUid;
        this.displayName = displayName;
        this.avatarUrl = avatarUrl;
        this.outgoing = outgoing;
        this.group = group;
        this.music = music;
        this.messageTs = messageTs;
        this.title = title;
        this.cachedPlaying = true;
        this.pausedByFocusLoss = false; this.ducked = false;   // v1270
        dispatchOnMain(() -> {
            for (Listener l : listeners) {
                l.onPlaybackStarted(messageId, chatId, partnerUid, displayName, avatarUrl, outgoing);
            }
        });
    }

    /** The active message was paused or resumed in place (same MediaPlayer, same message). */
    public void notifyToggled(String messageId, boolean playing) {
        if (!isActiveMessage(messageId)) return;
        applyToggled(playing, true);
    }

    private void applyToggled(boolean playing, boolean touchFocus) {
        final String mid = this.messageId;
        if (mid == null) return;
        this.cachedPlaying = playing;
        if (touchFocus) { if (playing) requestFocus(); else abandonFocus(); }
        dispatchOnMain(() -> {
            for (Listener l : listeners) l.onPlaybackToggled(mid, playing);
        });
    }

    /** The active message finished, errored, or was replaced — clears state, nothing playing now. */
    public void notifyStopped(String messageId) {
        if (!isActiveMessage(messageId)) return;
        String mid = this.messageId;
        this.activePlayer = null;
        this.messageId = null;
        this.chatId = null;
        this.partnerUid = null;
        this.displayName = null;
        this.avatarUrl = null;
        this.group = false;
        this.music = false; this.messageTs = 0L; this.title = null;
        this.cachedPlaying = false;
        abandonFocus();   // v1270
        dispatchOnMain(() -> {
            for (Listener l : listeners) l.onPlaybackStopped(mid);
        });
    }

    /**
     * Called by MessagePagingAdapter#onDetachedFromRecyclerView when the
     * chat screen is going away while a voice note is still mid-playback.
     * No-op on this class — the adapter simply drops its own local
     * `player` field reference without calling stop()/release(); this
     * singleton's separately-held reference (set in notifyStarted) is what
     * keeps the audio alive and controllable from the mini player. Kept as
     * a named call site purely for readability at the adapter's call site.
     */
    public void onChatScreenLeftWhilePlaying() { /* intentionally no-op */ }

    // ── Mini player controls (MainActivity) ──────────────────────────────

    /** Toggles play/pause on the currently active MediaPlayer (no-op if nothing active). */
    public void togglePlayPause() {
        if (activePlayer == null || messageId == null) return;
        try {
            // Single deliberate JNI call per user tap — not a hot path, so
            // querying the real MediaPlayer here (rather than cachedPlaying)
            // is correct and cheap; it's re-synced right after either way.
            if (activePlayer.isPlaying()) {
                activePlayer.pause();
                notifyToggled(messageId, false);
            } else {
                requestFocus();   // v1270
                activePlayer.start();
                notifyToggled(messageId, true);
            }
        } catch (Exception ignored) {}
    }

    /** Stops and releases the active MediaPlayer entirely, clears state, hides the mini player. */
    public void stopAndClear() {
        String mid = this.messageId;
        if (activePlayer != null) releaseAsync(activePlayer);   // v1347: stop()/release() are binder calls - never on the main thread
        activePlayer = null;
        this.messageId = null;
        this.chatId = null;
        this.partnerUid = null;
        this.displayName = null;
        this.avatarUrl = null;
        this.group = false;
        this.music = false; this.messageTs = 0L; this.title = null;
        this.cachedPlaying = false;
        abandonFocus();   // v1270
        if (mid != null) {
            dispatchOnMain(() -> {
                for (Listener l : listeners) l.onPlaybackStopped(mid);
            });
        }
    }
}
