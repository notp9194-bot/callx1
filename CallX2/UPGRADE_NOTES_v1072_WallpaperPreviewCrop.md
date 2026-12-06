# v1072 — Wallpaper: sahi crop + shared preview screen + fast load

## Problem
- Gallery image wallpaper blind centre-crop hota tha (`override(720,720)` + `centerCrop`) -> square decode, low-res, lambi photo ka bada hissa kat jata tha.
- Image set karte hi seedha scope dialog; preview / bubble colour dekhne ka koi tareeka nahi.

## Ab kya hota hai
1. Gallery se image pick -> `BubblePreviewActivity` **wallpaper mode** me khulta hai (bubble-colour wala hi preview screen reuse).
2. Wallpaper full-bleed peeche, uske upar wahi sample chat (`BubblePreviewCanvasView`, compact). Drag = move, pinch = zoom, double-tap = reset. Frame screen-aspect ka hai, jo dikhta hai wahi chat me aata hai.
3. Neeche panel: `Wallpaper | Send bubble | Receive bubble` tabs. Same swatch grids + Custom HSV picker, undo/redo/reset upar. This chat / All chats chips bhi yahin.
4. **Ek Apply**: wallpaper + (changed) bubble colours dono save.
5. Solid colour wallpaper bhi isi preview screen se jata hai.

## Performance
- Apply par framed region ek baar bg thread me render hoke screen-size JPEG (q88) me `files/chat_wallpapers/` me save. Chat sirf yeh chhoti local file decode karta hai (no gallery-URI permission loss, no runtime crop).
- Preview decode: bounds -> power-of-two inSampleSize (max ~1.3x screen long side) + EXIF rotation, bg thread.
- `WallpaperApplier` (1:1 + group dono ka single painter): unchanged value = sirf tag compare; baked file par `DiskCacheStrategy.NONE`; `dontAnimate()` (no crossfade); Apply par Glide memory-cache `preload`.
- Purani baked file replace/clear par delete (storage leak nahi). Purane content:// wallpapers chalte rahenge (ab real screen size par decode).
- Chat/Group `onResume` par wallpaper re-apply (preview se wapas aate hi dikhe), unchanged ho to free.
- "All chats" chunne par is chat ka apna override hata diya jata hai, taki turant dikhe.

## Files
- core: `ChatWallpaperManager` (baked-file lifecycle), `ChatWallpaperColorPicker.pick()`, new `WallpaperBitmapUtil`
- feature-chat: `BubblePreviewActivity` (wallpaper mode), new `WallpaperCropView`, new `chat/ui/WallpaperApplier`, `BubblePreviewCanvasView.setCompact()`, `ChatThemeController`, `ChatActivity`, `GroupChatActivity`
