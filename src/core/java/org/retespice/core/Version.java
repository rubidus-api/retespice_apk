/* SPDX-License-Identifier: MIT */
package org.retespice.core;

/** Single source of truth for application name and version string. */
public final class Version {

    public static final String NAME = "ReteSpice";
    public static final String VERSION = "0.1.11";

    private Version() {}

    public static String displayTitle() {
        return NAME + " " + VERSION;
    }
}
