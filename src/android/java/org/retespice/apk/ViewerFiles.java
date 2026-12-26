/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedList;

/** Files and clipboard text between the device and the guest, with the questions they need. UI thread. */
final class ViewerFiles {

    private static final int REQ_UPLOAD_FILE = 3001;
    private static final int MAX_UPLOAD_BYTES = 16 * 1024 * 1024;

    private static final class FileOffer {
        final int id;
        final String name;
        final long size;
        FileOffer(int id, String name, long size) { this.id = id; this.name = name; this.size = size; }
    }

    private final Activity act;
    private final SpiceSession session;
    private final Handler handler;
    private final LinkedList<FileOffer> offers = new LinkedList<FileOffer>();
    private AlertDialog offerDialog;
    private boolean closed;

    ViewerFiles(Activity act, SpiceSession session, Handler handler) {
        this.act = act;
        this.session = session;
        this.handler = handler;
    }

    void close() {
        closed = true;
        if (offerDialog == null) return;
        AlertDialog open = offerDialog;
        offerDialog = null;
        open.dismiss();
    }

    // ------------------------------------------------------------------ files from the guest

    void offer(int id, String name, long size) {
        offers.addLast(new FileOffer(id, name, size));
        showNextOffer();
    }

    /** One question at a time; leaving it with Back refuses the file. */
    private void showNextOffer() {
        if (offerDialog != null || offers.isEmpty() || closed || act.isFinishing()) return;
        final FileOffer o = offers.removeFirst();
        final boolean[] accepted = new boolean[1];
        offerDialog = new AlertDialog.Builder(act)
                .setTitle(R.string.dlg_incoming_file_title)
                .setMessage(act.getString(R.string.dlg_incoming_file_msg_fmt, o.name, o.size))
                .setNegativeButton(R.string.btn_reject, null)
                .setPositiveButton(R.string.btn_accept, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { accepted[0] = true; }
                })
                .create();
        offerDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                if (offerDialog == null) return; // the screen goes away; the next one asks again
                offerDialog = null;
                session.respondIncomingDownload(o.id, accepted[0]);
                showNextOffer();
            }
        });
        offerDialog.show();
    }

    // ------------------------------------------------------------------ clipboard

    @SuppressWarnings("deprecation")
    private String readClipboard() {
        if (Build.VERSION.SDK_INT >= 11) {
            return ClipboardModern.getText(act);
        }
        android.text.ClipboardManager cm =
                (android.text.ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || cm.getText() == null) return null;
        return cm.getText().toString();
    }

    @SuppressWarnings("deprecation")
    void writeClipboard(String text) {
        if (Build.VERSION.SDK_INT >= 11) {
            if (!ClipboardModern.setText(act, text)) {
                Toast.makeText(act, act.getString(R.string.toast_clipboard_unavailable), Toast.LENGTH_SHORT).show();
            }
            return;
        }
        android.text.ClipboardManager cm =
                (android.text.ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setText(text == null ? "" : text);
        }
    }

    void pushClipboard() {
        if (!session.isAgentConnected()) {
            Toast.makeText(act, act.getString(R.string.toast_agent_required), Toast.LENGTH_SHORT).show();
            return;
        }
        String mode = session.settings.clipboardMode;
        if ("off".equals(mode) || "guest_to_host".equals(mode)) {
            Toast.makeText(act, act.getString(R.string.toast_clip_blocked), Toast.LENGTH_SHORT).show();
            return;
        }
        String txt = readClipboard();
        if (txt == null || txt.length() == 0) {
            Toast.makeText(act, act.getString(R.string.toast_clip_empty), Toast.LENGTH_SHORT).show();
            return;
        }
        if (session.pushHostClipboardText(txt)) {
            Toast.makeText(act, act.getString(R.string.toast_clip_sent), Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------ files to the guest

    void pickUpload() {
        if (!session.isAgentConnected() || !session.settings.fileXferEnabled) {
            Toast.makeText(act, act.getString(R.string.toast_upload_blocked), Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 19) {
            SafModern.launchOpenDocument(act, REQ_UPLOAD_FILE, "*/*", act.getString(R.string.toast_no_file_picker));
        } else {
            Toast.makeText(act, act.getString(R.string.toast_upload_legacy), Toast.LENGTH_SHORT).show();
        }
    }

    void picked(int requestCode, Intent data) {
        if (requestCode == REQ_UPLOAD_FILE && Build.VERSION.SDK_INT >= 19) {
            session.uploadFile(new DocumentUpload(act.getApplicationContext(), handler, data));
        }
    }

    /** The document the user picked. All of it but the messages runs on the upload thread. */
    private static final class DocumentUpload implements SpiceSession.UploadSource {
        private final Context app; /* not the activity: an upload can outlive it */
        private final Handler handler;
        private final Intent data;
        private byte[] whole; /* only when the provider does not tell the size */

        DocumentUpload(Context app, Handler handler, Intent data) {
            this.app = app;
            this.handler = handler;
            this.data = data;
        }

        @Override public String name() { return SafModern.queryDisplayName(app, data); }

        @Override public long size() throws IOException {
            long size = SafModern.querySize(app, data);
            if (size < 0L) {
                whole = SafModern.readUriBytes(app, data, MAX_UPLOAD_BYTES);
                size = whole.length;
            }
            if (size > MAX_UPLOAD_BYTES) {
                throw new IOException(app.getString(R.string.upload_too_large_fmt, MAX_UPLOAD_BYTES >> 20));
            }
            return size;
        }

        @Override public InputStream open() throws IOException {
            return whole != null ? new ByteArrayInputStream(whole) : SafModern.open(app, data);
        }

        @Override public void onStarted(String name) {
            say(app.getString(R.string.toast_upload_started_fmt, name));
        }

        @Override public void onRefused(Exception cause) {
            say(cause == null ? app.getString(R.string.toast_upload_blocked)
                    : app.getString(R.string.toast_file_read_error_fmt, cause.getMessage()));
        }

        private void say(final String text) {
            handler.post(new Runnable() {
                @Override public void run() {
                    Toast.makeText(app, text, Toast.LENGTH_LONG).show();
                }
            });
        }
    }
}
