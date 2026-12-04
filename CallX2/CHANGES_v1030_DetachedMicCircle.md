# v1030 — chat input bar: mic/send circle detached from the capsule (WhatsApp / modern-messenger layout)

Before: mic/send was a 34dp circle INSIDE the capsule. Now:
1. The circle hangs off the capsule's right edge (8dp gap), diameter = the capsule's single-row height (so it is exactly as thick
   as the capsule). While the text wraps to several lines / a reply row shows, the capsule grows upward and the circle stays
   bottom-right at that same size.
2. Circle colour follows the SENT-bubble colour: ChatIconBarView.accentFor() = user-picked sent bubble colour
   (BubbleColorStore.bubbleColor(true, ...)), else the previous accent (FollowButtonStyler.primaryColor). Re-applied on chat
   open (ChatThemeController / GroupChatActivity), when the bubble colour changes (applyBubbleColorChangeIfAny in ChatActivity
   and GroupChatActivity) and on day/night refresh (ChatNightModeRefresher). The mic/send glyph is tinted with
   BubbleColorStore.readableOn(accent) so it stays readable on light bubble colours.
3. Implementation (kept to ONE view for all touch/animation logic — API unchanged, 80+ call sites untouched):
   - ChatIconBarView: mic rect = detached circle; attach/camera/schedule keep their slots inside the capsule; new
     getDetachedExtraPx()/setMicDiameterPx(); circle radius + glyph drawing use the real circle size.
   - ChatInputBarContainer: paints the capsule itself (bg_chat_input_capsule, stops short of the circle; full width while the
     recording bar is up), derives the circle diameter from the text line height (no extra layout pass), lays the icon bar
     flush right / bottom-aligned, and lays text/controls inside the capsule-side width only.
   - activity_chat.xml: capsule `android:background` removed (container draws it); ChatNightModeRefresher recolours through the container.
Not compiled/run here. Test: empty / one-line / multi-line text, reply row, voice-record press-hold-lock-cancel (gesture zones follow
getMicBoundsInView), blocked chat (mic hidden -> capsule full width), day/night toggle, change sent-bubble colour in settings
(circle recolours live), very light + very dark bubble colours (glyph contrast), group chat, tablet/large font sizes.
Not included: the "background strip behind the input bar" idea (pros/cons only was requested).

## v1031 — input bar perf pass
- ChatInputBarContainer: capsule drawable bounds are synced once per layout pass (only when changed) in syncCapsuleBounds();
  onDraw just draws — no setBounds/invalidate work in the draw path.
- Reviewed and deliberately NOT changed (already fine): ChatIconBarView.setHasText -> applySendState is already guarded
  (no requestLayout when unchanged); getMicBoundsInView() is only called from excludeDragZoneFromSystemGestures (rare, not per
  gesture frame); container onMeasure already measures text once per pass in the steady state (narrow in single-row, wide in
  multi-row, second pass only on a mode flip, with hysteresis); accentFor()/ensureLoaded is a flag check (CallxApp preloads it).
Not compiled/run here.

## v1032 — first mic press no longer inflates the recording bar in-gesture
- ChatMediaController.prewarmRecordingBar() (+ same in GroupChatActivity): on the first main-thread idle after the chat is up,
  inflates the recording-bar ViewStub and sets it GONE (ChatInputBarContainer ignores a GONE recording child; beginRecording()
  makes it visible exactly as before). Skipped if the screen is finishing / a recording already started. Cost moves from the
  first mic press (inside the gesture) to idle time after open (~8 views + 2 custom waveform views, a few ms).
- Baseline profile: ChatIconBarView, ChatInputBarContainer, waveform views, mic/recording methods of ChatMediaController.
- Reviewed, nothing to change: RecordingWaveformView already uses a primitive ring buffer + postInvalidateOnAnimation.
Not compiled/run here. Test: open chat -> first mic press-hold (no hitch, bar fades in as before), lock/cancel/send, chat open
time (idle handler shouldn't be visible), blocked chat, group chat, rotate before first press.
