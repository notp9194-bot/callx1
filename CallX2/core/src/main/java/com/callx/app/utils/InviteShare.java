package com.callx.app.utils;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import com.callx.app.models.Message;

/**
 * Group / channel invite shared into a chat (type "invite_share"). Reuses the contact card's fields, so there is
 * no DB migration and no new layout: contactName = title, contactPhone = subtitle, contactPhotoUrl = icon,
 * text = invite link. Everything shown is a snapshot taken at send time, so binding needs no lookup.
 */
public final class InviteShare {
    private InviteShare() {}

    public static final String TYPE = "invite_share";
    public static final String EXTRA_NAME = "forwardInviteName";
    public static final String EXTRA_SUB  = "forwardInviteSub";
    public static final String EXTRA_ICON = "forwardInviteIcon";
    public static final String EXTRA_PHONE2 = "forwardContactPhone2";

    public static boolean isChannelLink(String link) {
        return link != null && link.contains("/channel/");
    }

    public static String buttonText(String link) {
        return isChannelLink(link) ? "View Channel" : "Join Group";
    }

    public static String preview(String link) {
        return isChannelLink(link) ? "📢 Channel invite" : "👥 Group invite";
    }

    /** "1 follower", "950 followers", "12.3K followers". Built once, at share time. */
    public static String countLabel(long n, String noun) {
        String count;
        if (n < 1000) count = String.valueOf(n);
        else {
            boolean millions = n >= 1_000_000;
            long tenths = n / (millions ? 100_000 : 100);   // truncates, never rounds up
            count = (tenths / 10) + (tenths % 10 == 0 ? "" : "." + (tenths % 10)) + (millions ? "M" : "K");
        }
        return count + " " + noun + (n == 1 ? "" : "s");
    }

    /** "Send in a CallX chat" or the old system share sheet. */
    public static void chooser(Context ctx, String name, String sub, String icon, String link, Runnable external) {
        new AlertDialog.Builder(ctx)
                .setItems(new CharSequence[]{"Send in CallX chat", "Share to other apps"}, (d, which) -> {
                    if (which != 0) { external.run(); return; }
                    Intent i = new Intent().setClassName(ctx, "com.callx.app.activities.ContactsActivity");
                    i.putExtra("forwardType", TYPE);
                    i.putExtra("forwardText", link);
                    i.putExtra(EXTRA_NAME, name);
                    i.putExtra(EXTRA_SUB, sub);
                    i.putExtra(EXTRA_ICON, icon);
                    ctx.startActivity(i);
                })
                .show();
    }

    /** Forwarding an existing card: carry its snapshot along. */
    public static void putExtras(Intent i, Message m) {
        final boolean contact = "contact".equals(m.type);   // same three fields, plus a second number
        if (!TYPE.equals(m.type) && !contact) return;
        if (contact) i.putExtra(EXTRA_PHONE2, m.contactPhone2);
        i.putExtra(EXTRA_NAME, m.contactName);
        i.putExtra(EXTRA_SUB, m.contactPhone);
        i.putExtra(EXTRA_ICON, m.contactPhotoUrl);
    }

    /** Fills an outgoing message from the forward extras. */
    public static void apply(Message m, Intent i) {
        final boolean contact = "contact".equals(i.getStringExtra("forwardType"));
        m.type = contact ? "contact" : TYPE;
        if (contact) m.contactPhone2 = i.getStringExtra(EXTRA_PHONE2);
        m.text = i.getStringExtra("forwardText");
        m.contactName = i.getStringExtra(EXTRA_NAME);
        m.contactPhone = i.getStringExtra(EXTRA_SUB);
        m.contactPhotoUrl = i.getStringExtra(EXTRA_ICON);
    }

    /** Card button. The component is always explicit, so a crafted link cannot open anything else. */
    public static void open(Context ctx, String link) {
        if (link == null) return;
        Uri uri = Uri.parse(link);
        Intent i = new Intent(Intent.ACTION_VIEW, uri);
        if (link.contains("/channel/join/")) {
            i.setClassName(ctx, "com.callx.app.channel.ChannelJoinActivity");
        } else if (isChannelLink(link)) {
            i.setClassName(ctx, "com.callx.app.channel.ChannelViewerActivity");
            i.putExtra("channelId", uri.getLastPathSegment());
        } else if (link.contains("/join/")) {
            i.setClassName(ctx, "com.callx.app.activities.JoinGroupActivity");
        } else {
            return;
        }
        try {
            ctx.startActivity(i);
        } catch (RuntimeException e) {
            Toast.makeText(ctx, "Link open nahi hua", Toast.LENGTH_SHORT).show();
        }
    }
}
