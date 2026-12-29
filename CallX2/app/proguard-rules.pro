# ════════════════════════════════════════════════════════════════════
# CallX ProGuard / R8 Rules  (release build)
# ════════════════════════════════════════════════════════════════════

# ── App entry-points ─────────────────────────────────────────────
-keep class com.callx.app.CallxApp { *; }
-keep class com.callx.app.activities.** { *; }
-keep class com.callx.app.services.**   { *; }
-keep class com.callx.app.notifications.** { *; }
-keep class com.callx.app.workers.**   { *; }

# ── Data / Models (Firebase deserialization) ─────────────────────
-keep class com.callx.app.models.** { *; }
-keepclassmembers class com.callx.app.models.** { *; }

# ── Database (Room + SQLCipher) ──────────────────────────────────
-keep class com.callx.app.db.** { *; }
-keep class com.callx.app.db.entity.** { *; }
-keep class com.callx.app.db.dao.**    { *; }
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**
-keep class net.sqlcipher.** { *; }
-keep class net.sqlcipher.database.** { *; }
-dontwarn net.sqlcipher.**

# ── Cache layer ──────────────────────────────────────────────────
-keep class com.callx.app.cache.**      { *; }
-keep class com.callx.app.repository.** { *; }
-keep class com.callx.app.sync.**       { *; }

# ── Security / Privacy ──────────────────────────────────────────
-keep class com.callx.app.utils.SecurityManager { *; }
-keep class com.callx.app.utils.SecurityManager$LoginEvent { *; }
-keep class com.callx.app.utils.AppLockManager  { *; }
-keep class androidx.security.crypto.** { *; }
-dontwarn androidx.security.crypto.**
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**

# FIX [P4-4]: Do NOT add a blanket -keep for com.callx.app.utils.** here.
# Constants.java contains hardcoded config strings. Letting R8 rename the class
# in release builds adds an extra obscurity layer — reverse-engineers must find
# the renamed class before they can locate the strings.
# Only SecurityManager and AppLockManager need to be kept (they use reflection).

# ── Firebase ────────────────────────────────────────────────────
-keep class com.google.firebase.** { *; }
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.firebase.**
-dontwarn com.google.android.gms.**

# ── WebRTC (Stream) ─────────────────────────────────────────────
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-keep class io.getstream.** { *; }
-dontwarn io.getstream.**

# ── ExoPlayer / Media3 ──────────────────────────────────────────
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# ── CameraX ─────────────────────────────────────────────────────
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# ── Glide ───────────────────────────────────────────────────────
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule { <init>(...); }
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** { **[] $VALUES; public *; }
-keep class com.bumptech.glide.GeneratedAppGlideModuleImpl

# ── OkHttp / Okio ───────────────────────────────────────────────
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }

# ── Gson ────────────────────────────────────────────────────────
-keep class com.google.gson.** { *; }
-dontwarn com.google.gson.**
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod
-keepattributes InnerClasses

# ── Paging 3 / RxJava 3 ─────────────────────────────────────────
-keep class androidx.paging.** { *; }
-dontwarn androidx.paging.**
-keep class io.reactivex.rxjava3.** { *; }
-dontwarn io.reactivex.rxjava3.**

# ── Shimmer ─────────────────────────────────────────────────────
-keep class com.facebook.shimmer.** { *; }
-dontwarn com.facebook.shimmer.**

# ── WorkManager ─────────────────────────────────────────────────
-keep class androidx.work.** { *; }
-dontwarn androidx.work.**

# ── LiTr (video transcoding) ────────────────────────────────────
-keep class com.linkedin.android.litr.** { *; }
-dontwarn com.linkedin.android.litr.**

# ── Enum / Serializable / Parcelable ─────────────────────────────
-keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }
-keep class * implements java.io.Serializable { *; }
-keep class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# ── R8 full-mode: keep generic signatures ─────────────────────────
-keepattributes Signature
-keepattributes RuntimeVisibleAnnotations
-keepattributes RuntimeVisibleParameterAnnotations
-keepattributes RuntimeVisibleTypeAnnotations

