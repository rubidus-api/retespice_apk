/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Deletes files the app left behind when it was killed. Only names the app itself makes up, and only when
 * they are a day old. ".retespice-old-*" is never touched: after a crash it can be the only copy.
 */
public final class Leftovers {

    public static final Pattern SHARED = Pattern.compile("\\.retespice-tmp-a?\\d+");
    public static final Pattern RECEIVED = Pattern.compile("\\.recv-.*");
    private static final Pattern CA = Pattern.compile("ca-\\d+\\.pem");
    private static final long DAY_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_ENTRIES = 5000;

    private int seen;
    private int deleted;
    private final Pattern names;
    private final long before = System.currentTimeMillis() - DAY_MS;

    private Leftovers(Pattern names) { this.names = names; }

    /** Walks the folder, at most 5,000 entries and not through links. */
    public static int clean(File root, Pattern names) {
        Leftovers l = new Leftovers(names);
        l.walk(root);
        return l.deleted;
    }

    /** Imported CA files that no connection in the INI text names. */
    public static int cleanCa(File dir, String iniText) {
        Leftovers l = new Leftovers(CA);
        File[] all = dir.listFiles();
        if (all == null) return 0;
        for (File f : all) if (iniText.indexOf(f.getName()) < 0) l.consider(f);
        return l.deleted;
    }

    private void walk(File dir) {
        File[] all = dir.listFiles();
        if (all == null) return;
        for (File f : all) {
            if (++seen > MAX_ENTRIES) return;
            if (!f.isDirectory()) consider(f);
            else if (!isLink(f)) walk(f);
        }
    }

    private void consider(File f) {
        long at = f.lastModified();
        if (names.matcher(f.getName()).matches() && f.isFile() && at > 0L && at < before && f.delete()) deleted++;
    }

    private static boolean isLink(File f) {
        try {
            File real = new File(f.getParentFile().getCanonicalFile(), f.getName());
            return !real.getCanonicalFile().equals(real.getAbsoluteFile());
        } catch (IOException e) {
            return true;
        }
    }
}
