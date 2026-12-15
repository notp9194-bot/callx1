# v1437 - Release runtime crash
NoSuchFieldError: No field a of type C in class Lorg/json/JSONStringer (Firebase runloop).
Cause: org.json:json library copy got obfuscated by R8; device uses framework org.json.
Fix: removed org.json:json from feature-x & feature-youtube, global exclude in root build.gradle, keep rule in proguard-rules.pro.
