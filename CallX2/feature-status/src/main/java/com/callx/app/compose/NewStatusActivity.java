package com.callx.app.compose;
import com.callx.app.utils.AlertDialogStyler;
import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.*;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import androidx.activity.result.*;
import androidx.activity.result.contract.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.*;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.resource.bitmap.CenterCrop;
import com.bumptech.glide.request.RequestOptions;
import com.callx.app.status.R;
import com.callx.app.status.databinding.ActivityNewStatusBinding;
import com.callx.app.models.StatusItem;
import com.callx.app.utils.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import java.util.*;
import com.callx.app.privacy.StatusPrivacyBottomSheet;
import com.callx.app.utils.StatusCustomExpiryHelper;
import com.callx.app.utils.StatusLinkPreviewHelper;
import com.callx.app.utils.StatusMentionHelper;
import com.callx.app.utils.StatusNotificationHelper;
import com.callx.app.utils.StatusPrivacyManager;
import com.callx.app.stickers.StatusStickerPickerSheet;
import com.callx.app.stickers.StatusStickerOverlayView;
import com.callx.app.viewer.StatusAudioFocusHelper;
import com.callx.app.viewer.StatusMusicClip;
import com.google.android.material.bottomsheet.BottomSheetDialog;
/**
 * NewStatusActivity v29 — Story gestures protected from parent scroll interception.
 *
 * ORIGINAL features:
 *   ✅ Text status + 10 bg color presets + font styles
 *   ✅ Image status (gallery pick) + caption
 *   ✅ Video status (gallery pick) + caption
 *   ✅ Privacy mode selector
 *   ✅ Upload progress display + draft save
 *
 * v25 features:
 *   ✅ Camera capture (photo + video) — direct capture without gallery
 *   ✅ Link preview — type/paste URL → OG card preview
 *   ✅ GIF / Sticker via URL input (extensible to Giphy)
 *   ✅ Custom expiry timer — 1h/3h/6h/12h/24h/48h/72h
 *   ✅ Close Friends toggle (post only to close friends list)
 *   ✅ @mention support in text and caption
 *   ✅ Gradient background for text statuses
 *   ✅ Text alignment options (left/center/right)
 *   ✅ Font size slider
 *   ✅ Privacy bottom sheet (full selector with contact picker)
 *   ✅ Image/Video compression with progress
 *   ✅ Cloudinary upload with retry
 *   ✅ Character counter (700 max)
 *
 * NEW v26 features — Interactive Stickers for Status/Stories:
 *   ✅ 🎵 Music Sticker   — show song + artist + animated equaliser bars
 *   ✅ ⏳ Countdown Timer — live ticking countdown card to any future date
 *   ✅ 🧠 Quiz Sticker    — multiple-choice question with one correct answer
 *   ✅ 💬 Question Box    — open-ended question box for viewer replies
 *   ✅ Stickers draggable on the status preview
 *   ✅ Long-press sticker to remove it
 *   ✅ Multiple stickers supported simultaneously
 *   ✅ Sticker JSON serialized and stored with the status post
 *
 * v29 story editor:
 *   ✅ 9:16 live canvas with a blurred/dimmed copy behind the sharp photo
 *   ✅ Stable full-canvas pinch/drag, pinch-centre anchoring and no lift jump
 *   ✅ Locks parent scrolling while photo gestures are active
 *   ✅ Pinch/drag transforms baked into the uploaded photo
 *   ✅ Right-side story tools for text, stickers/music, effects, mentions,
 *      drawing, gallery save, AI label and reset/clear actions
 */
public class NewStatusActivity extends AppCompatActivity {

    /** Extra: sticker JSON to auto-attach on open (used by the ➕ Add Yours chain flow). */
    public static final String EXTRA_PREFILL_STICKER_JSON = "prefillStickerJson";
    /** Extra: optional toast message to show once the prefilled sticker is attached. */
    public static final String EXTRA_PREFILL_TOAST = "prefillToast";
    /** v738: photo-slot template to start from (StatusItem.templateJson) + the original's stickersJson (music/text). */
    public static final String EXTRA_TEMPLATE_JSON = "templateJson";
    /** v773: opened from Create Template — the poster fills the boxes with sample photos and the status is saved AS the template (no "used from" credit, no use counted). */
    public static final String EXTRA_CREATE_TEMPLATE = "createTemplate";
    public static final String EXTRA_TEMPLATE_STICKERS_JSON = "templateStickersJson";
    /** v740: who owns the template being used (attribution + "N used" counter). */
    public static final String EXTRA_TEMPLATE_FROM_UID = "templateFromUid", EXTRA_TEMPLATE_FROM_ID = "templateFromId", EXTRA_TEMPLATE_FROM_NAME = "templateFromName";
    private static final String PREFS_DRAFT = "status_draft";
    private static final String KEY_DRAFT   = "draft_text";
    private static final String KEY_DRAFT_STICKERS = "draft_stickers";   // v651: JSON array, z-order, incl. lock
    private static final String KEY_DRAFT_SELECTED = "draft_selected";   // v651: index inside that array (-1 = none)
    private boolean draftCleared;                                        // posted / scheduled → onPause must not re-save
    private static final int[] BG_COLORS = {
        0xFF6200EE, 0xFF03DAC5, 0xFFE53935, 0xFF43A047,
        0xFF1E88E5, 0xFFFF6F00, 0xFF8E24AA, 0xFF00ACC1,
        0xFF6D4C41, 0xFF263238
    };
    private static final int[] TEXT_COLORS_FOR_BG = {
        0xFFFFFFFF, 0xFF000000, 0xFFFFFFFF, 0xFFFFFFFF,
        0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF,
        0xFFFFFFFF, 0xFFFFFFFF
    };
    private ActivityNewStatusBinding binding;
    private Uri    pickedImage, pickedVideo, cameraImageUri;
    private int    selectedBgColor   = BG_COLORS[0];
    private int    selectedTextColor = TEXT_COLORS_FOR_BG[0];
    private String selectedFontStyle  = "default";
    private String selectedPrivacy    = StatusPrivacyManager.PRIVACY_CONTACTS;
    private Set<String> privacyUids   = new HashSet<>();
    private int    selectedExpiryHours = 24;
    private boolean isCloseFriends    = false;
    private String  selectedTextAlign  = "center";
    /** Whether viewers may repost this status to their own story (mirrors WA "Allow sharing"). Default: on. */
    private boolean allowSharing      = true;
    // Per-story creator control for the level-stabilizer (see
    // StorySpinViewController). OPT-IN, default OFF: only a story where the
    // creator explicitly flips this toggle on gets the stabilizer — every
    // other story stays off, and it's never carried into Highlights either
    // (StatusViewerActivity forces it off in highlight mode regardless).
    private boolean stabilizerEnabled = false;
    /** Custom avatar-ring color/mode for this status (picked via the same
     *  HighlightRingColorPickerBottomSheet used for Highlight albums).
     *  Null = use the app's default seen/unseen ring. */
    private String  selectedRingColor = null;
    private String  selectedRingMode  = null;
    // ── Scheduling (v27) ────────────────────────────────────────────────
    // > 0 when the user picked "Schedule" instead of posting immediately —
    // read once by saveStatus()/saveBatchStatus() and reset after use.
    private long    pendingScheduledAt = 0;
    // Link preview state
    private String detectedLinkUrl;
    private StatusLinkPreviewHelper.LinkPreview fetchedPreview;
    private ActivityResultLauncher<String>  imagePicker;
    private ActivityResultLauncher<String>  videoPicker;
    private ActivityResultLauncher<Uri>     cameraCapture;
    private ActivityResultLauncher<String>  cameraVideoCapture;
    // NEW: launches feature-reels' ReelCameraActivity (the same rich camera
    // used by the Reels tab's + / Create button — filters, effects, speed,
    // stickers, text, trending audio) and receives the finished video back.
    // Launched via class-name Intent (no compile dependency — feature-status
    // cannot depend on feature-reels since feature-reels already depends on
    // feature-status).
    private ActivityResultLauncher<Intent>  reelCameraLauncher;
    // Result of the full-screen editor opened from the attach-sheet's "Edit"
    // action — see showStatusAddSheet()'s onMediaEdit callback.
    private ActivityResultLauncher<Intent>  statusMediaEditLauncher;
    // NEW: caption typed in the attach sheet before tapping "Edit" on a
    // single picked video — reelCameraLauncher/handleReelCameraResult is
    // shared with the plain camera flow (which has no preset caption), so
    // this is only non-null while a pencil-edit-video round-trip through
    // ReelEditorActivity is in flight; handleReelCameraResult consumes and
    // clears it once used as a fallback for the editor's own text overlay.
    private String pendingSingleVideoEditCaption;
    /**
     * ✅ FIX: ReelEditorActivity's Thumbnail tool let the person pick a custom
     * cover frame (RESULT_THUMB_PATH → a real PNG already saved to disk), but
     * this screen always regenerated its own first-frame thumbnail on upload
     * regardless — the pick was accepted in the editor UI and then silently
     * thrown away. Carries the picked file from handleReelCameraResult()
     * through to uploadAndSave(); cleared in showVideoPreview()/discardMedia()
     * so a later unrelated video pick can't accidentally reuse a stale one.
     */
    private java.io.File pendingCustomThumbnailFile;
    // v216: Layout picker result launcher — receives selected URIs + layout style.
    private ActivityResultLauncher<Intent>  layoutPickerLauncher;
    // v237: Receives the result of editing the flattened layout collage in
    // MediaEditActivity — see openLayoutEditor()/its registration below.
    // Kept completely separate from statusMediaEditLauncher (which still
    // serves the plain multi-select attach-sheet "N separate photos" flow
    // via postStatusBatch) so the single-collage layout flow can never
    // accidentally get routed into the batch poster, and so a single
    // composed collage can never turn back into N individual photos.
    private ActivityResultLauncher<Intent>  layoutMediaEditLauncher;

    // ── v732: media layers (strip with "+") + location pill ───────────────
    /** Sticker-engine type of a photo added on top of the current media via the strip's "+" tile. */
    private static final String TYPE_PHOTO_LAYER = "photo_layer";
    private static final int MAX_PHOTO_LAYERS = 8;
    /** v744: template = collage of 2..4 photos (base + up to 3 boxes). More boxes are too much for a viewer to fill. */
    private static final int MAX_TEMPLATE_PHOTOS = 4;
    /** Picks extra photos that land ON TOP of the current media (adjustable layers). */
    private ActivityResultLauncher<String> layerPicker;
    // ── v738 photo-slot templates ──
    private ActivityResultLauncher<String> slotPicker;
    private boolean templateMode;                 // opened from "Use this template"
    private boolean createTemplateMode;           // v773: templateMode machinery, but the result is a NEW template (see EXTRA_CREATE_TEMPLATE)
    // v746: template text / music stay EXACTLY where the poster put them (centre ratios, re-applied on any re-layout)
    // until the viewer moves / scales / rotates that sticker himself (gesture commit drops its anchor).
    private final java.util.HashMap<StatusStickerOverlayView, float[]> templateAnchors = new java.util.HashMap<>(); // {cx, cy} 0..1
    private StatusStickerOverlayView lastAddedSticker;
    private boolean templateAnchorFrameListener;
    private boolean templateTextRestored, templateTextHintShown; // v745: poster's text came along → tell the viewer it is editable
    private String tplRestoredText = null;        // v763: poster's editable text exactly as restored (to spot "posted untouched")
    private boolean tplTextPostConfirmed;         // v763: viewer confirmed posting the poster's text as is
    private boolean makeTemplate;                 // poster toggled "Make template" on this status
    // v750: box shapes / frames, locked or placeholder text, per-slot style on the viewer side
    private final java.util.HashMap<StatusStickerOverlayView, TemplateBoxStyle> layerStyle = new java.util.HashMap<>(); // poster: style of each added photo layer
    private final java.util.HashMap<StatusStickerOverlayView, Bitmap> layerSrcBmp = new java.util.HashMap<>();          // poster: original bitmap, to re-render on a style change
    private final java.util.HashMap<StatusStickerOverlayView, TemplateBoxStyle> slotStyle = new java.util.HashMap<>(); // viewer: style of each template box
    private int templateTextMode;                 // poster: 0 editable, 1 locked, 2 placeholder (saved as "tm")
    private int templateCategory = -1;           // v765: poster's category tag (index into TemplateCategory.KEYS, -1 = none; saved as "cat")
    private int tplTextMode;                      // viewer: the poster's "tm"
    private boolean tplTextPending;               // viewer: placeholder text not replaced yet → Post stays disabled
    private String tplPlaceholderText = "";
    private StatusStickerOverlayView pendingSlot; // slot the picker was opened for
    // v751: smart fit (face-aware crop) + "auto-fill from recent photos"
    private final java.util.HashSet<StatusStickerOverlayView> slotAuto = new java.util.HashSet<>(); // crop still auto (viewer has not adjusted it)
    private java.util.concurrent.ExecutorService tplExec;                                           // face detection / recents query (off main thread)
    private ActivityResultLauncher<String> autoFillPermLauncher;
    private int templateTries;
    private final java.util.ArrayList<StatusStickerOverlayView> templateSlots = new java.util.ArrayList<>();
    private final java.util.HashMap<StatusStickerOverlayView, android.animation.ObjectAnimator> slotPulse = new java.util.HashMap<>();
    private boolean templatePickerAutoOpened;
    private final java.util.HashSet<StatusStickerOverlayView> filledSlots = new java.util.HashSet<>();
    private final java.util.HashMap<StatusStickerOverlayView, Bitmap> slotSrc = new java.util.HashMap<>();
    // v768: VIDEO boxes (templateJson slot "k":"video")
    private final java.util.HashMap<StatusStickerOverlayView, TemplateSpec.Slot> layerSpec = new java.util.HashMap<>(); // poster: kind/duration of each added box
    private final java.util.HashMap<StatusStickerOverlayView, TemplateSpec.Slot> slotSpec = new java.util.HashMap<>();  // viewer: kind/duration of each template box
    // v774: MULTI-SCENE template — every box belongs to one scene; only the current scene's boxes are visible (the rest INVISIBLE, still laid out)
    private final java.util.HashMap<StatusStickerOverlayView, Integer> sceneOf = new java.util.HashMap<>();
    private int sceneCount = 1, curScene = 0;
    private static final class VideoPick { String path; long clipMs, trimMs; int boxMs; }
    private final java.util.HashMap<StatusStickerOverlayView, VideoPick> slotVideo = new java.util.HashMap<>();         // viewer: chosen clip per video box
    private ActivityResultLauncher<String> slotVideoPicker;
    private final java.util.concurrent.atomic.AtomicBoolean tplCancel = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.ArrayList<View> snapshotHideExtra = new java.util.ArrayList<>(); // views hidden for ONE canvas snapshot (video boxes)
    private static final int[] BOX_MS = {2000, 3000, 4000, 5000, 8000, 10000};
    private final java.util.HashMap<StatusStickerOverlayView, float[]> slotXform = new java.util.HashMap<>(); // {zoom, cx, cy} (cx/cy = window centre as 0..1 of the photo)
    // v742: base photo saved in fit/blur mode → the viewer's WHOLE photo is contained in the base region (no crop)
    private final java.util.HashSet<StatusStickerOverlayView> fitSlots = new java.util.HashSet<>();
    private final java.util.HashMap<StatusStickerOverlayView, float[]> slotRegion = new java.util.HashMap<>(); // {w, h} px of the box at creation
    private final java.util.HashMap<StatusStickerOverlayView, float[]> slotCenter = new java.util.HashMap<>(); // {cx, cy} fractions of the canvas
    /** Result of feature-reels' ReelLocationTagActivity (launched by class name — no module dependency). */
    private ActivityResultLauncher<Intent> locationPickerLauncher;
    /** Every photo layer ever added this session (kept after delete so undo can revive it); source Uri for its strip thumbnail. */
    private final java.util.LinkedHashMap<StatusStickerOverlayView, Uri> photoLayers = new java.util.LinkedHashMap<>();
    private String selectedLocationName = null;
    private double selectedLocationLat = 0d, selectedLocationLng = 0d;

    /** FrameLayout that holds the status preview + sticker overlays */
    private android.widget.FrameLayout stickerOverlayFrame;
    /** Instagram-style editor state for a picked photo. */
    private ImageView editorBlurBackground;
    private LinearLayout editorToolRail;
    private View mediaGestureOverlay;
    private StatusDrawOverlayView drawingOverlay;
    private TextView editorTextOverlay;
    /** v650: the text layer lives inside a sticker-engine wrapper (type "text") → same snap/undo/handle/lock/trash as stickers. */
    private StatusStickerOverlayView editorTextSticker;
    /** Sticker that was selected right BEFORE the current touch began (tap on an already-selected text = edit). */
    private StatusStickerOverlayView touchPrevSelected;
    private TextView editorAiLabel;
    private Uri editorMediaUri;
    private float editorMediaScale = 1f;
    private StorySafeAreaView editorSafeArea;      // dotted "what the viewer will cover" guide
    private boolean editorSafeAreaPinned;           // rail "Guide" toggle keeps it on

    private boolean editorPhotoMode;
    private boolean editorDrawMode;
    // v587: draw toolbar state
    private LinearLayout editorDrawBar;
    private TextView editorDrawIcon;
    private TextView editorUndoBtn, editorRedoBtn, editorEraserBtn;
    private final java.util.ArrayList<GradientDrawable> editorSwatchBgs = new java.util.ArrayList<>();
    private final java.util.ArrayList<TextView> editorSizeBtns = new java.util.ArrayList<>();
    private static final int[] DRAW_COLORS = {0xFFFFFFFF, 0xFF000000, 0xFFFF3B30,
            0xFFFFCC00, 0xFF34C759, 0xFF0A84FF, 0xFFFF2D92};
    private static final int[] DRAW_SIZES_DP = {3, 6, 12};
    private int editorDrawColorIdx = 0, editorDrawSizeIdx = 1;
    private boolean editorAiLabelEnabled;
    private boolean preserveStoryOverlaysOnNextPhoto;
    private ActivityResultLauncher<String> legacySavePermissionLauncher;
    /** JSON array of all added sticker configs (serialised for post metadata) */
    private final java.util.List<String> addedStickerJsons = new java.util.ArrayList<>();
    /** Small/Medium/Large size-control row shown above whichever sticker was last tapped */
    private LinearLayout stickerSizeBar;
    private com.callx.app.stickers.StatusStickerOverlayView selectedSticker;

    /** Reel-style three-step status composer state. */
    private int wizardStep = 0;
    /** Short step name shown in tv_step_name, next to the "Step X of Y" pill
     *  (all-caps via android:textAllCaps, so plain-case names are given here)
     *  — same pattern as Reel Editor / Reel Upload / Reel Photo Editor. */
    private static final String[] STEP_NAMES = {"Create", "Edit", "Publish"};
    private android.animation.ObjectAnimator activeStepRingSpin;
    /**
     * True only while a video picked on the Create step is being sent through
     * the "Advance Editing" round trip (ReelEditorActivity → its own
     * MediaEditActivity fallback). Set right before launching that intent and
     * consumed the moment the result lands back on the preview — see
     * btn_advance_editing's click listener and showSinglePickedPreview().
     * Kept separate from pendingSingleVideoEditCaption (which the attach
     * sheet's pencil-edit action also uses) so a normal pencil-edit round
     * trip never accidentally jumps the wizard to the Edit step.
     */
    private boolean pendingAdvanceEditWizardJump = false;

    /** Cropped / baked photo temps (cache/media_crop, cache/media_edit_out) are never deleted elsewhere.
     *  Age-based (>24h) so an in-progress draft's files are untouched; runs off the main thread. */
    private void purgeStaleEditTemps() {
        final java.io.File cache = getCacheDir();
        com.callx.app.utils.StatusBg.IO.execute(() -> {
            final long cutoff = System.currentTimeMillis() - 24L * 3_600_000L;
            for (String dir : new String[]{"media_crop", "media_edit_out"}) {
                java.io.File[] fs = new java.io.File(cache, dir).listFiles();
                if (fs == null) continue;
                for (java.io.File f : fs) { try { if (f.isFile() && f.lastModified() < cutoff) f.delete(); } catch (Exception ignored) {} }
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Warm the attach sheet (inflate + recents + thumbnails) once the first frame is up, off the tap path.
        getWindow().getDecorView().post(this::prewarmStatusAttachSheet);
        purgeStaleEditTemps();
        binding = ActivityNewStatusBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        setupToolbar();
        setupMediaPickers();
        setupCameraCapture();
        legacySavePermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (granted) saveEditorPreviewToGallery();
                    else toast(R.string.ns_toast_gallery_permission_denied);
                });
        // v751: "Auto-fill" pill needs read access to recent photos
        autoFillPermLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (granted || hasImageReadAccess()) runAutoFill();
                    else toast(R.string.ns_tpl_perm_photos);
                });
        // v543: @username suggestions under the status text + caption boxes
        try { com.callx.app.utils.MentionUi.attachAutocomplete(binding.etText); } catch (Exception ignored) {}
        try { if (binding.etCaption != null) com.callx.app.utils.MentionUi.attachAutocomplete(binding.etCaption); } catch (Exception ignored) {}
        reelCameraLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                this::handleReelCameraResult);
        statusMediaEditLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> handleMediaEditActivityResult(result.getResultCode(), result.getData()));
        musicReeditAdjustLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> onMusicReeditAdjustResult(result.getResultCode(), result.getData()));
        musicReeditMixLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> onMusicReeditMixResult(result.getResultCode(), result.getData()));
        layerPicker = registerForActivityResult(
                new ActivityResultContracts.GetMultipleContents(), uris -> {
                    if (uris == null) return;
                    for (Uri u : uris) addPhotoLayer(u);
                });
        slotPicker = registerForActivityResult(
                new ActivityResultContracts.GetMultipleContents(), uris -> {
                    final StatusStickerOverlayView target = pendingSlot;
                    pendingSlot = null;
                    if (uris == null || uris.isEmpty() || target == null) return;
                    // v739: first photo → the tapped box, the rest → the other EMPTY boxes in order (one pick fills all)
                    final java.util.ArrayList<StatusStickerOverlayView> empties = new java.util.ArrayList<>();
                    for (StatusStickerOverlayView sv : templateSlots)
                        if (sv != target && sv.getParent() == stickerOverlayFrame && !filledSlots.contains(sv) && !isVideoSlot(sv)) empties.add(sv);
                    fillTemplateSlot(target, uris.get(0));
                    for (int i = 1; i < uris.size() && i - 1 < empties.size(); i++)
                        fillTemplateSlot(empties.get(i - 1), uris.get(i));
                });
        slotVideoPicker = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            final StatusStickerOverlayView target = pendingSlot;
            pendingSlot = null;
            if (uri == null || target == null) return;
            importVideoForSlot(target, uri);
        });
        locationPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> onLocationPicked(result.getResultCode(), result.getData()));
        setupBgColorPicker();
        setupFontStylePicker();
        setupPrivacyButton();
        setupExpiryButton();
        setupDisplayDurationButton();
        setupCloseFriendsToggle();
        setupAllowSharingToggle();
        setupStabilizerToggle();
        setupRingColorButton();
        setupTextAlignButtons();
        setupTextInput();
        setupStickerOverlayFrame();
        setupMediaLayerStrip();
        setupWizard();
        // v216: Layout picker launcher — receives URIs + layoutStyle from StatusLayoutPickerActivity.
        //
        // BUG FIX (the original root cause of "layout badal ke ek-ek photo ho
        // jata hai / N photos = N status posts"): this used to forward the
        // picked URIs straight into MediaEditActivity — a generic per-photo
        // swipe editor with zero concept of a collage. That's exactly why
        // the arranged layout visibly fell apart into individual swipeable
        // photos the instant this screen opened, why the pinch/zoom/pan
        // arrangement never made it into the post (MediaEditActivity strips
        // it and hands back brand-new baked file:// Uris that don't match
        // the original Uris the arrangement was keyed by), and why the flow
        // through a screen built for "edit N separate photos" was
        // fundamentally the wrong detour for "post one collage".
        //
        // v237: the fix is NOT to skip MediaEditActivity — the person wants
        // to be able to edit the chosen layout too. The fix is to flatten
        // the collage FIRST (StatusLayoutComposer, WYSIWYG with the arrange
        // screen since it also takes the pinch/zoom/pan data) so there is
        // exactly ONE baked image file, and only THEN send that single file
        // into MediaEditActivity as a one-item list (see openLayoutEditor()
        // below). Because MediaEditActivity only ever sees one item:
        //   - there is nothing left for it to swipe between → the layout
        //     can never visibly fall apart into individual photos again,
        //   - its own "delete" action already refuses to delete the last
        //     remaining item, so the collage can't be discarded down to zero
        //     images either,
        //   - it can only ever return that same one edited image back out,
        //     so post() still only ever uploads ONE file.
        // The edited collage is then routed into the exact same pickedImage
        // + showImagePreview() pipeline every normal single-photo status
        // already uses, exactly as before — caption, privacy, stickers and
        // the existing Post button all just keep working unchanged.
        layoutPickerLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) return;
                    java.util.ArrayList<String> uriStrings = result.getData().getStringArrayListExtra(
                            StatusLayoutPickerActivity.EXTRA_RESULT_URIS);
                    if (uriStrings == null || uriStrings.isEmpty()) return;
                    int layoutStyle = result.getData().getIntExtra(
                            StatusLayoutPickerActivity.EXTRA_RESULT_LAYOUT,
                            StatusLayoutPreviewView.STYLE_GRID_2X2);
                    float[] scales = result.getData().getFloatArrayExtra(StatusLayoutPickerActivity.EXTRA_RESULT_SCALE);
                    float[] panXs  = result.getData().getFloatArrayExtra(StatusLayoutPickerActivity.EXTRA_RESULT_PAN_X);
                    float[] panYs  = result.getData().getFloatArrayExtra(StatusLayoutPickerActivity.EXTRA_RESULT_PAN_Y);

                    java.util.List<Uri> uris = new java.util.ArrayList<>();
                    for (String s : uriStrings) uris.add(Uri.parse(s));

                    setPosting(true);
                    setHint("Creating layout…");
                    com.callx.app.utils.StatusBg.IO.execute(() -> {
                        try {
                            java.io.File composed = StatusLayoutComposer.compose(
                                    this, uris, layoutStyle, scales, panXs, panYs);
                            Uri composedUri = androidx.core.content.FileProvider.getUriForFile(
                                    this, getPackageName() + ".fileprovider", composed);
                            runOnUiThread(() -> {
                                setPosting(false);
                                openLayoutEditor(composedUri);
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> {
                                setPosting(false);
                                toast(getString(R.string.ns_toast_failed_to_build_layout, e.getMessage()));
                            });
                        }
                    });
                });
        // v237: MediaEditActivity result for the single flattened layout
        // collage — see openLayoutEditor(). Always exactly one URI in/out,
        // so this never touches postStatusBatch: it drops the (possibly
        // edited) collage into the normal single-image preview instead,
        // same as every other single-photo status.
        layoutMediaEditLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) return;
                    java.util.ArrayList<String> uriStrings = result.getData().getStringArrayListExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.RESULT_URIS);
                    if (uriStrings == null || uriStrings.isEmpty()) return;
                    // Only one item was ever sent in, and MediaEditActivity's own
                    // "delete" guard refuses to delete the last remaining item, so
                    // there will always be exactly one URI here — the edited (or
                    // untouched) layout collage, never split back into pieces.
                    Uri editedCollage = Uri.parse(uriStrings.get(0));
                    pickedImage = editedCollage;
                    pickedVideo = null;
                    showImagePreview(pickedImage);
                    String editedCaption = result.getData().getStringExtra(
                            com.callx.app.conversation.controllers.MediaEditActivity.RESULT_CAPTION);
                    if (editedCaption != null && !editedCaption.isEmpty() && binding.etCaption != null) {
                        binding.etCaption.setText(editedCaption);
                    }
                });
        restoreDraft();
        applyPrefillStickerIfAny();
        restoreDraftStickers();
        createTemplateMode = getIntent().getBooleanExtra(EXTRA_CREATE_TEMPLATE, false) && getIntent().hasExtra(EXTRA_TEMPLATE_JSON);
        if (getIntent().hasExtra(EXTRA_TEMPLATE_JSON)) binding.getRoot().post(this::applyTemplateIfAny); // after onCreate's showWizardStep(0)
        // v216: "Upload" button now opens the WhatsApp-style "Add status" sheet
        //       (Text / Music / Layout / Voice / AI Images + Recents grid) instead
        //       of the old plain Camera/Gallery alert dialog.
        binding.btnPickImage.setOnClickListener(v -> showStatusAddSheet());
        binding.btnPost.setOnClickListener(v -> post());
        // Long-press "Post" to schedule this status for later instead of
        // posting it immediately — mirrors the WhatsApp/Instagram pattern of
        // holding the send button for extra options.
        binding.btnPost.setOnLongClickListener(v -> { showScheduleDialog(); return true; });
        androidx.appcompat.widget.TooltipCompat.setTooltipText(binding.btnPost, "Hold to schedule for later");
        binding.btnDiscardMedia.setOnClickListener(v -> discardMedia());
        if (binding.btnAdvanceEditing != null) {
            binding.btnAdvanceEditing.setOnClickListener(v -> openAdvanceEditingForPickedMedia());
        }
        // GIF / Sticker button
        View btnGif = binding.getRoot().findViewWithTag("btn_gif");
        if (btnGif != null) btnGif.setOnClickListener(v -> showGifInputDialog());
        // ── NEW: Interactive Sticker picker button ────────────────────────
        View btnSticker = binding.getRoot().findViewWithTag("btn_add_sticker");
        if (btnSticker != null) btnSticker.setOnClickListener(v -> openStickerPicker());
    }

    // ── Reel-style status wizard ─────────────────────────────────────────

    /**
     * Keeps the editor options in clear steps without losing the live story
     * preview. The preview card is outside the step-specific controls, so it
     * remains visible for text-only, media, and publish screens alike.
     */
    private void setupWizard() {
        binding.btnStepBack.setOnClickListener(v -> {
            if (wizardStep > 0) showWizardStep(wizardStep - 1);
            else finish();
        });
        binding.btnStepNext.setOnClickListener(v -> {
            if (wizardStep < 2) {
                if (wizardStep == 0 && !hasComposerContent()) {
                    toast(R.string.ns_toast_pehle_text_ya_media_add);
                    return;
                }
                showWizardStep(wizardStep + 1);
            } else {
                post();
            }
        });
        // ✅ NEW: tapping a step dot jumps back to an already-visited step;
        // tapping ahead does nothing — only btnStepNext may move forward
        // (and still runs the hasComposerContent() check as before). Shared
        // across every stepper screen — see StepDotsNavigationHelper.
        TextView[] stepDots = {binding.stepDot1, binding.stepDot2, binding.stepDot3};
        com.callx.app.utils.StepDotsNavigationHelper.bindStepDots(stepDots,
            new com.callx.app.utils.StepDotsNavigationHelper.StepNavigator() {
                @Override public int getCurrentStep() { return wizardStep; }
                @Override public void goToStep(int step) { showWizardStep(step); }
            });
        showWizardStep(0);
    }

    private boolean hasComposerContent() {
        String text = binding.etText.getText() == null
                ? "" : binding.etText.getText().toString().trim();
        return pickedImage != null || pickedVideo != null
                || !text.isEmpty() || fetchedPreview != null;
    }

    private void showWizardStep(int step) {
        wizardStep = Math.max(0, Math.min(2, step));
        updateDisplayDurationUi();

        for (int i = 0; i < binding.statusFormContent.getChildCount(); i++) {
            View child = binding.statusFormContent.getChildAt(i);
            String section = child.getTag() instanceof String
                    ? (String) child.getTag() : "";
            boolean visible = true;

            if ("wizard_step_text".equals(section)) {
                visible = wizardStep == 0;
            } else if ("wizard_step_media".equals(section)) {
                visible = wizardStep == 1;
            } else if ("wizard_step_publish".equals(section)) {
                visible = wizardStep == 2;
            } else if (child.getId() == R.id.media_preview_frame) {
                visible = wizardStep == 1;
            } else if ("media_caption_row".equals(section)) {
                visible = wizardStep == 1;   // strip (photo only) + caption share this row
            } else if ("status_meta_pills".equals(section)) {
                visible = wizardStep == 1 && (pickedImage != null || pickedVideo != null);
            } else if ("btn_gif".equals(section) || "btn_add_sticker".equals(section)) {
                // These two standalone buttons are represented by the compact
                // right-side tool rail while editing media.
                visible = wizardStep == 0;
            } else if (child.getId() == R.id.btn_pick_image) {
                // Upload is the entry action on Create; the selected media
                // itself is reviewed on the following Edit step.
                visible = wizardStep == 0;
            } else if (child.getId() == R.id.status_step_preview_card) {
                // ✅ BUG FIX: this persistent preview card was showing on
                // EVERY step, including Edit (wizardStep == 1) — which has
                // its own full media_preview_frame (image/video + stickers +
                // discard button). That meant two previews of the same photo
                // stacked on screen right after upload. Hide the persistent
                // card only on the Edit step, where media_preview_frame is
                // already the single preview; keep it on Create (text-only
                // preview before media is picked) and Publish (final review).
                visible = wizardStep != 1;
            }

            // The link card keeps its own async visibility state, but belongs
            // to the Create step when it is actually shown.
            if ("link_preview_card".equals(section)) visible = wizardStep == 0;
            child.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
        if (binding.statusWizardHeader != null) {
            // Give the story canvas more vertical room on the media-edit step.
            binding.statusWizardHeader.setVisibility(wizardStep == 1 ? View.GONE : View.VISIBLE);
        }
        if (wizardStep != 1 && drawingOverlay != null) drawingOverlay.setDrawEnabled(false);
        syncVideoPreviewPlayback();
        if (editorToolRail != null) {
            editorToolRail.setVisibility(wizardStep == 1 && (pickedImage != null || pickedVideo != null)
                    ? View.VISIBLE : View.GONE);
        }

        // ✅ tv_step_eyebrow now hosts the shared premium "Step X of Y" pill
        // (@drawable/bg_step_indicator_pill, same R.string.editor_step_pill_format
        // used by Reel Editor / Reel Upload) instead of the old
        // "CREATE YOUR STATUS" label + separate "1 of 3" counter TextView.
        String[] next = {"Continue", "Review", "Post now"};
        binding.tvStepEyebrow.setText(getString(R.string.editor_step_pill_format,
                wizardStep + 1, 3));
        if (binding.tvStepName != null && wizardStep < STEP_NAMES.length) {
            binding.tvStepName.setText(STEP_NAMES[wizardStep]);
        }
        binding.btnStepNext.setText(next[wizardStep]);
        binding.btnStepBack.setText(wizardStep == 0 ? "Cancel" : "Back");

        updateWizardProgress();
        refreshStepPreview();
        updateMediaLayerChrome();
        refreshTemplateGate();
        if (wizardStep == 0 && pickedImage == null && pickedVideo == null) {
            binding.bgColorPickerRow.setVisibility(View.VISIBLE);
        }

        binding.statusFormContent.post(() -> {
            View parent = (View) binding.statusFormContent.getParent();
            if (parent instanceof androidx.core.widget.NestedScrollView) {
                ((androidx.core.widget.NestedScrollView) parent).smoothScrollTo(0, 0);
            }
        });
    }

    private void updateWizardProgress() {
        TextView[] dots = {binding.stepDot1, binding.stepDot2, binding.stepDot3};
        for (int i = 0; i < dots.length; i++) {
            boolean active = i <= wizardStep;
            dots[i].setBackgroundResource(active
                    ? R.drawable.bg_trim_gradient_button
                    : R.drawable.bg_trim_circle_btn);
            dots[i].setTextColor(ContextCompat.getColor(this,
                    active ? R.color.white : R.color.trim_text_secondary));
        }
        binding.stepLine1.setBackgroundColor(ContextCompat.getColor(this,
                wizardStep >= 1 ? R.color.trim_gradient_start : R.color.trim_divider));
        binding.stepLine2.setBackgroundColor(ContextCompat.getColor(this,
                wizardStep >= 2 ? R.color.trim_gradient_start : R.color.trim_divider));
        updateActiveStepRing();
    }

    /**
     * ✅ NEW: spins a vibrant-green ring behind the step dot currently in
     * use (wizardStep) — shared :core drawable/color, same pattern used on
     * Reel Upload / Reel Editor / Reel Photo Editor.
     */
    private void updateActiveStepRing() {
        ImageView[] rings = {binding.stepRing1, binding.stepRing2, binding.stepRing3};
        if (activeStepRingSpin != null) {
            activeStepRingSpin.cancel();
            activeStepRingSpin = null;
        }
        for (int i = 0; i < rings.length; i++) {
            if (rings[i] == null) continue;
            if (i == wizardStep) {
                rings[i].setVisibility(View.VISIBLE);
                rings[i].setRotation(0f);
                activeStepRingSpin = android.animation.ObjectAnimator.ofFloat(
                        rings[i], View.ROTATION, 0f, 360f);
                activeStepRingSpin.setDuration(1400);
                activeStepRingSpin.setRepeatCount(android.animation.ObjectAnimator.INFINITE);
                activeStepRingSpin.setInterpolator(new android.view.animation.LinearInterpolator());
                activeStepRingSpin.start();
            } else {
                rings[i].setVisibility(View.GONE);
            }
        }
    }

    /**
     * Render the current text/media state into the persistent wizard preview.
     * This is deliberately called from every input and media transition.
     */
    private void refreshStepPreview() {
        if (binding == null) return;

        // "Advance Editing" only makes sense on Create, and only once media
        // (photo or video) is actually picked — hidden everywhere else,
        // including text-only statuses. Re-checked here (not just in
        // showWizardStep()) because picking or discarding media updates
        // pickedImage/pickedVideo without itself changing wizardStep.
        if (binding.btnAdvanceEditing != null) {
            binding.btnAdvanceEditing.setVisibility(
                    wizardStep == 0 && (pickedImage != null || pickedVideo != null)
                            ? View.VISIBLE : View.GONE);
        }

        String text = binding.etText.getText() == null
                ? "" : binding.etText.getText().toString().trim();
        boolean hasMedia = pickedImage != null || pickedVideo != null;

        binding.ivStepPreviewMedia.setVisibility(hasMedia ? View.VISIBLE : View.GONE);
        binding.tvStepPreviewEmpty.setVisibility(!hasMedia && text.isEmpty()
                ? View.VISIBLE : View.GONE);
        binding.tvStepPreviewText.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);

        if (hasMedia) {
            Uri media = pickedVideo != null ? pickedVideo : pickedImage;
            Glide.with(this).load(media).fitCenter().into(binding.ivStepPreviewMedia);
            binding.statusStepPreviewFrame.setBackgroundResource(
                    R.drawable.bg_trim_photo_rounded);
            binding.tvStepPreviewText.setGravity(
                    android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL);
            binding.tvStepPreviewText.setTextColor(Color.WHITE);
        } else if (!text.isEmpty()) {
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(selectedBgColor);
            bg.setCornerRadius(dp(18));
            binding.statusStepPreviewFrame.setBackground(bg);
            binding.tvStepPreviewText.setGravity(textAlignGravity());
            binding.tvStepPreviewText.setTextColor(selectedTextColor);
        } else {
            binding.statusStepPreviewFrame.setBackgroundResource(
                    R.drawable.bg_trim_photo_rounded);
        }

        if (!text.isEmpty()) {
            binding.tvStepPreviewText.setText(StatusMentionHelper.highlight(text));
            applyFontStyle(binding.tvStepPreviewText, selectedFontStyle);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int textAlignGravity() {
        if (selectedTextAlign == null) return android.view.Gravity.CENTER;
        switch (selectedTextAlign) {
            case "left":  return android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL;
            case "right": return android.view.Gravity.END   | android.view.Gravity.CENTER_VERTICAL;
            default:      return android.view.Gravity.CENTER;
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // v732 — Edit step: rounded preview, media layer strip ("+"), location + mention pills
    // ══════════════════════════════════════════════════════════════════════

    private boolean isPhotoLayerView(View v) {
        return v instanceof StatusStickerOverlayView
                && TYPE_PHOTO_LAYER.equals(((StatusStickerOverlayView) v).getStickerType());
    }

    /**
     * Rounded corners for the Edit-step preview canvas. Outline clipping only affects the on-screen
     * (hardware) render — renderStoryCanvas() draws into a software Canvas, so the exported story
     * image keeps full square corners.
     */
    private void applyRoundedPreviewCorners() {
        if (stickerOverlayFrame == null) return;
        final int radius = dp(22);
        stickerOverlayFrame.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        stickerOverlayFrame.setClipToOutline(true);
        stickerOverlayFrame.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) v.invalidateOutline();
        });
    }

    private void setupMediaLayerStrip() {
        if (binding.tvPillLocation != null)
            binding.tvPillLocation.setOnClickListener(v -> openLocationPicker());
        if (binding.tvPillMention != null)
            binding.tvPillMention.setOnClickListener(v -> onStatusEditorTool("Mention", v));
        if (binding.tvPillTemplate != null)
            binding.tvPillTemplate.setOnClickListener(v -> {
                if (templateMode) { autoFillFromRecents(); return; } // v751: in template mode this pill is "Auto-fill"
                if (photoLayers.size() + 1 > MAX_TEMPLATE_PHOTOS) { toast(getString(R.string.ns_tpl_max_photos, MAX_TEMPLATE_PHOTOS)); return; }
                if (!makeTemplate) {
                    makeTemplate = true;
                    toast(R.string.ns_tpl_on);
                    refreshMetaPills(); // v742: on → layout preview on the pill
                }
                showTemplateOptionsSheet(); // v750: shape / frame / text rules (+ "turn off")
            });
        updateMediaLayerChrome();
    }

    /** Visibility + content of the strip and pills for the current step / media. */
    private void updateMediaLayerChrome() {
        if (binding == null) return;
        final boolean photo = pickedImage != null && pickedVideo == null;
        final boolean any = pickedImage != null || pickedVideo != null;
        if (binding.mediaLayerStripScroll != null)
            binding.mediaLayerStripScroll.setVisibility(wizardStep == 1 && photo ? View.VISIBLE : View.GONE);
        if (binding.statusMetaPills != null)
            binding.statusMetaPills.setVisibility(wizardStep == 1 && any ? View.VISIBLE : View.GONE);
        refreshMetaPills();
        refreshMediaLayerStrip();
    }

    private void refreshMetaPills() {
        if (binding != null && binding.tvPillTemplate != null && templateMode) {
            // v751: viewer side — the pill becomes "Auto-fill N boxes" while any box is still empty
            final int open = countOpenPhotoSlots();   // v768: video boxes are not auto-filled
            binding.tvPillTemplate.setVisibility(open > 0 ? View.VISIBLE : View.GONE);
            binding.tvPillTemplate.setText("\u2728 Auto-fill " + open + " box" + (open == 1 ? "" : "es") + " (recent photos)");
            binding.tvPillTemplate.setAlpha(1f);
            binding.tvPillTemplate.setCompoundDrawablesRelative(null, null, null, null);
        } else if (binding != null && binding.tvPillTemplate != null) {
            final boolean show = !templateMode && pickedVideo == null && !photoLayers.isEmpty();
            final boolean tooMany = show && photoLayers.size() + 1 > MAX_TEMPLATE_PHOTOS; // base + layers
            if (!show || tooMany) makeTemplate = false;
            binding.tvPillTemplate.setVisibility(show ? View.VISIBLE : View.GONE);
            binding.tvPillTemplate.setText(makeTemplate ? "\u2713 Template on (tap for options)"
                    : tooMany ? "Template: max " + MAX_TEMPLATE_PHOTOS + " photos" : "Make template (viewers add own photos)");
            binding.tvPillTemplate.setAlpha(tooMany ? 0.5f : 1f);
            // v742: tiny layout preview while the template is on; fully cleared when it is switched off / hidden
            TemplatePreviewDrawable pv = null;
            if (show && makeTemplate) pv = TemplatePreviewDrawable.fromJson(buildTemplateJson());
            if (pv != null) pv.setBounds(0, 0, dp(24), dp(42));
            binding.tvPillTemplate.setCompoundDrawablesRelative(pv, null, null, null);
        }
        if (binding == null || binding.tvPillLocation == null) return;
        final boolean has = selectedLocationName != null && !selectedLocationName.isEmpty();
        binding.tvPillLocation.setText(has ? selectedLocationName : "Add location");
    }

    /** Rebuilds the strip: [current media] [added photo layers in z-order…] [+]. */
    private void refreshMediaLayerStrip() {
        if (binding == null || binding.mediaLayerStrip == null || stickerOverlayFrame == null) return;
        refreshMetaPills();
        refreshTemplateGate();
        final LinearLayout strip = binding.mediaLayerStrip;
        strip.removeAllViews();
        if (pickedImage == null || pickedVideo != null) return;
        if (templateMode && sceneCount > 1) { buildSceneStrip(strip); return; }   // v774

        final boolean baseSelected = selectedSticker == null || !photoLayers.containsKey(selectedSticker);
        strip.addView(makeLayerThumb(pickedImage, baseSelected, v -> hideStickerSizeBar(), null));

        for (int i = 0; i < stickerOverlayFrame.getChildCount(); i++) {
            final View c = stickerOverlayFrame.getChildAt(i);
            if (!isPhotoLayerView(c)) continue;
            final StatusStickerOverlayView sv = (StatusStickerOverlayView) c;
            final Uri src = photoLayers.get(sv);
            if (src == null || sv.isRemoving()) continue;
            strip.addView(makeLayerThumb(src, sv == selectedSticker, v -> {
                if (sv.getParent() != stickerOverlayFrame) return;
                stickerOverlayFrame.bringChildToFront(sv);
                restoreOverlayChrome();
                showStickerSizeBar(sv);
            }, sv));
        }
        if (photoLayers.size() < MAX_PHOTO_LAYERS) strip.addView(makeLayerPlusTile());
        capLayerStripWidth();
    }

    /** Strip shares a row with the caption box: it keeps its natural width up to ~46% of the row, then scrolls. */
    private void capLayerStripWidth() {
        final View scroll = binding.mediaLayerStripScroll;
        final View row = binding.mediaCaptionRow;
        if (scroll == null || row == null) return;
        row.post(() -> {
            final int rowW = row.getWidth();
            if (rowW <= 0) return;
            final int cap = Math.round(rowW * 0.46f);
            final int tiles = binding.mediaLayerStrip.getChildCount();
            final int natural = Math.max(0, tiles * dp(70) - dp(10));   // 60dp tile + 10dp gap
            final ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) scroll.getLayoutParams();
            final int w = Math.min(natural, cap);
            final int end = scroll.getVisibility() == View.VISIBLE ? dp(10) : 0;
            if (lp.width != w || lp.getMarginEnd() != end) {
                lp.width = w;
                lp.setMarginEnd(end);
                scroll.setLayoutParams(lp);
            }
        });
    }

    private View makeLayerThumb(Uri uri, boolean selected, View.OnClickListener click,
                                final StatusStickerOverlayView layer) {
        final FrameLayout box = new FrameLayout(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(60), dp(60));
        lp.setMarginEnd(dp(10));
        box.setLayoutParams(lp);
        box.setBackgroundResource(selected ? R.drawable.bg_layer_thumb_selected : R.drawable.bg_layer_thumb);
        box.setPadding(dp(3), dp(3), dp(3), dp(3));
        box.setContentDescription(layer == null ? "Current media" : "Added photo — tap to adjust, hold to remove");
        final ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline o) {
                o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(14));
            }
        });
        iv.setClipToOutline(true);
        box.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        Glide.with(this).load(uri).centerCrop().override(dp(120), dp(120)).dontAnimate().into(iv);
        box.setOnClickListener(click);
        if (layer != null) {
            box.setOnLongClickListener(v -> {
                if (layer.getParent() == stickerOverlayFrame && !layer.isRemoving()) {
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                    layer.removeWithAnimation();   // same undoable delete as the sticker bar / trash
                }
                return true;
            });
        }
        return box;
    }

    private View makeLayerPlusTile() {
        final FrameLayout box = new FrameLayout(this);
        box.setLayoutParams(new LinearLayout.LayoutParams(dp(60), dp(60)));
        box.setBackgroundResource(R.drawable.bg_layer_plus);
        box.setClickable(true);
        box.setFocusable(true);
        box.setContentDescription("Add photo on top");
        final ImageView plus = new ImageView(this);
        plus.setImageResource(R.drawable.ic_layer_plus);
        box.addView(plus, new FrameLayout.LayoutParams(dp(28), dp(28), android.view.Gravity.CENTER));
        box.setOnClickListener(v -> {
            if (photoLayers.size() >= MAX_PHOTO_LAYERS) { toast(getString(R.string.ns_max_photos, MAX_PHOTO_LAYERS)); return; }
            if (layerPicker != null) layerPicker.launch("image/*");
        });
        return box;
    }

    /** Decodes {@code uri} and drops it on top of the current media as an adjustable layer. */
    private void addPhotoLayer(final Uri uri) {
        if (uri == null || stickerOverlayFrame == null || pickedImage == null || pickedVideo != null) return;
        if (photoLayers.size() >= MAX_PHOTO_LAYERS) { toast(getString(R.string.ns_max_photos, MAX_PHOTO_LAYERS)); return; }
        Glide.with(this).asBitmap().load(uri)
                .downsample(com.bumptech.glide.load.resource.bitmap.DownsampleStrategy.AT_MOST)
                .override(1600, 1600)
                .disallowHardwareConfig()   // renderStoryCanvas() draws into a software Canvas
                .into(new com.bumptech.glide.request.target.CustomTarget<Bitmap>() {
                    @Override public void onResourceReady(@NonNull Bitmap bmp,
                            @androidx.annotation.Nullable com.bumptech.glide.request.transition.Transition<? super Bitmap> t) {
                        if (isFinishing() || isDestroyed() || stickerOverlayFrame == null
                                || pickedImage == null || pickedVideo != null) return;
                        // rounded copy is a full ARGB bitmap -> build it off the main thread
                        com.callx.app.utils.StatusBg.IO.execute(() -> {
                            final Bitmap rounded;
                            try { rounded = roundedLayerBitmap(bmp); }
                            catch (Throwable e) { return; }
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed() || stickerOverlayFrame == null
                                        || pickedImage == null || pickedVideo != null) return;
                                attachPhotoLayer(uri, bmp, rounded);
                            });
                        });
                    }
                    @Override public void onLoadCleared(@androidx.annotation.Nullable android.graphics.drawable.Drawable p) { }
                    @Override public void onLoadFailed(@androidx.annotation.Nullable android.graphics.drawable.Drawable e) {
                        toast(R.string.ns_photo_load_failed);
                    }
                });
    }

    private void attachPhotoLayer(final Uri uri, Bitmap bmp, Bitmap roundedBmp) {
        final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
        if (fw <= 0 || fh <= 0 || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return;
        // ~60% of the canvas width (≤ 50% of its height) — the person then pinches / drags it into place
        final float k = Math.min(fw * 0.60f / bmp.getWidth(), fh * 0.50f / bmp.getHeight());
        final int w = Math.max(dp(48), Math.round(bmp.getWidth() * k));
        final int h = Math.max(dp(48), Math.round(bmp.getHeight() * k));

        final ImageView iv = new ImageView(this);
        iv.setImageBitmap(roundedBmp);
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        iv.setAdjustViewBounds(true);
        iv.setContentDescription("Added photo");
        final StatusStickerOverlayView sv = StatusStickerOverlayView.wrapContent(this, iv, TYPE_PHOTO_LAYER);
        iv.setLayoutParams(new LinearLayout.LayoutParams(w, h));   // wrapper is a LinearLayout
        stickerOverlayFrame.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER));
        wireStickerEngine(sv);
        photoLayers.put(sv, uri);
        layerSrcBmp.put(sv, bmp);                  // v750: kept so the poster can change the box shape / frame later
        layerStyle.put(sv, new TemplateBoxStyle());
        sv.setOnStickerTappedListener(this::showStickerSizeBar);
        pushPresenceUndo(UA_ADD, sv, null, -1, null);   // add is undoable like every other layer
        restoreOverlayChrome();
        sv.post(() -> showStickerSizeBar(sv));          // select it right away: drag / pinch / twist to adjust
        refreshMediaLayerStrip();
    }

    /** Soft rounded corners baked into the layer's pixels so what you see is what gets exported. */
    private static Bitmap roundedLayerBitmap(Bitmap src) {
        final int w = src.getWidth(), h = src.getHeight();
        final Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG
                | android.graphics.Paint.FILTER_BITMAP_FLAG);
        p.setShader(new android.graphics.BitmapShader(src, android.graphics.Shader.TileMode.CLAMP,
                android.graphics.Shader.TileMode.CLAMP));
        final float r = Math.min(w, h) * 0.06f;
        new Canvas(out).drawRoundRect(new android.graphics.RectF(0, 0, w, h), r, r, p);
        return out;
    }

    /** Removes every added photo layer (media discarded / replaced). */
    private void clearPhotoLayers() {
        if (photoLayers.isEmpty()) return;
        final java.util.ArrayList<StatusStickerOverlayView> all = new java.util.ArrayList<>(photoLayers.keySet());
        if (selectedSticker != null && photoLayers.containsKey(selectedSticker)) hideStickerSizeBar();
        for (StatusStickerOverlayView s : all) {
            s.animate().cancel();
            if (stickerOverlayFrame != null && s.getParent() == stickerOverlayFrame) stickerOverlayFrame.removeView(s);
            purgeUndoFor(s);
        }
        photoLayers.clear();
        refreshMediaLayerStrip();
    }

    // ── location pill ────────────────────────────────────────────────────

    private void openLocationPicker() {
        if (locationPickerLauncher == null) return;
        Intent i = new Intent();
        i.setClassName(getPackageName(), "com.callx.app.upload.ReelLocationTagActivity");
        i.putExtra("current_location", selectedLocationName == null ? "" : selectedLocationName);
        try {
            locationPickerLauncher.launch(i);
        } catch (Exception e) {
            toast(R.string.ns_toast_location_picker_abhi_available_nahi);
        }
    }

    private void onLocationPicked(int resultCode, Intent data) {
        if (resultCode != RESULT_OK || data == null) return;
        String name = data.getStringExtra("place_name");
        if (name == null || name.trim().isEmpty()) {            // "Remove location" in the picker
            selectedLocationName = null; selectedLocationLat = 0d; selectedLocationLng = 0d;
        } else {
            selectedLocationName = name.trim();
            selectedLocationLat = data.getDoubleExtra("place_lat", 0d);
            selectedLocationLng = data.getDoubleExtra("place_lng", 0d);
        }
        refreshMetaPills();
    }

    private void applyLocationToItem(com.callx.app.models.StatusItem item) {
        if (item == null || selectedLocationName == null || selectedLocationName.isEmpty()) return;
        item.locationName = selectedLocationName;
        item.locationLat = selectedLocationLat;
        item.locationLng = selectedLocationLng;
    }

    // ── Sticker overlay frame setup ───────────────────────────────────────

    /**
     * Finds or creates the FrameLayout that wraps the status preview so
     * sticker overlay cards can be layered on top of it.
     */
    private void setupStickerOverlayFrame() {
        View frame = binding.getRoot().findViewWithTag("sticker_overlay_frame");
        if (frame instanceof android.widget.FrameLayout) {
            stickerOverlayFrame = (android.widget.FrameLayout) frame;
            editorBlurBackground = binding.getRoot().findViewById(R.id.iv_preview_blur_bg);
            mediaGestureOverlay = new View(this);
            mediaGestureOverlay.setBackgroundColor(Color.TRANSPARENT);
            mediaGestureOverlay.setClickable(true);
            mediaGestureOverlay.setContentDescription("Pinch to resize, twist to rotate, drag to move, double tap to reset");
            stickerOverlayFrame.addView(mediaGestureOverlay, 2,
                    new android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
            drawingOverlay = new StatusDrawOverlayView(this);
            drawingOverlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            stickerOverlayFrame.addView(drawingOverlay, 3, new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
            editorSafeArea = new StorySafeAreaView(this);
            stickerOverlayFrame.addView(editorSafeArea, 4, new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
            // The viewer's bottom chrome grows with the caption -> keep the guide in step with the caption field.
            if (binding.etCaption != null) {
                editorSafeArea.setCaption(binding.etCaption.getText());
                binding.etCaption.addTextChangedListener(new android.text.TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
                    @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
                    @Override public void afterTextChanged(android.text.Editable e) {
                        if (editorSafeArea != null) editorSafeArea.setCaption(e);
                    }
                });
            }
            sizeStoryCanvas();
            applyRoundedPreviewCorners();
            setupEditorGestures();
            setupStatusEditorTools();
        }
    }

    /**
     * Keep the editor canvas at story ratio so its preview and exported image match.
     * v587: also cap the height to ~the visible screen (narrowing + centring the canvas)
     * so the whole canvas fits without scrolling the page — the root cause of the
     * NestedScrollView stealing draw / drag gestures.
     */
    private void sizeStoryCanvas() {
        if (stickerOverlayFrame == null) return;
        stickerOverlayFrame.post(() -> {
            if (stickerOverlayFrame == null) return;
            View host = stickerOverlayFrame.getParent() instanceof View
                    ? (View) stickerOverlayFrame.getParent() : null;
            if (host == null) return;
            int availW = host.getWidth() - host.getPaddingLeft() - host.getPaddingRight();
            ViewGroup.LayoutParams lp = stickerOverlayFrame.getLayoutParams();
            if (availW <= 0 || lp == null) return;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                availW -= ((ViewGroup.MarginLayoutParams) lp).leftMargin
                        + ((ViewGroup.MarginLayoutParams) lp).rightMargin;
            }
            int maxH = Math.round(getResources().getDisplayMetrics().heightPixels * 0.80f);
            int h = Math.round(availW * (16f / 9f));
            int w = ViewGroup.LayoutParams.MATCH_PARENT;
            if (h > maxH) {
                h = maxH;
                w = Math.round(h * (9f / 16f));
            }
            boolean changed = lp.height != h || lp.width != w;
            lp.height = h;
            lp.width = w;
            if (lp instanceof LinearLayout.LayoutParams)
                ((LinearLayout.LayoutParams) lp).gravity = android.view.Gravity.CENTER_HORIZONTAL;
            if (changed) stickerOverlayFrame.setLayoutParams(lp);
        });
    }

    private int editorGesturePointerCount;
    private float editorLastTouchX, editorLastTouchY;
    private float editorPinchStartDistance;
    private float editorPinchStartMidX, editorPinchStartMidY;
    private float editorPinchStartScale;
    private float editorPinchStartTranslationX, editorPinchStartTranslationY;
    // v589: photo rotate + double-tap reset + tap detection
    private float editorMediaRotation;
    private float editorPinchStartAngle, editorPinchStartRotation;
    private boolean editorRotationSnapped;
    private boolean editorGestureMoved;
    private long editorGestureDownAt;
    private float editorDownX, editorDownY;
    private android.view.GestureDetector editorDoubleTapDetector;

    /**
     * Gestures run on a full-canvas transparent layer rather than on the
     * transformed ImageView. That keeps pointer coordinates stable at every
     * zoom level and still lets users grab the photo after zooming it smaller.
     */
    private void setupEditorGestures() {
        if (mediaGestureOverlay == null || binding.ivPreview == null) return;
        binding.ivPreview.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        final int tapSlop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
        editorDoubleTapDetector = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDoubleTap(android.view.MotionEvent e) {
                        if (editorPhotoMode) toggleEditorFitFill();
                        return true;
                    }
                });
        mediaGestureOverlay.setOnClickListener(v -> {
            // v650: a tap that only deselects a sticker / text must not also pause the video
            final boolean hadSelection = selectedSticker != null;
            hideStickerSizeBar();
            if (!editorPhotoMode && !hadSelection) toggleVideoPreview(); // tap on a video = play / pause
        });
        mediaGestureOverlay.setOnTouchListener((view, event) -> {
            if (handleStickerCanvasGesture(event)) return true; // selected sticker owns 2-finger gestures anywhere on the canvas
            if (!editorPhotoMode) return false;
            editorDoubleTapDetector.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    binding.ivPreview.animate().cancel(); // never fight a running reset animation
                    showSafeAreaGuide();
                    setEditorGestureScrollLock(true);
                    editorGesturePointerCount = 1;
                    editorLastTouchX = event.getX();
                    editorLastTouchY = event.getY();
                    editorDownX = event.getX();
                    editorDownY = event.getY();
                    editorGestureMoved = false;
                    editorGestureDownAt = event.getEventTime();
                    return true;
                case android.view.MotionEvent.ACTION_POINTER_DOWN:
                    setEditorGestureScrollLock(true);
                    editorGestureMoved = true;
                    if (event.getPointerCount() >= 2) beginEditorPinch(event);
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (event.getPointerCount() >= 2) {
                        if (editorGesturePointerCount != 2) beginEditorPinch(event);
                        updateEditorPinch(event);
                    } else if (event.getPointerCount() == 1) {
                        // Rebase when a pinch becomes a one-finger drag so
                        // lifting one finger never causes a sudden photo jump.
                        if (editorGesturePointerCount != 1) {
                            editorGesturePointerCount = 1;
                            editorLastTouchX = event.getX(0);
                            editorLastTouchY = event.getY(0);
                            return true;
                        }
                        if (Math.hypot(event.getX(0) - editorDownX, event.getY(0) - editorDownY) > tapSlop)
                            editorGestureMoved = true;
                        // v589: 1:1 finger tracking (was dx*0.98 → photo trailed the finger)
                        float dx = event.getX(0) - editorLastTouchX;
                        float dy = event.getY(0) - editorLastTouchY;
                        binding.ivPreview.setTranslationX(binding.ivPreview.getTranslationX() + dx);
                        binding.ivPreview.setTranslationY(binding.ivPreview.getTranslationY() + dy);
                        clampEditorTranslation();
                    }
                    if (event.getPointerCount() == 1) {
                        editorLastTouchX = event.getX(0);
                        editorLastTouchY = event.getY(0);
                    }
                    return true;
                case android.view.MotionEvent.ACTION_POINTER_UP:
                    if (event.getPointerCount() == 2) {
                        int remaining = event.getActionIndex() == 0 ? 1 : 0;
                        editorGesturePointerCount = 1;
                        editorLastTouchX = event.getX(remaining);
                        editorLastTouchY = event.getY(remaining);
                    } else {
                        // Rebase safely if an extra pointer is also involved.
                        editorGesturePointerCount = 0;
                    }
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    editorGesturePointerCount = 0;
                    setEditorGestureScrollLock(false);
                    hideSafeAreaGuideLater();
                    // a plain tap on empty canvas dismisses the sticker size bar
                    // (frame click never fired: this full-canvas layer consumes every touch)
                    if (event.getActionMasked() == android.view.MotionEvent.ACTION_UP
                            && !editorGestureMoved
                            && event.getEventTime() - editorGestureDownAt < 300) hideStickerSizeBar();
                    return true;
                default:
                    return true;
            }
        });
    }

    /**
     * The story canvas sits inside a NestedScrollView. Keep its vertical
     * drag/pinch stream here until all fingers are lifted so the parent cannot
     * steal ACTION_MOVE events and freeze the media transform.
     */
    private void setEditorGestureScrollLock(boolean locked) {
        if (mediaGestureOverlay == null) return;
        android.view.ViewParent parent = mediaGestureOverlay.getParent();
        while (parent != null) {
            parent.requestDisallowInterceptTouchEvent(locked);
            parent = parent.getParent();
        }
    }

    private void beginEditorPinch(android.view.MotionEvent event) {
        if (event.getPointerCount() < 2 || stickerOverlayFrame == null) return;
        float x1 = event.getX(0), y1 = event.getY(0);
        float x2 = event.getX(1), y2 = event.getY(1);
        editorPinchStartDistance = (float) Math.hypot(x2 - x1, y2 - y1);
        if (editorPinchStartDistance < 1f) editorPinchStartDistance = 1f;
        editorPinchStartMidX = (x1 + x2) * 0.5f;
        editorPinchStartMidY = (y1 + y2) * 0.5f;
        editorPinchStartScale = editorMediaScale;
        editorPinchStartTranslationX = binding.ivPreview.getTranslationX();
        editorPinchStartTranslationY = binding.ivPreview.getTranslationY();
        editorPinchStartAngle = (float) Math.toDegrees(Math.atan2(y2 - y1, x2 - x1));
        editorPinchStartRotation = editorMediaRotation;
        editorRotationSnapped = false;
        editorGesturePointerCount = 2;
    }

    /** Scale from the original pinch baseline and keep the content under the midpoint anchored. */
    private void updateEditorPinch(android.view.MotionEvent event) {
        if (event.getPointerCount() < 2 || editorPinchStartDistance <= 0f
                || stickerOverlayFrame == null) return;
        float x1 = event.getX(0), y1 = event.getY(0);
        float x2 = event.getX(1), y2 = event.getY(1);
        float midpointX = (x1 + x2) * 0.5f;
        float midpointY = (y1 + y2) * 0.5f;
        float distance = (float) Math.hypot(x2 - x1, y2 - y1);
        float ratio = distance / editorPinchStartDistance;
        float nextScale = Math.max(0.15f, Math.min(5f, editorPinchStartScale * ratio));
        float effectiveRatio = nextScale / Math.max(0.01f, editorPinchStartScale);
        float centerX = stickerOverlayFrame.getWidth() * 0.5f;
        float centerY = stickerOverlayFrame.getHeight() * 0.5f;
        float startAnchorX = editorPinchStartMidX - centerX - editorPinchStartTranslationX;
        float startAnchorY = editorPinchStartMidY - centerY - editorPinchStartTranslationY;

        // v589: two-finger twist rotates the photo; snaps to 0/90/180/270 within 4°.
        float angle = (float) Math.toDegrees(Math.atan2(y2 - y1, x2 - x1));
        float rotation = editorPinchStartRotation + (angle - editorPinchStartAngle);
        float nearest = Math.round(rotation / 90f) * 90f;
        if (Math.abs(rotation - nearest) < 4f) {
            rotation = nearest;
            if (!editorRotationSnapped) {
                editorRotationSnapped = true;
                binding.ivPreview.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            }
        } else {
            editorRotationSnapped = false;
        }
        double rad = Math.toRadians(rotation - editorPinchStartRotation);
        float cos = (float) Math.cos(rad), sin = (float) Math.sin(rad);
        // keep the content point that started under the fingers' midpoint under it
        float rotAnchorX = cos * startAnchorX - sin * startAnchorY;
        float rotAnchorY = sin * startAnchorX + cos * startAnchorY;

        editorMediaScale = nextScale;
        editorMediaRotation = rotation;
        binding.ivPreview.setScaleX(nextScale);
        binding.ivPreview.setScaleY(nextScale);
        binding.ivPreview.setRotation(rotation);
        binding.ivPreview.setTranslationX(midpointX - centerX - effectiveRatio * rotAnchorX);
        binding.ivPreview.setTranslationY(midpointY - centerY - effectiveRatio * rotAnchorY);
        clampEditorTranslation();
    }

    // ── v589: real video preview in the status editor ─────────────────────
    private VideoView editorVideoView;
    private android.media.MediaPlayer editorVideoMp; // for Mix Audio original-volume preview
    private boolean editorVideoWantsPlay;
    private boolean editorVideoToolHintShown;
    private final java.util.HashMap<String, View> editorToolRows = new java.util.HashMap<>();

    /** Plays the picked video (muted, looping) on the canvas; the Glide thumbnail stays underneath as fallback. */
    private void startVideoPreview(Uri uri) {
        if (stickerOverlayFrame == null || uri == null) return;
        if (editorVideoView == null) {
            editorVideoView = new VideoView(this);
            editorVideoView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            // index 1: above the blurred backdrop, below the thumbnail / gesture / sticker layers
            stickerOverlayFrame.addView(editorVideoView, 1, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.Gravity.CENTER));
        }
        editorVideoView.setVisibility(View.VISIBLE);
        binding.ivPreview.animate().cancel();
        binding.ivPreview.setAlpha(1f);
        editorVideoWantsPlay = true;
        editorVideoView.setOnPreparedListener(mp -> {
            mp.setLooping(true);
            editorVideoMp = mp;
            applyEditorVideoVolume(); // muted, unless a Mix Audio music sticker sets the original volume
            mp.setOnInfoListener((m, what, extra) -> {
                if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START)
                    binding.ivPreview.animate().alpha(0f).setDuration(120).start(); // thumbnail → live frame
                return false;
            });
            syncVideoPreviewPlayback();
        });
        editorVideoView.setOnErrorListener((mp, what, extra) -> {
            stopVideoPreview(); // keep the static thumbnail
            binding.ivVideoHint.setVisibility(View.VISIBLE);
            return true;
        });
        try {
            editorVideoView.setVideoURI(uri);
        } catch (Exception e) {
            stopVideoPreview();
        }
        binding.ivVideoHint.setVisibility(View.VISIBLE); // until the first frame is playing
    }

    /**
     * Video preview volume. Muted by default (a Music sticker may be previewing at the same time);
     * with a Mix Audio music sticker that carries an original-volume choice (origVol >= 0) the
     * poster hears the video's own audio at that level, mixed with the song.
     */
    private void applyEditorVideoVolume() {
        if (editorVideoMp == null) return;
        float v = 0f;
        StatusStickerOverlayView st = musicStickerInComposer;
        if (st != null && st.hasMusicMix() && st.getMusicOrigVol() >= 0f) v = st.getMusicOrigVol();
        try { editorVideoMp.setVolume(v, v); } catch (Exception ignored) {}
    }

    private void stopVideoPreview() {
        editorVideoMp = null;
        editorVideoWantsPlay = false;
        if (editorVideoView != null) {
            try { editorVideoView.stopPlayback(); } catch (Exception ignored) {}
            editorVideoView.setVisibility(View.GONE);
        }
        if (binding != null && binding.ivPreview != null) {
            binding.ivPreview.animate().cancel();
            binding.ivPreview.setAlpha(1f);
        }
    }

    /** Play only while the screen is in front, on the Edit step, and the person hasn't paused it. */
    private void syncVideoPreviewPlayback() {
        if (editorVideoView == null || editorVideoView.getVisibility() != View.VISIBLE) return;
        boolean shouldPlay = editorVideoWantsPlay && composerResumed && wizardStep == 1;
        try {
            if (shouldPlay && !editorVideoView.isPlaying()) editorVideoView.start();
            else if (!shouldPlay && editorVideoView.isPlaying()) editorVideoView.pause();
        } catch (Exception ignored) {}
        if (binding != null && binding.ivVideoHint != null && pickedVideo != null)
            binding.ivVideoHint.setVisibility(editorVideoWantsPlay ? View.GONE : View.VISIBLE);
    }

    private void toggleVideoPreview() {
        if (pickedVideo == null || editorVideoView == null
                || editorVideoView.getVisibility() != View.VISIBLE) return;
        editorVideoWantsPlay = !editorVideoWantsPlay;
        syncVideoPreviewPlayback();
    }

    /** Photo-only tools (Save, Label AI) look disabled while a video is loaded. */
    private void updateEditorRailForMedia() {
        boolean video = pickedVideo != null;
        for (String name : new String[]{"Save", "Label AI"}) {
            View row = editorToolRows.get(name);
            if (row != null) row.setAlpha(video ? 0.4f : 1f);
        }
    }

    private void showSafeAreaGuide() { if (editorSafeArea != null) editorSafeArea.show(); }

    /**
     * "Fit" tool: scales + centres the photo so the WHOLE photo (at its current rotation) sits inside the guide's safe
     * rectangle - nothing of it can end up under the viewer's header / caption. The baked canvas keeps the blurred
     * backdrop around it, so the result is exactly what the viewer shows (fitCenter) minus the chrome overlap.
     */
    private void fitPhotoIntoSafeArea() {
        if (!editorPhotoMode || stickerOverlayFrame == null || editorSafeArea == null
                || binding.ivPreview.getDrawable() == null) {
            toast(R.string.ns_toast_fit_sirf_photo_status_par);
            return;
        }
        final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
        final android.graphics.drawable.Drawable dr = binding.ivPreview.getDrawable();
        final int dw = dr.getIntrinsicWidth(), dh = dr.getIntrinsicHeight();
        final android.graphics.RectF safe = new android.graphics.RectF();
        editorSafeArea.getSafeRect(safe);
        if (fw <= 0 || fh <= 0 || dw <= 0 || dh <= 0 || safe.width() < 1f || safe.height() < 1f) return;
        final float s0 = Math.min(fw / (float) dw, fh / (float) dh);          // fitCenter size of the photo in the frame
        final float bw = dw * s0, bh = dh * s0;
        final double rad = Math.toRadians(editorMediaRotation);
        final float c = (float) Math.abs(Math.cos(rad)), sn = (float) Math.abs(Math.sin(rad));
        final float bbW = bw * c + bh * sn, bbH = bw * sn + bh * c;           // rotated photo's bounding box
        final float k = Math.max(0.15f, Math.min(5f, Math.min(safe.width() / bbW, safe.height() / bbH)));
        final float tx = safe.centerX() - fw / 2f, ty = safe.centerY() - fh / 2f;
        editorMediaScale = k;
        binding.ivPreview.animate().cancel();
        binding.ivPreview.animate().scaleX(k).scaleY(k).translationX(tx).translationY(ty).setDuration(220L).start();
        showSafeAreaGuide();
        hideSafeAreaGuideLater();
    }
    /** Haptic tick when an overlay crosses the safe-area edge; returns the new inside/outside state. */
    private boolean safeEdgeTick(View v, boolean wasInside) {
        if (editorSafeArea == null || v == null) return wasInside;
        boolean now = editorSafeArea.isInsideSafe(v);
        if (now != wasInside) v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
        return now;
    }
    private void hideSafeAreaGuideLater() {
        if (editorSafeArea != null && !editorSafeAreaPinned) editorSafeArea.hideLater(900L);
    }

    /**
     * Double-tap: FIT (whole photo visible, blurred bars) <-> FILL (photo covers the whole 9:16 canvas).
     * Anything else (zoomed / moved / rotated) goes back to FIT first.
     */
    private void toggleEditorFitFill() {
        if (binding == null || binding.ivPreview == null || stickerOverlayFrame == null) return;
        android.graphics.drawable.Drawable d = binding.ivPreview.getDrawable();
        float fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
        boolean atFit = Math.abs(editorMediaScale - 1f) < 0.02f
                && Math.abs(binding.ivPreview.getTranslationX()) < 2f
                && Math.abs(binding.ivPreview.getTranslationY()) < 2f
                && Math.abs(editorMediaRotation) < 0.5f;
        if (!atFit || d == null || d.getIntrinsicWidth() <= 0 || d.getIntrinsicHeight() <= 0 || fw <= 0 || fh <= 0) {
            resetEditorMediaTransform(true);
            return;
        }
        float dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        float fit  = Math.min(fw / dw, fh / dh);
        float fill = Math.max(fw / dw, fh / dh);
        float ratio = fill / fit;
        if (ratio < 1.03f) { toast(R.string.ns_toast_photo_pehle_se_poora_frame); return; }
        editorMediaScale = ratio;
        binding.ivPreview.animate().scaleX(ratio).scaleY(ratio).translationX(0f).translationY(0f)
                .setDuration(200).start();
        toast(R.string.ns_toast_fill_kinare_kat_sakte_hain);
    }

    /** Back to the untransformed photo (double-tap, More → Reset photo position). */
    private void resetEditorMediaTransform(boolean animate) {
        editorMediaScale = 1f;
        editorMediaRotation = 0f;
        editorRotationSnapped = false;
        if (binding == null || binding.ivPreview == null) return;
        if (animate) {
            binding.ivPreview.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
                    .rotation(0f).setDuration(200).start();
        } else {
            binding.ivPreview.animate().cancel();
            binding.ivPreview.setScaleX(1f);
            binding.ivPreview.setScaleY(1f);
            binding.ivPreview.setTranslationX(0f);
            binding.ivPreview.setTranslationY(0f);
            binding.ivPreview.setRotation(0f);
        }
    }

    private void clampEditorTranslation() {
        if (binding == null || binding.ivPreview == null || stickerOverlayFrame == null) return;
        float maxX = stickerOverlayFrame.getWidth() * editorMediaScale * 0.5f;
        float maxY = stickerOverlayFrame.getHeight() * editorMediaScale * 0.5f;
        float x = Math.max(-maxX, Math.min(maxX, binding.ivPreview.getTranslationX()));
        float y = Math.max(-maxY, Math.min(maxY, binding.ivPreview.getTranslationY()));
        binding.ivPreview.setTranslationX(x);
        binding.ivPreview.setTranslationY(y);
    }

    /** Compact Instagram-style editor controls anchored to the right edge of the story canvas. */
    private void setupStatusEditorTools() {
        if (stickerOverlayFrame == null || editorToolRail != null) return;
        editorToolRail = new LinearLayout(this);
        editorToolRail.setOrientation(LinearLayout.VERTICAL);
        editorToolRail.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.END);
        editorToolRail.setPadding(0, dp(4), dp(2), dp(4));
        editorToolRail.setTag("status_editor_tool_rail");

        String[][] tools = {
                {"Text", "Aa"}, {"Stickers", "☺"}, {"Music", "♫"},
                {"Restyle", "✎"}, {"Effects", "✦"}, {"Mention", "@"},
                {"Draw", "〰"}, {"Guide", "▭"}, {"Fit", "⛶"}, {"Save", "↓"}, {"Label AI", "▣"}, {"Timer", "⏱"}, {"More", "···"}
        };
        for (String[] tool : tools) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.END);
            row.setContentDescription(tool[0]);
            TextView label = new TextView(this);
            label.setText(tool[0]);
            label.setTextColor(Color.WHITE);
            label.setTextSize(10);
            label.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.END);
            label.setShadowLayer(dp(2), 0, dp(1), 0xCC000000);
            label.setMaxLines(1);
            label.setPadding(0, 0, dp(5), 0);
            row.addView(label, new LinearLayout.LayoutParams(dp(57), -2));

            TextView icon = new TextView(this);
            icon.setText(tool[1]);
            icon.setTextColor(Color.WHITE);
            icon.setTextSize(tool[1].length() > 1 ? 13 : 20);
            icon.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            icon.setGravity(android.view.Gravity.CENTER);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(0xCC25272B);
            circle.setStroke(dp(1), 0x66FFFFFF);
            icon.setBackground(circle);
            row.addView(icon, new LinearLayout.LayoutParams(dp(38), dp(38)));
            if ("Draw".equals(tool[0])) editorDrawIcon = icon;
            editorToolRows.put(tool[0], row);
            row.setOnClickListener(v -> onStatusEditorTool(tool[0], row));
            editorToolRail.addView(row, new LinearLayout.LayoutParams(-2, 0, 1f));
        }
        android.widget.FrameLayout.LayoutParams railLp =
                new android.widget.FrameLayout.LayoutParams(-2, -1,
                        android.view.Gravity.TOP | android.view.Gravity.END);
        stickerOverlayFrame.addView(editorToolRail, railLp);
        editorToolRail.bringToFront();
        buildDrawBar();
    }

    /** v587: highlighted (white) vs normal (dark) state for a rail icon. */
    private void setRailIconActive(TextView icon, boolean active) {
        if (icon == null) return;
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(active ? 0xFFFFFFFF : 0xCC25272B);
        circle.setStroke(dp(1), active ? 0xFFFFFFFF : 0x66FFFFFF);
        icon.setBackground(circle);
        icon.setTextColor(active ? 0xFF111111 : Color.WHITE);
    }

    private TextView drawBarButton(String label, View.OnClickListener click) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12);
        t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        t.setGravity(android.view.Gravity.CENTER);
        t.setMinWidth(dp(44));
        t.setMinHeight(dp(36));
        t.setPadding(dp(8), dp(4), dp(8), dp(4));
        t.setOnClickListener(click);
        t.setContentDescription(label);
        return t;
    }

    private void setDrawBarActive(TextView t, boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(active ? 0x55FFFFFF : Color.TRANSPARENT);
        t.setBackground(bg);
    }

    /** v587: colour / size / eraser / undo-redo toolbar shown only while Draw mode is on. */
    private void buildDrawBar() {
        if (stickerOverlayFrame == null || drawingOverlay == null || editorDrawBar != null) return;
        editorDrawBar = new LinearLayout(this);
        editorDrawBar.setOrientation(LinearLayout.VERTICAL);
        editorDrawBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        GradientDrawable barBg = new GradientDrawable();
        barBg.setCornerRadius(dp(18));
        barBg.setColor(0xE61A1A1A);
        editorDrawBar.setBackground(barBg);
        editorDrawBar.setVisibility(View.GONE);
        editorDrawBar.setClickable(true); // never let touches fall through to the canvas

        // Row 1 — colours
        LinearLayout colors = new LinearLayout(this);
        colors.setOrientation(LinearLayout.HORIZONTAL);
        colors.setGravity(android.view.Gravity.CENTER_VERTICAL);
        editorSwatchBgs.clear();
        for (int i = 0; i < DRAW_COLORS.length; i++) {
            final int idx = i;
            View sw = new View(this);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(DRAW_COLORS[i]);
            sw.setBackground(g);
            editorSwatchBgs.add(g);
            sw.setContentDescription("Brush colour " + (i + 1));
            sw.setOnClickListener(v -> {
                editorDrawColorIdx = idx;
                drawingOverlay.setBrushColor(DRAW_COLORS[idx]);
                refreshDrawBar();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(22), dp(22));
            lp.setMargins(dp(1), dp(1), dp(1), dp(1));
            colors.addView(sw, lp);
        }
        editorDrawBar.addView(colors, new LinearLayout.LayoutParams(-2, -2));

        // Row 2 — brush size + eraser
        LinearLayout sizes = new LinearLayout(this);
        sizes.setOrientation(LinearLayout.HORIZONTAL);
        sizes.setGravity(android.view.Gravity.CENTER_VERTICAL);
        editorSizeBtns.clear();
        String[] sizeLabels = {"S", "M", "L"};
        for (int i = 0; i < sizeLabels.length; i++) {
            final int idx = i;
            TextView b = drawBarButton(sizeLabels[i], v -> {
                editorDrawSizeIdx = idx;
                drawingOverlay.setBrushWidthPx(dp(DRAW_SIZES_DP[idx]));
                refreshDrawBar();
            });
            editorSizeBtns.add(b);
            sizes.addView(b, new LinearLayout.LayoutParams(-2, -2));
        }
        editorEraserBtn = drawBarButton("Erase", v -> {
            drawingOverlay.setEraser(!drawingOverlay.isEraser());
            if (!drawingOverlay.isEraser()) drawingOverlay.setBrushColor(DRAW_COLORS[editorDrawColorIdx]);
            refreshDrawBar();
        });
        sizes.addView(editorEraserBtn, new LinearLayout.LayoutParams(-2, -2));
        editorDrawBar.addView(sizes, new LinearLayout.LayoutParams(-2, -2));

        // Row 3 — undo / redo / done
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(android.view.Gravity.CENTER_VERTICAL);
        editorUndoBtn = drawBarButton("Undo", v -> drawingOverlay.undo());
        editorRedoBtn = drawBarButton("Redo", v -> drawingOverlay.redo());
        TextView done = drawBarButton("Done", v -> {
            editorDrawMode = false;
            drawingOverlay.setDrawEnabled(false);
        });
        actions.addView(editorUndoBtn, new LinearLayout.LayoutParams(-2, -2));
        actions.addView(editorRedoBtn, new LinearLayout.LayoutParams(-2, -2));
        actions.addView(done, new LinearLayout.LayoutParams(-2, -2));
        editorDrawBar.addView(actions, new LinearLayout.LayoutParams(-2, -2));

        android.widget.FrameLayout.LayoutParams barLp = new android.widget.FrameLayout.LayoutParams(
                -2, -2, android.view.Gravity.BOTTOM | android.view.Gravity.START);
        barLp.setMargins(dp(8), 0, 0, dp(12));
        stickerOverlayFrame.addView(editorDrawBar, barLp);

        drawingOverlay.setBrushColor(DRAW_COLORS[editorDrawColorIdx]);
        drawingOverlay.setBrushWidthPx(dp(DRAW_SIZES_DP[editorDrawSizeIdx]));
        drawingOverlay.setListener(new StatusDrawOverlayView.Listener() {
            @Override public void onModeChanged(boolean enabled) {
                editorDrawMode = enabled;
                setRailIconActive(editorDrawIcon, enabled);
                if (editorDrawBar == null) return;
                editorDrawBar.setVisibility(enabled ? View.VISIBLE : View.GONE);
                if (enabled) {
                    // keep the bar clear of the right-hand tool rail
                    editorDrawBar.bringToFront();
                    refreshDrawBar();
                }
            }
            @Override public void onHistoryChanged(boolean canUndo, boolean canRedo) {
                if (editorUndoBtn != null) editorUndoBtn.setAlpha(canUndo ? 1f : 0.35f);
                if (editorRedoBtn != null) editorRedoBtn.setAlpha(canRedo ? 1f : 0.35f);
            }
        });
        setRailIconActive(editorDrawIcon, false);
        refreshDrawBar();
        if (editorUndoBtn != null) editorUndoBtn.setAlpha(0.35f);
        if (editorRedoBtn != null) editorRedoBtn.setAlpha(0.35f);
    }

    private void refreshDrawBar() {
        if (drawingOverlay == null) return;
        boolean eraser = drawingOverlay.isEraser();
        for (int i = 0; i < editorSwatchBgs.size(); i++) {
            boolean sel = !eraser && i == editorDrawColorIdx;
            editorSwatchBgs.get(i).setStroke(sel ? dp(3) : dp(1), sel ? 0xFFFFFFFF : 0x66FFFFFF);
        }
        for (int i = 0; i < editorSizeBtns.size(); i++)
            setDrawBarActive(editorSizeBtns.get(i), i == editorDrawSizeIdx);
        if (editorEraserBtn != null) setDrawBarActive(editorEraserBtn, eraser);
    }

    private void onStatusEditorTool(String action, View anchor) {
        if (pickedImage == null && pickedVideo == null) {
            toast(R.string.ns_toast_pehle_photo_ya_video_select);
            return;
        }
        if (pickedVideo != null) {
            if ("Text".equals(action) || "Mention".equals(action)
                    || "Restyle".equals(action) || "Effects".equals(action)
                    || "Draw".equals(action)) {
                // ReelEditor already bakes these edits into video output.
                if (!editorVideoToolHintShown) {
                    editorVideoToolHintShown = true;
                    toast(R.string.ns_toast_video_par_textdraweffects_reel_editor);
                }
                openAdvanceEditingForPickedVideo();
                return;
            }
            if ("Label AI".equals(action)) {
                toast(R.string.ns_toast_ai_label_abhi_photo_status);
                return;
            }
        }
        switch (action) {
            case "Fit":
                fitPhotoIntoSafeArea();
                break;
            case "Guide":
                editorSafeAreaPinned = !editorSafeAreaPinned;
                if (editorSafeArea != null) {
                    editorSafeArea.setPinned(editorSafeAreaPinned);
                    if (editorSafeAreaPinned) editorSafeArea.show(); else editorSafeArea.hideLater(0L);
                }
                View gRow = editorToolRows.get("Guide");
                if (gRow instanceof LinearLayout && ((LinearLayout) gRow).getChildCount() > 1
                        && ((LinearLayout) gRow).getChildAt(1) instanceof TextView)
                    setRailIconActive((TextView) ((LinearLayout) gRow).getChildAt(1), editorSafeAreaPinned);
                break;
            case "Text":
                showEditorTextDialog(false);
                break;
            case "Stickers":
            case "Music":
                openStickerPicker();
                break;
            case "Restyle":
            case "Effects":
                openAdvanceEditingForPickedMedia();
                break;
            case "Mention":
                showEditorTextDialog(true);
                break;
            case "Draw":
                if (drawingOverlay != null) {
                    editorDrawMode = !drawingOverlay.isDrawEnabled();
                    drawingOverlay.setDrawEnabled(editorDrawMode); // listener updates bar + icon
                }
                break;
            case "Save":
                saveEditorPreviewToGallery();
                break;
            case "Label AI":
                toggleAiLabel();
                break;
            case "Timer":
                showDisplayDurationPicker();
                break;
            case "More":
                showEditorMoreMenu(anchor);
                break;
        }
    }

    // ── v587: text tool style state ───────────────────────────────────────
    private int editorTextColorIdx = 0;
    private int editorTextFontIdx = 1;   // Bold (previous fixed look)
    private int editorTextAlignIdx = 0;  // 0 center, 1 left, 2 right
    private int editorTextBgMode = 0;    // 0 none, 1 solid, 2 dim
    private int editorTextSizeSp = 30;
    private static final String[] TEXT_FONT_NAMES = {"Classic", "Bold", "Serif", "Mono", "Italic"};
    private static final String[] TEXT_ALIGN_NAMES = {"Center", "Left", "Right"};
    private static final String[] TEXT_BG_NAMES = {"No bg", "Solid", "Dim"};

    private Typeface editorTextTypeface(int idx) {
        switch (idx) {
            case 0: return Typeface.create(Typeface.DEFAULT, Typeface.NORMAL);
            case 2: return Typeface.create(Typeface.SERIF, Typeface.BOLD);
            case 3: return Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
            case 4: return Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC);
            default: return Typeface.create(Typeface.DEFAULT, Typeface.BOLD);
        }
    }

    private static boolean isLightColor(int c) {
        return (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f > 0.6f;
    }

    /** Applies the current text style to the on-canvas overlay or the dialog's live preview. */
    private void applyEditorTextStyle(TextView tv) {
        int color = DRAW_COLORS[editorTextColorIdx];
        tv.setTypeface(editorTextTypeface(editorTextFontIdx));
        tv.setTextSize(editorTextSizeSp);
        int hg = editorTextAlignIdx == 1 ? android.view.Gravity.START
                : editorTextAlignIdx == 2 ? android.view.Gravity.END
                : android.view.Gravity.CENTER_HORIZONTAL;
        tv.setGravity(android.view.Gravity.CENTER_VERTICAL | hg);
        if (editorTextBgMode == 1) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(color);
            bg.setCornerRadius(dp(10));
            tv.setBackground(bg);
            tv.setTextColor(isLightColor(color) ? Color.BLACK : Color.WHITE);
            tv.setShadowLayer(0, 0, 0, 0);
        } else if (editorTextBgMode == 2) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0x99000000);
            bg.setCornerRadius(dp(10));
            tv.setBackground(bg);
            tv.setTextColor(color);
            tv.setShadowLayer(0, 0, 0, 0);
        } else {
            tv.setBackground(null);
            tv.setTextColor(color);
            tv.setShadowLayer(dp(4), 0, dp(2), isLightColor(color) ? Color.BLACK : Color.WHITE);
        }
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
    }

    private void showEditorTextDialog(boolean mentionOnly) {
        if (templateMode && tplTextMode == 1 && editorTextOverlay != null) { // v750: poster locked the template text
            toast(R.string.ns_tpl_text_locked);
            return;
        }
        // snapshot so Cancel / back restores the previous style
        final int sColor = editorTextColorIdx, sFont = editorTextFontIdx, sAlign = editorTextAlignIdx,
                sBg = editorTextBgMode, sSize = editorTextSizeSp;
        final Runnable restore = () -> {
            editorTextColorIdx = sColor; editorTextFontIdx = sFont; editorTextAlignIdx = sAlign;
            editorTextBgMode = sBg; editorTextSizeSp = sSize;
        };

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(0xFF1A1A1A);
        rootBg.setCornerRadius(dp(16));
        root.setBackground(rootBg);

        EditText input = new EditText(this);
        input.setMinLines(2);
        input.setMaxLines(5);
        input.setHint(mentionOnly ? "@username" : "Type something");
        input.setHintTextColor(0x88FFFFFF);
        String current = editorTextOverlay == null ? "" : editorTextOverlay.getText().toString();
        if (mentionOnly && !current.startsWith("@")) current = "";
        input.setText(current);
        input.setSelection(input.length());
        applyEditorTextStyle(input);
        root.addView(input, new LinearLayout.LayoutParams(-1, -2));

        // colours
        LinearLayout colors = new LinearLayout(this);
        colors.setOrientation(LinearLayout.HORIZONTAL);
        colors.setGravity(android.view.Gravity.CENTER);
        final java.util.ArrayList<GradientDrawable> swatches = new java.util.ArrayList<>();
        final Runnable refreshSwatches = () -> {
            for (int i = 0; i < swatches.size(); i++) {
                boolean sel = i == editorTextColorIdx;
                swatches.get(i).setStroke(sel ? dp(3) : dp(1), sel ? 0xFFFFFFFF : 0x66FFFFFF);
            }
        };
        for (int i = 0; i < DRAW_COLORS.length; i++) {
            final int idx = i;
            View sw = new View(this);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(DRAW_COLORS[i]);
            sw.setBackground(g);
            swatches.add(g);
            sw.setContentDescription("Text colour " + (i + 1));
            sw.setOnClickListener(v -> {
                editorTextColorIdx = idx;
                applyEditorTextStyle(input);
                refreshSwatches.run();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(30), dp(30));
            lp.setMargins(dp(3), dp(10), dp(3), dp(6));
            colors.addView(sw, lp);
        }
        refreshSwatches.run();
        root.addView(colors, new LinearLayout.LayoutParams(-1, -2));

        // font / align / background cyclers
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(android.view.Gravity.CENTER);
        final TextView[] chip = new TextView[3];
        final Runnable refreshChips = () -> {
            chip[0].setText(TEXT_FONT_NAMES[editorTextFontIdx]);
            chip[1].setText(TEXT_ALIGN_NAMES[editorTextAlignIdx]);
            chip[2].setText(TEXT_BG_NAMES[editorTextBgMode]);
        };
        chip[0] = drawBarButton("", v -> {
            editorTextFontIdx = (editorTextFontIdx + 1) % TEXT_FONT_NAMES.length;
            applyEditorTextStyle(input);
            ((TextView) v).setText(TEXT_FONT_NAMES[editorTextFontIdx]);
        });
        chip[1] = drawBarButton("", v -> {
            editorTextAlignIdx = (editorTextAlignIdx + 1) % TEXT_ALIGN_NAMES.length;
            applyEditorTextStyle(input);
            ((TextView) v).setText(TEXT_ALIGN_NAMES[editorTextAlignIdx]);
        });
        chip[2] = drawBarButton("", v -> {
            editorTextBgMode = (editorTextBgMode + 1) % TEXT_BG_NAMES.length;
            applyEditorTextStyle(input);
            ((TextView) v).setText(TEXT_BG_NAMES[editorTextBgMode]);
        });
        for (TextView c : chip) {
            setDrawBarActive(c, true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(dp(4), 0, dp(4), 0);
            chips.addView(c, lp);
        }
        refreshChips.run();
        root.addView(chips, new LinearLayout.LayoutParams(-1, -2));

        // size
        SeekBar size = new SeekBar(this);
        size.setMax(40); // 16sp … 56sp
        size.setProgress(Math.max(0, Math.min(40, editorTextSizeSp - 16)));
        size.setContentDescription("Text size");
        size.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                editorTextSizeSp = 16 + progress;
                applyEditorTextStyle(input);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        LinearLayout.LayoutParams sizeLp = new LinearLayout.LayoutParams(-1, -2);
        sizeLp.topMargin = dp(10);
        root.addView(size, sizeLp);

        androidx.appcompat.app.AlertDialog.Builder builder = new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(mentionOnly ? "Add mention" : "Add text")
                .setView(root)
                .setPositiveButton("Done", (dialog, which) -> {
                    String entered = input.getText() == null ? "" : input.getText().toString().trim();
                    if (mentionOnly && !entered.isEmpty() && !entered.startsWith("@")) entered = "@" + entered;
                    if (!entered.isEmpty()) {
                        if (mentionOnly) {
                            String existing = binding.etText.getText() == null
                                    ? "" : binding.etText.getText().toString().trim();
                            String combined = existing.isEmpty() ? entered : existing + " " + entered;
                            binding.etText.setText(combined); // keep server-side mention resolution working
                            setEditorTextOverlay(combined);
                        } else {
                            setEditorTextOverlay(entered);
                        }
                    } else {
                        restore.run();
                    }
                })
                .setNegativeButton("Cancel", (dialog, which) -> restore.run())
                .setOnCancelListener(dialog -> restore.run());
        if (editorTextOverlay != null && !mentionOnly) {
            builder.setNeutralButton("Remove", (dialog, which) -> setEditorTextOverlay(""));
        }
        AlertDialogStyler.showRounded(builder.create());
    }

    private void setEditorTextOverlay(String text) {
        if (stickerOverlayFrame == null) return;
        if (text == null || text.trim().isEmpty()) {
            removeEditorTextOverlayView(true);
            return;
        }
        if (editorTextOverlay == null) {
            editorTextOverlay = new TextView(this);
            editorTextOverlay.setContentDescription(getString(R.string.status_text_overlay_desc));
            editorTextSticker = StatusStickerOverlayView.wrapContent(this, editorTextOverlay,
                    StatusStickerOverlayView.TYPE_TEXT);
            android.widget.FrameLayout.LayoutParams textLp =
                    new android.widget.FrameLayout.LayoutParams(-2, -2,
                            android.view.Gravity.CENTER);
            stickerOverlayFrame.addView(editorTextSticker, textLp);
            wireStickerEngine(editorTextSticker);
            pushPresenceUndo(UA_ADD, editorTextSticker, null, -1, editorTextOverlay);   // v651: text add is undoable
            // tap on an already-selected text edits it; first tap just selects it (bar + handle appear)
            editorTextSticker.setOnStickerTappedListener(sv -> {
                if (touchPrevSelected == sv) showEditorTextDialog(false);
                else showStickerSizeBar(sv);
            });
            stickerOverlayFrame.setOnClickListener(v -> hideStickerSizeBar());
        }
        editorTextOverlay.setMaxWidth(Math.max(dp(120), stickerOverlayFrame.getWidth() - dp(105)));
        applyEditorTextStyle(editorTextOverlay);
        editorTextOverlay.setText(text);
        editorTextOverlay.setVisibility(View.VISIBLE);
        if (templateMode && tplTextPending && !text.equals(tplPlaceholderText)) { // v750: placeholder replaced by the viewer's own text
            tplTextPending = false;
            if (editorTextSticker != null) editorTextSticker.setAlpha(1f);
            refreshTemplateGate();
        }
        if (editorToolRail != null) editorToolRail.bringToFront();
        if (editorDrawBar != null && editorDrawBar.getVisibility() == View.VISIBLE) editorDrawBar.bringToFront();
    }

    /** @param record true = a user delete (undoable); false = a reset (media swapped) → history of the text is dropped. */
    private void removeEditorTextOverlayView(boolean record) {
        if (editorTextSticker != null) {
            final StatusStickerOverlayView s = editorTextSticker;
            if (record && stickerOverlayFrame != null && s.getParent() == stickerOverlayFrame) {
                pushPresenceUndo(UA_REMOVE, s, s.captureState(), stickerOverlayFrame.indexOfChild(s), editorTextOverlay);
            }
            if (s == selectedSticker) hideStickerSizeBar();
            if (stickerOverlayFrame != null) stickerOverlayFrame.removeView(s);
            editorTextSticker = null;
            if (record) clearTemplateTextPending();   // v763: user cleared/deleted it (not an editor reset)
            if (!record) purgeUndoFor(s);
        }
        editorTextOverlay = null;
    }

    private void toggleAiLabel() {
        editorAiLabelEnabled = !editorAiLabelEnabled;
        if (editorAiLabel == null && stickerOverlayFrame != null) {
            editorAiLabel = new TextView(this);
            editorAiLabel.setText("AI-generated");
            editorAiLabel.setTextColor(Color.WHITE);
            editorAiLabel.setTextSize(11);
            editorAiLabel.setPadding(dp(10), dp(6), dp(10), dp(6));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xCC202124);
            bg.setCornerRadius(dp(16));
            editorAiLabel.setBackground(bg);
            stickerOverlayFrame.addView(editorAiLabel,
                    new android.widget.FrameLayout.LayoutParams(-2, -2,
                            android.view.Gravity.BOTTOM | android.view.Gravity.START));
        }
        if (editorAiLabel != null) editorAiLabel.setVisibility(editorAiLabelEnabled ? View.VISIBLE : View.GONE);
        if (editorToolRail != null) editorToolRail.bringToFront();
        toast(editorAiLabelEnabled ? "AI label added to preview" : "AI label removed");
    }

    // ── Status play duration (photo/text only; a video plays for its own length) ──
    private static final int[] DISPLAY_MS_OPTIONS = {3000, 5000, 7000, 10000, 15000, 30000};
    private int selectedDisplayMs = 5000;   // Instagram-style default

    private static final String PREFS_UI = "status_editor_prefs";
    private static final String KEY_DISPLAY_MS = "display_ms";

    /** Restores the last chosen play time and wires the publish-step button. */
    private void setupDisplayDurationButton() {
        try {
            int saved = getSharedPreferences(PREFS_UI, MODE_PRIVATE).getInt(KEY_DISPLAY_MS, 5000);
            for (int o : DISPLAY_MS_OPTIONS) if (o == saved) selectedDisplayMs = saved;
        } catch (Exception ignored) {}
        View b = binding.getRoot().findViewWithTag("btn_display_duration");
        if (b != null) b.setOnClickListener(v -> showDisplayDurationPicker());
        updateDisplayDurationUi();
    }

    /** Keeps the publish-step button and the rail Timer tool (label + highlight) in sync with the choice. */
    private void updateDisplayDurationUi() {
        boolean video = pickedVideo != null;
        View b = binding.getRoot().findViewWithTag("btn_display_duration");
        if (b instanceof Button) {
            ((Button) b).setText(video ? "▶ Video length" : "▶ " + (selectedDisplayMs / 1000) + " sec");
            b.setAlpha(video ? 0.5f : 1f);
        }
        View row = editorToolRows != null ? editorToolRows.get("Timer") : null;
        if (row instanceof LinearLayout && ((LinearLayout) row).getChildCount() >= 2) {
            View l = ((LinearLayout) row).getChildAt(0), ic = ((LinearLayout) row).getChildAt(1);
            boolean custom = !video && selectedDisplayMs != 5000;
            if (l instanceof TextView) ((TextView) l).setText(custom ? (selectedDisplayMs / 1000) + "s" : "Timer");
            if (ic instanceof TextView) setRailIconActive((TextView) ic, custom);
        }
    }

    /** Longer text / attached music needs more time than the 5s default. */
    private int suggestedDisplayMs() {
        int chars = 0;
        try {
            if (binding.etText.getText() != null) chars += binding.etText.getText().toString().trim().length();
            if (binding.etCaption != null && binding.etCaption.getText() != null)
                chars += binding.etCaption.getText().toString().trim().length();
        } catch (Exception ignored) {}
        int ms = chars > 220 ? 15000 : chars > 120 ? 10000 : chars > 50 ? 7000 : 5000;
        if (musicStickerInComposer != null) ms = Math.max(ms, 10000);
        return ms;
    }

    private void showDisplayDurationPicker() {
        if (pickedVideo != null) { toast(R.string.ns_toast_video_plays_for_its_own); return; }
        final BottomSheetDialog sheet = new BottomSheetDialog(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(20));

        TextView title = new TextView(this);
        title.setText("Status duration");
        title.setTextSize(18);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(title);

        final int sug = suggestedDisplayMs();
        TextView sub = new TextView(this);
        StringBuilder note = new StringBuilder("How long this photo / text plays.");
        if (musicStickerInComposer != null) note.append("\n🎵 Music attached \u2014 10s or more fits a music clip better.");
        else if (sug != 5000) note.append("\n★ Suggested for your text: ").append(sug / 1000).append("s");
        sub.setText(note);
        sub.setTextSize(13);
        sub.setPadding(0, dp(4), 0, dp(12));
        root.addView(sub);

        // live preview bar: runs for the REAL selected time
        final android.widget.ProgressBar bar = new android.widget.ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        final int[] sel = { selectedDisplayMs };
        final android.animation.ObjectAnimator[] anim = new android.animation.ObjectAnimator[1];
        final Runnable restartPreview = () -> {
            if (anim[0] != null) anim[0].cancel();
            bar.setProgress(0);
            anim[0] = android.animation.ObjectAnimator.ofInt(bar, "progress", 0, 1000);
            anim[0].setDuration(sel[0]);
            anim[0].setInterpolator(new android.view.animation.LinearInterpolator());
            anim[0].start();
        };
        root.addView(bar, new LinearLayout.LayoutParams(-1, dp(6)));

        final java.util.List<com.google.android.material.button.MaterialButton> chips = new java.util.ArrayList<>();
        final Runnable paintChips = () -> {
            for (int i = 0; i < chips.size(); i++) {
                boolean on = DISPLAY_MS_OPTIONS[i] == sel[0];
                chips.get(i).setAlpha(on ? 1f : 0.55f);
                chips.get(i).setStrokeWidth(on ? dp(2) : dp(1));
            }
        };
        LinearLayout rowL = null;
        for (int i = 0; i < DISPLAY_MS_OPTIONS.length; i++) {
            if (i % 3 == 0) {
                rowL = new LinearLayout(this);
                rowL.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                rlp.topMargin = dp(10);
                root.addView(rowL, rlp);
            }
            final int ms = DISPLAY_MS_OPTIONS[i];
            com.google.android.material.button.MaterialButton chip = new com.google.android.material.button.MaterialButton(
                    this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            chip.setText((ms / 1000) + "s" + (ms == sug && sug != 5000 ? " ★" : (ms == 5000 ? " (default)" : "")));
            chip.setAllCaps(false);
            chip.setOnClickListener(v -> { sel[0] = ms; paintChips.run(); restartPreview.run(); });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(46), 1f);
            clp.setMargins(dp(3), 0, dp(3), 0);
            rowL.addView(chip, clp);
            chips.add(chip);
        }
        paintChips.run();

        com.google.android.material.button.MaterialButton done = new com.google.android.material.button.MaterialButton(this);
        done.setText("Done");
        done.setOnClickListener(v -> {
            selectedDisplayMs = sel[0];
            try { getSharedPreferences(PREFS_UI, MODE_PRIVATE).edit().putInt(KEY_DISPLAY_MS, selectedDisplayMs).apply(); }
            catch (Exception ignored) {}
            updateDisplayDurationUi();
            sheet.dismiss();
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, dp(48));
        dlp.topMargin = dp(16);
        root.addView(done, dlp);

        sheet.setOnDismissListener(d -> { if (anim[0] != null) anim[0].cancel(); });
        sheet.setContentView(root);
        sheet.show();
        restartPreview.run();
    }

    private void showEditorMoreMenu(View anchor) {
        if (anchor == null) anchor = editorToolRail;
        if (anchor == null) return;
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add("Reset photo position");
        menu.getMenu().add("Clear drawing");
        menu.getMenu().add("Remove text");
        menu.setOnMenuItemClickListener(item -> {
            String title = item.getTitle().toString();
            if ("Reset photo position".equals(title)) {
                resetEditorMediaTransform(true);
            } else if ("Clear drawing".equals(title) && drawingOverlay != null) {
                drawingOverlay.clearDrawing();
            } else if ("Remove text".equals(title)) {
                setEditorTextOverlay("");
            }
            return true;
        });
        menu.show();
    }

    private void saveEditorPreviewToGallery() {
        if (pickedImage == null || stickerOverlayFrame == null) {
            toast(R.string.ns_toast_gallery_save_is_available_for);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT < 29
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            if (legacySavePermissionLauncher != null)
                legacySavePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            return;
        }
        final Bitmap preview;
        try {
            preview = renderStoryCanvas(true);
        } catch (Exception e) {
            toast(R.string.ns_toast_preview_is_still_loading_try);
            return;
        }
        com.callx.app.utils.StatusBg.IO.execute(() -> {
            Uri savedUri = null;
            try {
                String name = "CallX_Status_" + System.currentTimeMillis() + ".jpg";
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                    values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    values.put(MediaStore.Images.Media.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_PICTURES + "/CallX/Statuses");
                    values.put(MediaStore.Images.Media.IS_PENDING, 1);
                    savedUri = getContentResolver().insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                    if (savedUri == null) throw new java.io.IOException("Could not create gallery image");
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(savedUri)) {
                        if (out == null || !preview.compress(Bitmap.CompressFormat.JPEG, 94, out))
                            throw new java.io.IOException("Could not write gallery image");
                    }
                    ContentValues ready = new ContentValues();
                    ready.put(MediaStore.Images.Media.IS_PENDING, 0);
                    getContentResolver().update(savedUri, ready, null, null);
                } else {
                    String path = MediaStore.Images.Media.insertImage(
                            getContentResolver(), preview, name, "CallX status preview");
                    if (path == null) throw new java.io.IOException("Could not save gallery image");
                    savedUri = Uri.parse(path);
                }
            } catch (Exception e) {
                if (savedUri != null) {
                    try { getContentResolver().delete(savedUri, null, null); } catch (Exception ignored) {}
                }
            } finally {
                preview.recycle();
            }
            final Uri result = savedUri;
            runOnUiThread(() -> {
                if (result != null) toast(R.string.ns_toast_saved_to_picturescallxstatuses);
                else toast(R.string.ns_toast_could_not_save_story_preview);
            });
        });
    }

    /**
     * Snapshot the actual editor layers at story ratio. Tool buttons and
     * media controls are excluded; interactive stickers are excluded for
     * status uploads (they are stored as JSON and rendered by the viewer).
     */
    private Bitmap renderStoryCanvas(boolean includeStickers) {
        com.callx.app.utils.StatusPerf.begin("StatusCompose#renderCanvas");
        try { return renderStoryCanvasImpl(includeStickers); }
        finally { com.callx.app.utils.StatusPerf.end(); }
    }

    private Bitmap renderStoryCanvasImpl(boolean includeStickers) {
        if (stickerOverlayFrame == null || stickerOverlayFrame.getWidth() <= 0
                || stickerOverlayFrame.getHeight() <= 0
                || binding.ivPreview.getDrawable() == null
                || editorBlurBackground == null || editorBlurBackground.getDrawable() == null) {
            throw new IllegalStateException("Editor layers are not ready");
        }
        final int outputWidth = 1440; // was 1080: the preview view is ~1000px, so 1080 UP-scaled it (soft photo edge)
        final int outputHeight = Math.max(1, Math.round(outputWidth
                * stickerOverlayFrame.getHeight() / (float) stickerOverlayFrame.getWidth()));
        Bitmap output = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(output);
        canvas.setDrawFilter(new android.graphics.PaintFlagsDrawFilter(0,
                android.graphics.Paint.FILTER_BITMAP_FLAG | android.graphics.Paint.ANTI_ALIAS_FLAG
                        | android.graphics.Paint.DITHER_FLAG)); // smooth (not nearest) scaling of the photo layer
        canvas.scale(outputWidth / (float) stickerOverlayFrame.getWidth(),
                outputHeight / (float) stickerOverlayFrame.getHeight());

        ArrayList<View> hidden = new ArrayList<>();
        ArrayList<Integer> oldVisibility = new ArrayList<>();
        int frameVisibility = stickerOverlayFrame.getVisibility();
        if (frameVisibility != View.VISIBLE) stickerOverlayFrame.setVisibility(View.VISIBLE);
        hideForSnapshot(editorToolRail, hidden, oldVisibility);
        hideForSnapshot(editorSafeArea, hidden, oldVisibility); // guide must never be burned into the photo
        hideForSnapshot(binding.btnDiscardMedia, hidden, oldVisibility);
        hideForSnapshot(binding.ivVideoHint, hidden, oldVisibility);
        if (!includeStickers) {
            for (int i = 0; i < stickerOverlayFrame.getChildCount(); i++) {
                View child = stickerOverlayFrame.getChildAt(i);
                if (child instanceof StatusStickerOverlayView && child != editorTextSticker // text has its own rule below
                        && !isPhotoLayerView(child))                                         // v732: photo layers are pixels, always baked
                    hideForSnapshot(child, hidden, oldVisibility);
            }
        }
        for (View extra : snapshotHideExtra) hideForSnapshot(extra, hidden, oldVisibility); // v768: video boxes are drawn by the compositor
        hideForSnapshot(stickerSizeBar, hidden, oldVisibility);
        hideForSnapshot(editorDrawBar, hidden, oldVisibility);
        // Text kept as an overlay layer (see pendingTextOverlayJson) must not also be burned into the photo.
        if (!includeStickers && pendingTextOverlayJson != null) hideForSnapshot(editorTextSticker, hidden, oldVisibility);
        try {
            stickerOverlayFrame.draw(canvas);
        } finally {
            for (int i = 0; i < hidden.size(); i++)
                hidden.get(i).setVisibility(oldVisibility.get(i));
            if (frameVisibility != View.VISIBLE)
                stickerOverlayFrame.setVisibility(frameVisibility);
        }
        return output;
    }

    private void hideForSnapshot(View view, ArrayList<View> hidden, ArrayList<Integer> oldVisibility) {
        if (view == null || view.getVisibility() != View.VISIBLE) return;
        hidden.add(view);
        oldVisibility.add(view.getVisibility());
        view.setVisibility(View.GONE);
    }

    /**
     * If this activity was launched from a ➕ Add Yours sticker tap
     * (StatusViewerActivity.openAddYoursComposer), auto-attaches that same
     * sticker here so the viewer doesn't have to re-type the prompt — they
     * just add their media/text and post to continue the chain.
     */
    private void applyPrefillStickerIfAny() {
        String prefillJson = getIntent().getStringExtra(EXTRA_PREFILL_STICKER_JSON);
        if (prefillJson == null || prefillJson.isEmpty()) return;

        // Wait a frame so the overlay frame has real dimensions before the
        // sticker is measured/positioned (mirrors addStickerOverlay's own
        // width fallback, but this runs before any layout pass at all).
        if (stickerOverlayFrame != null) {
            stickerOverlayFrame.post(() -> {
                addedStickerJsons.add(prefillJson);
                addStickerOverlay(prefillJson);
            });
        }
        applyAddYoursTemplate(prefillJson); // v578: same look as the chain starter's story

        String toastMsg = getIntent().getStringExtra(EXTRA_PREFILL_TOAST);
        if (toastMsg != null && !toastMsg.isEmpty()) {
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
    }

    /** Open the sticker type picker sheet. */
    private void openStickerPicker() {
        // Music sticker → after picking a song, Reels' "Adjust Music" screen opens over THIS
        // status's photo/video so the poster picks which part of the song plays.
        Uri musicMedia = pickedVideo != null ? pickedVideo : pickedImage;
        StatusStickerPickerSheet.MusicPreviewMedia previewMedia = (musicMedia != null
                && !"http".equalsIgnoreCase(musicMedia.getScheme())
                && !"https".equalsIgnoreCase(musicMedia.getScheme()))
                ? new StatusStickerPickerSheet.MusicPreviewMedia(musicMedia.toString(), pickedVideo != null)
                : null; // text-only / web-gif status: no media to preview over → old direct-add path
        StatusStickerPickerSheet.show(this, previewMedia, result -> {
            addedStickerJsons.add(result.json);
            addStickerOverlay(result.json);
            Toast.makeText(this,
                getString(R.string.ns_sticker_added_drag, getStickerAddedLabel(result.type)),
                Toast.LENGTH_SHORT).show();
        });
    }

    // ── Music sticker re-edit (tap sticker → Adjust / Mix with the saved values) ──────────────
    private androidx.activity.result.ActivityResultLauncher<Intent> musicReeditAdjustLauncher, musicReeditMixLauncher;
    private com.callx.app.stickers.StatusStickerOverlayView reeditSticker;
    private String reId = "", reTitle = "", reArtist = "", reCover = "", reUrl = "";
    private int reStart, reEnd;
    private boolean reAdjusted = false;       // Adjust returned OK in this edit session
    private boolean musicReeditInPlace = false; // suppress the "replaced" toast while editing

    /** Local photo/video this status is built on, or null (text-only / web media → no re-edit). */
    private Uri musicEditMedia() {
        Uri m = pickedVideo != null ? pickedVideo : pickedImage;
        if (m == null) return null;
        String sc = m.getScheme();
        if ("http".equalsIgnoreCase(sc) || "https".equalsIgnoreCase(sc)) return null;
        return m;
    }

    private void startMusicReedit(com.callx.app.stickers.StatusStickerOverlayView st, boolean adjustFirst) {
        hideStickerSizeBar();
        String url = st.getMusicSoundUrl();
        if (url == null || url.isEmpty()) { toast(R.string.sticker_toast_music_no_audio); return; }
        if (musicEditMedia() == null) { toast(R.string.sticker_toast_music_edit_unavailable); return; }
        reeditSticker = st;
        reUrl    = url.replace("\\/", "/");
        reId     = nz(st.getMusicSoundId());
        reTitle  = nz(st.getMusicSong());
        reArtist = nz(st.getMusicArtist());
        reCover  = nz(st.getMusicCoverUrl());
        reStart  = st.getMusicStartMs();
        reEnd    = st.getMusicEndMs();
        reAdjusted = false;
        boolean ok = adjustFirst ? launchReeditAdjust() : launchReeditMixer();
        if (!ok) { reeditSticker = null; toast(R.string.sticker_toast_music_editor_failed); }
    }

    private static String nz(String s) { return s != null ? s : ""; }

    private boolean launchReeditAdjust() {
        try {
            Uri media = musicEditMedia();
            Intent i = new Intent(this, Class.forName("com.callx.app.editor.ReelPhotoMusicTrimActivity"));
            java.util.ArrayList<String> photos = new java.util.ArrayList<>();
            if (pickedVideo == null && media != null) photos.add(media.toString());
            i.putStringArrayListExtra("trim_photo_uris", photos);
            i.putExtra("trim_slide_ms", 3000);
            if (pickedVideo != null && media != null) {
                i.putExtra("trim_video_uri", media.toString());
                i.putExtra("trim_video_is_file_path", false);
            }
            i.putExtra("trim_sound_id",     reId);
            i.putExtra("trim_sound_title",  reTitle);
            i.putExtra("trim_sound_artist", reArtist);
            i.putExtra("trim_sound_url",    reUrl);
            i.putExtra("trim_sound_cover",  reCover);
            if (reEnd > reStart) {
                i.putExtra("trim_initial_start_ms", reStart);
                i.putExtra("trim_initial_end_ms",   reEnd);
            }
            musicReeditAdjustLauncher.launch(i);
            return true;
        } catch (Exception e) { return false; }
    }

    private void onMusicReeditAdjustResult(int resultCode, @Nullable Intent data) {
        if (reeditSticker == null) return;
        if (resultCode != RESULT_OK || data == null) { reeditSticker = null; return; } // cancelled → no change
        String id = data.getStringExtra("result_sound_id"), title = data.getStringExtra("result_sound_title");
        String artist = data.getStringExtra("result_sound_artist"), url = data.getStringExtra("result_sound_url");
        String cover = data.getStringExtra("result_sound_cover");
        boolean trackChanged = url != null && !url.isEmpty() && !url.replace("\\/", "/").equals(reUrl);
        if (url != null && !url.isEmpty()) reUrl = url;
        if (id != null && !id.isEmpty()) reId = id;
        if (title != null && !title.isEmpty()) reTitle = title;
        if (artist != null) reArtist = artist;
        if (cover != null && !cover.isEmpty()) reCover = cover; else if (trackChanged) reCover = "";
        reStart = data.getIntExtra("result_start_ms", 0);
        reEnd   = data.getIntExtra("result_end_ms", 0);
        reAdjusted = true;
        // Adjust → Done → Mix Audio (same chain as when the sticker was first added).
        if (!launchReeditMixer()) applyMusicReedit(null);
    }

    private boolean launchReeditMixer() {
        try {
            Uri media = musicEditMedia();
            com.callx.app.stickers.StatusStickerOverlayView st = reeditSticker;
            Intent i = new Intent(this, Class.forName("com.callx.app.editor.ReelAudioMixerActivity"));
            if (pickedVideo != null && media != null) {
                i.putExtra("mixer_video_uri", media.toString());
                i.putExtra("mixer_is_file", false);
            } else if (media != null) {
                i.putExtra("mixer_photo_uri", media.toString());
            }
            i.putExtra("mixer_music_url",    reUrl);
            i.putExtra("mixer_music_title",  reTitle);
            i.putExtra("mixer_music_artist", reArtist);
            i.putExtra("mixer_sound_id",     reId);
            i.putExtra("mixer_music_start_ms", reStart);
            i.putExtra("mixer_music_end_ms",   reEnd);
            i.putExtra("mixer_status_mode", true);
            if (st != null && st.hasMusicMix()) {            // saved values come back on screen
                if (st.getMusicOrigVol() >= 0f) i.putExtra("mixer_init_orig_vol",  st.getMusicOrigVol());
                if (st.getMusicMixVol()  >= 0f) i.putExtra("mixer_init_music_vol", st.getMusicMixVol());
                i.putExtra("mixer_init_fade_in_ms",  st.getMusicFadeInMs());
                i.putExtra("mixer_init_fade_out_ms", st.getMusicFadeOutMs());
                i.putExtra("mixer_init_pitch",       st.getMusicPitch());
            }
            musicReeditMixLauncher.launch(i);
            return true;
        } catch (Exception e) { return false; }
    }

    private void onMusicReeditMixResult(int resultCode, @Nullable Intent data) {
        if (reeditSticker == null) return;
        if (resultCode == RESULT_OK && data != null) {
            // "Change" inside the mixer may have swapped the track (then range comes back 0/0).
            String url = data.getStringExtra("result_music_url");
            if (url != null && !url.isEmpty()) {
                if (!url.replace("\\/", "/").equals(reUrl)) reCover = "";
                reUrl = url;
            }
            String id = data.getStringExtra("result_music_id");
            String title = data.getStringExtra("result_music_title");
            String artist = data.getStringExtra("result_music_artist");
            if (id != null && !id.isEmpty()) reId = id;
            if (title != null && !title.isEmpty()) reTitle = title;
            if (artist != null) reArtist = artist;
            reStart = data.getIntExtra("result_music_start_ms", reStart);
            reEnd   = data.getIntExtra("result_music_end_ms",   reEnd);
            float[] mix = {
                data.getFloatExtra("result_music_vol", 0.8f),
                pickedVideo != null ? data.getFloatExtra("result_orig_vol", 1.0f) : -1f,
                data.getIntExtra("result_fade_in_ms", 0),
                data.getIntExtra("result_fade_out_ms", 0),
                data.getFloatExtra("result_pitch_semitones", 0f)
            };
            applyMusicReedit(mix);
        } else if (reAdjusted) {
            applyMusicReedit(null); // Back from Mix: keep the new range, keep the old mix
        } else {
            reeditSticker = null;   // nothing changed
        }
    }

    /** Rebuilds the music sticker JSON (keeping its position/size) and swaps it in. mix = {musicVol, origVol, fadeIn, fadeOut, pitch} or null. */
    /** Music sticker "Options": the full Music Sticker Options sheet (style, colour, background, size, opacity,
     *  corner radius, rotate, auto-play, loop, show artist, shake). Acts live on the selected sticker. */
    private void openMusicOptionsSheet() {
        final com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (s == null || s.getParent() != stickerOverlayFrame || s.isLocked()) return;
        com.callx.app.stickers.MusicStickerOptionsSheet.show(this, s, () -> {
            // size / rotate / style may have moved or resized the card → keep the bar in sync with it
            if (stickerScaleSeek != null) stickerScaleSeek.setProgress(scaleToSeek(s.getStickerScale()));
            s.post(() -> positionStickerBar(s));
        });
    }

    /** Music sticker "Change style": classic → compact chip → big cover → mini bars. Swaps in place (same position/size). */
    private void cycleMusicStyle(com.callx.app.stickers.StatusStickerOverlayView st) {
        if (st == null || st.getParent() != stickerOverlayFrame || st.isLocked()) return;
        try {
            org.json.JSONObject o = new org.json.JSONObject(st.toJsonWithScale());
            int next = (st.getMusicStyle() + 1) % com.callx.app.stickers.StatusStickerOverlayView.MUSIC_STYLE_COUNT;
            o.put("style", next);
            musicReeditInPlace = true;
            undoSuppress = true;
            try { addStickerOverlay(o.toString()); } finally { musicReeditInPlace = false; undoSuppress = false; }
        } catch (Exception e) {
            toast(R.string.sticker_toast_music_update_failed);
        }
    }

    /** Music sticker "Change song": drops the current music sticker and opens the sticker picker (music first). */
    private void changeMusicSong() {
        com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (s == null || s.getParent() != stickerOverlayFrame || s.isLocked()) return;
        deleteSelectedSticker();                       // undo step: Undo brings the old song back
        stickerSizeBar.postDelayed(this::openStickerPicker, 260); // after the shrink animation
    }

    private void applyMusicReedit(@Nullable float[] mix) {
        com.callx.app.stickers.StatusStickerOverlayView st = reeditSticker;
        reeditSticker = null;
        if (st == null || st.getParent() != stickerOverlayFrame) return;
        try {
            org.json.JSONObject o = new org.json.JSONObject(st.toJsonWithScale());
            o.put("song", reTitle);
            o.put("artist", reArtist);
            o.put("albumArt", reCover);
            o.put("soundId", reId);
            o.put("soundUrl", reUrl);
            o.remove("startMs"); o.remove("endMs");
            if (reStart > 0) o.put("startMs", reStart);
            if (reEnd > reStart && reEnd > 0) o.put("endMs", reEnd);
            if (mix != null) {
                o.put("musicVol", Math.round(Math.max(0f, Math.min(1f, mix[0])) * 100f) / 100.0);
                o.remove("origVol");
                if (mix[1] >= 0f) o.put("origVol", Math.round(Math.min(1f, mix[1]) * 100f) / 100.0);
                o.remove("fadeInMs"); o.remove("fadeOutMs"); o.remove("pitch");
                if (mix[2] > 0) o.put("fadeInMs",  (int) mix[2]);
                if (mix[3] > 0) o.put("fadeOutMs", (int) mix[3]);
                if (mix[4] != 0f) o.put("pitch", Math.round(mix[4] * 10f) / 10.0);
            }
            musicReeditInPlace = true;
            undoSuppress = true;        // in-place edit → swap without a history step
            try { addStickerOverlay(o.toString()); } finally { musicReeditInPlace = false; undoSuppress = false; }
            toast(R.string.sticker_toast_music_updated);
        } catch (Exception e) {
            toast(R.string.sticker_toast_music_update_failed);
        }
    }

    private String getStickerAddedLabel(String type) {
        switch (type) {
            case "music":     return "🎵 Music sticker";
            case "countdown": return "⏳ Countdown";
            case "quiz":      return "🧠 Quiz sticker";
            case "question":  return "💬 Question box";
            case "poll":      return "🗳️ Poll sticker";
            case "slider":    return "🎚️ Slider sticker";
            case "mention":   return "👤 Mention sticker";
            case "hashtag":   return "#️⃣ Hashtag sticker";
            case "link":      return "🔗 Link sticker";
            case "addyours":  return "➕ Add Yours sticker";
            default:          return "✨ Sticker";
        }
    }

    // ── Music sticker: one-per-status + live preview (6a / 6b) ─────────────
    // The viewer plays the sticker's song the moment the status opens, but the
    // poster used to compose in total silence and could even add two music
    // stickers (only the last one ever played). Now: only ONE music sticker
    // exists at a time, and its song previews (looped) while composing.
    private StatusStickerOverlayView musicStickerInComposer;
    private android.media.MediaPlayer musicPreview;
    private boolean musicPreviewPrepared = false;
    private boolean composerResumed      = false; // preview only sounds while this screen is in front
    private boolean previewFocusLost     = false; // another app/call took audio focus
    private boolean previewDucked        = false;
    private StatusAudioFocusHelper previewFocus;  // lazily created
    private final StatusMusicClip previewClip = new StatusMusicClip(); // (5) same ~30s highlight the viewer will play
    private int previewStartMs = 0, previewEndMs = 0;

    { previewClip.setVolumeListener(() -> applyPreviewVolume()); } // fade-in/out ramp

    /** Duck × Mix Audio factor (music volume + current fade); same maths as the viewer. */
    private void applyPreviewVolume() {
        if (musicPreview == null) return;
        float v = (previewDucked ? 0.2f : 1f) * previewClip.volumeFactor();
        try { musicPreview.setVolume(v, v); } catch (Exception ignored) {}
    }

    private StatusAudioFocusHelper previewFocus() {
        if (previewFocus == null) {
            previewFocus = new StatusAudioFocusHelper(this, new StatusAudioFocusHelper.Listener() {
                @Override public void onFocusLost() {
                    previewFocusLost = true;
                    if (musicPreview != null) {
                        try { if (musicPreview.isPlaying()) musicPreview.pause(); } catch (Exception ignored) {}
                    }
                }
                @Override public void onFocusRegained() {
                    previewFocusLost = false;
                    resumeMusicPreview();
                }
                @Override public void onDuck(boolean ducked) {
                    previewDucked = ducked;
                    applyPreviewVolume();
                }
            });
        }
        return previewFocus;
    }

    /**
     * Removes every music sticker already on the canvas (there must be only one).
     * @return the removed sticker's top margin (so the new one can take its spot),
     *         or -1 if there was none.
     */
    private int removeExistingMusicStickers() {
        if (stickerOverlayFrame == null) return -1;
        int topMargin = -1;
        boolean removedAny = false;
        for (int i = stickerOverlayFrame.getChildCount() - 1; i >= 0; i--) {
            View child = stickerOverlayFrame.getChildAt(i);
            if (child instanceof StatusStickerOverlayView
                    && "music".equals(((StatusStickerOverlayView) child).getStickerType())) {
                if (child.getLayoutParams() instanceof android.widget.FrameLayout.LayoutParams) {
                    topMargin = ((android.widget.FrameLayout.LayoutParams) child.getLayoutParams()).topMargin;
                }
                if (child == selectedSticker) hideStickerSizeBar();
                final StatusStickerOverlayView oldMusic = (StatusStickerOverlayView) child;
                pushPresenceUndo(UA_REMOVE, oldMusic, oldMusic.captureState(), i, null);
                stickerOverlayFrame.removeViewAt(i);
                removedAny = true;
            }
        }
        if (removedAny) {
            // Old song's preview must go too (the new one starts right after this).
            if (musicStickerInComposer != null) musicStickerInComposer = null;
            stopMusicPreview();
            applyEditorVideoVolume(); // muted until the replacing sticker sets its own mix
            if (!musicReeditInPlace && !undoBusy) toast(R.string.sticker_toast_music_replaced);
        }
        return removedAny ? Math.max(topMargin, 0) : -1;
    }

    private void syncComposerMusicBars() {
        if (musicStickerInComposer == null) return;
        boolean playing = false;
        try { playing = musicPreview != null && musicPreview.isPlaying(); } catch (Exception ignored) {}
        musicStickerInComposer.setMusicPlaying(playing);
    }

    private void startMusicPreview(StatusStickerOverlayView sticker) {
        stopMusicPreview();
        // Mix Audio → same music volume / fades / pitch the viewer will apply; neutral if no mix.
        if (sticker.hasMusicMix()) {
            previewClip.setMix(sticker.getMusicMixVol(), sticker.getMusicFadeInMs(),
                    sticker.getMusicFadeOutMs(), sticker.getMusicPitch());
        } else {
            previewClip.setMix(-1f, 0, 0, 0f);
        }
        applyEditorVideoVolume(); // musicStickerInComposer is already this sticker
        String url = sticker.getMusicSoundUrl();
        if (url == null || url.isEmpty()) return; // sticker carries no playable URL → silent preview
        previewStartMs = sticker.getMusicStartMs();
        previewEndMs   = sticker.getMusicEndMs();
        // Same defensive un-escape as the viewer (org.json writes "/" as "\/").
        final String playUrl = url.replace("\\/", "/");
        try {
            final android.media.MediaPlayer mp = new android.media.MediaPlayer();
            musicPreview = mp;
            mp.setAudioAttributes(new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setDataSource(playUrl);
            mp.setLooping(sticker.isMusicLoop());
            previewClip.setLoop(sticker.isMusicLoop());
            applyPreviewVolume();
            mp.setOnPreparedListener(p -> {
                if (musicPreview != p) return; // stale (sticker replaced/removed meanwhile)
                musicPreviewPrepared = true;
                previewClip.apply(p, previewStartMs, previewEndMs); // (5) poster hears the same clip viewers will
                resumeMusicPreview();          // starts only if screen is in front + focus granted
            });
            mp.setOnErrorListener((p, what, extra) -> {
                if (musicPreview != p) return true;
                stopMusicPreview();
                toast(getString(R.string.sticker_toast_music_preview_failed_detail, what, extra));
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            stopMusicPreview();
            toast(R.string.sticker_toast_music_preview_failed);
        }
    }

    private void resumeMusicPreview() {
        if (musicPreview == null || !musicPreviewPrepared || previewFocusLost || !composerResumed) return;
        try {
            if (musicPreview.isPlaying()) return;
            if (!previewFocus().request()) return; // e.g. call active → stay silent
            previewClip.reapplyPitch(); // Mix Audio pitch (no-op when 0)
            musicPreview.start();
        } catch (Exception ignored) {}
        syncComposerMusicBars();
    }

    /** Screen left the foreground: pause + give audio focus back (other app's music resumes). */
    private void pauseMusicPreview() {
        if (musicPreview != null) {
            try { if (musicPreview.isPlaying()) musicPreview.pause(); } catch (Exception ignored) {}
        }
        syncComposerMusicBars();
        if (previewFocus != null) previewFocus.abandon();
    }

    private void stopMusicPreview() {
        previewClip.stop();
        if (musicPreview != null) {
            try { musicPreview.release(); } catch (Exception ignored) {}
            musicPreview = null;
        }
        musicPreviewPrepared = false;
        previewFocusLost = false;
        previewDucked = false;
        syncComposerMusicBars();
        if (previewFocus != null) previewFocus.abandon();
    }

    /**
     * Inflate the sticker view and add it to the overlay frame.
     * Falls back gracefully if there is no overlay frame in the layout.
     */
    private void addStickerOverlay(String stickerJson) {
        undoOpenGroup = ++undoGroupSeq;     // a music replace (remove old + add new) undoes as ONE step
        try { addStickerOverlayInner(stickerJson); } finally { undoOpenGroup = 0; }
    }

    private void addStickerOverlayInner(String stickerJson) {
        if (stickerOverlayFrame == null) return;

        StatusStickerOverlayView stickerView = StatusStickerOverlayView.fromJson(this, stickerJson);

        // (6b) ONE music sticker per status. The viewer can only play one song
        // (it used to silently play just the last one), so a second music
        // sticker REPLACES the first — and takes over its spot on the canvas.
        final boolean isMusicSticker = "music".equals(stickerView.getStickerType());
        final int replacedTopMargin = isMusicSticker ? removeExistingMusicStickers() : -1;

        // Position sticker near centre-top of frame
        int dp = (int) getResources().getDisplayMetrics().density;
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
            Math.min(stickerOverlayFrame.getWidth() > 0 ? stickerOverlayFrame.getWidth() - dp * 32 : dp * 280,
                dp * 280),
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
        // BUG FIX: this used to be `dp * (16 + addedStickerJsons.size() * 12)` —
        // a flat 12dp increment per sticker no matter how tall the previous
        // card actually was. Music/Countdown/Quiz/Question cards range from
        // ~70dp to 160dp+ tall, so adding all four landed each new one almost
        // fully on top of the last, all centred, all TOP-anchored. Instead,
        // stack each new sticker just below the *real* measured bottom of the
        // previously-added one (tracked in stickerStackBottomPx) plus a fixed
        // gap, so 4 stickers end up spaced apart down the story canvas instead
        // of overlapping. User can still drag any of them afterward.
        int gap = dp(14); // composer-only placement → exact dp (width above stays in sync with StatusViewerActivity)
        lp.topMargin = (stickerStackBottomPx < 0) ? dp(16) : (stickerStackBottomPx + gap);
        if (replacedTopMargin >= 0) lp.topMargin = replacedTopMargin; // replaced music sticker → same spot
        stickerOverlayFrame.addView(stickerView, lp);
        lastAddedSticker = stickerView;
        if (editorToolRail != null) editorToolRail.bringToFront();

        // Enable drag + pinch/twist/pan + corner handle + drag-to-trash (v649 engine)
        wireStickerEngine(stickerView);
        if (stickerView.hasSavedPosition()) {
            // v578: Add Yours template → same spot as the original sticker (ratios of the overlay frame).
            final StatusStickerOverlayView sv = stickerView;
            sv.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                @Override public void onGlobalLayout() {
                    final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
                    if (sv.getWidth() == 0 || fw == 0 || fh == 0) return;
                    sv.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                    if (sv.getParent() != stickerOverlayFrame) return;
                    sv.setX(sv.getSavedPosXRatio() * fw);
                    sv.setY(sv.getSavedPosYRatio() * fh);
                }
            });
        }
        stickerView.setOnStickerTappedListener(this::showStickerSizeBar);
        stickerOverlayFrame.setOnClickListener(v -> hideStickerSizeBar());
        pushPresenceUndo(UA_ADD, stickerView, null, -1, null);   // v651: add / copy is undoable

        // (6a) Let the poster HEAR the song while composing (viewer will hear the same).
        if (isMusicSticker) {
            musicStickerInComposer = stickerView;
            // Removal → onStickerRemovedFromCanvas() also stops the preview with it.
            startMusicPreview(stickerView);
        }

        // Pop-in animation
        stickerView.setScaleX(0.3f);
        stickerView.setScaleY(0.3f);
        stickerView.setAlpha(0f);
        stickerView.animate().scaleX(stickerView.getStickerScale()).scaleY(stickerView.getStickerScale())
            .alpha(1f).setDuration(300)
            .setInterpolator(new android.view.animation.OvershootInterpolator(1.3f)).start();

        // Once this card is actually measured/laid out, remember where its
        // bottom edge landed so the *next* sticker (if any) starts below it.
        final int appliedTopMargin = lp.topMargin;
        stickerView.post(() -> {
            if (stickerView.getHeight() > 0) {
                stickerStackBottomPx = appliedTopMargin + stickerView.getHeight();
            }
        });
    }

    /**
     * One place that plugs a sticker-engine view (real sticker OR the text wrapper) into the composer:
     * drag/pinch/handle/trash, undo commits, selection, safe-area guide + edge haptics, bar refresh.
     */
    private void wireStickerEngine(final StatusStickerOverlayView stickerView) {
        stickerView.attachDragToParent(stickerOverlayFrame);
        stickerView.setAutoRaiseOnTouch(false); // z-order is explicit now: ⬆ / ⬇ in the sticker bar
        stickerView.setOnTransformCommittedListener((sv, before, after) -> {
            templateAnchors.remove(sv);              // v746: the viewer moved/scaled/rotated it → no more template anchoring
            pushStickerUndo(sv, before, after);
        });
        stickerView.setOnStickerRemovedListener(this::onStickerRemovedFromCanvas);
        final boolean[] stickerInSafe = {true};
        stickerView.setOnStickerDragListener(new StatusStickerOverlayView.OnStickerDragListener() {
            @Override public void onDragStart(StatusStickerOverlayView sv) {
                showSafeAreaGuide();
                stickerInSafe[0] = editorSafeArea == null || editorSafeArea.isInsideSafe(sv);
                touchPrevSelected = selectedSticker;                 // remembered so a tap on a selected text can edit it
                selectSticker(sv);                                   // touching a sticker selects it
                if (stickerSizeBar != null) stickerSizeBar.setVisibility(View.INVISIBLE); // bar waits until the gesture ends
            }
            @Override public void onDragMove(StatusStickerOverlayView sv) {
                stickerInSafe[0] = safeEdgeTick(sv, stickerInSafe[0]);
            }
            @Override public void onDragEnd(StatusStickerOverlayView sv) {
                hideSafeAreaGuideLater();
                if (sv.isRemoving()) return;
                // soft safe-area magnet: slightly outside the safe rect → glide back in (never forces big moves)
                if (editorSafeArea != null && !sv.isLocked()) {
                    float[] d = editorSafeArea.nudgeIntoSafe(sv);
                    float lim = dp(44);
                    if ((d[0] != 0f || d[1] != 0f) && Math.abs(d[0]) <= lim && Math.abs(d[1]) <= lim) sv.nudgeBy(d[0], d[1]);
                }
                if (selectedSticker == sv) {                         // bar comes back above the sticker's new spot
                    ensureStickerBar();
                    refreshStickerBar(sv);
                    stickerSizeBar.setVisibility(View.VISIBLE);
                    stickerSizeBar.bringToFront();
                    stickerSizeBar.postDelayed(() -> positionStickerBar(sv), 240);
                }
            }
        });
    }

    /**
     * Bottom Y (px) of the last sticker card added to {@link #stickerOverlayFrame},
     * used to place the next sticker below it instead of on top of it.
     * -1 until the first sticker has been measured.
     */
    private int stickerStackBottomPx = -1;


    /**
     * Small floating Small/Medium/Large row shown just above a tapped sticker —
     * the explicit alternative to pinch-to-resize for setting sticker size.
     */
    // ══════════════════════════════════════════════════════════════════════
    // v649 — ultra-advanced sticker toolbar: size presets + fine slider, undo/redo,
    // duplicate, bring-to-front / send-to-back, lock. Selection chrome (dotted border +
    // corner resize/rotate handle) is drawn by StatusStickerOverlayView itself.
    // ══════════════════════════════════════════════════════════════════════

    private static final float SEEK_MIN = 0.3f, SEEK_MAX = 5.0f; // same range as StatusStickerOverlayView

    // v651: the history now also covers ADD / COPY / DELETE (not just move / size / rotate).
    private static final int UA_TRANSFORM = 0, UA_ADD = 1, UA_REMOVE = 2;
    private static final class StickerUndoEntry {
        final int kind;
        final com.callx.app.stickers.StatusStickerOverlayView sticker;
        float[] before, after;      // UA_TRANSFORM
        float[] state;              // UA_ADD / UA_REMOVE: pose when it last left the canvas (null = use current)
        int index = -1;             // UA_ADD / UA_REMOVE: z-index when it last left the canvas
        TextView textView;          // text layer: the inner TextView (re-linked on revive)
        int group;                  // entries with the same non-zero group undo / redo together (music replace)
        StickerUndoEntry(com.callx.app.stickers.StatusStickerOverlayView s, float[] b, float[] a) {
            kind = UA_TRANSFORM; sticker = s; before = b; after = a;
        }
        StickerUndoEntry(int kind, com.callx.app.stickers.StatusStickerOverlayView s) {
            this.kind = kind; sticker = s;
        }
    }
    private boolean undoBusy;        // undo / redo itself is changing the canvas → record nothing
    private boolean undoSuppress;    // music edit-in-place swap → no history
    private int undoGroupSeq, undoOpenGroup;
    private final java.util.ArrayList<StickerUndoEntry> stickerUndo = new java.util.ArrayList<>();
    private final java.util.ArrayList<StickerUndoEntry> stickerRedo = new java.util.ArrayList<>();
    private ImageView stickerBtnUndo, stickerBtnRedo, stickerBtnDup, stickerBtnLock, stickerBtnDelete,
            stickerBtnAdjust, stickerBtnMix, stickerBtnEditText, stickerBtnStyle, stickerBtnSwap, stickerBtnFront, stickerBtnBack;
    private SeekBar stickerScaleSeek;
    private float[] stickerSeekBefore;
    private boolean stickerCanvasActive, stickerCanvasSwallow;

    private static int scaleToSeek(float s) {
        double p = Math.log(Math.max(SEEK_MIN, s) / SEEK_MIN) / Math.log(SEEK_MAX / SEEK_MIN);
        return (int) Math.round(Math.max(0d, Math.min(1d, p)) * 1000d);
    }
    private static float seekToScale(int p) {
        return (float) (SEEK_MIN * Math.pow(SEEK_MAX / SEEK_MIN, p / 1000d));
    }

    private void selectSticker(com.callx.app.stickers.StatusStickerOverlayView s) {
        final boolean changed = selectedSticker != s;
        if (selectedSticker != null && selectedSticker != s) selectedSticker.setSelectedUi(false);
        selectedSticker = s;
        if (s != null) s.setSelectedUi(true);
        if (changed) refreshMediaLayerStrip();   // v732: strip ring follows the active layer
    }

    private TextView stickerBarButton(String text, int minWidthDp, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(14);
        t.setGravity(android.view.Gravity.CENTER);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setMinWidth(dp(minWidthDp));
        t.setPadding(dp(5), 0, dp(5), 0);
        t.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        lp.leftMargin = dp(2);
        t.setLayoutParams(lp);
        return t;
    }

    /** 36x40dp vector icon button with a ripple and a contentDescription (TalkBack). */
    private ImageView stickerBarIcon(int drawableRes, int descRes, View.OnClickListener l) {
        ImageView v = new ImageView(this);
        v.setImageResource(drawableRes);
        v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        v.setPadding(dp(8), dp(9), dp(8), dp(9));
        v.setContentDescription(getString(descRes));
        v.setOnClickListener(l);
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            v.setBackgroundResource(tv.resourceId);
        }
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(40)));
        return v;
    }

    private void ensureStickerBar() {
        if (stickerSizeBar != null) return;
        stickerSizeBar = new LinearLayout(this);
        stickerSizeBar.setOrientation(LinearLayout.VERTICAL);
        stickerSizeBar.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(0xEE1A1A1A);
        stickerSizeBar.setBackground(bg);
        stickerSizeBar.setPadding(dp(6), dp(4), dp(6), dp(4));

        // ── row 1: S / M / L presets + fine slider (0.3x … 5x) ──
        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.setGravity(android.view.Gravity.CENTER_VERTICAL);
        String[] labels = {"S", "M", "L"};
        float[] scales = {
            com.callx.app.stickers.StatusStickerOverlayView.SCALE_SMALL,
            com.callx.app.stickers.StatusStickerOverlayView.SCALE_MEDIUM,
            com.callx.app.stickers.StatusStickerOverlayView.SCALE_LARGE
        };
        for (int i = 0; i < labels.length; i++) {
            final float scale = scales[i];
            TextView presetBtn = stickerBarButton(labels[i], 36, v -> {
                com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
                if (s == null || s.isLocked()) return;
                float[] before = s.captureState();
                s.animateToScale(scale);
                pushStickerUndo(s, before, s.captureState());
                stickerScaleSeek.setProgress(scaleToSeek(scale));
            });
            presetBtn.setContentDescription(getString(i == 0 ? R.string.sticker_bar_size_small
                    : i == 1 ? R.string.sticker_bar_size_medium : R.string.sticker_bar_size_large));
            r1.addView(presetBtn);
        }
        stickerScaleSeek = new SeekBar(this);
        stickerScaleSeek.setContentDescription(getString(R.string.sticker_bar_size_slider));
        stickerScaleSeek.setMax(1000);
        stickerScaleSeek.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        stickerScaleSeek.setThumbTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        stickerScaleSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
                if (!fromUser || s == null || s.isLocked()) return;
                s.applyScale(seekToScale(progress));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                stickerSeekBefore = selectedSticker != null ? selectedSticker.captureState() : null;
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
                if (s != null && stickerSeekBefore != null) {
                    float[] after = s.captureState();
                    if (Math.abs(after[2] - stickerSeekBefore[2]) > 0.004f) pushStickerUndo(s, stickerSeekBefore, after);
                }
                stickerSeekBefore = null;
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(120), dp(40));
        slp.leftMargin = dp(4);
        r1.addView(stickerScaleSeek, slp);
        stickerSizeBar.addView(r1, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ── row 2 (v651): ONE icon row for everything — undo / redo / copy / front / back / lock / delete,
        //    plus the music (adjust, mix) or text (edit) action inline. Bar is always 2 rows tall, even on small screens. ──
        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        r2.setGravity(android.view.Gravity.CENTER);
        stickerBtnUndo   = stickerBarIcon(R.drawable.ic_sbar_undo,   R.string.sticker_bar_undo,   v -> undoStickerTransform());
        stickerBtnRedo   = stickerBarIcon(R.drawable.ic_sbar_redo,   R.string.sticker_bar_redo,   v -> redoStickerTransform());
        stickerBtnDup    = stickerBarIcon(R.drawable.ic_sbar_copy,   R.string.sticker_bar_copy,   v -> duplicateSelectedSticker());
        ImageView front = stickerBtnFront = stickerBarIcon(R.drawable.ic_sbar_front,  R.string.sticker_bar_front,  v -> stickerToFront());
        ImageView back = stickerBtnBack = stickerBarIcon(R.drawable.ic_sbar_back,   R.string.sticker_bar_back,   v -> stickerToBack());
        stickerBtnLock   = stickerBarIcon(R.drawable.ic_sbar_unlock, R.string.sticker_bar_lock,   v -> toggleStickerLock());
        stickerBtnDelete = stickerBarIcon(R.drawable.ic_sbar_delete, R.string.sticker_bar_delete, v -> deleteSelectedSticker());
        stickerBtnAdjust = stickerBarIcon(R.drawable.ic_sbar_cut,    R.string.sticker_bar_adjust_music,
                v -> { if (selectedSticker != null) startMusicReedit(selectedSticker, true); });
        stickerBtnMix    = stickerBarIcon(R.drawable.ic_sbar_mix,    R.string.sticker_bar_mix_music,
                v -> { if (selectedSticker != null) startMusicReedit(selectedSticker, false); });
        stickerBtnStyle = stickerBarIcon(R.drawable.ic_sbar_style, R.string.sticker_bar_music_style,
                v -> openMusicOptionsSheet());
        stickerBtnSwap  = stickerBarIcon(R.drawable.ic_sbar_swap,  R.string.sticker_bar_change_song,
                v -> changeMusicSong());
        stickerBtnEditText = stickerBarIcon(R.drawable.ic_sbar_text, R.string.sticker_bar_edit_text,
                v -> showEditorTextDialog(false));
        r2.addView(stickerBtnUndo);
        r2.addView(stickerBtnRedo);
        r2.addView(stickerBtnDup);
        r2.addView(front);
        r2.addView(back);
        r2.addView(stickerBtnLock);
        r2.addView(stickerBtnAdjust);
        r2.addView(stickerBtnMix);
        r2.addView(stickerBtnStyle);
        r2.addView(stickerBtnSwap);
        r2.addView(stickerBtnEditText);
        r2.addView(stickerBtnDelete);
        stickerSizeBar.addView(r2, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        stickerOverlayFrame.addView(stickerSizeBar, new android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL));
    }

    private void refreshStickerBar(com.callx.app.stickers.StatusStickerOverlayView sticker) {
        if (stickerSizeBar == null || sticker == null) return;
        boolean music = "music".equals(sticker.getStickerType());
        boolean text = StatusStickerOverlayView.TYPE_TEXT.equals(sticker.getStickerType());
        stickerBtnAdjust.setVisibility(music ? View.VISIBLE : View.GONE);
        stickerBtnMix.setVisibility(music ? View.VISIBLE : View.GONE);
        stickerBtnStyle.setVisibility(music ? View.VISIBLE : View.GONE);
        stickerBtnSwap.setVisibility(music ? View.VISIBLE : View.GONE);
        // one music sticker per status → layer order is moot; frees width for the 2 new music actions
        stickerBtnFront.setVisibility(music ? View.GONE : View.VISIBLE);
        stickerBtnBack.setVisibility(music ? View.GONE : View.VISIBLE);
        stickerBtnEditText.setVisibility(text ? View.VISIBLE : View.GONE);
        final boolean photoLayer = TYPE_PHOTO_LAYER.equals(sticker.getStickerType());
        stickerBtnDup.setVisibility(music || text || photoLayer ? View.GONE : View.VISIBLE); // one music sticker / one text layer per status; photo layers are re-added with "+"
        boolean locked = sticker.isLocked();
        stickerBtnLock.setImageResource(locked ? R.drawable.ic_sbar_lock : R.drawable.ic_sbar_unlock);
        stickerBtnLock.setColorFilter(locked ? 0xFFFFC107 : Color.WHITE);
        stickerBtnLock.setContentDescription(getString(locked ? R.string.sticker_bar_unlock : R.string.sticker_bar_lock));
        stickerBtnDelete.setAlpha(locked ? 0.35f : 1f);
        stickerScaleSeek.setProgress(scaleToSeek(sticker.getStickerScale()));
        refreshStickerUndoButtons();
    }

    private void refreshStickerUndoButtons() {
        if (stickerBtnUndo != null) { stickerBtnUndo.setAlpha(stickerUndo.isEmpty() ? 0.35f : 1f); stickerBtnUndo.setEnabled(!stickerUndo.isEmpty()); }
        if (stickerBtnRedo != null) { stickerBtnRedo.setAlpha(stickerRedo.isEmpty() ? 0.35f : 1f); stickerBtnRedo.setEnabled(!stickerRedo.isEmpty()); }
    }

    /** Puts the bar just above the sticker's real on-screen bounds (below it when there is no room above). */
    private void positionStickerBar(com.callx.app.stickers.StatusStickerOverlayView s) {
        if (stickerSizeBar == null || s == null || stickerOverlayFrame == null
                || s.getParent() != stickerOverlayFrame) return;
        float[] b = s.getVisualBounds();
        int bh = stickerSizeBar.getHeight(), fh = stickerOverlayFrame.getHeight();
        float top = b[1] - b[3] - bh - dp(10);
        if (top < dp(8)) top = b[1] + b[3] + dp(10);
        top = Math.max(dp(8), Math.min(top, fh - bh - dp(8)));
        android.widget.FrameLayout.LayoutParams lp =
                (android.widget.FrameLayout.LayoutParams) stickerSizeBar.getLayoutParams();
        lp.topMargin = (int) top;
        stickerSizeBar.setLayoutParams(lp);
    }

    private void showStickerSizeBar(com.callx.app.stickers.StatusStickerOverlayView sticker) {
        if (sticker == null || sticker.getParent() != stickerOverlayFrame) return;
        selectSticker(sticker);
        ensureStickerBar();
        refreshStickerBar(sticker);
        stickerSizeBar.setVisibility(View.VISIBLE);
        stickerSizeBar.bringToFront();
        stickerSizeBar.post(() -> positionStickerBar(sticker));
    }

    private void hideStickerSizeBar() {
        final boolean had = selectedSticker != null;
        if (selectedSticker != null) selectedSticker.setSelectedUi(false);
        selectedSticker = null;
        if (stickerSizeBar != null) stickerSizeBar.setVisibility(View.GONE);
        if (had) refreshMediaLayerStrip();
    }

    /**
     * Single exit point for every sticker that leaves the canvas (long-press, drag-to-trash, delete button,
     * undo of an add, redo of a delete). Records the delete for undo, then cleans up music / text state.
     */
    private void onStickerRemovedFromCanvas(com.callx.app.stickers.StatusStickerOverlayView removed) {
        if (!undoBusy && !undoSuppress && removed.getPreRemovalState() != null) {
            pushPresenceUndo(UA_REMOVE, removed, removed.getPreRemovalState(), removed.getPreRemovalIndex(),
                    removed == editorTextSticker ? editorTextOverlay : null);
        }
        if (removed == selectedSticker) hideStickerSizeBar();
        if (removed == musicStickerInComposer) {
            musicStickerInComposer = null;
            stopMusicPreview();
            applyEditorVideoVolume(); // back to muted
        }
        if (removed == editorTextSticker) { editorTextSticker = null; editorTextOverlay = null; clearTemplateTextPending(); } // v763
        refreshStickerUndoButtons();
        refreshMediaLayerStrip();   // v732: a deleted photo layer leaves the strip
    }

    // ── undo / redo: every drag / pinch / twist / handle-drag / S-M-L / slider change AND every add / copy / delete is one step ──
    private void pushStickerUndo(com.callx.app.stickers.StatusStickerOverlayView s, float[] before, float[] after) {
        if (undoBusy) return;
        pushUndoEntry(new StickerUndoEntry(s, before, after));
    }

    private void pushPresenceUndo(int kind, com.callx.app.stickers.StatusStickerOverlayView s,
                                  float[] state, int index, TextView tv) {
        if (undoBusy || undoSuppress) return;
        StickerUndoEntry e = new StickerUndoEntry(kind, s);
        e.state = state; e.index = index; e.textView = tv; e.group = undoOpenGroup;
        pushUndoEntry(e);
    }

    private void pushUndoEntry(StickerUndoEntry e) {
        stickerUndo.add(e);
        if (stickerUndo.size() > 60) stickerUndo.remove(0);
        stickerRedo.clear();
        refreshStickerUndoButtons();
    }

    /** Forget every history step that touches this sticker (it is gone for good, e.g. the media was swapped). */
    private void purgeUndoFor(com.callx.app.stickers.StatusStickerOverlayView s) {
        for (int i = stickerUndo.size() - 1; i >= 0; i--) if (stickerUndo.get(i).sticker == s) stickerUndo.remove(i);
        for (int i = stickerRedo.size() - 1; i >= 0; i--) if (stickerRedo.get(i).sticker == s) stickerRedo.remove(i);
        refreshStickerUndoButtons();
    }

    private void undoStickerTransform() { stepStickerHistory(stickerUndo, stickerRedo, true); }
    private void redoStickerTransform() { stepStickerHistory(stickerRedo, stickerUndo, false); }

    private void stepStickerHistory(java.util.ArrayList<StickerUndoEntry> from,
                                    java.util.ArrayList<StickerUndoEntry> to, boolean undo) {
        undoBusy = true;
        try {
            while (!from.isEmpty()) {
                StickerUndoEntry e = from.remove(from.size() - 1);
                if (!applyHistoryEntry(e, undo)) continue;          // stale step (sticker gone) → dropped
                to.add(e);
                final int g = e.group;
                while (g != 0 && !from.isEmpty() && from.get(from.size() - 1).group == g) {   // grouped steps move together
                    StickerUndoEntry m = from.remove(from.size() - 1);
                    if (applyHistoryEntry(m, undo)) to.add(m);
                }
                break;
            }
        } finally {
            undoBusy = false;
        }
        refreshStickerUndoButtons();
    }

    private boolean applyHistoryEntry(StickerUndoEntry e, boolean undo) {
        final com.callx.app.stickers.StatusStickerOverlayView s = e.sticker;
        final boolean attached = s.getParent() == stickerOverlayFrame && !s.isRemoving();
        if (e.kind == UA_TRANSFORM) {
            if (!attached) return false;
            s.restoreState(undo ? e.before : e.after);
            afterStickerRestore(s);
            return true;
        }
        // UA_ADD: undo removes, redo re-adds.  UA_REMOVE: undo re-adds, redo removes.
        final boolean makePresent = (e.kind == UA_REMOVE) == undo;
        if (makePresent) {
            if (s.getParent() != null) return false;
            return reviveSticker(e);
        }
        if (!attached) return false;
        e.state = s.captureState();
        e.index = stickerOverlayFrame.indexOfChild(s);
        if (s == editorTextSticker) e.textView = editorTextOverlay;
        s.animate().cancel();
        stickerOverlayFrame.removeView(s);
        onStickerRemovedFromCanvas(s);
        return true;
    }

    /** Puts a removed sticker back at its old z-index and pose (same view instance → older history steps stay valid). */
    private boolean reviveSticker(StickerUndoEntry e) {
        final com.callx.app.stickers.StatusStickerOverlayView s = e.sticker;
        if (stickerOverlayFrame == null) return false;
        final boolean text = StatusStickerOverlayView.TYPE_TEXT.equals(s.getStickerType());
        final boolean music = "music".equals(s.getStickerType());
        if (text && editorTextSticker != null) return false;          // only one text layer
        if (music) removeExistingMusicStickers();                      // only one music sticker (silent while undoBusy)
        int idx = Math.max(0, Math.min(e.index < 0 ? stickerOverlayFrame.getChildCount() : e.index,
                stickerOverlayFrame.getChildCount()));
        stickerOverlayFrame.addView(s, idx, s.getLayoutParams());
        s.reviveAt(e.state);
        restoreOverlayChrome();
        if (text) { editorTextSticker = s; editorTextOverlay = e.textView; }
        if (music) { musicStickerInComposer = s; startMusicPreview(s); }
        afterStickerRestore(s);
        return true;
    }

    /** Toolbar delete button: same shrink animation + undo step as long-press / trash. */
    private void deleteSelectedSticker() {
        com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (s == null || s.getParent() != stickerOverlayFrame) return;
        s.removeWithAnimation();
    }

    private void afterStickerRestore(final com.callx.app.stickers.StatusStickerOverlayView s) {
        if (selectedSticker != s || stickerSizeBar == null
                || stickerSizeBar.getVisibility() != View.VISIBLE) showStickerSizeBar(s);
        stickerScaleSeek.setProgress(scaleToSeek(s.getStickerScale()));
        stickerSizeBar.postDelayed(() -> positionStickerBar(s), 280);
    }

    // ── duplicate / layers / lock ──
    private void duplicateSelectedSticker() {
        final com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (s == null || s.getParent() != stickerOverlayFrame || "music".equals(s.getStickerType())
                || TYPE_PHOTO_LAYER.equals(s.getStickerType())
                || StatusStickerOverlayView.TYPE_TEXT.equals(s.getStickerType())) return;
        try {
            org.json.JSONObject o = new org.json.JSONObject(s.toJsonWithScale());
            o.remove("locked");   // the copy starts unlocked
            double px = o.optDouble("posXRatio", -1d), py = o.optDouble("posYRatio", -1d);
            if (px >= 0d && py >= 0d) {            // nudge the copy so it doesn't hide the original
                o.put("posXRatio", Math.min(0.85d, px + 0.05d));
                o.put("posYRatio", Math.min(0.90d, py + 0.04d));
            }
            String json = o.toString();
            addedStickerJsons.add(json);
            addStickerOverlay(json);
            for (int i = stickerOverlayFrame.getChildCount() - 1; i >= 0; i--) {   // select the new copy
                View c = stickerOverlayFrame.getChildAt(i);
                if (c instanceof com.callx.app.stickers.StatusStickerOverlayView && c != s) {
                    final com.callx.app.stickers.StatusStickerOverlayView copy =
                            (com.callx.app.stickers.StatusStickerOverlayView) c;
                    copy.post(() -> showStickerSizeBar(copy));
                    break;
                }
            }
        } catch (Exception ignored) { }
    }

    /** Re-stacks the bar / tool rail above every sticker after a layer change. */
    private void restoreOverlayChrome() {
        if (editorToolRail != null) editorToolRail.bringToFront();
        if (editorDrawBar != null) editorDrawBar.bringToFront();
        if (stickerSizeBar != null) stickerSizeBar.bringToFront();
    }

    private void stickerToFront() {
        com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (s == null || s.getParent() != stickerOverlayFrame) return;
        stickerOverlayFrame.bringChildToFront(s);
        restoreOverlayChrome();
        toast(R.string.sticker_toast_front);
    }

    /**
     * Sends the sticker below every other sticker WITHOUT touching the rest of the stack: every view
     * from the lowest sticker upward (except this one) is re-raised in its original order, so this
     * one is left sitting at the lowest sticker slot. The viewer reads stickers in this same order.
     */
    private void stickerToBack() {
        com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (s == null || s.getParent() != stickerOverlayFrame) return;
        int n = stickerOverlayFrame.getChildCount(), first = -1;
        View[] snap = new View[n];
        for (int i = 0; i < n; i++) {
            snap[i] = stickerOverlayFrame.getChildAt(i);
            if (first < 0 && snap[i] instanceof com.callx.app.stickers.StatusStickerOverlayView) first = i;
        }
        if (first < 0) return;
        for (int j = first; j < n; j++) if (snap[j] != s) stickerOverlayFrame.bringChildToFront(snap[j]);
        restoreOverlayChrome();
        toast(R.string.sticker_toast_back);
    }

    private void toggleStickerLock() {
        com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (s == null) return;
        if (templateMode && tplTextMode == 1 && s == editorTextSticker) { toast(R.string.ns_tpl_text_locked); return; } // v750
        s.setLocked(!s.isLocked());
        s.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
        refreshStickerBar(s);
        toast(s.isLocked() ? R.string.sticker_toast_locked : R.string.sticker_toast_unlocked);
    }

    // ── canvas-wide pinch / twist / pan for the SELECTED sticker (Instagram-style) ──
    /** @return true when this event belongs to the selected sticker's gesture and must not reach the photo. */
    private boolean handleStickerCanvasGesture(android.view.MotionEvent e) {
        if (stickerOverlayFrame == null) return false;
        final int a = e.getActionMasked();
        final boolean ending = a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL;
        com.callx.app.stickers.StatusStickerOverlayView s = selectedSticker;
        if (stickerCanvasSwallow) {                 // one finger left over after the gesture: ignore it
            if (ending) { stickerCanvasSwallow = false; return false; }
            return true;
        }
        if (stickerCanvasActive) {
            if (s == null || s.getParent() != stickerOverlayFrame) {
                stickerCanvasActive = false;
                stickerCanvasSwallow = !ending;
                return !ending;
            }
            if (a == android.view.MotionEvent.ACTION_MOVE) {
                if (e.getPointerCount() >= 2) {
                    s.updateCanvasGesture(stickerOverlayFrame, e.getX(0), e.getY(0), e.getX(1), e.getY(1));
                }
                return true;
            }
            if (a == android.view.MotionEvent.ACTION_POINTER_UP || ending) {
                s.endCanvasGesture(stickerOverlayFrame);
                stickerCanvasActive = false;
                if (ending) return false;           // let the normal UP cleanup run
                stickerCanvasSwallow = true;
                return true;
            }
            return true;
        }
        if (a == android.view.MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() == 2
                && s != null && !s.isLocked() && s.getParent() == stickerOverlayFrame) {
            editorGestureMoved = true;              // never counts as a "tap on empty canvas"
            android.view.MotionEvent cancel = android.view.MotionEvent.obtain(e);
            cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
            if (mediaGestureOverlay != null) mediaGestureOverlay.onTouchEvent(cancel); // no stray click / video toggle
            cancel.recycle();
            s.beginCanvasGesture(stickerOverlayFrame, e.getX(0), e.getY(0), e.getX(1), e.getY(1));
            stickerCanvasActive = true;
            return true;
        }
        return false;
    }

    @Override protected void onPause() {
        super.onPause();
        saveDraft();
        composerResumed = false;
        syncVideoPreviewPlayback();
        pauseMusicPreview(); // (6a) never keep playing in the background
    }
    @Override protected void onResume() {
        super.onResume();
        composerResumed = true;
        syncVideoPreviewPlayback();
        resumeMusicPreview();
    }
    // ── Toolbar ───────────────────────────────────────────────────────────
    private void setupToolbar() {
        setSupportActionBar(binding.toolbar);
        binding.toolbar.setNavigationOnClickListener(v -> finish());
    }
    // ── v217: COMBO "Add status" sheet ─────────────────────────────────────
    // Merges what used to be two separate, half-working sheets into one:
    //   1. showStatusAddSheet()'s own 5 action chips (Text/Music/Layout/
    //      Voice/AI images) — kept exactly as before.
    //   2. The full chat-grade attach sheet (openStatusAttachSheet(), which
    //      was written but never actually wired to the Upload button) —
    //      recent-media strip, expandable 4-col grid, folder picker, HD
    //      toggle, multi-select send bar, Edit-before-post.
    // Previously the chips lived in their own bottom_sheet_status_add.xml
    // with a 3-col RecyclerView (rv_status_add_recents) that
    // AttachSheetRecentMediaBinder could never bind to (it looks for
    // R.id.recents_grid/top_content, which that layout didn't have — see
    // the binder's early-return guard), so that grid was silently dead.
    // Now we inflate feature-chat's real bottom_sheet_attach.xml (the one
    // the binder actually supports) and inject just the chip row into it.
    /**
     * Status flavour of the shared attach sheet: no chat-only chips (Audio file
     * send, Document, Poll, …), no view-once (statuses are already 24h), no HD
     * toggle (Status always posts photos at the HD tier — STATUS_PHOTO_HD).
     */
    private com.callx.app.conversation.controllers.AttachSheetRecentMediaBinder.Config statusSheetConfig() {
        return new com.callx.app.conversation.controllers.AttachSheetRecentMediaBinder.Config()
                .hide(com.callx.app.chat.R.id.opt_document, com.callx.app.chat.R.id.opt_poll,
                        com.callx.app.chat.R.id.opt_contact, com.callx.app.chat.R.id.opt_location,
                        com.callx.app.chat.R.id.opt_payment, com.callx.app.chat.R.id.opt_event,
                        com.callx.app.chat.R.id.opt_ai_images, com.callx.app.chat.R.id.opt_audio)
                .viewOnce(false)
                .hdToggle(false);
    }

    // Pre-inflated attach sheet + warmed Recents cache (same pool the 1-1 chat uses).
    private com.callx.app.conversation.controllers.AttachSheetPrewarmPool statusAttachPool;

    private void prewarmStatusAttachSheet() {
        if (statusAttachPool != null || isFinishing() || isDestroyed()) return;
        final com.callx.app.conversation.controllers.AttachSheetPrewarmPool p =
                new com.callx.app.conversation.controllers.AttachSheetPrewarmPool();
        statusAttachPool = p;
        android.os.Looper.myQueue().addIdleHandler(() -> {
            if (statusAttachPool == p && !isFinishing() && !isDestroyed()) p.start(this, statusAttachMediaExecutor);
            return false; // one-shot
        });
    }

    private void showStatusAddSheet() {
        final com.callx.app.conversation.controllers.AttachSheetPrewarmPool.Prebuilt pre =
                statusAttachPool != null ? statusAttachPool.take() : null;
        BottomSheetDialog sheet = pre != null ? pre.dialog : new BottomSheetDialog(this);
        View v = pre != null ? pre.view
                : getLayoutInflater().inflate(com.callx.app.chat.R.layout.bottom_sheet_attach, null);

        // Status has no poll/contact/location/document/payment/event
        // concepts, and its own AI-images entry point lives in the chip
        // row below — hide those chat-only chips from the icon grid so
        // the sheet stays focused on media, same as the old (unused)
        // openStatusAttachSheet() did.
        // (hidden through the binder's Config below — see statusSheetConfig)
        View optGallery = v.findViewById(com.callx.app.chat.R.id.opt_gallery);
        if (optGallery != null) optGallery.setOnClickListener(x -> { sheet.dismiss(); launchStatusMediaPicker(); });

        // Inject the 5-chip action row (Text/Music/Layout/Voice/AI images)
        // right below the drag handle, above the icon grid/Recents strip —
        // its height simply folds into top_content's measured height, which
        // AttachSheetRecentMediaBinder already uses to compute the sheet's
        // collapsed peekHeight, so no extra plumbing is needed for it to
        // show correctly in both collapsed and expanded state.
        View topContentView = v.findViewById(com.callx.app.chat.R.id.top_content);
        android.view.ViewGroup topContent = topContentView instanceof android.view.ViewGroup
                ? (android.view.ViewGroup) topContentView : null;
        View actionRow = getLayoutInflater().inflate(
                com.callx.app.status.R.layout.bottom_sheet_status_add, topContent, false);
        if (topContent != null) topContent.addView(actionRow, 1);

        // Text → switch to text-only mode
        View btnText = actionRow.findViewById(com.callx.app.status.R.id.status_add_btn_text);
        if (btnText != null) btnText.setOnClickListener(x -> {
            sheet.dismiss();
            // Show text input area (same as typing a text status)
            if (binding.tilText != null) {
                binding.tilText.setVisibility(View.VISIBLE);
                binding.tilText.requestFocus();
            }
        });

        // Music → open music sticker picker
        View btnMusic = actionRow.findViewById(com.callx.app.status.R.id.status_add_btn_music);
        if (btnMusic != null) btnMusic.setOnClickListener(x -> {
            sheet.dismiss();
            openStickerPicker();
        });

        // Layout → open layout picker activity
        View btnLayout = actionRow.findViewById(com.callx.app.status.R.id.status_add_btn_layout);
        if (btnLayout != null) btnLayout.setOnClickListener(x -> {
            sheet.dismiss();
            openLayoutPicker();
        });

        // Voice → record voice note for status
        View btnVoice = actionRow.findViewById(com.callx.app.status.R.id.status_add_btn_voice);
        if (btnVoice != null) btnVoice.setOnClickListener(x -> {
            sheet.dismiss();
            Intent voiceIntent = new Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION);
            if (voiceIntent.resolveActivity(getPackageManager()) != null) {
                startActivityForResult(voiceIntent, 9022);
            } else {
                toast(R.string.ns_toast_no_audio_recorder_found_on);
            }
        });

        // AI Images → show AI prompt input
        View btnAi = actionRow.findViewById(com.callx.app.status.R.id.status_add_btn_ai_images);
        if (btnAi != null) btnAi.setOnClickListener(x -> {
            sheet.dismiss();
            showAiImagePromptDialog();
        });

        // Recents strip + expandable grid — same shared binder ChatMediaController
        // and GroupChatActivity use, wired to Status's own posting/edit flow.
        com.callx.app.conversation.controllers.AttachSheetRecentMediaBinder.bind(
                this, sheet, v, statusAttachMediaExecutor,
                statusSheetConfig(),
                new com.callx.app.conversation.controllers.AttachSheetRecentMediaBinder.Callbacks() {
                    @Override public void onCameraTapped() {
                        sheet.dismiss();
                        openReelCamera();
                    }
                    @Override public void onMoreAppsRequested() {
                        sheet.dismiss();
                        launchStatusMoreAppsChooser();
                    }
                    @Override public void onSeeMoreRequested() {
                        sheet.dismiss();
                        launchStatusMediaPicker();
                    }
                    @Override public void onMediaSend(
                            java.util.List<com.callx.app.conversation.controllers.RecentMediaLoader.Item> items,
                            String caption, boolean isHD, boolean isViewOnce) {
                        if (items.isEmpty()) return;
                        sheet.dismiss();
                        String cap = caption == null || caption.isEmpty() ? null : caption;
                        // v238 BUG FIX: picking a single photo/video in the attach
                        // sheet and tapping "Send" used to upload + post it
                        // straight away (postStatusBatch) with zero chance to see
                        // it, add a caption, change privacy/expiry, or add
                        // stickers first — unlike every other single-media entry
                        // point (gallery pick, camera capture, layout) which all
                        // land back on THIS screen's own preview + Post button
                        // first. Route single selections through that same
                        // preview pipeline instead, so Post is still one manual
                        // tap on this screen — same as the layout flow.
                        if (items.size() == 1) {
                            com.callx.app.conversation.controllers.RecentMediaLoader.Item item = items.get(0);
                            showSinglePickedPreview(item.uri, item.isVideo, cap);
                            return;
                        }
                        java.util.List<Uri> uris = new java.util.ArrayList<>();
                        java.util.List<Boolean> videoFlags = new java.util.ArrayList<>();
                        for (com.callx.app.conversation.controllers.RecentMediaLoader.Item item : items) {
                            uris.add(item.uri);
                            videoFlags.add(item.isVideo);
                        }
                        postStatusBatch(uris, videoFlags, cap);
                    }
                    @Override public void onMediaEdit(
                            java.util.List<com.callx.app.conversation.controllers.RecentMediaLoader.Item> items,
                            String caption, boolean isHD) {
                        if (items.isEmpty()) return;
                        sheet.dismiss();

                        // NEW: a single picked VIDEO's pencil/Edit action now opens
                        // the real Reel Edit screen (feature-reels' ReelEditorActivity
                        // — filters/effects/speed/stickers/trim/sound, the same full
                        // editor Reels itself uses) instead of the limited chat-grade
                        // MediaEditActivity (trim-only for video, no filters/effects).
                        // Reused as-is, no duplicate editor code: launched by class
                        // name (feature-status can't depend on feature-reels) with
                        // EXTRA_TARGET_STATUS=true — the same flag/return-path
                        // ReelCameraActivity → ReelEditorActivity already uses for
                        // Status's own camera button, wired to reelCameraLauncher /
                        // handleReelCameraResult() so it lands back on THIS screen's
                        // preview (tapping the editor's back arrow or Done both just
                        // return here, exactly like every other single-media entry
                        // point on this screen).
                        if (items.size() == 1 && items.get(0).isVideo) {
                            Uri videoUri = items.get(0).uri;
                            Intent reelEditIntent = new Intent();
                            reelEditIntent.setClassName(getPackageName(), "com.callx.app.editor.ReelEditorActivity");
                            reelEditIntent.putExtra("editor_video_uri", videoUri.toString());
                            reelEditIntent.putExtra("is_file_path", false);
                            reelEditIntent.putExtra("target_status", true);
                            reelEditIntent.putExtra("allow_media_edit_fallback", true);
                            reelEditIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            if (reelEditIntent.resolveActivity(getPackageManager()) != null) {
                                pendingSingleVideoEditCaption = (caption == null || caption.isEmpty()) ? null : caption;
                                reelCameraLauncher.launch(reelEditIntent);
                                return;
                            }
                            // Reels module not present on this build — fall through
                            // to the chat-grade editor below, same fallback pattern
                            // openReelCamera() uses.
                        }

                        // Same idea as the video branch above, for a single picked
                        // PHOTO: pencil/Edit now opens the real Reel Photo Edit
                        // screen (feature-reels' ReelPhotoEditorActivity —
                        // filters/effects/caption/stickers/adjust, titled "Edit
                        // Status" via target_status) instead of the chat-grade
                        // MediaEditActivity directly. allow_media_edit_fallback
                        // still sends it on to MediaEditActivity afterwards (Back
                        // or Done), so the final result — and where it lands back
                        // on this screen — is identical either way; only the
                        // editor in front of it is richer now. Same
                        // reelCameraLauncher/handleReelCameraResult this screen's
                        // other entry points already share.
                        if (items.size() == 1 && !items.get(0).isVideo) {
                            Uri photoUri = items.get(0).uri;
                            Intent photoEditIntent = new Intent();
                            photoEditIntent.setClassName(getPackageName(), "com.callx.app.editor.ReelPhotoEditorActivity");
                            photoEditIntent.putExtra("photo_editor_uri", photoUri.toString());
                            photoEditIntent.putExtra("photo_editor_index", 0);
                            photoEditIntent.putExtra("photo_editor_count", 1);
                            photoEditIntent.putExtra("target_status", true);
                            photoEditIntent.putExtra("allow_media_edit_fallback", true);
                            photoEditIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            if (photoEditIntent.resolveActivity(getPackageManager()) != null) {
                                pendingSingleVideoEditCaption = (caption == null || caption.isEmpty()) ? null : caption;
                                reelCameraLauncher.launch(photoEditIntent);
                                return;
                            }
                            // Reels module not present on this build — fall through
                            // to the chat-grade editor below.
                        }

                        java.util.ArrayList<String> uriStrings = new java.util.ArrayList<>();
                        java.util.ArrayList<Integer> videoFlags = new java.util.ArrayList<>();
                        for (com.callx.app.conversation.controllers.RecentMediaLoader.Item item : items) {
                            uriStrings.add(item.uri.toString());
                            videoFlags.add(item.isVideo ? 1 : 0);
                        }
                        Intent intent = new Intent(NewStatusActivity.this,
                                com.callx.app.conversation.controllers.MediaEditActivity.class);
                        intent.putStringArrayListExtra(
                                com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_URIS, uriStrings);
                        intent.putIntegerArrayListExtra(
                                com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_IS_VIDEO, videoFlags);
                        intent.putExtra(com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_CAPTION, caption);
                        intent.putExtra(com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_HD, isHD);
                        statusMediaEditLauncher.launch(intent);
                    }
                });

        if (pre == null) sheet.setContentView(v);   // prebuilt dialogs already hold the content
        sheet.show();
    }

    /** v216: Opens StatusLayoutPickerActivity to select 1-6 photos + layout style. */
    private void openLayoutPicker() {
        Intent intent = new Intent(this, StatusLayoutPickerActivity.class);
        layoutPickerLauncher.launch(intent);
    }

    /**
     * v237: Opens MediaEditActivity on the single already-flattened layout
     * collage file, so the person can crop/filter/draw/add text on their
     * chosen layout exactly like any other status photo — as ONE image,
     * never as the individual photos it was built from.
     */
    private void openLayoutEditor(Uri composedCollageUri) {
        java.util.ArrayList<String> uriStrings = new java.util.ArrayList<>();
        uriStrings.add(composedCollageUri.toString());
        java.util.ArrayList<Integer> videoFlags = new java.util.ArrayList<>();
        videoFlags.add(0); // the collage is always a flattened image, never a video

        Intent intent = new Intent(this, com.callx.app.conversation.controllers.MediaEditActivity.class);
        intent.putStringArrayListExtra(
                com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_URIS, uriStrings);
        intent.putIntegerArrayListExtra(
                com.callx.app.conversation.controllers.MediaEditActivity.EXTRA_IS_VIDEO, videoFlags);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        layoutMediaEditLauncher.launch(intent);
    }

    /**
     * Shared MediaEditActivity result handler — used directly by
     * statusMediaEditLauncher (attach sheet's plain Edit action), AND by
     * handleReelCameraResult() when ReelEditorActivity forwards a result it
     * received FROM MediaEditActivity (see ReelEditorActivity's
     * allowMediaEditFallback / goBackOrToMediaEdit() — backing out of the
     * Reel Edit screen for an already-picked video opens this same media
     * editing screen, whose result is transparently passed through). Kept
     * as one method so both paths land on the exact same preview pipeline
     * instead of duplicating this logic.
     */
    private void handleMediaEditActivityResult(int resultCode, Intent data) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) return;
        java.util.ArrayList<String> uriStrings = data.getStringArrayListExtra(
                com.callx.app.conversation.controllers.MediaEditActivity.RESULT_URIS);
        if (uriStrings == null || uriStrings.isEmpty()) return;
        String caption = data.getStringExtra(
                com.callx.app.conversation.controllers.MediaEditActivity.RESULT_CAPTION);
        String cap = caption == null || caption.isEmpty() ? null : caption;
        // v238 BUG FIX: editing a single photo/video from the attach
        // sheet used to auto-upload + post it immediately
        // (postStatusBatch) the moment MediaEditActivity returned —
        // with no preview, no chance to set privacy/expiry/stickers,
        // unlike every other single-media entry point on this screen
        // (gallery pick, camera, layout). A single edited item now
        // goes through that exact same pickedImage/pickedVideo +
        // showImagePreview()/showVideoPreview() pipeline instead, so
        // Post is still one manual tap on this screen — same as the
        // layout flow. Multi-item edits (2+) keep posting as a batch,
        // same as before.
        if (uriStrings.size() == 1) {
            Uri u = Uri.parse(uriStrings.get(0));
            String mime = getContentResolver().getType(u);
            boolean isVideo = mime != null && mime.startsWith("video");
            showSinglePickedPreview(u, isVideo, cap);
            return;
        }
        java.util.List<Uri> uris = new java.util.ArrayList<>();
        java.util.List<Boolean> videoFlags = new java.util.ArrayList<>();
        for (String s : uriStrings) {
            Uri u = Uri.parse(s);
            uris.add(u);
            String mime = getContentResolver().getType(u);
            videoFlags.add(mime != null && mime.startsWith("video"));
        }
        // Layout no longer routes through MediaEditActivity (see
        // layoutPickerLauncher below), so multi-item results here are
        // always the plain multi-select attach-sheet flow — post each
        // edited photo as its own status. Advance Editing only ever sends
        // a single video in, but clear its flag defensively so a stray
        // multi-item result can never leave it armed for a later edit.
        pendingAdvanceEditWizardJump = false;
        postStatusBatch(uris, videoFlags, cap);
    }

    /** The server skips unknown usernames silently (and never reveals blocks), so tell the owner about
     *  @names that don't exist at all — checked against the usernames index after a successful post. */
    private void warnUnresolvedMentions(com.callx.app.models.StatusItem item) {
        final android.content.Context app = getApplicationContext();
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("@([A-Za-z0-9_]{3,30})");
        for (String t : new String[]{item.text, item.caption}) {
            if (t == null) continue;
            java.util.regex.Matcher m = p.matcher(t);
            while (m.find()) names.add(m.group(1).toLowerCase());
        }
        if (item.stickersJson != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"type\"\\s*:\\s*\"mention\"[^}]*?\"username\"\\s*:\\s*\"([A-Za-z0-9_]{3,30})\"")
                    .matcher(item.stickersJson);
            while (m.find()) names.add(m.group(1).toLowerCase());
        }
        for (String n : names) {
            com.callx.app.utils.MentionUserSearch.exists(n, ok -> {
                if (!ok) android.widget.Toast.makeText(app, app.getString(R.string.ns_mention_not_found, n),
                        android.widget.Toast.LENGTH_LONG).show();
            });
        }
    }

    /** v216: AI image prompt dialog — opens text input, result generates an AI image for status. */
    private void showAiImagePromptDialog() {
        android.widget.EditText et = new android.widget.EditText(this);
        et.setHint("Describe the image you want…");
        AlertDialogStyler.showRounded(new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("AI Image for Status")
            .setView(et)
            .setPositiveButton("Generate", (d, w) -> {
                String prompt = et.getText().toString().trim();
                if (!prompt.isEmpty()) {
                    toast(R.string.ns_toast_ai_image_generation_coming_soon);
                }
            })
            .setNegativeButton("Cancel", null)
            .create());
    }

    // ── Attach sheet (Gallery) — reuses feature-chat's shared sheet ────────
    // Same bottom_sheet_attach.xml + AttachSheetRecentMediaBinder that
    // ChatMediaController (1-1 chat) and GroupChatActivity already share, so
    // Status gets the same multi-select grid, caption field, Edit action and
    // view-once toggle instead of a 3rd hand-rolled picker.
    private final java.util.concurrent.ExecutorService statusAttachMediaExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    // ── Media pickers (gallery) ───────────────────────────────────────────
    private ActivityResultLauncher<androidx.activity.result.PickVisualMediaRequest> statusMediaPicker;
    private ActivityResultLauncher<Intent> statusMoreAppsChooser;

    /** Gallery / "See more": system photo picker for photos AND videos. */
    private void launchStatusMediaPicker() {
        statusMediaPicker.launch(new androidx.activity.result.PickVisualMediaRequest.Builder()
                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE)
                .build());
    }

    /** "More apps": system file chooser limited to image/video. */
    private void launchStatusMoreAppsChooser() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        statusMoreAppsChooser.launch(Intent.createChooser(intent, "Open with"));
    }

    /** Single pick from either picker: route by MIME type to the right preview. */
    private void handleStatusPickedUri(Uri uri) {
        if (uri == null) return;
        String mime = getContentResolver().getType(uri);
        showSinglePickedPreview(uri, mime != null && mime.startsWith("video"), null);
    }

    private void setupMediaPickers() {
        statusMediaPicker = registerForActivityResult(
                new ActivityResultContracts.PickVisualMedia(), this::handleStatusPickedUri);
        statusMoreAppsChooser = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), r -> {
                    if (r.getResultCode() == RESULT_OK && r.getData() != null) {
                        handleStatusPickedUri(r.getData().getData());
                    }
                });
        imagePicker = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (uri == null) return;
            pickedImage = uri; pickedVideo = null;
            showImagePreview(uri);
        });
        videoPicker = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (uri == null) return;
            pickedVideo = uri; pickedImage = null;
            showVideoPreview(uri);
        });
    }
    // ── Camera capture (NEW) ──────────────────────────────────────────────
    private void setupCameraCapture() {
        cameraCapture = registerForActivityResult(
            new ActivityResultContracts.TakePicture(), success -> {
                if (success && cameraImageUri != null) {
                    pickedImage = cameraImageUri; pickedVideo = null;
                    showImagePreview(cameraImageUri);
                }
            });
        cameraVideoCapture = registerForActivityResult(
            new ActivityResultContracts.GetContent(), uri -> {
                // Video from camera intent — handled via system camera
                if (uri == null) return;
                pickedVideo = uri; pickedImage = null;
                showVideoPreview(uri);
            });
    }
    private void captureFromCamera() {
        if (!hasCameraPermission()) { requestCameraPermission(); return; }
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, "status_" + System.currentTimeMillis() + ".jpg");
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            cameraImageUri = getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (cameraImageUri != null) cameraCapture.launch(cameraImageUri);
        } catch (Exception e) {
            toast(getString(R.string.ns_toast_camera_error, e.getMessage()));
        }
    }

    // ── Reels camera (NEW) — same camera as Reels tab's + / Create button ──
    /**
     * Opens feature-reels' ReelCameraActivity — the full-feature camera
     * (filters, effects, speed control, stickers, text overlays, trending
     * audio, drafts, multi-clip) instead of the plain photo-only system
     * camera. Launched by class name (no compile-time module dependency)
     * since feature-status can't depend on feature-reels.
     *
     * The camera → editor chain is told target_status=true, which makes it
     * hand the finished video back here as an activity result (see
     * ReelCameraActivity / ReelEditorActivity) instead of continuing on
     * into the Reels upload/post flow.
     */
    /**
     * "Advance Editing" — Create step, media already picked. Routes to
     * whichever full-featured editor matches the picked media type, then —
     * because allow_media_edit_fallback is set on both — on to
     * MediaEditActivity ("media editing screen") either way, before landing
     * back on Add Status at the Edit step (step 2). Both branches reuse
     * reelCameraLauncher/handleReelCameraResult, the exact code the attach
     * sheet's pencil/Edit action already relies on, so the round trip is
     * identical to that path except for pendingAdvanceEditWizardJump, which
     * is what makes the result land on step 2 instead of staying on Create.
     */
    private void openAdvanceEditingForPickedMedia() {
        if (pickedVideo != null) {
            openAdvanceEditingForPickedVideo();
        } else if (pickedImage != null) {
            openAdvanceEditingForPickedImage();
        } else {
            toast(R.string.ns_toast_pehle_photo_ya_video_select);
        }
    }

    /** Video branch — opens the real Reel Edit screen (feature-reels'
     *  ReelEditorActivity), same as the attach sheet's pencil/Edit action. */
    private void openAdvanceEditingForPickedVideo() {
        Intent reelEditIntent = new Intent();
        reelEditIntent.setClassName(getPackageName(), "com.callx.app.editor.ReelEditorActivity");
        reelEditIntent.putExtra("editor_video_uri", pickedVideo.toString());
        reelEditIntent.putExtra("is_file_path", false);
        reelEditIntent.putExtra("target_status", true);
        reelEditIntent.putExtra("allow_media_edit_fallback", true);
        reelEditIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (reelEditIntent.resolveActivity(getPackageManager()) == null) {
            toast(R.string.ns_toast_advance_editing_is_not_available);
            return;
        }
        String existingCaption = binding.etCaption != null && binding.etCaption.getText() != null
                ? binding.etCaption.getText().toString().trim() : null;
        pendingSingleVideoEditCaption = (existingCaption == null || existingCaption.isEmpty())
                ? null : existingCaption;
        pendingAdvanceEditWizardJump = true;
        reelCameraLauncher.launch(reelEditIntent);
    }

    /** Photo branch — opens the real Reel Photo Edit screen (feature-reels'
     *  ReelPhotoEditorActivity: filters/effects/caption/stickers/adjust),
     *  same "Edit Status"-titled screen the attach sheet's pencil/Edit
     *  action would open for a single picked photo. */
    private void openAdvanceEditingForPickedImage() {
        Intent photoEditIntent = new Intent();
        photoEditIntent.setClassName(getPackageName(), "com.callx.app.editor.ReelPhotoEditorActivity");
        photoEditIntent.putExtra("photo_editor_uri", pickedImage.toString());
        photoEditIntent.putExtra("photo_editor_index", 0);
        photoEditIntent.putExtra("photo_editor_count", 1);
        photoEditIntent.putExtra("target_status", true);
        photoEditIntent.putExtra("allow_media_edit_fallback", true);
        photoEditIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (photoEditIntent.resolveActivity(getPackageManager()) == null) {
            toast(R.string.ns_toast_advance_editing_is_not_available);
            return;
        }
        String existingCaption = binding.etCaption != null && binding.etCaption.getText() != null
                ? binding.etCaption.getText().toString().trim() : null;
        // Shared with the video branch — handleReelCameraResult()'s photo-mode
        // path (is_photo=true) doesn't currently read a preset caption back
        // in, but keeping this set costs nothing and matches the video branch
        // if that ever changes.
        pendingSingleVideoEditCaption = (existingCaption == null || existingCaption.isEmpty())
                ? null : existingCaption;
        pendingAdvanceEditWizardJump = true;
        preserveStoryOverlaysOnNextPhoto = true;
        reelCameraLauncher.launch(photoEditIntent);
    }

    private void openReelCamera() {
        try {
            Intent intent = new Intent();
            intent.setClassName(getPackageName(), "com.callx.app.camera.ReelCameraActivity");
            intent.putExtra("target_status", true);
            if (intent.resolveActivity(getPackageManager()) == null) {
                // Reels module not present on this build — fall back to the plain camera.
                captureFromCamera();
                return;
            }
            reelCameraLauncher.launch(intent);
        } catch (Exception e) {
            toast(getString(R.string.ns_toast_camera_error_2, e.getMessage()));
            captureFromCamera();
        }
    }

    /**
     * Handles the result bubbled back from ReelCameraActivity → ReelEditorActivity,
     * AND from ReelEditorActivity opened directly on an already-picked video via
     * the attach sheet's pencil/Edit action (see onMediaEdit() in showStatusAddSheet())
     * — both return the same result shape via ReelEditorActivity.finishForStatusResult().
     */
    private void handleReelCameraResult(androidx.activity.result.ActivityResult result) {
        // Only relevant to the pencil-edit-video path; always cleared here so a
        // later plain camera round-trip never picks up a stale caption.
        String presetCaption = pendingSingleVideoEditCaption;
        pendingSingleVideoEditCaption = null;
        if (result.getResultCode() != RESULT_OK || result.getData() == null) {
            // Cancelled out of the Reel Edit screen entirely (not the
            // allow_media_edit_fallback hop) — don't leave the Advance
            // Editing flag armed for some unrelated later result.
            pendingAdvanceEditWizardJump = false;
            preserveStoryOverlaysOnNextPhoto = false;
            return;
        }
        Intent data = result.getData();

        // NEW: backing out of the Reel Edit screen (opened directly on an
        // already-picked video — see allow_media_edit_fallback above)
        // forwards MediaEditActivity's own result through unchanged, rather
        // than a normal "finished editing in Reel Edit" result. Recognise
        // that shape (MediaEditActivity.RESULT_URIS) and hand it to the
        // exact same handler the plain attach-sheet Edit action uses, so
        // both paths land on the identical preview pipeline.
        if (data.hasExtra(com.callx.app.conversation.controllers.MediaEditActivity.RESULT_URIS)) {
            handleMediaEditActivityResult(result.getResultCode(), data);
            return;
        }

        // NEW: Photo mode — ReelCameraActivity bakes the filter/overlays itself
        // and returns the JPEG directly (no video editor in the loop).
        boolean isPhoto = data.getBooleanExtra("is_photo", false);
        String photoUriStr = data.getStringExtra("photo_uri");
        if (isPhoto && photoUriStr != null && !photoUriStr.isEmpty()) {
            Uri photoUri = Uri.fromFile(new java.io.File(photoUriStr));
            String caption = data.getStringExtra("text_overlay");
            showSinglePickedPreview(photoUri, false, caption);
            attachMusicStickerIfAny(data);
            return;
        }

        String videoUriStr = data.getStringExtra("video_uri");
        if (videoUriStr == null || videoUriStr.isEmpty()) return;
        boolean isFilePath  = data.getBooleanExtra("is_file_path", true);
        Uri videoUri = isFilePath
                ? Uri.fromFile(new java.io.File(videoUriStr))
                : Uri.parse(videoUriStr);

        String caption = data.getStringExtra("text_overlay");
        if ((caption == null || caption.isEmpty()) && presetCaption != null) caption = presetCaption;
        showSinglePickedPreview(videoUri, true, caption);
        attachMusicStickerIfAny(data);

        // ✅ FIX: pick up the custom cover frame from the Thumbnail tool (see
        // pendingCustomThumbnailFile javadoc) — must run AFTER
        // showSinglePickedPreview/showVideoPreview above, which clears it.
        String customThumbPath = data.getStringExtra("thumbnail_path");
        if (customThumbPath != null && !customThumbPath.isEmpty()) {
            java.io.File f = new java.io.File(customThumbPath);
            if (f.exists()) pendingCustomThumbnailFile = f;
        }
    }

    /**
     * If a trending-audio sound was picked in the camera, attach it as a
     * Music sticker on the status preview — same sticker/JSON format used
     * by StatusStickerPickerSheet's own "🎵 Music" option.
     */
    private void attachMusicStickerIfAny(Intent data) {
        final String soundTitle = data.getStringExtra("selected_sound_title");
        if (soundTitle == null || soundTitle.isEmpty()) return;
        final String soundId  = data.getStringExtra("selected_sound_id");
        final String soundUrl = data.getStringExtra("selected_sound_url");
        // Point 7: artist + cover now travel with the result (ReelEditorActivity
        // forwards them). Before, the card was built with artist "" and no
        // albumArt → blank art + no artist line.
        final String artist   = data.getStringExtra("selected_sound_artist");
        final String cover    = data.getStringExtra("selected_sound_cover");
        // (5) poster's trimmed range inside the song (ms) → sticker plays that part, not 0:00
        final int startMs     = data.getIntExtra("music_start_ms", 0);
        final int endMs       = data.getIntExtra("music_end_ms",   0);

        boolean haveAll = artist != null && !artist.isEmpty() && cover != null && !cover.isEmpty();
        if (haveAll || soundId == null || soundId.isEmpty()) {
            buildAndAddMusicSticker(soundTitle, artist, cover, soundId, soundUrl, startMs, endMs);
            return;
        }
        // Something is missing (older camera paths / tracks without cover) → try to
        // backfill from Firebase (sounds/{id}, then musicLibrary/{id}) BEFORE building
        // the sticker. Never blocks: if Firebase is slow/offline we build with what we
        // have after 2s. `done` makes sure the sticker is added exactly once.
        final boolean[] done = {false};
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable timeout = () -> {
            if (done[0]) return;
            done[0] = true;
            buildAndAddMusicSticker(soundTitle, artist, cover, soundId, soundUrl, startMs, endMs);
        };
        h.postDelayed(timeout, 2000L);
        lookupSoundMeta(FirebaseUtils.db().getReference("sounds").child(soundId), (a1, c1) -> {
            if ((a1 != null && !a1.isEmpty()) || (c1 != null && !c1.isEmpty())) {
                finishMusicBackfill(done, h, timeout, soundTitle, soundId, soundUrl, startMs, endMs, artist, cover, a1, c1);
            } else {
                lookupSoundMeta(FirebaseUtils.getMusicLibraryRef().child(soundId), (a2, c2) ->
                        finishMusicBackfill(done, h, timeout, soundTitle, soundId, soundUrl, startMs, endMs, artist, cover, a2, c2));
            }
        });
    }

    /** Merges the Firebase values into whatever the intent already had, then adds the sticker once. */
    private void finishMusicBackfill(boolean[] done, android.os.Handler h, Runnable timeout,
                                     String title, String soundId, String soundUrl,
                                     int startMs, int endMs,
                                     String artist, String cover, String fbArtist, String fbCover) {
        if (done[0]) return;           // the 2s timeout already added it
        done[0] = true;
        h.removeCallbacks(timeout);
        if (isFinishing() || isDestroyed()) return;
        String a = (artist != null && !artist.isEmpty()) ? artist : fbArtist; // intent value wins
        String c = (cover  != null && !cover.isEmpty())  ? cover  : fbCover;
        buildAndAddMusicSticker(title, a, c, soundId, soundUrl, startMs, endMs);
    }

    private interface SoundMetaCb { void onResult(String artist, String coverUrl); }

    /** Reads artist + coverUrl from a sounds/ or musicLibrary/ node (same keys both use). */
    private void lookupSoundMeta(DatabaseReference ref, SoundMetaCb cb) {
        ref.addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                String a = snap.exists() ? snap.child("artist").getValue(String.class) : null;
                String c = snap.exists() ? snap.child("coverUrl").getValue(String.class) : null;
                cb.onResult(a, c);
            }
            @Override public void onCancelled(@NonNull DatabaseError e) { cb.onResult(null, null); }
        });
    }

    /** Same sticker JSON as StatusStickerPickerSheet's own Music option ("albumArt" = cover). */
    private void buildAndAddMusicSticker(String title, String artist, String cover,
                                         String soundId, String soundUrl, int startMs, int endMs) {
        try {
            org.json.JSONObject musicJson = new org.json.JSONObject();
            musicJson.put("type",     "music");
            musicJson.put("song",     title);
            musicJson.put("artist",   artist != null ? artist : "");
            musicJson.put("albumArt", cover  != null ? cover  : "");
            musicJson.put("soundId",  soundId  != null ? soundId  : "");
            musicJson.put("soundUrl", soundUrl != null ? soundUrl : "");
            if (startMs > 0) musicJson.put("startMs", startMs); // bare numbers → read back with jsonNum()
            if (endMs   > 0) musicJson.put("endMs",   endMs);
            String json = musicJson.toString();
            addedStickerJsons.add(json);
            addStickerOverlay(json); // (also enforces one-music-sticker + starts the preview)
        } catch (Exception ignored) {}
    }

    private void captureVideoFromCamera() {
        if (!hasCameraPermission()) { requestCameraPermission(); return; }
        Intent intent = new Intent(MediaStore.ACTION_VIDEO_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_DURATION_LIMIT, 30); // 30s max
        intent.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1);
        if (intent.resolveActivity(getPackageManager()) != null) {
            startActivityForResult(intent, 9021);
        }
    }
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 9021 && resultCode == RESULT_OK && data != null) {
            Uri videoUri = data.getData();
            if (videoUri != null) { pickedVideo = videoUri; pickedImage = null; showVideoPreview(videoUri); }
        }
    }
    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }
    private void requestCameraPermission() {
        registerForActivityResult(new ActivityResultContracts.RequestPermission(),
            granted -> { if (!granted) toast(R.string.ns_toast_camera_permission_denied); })
            .launch(Manifest.permission.CAMERA);
    }
    // ── GIF / Sticker input (NEW) ─────────────────────────────────────────
    private void showGifInputDialog() {
        EditText et = new EditText(this);
        et.setHint("Paste GIF or sticker URL…");
        AlertDialogStyler.showRounded(new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Add GIF / Sticker")
            .setView(et)
            .setPositiveButton("Preview", (d, w) -> {
                String url = et.getText().toString().trim();
                if (url.isEmpty()) return;
                Uri parsed = Uri.parse(url);
                String scheme = parsed.getScheme();
                if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                        || parsed.getHost() == null) {
                    toast(R.string.ns_toast_enter_a_valid_https_link);
                    return;
                }
                fetchedPreview = null;
                pickedImage = Uri.parse(url); pickedVideo = null;
                showImagePreview(pickedImage);
                // Tag as gif type
                binding.btnPickImage.setTag("gif");
            })
            .setNegativeButton("Cancel", null)
            .create());
    }
    // ── Privacy button (NEW bottom sheet) ────────────────────────────────
    private void setupPrivacyButton() {
        selectedPrivacy = StatusPrivacyManager.getPrivacyMode(this);
        updatePrivacyLabel();
        loadAudienceData();
        binding.btnPrivacy.setOnClickListener(v -> {
            String myUid = safeUid();
            if (myUid == null) return;
            StatusPrivacyBottomSheet.show(this, myUid, (mode, uids) -> {
                selectedPrivacy = mode;
                privacyUids     = uids;
                isCloseFriends  = "close_friends".equals(mode);
                updatePrivacyLabel();
            });
        });
    }
    /** My contacts, for "My contacts" statuses; also refreshes the close friends list. */
    private final Set<String> myContactUids = new HashSet<>();

    private void loadAudienceData() {
        final String me = safeUid();
        if (me == null) return;
        com.callx.app.utils.StatusCloseFriendsManager.syncFromFirebase(getApplicationContext(), me);
        com.callx.app.utils.FirebaseUtils.getContactsRef(me).get().addOnSuccessListener(snap -> {
            for (com.google.firebase.database.DataSnapshot c : snap.getChildren())
                if (c.getKey() != null) myContactUids.add(c.getKey());
        });
    }

    /** Audience comes from the saved lists, so a remembered mode is applied even if the sheet was not opened. */
    private void applyAudience(com.callx.app.models.StatusItem item) {
        final Set<String> list;
        switch (selectedPrivacy) {
            case StatusPrivacyManager.PRIVACY_EXCEPT:   list = StatusPrivacyManager.getExceptList(this); break;
            case StatusPrivacyManager.PRIVACY_ONLY:     list = StatusPrivacyManager.getOnlyList(this); break;
            case "close_friends":
                list = com.callx.app.utils.StatusCloseFriendsManager.getLocalList(this); break;
            case StatusPrivacyManager.PRIVACY_CONTACTS: list = myContactUids; break;
            default:                                    list = null;
        }
        item.privacyList    = list == null || list.isEmpty() ? null : new ArrayList<>(list);
        item.isCloseFriends = "close_friends".equals(selectedPrivacy);
    }

    private void updatePrivacyLabel() {
        String label;
        switch (selectedPrivacy) {
            case StatusPrivacyManager.PRIVACY_EVERYONE: label = "👁 Everyone"; break;
            case StatusPrivacyManager.PRIVACY_CONTACTS: label = "👥 My contacts"; break;
            case StatusPrivacyManager.PRIVACY_EXCEPT:   label = "👥 Contacts except…"; break;
            case StatusPrivacyManager.PRIVACY_ONLY:     label = "🔒 Only share with…"; break;
            case "close_friends":                       label = "⭐ Close friends"; break;
            default: label = "👥 My contacts";
        }
        binding.btnPrivacy.setText(label);
    }
    // ── Expiry button (NEW) ───────────────────────────────────────────────
    private void setupExpiryButton() {
        updateExpiryLabel();
        View btnExpiry = binding.getRoot().findViewWithTag("btn_expiry");
        if (btnExpiry instanceof Button) {
            ((Button) btnExpiry).setOnClickListener(v -> showExpiryPicker());
        }
    }
    private void showExpiryPicker() {
        String[] labels = StatusCustomExpiryHelper.getLabelOptions();
        int[] hours     = StatusCustomExpiryHelper.getHoursOptions();
        AlertDialogStyler.showRounded(new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Status expires in…")
            .setItems(labels, (d, which) -> {
                selectedExpiryHours = hours[which];
                updateExpiryLabel();
            }).create());
    }
    private void updateExpiryLabel() {
        View btn = binding.getRoot().findViewWithTag("btn_expiry");
        if (btn instanceof Button)
            com.callx.app.chat.ui.MenuScroll.label(((Button) btn), StatusCustomExpiryHelper.labelFor(selectedExpiryHours), com.callx.app.chat.R.drawable.ic_timer);
    }
    // ── Close friends toggle (NEW) ────────────────────────────────────────
    private void setupCloseFriendsToggle() {
        View toggle = binding.getRoot().findViewWithTag("toggle_close_friends");
        if (toggle instanceof CompoundButton) {
            ((CompoundButton) toggle).setOnCheckedChangeListener((btn, checked) -> {
                isCloseFriends = checked;
                if (checked) {
                    selectedPrivacy = "close_friends";
                } else if ("close_friends".equals(selectedPrivacy)) {
                    selectedPrivacy = StatusPrivacyManager.PRIVACY_CONTACTS;
                }
                updatePrivacyLabel();
            });
        }
    }
    // ── Allow sharing toggle (NEW — mirrors WhatsApp "Allow sharing") ────────
    /**
     * Looks for a CompoundButton with tag "toggle_allow_sharing" in the layout.
     * When the user turns it OFF, allowSharing=false is saved with the status
     * and the repost icon is hidden from viewers in StatusViewerActivity.
     * Default is ON (true) — same behaviour as WhatsApp.
     */
    private void setupAllowSharingToggle() {
        View toggle = binding.getRoot().findViewWithTag("toggle_allow_sharing");
        if (toggle instanceof CompoundButton) {
            ((CompoundButton) toggle).setChecked(true); // default: allow sharing
            ((CompoundButton) toggle).setOnCheckedChangeListener((btn, checked) -> {
                allowSharing = checked;
            });
        }
        // If toggle doesn't exist in the current layout, allowSharing stays true (safe default)
    }
    // ── Level-stabilizer toggle (per-story opt-IN) ────────────────────────
    /**
     * Looks for a CompoundButton with tag "toggle_stabilizer" in the layout.
     * OFF by default — the story only gets the level-stabilizer when the
     * creator explicitly switches this on for THIS post. Leaving it off (or
     * having no such toggle in the layout) means stabilizerEnabled stays
     * false, so ordinary stories never pick up the effect and it never
     * shows up in Highlights either.
     */
    private void setupStabilizerToggle() {
        View toggle = binding.getRoot().findViewWithTag("toggle_stabilizer");
        if (toggle instanceof CompoundButton) {
            ((CompoundButton) toggle).setChecked(false);
            ((CompoundButton) toggle).setOnCheckedChangeListener((btn, checked) -> {
                stabilizerEnabled = checked;
            });
        }
    }
    // ── Ring color button (NEW — reuses the Highlights ring-color-picker) ──
    /**
     * Looks for a Button/View tagged "btn_ring_color" in the layout. Tapping
     * it opens the exact same {@link com.callx.app.highlights.HighlightRingColorPickerBottomSheet}
     * used to color a Highlights album, so the picked color/mode is saved on
     * THIS status (item.ringColor / item.ringMode) and shows up as a custom
     * ring around the owner's avatar on every viewer's status-tab card.
     */
    private void setupRingColorButton() {
        View btn = binding.getRoot().findViewWithTag("btn_ring_color");
        if (btn == null) return;
        updateRingColorLabel(btn);
        btn.setOnClickListener(v ->
            com.callx.app.highlights.HighlightRingColorPickerBottomSheet.show(
                this, selectedRingColor, selectedRingMode, selectedRingColor != null,
                (colorHex, mode) -> {
                    selectedRingColor = colorHex;
                    selectedRingMode  = mode;
                    updateRingColorLabel(btn);
                }));
    }
    private void updateRingColorLabel(View btn) {
        if (btn instanceof Button) {
            ((Button) btn).setText(selectedRingColor != null ? "\u26AA Ring color set" : "\u26AA Ring color");
        }
    }
    // ── Text align buttons (NEW) ──────────────────────────────────────────
    private void setupTextAlignButtons() {
        View btnLeft   = binding.getRoot().findViewWithTag("btn_align_left");
        View btnCenter = binding.getRoot().findViewWithTag("btn_align_center");
        View btnRight  = binding.getRoot().findViewWithTag("btn_align_right");
        if (btnLeft   != null) btnLeft.setOnClickListener(v -> setTextAlign("left"));
        if (btnCenter != null) btnCenter.setOnClickListener(v -> setTextAlign("center"));
        if (btnRight  != null) btnRight.setOnClickListener(v -> setTextAlign("right"));
    }
    private void setTextAlign(String align) {
        selectedTextAlign = align;
        refreshStepPreview();
    }
    // ── Bg color picker ───────────────────────────────────────────────────
    private void setupBgColorPicker() {
        for (int i = 0; i < BG_COLORS.length; i++) {
            final int idx = i;
            View swatch = getBgSwatch(i);
            if (swatch == null) continue;
            swatch.setBackgroundColor(BG_COLORS[i]);
            swatch.setOnClickListener(v -> {
                selectedBgColor = BG_COLORS[idx]; selectedTextColor = TEXT_COLORS_FOR_BG[idx];
                updateTextStatusPreview(); highlightSwatch(idx);
            });
        }
        highlightSwatch(0);
    }
    private View getBgSwatch(int idx) {
        try {
            int id = getResources().getIdentifier("color_swatch_" + idx, "id", getPackageName());
            return id != 0 ? findViewById(id) : null;
        } catch (Exception e) { return null; }
    }
    private void highlightSwatch(int sel) {
        for (int i = 0; i < BG_COLORS.length; i++) {
            View v = getBgSwatch(i);
            if (v != null) { v.setScaleX(i == sel ? 1.3f : 1f); v.setScaleY(i == sel ? 1.3f : 1f); }
        }
    }
    private void hideBgColorPicker() { binding.bgColorPickerRow.setVisibility(View.GONE); }
    private void showBgColorPicker()  { binding.bgColorPickerRow.setVisibility(View.VISIBLE); updateTextStatusPreview(); }
    // ── Font style picker ─────────────────────────────────────────────────
    private void setupFontStylePicker() {
        binding.btnFontDefault.setOnClickListener(v     -> setFont("default"));
        binding.btnFontBold.setOnClickListener(v        -> setFont("bold"));
        binding.btnFontItalic.setOnClickListener(v      -> setFont("italic"));
        binding.btnFontHandwriting.setOnClickListener(v -> setFont("handwriting"));
        View btnCondensed = binding.getRoot().findViewWithTag("btn_font_condensed");
        if (btnCondensed != null) btnCondensed.setOnClickListener(v -> setFont("condensed"));
        View btnSerif = binding.getRoot().findViewWithTag("btn_font_serif");
        if (btnSerif != null) btnSerif.setOnClickListener(v -> setFont("serif"));
    }
    private void setFont(String style) {
        selectedFontStyle = style;
        binding.btnFontDefault.setSelected("default".equals(style));
        binding.btnFontBold.setSelected("bold".equals(style));
        binding.btnFontItalic.setSelected("italic".equals(style));
        binding.btnFontHandwriting.setSelected("handwriting".equals(style));
        updateTextStatusPreview();
    }
    // ── Text input + link detection + mention ────────────────────────────
    private void setupTextInput() {
        binding.etText.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                int len = s.length();
                binding.tvCharCount.setText(len + " / 700");
                if (len > 700) binding.tilText.setError("Max 700 characters");
                else           binding.tilText.setError(null);
                updateTextStatusPreview();
                detectAndFetchLinkPreview(s.toString());
            }
        });
    }
    // ── Link preview (NEW) ────────────────────────────────────────────────
    private void detectAndFetchLinkPreview(String text) {
        String url = StatusLinkPreviewHelper.extractUrl(text);
        if (url == null) {
            detectedLinkUrl = null; fetchedPreview = null;
            hideLinkPreview();
            return;
        }
        if (url.equals(detectedLinkUrl)) return;
        detectedLinkUrl = url;
        showLinkPreviewLoading();
        StatusLinkPreviewHelper.fetch(url, new StatusLinkPreviewHelper.Callback() {
            @Override public void onResult(StatusLinkPreviewHelper.LinkPreview preview) {
                fetchedPreview = preview;
                runOnUiThread(() -> {
                    if (preview.isValid()) showLinkPreview(preview);
                    else hideLinkPreview();
                });
            }
            @Override public void onError(String error) {
                fetchedPreview = null;
                runOnUiThread(() -> hideLinkPreview());
            }
        });
    }
    private void showLinkPreviewLoading() {
        View card = binding.getRoot().findViewWithTag("link_preview_card");
        if (card != null) card.setVisibility(View.VISIBLE);
        View pb = binding.getRoot().findViewWithTag("link_preview_progress");
        if (pb != null) pb.setVisibility(View.VISIBLE);
        View content = binding.getRoot().findViewWithTag("link_preview_content");
        if (content != null) content.setVisibility(View.GONE);
    }
    private void showLinkPreview(StatusLinkPreviewHelper.LinkPreview preview) {
        View card = binding.getRoot().findViewWithTag("link_preview_card");
        if (card == null) return;
        card.setVisibility(View.VISIBLE);
        View pb = binding.getRoot().findViewWithTag("link_preview_progress");
        if (pb != null) pb.setVisibility(View.GONE);
        View content = binding.getRoot().findViewWithTag("link_preview_content");
        if (content != null) content.setVisibility(View.VISIBLE);
        TextView tvTitle = binding.getRoot().findViewWithTag("link_preview_title");
        if (tvTitle != null) tvTitle.setText(preview.title);
        TextView tvDesc = binding.getRoot().findViewWithTag("link_preview_desc");
        if (tvDesc != null) tvDesc.setText(preview.description);
        TextView tvDomain = binding.getRoot().findViewWithTag("link_preview_domain");
        if (tvDomain != null) tvDomain.setText(preview.domain);
        android.widget.ImageView ivImage = binding.getRoot().findViewWithTag("link_preview_image");
        if (ivImage != null && preview.imageUrl != null)
            Glide.with(this).load(preview.imageUrl).override(480, 853).into(ivImage);
    }
    private void hideLinkPreview() {
        View card = binding.getRoot().findViewWithTag("link_preview_card");
        if (card != null) card.setVisibility(View.GONE);
    }
    // ── Preview card ──────────────────────────────────────────────────────
    private void updateTextStatusPreview() {
        // status_step_preview_card (bound via refreshStepPreview) is now the
        // single preview for every wizard step — the old duplicate inline
        // card has been removed from the layout entirely.
        refreshStepPreview();
        if (pickedImage != null || pickedVideo != null) return;
        String text = binding.etText.getText().toString().trim();
        if (text.isEmpty()) return;
    }
    private void applyFontStyle(android.widget.TextView tv, String style) {
        if (style == null) return;
        switch (style) {
            case "bold":        tv.setTypeface(null, android.graphics.Typeface.BOLD); break;
            case "italic":      tv.setTypeface(null, android.graphics.Typeface.ITALIC); break;
            case "handwriting": tv.setTypeface(android.graphics.Typeface.MONOSPACE); break;
            case "condensed":   tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD); break;
            case "serif":       tv.setTypeface(android.graphics.Typeface.SERIF); break;
            default:            tv.setTypeface(null, android.graphics.Typeface.NORMAL);
        }
    }
    // ── Draft save/restore ────────────────────────────────────────────────
    private void saveDraft() {
        if (draftCleared || templateMode) return; // v739: a template session must never leak its music/text into the next status
        android.content.SharedPreferences.Editor ed = getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE)
            .edit().putString(KEY_DRAFT, binding.etText.getText().toString());
        // v651: stickers (pose, size, rotation, z-order, LOCK) + which one was selected.
        // Only written once the canvas has a size, otherwise toJsonWithScale() has no ratios and would corrupt the draft.
        if (stickerOverlayFrame != null && stickerOverlayFrame.getWidth() > 0 && stickerOverlayFrame.getHeight() > 0) {
            org.json.JSONArray arr = new org.json.JSONArray();
            int sel = -1;
            try {
                for (int i = 0; i < stickerOverlayFrame.getChildCount(); i++) {
                    View c = stickerOverlayFrame.getChildAt(i);
                    if (!(c instanceof StatusStickerOverlayView) || c == editorTextSticker || isPhotoLayerView(c)) continue;
                    StatusStickerOverlayView sv = (StatusStickerOverlayView) c;
                    if (sv.isRemoving()) continue;
                    if (sv == selectedSticker) sel = arr.length();
                    arr.put(new org.json.JSONObject(sv.toJsonWithScale()));
                }
            } catch (Exception ignored) { }
            if (arr.length() > 0) ed.putString(KEY_DRAFT_STICKERS, arr.toString()).putInt(KEY_DRAFT_SELECTED, sel);
            else ed.remove(KEY_DRAFT_STICKERS).remove(KEY_DRAFT_SELECTED);
        }
        ed.apply();
    }
    private void restoreDraft() {
        String draft = getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE).getString(KEY_DRAFT, "");
        if (draft != null && !draft.isEmpty()) binding.etText.setText(draft);
    }
    /**
     * v651: brings the draft's stickers back (same pose / size / rotation / z-order / lock) and re-selects the one
     * that was selected. Undo history is NOT persisted: restored stickers are the new baseline (no history steps).
     */
    private void restoreDraftStickers() {
        if (stickerOverlayFrame == null || getIntent().hasExtra(EXTRA_PREFILL_STICKER_JSON)
                || getIntent().hasExtra(EXTRA_TEMPLATE_JSON)) return;
        final android.content.SharedPreferences sp = getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE);
        final String raw = sp.getString(KEY_DRAFT_STICKERS, "");
        if (raw == null || raw.isEmpty()) return;
        final int sel = sp.getInt(KEY_DRAFT_SELECTED, -1);
        stickerOverlayFrame.post(() -> {
            StatusStickerOverlayView toSelect = null;
            undoSuppress = true;
            try {
                org.json.JSONArray arr = new org.json.JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    String json = arr.getJSONObject(i).toString();
                    addedStickerJsons.add(json);
                    addStickerOverlay(json);
                    if (i == sel) {
                        for (int k = stickerOverlayFrame.getChildCount() - 1; k >= 0; k--) {
                            View c = stickerOverlayFrame.getChildAt(k);
                            if (c instanceof StatusStickerOverlayView) { toSelect = (StatusStickerOverlayView) c; break; }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                undoSuppress = false;
            }
            if (toSelect != null) {
                final StatusStickerOverlayView s = toSelect;
                s.postDelayed(() -> showStickerSizeBar(s), 350);   // after its saved position has been applied
            }
        });
    }

    private void clearDraft() {
        draftCleared = true;
        getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE).edit()
            .remove(KEY_DRAFT).remove(KEY_DRAFT_STICKERS).remove(KEY_DRAFT_SELECTED).apply();
    }
    // ── Media preview helpers ─────────────────────────────────────────────
    /**
     * v238: Common landing spot for any single photo/video coming from the
     * attach sheet's "Send" or "Edit" chips — mirrors exactly what gallery
     * pick, camera capture, and the layout flow already do: set
     * pickedImage/pickedVideo, show the preview, optionally seed the
     * caption box, and leave posting to the person's own tap on Post.
     */
    private void showSinglePickedPreview(Uri uri, boolean isVideo, String caption) {
        if (isVideo) {
            pickedVideo = uri; pickedImage = null;
            showVideoPreview(uri);
        } else {
            pickedImage = uri; pickedVideo = null;
            showImagePreview(uri);
        }
        if (caption != null && !caption.isEmpty() && binding.etCaption != null) {
            binding.etCaption.setText(caption);
        }
        // Advance Editing round trip (Reel Edit → Media Editing) lands here
        // like any other single-media result — jump straight to the Edit
        // step (step 2) instead of leaving the person back on Create.
        if (pendingAdvanceEditWizardJump) {
            pendingAdvanceEditWizardJump = false;
            showWizardStep(1);
        }
    }
    private void showImagePreview(Uri uri) {
        stopVideoPreview();
        boolean changedMedia = editorMediaUri == null || !editorMediaUri.equals(uri);
        if (changedMedia) {
            editorMediaUri = uri;
            editorMediaScale = 1f;
            editorGesturePointerCount = 0;
            editorPinchStartDistance = 0f;
            editorPhotoMode = true;
            editorDrawMode = false;
            if (!preserveStoryOverlaysOnNextPhoto) {
                editorAiLabelEnabled = false;
                if (drawingOverlay != null) drawingOverlay.clearDrawing();
                removeEditorTextOverlayView(false);
                clearPhotoLayers();
                if (editorAiLabel != null) {
                    stickerOverlayFrame.removeView(editorAiLabel);
                    editorAiLabel = null;
                }
            }
            preserveStoryOverlaysOnNextPhoto = false;
            if (drawingOverlay != null) drawingOverlay.setDrawEnabled(false);
        }
        binding.ivPreview.setVisibility(View.VISIBLE);
        binding.ivVideoHint.setVisibility(View.GONE);
        binding.btnDiscardMedia.setVisibility(View.VISIBLE);
        // Also show the overlay frame (so stickers are visible over the image)
        if (stickerOverlayFrame != null) stickerOverlayFrame.setVisibility(View.VISIBLE);
        if (editorBlurBackground != null) {
            editorBlurBackground.setVisibility(View.VISIBLE);
            Glide.with(this).load(uri)
                    .apply(new RequestOptions().transform(new CenterCrop(),
                            new StatusBlurTransformation(12)))
                    .into(editorBlurBackground);
        }
        // v587: decode larger than the view so pinch-zoom (up to 5x) and the 1080px export stay sharp.
        // AT_MOST never upscales small photos; hardware bitmaps are off because renderStoryCanvas()
        // draws into a software Canvas (hardware bitmaps throw there).
        Glide.with(this).load(uri).fitCenter()
                .downsample(com.bumptech.glide.load.resource.bitmap.DownsampleStrategy.AT_MOST)
                .override(1800, 3200)
                .disallowHardwareConfig()
                .into(binding.ivPreview);
        binding.ivPreview.setScaleX(1f);
        binding.ivPreview.setScaleY(1f);
        binding.ivPreview.setTranslationX(0f);
        binding.ivPreview.setTranslationY(0f);
        binding.ivPreview.setRotation(0f);
        editorMediaRotation = 0f;
        editorMediaScale = 1f;
        binding.captionGroup.setVisibility(View.VISIBLE);
        hideBgColorPicker();
        sizeStoryCanvas();
        String text = binding.etText.getText() == null ? "" : binding.etText.getText().toString().trim();
        if (editorTextOverlay != null) setEditorTextOverlay(editorTextOverlay.getText().toString());
        else if (!text.isEmpty()) setEditorTextOverlay(text);
        refreshStepPreview();
        updateEditorRailForMedia();
        updateMediaLayerChrome();
        if (wizardStep == 0) showWizardStep(1);
    }
    private void showVideoPreview(Uri uri) {
        // ✅ FIX: default-clear any earlier custom thumbnail pick — only
        // handleReelCameraResult() re-arms it, right after this call, when
        // the Reel Edit screen actually returned one for THIS video.
        pendingCustomThumbnailFile = null;
        boolean changedMedia = editorMediaUri == null || !editorMediaUri.equals(uri);
        if (changedMedia) {
            editorMediaUri = uri;
            editorMediaScale = 1f;
            editorDrawMode = false;
            if (drawingOverlay != null) {
                drawingOverlay.clearDrawing();
                drawingOverlay.setDrawEnabled(false);
            }
            removeEditorTextOverlayView(false);
            clearPhotoLayers();   // v732: photo layers are photo-only
            if (editorAiLabel != null) {
                stickerOverlayFrame.removeView(editorAiLabel);
                editorAiLabel = null;
                editorAiLabelEnabled = false;
            }
        }
        editorPhotoMode = false; // video transforms are handled in the existing Reel editor
        binding.ivPreview.setVisibility(View.VISIBLE);
        binding.ivVideoHint.setVisibility(View.VISIBLE);
        binding.btnDiscardMedia.setVisibility(View.VISIBLE);
        if (stickerOverlayFrame != null) stickerOverlayFrame.setVisibility(View.VISIBLE);
        if (editorBlurBackground != null) {
            editorBlurBackground.setVisibility(View.VISIBLE);
            Glide.with(this).load(uri)
                    .apply(new RequestOptions().transform(new CenterCrop(),
                            new StatusBlurTransformation(12)))
                    .into(editorBlurBackground);
        }
        // Decode the photo at (up to) 2400px instead of the view's ~1000px: the story is baked from this view,
        // so a view-sized bitmap would be stretched again at bake time and the photo edge would look soft.
        Glide.with(this).load(uri).fitCenter().override(2400, 2400)
                .downsample(com.bumptech.glide.load.resource.bitmap.DownsampleStrategy.AT_MOST)
                .format(com.bumptech.glide.load.DecodeFormat.PREFER_ARGB_8888)
                .disallowHardwareConfig()
                .into(binding.ivPreview);
        binding.ivPreview.setScaleX(1f);
        binding.ivPreview.setScaleY(1f);
        binding.ivPreview.setTranslationX(0f);
        binding.ivPreview.setTranslationY(0f);
        binding.ivPreview.setRotation(0f);
        editorMediaRotation = 0f;
        binding.captionGroup.setVisibility(View.VISIBLE);
        hideBgColorPicker();
        sizeStoryCanvas();
        refreshStepPreview();
        updateEditorRailForMedia();
        updateMediaLayerChrome();
        startVideoPreview(uri);
        if (wizardStep == 0) showWizardStep(1);
    }
    private void discardMedia() {
        if (templateMode) { // v739: the placeholder base IS the template — removing it would break the boxes
            AlertDialogStyler.showRounded(new androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Template chhod du?")
                    .setMessage("Ye template wala status cancel ho jayega.")
                    .setPositiveButton("Haan", (d, w) -> finish())
                    .setNegativeButton("Nahi", null)
                    .create());
            return;
        }
        pickedImage = null; pickedVideo = null; cameraImageUri = null;
        stopVideoPreview();
        updateEditorRailForMedia();
        editorMediaUri = null;
        editorPhotoMode = false;
        editorMediaScale = 1f;
        editorGesturePointerCount = 0;
        editorPinchStartDistance = 0f;
        editorDrawMode = false;
        editorAiLabelEnabled = false;
        if (drawingOverlay != null) {
            drawingOverlay.clearDrawing();
            drawingOverlay.setDrawEnabled(false);
        }
        removeEditorTextOverlayView(false);
        clearPhotoLayers();
        selectedLocationName = null; selectedLocationLat = 0d; selectedLocationLng = 0d;
        if (editorAiLabel != null) {
            stickerOverlayFrame.removeView(editorAiLabel);
            editorAiLabel = null;
        }
        if (editorBlurBackground != null) {
            Glide.with(this).clear(editorBlurBackground);
            editorBlurBackground.setVisibility(View.GONE);
        }
        binding.btnPickImage.setTag(null);
        pendingCustomThumbnailFile = null;
        binding.ivPreview.setVisibility(View.GONE);
        binding.ivPreview.setScaleX(1f);
        binding.ivPreview.setScaleY(1f);
        binding.ivPreview.setTranslationX(0f);
        binding.ivPreview.setTranslationY(0f);
        binding.ivPreview.setRotation(0f);
        editorMediaRotation = 0f;
        binding.ivVideoHint.setVisibility(View.GONE);
        binding.btnDiscardMedia.setVisibility(View.GONE);
        binding.captionGroup.setVisibility(View.GONE);
        showBgColorPicker();
        refreshStepPreview();
        updateMediaLayerChrome();
        if (wizardStep == 1) showWizardStep(0);
    }

    /** Returns a JSON array string of all added sticker configs, or "" if none. */
    /**
     * Text overlay kept as DATA (Reels-style overlay layer) instead of being burned into the photo,
     * so it stays sharp after upload compression. Snapshotted right before the photo is baked;
     * consumed (reset) by buildStickersJson().
     */
    private volatile String pendingTextOverlayJson;

    /** null = nothing to keep as data (no text / not a baked photo / serialising failed) -> text is baked as before. */
    private String snapshotTextOverlayJson() {
        if (!editorPhotoMode || stickerOverlayFrame == null || editorTextOverlay == null || editorTextSticker == null
                || editorTextSticker.getVisibility() != View.VISIBLE
                || editorTextOverlay.getText().toString().trim().isEmpty()
                || stickerOverlayFrame.getWidth() <= 0 || stickerOverlayFrame.getHeight() <= 0) return null;
        // geometry comes from the engine state (includes a pending safe-area nudge); wrapper has no padding → same box as the text
        final float[] st = editorTextSticker.captureState();
        return com.callx.app.utils.StatusTextOverlayRenderer.toJson(this,
                editorTextOverlay.getText().toString(),
                st[0] + editorTextSticker.getWidth() / 2f, st[1] + editorTextSticker.getHeight() / 2f, st[2], st[3],
                DRAW_COLORS[editorTextColorIdx], editorTextBgMode, editorTextSizeSp,
                editorTextFontIdx, editorTextAlignIdx,
                stickerOverlayFrame.getWidth(), stickerOverlayFrame.getHeight(),
                Math.max(dp(120), stickerOverlayFrame.getWidth() - dp(105)));
    }

    private String buildStickersJson() {
        if (stickerOverlayFrame == null) return "";
        java.util.List<String> jsons = new java.util.ArrayList<>();
        final String textOverlayJson = pendingTextOverlayJson;
        pendingTextOverlayJson = null;
        if (textOverlayJson != null) jsons.add(textOverlayJson);
        for (int i = 0; i < stickerOverlayFrame.getChildCount(); i++) {
            View child = stickerOverlayFrame.getChildAt(i);
            if (child == editorTextSticker) continue; // saved above as "overlaytext" (or baked into the photo)
            if (isPhotoLayerView(child)) continue;    // v732: photo layers are baked into the story image
            if (child instanceof com.callx.app.stickers.StatusStickerOverlayView) {
                com.callx.app.stickers.StatusStickerOverlayView sv =
                        (com.callx.app.stickers.StatusStickerOverlayView) child;
                String j = sv.toJsonWithScale();
                try { org.json.JSONObject lo = new org.json.JSONObject(j); if (lo.has("locked")) { lo.remove("locked"); j = lo.toString(); } }
                catch (Exception ignored) { }   // "locked" is a composer-only flag
                if ("addyours".equals(sv.getStickerType())) j = withAddYoursTemplate(j);
                jsons.add(j);
            }
        }
        if (jsons.isEmpty()) return "";
        return "[" + android.text.TextUtils.join(",", jsons) + "]";
    }

    /**
     * v578: the chain STARTER's Add Yours sticker (tpl=true, no originUid yet) gets a "template" snapshot baked in:
     * sticker size/rotation/position always, plus background / font / text colour / alignment when this is a text
     * status. Joiners get the same look pre-applied (applyAddYoursTemplate). "tpl" itself is dropped from the post.
     */
    private String withAddYoursTemplate(String stickerJson) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(stickerJson);
            boolean wantsTpl = o.optBoolean("tpl", false);
            o.remove("tpl");
            if (wantsTpl && o.optString("originUid", "").isEmpty() && !o.has("template")) {
                org.json.JSONObject t = new org.json.JSONObject();
                if (pickedImage == null && pickedVideo == null) { // text status: style is part of the look
                    t.put("bgColor",   String.format("#%08X", selectedBgColor));
                    t.put("textColor", String.format("#%08X", selectedTextColor));
                    t.put("fontStyle", selectedFontStyle != null ? selectedFontStyle : "default");
                    t.put("textAlign", selectedTextAlign != null ? selectedTextAlign : "center");
                }
                t.put("scale",       o.optDouble("scale", 1.0));
                t.put("rotationDeg", o.optDouble("rotationDeg", 0.0));
                if (o.has("posXRatio") && o.has("posYRatio")) {
                    t.put("posXRatio", o.optDouble("posXRatio", -1));
                    t.put("posYRatio", o.optDouble("posYRatio", -1));
                }
                o.put("template", t);
            }
            return o.toString();
        } catch (Exception e) {
            return stickerJson;
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // v738 — photo-slot templates ("Use this template")
    // Poster: "Make template" pill → buildTemplateJson() stored on the status.
    // Viewer: StatusViewerActivity's chip opens this screen at the Edit step with the poster's music/text already
    // placed and every photo replaced by an empty "+" box; the post button waits until all boxes are filled.
    // ══════════════════════════════════════════════════════════════════════

    // ── v750: poster's "Template options" sheet — box shape / frame per box, text rule, turn off ──

    private interface PickCb { void pick(int idx); }

    /** Photo layers in z-order — the same ones buildTemplateJson() turns into boxes. */
    private java.util.ArrayList<StatusStickerOverlayView> templatePhotoLayers() {
        final java.util.ArrayList<StatusStickerOverlayView> out = new java.util.ArrayList<>();
        if (stickerOverlayFrame == null) return out;
        for (int i = 0; i < stickerOverlayFrame.getChildCount(); i++) {
            final View c = stickerOverlayFrame.getChildAt(i);
            if (isPhotoLayerView(c) && c.getWidth() > 0 && !((StatusStickerOverlayView) c).isRemoving())
                out.add((StatusStickerOverlayView) c);
        }
        return out;
    }

    private TemplateSpec.Slot specOfLayer(StatusStickerOverlayView sv) {
        TemplateSpec.Slot sp = layerSpec.get(sv);
        if (sp == null) { sp = new TemplateSpec.Slot(); layerSpec.put(sv, sp); }
        return sp;
    }

    private TemplateBoxStyle styleOfLayer(StatusStickerOverlayView sv) {
        TemplateBoxStyle st = layerStyle.get(sv);
        if (st == null) { st = new TemplateBoxStyle(); layerStyle.put(sv, st); }
        return st;
    }

    /** Re-draws one added photo in its (new) shape / frame — what the poster sees is what gets baked. */
    private void restyleLayer(StatusStickerOverlayView sv) {
        final Bitmap src = layerSrcBmp.get(sv);
        final View c = sv.getChildCount() > 0 ? sv.getChildAt(0) : null;
        if (src == null || !(c instanceof ImageView)) return;
        ((ImageView) c).setImageBitmap(styleOfLayer(sv).render(src));
    }

    private void showTemplateOptionsSheet() {
        final java.util.ArrayList<StatusStickerOverlayView> layers = templatePhotoLayers();
        if (layers.isEmpty()) { toast(R.string.ns_add_photo_first); return; }
        final android.util.TypedValue tv = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.colorBackground, tv, true);
        final boolean dark = androidx.core.graphics.ColorUtils.calculateLuminance(tv.data) < 0.5;
        final int textC = dark ? 0xFFFFFFFF : 0xFF111111, subC = dark ? 0xAAFFFFFF : 0x99000000;

        final BottomSheetDialog sheet = new BottomSheetDialog(this);
        final android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(16), dp(20), dp(24));
        scroll.addView(root, new ViewGroup.LayoutParams(-1, -2));

        final Runnable[] populate = new Runnable[1];
        populate[0] = () -> {
            root.removeAllViews();
            final TextView title = new TextView(this);
            title.setText("Template options");
            title.setTextSize(18f);
            title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            title.setTextColor(textC);
            root.addView(title);

            // ── box shape: "all" + one row per box
            int common = -2;
            for (StatusStickerOverlayView sv : layers) {
                final int sh = styleOfLayer(sv).shape;
                common = common == -2 ? sh : (common == sh ? sh : -1);
            }
            addOptionLabel(root, "Box shape", -1, textC);
            addChipRow(root, TemplateBoxStyle.LABELS, common, dark, idx -> {
                for (StatusStickerOverlayView sv : layers) { styleOfLayer(sv).shape = idx; restyleLayer(sv); }
                refreshMetaPills();
                populate[0].run();
            });
            for (int i = 0; i < layers.size(); i++) {
                final StatusStickerOverlayView sv = layers.get(i);
                addOptionLabel(root, "Box " + (i + 1), TemplatePreviewDrawable.slotColor(i + 1), subC);
                addChipRow(root, TemplateBoxStyle.LABELS, styleOfLayer(sv).shape, dark, idx -> {
                    styleOfLayer(sv).shape = idx; restyleLayer(sv);
                    refreshMetaPills();
                    populate[0].run();
                });
            }

            // ── frame (all boxes)
            int frame = -2;
            for (StatusStickerOverlayView sv : layers) {
                final TemplateBoxStyle st = styleOfLayer(sv);
                final int f = (st.border ? 1 : 0) + (st.shadow ? 2 : 0);
                frame = frame == -2 ? f : (frame == f ? f : -1);
            }
            addOptionLabel(root, "Frame", -1, textC);
            addChipRow(root, new String[]{"None", "Border", "Shadow", "Border + Shadow"}, frame, dark, idx -> {
                for (StatusStickerOverlayView sv : layers) {
                    final TemplateBoxStyle st = styleOfLayer(sv);
                    st.border = idx == 1 || idx == 3;
                    st.shadow = idx == 2 || idx == 3;
                    restyleLayer(sv);
                }
                refreshMetaPills();
                populate[0].run();
            });

            // ── v768: box type — Photo or Video (+ how long a video box shows)
            addOptionLabel(root, "Box type", -1, textC);
            final TextView typeHint = new TextView(this);
            typeHint.setTextSize(12f);
            typeHint.setTextColor(subC);
            typeHint.setText("Video box me viewer apna video lagayega. Tumhari photo sirf layout dikhane ke liye hai.");
            root.addView(typeHint);
            for (int i = 0; i < layers.size(); i++) {
                final StatusStickerOverlayView sv = layers.get(i);
                final TemplateSpec.Slot sp = specOfLayer(sv);
                addOptionLabel(root, "Box " + (i + 1), TemplatePreviewDrawable.slotColor(i + 1), subC);
                addChipRow(root, new String[]{"Photo", "Video"}, sp.isVideo() ? 1 : 0, dark, idx -> {
                    sp.kind = idx == 1 ? TemplateSpec.KIND_VIDEO : TemplateSpec.KIND_IMG;
                    if (sp.isVideo() && sp.durMs <= 0) sp.durMs = TemplateSpec.DEF_SLOT_MS;
                    populate[0].run();
                });
                if (sp.isVideo()) {
                    final String[] durLabels = new String[BOX_MS.length];
                    int sel = -1;
                    for (int k = 0; k < BOX_MS.length; k++) { durLabels[k] = (BOX_MS[k] / 1000) + "s"; if (BOX_MS[k] == sp.durMs) sel = k; }
                    addChipRow(root, durLabels, sel, dark, idx -> { sp.durMs = BOX_MS[idx]; populate[0].run(); });
                }
            }

            // ── v765: category tag (drives the Categories row on the Templates screen)
            addOptionLabel(root, getString(R.string.tpl_opt_category), -1, textC);
            final String[] catLabels = {getString(R.string.tpl_opt_category_none), getString(R.string.tpl_cat_love), getString(R.string.tpl_cat_travel),
                    getString(R.string.tpl_cat_birthday), getString(R.string.tpl_cat_festival), getString(R.string.tpl_cat_aesthetic)};
            addChipRow(root, catLabels, templateCategory + 1, dark, idx -> {
                templateCategory = idx - 1;
                populate[0].run();
            });

            // ── text rule (only when this status has a text layer)
            addOptionLabel(root, "Text", -1, textC);
            if (editorTextOverlay != null && !editorTextOverlay.getText().toString().trim().isEmpty()) {
                addChipRow(root, new String[]{"Editable", "Locked", "Placeholder"}, templateTextMode, dark, idx -> {
                    templateTextMode = idx;
                    populate[0].run();
                });
                final TextView hint = new TextView(this);
                hint.setTextSize(12f);
                hint.setTextColor(subC);
                hint.setPadding(0, dp(6), 0, 0);
                hint.setText(templateTextMode == 1 ? "Text fixed rahega — viewer na badal sakta hai, na hata sakta hai."
                        : templateTextMode == 2 ? "Viewer ko ye text apne text se badalna hoga (jaise \"Yahan naam likho\")."
                        : "Viewer text badal sakta hai.");
                root.addView(hint);
            } else {
                final TextView none = new TextView(this);
                none.setTextSize(13f);
                none.setTextColor(subC);
                none.setText("Text add karo, phir yahan lock ya placeholder choose kar sakte ho.");
                root.addView(none);
            }

            final LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            btns.setGravity(android.view.Gravity.CENTER);
            btns.setPadding(0, dp(20), 0, 0);
            final TextView off = new TextView(this), done = new TextView(this);
            for (TextView t : new TextView[]{off, done}) {
                t.setTextSize(15f);
                t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                t.setGravity(android.view.Gravity.CENTER);
                t.setPadding(dp(22), dp(12), dp(22), dp(12));
                final GradientDrawable g = new GradientDrawable();
                g.setCornerRadius(dp(26));
                g.setColor(t == done ? 0xFF6A3DE8 : (dark ? 0x22FFFFFF : 0x14000000));
                t.setBackground(g);
                t.setTextColor(t == done ? 0xFFFFFFFF : textC);
                final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.setMargins(dp(6), 0, dp(6), 0);
                btns.addView(t, lp);
            }
            off.setText("Template off");
            done.setText("Done");
            off.setOnClickListener(v -> { makeTemplate = false; refreshMetaPills(); sheet.dismiss(); });
            done.setOnClickListener(v -> sheet.dismiss());
            root.addView(btns);
        };
        populate[0].run();
        sheet.setContentView(scroll);
        sheet.setOnDismissListener(d -> refreshMetaPills());
        sheet.show();
    }

    private void addOptionLabel(LinearLayout parent, String text, int dotColor, int color) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(16), 0, dp(6));
        if (dotColor != -1) {
            final View dot = new View(this);
            final GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(dotColor);
            dot.setBackground(g);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(10), dp(10));
            lp.setMarginEnd(dp(8));
            row.addView(dot, lp);
        }
        final TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14f);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setTextColor(color);
        row.addView(t);
        parent.addView(row);
    }

    private void addChipRow(LinearLayout parent, String[] labels, int selected, boolean dark, PickCb cb) {
        final android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            final TextView chip = new TextView(this);
            chip.setText(labels[i]);
            chip.setTextSize(14f);
            chip.setPadding(dp(16), dp(9), dp(16), dp(9));
            final GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(20));
            final boolean on = i == selected;
            g.setColor(on ? 0xFF6A3DE8 : (dark ? 0x22FFFFFF : 0x14000000));
            chip.setBackground(g);
            chip.setTextColor(on ? 0xFFFFFFFF : (dark ? 0xFFFFFFFF : 0xFF111111));
            chip.setContentDescription(labels[i]);
            chip.setOnClickListener(v -> cb.pick(idx));
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMarginEnd(dp(8));
            row.addView(chip, lp);
        }
        hs.addView(row);
        parent.addView(hs, new LinearLayout.LayoutParams(-1, -2));
    }

    /** Slot geometry (fractions of the story canvas) of the base photo + every photo layer, in z-order. */
    private String buildTemplateJson() {
        try {
            if (stickerOverlayFrame == null || photoLayers.isEmpty()) return null;
            final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
            if (fw <= 0 || fh <= 0) return null;
            final org.json.JSONArray slots = new org.json.JSONArray();
            final org.json.JSONObject baseObj = new org.json.JSONObject().put("base", true);
            try { // v742: remember how the poster's base photo sat (aspect + fit/blur rect) so "fit" doesn't turn into full-cover
                final android.graphics.drawable.Drawable dr = binding.ivPreview.getDrawable();
                final int dw = dr != null ? dr.getIntrinsicWidth() : 0, dh = dr != null ? dr.getIntrinsicHeight() : 0;
                if (editorPhotoMode && dw > 0 && dh > 0) {
                    baseObj.put("ar", (double) dw / dh);
                    final float s0 = Math.min(fw / (float) dw, fh / (float) dh);
                    final float pw = dw * s0 * editorMediaScale, ph = dh * s0 * editorMediaScale;
                    final float tx = binding.ivPreview.getTranslationX(), ty = binding.ivPreview.getTranslationY();
                    final boolean covers = Math.abs(editorMediaRotation) < 0.5f
                            && pw / 2f - Math.abs(tx) >= fw / 2f - 2f && ph / 2f - Math.abs(ty) >= fh / 2f - 2f;
                    if (!covers) {
                        baseObj.put("fit", true);
                        baseObj.put("cx", 0.5 + tx / fw);
                        baseObj.put("cy", 0.5 + ty / fh);
                        baseObj.put("w", pw / fw);
                        baseObj.put("h", ph / fh);
                        baseObj.put("rot", editorMediaRotation);
                    }
                }
            } catch (Exception ignored) { /* no fit info → plain full-cover base (old behaviour) */ }
            slots.put(baseObj);
            for (int i = 0; i < stickerOverlayFrame.getChildCount() && slots.length() <= MAX_PHOTO_LAYERS; i++) {
                final View c = stickerOverlayFrame.getChildAt(i);
                if (!isPhotoLayerView(c) || c.getWidth() <= 0) continue;
                final StatusStickerOverlayView sv = (StatusStickerOverlayView) c;
                final float[] st = sv.captureState();
                final org.json.JSONObject o = new org.json.JSONObject();
                o.put("cx", (st[0] + sv.getWidth() / 2f) / fw);
                o.put("cy", (st[1] + sv.getHeight() / 2f) / fh);
                o.put("w", sv.getWidth() * st[2] / fw);
                o.put("h", sv.getHeight() * st[2] / fh);
                o.put("rot", st[3]);
                final TemplateBoxStyle bs = layerStyle.get(sv);   // v750: shape + frame of this box
                if (bs != null) bs.putJson(o);
                final TemplateSpec.Slot sp = layerSpec.get(sv);   // v768: video box + duration
                if (sp != null) sp.putJson(o);
                slots.put(o);
            }
            if (slots.length() < 2 || slots.length() > MAX_TEMPLATE_PHOTOS) return null;
            final org.json.JSONObject tpl = new org.json.JSONObject().put("v", 1).put("slots", slots);
            if (templateCategory >= 0 && templateCategory < TemplateCategory.KEYS.length) tpl.put("cat", TemplateCategory.KEYS[templateCategory]);
            final TemplateSpec meta = new TemplateSpec();   // v768: whole-template length = longest video box
            for (int si = 0; si < slots.length(); si++) {
                final org.json.JSONObject so = slots.getJSONObject(si);
                if ("video".equals(so.optString("k"))) meta.totalMs = Math.max(meta.totalMs, so.optInt("d", TemplateSpec.DEF_SLOT_MS));
            }
            meta.putMeta(tpl);
            if (templateTextMode != 0 && editorTextOverlay != null && editorTextSticker != null   // v750: text rule only when there is text
                    && !editorTextOverlay.getText().toString().trim().isEmpty()) tpl.put("tm", templateTextMode);
            final String out = tpl.toString();
            return out.length() <= com.callx.app.utils.StatusTemplateUses.MAX_JSON ? out : null; // rules cap templateJson
        } catch (Exception e) {
            return null;
        }
    }

    /** Plain dark-gradient 9:16 base so the normal photo editor (Edit step) can open before any photo exists. */
    private Uri makeTemplatePlaceholder() {
        try {
            // perf: the 540x960 gradient never changes → render + JPEG-encode it once and reuse the file on every later Use
            final java.io.File f = new java.io.File(getCacheDir(), "template_base.jpg");
            if (f.isFile() && f.length() > 0) return Uri.fromFile(f);
            final Bitmap b = Bitmap.createBitmap(540, 960, Bitmap.Config.ARGB_8888);
            final Canvas cv = new Canvas(b);
            final android.graphics.Paint p = new android.graphics.Paint();
            p.setShader(new android.graphics.LinearGradient(0, 0, 0, 960, 0xFF2B1B3D, 0xFF0F0A18, android.graphics.Shader.TileMode.CLAMP));
            cv.drawRect(0, 0, 540, 960, p);
            final java.io.File tmp = new java.io.File(getCacheDir(), "template_base.tmp");
            try (java.io.FileOutputStream os = new java.io.FileOutputStream(tmp)) { b.compress(Bitmap.CompressFormat.JPEG, 85, os); }
            b.recycle();
            if (!tmp.renameTo(f)) return Uri.fromFile(tmp);   // rename failed → still usable, just not shared
            return Uri.fromFile(f);
        } catch (Exception e) {
            return null;
        }
    }

    private void applyTemplateIfAny() {
        final String tj = getIntent().getStringExtra(EXTRA_TEMPLATE_JSON);
        if (tj == null || tj.isEmpty() || stickerOverlayFrame == null || isFinishing() || isDestroyed()) return;
        final Uri ph = makeTemplatePlaceholder();
        if (ph == null) { toast(R.string.ns_tpl_open_failed); return; }
        templateMode = true;
        pickedImage = ph; pickedVideo = null;
        showImagePreview(ph);              // opens the Edit step (step 2) straight away
        templateTries = 0;
        stickerOverlayFrame.postDelayed(this::buildTemplateWhenReady, 150);
    }

    /** v774: adds the boxes of ONE scene (same rules as the old single loop); scenes after the first start INVISIBLE. */
    private void addTemplateSceneSlots(final org.json.JSONArray slots, final java.util.List<TemplateSpec.Slot> specs, final int scene) throws org.json.JSONException {
        for (int i = 0; i < slots.length() && i <= MAX_PHOTO_LAYERS; i++) {
            final org.json.JSONObject o = slots.getJSONObject(i);
            final int before = templateSlots.size();
            if (o.optBoolean("base", false)) {
                if (o.optBoolean("fit", false) && o.has("w") && o.has("h")) // v742: poster's base was fit + blurred
                    addTemplateSlot((float) o.optDouble("cx", 0.5), (float) o.optDouble("cy", 0.5),
                            (float) o.optDouble("w", 1), (float) o.optDouble("h", 1), (float) o.optDouble("rot", 0), true, true);
                else addTemplateSlot(0.5f, 0.5f, 1f, 1f, 0f, true, false);
            } else {
                addTemplateSlot((float) o.optDouble("cx", 0.5), (float) o.optDouble("cy", 0.5),
                        (float) o.optDouble("w", 0.5), (float) o.optDouble("h", 0.3), (float) o.optDouble("rot", 0), false, false,
                        TemplateBoxStyle.fromJson(o));
                if (i < specs.size() && !templateSlots.isEmpty()) {   // v768 video box, v772 every box (filter / animation / duration)
                    final StatusStickerOverlayView vs = templateSlots.get(templateSlots.size() - 1);
                    slotSpec.put(vs, specs.get(i));
                }
                if (i < specs.size() && specs.get(i).isVideo() && !templateSlots.isEmpty()) {
                    final StatusStickerOverlayView vs = templateSlots.get(templateSlots.size() - 1);
                    final View vc = vs.getChildCount() > 0 ? vs.getChildAt(0) : null;
                    if (vc instanceof ImageView) {
                        ((ImageView) vc).setImageResource(com.callx.app.core.R.drawable.ic_video);
                        vc.setContentDescription("Tap to add video");
                    }
                }
            }
            if (templateSlots.size() > before) sceneOf.put(templateSlots.get(templateSlots.size() - 1), scene);
        }
    }

    /** v774: only {@code scene}'s boxes are shown / touchable / drawn; the others stay laid out (INVISIBLE) so they still get positioned. */
    private void applySceneVisibility(int scene) {
        for (StatusStickerOverlayView sv : templateSlots) {
            if (sv.getParent() != stickerOverlayFrame) continue;
            final Integer sc = sceneOf.get(sv);
            sv.setVisibility(sc == null || sc == scene ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private void switchScene(int scene) {
        if (scene < 0 || scene >= sceneCount || scene == curScene) return;
        curScene = scene;
        hideStickerSizeBar();
        applySceneVisibility(scene);
        refreshMediaLayerStrip();
        toast(getString(R.string.ns_toast_scene, (scene + 1), sceneCount));
    }

    /** First scene (other than {@code except}) that still has an empty box, or -1. */
    private int nextOpenScene(int except) {
        for (int k = 1; k <= sceneCount; k++) {
            final int sc = (except + k) % sceneCount;
            if (sc == except) continue;
            for (StatusStickerOverlayView sv : templateSlots) {
                final Integer o = sceneOf.get(sv);
                if (o != null && o == sc && sv.getParent() == stickerOverlayFrame && !filledSlots.contains(sv)) return sc;
            }
        }
        return -1;
    }

    private boolean sceneHasOpenBox(int scene) {
        for (StatusStickerOverlayView sv : templateSlots) {
            final Integer o = sceneOf.get(sv);
            if (o != null && o == scene && sv.getParent() == stickerOverlayFrame && !filledSlots.contains(sv)) return true;
        }
        return false;
    }

    /** v774: the media strip becomes the SCENE strip (thumbnail + length per scene) for a multi-scene template. */
    private void buildSceneStrip(LinearLayout strip) {
        final TemplateSpec ts = TemplateSpec.parse(getIntent().getStringExtra(EXTRA_TEMPLATE_JSON));
        for (int sc = 0; sc < sceneCount; sc++) {
            final int scene = sc;
            StatusStickerOverlayView base = null;
            for (StatusStickerOverlayView sv : templateSlots) {
                final Integer o = sceneOf.get(sv);
                if (o != null && o == sc && fitSlotOrBase(sv)) { base = sv; break; }
            }
            final FrameLayout box = new FrameLayout(this);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(60), dp(60));
            lp.setMarginEnd(dp(10));
            box.setLayoutParams(lp);
            box.setBackgroundResource(sc == curScene ? R.drawable.bg_layer_thumb_selected : R.drawable.bg_layer_thumb);
            box.setPadding(dp(3), dp(3), dp(3), dp(3));
            box.setContentDescription("Scene " + (sc + 1));
            final ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View view, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(14));
                }
            });
            iv.setClipToOutline(true);
            box.addView(iv, new FrameLayout.LayoutParams(-1, -1));
            final Uri src = base != null ? photoLayers.get(base) : null;
            if (src != null && base != null && filledSlots.contains(base)) {
                Glide.with(this).load(src).centerCrop().override(dp(120), dp(120)).dontAnimate().into(iv);
            } else {
                iv.setBackgroundColor(0x33FFFFFF);
            }
            final TextView len = new TextView(this);
            final int ms = sc < ts.scenes.size() ? ts.scenes.get(sc).effectiveMs() : TemplateSpec.DEF_SCENE_MS;
            len.setText(String.format(java.util.Locale.US, "%.1fs", ms / 1000f));
            len.setTextColor(0xFFFFFFFF);
            len.setTextSize(10f);
            len.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            len.setPadding(dp(5), dp(1), dp(5), dp(1));
            final android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
            pill.setColor(0x99000000);
            pill.setCornerRadius(dp(8));
            len.setBackground(pill);
            final FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM | android.view.Gravity.END);
            llp.setMargins(0, 0, dp(3), dp(3));
            box.addView(len, llp);
            if (sceneHasOpenBox(sc)) {   // small "+" marks a scene that still needs photos
                final TextView plus = new TextView(this);
                plus.setText("+");
                plus.setTextColor(0xFFFFFFFF);
                plus.setTextSize(14f);
                plus.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                plus.setGravity(android.view.Gravity.CENTER);
                final android.graphics.drawable.GradientDrawable dot = new android.graphics.drawable.GradientDrawable();
                dot.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                dot.setColor(0xFF6A3DE8);
                plus.setBackground(dot);
                box.addView(plus, new FrameLayout.LayoutParams(dp(18), dp(18), android.view.Gravity.TOP | android.view.Gravity.START));
            }
            box.setOnClickListener(v -> switchScene(scene));
            strip.addView(box);
        }
        capLayerStripWidth();
    }

    private boolean fitSlotOrBase(StatusStickerOverlayView sv) {
        return sv.isLocked() || fitSlots.contains(sv);   // the full-canvas base box is the locked one
    }

    private void buildTemplateWhenReady() {
        if (isFinishing() || isDestroyed() || stickerOverlayFrame == null) return;
        if (stickerOverlayFrame.getWidth() <= 0 || stickerOverlayFrame.getHeight() <= 0) {
            if (++templateTries < 40) stickerOverlayFrame.postDelayed(this::buildTemplateWhenReady, 100);
            return;
        }
        try {
            final org.json.JSONObject tplObj = new org.json.JSONObject(getIntent().getStringExtra(EXTRA_TEMPLATE_JSON));
            final org.json.JSONArray slots = tplObj.getJSONArray("slots");
            tplTextMode = tplObj.optInt("tm", 0);   // v750: 0 editable, 1 locked, 2 placeholder
            final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
            final TemplateSpec tplSpec = TemplateSpec.parse(tplObj.toString());   // v768: per-box kind / duration
            // 1) photo boxes first (so music / text land on top of them). v774: one pass per scene (a plain template = one scene)
            sceneOf.clear();
            curScene = 0;
            sceneCount = tplSpec.isMultiScene() ? tplSpec.scenes.size() : 1;
            for (int sc = 0; sc < sceneCount; sc++) {
                final org.json.JSONArray sceneSlots = sc == 0 ? slots : tplSpec.scenes.get(sc).rawSlots;
                final java.util.List<TemplateSpec.Slot> sceneSpecs = sc == 0 ? tplSpec.slots : tplSpec.scenes.get(sc).slots;
                if (sceneSlots == null) continue;
                addTemplateSceneSlots(sceneSlots, sceneSpecs, sc);
            }
            if (sceneCount > 1) { applySceneVisibility(0); refreshMediaLayerStrip(); }
            // 2) the poster's music + text (+ other plain stickers), exactly where they were
            final String sj = TemplatePayloadStore.get(getIntent(), EXTRA_TEMPLATE_STICKERS_JSON);
            if (sj != null && !sj.isEmpty()) {
                final org.json.JSONArray arr = new org.json.JSONArray(sj);
                for (int i = 0; i < arr.length(); i++) {
                    final org.json.JSONObject o = arr.getJSONObject(i);
                    final String type = o.optString("type", "");
                    if ("addyours".equals(type)) continue;
                    // v763: a poster that was itself made from a template carries its own "Template by" credit — don't
                    // restore it; addTemplateCreditSticker() adds exactly one fresh credit for this use (no stacking).
                    if ("mention".equals(type) && o.optString("prefix", "").startsWith("Template by")) continue;
                    if (com.callx.app.utils.StatusTextOverlayRenderer.isOverlayText(o)) { restoreTemplateText(o); continue; }
                    o.remove("locked");
                    final double cxr = o.optDouble("cxRatio", -1), cyr = o.optDouble("cyRatio", -1);
                    final boolean anchored = cxr >= 0 && cyr >= 0;
                    if (anchored) { o.remove("posXRatio"); o.remove("posYRatio"); } // centre anchor replaces the top-left restore
                    final String j = o.toString();
                    addedStickerJsons.add(j);
                    lastAddedSticker = null;
                    addStickerOverlay(j);
                    if (anchored && lastAddedSticker != null) anchorTemplateSticker(lastAddedSticker, (float) cxr, (float) cyr);
                }
            }
            addTemplateCreditSticker(); // v749: "Template by @owner" — tappable, movable, removable
            // v739: open the gallery right away (pick all photos at once); cancelling leaves the pulsing "+" boxes
            stickerOverlayFrame.postDelayed(() -> {
                if (templatePickerAutoOpened || isFinishing() || isDestroyed()) return;
                for (StatusStickerOverlayView sv : templateSlots) {
                    if (sv.getParent() == stickerOverlayFrame && !filledSlots.contains(sv)) {
                        templatePickerAutoOpened = true;
                        toast(createTemplateMode ? getString(R.string.ct_create_pick_photos) : "Apni photos chuno — pehli photo pehle box me jayegi");
                        openTemplateSlotPicker(sv);
                        break;
                    }
                }
            }, 700);
        } catch (Exception e) {
            toast(R.string.ns_tpl_load_failed);
        }
    }

    /**
     * v749: auto credit — a "Template by @owner" mention sticker (tap → owner's profile; the owner gets the usual mention
     * ping). Added once the owner's username is known; skipped for the owner's own use. Movable / removable like any sticker.
     */
    private void addTemplateCreditSticker() {
        final String fromUid = getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_UID);
        final String me = com.callx.app.utils.FirebaseUtils.getCurrentUid();
        if (fromUid == null || fromUid.isEmpty() || fromUid.equals(me)) return;
        com.callx.app.utils.FirebaseUtils.getUserRef(fromUid).child("username")
                .addListenerForSingleValueEvent(new com.google.firebase.database.ValueEventListener() {
            @Override public void onDataChange(@androidx.annotation.NonNull com.google.firebase.database.DataSnapshot snap) {
                if (isFinishing() || isDestroyed() || stickerOverlayFrame == null) return;
                final String u = snap.getValue(String.class);
                if (u == null) return;
                final String name = u.trim();
                if (!name.matches("[\\p{L}\\p{N}._-]{1,40}")) return;   // JSON-safe handle only
                for (String ex : addedStickerJsons) if (ex.contains("\"username\":\"" + name + "\"")) return; // already tagged
                final String j = "{\"type\":\"mention\",\"username\":\"" + name + "\",\"prefix\":\"Template by\"}";
                addedStickerJsons.add(j);
                lastAddedSticker = null;
                addStickerOverlay(j);
                if (lastAddedSticker != null) anchorTemplateSticker(lastAddedSticker, 0.5f, 0.86f);
            }
            @Override public void onCancelled(@androidx.annotation.NonNull com.google.firebase.database.DatabaseError e) { }
        });
    }

    /** Re-creates the poster's text layer (style + spot) from its "overlaytext" JSON entry. */
    private void restoreTemplateText(org.json.JSONObject o) {
        final int color = o.optInt("color", 0xFFFFFFFF);
        int ci = 0;
        for (int i = 0; i < DRAW_COLORS.length; i++) if (DRAW_COLORS[i] == color) { ci = i; break; }
        editorTextColorIdx = ci;
        editorTextBgMode   = o.optInt("bgMode", 0);
        editorTextSizeSp   = o.optInt("sizeSp", 30);
        editorTextFontIdx  = o.optInt("font", 1);
        editorTextAlignIdx = o.optInt("align", 0);
        setEditorTextOverlay(o.optString("text", ""));
        final StatusStickerOverlayView ts = editorTextSticker;
        if (ts == null) return;
        templateTextRestored = true;
        if (tplTextMode == 0) tplRestoredText = o.optString("text", "");   // v763
        final float textAlpha = tplTextMode == 2 ? 0.55f : 1f;   // v750: placeholder text looks "empty" until replaced
        if (tplTextMode == 1) {          // locked by the poster: no move / edit / delete
            ts.setLocked(true);
            ts.setOnStickerTappedListener(sv -> toast(R.string.ns_tpl_text_locked));
        } else if (tplTextMode == 2) {   // placeholder: the viewer has to write his own
            tplTextPending = true;
            tplPlaceholderText = o.optString("text", "");
            refreshTemplateGate();
        }
        final float cx = (float) o.optDouble("cx", 0.5), cy = (float) o.optDouble("cy", 0.5);
        final float sc = (float) o.optDouble("scale", 1.0), rot = (float) o.optDouble("rot", 0.0);
        ts.setAlpha(0f);
        placeWhenLaidOut(ts, () -> {
            ts.applyScale(sc);
            ts.applyRotation(rot);
            anchorTemplateSticker(ts, cx, cy);   // v746: stays at the poster's spot until the viewer moves it
            ts.setAlpha(tplTextPending ? textAlpha : 1f);
        });
        ts.postDelayed(() -> ts.setAlpha(tplTextPending ? textAlpha : 1f), 2000);
    }

    /**
     * v746: pins a restored template sticker (poster's text / music) to the poster's centre ratio. Re-applied whenever the
     * sticker or the canvas re-lays out (card height after the song loads, text edit, canvas resize), so it never drifts.
     * A user gesture on it (see wireStickerEngine) removes the anchor — after that the viewer's position wins.
     */
    private void anchorTemplateSticker(final StatusStickerOverlayView sv, final float cx, final float cy) {
        if (sv == null || stickerOverlayFrame == null) return;
        templateAnchors.put(sv, new float[]{cx, cy});
        sv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> reapplyTemplateAnchor(sv));
        if (!templateAnchorFrameListener) {
            templateAnchorFrameListener = true;
            stickerOverlayFrame.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (templateAnchors.isEmpty()) return;
                for (StatusStickerOverlayView k : new java.util.ArrayList<>(templateAnchors.keySet())) reapplyTemplateAnchor(k);
            });
        }
        reapplyTemplateAnchor(sv);
    }

    private void reapplyTemplateAnchor(StatusStickerOverlayView sv) {
        final float[] a = templateAnchors.get(sv);
        if (a == null || stickerOverlayFrame == null) return;
        if (sv.getParent() != stickerOverlayFrame) { templateAnchors.remove(sv); return; }
        final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
        if (fw <= 0 || fh <= 0 || sv.getWidth() <= 0 || sv.getHeight() <= 0) return;
        // setX/setY are translations → no new layout pass → no listener loop
        sv.setX(a[0] * fw - sv.getWidth() / 2f);
        sv.setY(a[1] * fh - sv.getHeight() / 2f);
    }

    private void placeWhenLaidOut(final View v, final Runnable r) {
        final int[] tries = {0};
        v.post(new Runnable() {
            @Override public void run() {
                if (v.getParent() != stickerOverlayFrame || isFinishing() || isDestroyed()) return;
                if (v.getWidth() > 0 && v.getHeight() > 0 && stickerOverlayFrame.getWidth() > 0) r.run();
                else if (++tries[0] < 30) v.postDelayed(this, 50);
            }
        });
    }

    /** One empty "+" photo box (a photo-layer sticker, so it bakes into the story image like any added photo). */
    private void addTemplateSlot(final float cx, final float cy, final float wR, final float hR,
                                 final float rot, final boolean base) {
        addTemplateSlot(cx, cy, wR, hR, rot, base, false);
    }

    private void addTemplateSlot(final float cx, final float cy, final float wR, final float hR,
                                 final float rot, final boolean base, final boolean fit) {
        addTemplateSlot(cx, cy, wR, hR, rot, base, fit, null);
    }

    private void addTemplateSlot(final float cx, final float cy, final float wR, final float hR,
                                 final float rot, final boolean base, final boolean fit,
                                 @androidx.annotation.Nullable final TemplateBoxStyle boxStyle) {
        final TemplateBoxStyle style = base || boxStyle == null ? new TemplateBoxStyle() : boxStyle; // v750
        final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
        final int w = Math.max(dp(48), Math.round(wR * fw)), h = Math.max(dp(48), Math.round(hR * fh));
        final ImageView iv = new ImageView(this);
        // v747: each box has its own colour — dotted outline, "+" and a light tint all match, so boxes are easy to tell apart
        final int slotColor = TemplatePreviewDrawable.slotColor(templateSlots.size());
        if (base && !fit) {   // full-canvas base: plain tint, no outline
            final android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor((slotColor & 0x00FFFFFF) | 0x38000000);
            bg.setCornerRadius(0f);
            iv.setBackground(bg);
        } else {
            iv.setBackground(style.placeholder(slotColor, getResources().getDisplayMetrics().density)); // v750: box shape
        }
        iv.setImageResource(R.drawable.ic_layer_plus);
        if (!base || fit) iv.setColorFilter(slotColor, android.graphics.PorterDuff.Mode.SRC_IN); // cleared when a photo is placed
        iv.setScaleType(ImageView.ScaleType.CENTER);
        iv.setContentDescription("Tap to add photo");
        final StatusStickerOverlayView sv = StatusStickerOverlayView.wrapContent(this, iv, TYPE_PHOTO_LAYER);
        iv.setLayoutParams(new LinearLayout.LayoutParams(w, h));
        stickerOverlayFrame.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP | android.view.Gravity.START));
        wireStickerEngine(sv);
        photoLayers.put(sv, pickedImage);          // thumbnail source until a photo is chosen
        templateSlots.add(sv);
        slotStyle.put(sv, style);
        slotRegion.put(sv, new float[]{w, h});
        slotCenter.put(sv, new float[]{cx, cy});
        if (fit) fitSlots.add(sv);
        if (base) sv.setLocked(true);              // full-canvas box stays put
        sv.setOnStickerTappedListener(st -> {
            if (isVideoSlot(st)) { if (filledSlots.contains(st)) showVideoTrimDialog(st); else openTemplateSlotPicker(st); return; } // v768
            if (!filledSlots.contains(st) || fitSlots.contains(st)) openTemplateSlotPicker(st); // fit box: whole photo shows, nothing to pan
            else if (st.isLocked() || touchPrevSelected == st) showSlotAdjustDialog(st); // v739: pan / zoom the photo inside its box
            else showStickerSizeBar(st);
        });
        sv.setAlpha(0f); // v739: invisible until it sits in its real spot (no first-frame jump on slow devices)
        placeWhenLaidOut(sv, () -> {
            sv.setX(cx * stickerOverlayFrame.getWidth() - sv.getWidth() / 2f);
            sv.setY(cy * stickerOverlayFrame.getHeight() - sv.getHeight() / 2f);
            sv.applyRotation(rot);
            sv.setAlpha(1f);
        });
        sv.postDelayed(() -> sv.setAlpha(1f), 2000); // safety: never stay hidden
        startSlotPulse(sv);
        refreshMediaLayerStrip();
    }

    private void openTemplateSlotPicker(StatusStickerOverlayView slot) {
        if (slotPicker == null) return;
        pendingSlot = slot;
        if (isVideoSlot(slot) && slotVideoPicker != null) { slotVideoPicker.launch("video/*"); return; } // v768
        slotPicker.launch("image/*");
    }

    /** Centre-crops the chosen photo to the box's shape and drops it in. */
    private void fillTemplateSlot(final StatusStickerOverlayView slot, final Uri uri) {
        Glide.with(this).asBitmap().load(uri)
                .downsample(com.bumptech.glide.load.resource.bitmap.DownsampleStrategy.AT_MOST)
                .override(1600, 1600)
                .disallowHardwareConfig()   // renderStoryCanvas() draws into a software Canvas
                .into(new com.bumptech.glide.request.target.CustomTarget<Bitmap>() {
                    @Override public void onResourceReady(@NonNull Bitmap bmp,
                            @androidx.annotation.Nullable com.bumptech.glide.request.transition.Transition<? super Bitmap> t) {
                        if (isFinishing() || isDestroyed() || slot.getParent() != stickerOverlayFrame) return;
                        final android.view.View c = slot.getChildCount() > 0 ? slot.getChildAt(0) : null;
                        if (!(c instanceof ImageView) || slot.getWidth() <= 0 || slot.getHeight() <= 0) return;
                        final ImageView iv = (ImageView) c;
                        iv.setBackground(null);
                        iv.setScaleType(ImageView.ScaleType.FIT_XY);
                        iv.clearColorFilter();   // v747: drop the "+" tint, the photo must show its own colours
                        stopSlotPulse(slot);
                        if (fitSlots.contains(slot)) {
                            applyFitSlot(slot, iv, bmp, uri);
                        } else {
                            slotSrc.put(slot, bmp);
                            slotXform.put(slot, new float[]{1f, 0.5f, 0.5f});
                            slotAuto.add(slot);              // v751: crop is still automatic
                            renderTemplateSlot(slot);
                            focusSlotOnFaces(slot, bmp);     // v751: then nudge the crop so faces are not cut
                        }
                        if (templateTextRestored && !templateTextHintShown) { // v745: text is the viewer's to change
                            templateTextHintShown = true;
                            toast(R.string.ns_toast_text_badalna_hai_text_par);
                        }
                        filledSlots.add(slot);
                        photoLayers.put(slot, uri);
                        refreshMediaLayerStrip();
                        if (sceneCount > 1 && slot.getVisibility() == View.VISIBLE && !sceneHasOpenBox(curScene)) {   // v774: scene done → next scene with empty boxes
                            final int nxt = nextOpenScene(curScene);
                            if (nxt >= 0) slot.postDelayed(() -> { if (!isFinishing() && !isDestroyed()) switchScene(nxt); }, 450);
                        }
                    }
                    @Override public void onLoadCleared(@androidx.annotation.Nullable android.graphics.drawable.Drawable p) { }
                    @Override public void onLoadFailed(@androidx.annotation.Nullable android.graphics.drawable.Drawable e) {
                        toast(R.string.ns_photo_load_failed);
                    }
                });
    }


    /**
     * v742: base photo that the poster saved in fit/blur mode. The viewer's whole photo is contained (never cropped) inside
     * the poster's base rectangle, re-centred on it, and the blurred backdrop is rebuilt from the viewer's photo.
     */
    private void applyFitSlot(final StatusStickerOverlayView slot, final ImageView iv, final Bitmap bmp, final Uri uri) {
        final float[] reg = slotRegion.get(slot), ctr = slotCenter.get(slot);
        if (reg == null || ctr == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return;
        final float pa = bmp.getWidth() / (float) bmp.getHeight(), ra = reg[0] / reg[1];
        final int nw, nh;
        if (pa > ra) { nw = Math.round(reg[0]); nh = Math.max(1, Math.round(reg[0] / pa)); }
        else         { nh = Math.round(reg[1]); nw = Math.max(1, Math.round(reg[1] * pa)); }
        iv.setImageBitmap(bmp);
        iv.setLayoutParams(new LinearLayout.LayoutParams(nw, nh));
        slot.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int oldL, int oldT, int oldR, int oldB) {
                if ((r - l) != nw || (b - t) != nh || stickerOverlayFrame == null) return; // wait for the resized layout
                v.removeOnLayoutChangeListener(this);
                v.setX(ctr[0] * stickerOverlayFrame.getWidth() - (r - l) / 2f);
                v.setY(ctr[1] * stickerOverlayFrame.getHeight() - (b - t) / 2f);
            }
        });
        slot.requestLayout();
        if (editorBlurBackground != null) {
            Glide.with(this).load(uri)
                    .apply(new RequestOptions().transform(new CenterCrop(), new StatusBlurTransformation(12)))
                    .into(editorBlurBackground);
        }
        binding.ivPreview.setVisibility(View.INVISIBLE); // placeholder gradient must not hide the blur behind the fit box
    }

    /** {left, top, width, height} of the part of {@code src} that shows in a box of aspect {@code aspect}. */
    private static float[] slotWindow(Bitmap src, float aspect, float[] xf) {
        final float bw = src.getWidth(), bh = src.getHeight();
        float cw = bw, ch = bh;
        if (bw / bh > aspect) cw = bh * aspect; else ch = bw / aspect;
        final float z = Math.max(1f, Math.min(5f, xf[0]));
        cw /= z; ch /= z;
        final float left = Math.max(0f, Math.min(bw - cw, xf[1] * bw - cw / 2f));
        final float top  = Math.max(0f, Math.min(bh - ch, xf[2] * bh - ch / 2f));
        xf[0] = z; xf[1] = (left + cw / 2f) / bw; xf[2] = (top + ch / 2f) / bh; // keep the model inside the photo
        return new float[]{left, top, cw, ch};
    }

    /** Draws the slot's photo from its source bitmap + zoom/pan model. */
    /** The photo window the box currently shows (cropped to the box aspect, no shape / filter yet), or null when not ready. */
    @Nullable
    private Bitmap templateSlotWindow(StatusStickerOverlayView slot) {
        final Bitmap src = slotSrc.get(slot);
        final float[] xf = slotXform.get(slot);
        if (src == null || xf == null || slot.getWidth() <= 0 || slot.getHeight() <= 0) return null;
        final float[] w = slotWindow(src, slot.getWidth() / (float) slot.getHeight(), xf);
        final int x = Math.max(0, Math.min(src.getWidth() - 1, Math.round(w[0])));
        final int y = Math.max(0, Math.min(src.getHeight() - 1, Math.round(w[1])));
        final int cw = Math.max(1, Math.min(src.getWidth() - x, Math.round(w[2])));
        final int ch = Math.max(1, Math.min(src.getHeight() - y, Math.round(w[3])));
        return Bitmap.createBitmap(src, x, y, cw, ch);
    }

    private void renderTemplateSlot(StatusStickerOverlayView slot) {
        if (fitSlots.contains(slot)) return; // v742: fit box shows the whole photo (set in applyFitSlot)
        final View c = slot.getChildCount() > 0 ? slot.getChildAt(0) : null;
        if (!(c instanceof ImageView)) return;
        final Bitmap cropped = templateSlotWindow(slot);
        if (cropped == null) return;
        final TemplateSpec.Slot sp = slotSpec.get(slot);   // v772: the editor's colour filter for this box
        final Bitmap shown = TemplateEffects.applyFilter(cropped, sp != null ? sp.filter : null);
        final TemplateBoxStyle bs = slotStyle.get(slot);   // v750: square / rounded / circle / heart / arch + frame
        ((ImageView) c).setImageBitmap(slot.isLocked() ? shown : (bs != null ? bs : new TemplateBoxStyle()).render(shown));
    }

    // ── v751: smart photo fit + auto-fill ────────────────────────────────────

    /**
     * Face-aware crop: detects faces off the main thread and, if any, moves the crop window so they stay inside the box.
     * Does nothing when there is no face, or when the viewer already changed the photo / adjusted the crop meanwhile.
     */
    private void focusSlotOnFaces(final StatusStickerOverlayView slot, final Bitmap bmp) {
        try {
            if (tplExec == null) tplExec = java.util.concurrent.Executors.newSingleThreadExecutor();
            tplExec.execute(() -> {
                final float[] f = TemplateSmartCrop.faceFocus(bmp);
                if (f == null) return;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || slot.getParent() != stickerOverlayFrame) return;
                    if (slotSrc.get(slot) != bmp || !slotAuto.contains(slot)) return;
                    final float[] xf = slotXform.get(slot);
                    if (xf == null) return;
                    xf[1] = f[0];
                    xf[2] = f[1];
                    renderTemplateSlot(slot);   // slotWindow() keeps the window inside the photo
                });
            });
        } catch (Exception ignored) { /* executor shut down (screen closing) */ }
    }

    private boolean hasImageReadAccess() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED) return true;
            // Android 14+: "selected photos only" access still lets the loader see what the user allowed
            return android.os.Build.VERSION.SDK_INT >= 34
                    && ContextCompat.checkSelfPermission(this, "android.permission.READ_MEDIA_VISUAL_USER_SELECTED") == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    /** "Auto-fill" pill: newest photos (screenshots skipped) go into every empty box, in order. */
    private void autoFillFromRecents() {
        if (!templateMode) return;
        if (countOpenPhotoSlots() == 0) { toast(R.string.ns_tpl_all_filled); return; }
        if (hasImageReadAccess()) { runAutoFill(); return; }
        if (autoFillPermLauncher != null)
            autoFillPermLauncher.launch(android.os.Build.VERSION.SDK_INT >= 33
                    ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private void runAutoFill() {
        final java.util.ArrayList<StatusStickerOverlayView> open = new java.util.ArrayList<>();
        for (StatusStickerOverlayView sv : templateSlots)
            if (sv.getParent() == stickerOverlayFrame && !filledSlots.contains(sv) && !isVideoSlot(sv)) open.add(sv); // v768: video boxes need a clip
        if (open.isEmpty()) return;
        final int need = open.size();
        try {
            if (tplExec == null) tplExec = java.util.concurrent.Executors.newSingleThreadExecutor();
            tplExec.execute(() -> {
                final java.util.ArrayList<Uri> picks = pickRecentPhotos(need);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (picks.isEmpty()) { toast(R.string.ns_tpl_no_recent); return; }
                    int n = 0;
                    for (StatusStickerOverlayView sv : open) {
                        if (n >= picks.size()) break;
                        if (sv.getParent() != stickerOverlayFrame || filledSlots.contains(sv)) continue; // filled by hand meanwhile
                        fillTemplateSlot(sv, picks.get(n++));
                    }
                    if (n > 0) toast(n + " box" + (n == 1 ? "" : "es") + " recent photos se bhar diye — kisi box par tap karke badal sakte ho");
                });
            });
        } catch (Exception ignored) { /* screen closing */ }
    }

    /** Newest still photos; screenshots / screen recordings are only used if there are not enough real photos. */
    private java.util.ArrayList<Uri> pickRecentPhotos(int need) {
        final java.util.ArrayList<Uri> good = new java.util.ArrayList<>(), junk = new java.util.ArrayList<>();
        try {
            final java.util.List<com.callx.app.conversation.controllers.RecentMediaLoader.Item> items =
                    com.callx.app.conversation.controllers.RecentMediaLoader.loadRecent(getApplicationContext(), Math.max(40, need * 12));
            if (items != null) {
                for (com.callx.app.conversation.controllers.RecentMediaLoader.Item it : items) {
                    if (it == null || it.isVideo || it.uri == null) continue;
                    final String b = it.bucketName == null ? "" : it.bucketName.toLowerCase(java.util.Locale.ROOT);
                    if (b.contains("screenshot") || b.contains("screenrecord") || b.contains("screen record")) junk.add(it.uri);
                    else good.add(it.uri);
                    if (good.size() >= need) break;
                }
            }
        } catch (Exception ignored) { /* no access yet / odd OEM cursor → empty list */ }
        for (int i = 0; good.size() < need && i < junk.size(); i++) good.add(junk.get(i));
        return good;
    }

    /** Full-screen "pinch to zoom, drag to move" editor for the photo inside one template box. */
    private void showSlotAdjustDialog(final StatusStickerOverlayView slot) {
        final Bitmap src = slotSrc.get(slot);
        final float[] saved = slotXform.get(slot);
        if (src == null || saved == null || slot.getWidth() <= 0 || slot.getHeight() <= 0) { openTemplateSlotPicker(slot); return; }
        final float aspect = slot.getWidth() / (float) slot.getHeight();
        final android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int bw = Math.round(dm.widthPixels * 0.88f), bh = Math.round(bw / aspect);
        final int maxH = Math.round(dm.heightPixels * 0.62f);
        if (bh > maxH) { bh = maxH; bw = Math.round(bh * aspect); }
        final int fbw = bw, fbh = bh;
        final float[] xf = {saved[0], saved[1], saved[2]};

        final android.app.Dialog d = new android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(android.view.Gravity.CENTER);
        root.setBackgroundColor(0xF2000000);
        final TextView hint = new TextView(this);
        hint.setText("Pinch = zoom  •  Drag = move");
        hint.setTextColor(0xCCFFFFFF);
        hint.setTextSize(14f);
        hint.setPadding(0, 0, 0, dp(14));
        root.addView(hint);

        final ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.MATRIX);
        iv.setImageBitmap(src);
        final FrameLayout box = new FrameLayout(this);
        box.setClipChildren(true);
        box.setClipToOutline(true);
        final android.graphics.drawable.GradientDrawable boxBg = new android.graphics.drawable.GradientDrawable();
        boxBg.setColor(0xFF111111);
        final TemplateBoxStyle dlgStyle = slot.isLocked() ? null : slotStyle.get(slot);
        boxBg.setCornerRadius(slot.isLocked() || dlgStyle != null ? 0f : dp(14));
        box.setBackground(boxBg);
        box.setOutlineProvider(android.view.ViewOutlineProvider.BACKGROUND);
        box.addView(iv, new FrameLayout.LayoutParams(fbw, fbh));
        if (dlgStyle != null) { // v751: dim everything outside the real shape (circle / heart / arch …) so the viewer pans to what will show
            final View mask = new View(this);
            mask.setBackground(dlgStyle.outsideMask(0xCC000000, getResources().getDisplayMetrics().density));
            box.addView(mask, new FrameLayout.LayoutParams(fbw, fbh));
        }
        root.addView(box, new LinearLayout.LayoutParams(fbw, fbh));

        final android.graphics.Matrix m = new android.graphics.Matrix();
        final Runnable apply = () -> {
            final float[] w = slotWindow(src, aspect, xf);
            final float sc = fbw / w[2];
            m.setScale(sc, sc);
            m.postTranslate(-w[0] * sc, -w[1] * sc);
            iv.setImageMatrix(m);
        };
        apply.run();

        final android.view.ScaleGestureDetector sgd = new android.view.ScaleGestureDetector(this,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(android.view.ScaleGestureDetector det) {
                        xf[0] = Math.max(1f, Math.min(5f, xf[0] * det.getScaleFactor()));
                        apply.run();
                        return true;
                    }
                });
        final float[] last = new float[2];
        box.setOnTouchListener((v, ev) -> {
            sgd.onTouchEvent(ev);
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    last[0] = ev.getX(); last[1] = ev.getY();
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    break;
                case android.view.MotionEvent.ACTION_POINTER_UP: {
                    final int keep = ev.getActionIndex() == 0 ? 1 : 0;
                    last[0] = ev.getX(keep); last[1] = ev.getY(keep);
                    break;
                }
                case android.view.MotionEvent.ACTION_MOVE:
                    if (ev.getPointerCount() == 1 && !sgd.isInProgress()) {
                        final float[] w = slotWindow(src, aspect, xf);
                        final float sc = fbw / w[2]; // view px per photo px
                        xf[1] -= (ev.getX() - last[0]) / sc / src.getWidth();
                        xf[2] -= (ev.getY() - last[1]) / sc / src.getHeight();
                        last[0] = ev.getX(); last[1] = ev.getY();
                        apply.run();
                    }
                    break;
                default: break;
            }
            return true;
        });

        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER);
        row.setPadding(0, dp(18), 0, 0);
        final TextView change = new TextView(this), done = new TextView(this);
        for (TextView t : new TextView[]{change, done}) {
            t.setTextColor(0xFFFFFFFF); t.setTextSize(16f); t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            t.setGravity(android.view.Gravity.CENTER);
            t.setPadding(dp(24), dp(12), dp(24), dp(12));
            final android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setCornerRadius(dp(26));
            g.setColor(t == done ? 0xFF6A3DE8 : 0x33FFFFFF);
            t.setBackground(g);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(dp(8), 0, dp(8), 0);
            row.addView(t, lp);
        }
        change.setText("Change photo");
        done.setText("Done");
        change.setOnClickListener(v -> { d.dismiss(); openTemplateSlotPicker(slot); });
        done.setOnClickListener(v -> {
            slotAuto.remove(slot);   // v751: viewer set the crop by hand → never auto-move it again
            slotXform.put(slot, xf);
            renderTemplateSlot(slot);
            refreshMediaLayerStrip();
            d.dismiss();
        });
        root.addView(row);
        d.setContentView(root);
        d.show();
    }

    /** One entry per (template, user) → the viewer counts children for "N used". Written once the post is live. */
    private void recordTemplateUse() {
        if (!templateMode || createTemplateMode) return;   // v773: creating a template is not "using" one
        com.callx.app.utils.StatusTemplateUses.record(
                getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_UID), getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_ID),
                getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_NAME), getIntent().getStringExtra(EXTRA_TEMPLATE_JSON),
                TemplatePayloadStore.get(getIntent(), EXTRA_TEMPLATE_STICKERS_JSON));   // v770: snapshot for My Templates > Used
    }

    /** v763: placeholder text was deleted (not replaced) → nothing left to write, so the Post gate must not stay locked. */
    private void clearTemplateTextPending() {
        if (!templateMode || !tplTextPending) return;
        tplTextPending = false;
        refreshTemplateGate();
    }

    /**
     * v763: poster's EDITABLE text is still exactly as restored → ask once before posting it unchanged
     * (the hint toast only fired after the first photo and was easy to miss).
     */
    private boolean confirmPosterTextBeforePost() {
        if (!templateMode || tplTextMode != 0 || !templateTextRestored || tplTextPostConfirmed
                || tplRestoredText == null || tplRestoredText.trim().isEmpty()
                || editorTextOverlay == null || editorTextSticker == null) return false;
        if (!editorTextOverlay.getText().toString().equals(tplRestoredText)) return false;   // viewer already changed it
        String shown = tplRestoredText.trim();
        if (shown.length() > 60) shown = shown.substring(0, 57) + "...";
        AlertDialogStyler.showRounded(new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Owner ka text hai")
                .setMessage("\"" + shown + "\"\n\nYe text template owner ka hai. Aise hi post karna hai ya badalna hai?")
                .setPositiveButton("Aise hi post", (d, w) -> { tplTextPostConfirmed = true; post(); })
                .setNegativeButton("Text badlo", null)
                .create());
        return true;
    }

    /** v740: Post button shows how many boxes are still empty (and looks disabled) on the Post step. */
    private void refreshTemplateGate() {
        if (!templateMode || binding == null || binding.btnStepNext == null) return;
        final int open = countOpenTemplateSlots();
        if (wizardStep == 2 && (open > 0 || tplTextPending)) {
            binding.btnStepNext.setText(open > 0 ? "Fill " + open + " photo box" + (open == 1 ? "" : "es") : "Write your text");
            binding.btnStepNext.setAlpha(0.5f);
        } else {
            binding.btnStepNext.setAlpha(1f);
            if (wizardStep == 2) binding.btnStepNext.setText("Post now");
        }
    }

    private void startSlotPulse(StatusStickerOverlayView sv) {
        final View c = sv.getChildCount() > 0 ? sv.getChildAt(0) : null;
        if (c == null) return;
        final android.animation.ObjectAnimator a = android.animation.ObjectAnimator.ofFloat(c, "alpha", 1f, 0.45f);
        a.setDuration(800);
        a.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        a.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        a.start();
        slotPulse.put(sv, a);
    }

    private void stopSlotPulse(StatusStickerOverlayView sv) {
        final android.animation.ObjectAnimator a = slotPulse.remove(sv);
        if (a != null) a.cancel();
        final View c = sv.getChildCount() > 0 ? sv.getChildAt(0) : null;
        if (c != null) c.setAlpha(1f);
    }

    // ── v768: VIDEO boxes — pick a clip, trim it, bake everything into one mp4 on Post ──────────────────

    private static String mmss(long ms) {
        final long sec = Math.max(0, Math.round(ms / 1000.0));
        return String.format(java.util.Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    private static long videoDurationMs(String path) {
        final android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            final String d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d != null ? Long.parseLong(d) : 0L;
        } catch (Exception e) {
            return 0L;
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    /** One decoded frame (software ARGB, longest side ≤ 1080) at {@code ms}, or null. Call off the main thread. */
    private static Bitmap loadVideoFrame(String path, long ms) {
        final android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(path);
            Bitmap b = r.getFrameAtTime(Math.max(0L, ms) * 1000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST);
            if (b == null) b = r.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (b == null) return null;
            final int big = Math.max(b.getWidth(), b.getHeight());
            if (big > 1080) {
                final float k = 1080f / big;
                final Bitmap sc = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
                if (sc != b) b.recycle();
                b = sc;
            }
            return b.getConfig() == Bitmap.Config.ARGB_8888 && b.isMutable() ? b : b.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Exception e) {
            return null;
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    /** Copies the picked video into the app cache (the compositor needs a real file path), then drops its first frame in the box. */
    private void importVideoForSlot(final StatusStickerOverlayView slot, final Uri uri) {
        toast(R.string.ns_video_loading);
        try {
            if (tplExec == null) tplExec = java.util.concurrent.Executors.newSingleThreadExecutor();
            tplExec.execute(() -> {
                java.io.File f = null;
                long clipMs = 0L;
                Bitmap frame = null;
                try {
                    final java.io.File dir = new java.io.File(getCacheDir(), "tpl_video");
                    if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("cache dir");
                    f = new java.io.File(dir, "box_" + System.currentTimeMillis() + ".mp4");
                    try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                         java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                        if (in == null) throw new java.io.IOException("open");
                        final byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    clipMs = videoDurationMs(f.getPath());
                    frame = loadVideoFrame(f.getPath(), 0L);
                } catch (Exception e) {
                    clipMs = 0L;
                }
                final java.io.File file = f;
                final long clip = clipMs;
                final Bitmap fr = frame;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || slot.getParent() != stickerOverlayFrame || file == null || clip <= 0 || fr == null) {
                        if (file != null) //noinspection ResultOfMethodCallIgnored
                            file.delete();
                        if (!isFinishing() && !isDestroyed()) toast(R.string.ns_video_open_failed);
                        return;
                    }
                    final VideoPick old = slotVideo.get(slot);
                    if (old != null) //noinspection ResultOfMethodCallIgnored
                        new java.io.File(old.path).delete();
                    final TemplateSpec.Slot sp = slotSpec.get(slot);
                    final VideoPick vp = new VideoPick();
                    vp.path = file.getPath();
                    vp.clipMs = clip;
                    vp.trimMs = 0L;
                    vp.boxMs = sp != null ? sp.effectiveMs() : TemplateSpec.DEF_SLOT_MS;
                    slotVideo.put(slot, vp);
                    placeFrameInSlot(slot, fr, Uri.fromFile(file));
                    if (clip > vp.boxMs + 500L) showVideoTrimDialog(slot);   // longer than the box → choose the part
                    else toast(clip < vp.boxMs - 500L ? "Video chhota hai — box me repeat hoga" : "Video lag gaya — tap karke badal sakte ho");
                });
            });
        } catch (Exception ignored) { /* screen closing */ }
    }

    /** Draws a video frame in the box (same crop + shape as a photo) and marks the box filled. */
    private void placeFrameInSlot(final StatusStickerOverlayView slot, final Bitmap frame, final Uri uri) {
        final View c = slot.getChildCount() > 0 ? slot.getChildAt(0) : null;
        if (!(c instanceof ImageView) || slot.getWidth() <= 0 || slot.getHeight() <= 0) return;
        final ImageView iv = (ImageView) c;
        iv.setBackground(null);
        iv.setScaleType(ImageView.ScaleType.FIT_XY);
        iv.clearColorFilter();
        stopSlotPulse(slot);
        slotSrc.put(slot, frame);
        slotXform.put(slot, new float[]{1f, 0.5f, 0.5f});
        slotAuto.remove(slot);
        renderTemplateSlot(slot);
        filledSlots.add(slot);
        photoLayers.put(slot, uri);
        refreshMediaLayerStrip();
        refreshTemplateGate();
        refreshMetaPills();
    }

    /** v774: the viewer's pinch / drag window on the video frame ({@code slotXform}) → the compositor's zoom + pan (-1..1 in the free area). */
    private void applyVideoXform(final TemplateVideoCompositor.Slot s, final StatusStickerOverlayView sv) {
        final Bitmap src = slotSrc.get(sv);
        final float[] xf = slotXform.get(sv);
        if (s == null || src == null || xf == null || src.getHeight() <= 0 || sv.getWidth() <= 0 || sv.getHeight() <= 0) return;
        final float aspect = sv.getWidth() / (float) sv.getHeight();
        final float bw = src.getWidth(), bh = src.getHeight();
        float fu = 1f, fv = 1f;
        if (bw / bh > aspect) fu = aspect * bh / bw; else fv = bw / aspect / bh;
        final float z = Math.max(1f, Math.min(5f, xf[0]));
        fu /= z;
        fv /= z;
        s.zoom = z;
        s.panX = fu >= 0.999f ? 0f : Math.max(-1f, Math.min(1f, (xf[1] - 0.5f) / ((1f - fu) / 2f)));
        s.panY = fv >= 0.999f ? 0f : Math.max(-1f, Math.min(1f, (xf[2] - 0.5f) / ((1f - fv) / 2f)));
    }

    /** Trim sheet: preview frame + start slider (the box shows {@code boxMs} of the clip, starting at the slider). */
    private void showVideoTrimDialog(final StatusStickerOverlayView slot) {
        final VideoPick vp = slotVideo.get(slot);
        if (vp == null || isFinishing() || isDestroyed()) return;
        final BottomSheetDialog d = new BottomSheetDialog(this);
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(24));
        final GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.surface_card));
        sheetBg.setCornerRadii(new float[]{dp(24), dp(24), dp(24), dp(24), 0, 0, 0, 0});
        root.setBackground(sheetBg);

        final TextView title = new TextView(this);
        title.setText("Trim video");
        title.setTextSize(18f);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_text_primary));
        root.addView(title);

        final TextView sub = new TextView(this);
        sub.setTextSize(13f);
        sub.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_text_secondary));
        sub.setPadding(0, dp(4), 0, dp(12));
        sub.setText("Box " + (vp.boxMs / 1000) + "s dikhata hai · clip " + mmss(vp.clipMs));
        root.addView(sub);

        final ImageView preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
        preview.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_card_lavender));
        preview.setClipToOutline(true);
        preview.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(16)); }
        });
        final Bitmap cur = slotSrc.get(slot);
        if (cur != null) preview.setImageBitmap(cur);
        root.addView(preview, new LinearLayout.LayoutParams(-1, dp(220)));

        final TextView range = new TextView(this);
        range.setTextSize(14f);
        range.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        range.setTextColor(0xFF6A3DE8);
        range.setPadding(0, dp(14), 0, dp(4));
        root.addView(range);

        final long maxStart = Math.max(0L, vp.clipMs - vp.boxMs);
        final Runnable paintRange = () -> range.setText(maxStart > 0
                ? "Start " + mmss(vp.trimMs) + "  →  " + mmss(Math.min(vp.clipMs, vp.trimMs + vp.boxMs))
                : "Poora video box me chalega (chhota hone par repeat)");
        paintRange.run();

        if (maxStart > 0) {
            final SeekBar seek = new SeekBar(this);
            seek.setMax((int) Math.min(Integer.MAX_VALUE, maxStart));
            seek.setProgress((int) Math.min(vp.trimMs, seek.getMax()));
            seek.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFF6A3DE8));
            seek.setThumbTintList(android.content.res.ColorStateList.valueOf(0xFF6A3DE8));
            final int[] gen = {0};
            seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                    if (!fromUser) return;
                    vp.trimMs = progress;
                    paintRange.run();
                }
                @Override public void onStartTrackingTouch(SeekBar sb) { }
                @Override public void onStopTrackingTouch(SeekBar sb) {
                    final int g = ++gen[0];
                    final long at = vp.trimMs;
                    try {
                        if (tplExec == null) tplExec = java.util.concurrent.Executors.newSingleThreadExecutor();
                        tplExec.execute(() -> {
                            final Bitmap b = loadVideoFrame(vp.path, at);
                            if (b == null) return;
                            runOnUiThread(() -> {
                                if (g != gen[0] || isFinishing() || isDestroyed() || slot.getParent() != stickerOverlayFrame) return;
                                preview.setImageBitmap(b);
                                slotSrc.put(slot, b);
                                renderTemplateSlot(slot);
                            });
                        });
                    } catch (Exception ignored) { /* screen closing */ }
                }
            });
            root.addView(seek, new LinearLayout.LayoutParams(-1, -2));
        }

        // v774: the viewer can pick how long this box shows (poster's length = the default)
        final TextView lenLbl = new TextView(this);
        lenLbl.setText("Box length");
        lenLbl.setTextSize(13f);
        lenLbl.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        lenLbl.setTextColor(androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_text_primary));
        lenLbl.setPadding(0, dp(14), 0, dp(6));
        root.addView(lenLbl);
        final HorizontalScrollView lenScroll = new HorizontalScrollView(this);
        lenScroll.setHorizontalScrollBarEnabled(false);
        final LinearLayout lenRow = new LinearLayout(this);
        lenRow.setOrientation(LinearLayout.HORIZONTAL);
        for (final int ms : BOX_MS) {
            final boolean on = ms == vp.boxMs;
            final TextView chip = new TextView(this);
            chip.setText((ms / 1000) + "s");
            chip.setTextSize(13f);
            chip.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            chip.setTextColor(on ? 0xFFFFFFFF : androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_text_primary));
            chip.setPadding(dp(14), dp(8), dp(14), dp(8));
            final GradientDrawable cg = new GradientDrawable();
            cg.setCornerRadius(dp(18));
            cg.setColor(on ? 0xFF6A3DE8 : androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_divider));
            chip.setBackground(cg);
            chip.setOnClickListener(v -> {
                if (ms == vp.boxMs) return;
                vp.boxMs = ms;
                vp.trimMs = Math.min(vp.trimMs, Math.max(0L, vp.clipMs - ms));
                d.dismiss();
                showVideoTrimDialog(slot);   // reopen: the trim range depends on the length
            });
            final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
            clp.setMarginEnd(dp(8));
            lenRow.addView(chip, clp);
        }
        lenScroll.addView(lenRow);
        root.addView(lenScroll);

        final LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(20), 0, 0);
        final TextView change = new TextView(this), zoom = new TextView(this), done = new TextView(this);
        for (TextView t : new TextView[]{change, zoom, done}) {
            t.setTextSize(14f);
            t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            t.setGravity(android.view.Gravity.CENTER);
            t.setPadding(dp(10), dp(13), dp(10), dp(13));
            final GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(26));
            g.setColor(t == done ? 0xFF6A3DE8 : androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_divider));
            t.setBackground(g);
            t.setTextColor(t == done ? 0xFFFFFFFF : androidx.core.content.ContextCompat.getColor(this, com.callx.app.core.R.color.sheet_text_primary));
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            lp.setMargins(dp(6), 0, dp(6), 0);
            btns.addView(t, lp);
        }
        change.setText("Change");
        zoom.setText("Zoom / Move");
        zoom.setOnClickListener(v -> { d.dismiss(); showSlotAdjustDialog(slot); });   // v774: same pinch / drag screen as photo boxes
        done.setText("Done");
        change.setOnClickListener(v -> {
            d.dismiss();
            pendingSlot = slot;
            if (slotVideoPicker != null) slotVideoPicker.launch("video/*");
        });
        done.setOnClickListener(v -> d.dismiss());
        root.addView(btns);
        d.setContentView(root);
        d.show();
    }

    /**
     * Template with video boxes: photo boxes + backdrop are baked into ONE bitmap (video boxes hidden), then
     * {@link TemplateVideoCompositor} lays every clip over it into an mp4 which goes through the normal video upload.
     * Text / music / stickers stay JSON overlays, exactly like photo statuses.
     */
    private void prepareAndUploadTemplateVideo(final String caption, final String txt, final String uid, final String name, final String photo) {
        if (stickerOverlayFrame == null || stickerOverlayFrame.getWidth() <= 0 || stickerOverlayFrame.getHeight() <= 0
                || binding.ivPreview.getDrawable() == null || editorBlurBackground == null || editorBlurBackground.getDrawable() == null) {
            setPosting(false);
            toast(R.string.ns_toast_story_preview_load_nahi_hua);
            return;
        }
        final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();
        final java.util.ArrayList<TemplateVideoCompositor.Slot> vs = new java.util.ArrayList<>();
        long longest = 0L;
        String firstPath = null;
        long firstTrim = 0L;
        snapshotHideExtra.clear();
        for (StatusStickerOverlayView sv : templateSlots) {
            if (sv.getParent() != stickerOverlayFrame || sv.getWidth() <= 0) continue;
            final VideoPick vp = slotVideo.get(sv);
            final TemplateSpec.Slot sp0 = slotSpec.get(sv);
            Bitmap img = null;
            if (vp == null) {                       // v772: photo box with an animation → its own clip, not baked into the backdrop
                if (!isAnimatedPhotoSlot(sv)) continue;
                img = templateSlotWindow(sv);
                if (img == null) continue;
            }
            final float[] st = sv.captureState();
            final TemplateVideoCompositor.Slot s = new TemplateVideoCompositor.Slot();
            s.path = vp != null ? vp.path : null;
            s.image = img;
            s.cx = (st[0] + sv.getWidth() / 2f) / fw;
            s.cy = (st[1] + sv.getHeight() / 2f) / fh;
            s.w = sv.getWidth() * st[2] / fw;
            s.h = sv.getHeight() * st[2] / fh;
            s.rot = st[3];
            s.style = slotStyle.get(sv);
            s.trimStartMs = vp != null ? vp.trimMs : 0L;
            if (vp != null) applyVideoXform(s, sv);   // v774 zoom / pan
            final int boxMs = vp != null ? vp.boxMs : (sp0 != null ? sp0.effectiveMs() : TemplateSpec.DEF_SLOT_MS);
            s.durationMs = boxMs;
            if (sp0 != null) { s.filter = sp0.filter; s.anim = sp0.anim; }   // v772
            vs.add(s);
            snapshotHideExtra.add(sv);
            longest = Math.max(longest, boxMs);
            if (vp != null && firstPath == null) { firstPath = vp.path; firstTrim = vp.trimMs; }
        }
        if (vs.isEmpty()) {
            snapshotHideExtra.clear();
            setPosting(false);
            toast(R.string.ns_tpl_video_empty);
            return;
        }
        final TemplateSpec ts = TemplateSpec.parse(getIntent().getStringExtra(EXTRA_TEMPLATE_JSON));
        // v772: an explicit template length (editor "Total length") wins — longer boxes are cut at it; "Auto" = longest box
        final long baseTotalMs = ts.totalMs > 0 ? (long) ts.totalMs : longest;
        boolean hasMusic = false;   // a music sticker plays by itself in the viewer → the mp4 stays silent then
        long musicMs = 0L;
        for (int i = 0; i < stickerOverlayFrame.getChildCount(); i++) {
            final View ch = stickerOverlayFrame.getChildAt(i);
            if (ch instanceof StatusStickerOverlayView && "music".equals(((StatusStickerOverlayView) ch).getStickerType())) {
                hasMusic = true;
                final StatusStickerOverlayView ms = (StatusStickerOverlayView) ch;
                musicMs = Math.max(musicMs, (long) ms.getMusicEndMs() - ms.getMusicStartMs());
            }
        }
        // v772 "Music Sync": the video is exactly as long as the music clip the viewer kept
        final long totalMs = ts.musicSync && musicMs >= 1000L ? Math.min((long) TemplateSpec.MAX_TOTAL_MS, musicMs) : baseTotalMs;
        final String audioPath = hasMusic ? null : firstPath;
        final long audioStart = hasMusic ? 0L : firstTrim;

        setHint("Preparing video…");
        pendingTextOverlayJson = snapshotTextOverlayJson();
        Bitmap u = null;
        try {
            u = renderStoryCanvas(false);
        } catch (Exception e) {
            u = null;
        } finally {
            snapshotHideExtra.clear();
        }
        if (u == null) {
            pendingTextOverlayJson = null;
            setPosting(false);
            toast(R.string.ns_toast_story_preview_prepare_nahi_hua);
            return;
        }
        final Bitmap under = u;
        final int outW = 720;
        final int outH = Math.max(2, Math.min(1600, Math.round(outW * fh / (float) fw)));
        final java.io.File dir = new java.io.File(getCacheDir(), "tpl_video");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final java.io.File out = new java.io.File(dir, "out_" + System.currentTimeMillis() + ".mp4");
        tplCancel.set(false);
        com.callx.app.utils.StatusBg.IO.execute(() -> {
            final TemplateVideoCompositor.Result r = TemplateVideoCompositor.compose(under, null, vs, audioPath, audioStart,
                    totalMs, outW, outH, out,
                    pct -> runOnUiThread(() -> setHint("Preparing video… " + pct + "%")), tplCancel);
            runOnUiThread(() -> {
                under.recycle();
                if (isFinishing() || isDestroyed()) { //noinspection ResultOfMethodCallIgnored
                    out.delete();
                    return;
                }
                if (r.ok && out.exists()) {
                    setHint("Compressing video… 0%");
                    compressAndUploadVideo(Uri.fromFile(out), caption, txt, uid, name, photo);
                } else {
                    pendingTextOverlayJson = null;
                    setPosting(false);
                    toast(r.cancelled ? "Cancel ho gaya" : "Video prepare nahi hua — dusra clip try karo");
                }
            });
        });
    }

    /**
     * v774: MULTI-SCENE post. Per scene (UI thread): show only that scene's boxes, bake its backdrop + still photo boxes into one
     * bitmap (animated / video boxes are hidden → they go to the compositor with {@code startMs} = the scene's start), then
     * {@link TemplateVideoCompositor#composeScenes} plays the scenes one after another into ONE mp4 (normal video upload path).
     * Text / music / stickers stay JSON overlays over the whole video, exactly like the single-scene video post.
     */
    private void prepareAndUploadTemplateScenes(final String caption, final String txt, final String uid, final String name, final String photo) {
        if (stickerOverlayFrame == null || stickerOverlayFrame.getWidth() <= 0 || stickerOverlayFrame.getHeight() <= 0
                || binding.ivPreview.getDrawable() == null || editorBlurBackground == null || editorBlurBackground.getDrawable() == null) {
            setPosting(false);
            toast(R.string.ns_toast_story_preview_load_nahi_hua);
            return;
        }
        final TemplateSpec ts = TemplateSpec.parse(getIntent().getStringExtra(EXTRA_TEMPLATE_JSON));
        final int n = Math.min(sceneCount, ts.scenes.size());
        if (n < 2) { setPosting(false); toast(R.string.ns_tpl_scenes_failed); return; }
        final int fw = stickerOverlayFrame.getWidth(), fh = stickerOverlayFrame.getHeight();

        boolean hasMusic = false;   // a music sticker plays by itself in the viewer → the mp4 stays silent then
        long musicMs = 0L;
        for (int i = 0; i < stickerOverlayFrame.getChildCount(); i++) {
            final View ch = stickerOverlayFrame.getChildAt(i);
            if (ch instanceof StatusStickerOverlayView && "music".equals(((StatusStickerOverlayView) ch).getStickerType())) {
                hasMusic = true;
                final StatusStickerOverlayView ms = (StatusStickerOverlayView) ch;
                musicMs = Math.max(musicMs, (long) ms.getMusicEndMs() - ms.getMusicStartMs());
            }
        }
        // scene lengths; "Music Sync" stretches / squeezes all scenes to the music clip the viewer kept
        final long[] dur = new long[n];
        long sum = 0L;
        for (int i = 0; i < n; i++) { dur[i] = ts.scenes.get(i).effectiveMs(); sum += dur[i]; }
        long totalMs = Math.min((long) TemplateSpec.MAX_TOTAL_MS, sum);
        if (ts.musicSync && musicMs >= 1000L) {
            totalMs = Math.min((long) TemplateSpec.MAX_TOTAL_MS, musicMs);
            long used = 0L;
            for (int i = 0; i < n; i++) {
                dur[i] = i == n - 1 ? Math.max(500L, totalMs - used) : Math.max(500L, Math.round(dur[i] * (double) totalMs / sum));
                used += dur[i];
            }
            totalMs = used;
        } else {
            long used = 0L;
            for (int i = 0; i < n; i++) used += dur[i];
            totalMs = used;
        }

        setHint("Preparing video…");
        pendingTextOverlayJson = snapshotTextOverlayJson();
        final int outW = 720;
        final int outH = Math.max(2, Math.min(1600, Math.round(outW * fh / (float) fw))) & ~1;
        final java.util.ArrayList<TemplateVideoCompositor.Scene> scs = new java.util.ArrayList<>();
        final java.util.ArrayList<TemplateVideoCompositor.Slot> vs = new java.util.ArrayList<>();
        String firstPath = null;
        long firstTrim = 0L, firstStart = -1L, start = 0L;
        boolean failed = false;
        try {
            for (int sc = 0; sc < n && !failed; sc++) {
                snapshotHideExtra.clear();
                applySceneVisibility(sc);
                for (StatusStickerOverlayView sv : templateSlots) {
                    final Integer so = sceneOf.get(sv);
                    if (so == null || so != sc || sv.getParent() != stickerOverlayFrame || sv.getWidth() <= 0) continue;
                    final VideoPick vp = slotVideo.get(sv);
                    final TemplateSpec.Slot sp0 = slotSpec.get(sv);
                    Bitmap img = null;
                    if (vp == null) {                   // photo box with an animation → its own clip, else baked into the backdrop
                        if (!isAnimatedPhotoSlot(sv)) continue;
                        img = templateSlotWindow(sv);
                        if (img == null) continue;
                    }
                    final float[] st = sv.captureState();
                    final TemplateVideoCompositor.Slot s = new TemplateVideoCompositor.Slot();
                    s.path = vp != null ? vp.path : null;
                    s.image = img;
                    s.cx = (st[0] + sv.getWidth() / 2f) / fw;
                    s.cy = (st[1] + sv.getHeight() / 2f) / fh;
                    s.w = sv.getWidth() * st[2] / fw;
                    s.h = sv.getHeight() * st[2] / fh;
                    s.rot = st[3];
                    s.style = slotStyle.get(sv);
                    s.trimStartMs = vp != null ? vp.trimMs : 0L;
                    if (vp != null) applyVideoXform(s, sv);   // v774 zoom / pan
                    s.startMs = start;
                    final long boxMs = vp != null ? Math.min(dur[sc], (long) vp.boxMs) : dur[sc];   // photo animation spans the whole scene
                    s.durationMs = boxMs;
                    if (sp0 != null) { s.filter = sp0.filter; s.anim = sp0.anim; }
                    vs.add(s);
                    snapshotHideExtra.add(sv);
                    if (vp != null && firstPath == null) { firstPath = vp.path; firstTrim = vp.trimMs; firstStart = start; }
                }
                final Bitmap full = renderStoryCanvas(false);
                final Bitmap small = full.getWidth() == outW ? full : Bitmap.createScaledBitmap(full, outW, outH, true);   // keep 5 scenes light
                if (small != full) full.recycle();
                scs.add(new TemplateVideoCompositor.Scene(small, start));
                start += dur[sc];
            }
        } catch (Throwable t) {
            failed = true;
        } finally {
            snapshotHideExtra.clear();
            applySceneVisibility(curScene);
        }
        if (failed || scs.size() < n) {
            for (TemplateVideoCompositor.Scene sc : scs) sc.under.recycle();
            for (TemplateVideoCompositor.Slot sl : vs) if (sl.image != null) sl.image.recycle();
            pendingTextOverlayJson = null;
            setPosting(false);
            toast(R.string.ns_toast_story_preview_prepare_nahi_hua);
            return;
        }
        // the first clip's own sound only fits when that clip opens the video (scene 1); otherwise the mp4 stays silent
        final String audioPath = !hasMusic && firstStart == 0L ? firstPath : null;
        final long audioStart = audioPath != null ? firstTrim : 0L;
        final long fTotal = totalMs;

        final java.io.File dir = new java.io.File(getCacheDir(), "tpl_video");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final java.io.File out = new java.io.File(dir, "out_" + System.currentTimeMillis() + ".mp4");
        tplCancel.set(false);
        com.callx.app.utils.StatusBg.IO.execute(() -> {
            final TemplateVideoCompositor.Result r = TemplateVideoCompositor.composeScenes(scs, null, vs, audioPath, audioStart,
                    fTotal, outW, outH, out,
                    pct -> runOnUiThread(() -> setHint("Preparing video… " + pct + "%")), tplCancel);
            runOnUiThread(() -> {
                for (TemplateVideoCompositor.Scene sc : scs) sc.under.recycle();
                if (isFinishing() || isDestroyed()) { //noinspection ResultOfMethodCallIgnored
                    out.delete();
                    return;
                }
                if (r.ok && out.exists()) {
                    setHint("Compressing video… 0%");
                    compressAndUploadVideo(Uri.fromFile(out), caption, txt, uid, name, photo);
                } else {
                    pendingTextOverlayJson = null;
                    setPosting(false);
                    toast(r.cancelled ? "Cancel ho gaya" : "Video prepare nahi hua — dusra clip try karo");
                }
            });
        });
    }

    private void deleteTplVideoCache() {
        try {
            final java.io.File[] fs = new java.io.File(getCacheDir(), "tpl_video").listFiles();
            if (fs != null) for (java.io.File f : fs) //noinspection ResultOfMethodCallIgnored
                f.delete();
        } catch (Exception ignored) { }
    }

    /** v772: a filled photo box whose template animation (zoom / pan / fade) must be rendered → the post becomes a video. */
    private boolean isAnimatedPhotoSlot(StatusStickerOverlayView sv) {
        final TemplateSpec.Slot sp = slotSpec.get(sv);
        return sp != null && !sp.isVideo() && TemplateEffects.hasAnim(sp.anim) && filledSlots.contains(sv)
                && !fitSlots.contains(sv) && slotSrc.get(sv) != null && slotXform.get(sv) != null;
    }

    private boolean hasAnimatedPhotoSlot() {
        for (StatusStickerOverlayView sv : templateSlots)
            if (sv.getParent() == stickerOverlayFrame && isAnimatedPhotoSlot(sv)) return true;
        return false;
    }

    private boolean isVideoSlot(StatusStickerOverlayView sv) {
        final TemplateSpec.Slot sp = slotSpec.get(sv);
        return sp != null && sp.isVideo();
    }

    private int countOpenPhotoSlots() {
        int n = 0;
        for (StatusStickerOverlayView sv : templateSlots)
            if (sv.getParent() == stickerOverlayFrame && !filledSlots.contains(sv) && !isVideoSlot(sv)) n++;
        return n;
    }

    private int countOpenTemplateSlots() {
        int n = 0;
        for (StatusStickerOverlayView sv : templateSlots)
            if (sv.getParent() == stickerOverlayFrame && !filledSlots.contains(sv)) n++;
        return n;
    }

    /** v578: pre-applies the chain starter's text-status look (background, font, colour, alignment) for a joiner. */
    private void applyAddYoursTemplate(String stickerJson) {
        try {
            org.json.JSONObject t = new org.json.JSONObject(stickerJson).optJSONObject("template");
            if (t == null) return;
            String bg = t.optString("bgColor", "");
            if (!bg.isEmpty()) {
                int c = android.graphics.Color.parseColor(bg);
                for (int i = 0; i < BG_COLORS.length; i++) {
                    if (BG_COLORS[i] == c) {
                        selectedBgColor = c;
                        selectedTextColor = TEXT_COLORS_FOR_BG[i];
                        highlightSwatch(i);
                        break;
                    }
                }
            }
            String tc = t.optString("textColor", "");
            if (!tc.isEmpty()) selectedTextColor = android.graphics.Color.parseColor(tc);
            String font = t.optString("fontStyle", "");
            if (!font.isEmpty()) setFont(font);
            String align = t.optString("textAlign", "");
            if (!align.isEmpty()) setTextAlign(align);
            updateTextStatusPreview();
        } catch (Exception ignored) { /* bad/legacy template → plain composer */ }
    }
    // ── Post ──────────────────────────────────────────────────────────────
    private void post() {
        if (templateMode) {
            final int open = countOpenTemplateSlots();
            if (open > 0) { toast(getString(R.string.ns_tpl_fill_boxes, open)); return; }
            if (tplTextPending) { toast(R.string.ns_toast_pehle_apna_text_likho_placeholder); return; } // v750
            if (confirmPosterTextBeforePost()) return;   // v763
        }
        String txt     = binding.etText.getText().toString().trim();
        String caption = binding.etCaption != null ? binding.etCaption.getText().toString().trim() : "";
        // the "gif" tag is only trusted while pickedImage is still the pasted web URL — a
        // later gallery/camera pick must never be saved as a gif with a local content:// URI
        boolean isGif  = "gif".equals(binding.btnPickImage.getTag())
                && pickedImage != null
                && ("https".equalsIgnoreCase(pickedImage.getScheme()) || "http".equalsIgnoreCase(pickedImage.getScheme()));
        if (pickedImage == null && pickedVideo == null && txt.isEmpty() && fetchedPreview == null) {
            toast(R.string.ns_toast_kuch_text_ya_media_add); return;
        }
        if (txt.length() > 700) { toast(R.string.ns_toast_text_700_characters_se_zyada); return; }
        setPosting(true);
        String uid  = FirebaseUtils.getCurrentUid();
        String name = FirebaseUtils.getCurrentName();
        FirebaseUtils.getUserRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                String thumb = snap.child("thumbUrl").getValue(String.class);
                String full  = snap.child("photoUrl").getValue(String.class);
                String photo = (thumb != null && !thumb.isEmpty()) ? thumb : (full != null ? full : safePhoto());
                dispatchPost(txt, caption, uid, name, photo, isGif);
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {
                dispatchPost(txt, caption, uid, name, safePhoto(), isGif);
            }
        });
    }
    private void dispatchPost(String txt, String caption, String uid, String name, String photo, boolean isGif) {
        if (fetchedPreview != null && pickedImage == null && pickedVideo == null) {
            // Link status
            saveStatus("link", fetchedPreview.imageUrl, null, txt, caption, uid, name, photo);
        } else if (isGif && pickedImage != null) {
            // GIF / sticker — store as sticker type
            saveStatus("gif", pickedImage.toString(), null, txt, caption, uid, name, photo);
        } else if (pickedImage != null && templateMode && sceneCount > 1) {
            prepareAndUploadTemplateScenes(caption, txt, uid, name, photo);   // v774: multi-scene template → one mp4, scene after scene
        } else if (pickedImage != null && templateMode && (!slotVideo.isEmpty() || hasAnimatedPhotoSlot())) {
            prepareAndUploadTemplateVideo(caption, txt, uid, name, photo);   // v768: template with video boxes → one mp4
        } else if (pickedImage != null) {
            prepareAndUploadEditedPhoto(pickedImage, caption, txt, uid, name, photo, 0);
        } else if (pickedVideo != null) {
            compressAndUploadVideo(pickedVideo, caption, txt, uid, name, photo);
        } else {
            saveStatus("text", null, null, txt, caption, uid, name, photo);
        }
    }

    /**
     * Wait for both Glide layers, then bake the exact photo canvas (blurred
     * background + transformed foreground + text/drawing) before compression
     * and upload. Sticker cards stay as their existing JSON overlays so the
     * status viewer does not render them twice.
     */
    private void prepareAndUploadEditedPhoto(Uri source, String caption, String txt,
                                             String uid, String name, String photo, int attempt) {
        com.callx.app.utils.StatusPerf.begin("StatusCompose#prepareUpload");
        try { prepareAndUploadEditedPhotoImpl(source, caption, txt, uid, name, photo, attempt); }
        finally { com.callx.app.utils.StatusPerf.end(); }
    }

    private void prepareAndUploadEditedPhotoImpl(Uri source, String caption, String txt,
                                             String uid, String name, String photo, int attempt) {
        pendingTextOverlayJson = null;
        if (!editorPhotoMode || stickerOverlayFrame == null) {
            compressAndUploadImage(source, caption, txt, uid, name, photo);
            return;
        }
        boolean ready = editorMediaUri != null && editorMediaUri.equals(source)
                && stickerOverlayFrame.getWidth() > 0 && stickerOverlayFrame.getHeight() > 0
                && binding.ivPreview.getDrawable() != null
                && editorBlurBackground != null && editorBlurBackground.getDrawable() != null;
        if (!ready) {
            if (attempt < 40 && stickerOverlayFrame != null) {
                stickerOverlayFrame.postDelayed(() ->
                        prepareAndUploadEditedPhoto(source, caption, txt, uid, name, photo, attempt + 1), 100);
                return;
            }
            setPosting(false);
            toast(R.string.ns_preview_failed);
            return;
        }

        setHint("Preparing story image…");
        if (attempt >= 0 && attempt < 1000) { // one-frame deferral so the hint/progress paints before the View.draw snapshot
            stickerOverlayFrame.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                prepareAndUploadEditedPhoto(source, caption, txt, uid, name, photo, 1000 + attempt);
            });
            return;
        }
        final Bitmap composed;
        pendingTextOverlayJson = snapshotTextOverlayJson(); // non-null -> renderStoryCanvas leaves the text out of the pixels
        try {
            composed = renderStoryCanvas(false);
        } catch (Exception e) {
            pendingTextOverlayJson = null;
            setPosting(false);
            toast(getString(R.string.ns_toast_story_preview_prepare_nahi_hua_2, e.getMessage()));
            return;
        }
        setHint("Preparing story image…");
        com.callx.app.utils.StatusBg.IO.execute(() -> {
            // FAST PATH: encode the baked canvas straight to the final upload WebP (+ thumb) — no
            // intermediate JPEG file, no decode, no second lossy generation. Falls back to the
            // original JPEG -> ImageCompressor route below if anything throws.
            ImageCompressor.Result fastResult = null;
            try {
                fastResult = ImageCompressor.compressBitmapSync(this, composed, STATUS_PHOTO_HD, 96, 4_500_000L);
            } catch (Throwable ignored) { /* fall through to the slow path */ }
            if (fastResult != null) {
                final ImageCompressor.Result fr = fastResult;
                composed.recycle();
                runOnUiThread(() -> {
                    if (!isFinishing() && pickedImage != null && source.equals(pickedImage)) {
                        pendingMediaW = fr.fullWidth; pendingMediaH = fr.fullHeight;
                        setHint("Uploading image…");
                        uploadAndSave(Uri.fromFile(fr.fullFile), "image", caption, txt, uid, name, photo, fr.thumbFile);
                    } else {
                        pendingTextOverlayJson = null;
                        fr.fullFile.delete();
                        fr.thumbFile.delete();
                        setPosting(false);
                    }
                });
                return;
            }
            java.io.File baked = null;
            try {
                java.io.File dir = new java.io.File(getCacheDir(), "media_edit_out");
                if (!dir.exists() && !dir.mkdirs()) throw new java.io.IOException("Cannot create cache folder");
                baked = new java.io.File(dir, "status_story_" + System.currentTimeMillis() + ".jpg");
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(baked)) {
                    if (!composed.compress(Bitmap.CompressFormat.JPEG, 94, out))
                        throw new java.io.IOException("Could not encode story image");
                }
            } catch (Exception e) {
                if (baked != null) try { baked.delete(); } catch (Exception ignored) {}
                runOnUiThread(() -> {
                    pendingTextOverlayJson = null;
                    composed.recycle();
                    setPosting(false);
                    toast(getString(R.string.ns_toast_story_image_prepare_nahi_hua, e.getMessage()));
                });
                return;
            }
            composed.recycle();
            java.io.File result = baked;
            runOnUiThread(() -> {
                if (!isFinishing() && pickedImage != null && source.equals(pickedImage))
                    compressAndUploadImage(Uri.fromFile(result), caption, txt, uid, name, photo);
                else {
                    pendingTextOverlayJson = null;
                    result.delete();
                    setPosting(false);
                }
            });
        });
    }
    // Photo size from ImageCompressor → stored on the status (mediaWidth/mediaHeight) so
    // viewers can reserve the right aspect box. Consumed (reset) by saveStatus/saveBatchStatus.
    private int pendingMediaW = 0, pendingMediaH = 0;
    /** v557: ThumbHash of the media being uploaded (computed off-thread at upload start, consumed by saveStatus/saveBatchStatus). */
    private volatile String pendingThumbHash;
    private volatile int thumbHashGen;
    private static final int STATUS_PHOTO_THUMB_PX = 320;
    // Stories are viewed full-screen: use ImageCompressor's HD tier (1920x2560 @ q92, ~3MB cap)
    // instead of Standard (1280x1920 @ q80, 800KB cap) so photos stay as sharp as Instagram's.
    private static final boolean STATUS_PHOTO_HD = true;

    private void compressAndUploadImage(Uri uri, String caption, String txt, String uid, String name, String photo) {
        runOnUiThread(() -> setHint("Compressing image…"));
        ImageCompressor.compress(this, uri, STATUS_PHOTO_HD, new ImageCompressor.Callback() {
            @Override public void onSuccess(ImageCompressor.Result r) {
                pendingMediaW = r.fullWidth; pendingMediaH = r.fullHeight;
                runOnUiThread(() -> setHint("Uploading image…"));
                uploadAndSave(Uri.fromFile(r.fullFile), "image", caption, txt, uid, name, photo, r.thumbFile);
            }
            @Override public void onError(Exception e) {
                pendingMediaW = 0; pendingMediaH = 0;
                runOnUiThread(() -> setHint("Uploading image…"));
                uploadAndSave(uri, "image", caption, txt, uid, name, photo, null);
            }
        });
    }
    private void compressAndUploadVideo(Uri uri, String caption, String txt, String uid, String name, String photo) {
        runOnUiThread(() -> setHint("Compressing video… 0%"));
        // ✅ FIX: snapshot the Reel Edit screen's custom cover pick now — the
        // person picked it for THIS video, so it should win over whatever
        // frame VideoCompressor auto-grabs below (see pendingCustomThumbnailFile).
        java.io.File customThumb = pendingCustomThumbnailFile;
        VideoQualityPreferences.Quality quality = new VideoQualityPreferences(this).getGlobalQuality();
        VideoCompressor.compress(this, uri, quality, new VideoCompressor.Callback() {
            @Override public void onProgress(int pct) { runOnUiThread(() -> setHint("Compressing video… " + pct + "%")); }
            @Override public void onSuccess(VideoCompressor.Result r) {
                runOnUiThread(() -> setHint("Uploading video…"));
                if (customThumb != null && customThumb.exists()) {
                    // Discard the auto-generated frame, use the person's pick instead.
                    VideoCompressor.safeDelete(r.thumbFile);
                    uploadAndSave(Uri.fromFile(r.videoFile), "video", caption, txt, uid, name, photo, customThumb, true);
                } else {
                    uploadAndSave(Uri.fromFile(r.videoFile), "video", caption, txt, uid, name, photo, r.thumbFile, false);
                }
            }
            @Override public void onError(Exception e) {
                runOnUiThread(() -> setHint("Uploading video…"));
                boolean useCustom = customThumb != null && customThumb.exists();
                uploadAndSave(uri, "video", caption, txt, uid, name, photo,
                    useCustom ? customThumb : null, useCustom);
            }
        });
    }
    private void uploadAndSave(Uri uri, String type, String caption, String txt,
                                String uid, String name, String photo, java.io.File thumbFile) {
        uploadAndSave(uri, type, caption, txt, uid, name, photo, thumbFile, false);
    }
    private void uploadAndSave(Uri uri, String type, String caption, String txt,
                                String uid, String name, String photo, java.io.File thumbFile,
                                boolean forceCustomThumb) {
        String rt = "video".equals(type) ? "video" : "image";
        pendingThumbHash = null;
        final int hashGen = ++thumbHashGen; // a late result for an already-saved item must not leak into the next one
        StatusThumbHashHelper.computeAsync(this, uri, "video".equals(type), thumbFile,
                h -> { if (hashGen == thumbHashGen) pendingThumbHash = h; });
        CloudinaryUploader.upload(this, uri, "callx/status", rt, new CloudinaryUploader.UploadCallback() {
            @Override public void onSuccess(CloudinaryUploader.Result r) {
                runOnUiThread(() -> {
                    setPosting(false);
                    // ✅ FIX: Cloudinary's own r.thumbnailUrl is just its
                    // auto-extracted video frame, which used to always win
                    // over a custom pick from the Reel Edit screen's
                    // Thumbnail tool. When forceCustomThumb is set, hold off
                    // saving a thumbnailUrl until the person's own pick has
                    // uploaded and can patch it in below instead.
                    String thumbUrl = ("video".equals(type) && !forceCustomThumb) ? r.thumbnailUrl : null;
                    // Photos used to get NO thumbnailUrl at all → viewer had nothing to blur-up from
                    // (black flash) and tray/highlight covers loaded the full-size file. Derive a
                    // real aspect-preserving 320px variant from the Cloudinary URL (no extra upload).
                    if ("image".equals(type)) thumbUrl = CloudinaryUploader.deriveLimitThumbUrl(r.secureUrl, STATUS_PHOTO_THUMB_PX);
                    if (!forceCustomThumb) VideoCompressor.safeDelete(thumbFile);
                    saveStatus(type, r.secureUrl, thumbUrl, txt, caption, uid, name, photo);
                    // FIX v25: If thumb was locally generated and Cloudinary didn't return one, upload separately
                    if ("video".equals(type) && thumbUrl == null && thumbFile != null && thumbFile.exists()) {
                        uploadThumbAndPatch(thumbFile, uid, r.secureUrl);
                    }
                });
            }
            @Override public void onError(String err) {
                pendingTextOverlayJson = null;
                runOnUiThread(() -> { setPosting(false); toast(err != null ? err : "Upload failed, try again"); });
            }
        });
    }
    private void uploadThumbAndPatch(java.io.File thumbFile, String uid, String mediaUrl) {
        Uri thumbUri = Uri.fromFile(thumbFile);
        CloudinaryUploader.upload(this, thumbUri, "callx/status/thumb", "image",
            new CloudinaryUploader.UploadCallback() {
                @Override public void onSuccess(CloudinaryUploader.Result r) {
                    VideoCompressor.safeDelete(thumbFile);
                    // FIX v25: Patch thumbnailUrl on status node — find the status by mediaUrl
                    FirebaseUtils.getStatusRef().child(uid)
                        .orderByChild("mediaUrl").equalTo(mediaUrl).limitToLast(1)
                        .addListenerForSingleValueEvent(new ValueEventListener() {
                            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                                for (DataSnapshot c : snap.getChildren())
                                    c.getRef().child("thumbnailUrl").setValue(r.secureUrl);
                            }
                            @Override public void onCancelled(@NonNull DatabaseError e) {}
                        });
                }
                @Override public void onError(String err) { VideoCompressor.safeDelete(thumbFile); }
            });
    }
    private void saveStatus(String type, String mediaUrl, String thumbUrl,
                            String txt, String caption, String uid, String name, String photo) {
        long now = System.currentTimeMillis();
        DatabaseReference ref = FirebaseUtils.getStatusRef().child(uid).push();
        StatusItem item       = new StatusItem();
        item.id               = ref.getKey();
        item.ownerUid         = uid;
        item.ownerName        = name;
        item.ownerPhoto       = photo;
        item.type             = type;
        item.text             = txt.isEmpty() ? null : txt;
        item.caption          = caption.isEmpty() ? null : caption;
        item.mediaUrl         = mediaUrl;
        item.thumbnailUrl     = thumbUrl;
        if ("image".equals(type) || "video".equals(type)) item.thumbHash = pendingThumbHash;
        pendingThumbHash = null; thumbHashGen++;
        if ("image".equals(type) && pendingMediaW > 0 && pendingMediaH > 0) {
            item.mediaWidth = pendingMediaW; item.mediaHeight = pendingMediaH;
        }
        pendingMediaW = 0; pendingMediaH = 0;
        item.bgColor          = String.format("#%08X", selectedBgColor);
        item.fontStyle        = selectedFontStyle;
        item.textColor        = String.format("#%08X", selectedTextColor);
        item.textAlign        = selectedTextAlign;
        item.privacy          = selectedPrivacy;
        applyLocationToItem(item);
        applyAudience(item);
        item.allowSharing     = allowSharing;
        item.stabilizerEnabled = stabilizerEnabled;
        item.ringColor        = selectedRingColor != null ? selectedRingColor : "";
        item.ringMode         = selectedRingMode  != null ? selectedRingMode  : "";
        item.expiryHours      = selectedExpiryHours;
        item.displayMs        = (pickedVideo == null && selectedDisplayMs != 5000) ? selectedDisplayMs : 0;
        item.timestamp        = now;
        item.expiresAt        = StatusCustomExpiryHelper.computeExpiresAt(selectedExpiryHours);
        item.deleted          = false;
        // ── v26: Attach interactive sticker JSON ──────────────────────────
        String stickersJson = buildStickersJson();
        if (!stickersJson.isEmpty()) {
            item.stickersJson = stickersJson;
        }
        if (makeTemplate) { String tj = buildTemplateJson(); if (tj != null) item.templateJson = tj; }
        if (templateMode && createTemplateMode) {   // v773: this status IS the template — exactly the json chosen on Create Template
            final String createdJson = getIntent().getStringExtra(EXTRA_TEMPLATE_JSON);
            if (createdJson != null && createdJson.length() <= com.callx.app.utils.StatusTemplateUses.MAX_JSON) item.templateJson = createdJson;
        } else if (templateMode) {
            item.templateFromUid  = getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_UID);
            item.templateFromId   = getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_ID);
            item.templateFromName = com.callx.app.utils.StatusTemplateUses.capName(getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_NAME));
            // v750: box geometry kept on the new status so viewers get the box-by-box reveal (does NOT make it a usable template)
            final String layout = getIntent().getStringExtra(EXTRA_TEMPLATE_JSON);
            if (layout != null && layout.length() <= com.callx.app.utils.StatusTemplateUses.MAX_LAYOUT_JSON) item.templateLayoutJson = layout;
        }
        // Mentions: uid resolution + notification are done server-side (functions: onStatusCreatedMentions),
        // which writes status/{owner}/{id}/mentionNames/{username} = uid. The client must not write them.
        // Link metadata
        if ("link".equals(type) && fetchedPreview != null) {
            item.linkUrl         = fetchedPreview.url;
            item.linkTitle       = fetchedPreview.title;
            item.linkDescription = fetchedPreview.description;
            item.linkImageUrl    = fetchedPreview.imageUrl;
            item.linkDomain      = fetchedPreview.domain;
        }
        // ── Scheduled post? Route to statusScheduled instead of going live now ──
        if (pendingScheduledAt > 0) {
            long scheduledAt = pendingScheduledAt;
            pendingScheduledAt = 0;
            item.scheduledAt = scheduledAt;
            item.timestamp   = scheduledAt;
            // Expiry must count down from the actual publish time, not from
            // "now" (composition time) — otherwise a status scheduled a day
            // out with a 24h expiry would already be dead on arrival.
            item.expiresAt = scheduledAt + (long) selectedExpiryHours * 3_600_000L;
            com.callx.app.repository.StatusRepository.getInstance(this)
                .scheduleStatus(item, scheduledAt, ok -> runOnUiThread(() -> {
                    if (ok) {
                        clearDraft();
                        String fmt = new java.text.SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
                            .format(new Date(scheduledAt));
                        toast(getString(R.string.ns_toast_status_scheduled_for, fmt));
                        finish();
                    } else {
                        setPosting(false);
                        toast(R.string.ns_toast_failed_to_schedule_status);
                    }
                }));
            return;
        }
        ref.setValue(item.toMap())
            .addOnSuccessListener(u -> {
                clearDraft();
                recordTemplateUse();
                StatusNotificationHelper.scheduleStatusExpiryReminder(this, item.id, item.expiresAt);
                toast(R.string.ns_toast_status_posted);
                warnUnresolvedMentions(item);
                finish();
            })
            .addOnFailureListener(e -> {
                setPosting(false);
                toast(getString(R.string.ns_toast_failed_to_post, e.getMessage()));
            });
    }
    // ── Batch post (attach-sheet multi-select) ─────────────────────────────
    // Posts each selected item from the attach-sheet as its own status entry
    // (same as WhatsApp posting several picked photos back-to-back), sharing
    // one caption + the screen's current privacy/expiry/close-friends
    // settings across all of them. Kept separate from post()/saveStatus()
    // above so the existing single-item flow (with its own txt/link/gif
    // handling and single finish()) is untouched.
    private java.util.List<Uri>    pendingBatchUris;
    private java.util.List<Boolean> pendingBatchIsVideo;
    private int    pendingBatchIndex;
    private String pendingBatchCaption;

    // BUG FIX (double upload): the layout-picker → edit → post chain reaches
    // postStatusBatch() from an ActivityResult callback. If Done/Send got
    // double-tapped upstream (StatusLayoutPickerActivity / MediaEditActivity —
    // now guarded there too) and the result still arrived twice, this used to
    // re-run the whole batch and upload the same edited photos a second time.
    // One NewStatusActivity screen only ever posts once, so a simple one-shot
    // guard is enough.
    private boolean batchUploadStarted = false;

    private void postStatusBatch(java.util.List<Uri> uris, java.util.List<Boolean> isVideoFlags, String caption) {
        if (uris == null || uris.isEmpty()) return;
        if (batchUploadStarted) return;
        batchUploadStarted  = true;
        pendingBatchUris    = uris;
        pendingBatchIsVideo = isVideoFlags;
        pendingBatchCaption = caption;
        pendingBatchIndex   = 0;
        postNextBatchItem();
    }

    private void postNextBatchItem() {
        if (pendingBatchUris == null || pendingBatchIndex >= pendingBatchUris.size()) {
            setPosting(false);
            if (pendingScheduledAt > 0) {
                String fmt = new java.text.SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
                    .format(new Date(pendingScheduledAt));
                toast(getString(R.string.ns_toast_statuses_scheduled_for, fmt));
                pendingScheduledAt = 0;
            } else {
                toast(R.string.ns_toast_status_posted);
            }
            finish();
            return;
        }
        setPosting(true);
        setHint("Posting " + (pendingBatchIndex + 1) + " of " + pendingBatchUris.size() + "…");
        Uri uri          = pendingBatchUris.get(pendingBatchIndex);
        boolean isVideo  = pendingBatchIsVideo.get(pendingBatchIndex);
        String uid       = FirebaseUtils.getCurrentUid();
        String name      = FirebaseUtils.getCurrentName();
        FirebaseUtils.getUserRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                String thumb = snap.child("thumbUrl").getValue(String.class);
                String full  = snap.child("photoUrl").getValue(String.class);
                String photo = (thumb != null && !thumb.isEmpty()) ? thumb : (full != null ? full : safePhoto());
                uploadBatchItem(uri, isVideo, pendingBatchCaption, uid, name, photo);
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {
                uploadBatchItem(uri, isVideo, pendingBatchCaption, uid, name, safePhoto());
            }
        });
    }

    private void uploadBatchItem(Uri uri, boolean isVideo, String caption, String uid, String name, String photo) {
        if (isVideo) {
            VideoQualityPreferences.Quality quality = new VideoQualityPreferences(this).getGlobalQuality();
            VideoCompressor.compress(this, uri, quality, new VideoCompressor.Callback() {
                @Override public void onProgress(int pct) { runOnUiThread(() -> setHint("Compressing video… " + pct + "%")); }
                @Override public void onSuccess(VideoCompressor.Result r) {
                    runOnUiThread(() -> setHint("Uploading video…"));
                    uploadBatchAndSave(Uri.fromFile(r.videoFile), "video", caption, uid, name, photo, r.thumbFile);
                }
                @Override public void onError(Exception e) {
                    runOnUiThread(() -> setHint("Uploading video…"));
                    uploadBatchAndSave(uri, "video", caption, uid, name, photo, null);
                }
            });
        } else {
            ImageCompressor.compress(this, uri, STATUS_PHOTO_HD, new ImageCompressor.Callback() {
                @Override public void onSuccess(ImageCompressor.Result r) {
                    pendingMediaW = r.fullWidth; pendingMediaH = r.fullHeight;
                    runOnUiThread(() -> setHint("Uploading image…"));
                    uploadBatchAndSave(Uri.fromFile(r.fullFile), "image", caption, uid, name, photo, r.thumbFile);
                }
                @Override public void onError(Exception e) {
                    pendingMediaW = 0; pendingMediaH = 0;
                    runOnUiThread(() -> setHint("Uploading image…"));
                    uploadBatchAndSave(uri, "image", caption, uid, name, photo, null);
                }
            });
        }
    }

    private void uploadBatchAndSave(Uri uri, String type, String caption, String uid, String name,
                                     String photo, java.io.File thumbFile) {
        String rt = "video".equals(type) ? "video" : "image";
        pendingThumbHash = null;
        final int hashGen = ++thumbHashGen; // a late result for an already-saved item must not leak into the next one
        StatusThumbHashHelper.computeAsync(this, uri, "video".equals(type), thumbFile,
                h -> { if (hashGen == thumbHashGen) pendingThumbHash = h; });
        CloudinaryUploader.upload(this, uri, "callx/status", rt, new CloudinaryUploader.UploadCallback() {
            @Override public void onSuccess(CloudinaryUploader.Result r) {
                runOnUiThread(() -> {
                    String thumbUrl = "video".equals(type) ? r.thumbnailUrl
                            : CloudinaryUploader.deriveLimitThumbUrl(r.secureUrl, STATUS_PHOTO_THUMB_PX);
                    if (thumbFile != null) VideoCompressor.safeDelete(thumbFile);
                    saveBatchStatus(type, r.secureUrl, thumbUrl, caption, uid, name, photo);
                });
            }
            @Override public void onError(String err) {
                runOnUiThread(() -> {
                    toast((err != null ? err : "Upload failed") + " — skipping item " + (pendingBatchIndex + 1));
                    pendingBatchIndex++;
                    postNextBatchItem();
                });
            }
        });
    }

    private void saveBatchStatus(String type, String mediaUrl, String thumbUrl, String caption,
                                  String uid, String name, String photo) {
        long now = System.currentTimeMillis();
        DatabaseReference ref = FirebaseUtils.getStatusRef().child(uid).push();
        StatusItem item     = new StatusItem();
        item.id             = ref.getKey();
        item.ownerUid       = uid;
        item.ownerName      = name;
        item.ownerPhoto     = photo;
        item.type           = type;
        item.text           = null;
        item.caption        = (caption == null || caption.isEmpty()) ? null : caption;
        item.mediaUrl       = mediaUrl;
        item.thumbnailUrl   = thumbUrl;
        if ("image".equals(type) || "video".equals(type)) item.thumbHash = pendingThumbHash;
        pendingThumbHash = null; thumbHashGen++;
        if ("image".equals(type) && pendingMediaW > 0 && pendingMediaH > 0) {
            item.mediaWidth = pendingMediaW; item.mediaHeight = pendingMediaH;
        }
        pendingMediaW = 0; pendingMediaH = 0;
        item.bgColor        = String.format("#%08X", selectedBgColor);
        item.fontStyle      = selectedFontStyle;
        item.textColor      = String.format("#%08X", selectedTextColor);
        item.textAlign      = selectedTextAlign;
        item.privacy        = selectedPrivacy;
        applyLocationToItem(item);
        applyAudience(item);
        item.allowSharing   = allowSharing;
        item.stabilizerEnabled = stabilizerEnabled;
        item.ringColor      = selectedRingColor != null ? selectedRingColor : "";
        item.ringMode       = selectedRingMode  != null ? selectedRingMode  : "";
        item.expiryHours    = selectedExpiryHours;
        item.displayMs      = (!"video".equals(type) && selectedDisplayMs != 5000) ? selectedDisplayMs : 0; // photos only
        item.timestamp      = now;
        item.expiresAt      = StatusCustomExpiryHelper.computeExpiresAt(selectedExpiryHours);
        item.deleted        = false;
        // ── v26: Attach interactive sticker JSON (was missing — batch-posted
        // statuses never carried stickersJson, so the viewer's audio-name
        // ticker under the owner name never rendered for these items) ──────
        String stickersJson = buildStickersJson();
        if (!stickersJson.isEmpty()) {
            item.stickersJson = stickersJson;
        }
        if (makeTemplate) { String tj = buildTemplateJson(); if (tj != null) item.templateJson = tj; }
        if (templateMode && createTemplateMode) {   // v773: this status IS the template — exactly the json chosen on Create Template
            final String createdJson = getIntent().getStringExtra(EXTRA_TEMPLATE_JSON);
            if (createdJson != null && createdJson.length() <= com.callx.app.utils.StatusTemplateUses.MAX_JSON) item.templateJson = createdJson;
        } else if (templateMode) {
            item.templateFromUid  = getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_UID);
            item.templateFromId   = getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_ID);
            item.templateFromName = com.callx.app.utils.StatusTemplateUses.capName(getIntent().getStringExtra(EXTRA_TEMPLATE_FROM_NAME));
            // v750: box geometry kept on the new status so viewers get the box-by-box reveal (does NOT make it a usable template)
            final String layout = getIntent().getStringExtra(EXTRA_TEMPLATE_JSON);
            if (layout != null && layout.length() <= com.callx.app.utils.StatusTemplateUses.MAX_LAYOUT_JSON) item.templateLayoutJson = layout;
        }
        // ── Scheduled post? Route to statusScheduled instead of going live now ──
        if (pendingScheduledAt > 0) {
            long scheduledAt = pendingScheduledAt;
            item.scheduledAt = scheduledAt;
            item.timestamp   = scheduledAt;
            item.expiresAt   = scheduledAt + (long) selectedExpiryHours * 3_600_000L;
            com.callx.app.repository.StatusRepository.getInstance(this)
                .scheduleStatus(item, scheduledAt, ok -> runOnUiThread(() -> {
                    pendingBatchIndex++;
                    if (!ok) toast(getString(R.string.ns_toast_failed_to_schedule_item, pendingBatchIndex));
                    postNextBatchItem();
                }));
            return;
        }
        ref.setValue(item.toMap())
            .addOnSuccessListener(u -> {
                StatusNotificationHelper.scheduleStatusExpiryReminder(this, item.id, item.expiresAt);
                warnUnresolvedMentions(item);
                pendingBatchIndex++;
                postNextBatchItem();
            })
            .addOnFailureListener(e -> {
                toast(getString(R.string.ns_toast_failed_to_post_item, (pendingBatchIndex + 1), e.getMessage()));
                pendingBatchIndex++;
                postNextBatchItem();
            });
    }

    // ── Scheduling ────────────────────────────────────────────────────────

    /**
     * Long-press on "Post" → pick a future date, then a time → stash it in
     * pendingScheduledAt and run the normal post() flow, which now detects
     * the pending schedule and routes the write to statusScheduled instead
     * of the live status tree (see saveStatus()/saveBatchStatus()).
     */
    private void showScheduleDialog() {
        Calendar now = Calendar.getInstance();
        Calendar picked = Calendar.getInstance();

        android.app.DatePickerDialog dateDialog = new android.app.DatePickerDialog(
            this,
            (view, year, month, dayOfMonth) -> {
                picked.set(Calendar.YEAR, year);
                picked.set(Calendar.MONTH, month);
                picked.set(Calendar.DAY_OF_MONTH, dayOfMonth);

                android.app.TimePickerDialog timeDialog = new android.app.TimePickerDialog(
                    this,
                    (timeView, hourOfDay, minute) -> {
                        picked.set(Calendar.HOUR_OF_DAY, hourOfDay);
                        picked.set(Calendar.MINUTE, minute);
                        picked.set(Calendar.SECOND, 0);
                        picked.set(Calendar.MILLISECOND, 0);

                        if (picked.getTimeInMillis() <= System.currentTimeMillis()) {
                            toast(R.string.ns_toast_pick_a_time_in_the);
                            return;
                        }
                        pendingScheduledAt = picked.getTimeInMillis();
                        String fmt = new java.text.SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
                            .format(new Date(pendingScheduledAt));
                        toast(getString(R.string.ns_toast_will_be_scheduled_for, fmt));
                        post();
                    },
                    now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), false);
                timeDialog.show();
            },
            now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH));
        dateDialog.getDatePicker().setMinDate(System.currentTimeMillis() - 1000);
        dateDialog.show();
    }

    // ── UI helpers ────────────────────────────────────────────────────────
    private void setPosting(boolean posting) {
        if (posting) stopMusicPreview(); // (6a) upload started — preview has done its job
        binding.btnPost.setEnabled(!posting);
        binding.btnPost.setText(posting ? "Posting…" : "Post");
        if (binding.uploadProgress != null)
            binding.uploadProgress.setVisibility(posting ? View.VISIBLE : View.GONE);
    }
    private void setHint(String hint) {
        if (binding.tvUploadHint != null) binding.tvUploadHint.setText(hint);
    }

    @Override
    public void onBackPressed() {
        if (wizardStep > 0) {
            showWizardStep(wizardStep - 1);
            return;
        }
        super.onBackPressed();
    }
    private String safePhoto() {
        try { com.google.firebase.auth.FirebaseUser u = com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser(); if (u != null && u.getPhotoUrl() != null) return u.getPhotoUrl().toString(); return ""; } catch (Exception e) { return ""; }
    }
    private String safeUid() {
        try { return FirebaseUtils.getCurrentUid(); } catch (Exception e) { return null; }
    }
    private void toast(String msg) { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); }
    private void toast(int resId) { Toast.makeText(this, resId, Toast.LENGTH_SHORT).show(); }

    @Override
    protected void onDestroy() {
        if (activeStepRingSpin != null) activeStepRingSpin.cancel();
        for (android.animation.ObjectAnimator a : slotPulse.values()) a.cancel();
        slotPulse.clear();
        tplCancel.set(true);   // v768: stop a running video compose
        if (tplExec != null) { tplExec.shutdownNow(); tplExec = null; } // v751
        if (isFinishing()) deleteTplVideoCache();      // v768
        stopMusicPreview(); // (6a) release MediaPlayer + audio focus
        stopVideoPreview(); // v589: release the editor's VideoView player
        if (statusAttachPool != null) { statusAttachPool.release(); statusAttachPool = null; }
        super.onDestroy();
    }
}