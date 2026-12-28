# v1596 scroll perf
- 1:1 and group chat: no HARDWARE layer on the message list while scrolling.
- Extra layout space: 0.55 screen until first scroll, then 1.0 (low memory: 0.40 -> 0.55).
- Pool for hot row types: 24 -> 32 (low-RAM unchanged: 10).
Not compile-checked.