# ── Debug info (keep line numbers for crash reports) ─────────────
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ── PDF tools (pdfbox-android) ───────────────────────────────────
-dontwarn com.gemalto.jp2.**
-dontwarn org.apache.pdfbox.**
-dontwarn com.tom_roush.pdfbox.**
-keep class com.tom_roush.pdfbox.pdmodel.font.** { *; }
-keep class com.tom_roush.pdfbox.filter.** { *; }
-keep class com.tom_roush.pdfbox.android.** { *; }
-keep class com.tom_roush.fontbox.** { *; }

# ── v1245: strip verbose/debug logging from release (call + its string-concat args). i/w/e are kept. ──
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# v1437: never obfuscate/rewrite org.json (Android framework provides it; mismatched copy crashed Firebase with NoSuchFieldError)
-keep class org.json.** { *; }
-dontwarn org.json.**

# v1439: Gson + R8 full mode — generic type info (List<ReelModel>) was stripped, so Gson returned LinkedTreeMap items
# -> "ClassCastException: LinkedTreeMap cannot be cast to ReelModel" (Reels tab). Keep the cache holder + TypeToken signatures.
-keep class com.callx.app.feed.ReelsFragment$FeedCache { *; }
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken
-keepattributes Signature,InnerClasses,EnclosingMethod

# v1444 FIX: chat (feature-chat) reaches the Reels peek player ONLY via reflection (ReelSharePeekBridge: Class.forName +
# getMethod + a java.lang.reflect.Proxy for $Callback). Without these rules R8 renames/strips them in release builds and
# tapping a reel card in chat silently did nothing.
-keep class com.callx.app.profile.ReelPeekPreviewController { public <init>(...); public *; }
-keep interface com.callx.app.profile.ReelPeekPreviewController$Callback { *; }

# ── v1472: Firebase RTDB models that live OUTSIDE com.callx.app.models ──────────────────
# DataSnapshot.getValue(X.class) builds X by reflection (no-arg constructor + field/getter NAMES). R8 was
# stripping the constructor / renaming the fields of these, giving
# "DatabaseException: Class q3.j does not define a no-argument constructor" in release builds.
-keep class com.callx.app.library.WatchHistoryItem { *; }
-keep class com.callx.app.linkeddevice.PairingSession { *; }
-keep class com.callx.app.linkeddevice.LinkedDevice { *; }
-keep class com.callx.app.admin.model.** { *; }
-keep class com.callx.app.music.SoundDetailActivity$ReelThumbItem { *; }
-keep class com.callx.app.social.ReelRemixModel { *; }
-keep class com.callx.app.broadcast.BroadcastMessage { *; }
-keep class com.callx.app.broadcast.BroadcastList { *; }
# Safety net for any other class read via getValue(): never strip a public no-arg constructor in app code.
-keepclassmembers class com.callx.app.** { public <init>(); }

# ── v1473: CallxApp preloads these by name (Class.forName). R8 renamed them -> ClassNotFoundException
# ("chat/chats class preload skipped") so the cold-start preload was a silent no-op. Keep the NAMES only.
-keepnames class com.callx.app.conversation.MessagePagingAdapter
-keepnames class com.callx.app.conversation.canvas.**
-keepnames class com.callx.app.chat.performance.FastFlingRecyclerView
-keepnames class com.callx.app.chat.ui.**
-keepnames class com.callx.app.adapters.ViewPagerAdapter
-keepnames class com.callx.app.chatlist.**
-keepnames class com.callx.app.databinding.ActivityMainBinding
-keepnames class com.callx.app.activities.MainActivity
-keepnames class com.callx.app.conversation.ChatActivity

# v1473: channel screens (own module) — keep Activity names stable for stack traces / intents
-keepnames class com.callx.app.channel.**

# Passkey (Credential Manager)
-if class androidx.credentials.CredentialManager
-keep class androidx.credentials.playservices.** { *; }
