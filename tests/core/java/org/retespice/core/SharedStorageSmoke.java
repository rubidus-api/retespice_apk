/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.File;
import java.io.IOException;

import org.retespice.core.webdav.WebDavServer;

/** Case-only renames on Android shared storage, where "A" and "a" are one name. Run by hand (T070). */
public final class SharedStorageSmoke {

    private SharedStorageSmoke() {}

    /** @param args a new folder on the storage to check; it is removed afterwards */
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        if (root.exists()) throw new IOException("must not exist yet");
        WebDavServer.LocalFileBackend fs = new WebDavServer.LocalFileBackend(root);
        write(fs, "Report.txt");
        System.out.println("one name for both cases: " + new File(root, "REPORT.TXT").exists());
        fs.move("Report.txt", "report.txt", false);
        check("case-only file rename", names(fs, "").equals("report.txt "));
        fs.mkdir("Dir");
        write(fs, "Dir/in.txt");
        fs.move("Dir", "dir", true);
        check("case-only folder rename", names(fs, "").equals("dir report.txt ") && names(fs, "dir").equals("in.txt "));
        check("COPY onto itself", refused(fs, false, "report.txt", "REPORT.txt"));
        check("MOVE into itself", refused(fs, true, "dir", "DIR/x"));
        check("COPY of a child over its folder", refused(fs, false, "dir/in.txt", "DIR"));
        check("nothing was lost", names(fs, "").equals("dir report.txt ") && names(fs, "dir").equals("in.txt "));
        write(fs, "report.txt");
        fs.copy("report.txt", "dir/in.txt", true);
        fs.move("dir", "new", true);
        check("replace and move", names(fs, "").equals("new report.txt ") && names(fs, "new").equals("in.txt "));
        fs.remove("new");
        fs.remove("report.txt");
        check("removed", names(fs, "").length() == 0 && root.delete());
        System.out.println("SharedStorageSmoke: ok");
    }

    private static boolean refused(WebDavServer.FsBackend fs, boolean move, String a, String b) throws IOException {
        try {
            if (move) fs.move(a, b, true); else fs.copy(a, b, true);
            return false;
        } catch (WebDavServer.FsException ex) {
            return ex.status == 403;
        }
    }

    private static void write(WebDavServer.FsBackend fs, String name) throws IOException {
        WebDavServer.WriteHandle h = fs.openWrite(name, null);
        h.write(new byte[] { 1, 2, 3 }, 0, 3);
        h.close(true);
    }

    private static String names(WebDavServer.FsBackend fs, String dir) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (WebDavServer.Entry e : fs.listDir(dir, 100)) sb.append(e.name).append(' ');
        return sb.toString();
    }

    private static void check(String what, boolean ok) {
        if (!ok) throw new IllegalStateException(what);
        System.out.println("ok: " + what);
    }
}
