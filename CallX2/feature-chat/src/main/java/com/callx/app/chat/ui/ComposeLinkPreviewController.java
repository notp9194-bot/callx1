package com.callx.app.chat.ui;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import com.bumptech.glide.Glide;
import com.callx.app.utils.LinkPreviewFetcher;

/**
 * ComposeLinkPreviewController — WhatsApp/Telegram-style "type karte hi
 * preview" card jo message input bar ke upar dikhta hai, send se pehle.
 *
 * Reuses the same {@link LinkPreviewFetcher} (cache + in-flight dedup)
 * that already powers sent-message bubble previews, so a URL the user
 * just typed and one already sent share the same cache entry.
 *
 * Behavior:
 *   • URL type hote hi {@value #DEBOUNCE_MS}ms debounce ke baad fetch()
 *     trigger hota hai — har keystroke pe HTTP call nahi jaati.
 *   • Fetch complete hone tak agar text/URL badal gaya, stale result
 *     drop kar diya jata hai (extra check via still-current URL match).
 *   • Cross (dismiss) button dabane par card hide ho jata hai, aur
 *     wahi URL dobara nahi dikhta jab tak text me badlaav na ho.
 *   • Text se URL hat jaye to card khud hide ho jata hai.
 */
public class ComposeLinkPreviewController {

    private static final long DEBOUNCE_MS = 400;

    private final EditText editText;
    private final View barRoot;
    private final ImageView thumb;
    private final TextView domainView;
    private final TextView titleView;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable pendingFetch = null;

    private String shownUrl = null;      // URL jiska card currently visible hai
    private String dismissedUrl = null;  // URL jise user ne manually band kiya

    public ComposeLinkPreviewController(EditText editText, View barRoot, ImageView thumb,
                                         TextView domainView, TextView titleView,
                                         ImageButton cancelButton) {
        this.editText = editText;
        this.barRoot = barRoot;
        this.thumb = thumb;
        this.domainView = domainView;
        this.titleView = titleView;

        cancelButton.setOnClickListener(v -> {
            dismissedUrl = shownUrl;
            hide();
        });
    }

    /** v958: allocation-free entry — only copies to a String once the text actually looks URL-ish. */
    public void onTextChanged(CharSequence text) {
        onTextChanged(text, text != null && mayContainUrl(text));
    }

    /**
     * PERF: caller already knows where the earliest "http" is (incremental tracker). Only the URL itself is
     * copied — never the whole field — and no regex runs (hand matcher equal to LinkPreviewFetcher's pattern).
     */
    public void onTextChanged(CharSequence text, int urlSignalIdx) {
        if (text == null || urlSignalIdx < 0) {
            onTextChanged(text, false);
            return;
        }
        handleUrl(findFirstUrl(text, urlSignalIdx));
    }

    /** PERF: caller already ran mayContainUrl() for this frame — don't scan the whole field a second time. */
    public void onTextChanged(CharSequence text, boolean urlPossible) {
        if (text == null || !urlPossible) {
            if (pendingFetch != null) {
                handler.removeCallbacks(pendingFetch);
                pendingFetch = null;
            }
            dismissedUrl = null;
            hide();
            return;
        }
        handleUrl(findFirstUrl(text, indexOfUrlSignal(text, 0, text.length())));
    }

    /** Call this from the message EditText's TextWatcher on every change. */
    public void onTextChanged(String text) {
        // Cheap gate before extractFirstUrl(): most chat input does not
        // contain a URL at all. Avoid parser work, allocations, and preview
        // state churn until the text has at least one URL-shaped signal.
        if (!mayContainUrl(text)) {
            if (pendingFetch != null) {
                handler.removeCallbacks(pendingFetch);
                pendingFetch = null;
            }
            dismissedUrl = null;
            hide();
            return;
        }
        handleUrl(findFirstUrl(text, indexOfUrlSignal(text, 0, text.length())));
    }

    /**
     * Leftmost match of LinkPreviewFetcher's URL_PATTERN ("https?://" + one or more URL chars, greedy,
     * case-insensitive scheme) starting the search at a known "http" index. Returns just the URL (small copy)
     * or null. Any match must start at an "http", so trying signal positions in order equals regex find().
     */
    public static String findFirstUrl(CharSequence t, int signalIdx) {
        if (t == null) return null;
        final int n = t.length();
        int i = signalIdx;
        while (i >= 0) {
            int j = i + 4;                                            // after "http"
            if (j < n && (t.charAt(j) | 0x20) == 's') j++;
            if (j + 2 < n && t.charAt(j) == ':' && t.charAt(j + 1) == '/' && t.charAt(j + 2) == '/') {
                int k = j + 3;
                final int bodyStart = k;
                while (k < n && isUrlChar(t.charAt(k))) k++;
                if (k > bodyStart) return t.subSequence(i, k).toString();
            }
            i = indexOfUrlSignal(t, i + 1, n);
        }
        return null;
    }

