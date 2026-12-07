# v1138 — GroupWatchingController compile fix

CI error: `GroupWatchingController.java:179: variable delegate might not have been initialized`
(`:feature-chat:compileDebugJavaWithJavac` FAILED).

Cause: `viewingFlush` (a field-initializer lambda, added in v1132) read the blank-final field `delegate`
directly. Field initializers run before the constructor body assigns `delegate`, so javac's definite-assignment
check rejects it.

Fix: lambda now calls a private `currentPagingAdapter()` helper, which reads `delegate` at run-time. No behaviour change.
