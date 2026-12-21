/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

/**
 * Modern ClipboardManager helper compiled against android-34.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 11.
 */
public final class ClipboardModern {

    private ClipboardModern() {}

    public static String getText(Context ctx) {
        if (ctx == null) return null;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return null;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0) return null;
            CharSequence cs = clip.getItemAt(0).coerceToText(ctx);
            return cs != null ? cs.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean setText(Context ctx, String text) {
        if (ctx == null) return false;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return false;
            cm.setPrimaryClip(ClipData.newPlainText("ReteSpice", text == null ? "" : text));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
