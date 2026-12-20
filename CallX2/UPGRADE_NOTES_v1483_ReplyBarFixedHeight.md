# v1483 — Reply bar: FIXED HEIGHT + flat layout (swipe-reply jump fix)

Bug: text / image / audio / file swipe-reply pe reply card ki height alag banti thi (1-3 lines, match_parent thumb,
type-icon row) -> capsule upar-niche hota tha, retarget pe jump (shrink instant), E2E thumb late aane pe re-wrap.

| Change | Effect |
|---|---|
| `ReplyBarLayout` ab apni height khud fix karta hai (`HEIGHT_DP`=56dp, font-scale ke saath) | har type pe same capsule height, retarget = sirf content swap |
| Layout flat: sab views direct `ReplyBarLayout` ke bacche (pehle 3 nested LinearLayout) | single-pass custom `onMeasure/onLayout`, double-measure khatam |
| Type icon = `tv_reply_bar_text` ka compound drawable (ImageView + row LinearLayout hata) | 3 views kam |
| Thumb 56dp square, type se pehle reserve (`Preview.reserveThumb`) | E2E thumb baad me aaye to layout/text wrap nahi hilta |
| Thumb decode size = `ReplyBarLayout.heightPx(ctx)` (prefetch + load same) | arm-time prefetch ab exact Glide cache hit |
| Icon drawable ConstantState cache (res+colour) | retarget pe vector inflate nahi |
| Typed msgs (icon wale) 1 line, plain text 2 lines | height fixed rehte hue clean look |

Files: `layout_chat_reply_preview.xml`, `ReplyBarLayout.java`, `ReplyPreviewBinder.java`, `values/ids_reply_bar.xml` (new).
Removed ids: `iv_reply_bar_type`, `ll_reply_bar_texts` (sirf internal use thi). 1:1 + group dono same binder use karte hain.
`app` module me in files ki duplicate copy nahi hai (check ki).
