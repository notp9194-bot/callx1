# v1436 - Release build fix

## Error 1 (R8)
`:app:minifyReleaseWithR8 FAILED` - "Unable to parse rule at line N from ART profile" (startup-prof.txt)
R8 dex-startup-optimization wildcard (`*`, `**`) rules support nahi karta. 20 wildcard lines hata di
(ChatsFragment.onCreateView ko exact signature se replace kiya). File: app/src/main/baselineProfiles/startup-prof.txt

## Error 2 (signing)
`:admin:packageRelease` - "Failed to read key from store callx_release.jks: Tag number over 30 is not supported"
KEYSTORE_BASE64 secret empty/invalid tha. CI ab keystore ko keytool se validate karta hai, invalid ho to debug keystore se sign.
