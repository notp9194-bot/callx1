# v1580 — Album grid cache

- Default (240dp) and caption-widened album grids are cached separately in MessageBubbleCanvasView;
  recomputed only when cells, width or density change.
- Removed the `new int[2]` allocations in the album measure path.
- Layout output is unchanged. Not compile-checked with Gradle.
