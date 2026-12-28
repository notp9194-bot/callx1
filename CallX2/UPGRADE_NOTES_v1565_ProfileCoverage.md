# v1565 — Baseline profile coverage
- app/src/main/baseline-prof.txt: rules for 20 chat open/scroll classes that had none.
- CallXBaselineProfileGenerator.kt: wrong view IDs fixed (et_message, nav_status, nav_calls, rv_calls) and Groups journey now uses the filter chip.
- Not changed: send button and search journeys (still no-op), other benchmark files.
- Not built or measured. Run: ./gradlew :macrobenchmark:generateBaselineProfile
