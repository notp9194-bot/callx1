# CallX release R8 rules.
# Library-wide -keep rules are gone: AndroidX, Firebase, GMS, Room, WorkManager ship their own consumer rules.

-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# App: names stay (Class.forName, WorkManager, prefs); unused code can still be removed and optimized.
-keepnames class com.callx.app.** { *; }
# Firebase/Gson read and write these members by name.
-keepclassmembers class com.callx.app.** {
    <fields>;
    public <init>();
    public *** get*();
    public *** is*();
    public void set*(***);
}

# Classes built by reflection (getValue / Gson)
-keep class com.callx.app.models.** { *; }
-keep class com.callx.app.db.entity.** { *; }
-keep class com.callx.app.admin.model.** { *; }
-keep class com.callx.app.broadcast.BroadcastList { *; }
-keep class com.callx.app.broadcast.BroadcastMessage { *; }
-keep class com.callx.app.cache.CacheStats { *; }
-keep class com.callx.app.cache.LastMessagesDiskCache$Envelope { *; }
-keep class com.callx.app.feed.ReelsFragment$FeedCache { *; }
-keep class com.callx.app.library.WatchHistoryItem { *; }
-keep class com.callx.app.linkeddevice.LinkedDevice { *; }
-keep class com.callx.app.linkeddevice.PairingSession { *; }
-keep class com.callx.app.music.SoundDetailActivity$ReelThumbItem { *; }
-keep class com.callx.app.social.ReelRemixModel { *; }
-keep class com.callx.app.cache.CacheAnalytics$* { <fields>; <init>(...); }
-keep class com.callx.app.cache.LastMessagesDiskCache$* { <fields>; <init>(...); }

# Classes looked up by name (string literals in code)
-keep class com.callx.app.activities.AccountMenuActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.AllContactsActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.AllMediaLinksDocsActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.ContactsActivity { public <init>(...); public *; }
-keep class com.callx.app.activities.CrashReportActivity { public <init>(...); public *; }
-keep class com.callx.app.activities.JoinGroupActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.LinkDeviceQrActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.MainActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.MediaViewerActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.PrivacySecurityActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.ProfileActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.SearchActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.SpecialRequestPopupActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.activities.UserProfileActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.adapters.ViewPagerAdapter { public <init>(...); public static <methods>; }
-keep class com.callx.app.call.CallActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.camera.ReelCameraActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.channel.ChannelJoinActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.channel.ChannelViewerActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.channel.YouTubeChannelActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.chat.linkeddevice.LinkedDevicesActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.chat.performance.FastFlingRecyclerView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chat.ui.ChatDisplayModeBottomSheet { public <init>(...); public *; }
-keep class com.callx.app.chat.ui.ChatIconBarView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chat.ui.ChatInputBarContainer { public <init>(...); public static <methods>; }
-keep class com.callx.app.chat.ui.GifAwareEditText { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.ChatListAdapter { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.ChatListLayoutManager { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.ChatListTextPrecompute { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.ChatRowPrewarmPool { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.ChatSnapshotCache { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.ChatsFragment { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatListCallButtonsView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatListLastMessageView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatListNameTimeView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatListStoryRingView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatListUnreadBadgeView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatRowAvatarView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatRowContentView { public <init>(...); public static <methods>; }
-keep class com.callx.app.chatlist.canvas.ChatRowMetaView { public <init>(...); public static <methods>; }
-keep class com.callx.app.compose.NewStatusActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.ChatActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.MessagePagingAdapter { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.canvas.EmojiBurstCanvasView { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.canvas.LiveTypingCanvasView { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.canvas.MessageBubbleCanvasView { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.canvas.TypingStripCanvasView { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.canvas.WatchingBannerCanvasView { public <init>(...); public static <methods>; }
-keep class com.callx.app.conversation.controllers.MediaEditActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.editor.ReelAudioMixerActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.editor.ReelEditorActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.editor.ReelPhotoEditorActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.editor.ReelPhotoMusicTrimActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.feed.XActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.game.GameActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.group.GroupCallActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.group.GroupChatActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.group.GroupInfoActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.highlights.CreateHighlightActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.highlights.StatusHighlightsActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.hub.GamesHubActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.media.crop.MediaCropActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.music.ReelTrendingAudioActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.music.SoundDetailSheetFragment { public <init>(...); public *; }
-keep class com.callx.app.notifications.ReelNotificationsActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.player.SingleReelPlayerActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.profile.ReelPeekPreviewController { public <init>(...); public static <methods>; }
-keep class com.callx.app.profile.ReelUserProfileSheet { public <init>(...); public *; }
-keep class com.callx.app.profile.UserReelsActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.profile.XProfileSheet { public <init>(...); public *; }
-keep class com.callx.app.search.XHashtagActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.services.NotificationActionReceiver { public <init>(...); public static <methods>; }
-keep class com.callx.app.smallwindow.SmallWindowService { public <init>(...); public *; }
-keep class com.callx.app.upload.ReelLocationTagActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.utils.StatusNotificationHelper { public <init>(...); public *; }
-keep class com.callx.app.viewer.AddYoursChainActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.viewer.StatusViewerActivity { public <init>(...); public static <methods>; }
-keep class com.callx.app.profile.ReelPeekPreviewController { public *; }
-keep interface com.callx.app.profile.ReelPeekPreviewController$Callback { *; }

# Library fields read by reflection
-keepclassmembers class androidx.recyclerview.widget.RecyclerView { <fields>; }
-keepclassmembers class androidx.recyclerview.widget.RecyclerView$* { <fields>; }
-keepclassmembers class com.bumptech.glide.Glide { *** memoryCache; }

# ── Database (Room + SQLCipher) ──────────────────────────────────
-keep class net.sqlcipher.** { *; }
-dontwarn net.sqlcipher.**

# Tink (security-crypto): kept, a mistake here loses encrypted data
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**

# WebRTC (JNI)
-keep class org.webrtc.** { *; }
-keep class io.getstream.** { *; }
-dontwarn org.webrtc.**
-dontwarn io.getstream.**

# ── Glide ───────────────────────────────────────────────────────
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule { <init>(...); }
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** { **[] $VALUES; public *; }
-keep class com.bumptech.glide.GeneratedAppGlideModuleImpl

# Gson
-keepclassmembers,allowobfuscation class * { @com.google.gson.annotations.SerializedName <fields>; }
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken
-keep class * extends com.google.gson.TypeAdapter

# Enum / Serializable / Parcelable
-keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}
-keepclassmembers class * implements android.os.Parcelable { public static final ** CREATOR; }

-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**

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

# org.json comes from the Android framework
-keep class org.json.** { *; }
-dontwarn org.json.**

# Passkey (Credential Manager)
-if class androidx.credentials.CredentialManager
-keep class androidx.credentials.playservices.** { *; }
