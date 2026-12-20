# v1487 - baseline profile refresh for the reply feature (on top of v1486)

Not built here (no Gradle). Only app/src/main/baseline-prof.txt changed.

- Added rules for classes created in v1483-v1486: InputStackListSync, ReplyThumbLoader, ReplyBarLayout$*, ReplyPreviewBinder$Cached, SwipeReplyHandler$* (anonymous prefetchRun etc.).
- Removed the 12 rules of the deleted ReplyBarView.
- For a MEASURED profile regenerate on a device: ./gradlew :macrobenchmark:generateBaselineProfile (these are hand-written rules).

Checked, no change needed: onCreate already defers via deferredTasks (300/600ms) + lazy controllers + idle handlers; paging/Glide/adapter already tuned; the 3 block listeners watch 3 different Firebase paths (blocks/me/partner, permaBlocked/me/partner, permaBlocked/partner/me) so they cannot become one parent listener without a data-model change.
