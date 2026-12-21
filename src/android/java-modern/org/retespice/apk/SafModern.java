/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Storage Access Framework helper compiled against android-34.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 19.
 */
public final class SafModern {

    private SafModern() {}

    public static void launchOpenDocument(Activity activity, int requestCode, String mimeType) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType == null ? "*/*" : mimeType);
        activity.startActivityForResult(intent, requestCode);
    }

    public static String queryDisplayName(Activity activity, Intent data) {
        if (activity == null || data == null || data.getData() == null) {
            return "upload.bin";
        }
        Uri uri = data.getData();
        Cursor c = null;
        try {
            c = activity.getContentResolver().query(
                    uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = c.getString(idx);
                    if (name != null && name.trim().length() > 0) {
                        return name;
                    }
                }
            }
        } catch (Throwable ignored) {
            /* fall back to URI segment */
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
        String seg = uri.getLastPathSegment();
        if (seg != null && seg.trim().length() > 0) return seg;
        return "upload.bin";
    }

    public static byte[] readUriBytes(Activity activity, Intent data, int maxBytes) throws IOException {
        if (activity == null || data == null || data.getData() == null) {
            throw new IOException("No document selected.");
        }
        Uri uri = data.getData();
        ContentResolver cr = activity.getContentResolver();
        InputStream in = null;
        try {
            in = cr.openInputStream(uri);
            if (in == null) {
                throw new IOException("Cannot open selected document.");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Selected file exceeds " + maxBytes + " bytes.");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            if (in != null) {
                try { in.close(); } catch (IOException ignored) {}
            }
        }
    }
}
