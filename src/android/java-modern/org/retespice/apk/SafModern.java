/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Storage Access Framework helper compiled against android-34.
 * Floor code must call this only behind Build.VERSION.SDK_INT >= 19.
 */
public final class SafModern {

    private SafModern() {}

    /** Shows noPicker on a device without a file picker, such as some TV boxes. */
    public static void launchOpenDocument(Activity activity, int requestCode, String mimeType, String noPicker) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType == null ? "*/*" : mimeType);
        try {
            activity.startActivityForResult(intent, requestCode);
        } catch (ActivityNotFoundException ex) {
            Toast.makeText(activity, noPicker, Toast.LENGTH_LONG).show();
        }
    }

    public static String queryDisplayName(Context context, Intent data) {
        if (context == null || data == null || data.getData() == null) {
            return "upload.bin";
        }
        Uri uri = data.getData();
        Cursor c = null;
        try {
            c = context.getContentResolver().query(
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
        } catch (RuntimeException ex) {
            Log.w("ReteSpice", "file name not told: " + ex); // the URI has one too
        } finally {
            if (c != null) {
                c.close();
            }
        }
        String seg = uri.getLastPathSegment();
        if (seg != null && seg.trim().length() > 0) return seg;
        return "upload.bin";
    }

    /** Size of the document, or -1 when its provider does not tell. */
    public static long querySize(Context context, Intent data) {
        if (context == null || data == null || data.getData() == null) return -1L;
        Cursor c = null;
        try {
            c = context.getContentResolver().query(
                    data.getData(), new String[] { OpenableColumns.SIZE }, null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (RuntimeException ignored) {
            /* the provider has no such column */
        } finally {
            if (c != null) c.close();
        }
        return -1L;
    }

    public static InputStream open(Context context, Intent data) throws IOException {
        if (context == null || data == null || data.getData() == null) {
            throw new IOException("No document selected.");
        }
        InputStream in = context.getContentResolver().openInputStream(data.getData());
        if (in == null) throw new IOException("Cannot open selected document.");
        return in;
    }

    public static byte[] readUriBytes(Context context, Intent data, int maxBytes) throws IOException {
        InputStream in = open(context, data);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n = in.read(buf); n >= 0; n = in.read(buf)) {
                if (out.size() + n > maxBytes) {
                    throw new IOException("Selected file exceeds " + maxBytes + " bytes.");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }
}
