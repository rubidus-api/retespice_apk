/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;

/** Replaces small files so that a crash or a full disk leaves either the old or the new content. */
public final class AtomicFiles {

    private AtomicFiles() {}

    /** @param sync waits until the data is on the storage; false when losing the newest write is acceptable */
    public static void write(File f, byte[] data, boolean sync) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        boolean ok = false;
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(data);
                if (sync) out.getFD().sync();
            } finally {
                out.close();
            }
            if (!holds(tmp, data)) throw new IOException("write check failed: " + f.getName());
            if (!tmp.renameTo(f)) throw new IOException("cannot replace " + f.getName());
            ok = true;
        } finally {
            if (!ok) tmp.delete();
        }
    }

    private static boolean holds(File f, byte[] data) throws IOException {
        if (f.length() != data.length) return false;
        byte[] back = new byte[data.length];
        FileInputStream in = new FileInputStream(f);
        try {
            int got = 0;
            while (got < back.length) {
                int n = in.read(back, got, back.length - got);
                if (n < 0) return false;
                got += n;
            }
        } finally {
            in.close();
        }
        return Arrays.equals(data, back);
    }
}
