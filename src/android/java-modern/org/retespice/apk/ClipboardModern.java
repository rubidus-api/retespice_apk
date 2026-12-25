/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;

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

    public static boolean setText(Context ctx, String text) { return setText(ctx, text, false); }

    /** @param secret keeps the text out of the preview that Android shows after copying (API 33) */
    public static boolean setText(Context ctx, String text, boolean secret) {
        if (ctx == null) return false;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return false;
            ClipData clip = ClipData.newPlainText("ReteSpice", text == null ? "" : text);
            if (secret && Build.VERSION.SDK_INT >= 24) {
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
            }
            cm.setPrimaryClip(clip);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
