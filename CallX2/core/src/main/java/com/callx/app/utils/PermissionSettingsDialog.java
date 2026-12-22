package com.callx.app.utils;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import androidx.core.app.ActivityCompat;

/** v1520: a denied permission the system will no longer ask for -> offer the app's Settings page. */
public final class PermissionSettingsDialog {
    private PermissionSettingsDialog() {}

    public static boolean showIfBlocked(Activity activity, String permission, String what) {
        return showIfBlocked(activity, permission, what, null);
    }

    /** @param onClose runs when the dialog goes away (used by screens that close without the permission).
     *  @return true if the dialog was shown. */
    public static boolean showIfBlocked(Activity activity, String permission, String what, Runnable onClose) {
        if (activity.isFinishing() || ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)) return false;
        new androidx.appcompat.app.AlertDialog.Builder(activity)
                .setTitle(what + " permission needed")
                .setMessage("Allow " + what + " access from Settings to use this.")
                .setNegativeButton("Not now", null)
                .setPositiveButton("Open Settings", (d, w) -> {
                    try {
                        activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", activity.getPackageName(), null)));
                    } catch (Exception ignored) { }
                })
                .setOnDismissListener(d -> { if (onClose != null) onClose.run(); })
                .show();
        return true;
    }
}
