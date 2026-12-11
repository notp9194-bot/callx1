# v1388 — Chat mic/send bar: open-path cleanup (on top of v1387)
1. cv_record_lock (MaterialCardView + elevation + stroke + tinted ImageView, GONE until a mic press) was inflated on EVERY chat/group open.
   Now a ViewStub (stub_record_lock -> layout_record_lock.xml, inflatedId cv_record_lock). ChatMediaController / GroupChatActivity cache the card+icon in fields
   (no findViewById per drag event); ChatNightModeRefresher refreshes it only if it was inflated.
2. Recording-bar prewarm: the ~35-node layout_recording_bar (+ lock card) is now inflated on a BACKGROUND thread (AsyncStubInflater, AsyncLayoutInflater+AppCompat factory)
   and only swapped in on the main thread (same index / LayoutParams / inflatedId, added GONE). Sync ViewStub path stays as fallback; the race is resolved on the main thread.
   GroupChatActivity used to inflate it unconditionally on the main thread at EVERY open; it is now gated on "user ever recorded" like the 1:1 chat.
   OnInflateListener lambda bodies moved to onRecordingBarInflated() so both paths bind identically.
3. RecordingPreviewController: removed its own always-on Firebase ValueEventListener on chatRecording/{chat}/{partner} (ChatPresenceController already observes the same node
   through ChatPresenceRepo) - presence now forwards the boolean (setPartnerRecordingListener). init() builds no DatabaseReference (ourWaveRef/partnerWaveRef resolved lazily).
   The rvMessages OnScrollListener exists only while a partner waveform is live (attach in attachWaveListener, detach in detachWaveListener) - before: attached on every open, forever.
   onScreenResumed no longer needs the get() round-trip (state is kept current by the presence observer).
4. VoiceUsePrefs: "uses_voice_record" cached in a static (was getSharedPreferences+getBoolean every open, twice per recording start).
5. ChatInputPrewarm (CallxApp, background thread): 5 ChatIconBarView icons into IconTintCache + voice flag, so the first chat open of a process is 5 cache hits instead of 5 vector tint+draw passes on the UI thread.
NOT verified on device (no Android SDK in the sandbox): please run ChatOpen + first mic press (1:1 and group) and the partner-recording waveform once.
