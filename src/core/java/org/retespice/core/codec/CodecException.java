/* SPDX-License-Identifier: MIT */
package org.retespice.core.codec;

/**
 * Error raised by SPICE image decoders and Display message handlers.
 */
public final class CodecException extends Exception {

    public static final int INVALID_FORMAT = 1;
    public static final int OVERFLOW = 2;
    public static final int OUT_OF_BOUNDS = 3;
    public static final int NOT_FOUND = 4;
    public static final int UNSUPPORTED = 5;
    public static final int NOMEM = 6;

    public final int code;

    public CodecException(int code, String message) {
        super(message);
        this.code = code;
    }

    public static String codeName(int code) {
        switch (code) {
            case INVALID_FORMAT: return "INVALID_FORMAT";
            case OVERFLOW: return "OVERFLOW";
            case OUT_OF_BOUNDS: return "OUT_OF_BOUNDS";
            case NOT_FOUND: return "NOT_FOUND";
            case UNSUPPORTED: return "UNSUPPORTED";
            case NOMEM: return "NOMEM";
            default: return "UNKNOWN(" + code + ")";
        }
    }
}
