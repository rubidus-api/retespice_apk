/* SPDX-License-Identifier: MIT */
package org.retespice.core.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** What importing a file would do to the saved connections. Nothing changes until apply. */
public final class ImportPlan {

    public static final class Change {
        public final Profile before;
        public final Profile after;

        Change(Profile before, Profile after) {
            this.before = before;
            this.after = after;
        }

        public boolean turnsTlsOff() { return before.useTls && !after.useTls; }
    }

    public final List<Profile> added = new ArrayList<Profile>();
    public final List<Change> changed = new ArrayList<Change>();
    /** Names left out: the list is full, or a section that this version cannot read has the name. */
    public final List<String> skipped = new ArrayList<String>();
    public int unchanged;
    final ConfigStore.ParseResult file;

    ImportPlan(List<Profile> current, Collection<String> unreadableNames, ConfigStore.ParseResult file) {
        this.file = file;
        for (Profile p : file.profiles) {
            Profile old = find(current, p.name);
            if (old != null) {
                if (same(old, p)) unchanged++;
                else changed.add(new Change(old, p));
            } else if (current.size() + added.size() >= Profile.MAX_PROFILES || contains(unreadableNames, p.name)) {
                skipped.add(p.name);
            } else {
                added.add(p);
            }
        }
        skipped.addAll(file.keptUnreadableSections);
    }

    /** True when the user must see it first. */
    public boolean needsConsent() { return !changed.isEmpty() || !skipped.isEmpty(); }

    public int count() { return added.size() + changed.size(); }

    void apply(List<Profile> profiles) {
        for (Change c : changed) {
            int i = profiles.indexOf(c.before);
            if (i >= 0) profiles.set(i, c.after);
        }
        profiles.addAll(added);
    }

    static Profile find(List<Profile> in, String name) {
        for (Profile p : in) if (p.name.equalsIgnoreCase(name)) return p;
        return null;
    }

    static boolean contains(Collection<String> names, String name) {
        for (String n : names) if (n.equalsIgnoreCase(name)) return true;
        return false;
    }

    private static boolean same(Profile a, Profile b) {
        return a.host.equals(b.host) && a.port == b.port && a.useTls == b.useTls
                && a.caPath.equals(b.caPath) && a.wgConfSealed.equals(b.wgConfSealed);
    }
}
