# v1510
NOT built with Gradle / not device-tested.
- New MyStatusActivity (feed package): opens from the My-status tile only when 2+ live statuses; 1 status still opens the viewer.
- No Firebase read/listener, no new drawables for icons (reuses status tab icons/FABs), one flat RecyclerView.
- Rules: firebase_rules_FINAL_v827.json (validators only).
