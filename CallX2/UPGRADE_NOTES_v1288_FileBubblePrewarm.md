# v1288 — File bubble
- Document name ellipsize is prewarmed on the IO thread (precomputeFileName).
- Warm path records a "not cached" result in FILE_MISS, so bind skips the duplicate check.
- Removed dead spinner/Picture caching code for the file card.
Not compiled or device-measured.
Verify with BubblePerfStats: A_FILE_TXT_MISS, A_FILE_CHECK_POST, A_FILE_DRAW.
