/* SPDX-License-Identifier: MIT */
package org.retespice.core.agent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

import org.retespice.core.Quiet;

/** One file from the guest. It has a temporary name until every byte is there. */
final class IncomingFile {

    static final String TMP_PREFIX = ".recv-";

    final int id;
    final String name;
    final long size;
    boolean accepted; /* guarded by the lock of AgentChannel */

    private final File dir;
    private File tmp;
    private FileOutputStream out;
    private long written;
    private boolean ended;

    IncomingFile(File dir, int id, String name, long size) {
        this.dir = dir;
        this.id = id;
        this.name = name.startsWith(TMP_PREFIX) ? "_" + name : name; // or it would be deleted as a leftover
        this.size = size;
    }

    /** Returns the finished file, or null while more data is expected. */
    synchronized File write(byte[] data) throws IOException {
        if (ended) throw new IOException("transfer has ended");
        if (written + data.length > size) throw new IOException("more data than announced");
        if (data.length == 0 && written < size) throw new IOException("incomplete, " + written + " of " + size + " bytes");
        if (out == null) {
            if (dir == null) throw new IOException("no folder for received files");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create the folder");
            tmp = new File(dir, TMP_PREFIX + id + "-" + System.nanoTime());
            out = new FileOutputStream(tmp);
        }
        out.write(data);
        written += data.length;
        if (written < size) return null;
        out.getFD().sync();
        out.close();
        out = null;
        File target = uniqueFile(dir, name);
        if (!tmp.renameTo(target)) throw new IOException("cannot rename the received file");
        ended = true;
        return target;
    }

    /** Safe after the end and more than once. */
    synchronized void abort() {
        if (ended) return;
        ended = true;
        Quiet.close(out); // the file is deleted next
        if (tmp != null) tmp.delete();
    }

    static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, stem + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, stem + "-" + System.currentTimeMillis() + ext);
    }
}