    /** [\w\-._~:/?#\[\]@!$&'()*+,;=%] — \w is ASCII [A-Za-z0-9_] (no UNICODE_CHARACTER_CLASS). */
    private static boolean isUrlChar(char c) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) return true;
        switch (c) {
            case '_': case '-': case '.': case '~': case ':': case '/': case '?': case '#':
            case '[': case ']': case '@': case '!': case '$': case '&': case '\'':
            case '(': case ')': case '*': case '+': case ',': case ';': case '=': case '%':
                return true;
            default:
                return false;
        }
    }

    private void handleUrl(String url) {
        if (pendingFetch != null) {
            handler.removeCallbacks(pendingFetch);
            pendingFetch = null;
        }

        if (url == null) {
            dismissedUrl = null;
            hide();
            return;
        }
        if (url.equals(dismissedUrl)) return; // user ne isi URL ko dismiss kiya tha
        if (url.equals(shownUrl)) return;      // already dikha hua hai

        // Cache hit ho to turant dikhao, koi debounce/network wait nahi.
        LinkPreviewFetcher.Result cached = LinkPreviewFetcher.peek(url);
        if (cached != null) {
            bind(url, cached);
            return;
        }

        pendingFetch = () -> LinkPreviewFetcher.fetch(url, new LinkPreviewFetcher.Callback() {
            @Override public void onResult(LinkPreviewFetcher.Result result) {
                if (!isStillCurrent(url)) return; // user tab tak type/delete kar chuka hai
                bind(url, result);
            }
            @Override public void onError(String failedUrl) { /* silently ignore — no card */ }
        });
        handler.postDelayed(pendingFetch, DEBOUNCE_MS);
    }

    /**
     * Allocation-free prefilter for compose-time URL detection. This is
     * deliberately broader than the real parser: false positives are cheap,
     * while calling the parser for ordinary prose on every keystroke is not.
     */
    public static boolean mayContainUrl(CharSequence text) {
        if (text == null) return false;
        return indexOfUrlSignal(text, 0, text.length()) >= 0;
    }

    /**
     * First "http" (any case) starting in [from, to), or -1. LinkPreviewFetcher.extractFirstUrl() only ever matches
     * text containing "http", so '.' / "www" are not signals: a normal sentence with a full stop no longer turns
     * on the per-frame toString() + URL parse.
     */
    public static int indexOfUrlSignal(CharSequence text, int from, int to) {
        final int n = text.length();
        if (from < 0) from = 0;
        if (to > n - 3) to = n - 3;
        for (int i = from; i < to; i++) {
            final char c = text.charAt(i);
            if ((c == 'h' || c == 'H')
                    && (text.charAt(i + 1) | 0x20) == 't'
                    && (text.charAt(i + 2) | 0x20) == 't'
                    && (text.charAt(i + 3) | 0x20) == 'p') return i;
        }
        return -1;
    }

    private static boolean containsIgnoreCase(CharSequence text, String needle) {
        int lastStart = text.length() - needle.length();
        for (int start = 0; start <= lastStart; start++) {
            boolean match = true;
            for (int i = 0; i < needle.length(); i++) {
                char c = text.charAt(start + i);
                char expected = needle.charAt(i);
                if (c == expected) continue;
                if (Character.toLowerCase(c) != expected) {
                    match = false;
                    break;
                }
            }
            if (match) return true;
        }
        return false;
    }

    /** Clears all state — call on send / clearReply-equivalent reset. */
    public void reset() {
        if (pendingFetch != null) {
            handler.removeCallbacks(pendingFetch);
            pendingFetch = null;
        }
        shownUrl = null;
        dismissedUrl = null;
        hide();
    }

    /** URL jiska preview abhi dikh raha hai, ya null. */
    public String getShownUrl() {
        return shownUrl;
    }

    private boolean isStillCurrent(String url) {
        CharSequence current = editText.getText();
        if (current == null) return false;
        final int sig = indexOfUrlSignal(current, 0, current.length());
        if (sig < 0) return false;
        String currentUrl = findFirstUrl(current, sig);
        return url.equals(currentUrl);
    }

    private void bind(String url, LinkPreviewFetcher.Result result) {
        shownUrl = url;
        com.callx.app.conversation.LinkThumbInline.prepare(editText.getContext(), result.imageUrl);
        domainView.setText(result.domain != null ? result.domain.toUpperCase(java.util.Locale.getDefault()) : "");
        titleView.setText(result.title != null ? result.title : url);

        if (result.imageUrl != null && !result.imageUrl.isEmpty()) {
            thumb.setVisibility(View.VISIBLE);
            Glide.with(editText.getContext())
                    .load(result.imageUrl)
                    .centerCrop()
                    .override(720, 720)
                    .into(thumb);
        } else {
            thumb.setVisibility(View.GONE);
        }

        barRoot.setVisibility(View.VISIBLE);
    }

    private void hide() {
        shownUrl = null;
        barRoot.setVisibility(View.GONE);
    }
}
