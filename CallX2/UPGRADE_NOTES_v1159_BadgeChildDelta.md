# v1159 - Badge listeners child-delta (MainActivity.java only)
- contacts/{me}: ValueEventListener -> ChildEventListener. Only the changed contact row is parsed; unread total/threads kept incrementally. Status listener sync + legacy story wiring run only when contact key set changes (debounced 40ms).
- statusSeen/{me}: ChildEventListener per owner; only that owner's seen-ids rebuilt. Single-value marker keeps "no badge until seen data loaded".
- userGroups/{me}: ChildEventListener; groupUnreadById updated per group, badge recomputed once per burst.
- Not done (need phone test / server): Reels always edge-to-edge, root-view pooling for Status/Calls, unreadCounts node.
