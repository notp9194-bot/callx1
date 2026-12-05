# v955 — Chat input bar: auto-expand (SINGLE/MULTI), 10-line cap, full-screen editor

Applies to 1:1 and group chat (both use `ChatInputBarContainer` via activity_chat.xml).

## Behaviour
1. **Single line**: unchanged — `[view-once] [text] [attach/camera/mic|send]` in one row.
2. **First line full / Enter pressed**: capsule switches to MULTI — text on top (full width), controls in a
   bottom row (view-once left, icons right). Existing `CapsuleRevealAnimator` spring-reveals the growth.
   Switching back to SINGLE only when the text is empty or one line fitting the single-row width with a 10%
   margin (hysteresis — no flip-flop on the boundary).
3. **Up to 10 lines** (`et_message` maxLines 4 -> 10, `ChatInputBarContainer.MAX_CAPSULE_LINES`); beyond that the
   EditText scrolls inside.
4. **More than 10 lines**: `btn_expand_editor` appears in the bottom row, left of the mic/send icons.
5. **Full-screen editor** (`ChatFullEditorDialog`, `dialog_chat_full_editor.xml`): big typing area, collapse icon
   top-right, send button bottom-right above the keyboard. Collapse / back = text copied back into the capsule.
   Send = text copied back + the capsule's normal send click (`ChatIconBarView.triggerSend()`), so reply, mentions,
   encryption, "send as .txt" prompt, max-length check etc. all behave exactly like the normal send.

## Performance
- No TextWatcher, no ConstraintLayout/LayoutTransition: mode is decided inside the container's existing
  `onMeasure` from the EditText's own Layout; the extra measure pass only happens on the frame where the mode flips.
- Expand button visibility is touched only when the >10-line threshold is crossed.
- Dialog is built lazily on first open and cached; text is synced only on open/close (zero per-keystroke cost).
- Dialog is dismissed in `onDetachedFromWindow` (no window leak).

## Files
- feature-chat/.../chat/ui/ChatInputBarContainer.java (modes, expand button, editor hook)
- feature-chat/.../chat/ui/ChatFullEditorDialog.java (new)
- feature-chat/.../chat/ui/ChatIconBarView.java (`triggerSend()`, `getAccentColor()`)
- res/layout/activity_chat.xml (maxLines 10, `btn_expand_editor`)
- res/layout/dialog_chat_full_editor.xml, res/values/chat_full_editor_styles.xml,
  res/drawable/ic_input_expand|ic_input_collapse|ic_input_arrow_up|bg_full_editor_send (new)

## Notes / limits
- The full-screen editor copies **plain text**; the blue @mention colour span is re-applied by the mention
  controller on the next mention, not carried through the editor.
- Not build-tested here (no Gradle/SDK): brace/XML parse check only.
  Verify: type until line 1 fills -> capsule expands with icons at the bottom; delete back -> returns to one row;
  paste 11+ lines -> expand icon shows; open editor -> type -> collapse (text back in capsule) / send (message sent,
  capsule cleared); reply bar + recording + view-once still fine in both modes; group chat same; rotate/night mode.
