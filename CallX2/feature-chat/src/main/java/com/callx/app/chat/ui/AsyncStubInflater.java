package com.callx.app.chat.ui;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewStub;

import androidx.asynclayoutinflater.appcompat.AsyncAppCompatFactory;
import androidx.asynclayoutinflater.view.AsyncLayoutInflater;

/**
 * v1388: inflates a ViewStub's layout on a BACKGROUND thread and swaps the result in place of the stub.
 *
 * Before: the idle prewarm of the recording bar / record-lock card called {@code ViewStub.inflate()} on the main
 * thread, so every chat open (for anyone who ever recorded a voice note, and for every group open) paid a
 * ~35-node layout inflate + custom-view constructors on the UI thread, right after the first frame.
 * Now the main thread only does the cheap {@code addView} swap.
 *
 * The swap replicates what ViewStub does itself (same index, same LayoutParams, inflatedId applied BEFORE addView
 * so parents that watch onViewAdded() - e.g. ChatInputBarContainer - still recognise the child). The view is
 * added GONE.
 *
 * Race safety (all on the main thread): if the synchronous path ({@code stub.inflate()}) ran first, the stub has no
 * parent any more and the async result is simply dropped. If inflating off-thread fails, AsyncLayoutInflater
 * retries on the UI thread; a null view is ignored and the normal lazy path still works on first use.
 */
public final class AsyncStubInflater {

    public interface Callback { void onInflated(View inflated); }

    private AsyncStubInflater() { }

    public static void inflateInto(final Activity activity, final ViewStub stub, final Callback cb) {
        if (activity == null || stub == null) return;
        final ViewGroup parent = stub.getParent() instanceof ViewGroup ? (ViewGroup) stub.getParent() : null;
        final int layoutRes = stub.getLayoutResource();
        if (parent == null || layoutRes == 0) return;
        try {
            new AsyncLayoutInflater(activity, new AsyncAppCompatFactory()).inflate(layoutRes, parent,
                    (view, resid, p) -> {
                        if (view == null || activity.isFinishing() || activity.isDestroyed()) return;
                        if (stub.getParent() != parent) return;   // the synchronous path already inflated it
                        swap(stub, parent, view);
                        if (cb != null) cb.onInflated(view);
                    });
        } catch (Throwable ignored) {
            // best effort: first use falls back to the normal synchronous ViewStub.inflate()
        }
    }

    private static void swap(ViewStub stub, ViewGroup parent, View view) {
        final int index = parent.indexOfChild(stub);
        final int inflatedId = stub.getInflatedId();
        if (inflatedId != View.NO_ID) view.setId(inflatedId);
        view.setVisibility(View.GONE);
        final ViewGroup.LayoutParams lp = stub.getLayoutParams();
        parent.removeViewInLayout(stub);
        if (lp != null) parent.addView(view, index, lp);
        else parent.addView(view, index);
    }
}
