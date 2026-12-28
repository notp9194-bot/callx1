# v1567 — Wallpaper vs theme re-apply
- applyScreenTheme() repainted the chat root; unchanged wallpaper path returned early.
- Effect: hidden full-screen overdraw under photo wallpaper; solid colour wallpaper painted over.
- WallpaperApplier.reassertRootBackground() restores the root state (1:1 and group).
- Not built or device-tested.
