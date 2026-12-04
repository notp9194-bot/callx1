# v1045 — Reel Upload: premium iOS-style UI

Screens restyled (white UI, purple accent, rounded cards, same navigation pattern everywhere):
- `activity_reel_upload.xml` — 4-step wizard: centered nav title, numbered stepper (current / done / upcoming),
  Video|Photos segmented control, dashed "Tap to select video" zone, pill quality chips, caption card with counter,
  Music card, full-width option pills (Audience / Duet / Stitch / Remix), Details list card with colored icon tiles,
  bottom action area: Next → / Post Reel + Back.
- `activity_reel_scheduler.xml` + `item_scheduled_reel.xml` — Select Date / Select Time cards, Done button.
- `activity_reel_trending_audio.xml` + `item_trending_audio*.xml` — "Music" picker: search pill, underline tabs, genre pills, rounded rows with purple play button.

Reuse: every icon is an existing `ic_*` drawable (no new icons). New files are only tiny shape/color resources
(`bg_ios_*`, `selector_ios_chip`, `colors_ios.xml` day+night, `styles_ios.xml`) because existing backgrounds are pink-gradient.

Safe by design: all old view IDs kept; no upload / compression / Firebase logic touched.
Java edits are UI-wiring only (stepper states, nav buttons, segmented toggle, audio card look, chip colors).
Small fixes while there: back arrow now steps back through the wizard; whole "Duet Series" row is tappable;
"Sounds" tab underline now clears when switching tabs.

Not changed: ReelEditorActivity (separate screen). Video Quality stays as chips on Step 1.
Not compiled here (no Android SDK) — please build once and run Steps 1→4 + Music + Schedule.
