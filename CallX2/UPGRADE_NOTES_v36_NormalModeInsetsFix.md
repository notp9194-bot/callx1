# v36 — Normal display mode: header / input bar under system bars

Cause: on Android 11+, exitImmersive() skipped clearing the legacy LAYOUT_* flags set by enterImmersive(),
so content stayed laid out under the status and navigation bars.

Fix: clear only those bits in exitImmersive() (core/.../ImmersiveModeUtils.java).

Includes all v34 and v35 changes.

Test: first-launch chooser -> Normal; Full screen -> Normal from the menu; 1:1 and group chat; keyboard open in Normal mode.

Not compiled or device-tested (no Android SDK here).
