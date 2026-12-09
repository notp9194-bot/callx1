# v1277 - Song/voice bubble: debounced touch-prepare, coalesced presence writes, correct audio-focus type, Perfetto sections
Files: MessagePagingAdapter.java, canvas/MessageBubbleCanvasView.java, canvas/OnBubbleClickListener.java,
       controllers/ChatPlaybackPresenceController.java, core/.../audio/GlobalVoicePlaybackManager.java

#1 Touch-down prepare: onAudioPlayDown now schedules prepareClipOnTouch 50 ms later; MOVE past touch slop / CANCEL / UP
   calls the new OnBubbleClickListener.onAudioPlayCancel() -> pending prepare dropped. A scroll that starts on a song bubble
   no longer runs dropNextClip() + new MediaPlayer. Also cancelled in onDetachedFromRecyclerView.
#2 Presence: ChatPlaybackPresenceController coalesces on a main Handler. Start/switch written after 250 ms, pause after 1 s
   (pause->resume of same clip = 0 RTDB ops). onDisconnect().removeValue() armed once per controller (cancelled in release()).
#3 Audio focus: GlobalVoicePlaybackManager.setFocusMusic(boolean). Songs: CONTENT_TYPE_MUSIC + AUDIOFOCUS_GAIN; voice notes keep
   SPEECH + GAIN_TRANSIENT. Kind change re-requests focus. Adapter sets it before both requestFocus() call sites.
#4 Prepare-ahead candidate: after the first tap, the kind the user tapped LAST (song / voice) wins over "voice always wins".
#5 Trace sections: AudioBind#bookkeeping, AudioTap#toggle, AudioTap#prepared (Perfetto / systrace).
#6 Parked player TTL: 30 s on DeviceTier.isLowRamDevice, 120 s otherwise.

Not compiled/profiled here (brace/paren balance only). Test: scroll past song bubbles with finger starting on the play zone;
tap song / voice; pause->resume within 1 s (partner badge must not flicker); play song while other app plays music; tap song then voice.
