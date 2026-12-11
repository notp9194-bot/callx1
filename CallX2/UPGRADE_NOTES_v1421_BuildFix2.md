# v1421 — compile fix
AttachSheetController (pre-existing, not from v1417-v1419): the `lifecycleObserver` lambda field initializer read the blank final field
`activity` -> javac "variable activity might not have been initialized". The lambda is now created in the constructor right after
`this.activity = activity` (same behaviour).
