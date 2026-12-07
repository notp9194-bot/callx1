# v1160 - Header lite
- activity_main.xml: AppBarLayout -> plain vertical LinearLayout (same id app_bar_layout); 4dp elevation shadow removed, 1px divider added.
- Header icon buttons: bounded circular ripple (bg_header_btn_ripple) instead of borderless; android:tint -> app:tint.
- Notif badge: GONE -> INVISIBLE (XML + MainActivity.updateNotifBadge), no relayout on show/hide.
- CallxApp: removed AppBarLayout from class preload list.
- Kept: setSupportActionBar/Toolbar (3-dot overflow menu needs it); toolbar nesting not flattened (layout risk without device test).
