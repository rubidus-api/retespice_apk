/* SPDX-License-Identifier: MIT */
package org.retespice.core.proto;

/**
 * SPICE protocol v2.2 constants and little-endian wire helpers.
 * Matches rubraspice/src/core/rs_spice_proto.h.
 */
public final class SpiceProto {

    public static final int MAGIC = 0x51444552; /* "REDQ" little-endian */
    public static final int VERSION_MAJOR = 2;
    public static final int VERSION_MINOR = 2;

    public static final int LINK_HEADER_SIZE = 16;
    public static final int LINK_MESS_BODY_SIZE = 18;
    public static final int TICKET_PUBKEY_BYTES = 162;
    public static final int TICKET_CIPHER_BYTES = 128;
    public static final int LINK_REPLY_MIN_BODY = 4 + TICKET_PUBKEY_BYTES + 12; /* 178 */
    public static final int MAX_PASSWORD_LEN = 60;
    public static final int MAX_LINK_SIZE = 4096;
    public static final int HANDSHAKE_LIMIT_MS = 30000;
    public static final int DEFAULT_MAX_MSG_BYTES = 64 * 1024 * 1024;

    public static final int MINI_HEADER_SIZE = 6;
    public static final int FULL_HEADER_SIZE = 18;

    /* Link error codes */
    public static final int LINK_ERR_OK = 0;
    public static final int LINK_ERR_ERROR = 1;
    public static final int LINK_ERR_INVALID_MAGIC = 2;
    public static final int LINK_ERR_INVALID_DATA = 3;
    public static final int LINK_ERR_VERSION_MISMATCH = 4;
    public static final int LINK_ERR_NEED_SECURED = 5;
    public static final int LINK_ERR_NEED_UNSECURED = 6;
    public static final int LINK_ERR_PERMISSION_DENIED = 7;
    public static final int LINK_ERR_BAD_CONNECTION_ID = 8;
    public static final int LINK_ERR_CHANNEL_NOT_AVAILABLE = 9;

    /* Common capability bits */
    public static final int COMMON_CAP_AUTH_SELECTION = 0;
    public static final int COMMON_CAP_AUTH_SPICE = 1;
    public static final int COMMON_CAP_AUTH_SASL = 2;
    public static final int COMMON_CAP_MINI_HEADER = 3;

    /* Channel types */
    public static final int CH_MAIN = 1;
    public static final int CH_DISPLAY = 2;
    public static final int CH_INPUTS = 3;
    public static final int CH_CURSOR = 4;
    public static final int CH_PLAYBACK = 5;
    public static final int CH_RECORD = 6;
    public static final int CH_TUNNEL = 7;
    public static final int CH_SMARTCARD = 8;
    public static final int CH_USBREDIR = 9;
    public static final int CH_PORT = 10;
    public static final int CH_WEBDAV = 11;

    /* Common server -> client messages */
    public static final int MSG_MIGRATE = 1;
    public static final int MSG_MIGRATE_DATA = 2;
    public static final int MSG_SET_ACK = 3;
    public static final int MSG_PING = 4;
    public static final int MSG_WAIT_FOR_CHANNELS = 5;
    public static final int MSG_DISCONNECTING = 6;
    public static final int MSG_NOTIFY = 7;
    public static final int MSG_LIST = 8;

    /* Common client -> server messages */
    public static final int MSGC_ACK_SYNC = 1;
    public static final int MSGC_ACK = 2;
    public static final int MSGC_PONG = 3;
    public static final int MSGC_MIGRATE_FLUSH_MARK = 4;
    public static final int MSGC_MIGRATE_DATA = 5;
    public static final int MSGC_DISCONNECTING = 6;

    /* Main channel capabilities */
    public static final int MAIN_CAP_SEMI_SEAMLESS_MIGRATE = 0;
    public static final int MAIN_CAP_NAME_AND_UUID = 1;
    public static final int MAIN_CAP_AGENT_CONNECTED_TOKENS = 2;
    public static final int MAIN_CAP_SEAMLESS_MIGRATE = 3;

    /* Main server -> client messages */
    public static final int MSG_MAIN_MIGRATE_BEGIN = 101;
    public static final int MSG_MAIN_MIGRATE_CANCEL = 102;
    public static final int MSG_MAIN_INIT = 103;
    public static final int MSG_MAIN_CHANNELS_LIST = 104;
    public static final int MSG_MAIN_MOUSE_MODE = 105;
    public static final int MSG_MAIN_MULTI_MEDIA_TIME = 106;
    public static final int MSG_MAIN_AGENT_CONNECTED = 107;
    public static final int MSG_MAIN_AGENT_DISCONNECTED = 108;
    public static final int MSG_MAIN_AGENT_DATA = 109;
    public static final int MSG_MAIN_AGENT_TOKEN = 110;
    public static final int MSG_MAIN_MIGRATE_SWITCH_HOST = 111;
    public static final int MSG_MAIN_MIGRATE_END = 112;
    public static final int MSG_MAIN_NAME = 113;
    public static final int MSG_MAIN_UUID = 114;
    public static final int MSG_MAIN_AGENT_CONNECTED_TOKENS = 115;

    /* Main client -> server messages */
    public static final int MSGC_MAIN_CLIENT_INFO = 101;
    public static final int MSGC_MAIN_MIGRATE_CONNECTED = 102;
    public static final int MSGC_MAIN_MIGRATE_CONNECT_ERROR = 103;
    public static final int MSGC_MAIN_ATTACH_CHANNELS = 104;
    public static final int MSGC_MAIN_MOUSE_MODE_REQUEST = 105;
    public static final int MSGC_MAIN_AGENT_START = 106;
    public static final int MSGC_MAIN_AGENT_DATA = 107;
    public static final int MSGC_MAIN_AGENT_TOKEN = 108;

    /* Display channel capabilities */
    public static final int DISPLAY_CAP_SIZED_STREAM = 0;
    public static final int DISPLAY_CAP_MONITORS_CONFIG = 1;
    public static final int DISPLAY_CAP_COMPOSITE = 2;
    public static final int DISPLAY_CAP_A8_SURFACE = 3;
    public static final int DISPLAY_CAP_STREAM_REPORT = 4;
    public static final int DISPLAY_CAP_LZ4_COMPRESSION = 5;
    public static final int DISPLAY_CAP_PREF_COMPRESSION = 6;
    public static final int DISPLAY_CAP_GL_SCANOUT = 7;
    public static final int DISPLAY_CAP_MULTI_CODEC = 8;
    public static final int DISPLAY_CAP_CODEC_MJPEG = 9;
    public static final int DISPLAY_CAP_CODEC_VP8 = 10;
    public static final int DISPLAY_CAP_CODEC_H264 = 11;
    public static final int DISPLAY_CAP_PREF_VIDEO_CODEC_TYPE = 12;
    public static final int DISPLAY_CAP_CODEC_VP9 = 13;
    public static final int DISPLAY_CAP_CODEC_H265 = 14;

    /* Display server -> client messages */
    public static final int MSG_DISPLAY_MODE = 101;
    public static final int MSG_DISPLAY_MARK = 102;
    public static final int MSG_DISPLAY_RESET = 103;
    public static final int MSG_DISPLAY_COPY_BITS = 104;
    public static final int MSG_DISPLAY_INVAL_LIST = 105;
    public static final int MSG_DISPLAY_INVAL_ALL_PIXMAPS = 106;
    public static final int MSG_DISPLAY_INVAL_PALETTE = 107;
    public static final int MSG_DISPLAY_INVAL_ALL_PALETTES = 108;
    public static final int MSG_DISPLAY_STREAM_CREATE = 122;
    public static final int MSG_DISPLAY_STREAM_DATA = 123;
    public static final int MSG_DISPLAY_STREAM_CLIP = 124;
    public static final int MSG_DISPLAY_STREAM_DESTROY = 125;
    public static final int MSG_DISPLAY_STREAM_DESTROY_ALL = 126;
    public static final int MSG_DISPLAY_DRAW_FILL = 302;
    public static final int MSG_DISPLAY_DRAW_OPAQUE = 303;
    public static final int MSG_DISPLAY_DRAW_COPY = 304;
    public static final int MSG_DISPLAY_DRAW_BLEND = 305;
    public static final int MSG_DISPLAY_DRAW_BLACKNESS = 306;
    public static final int MSG_DISPLAY_DRAW_WHITENESS = 307;
    public static final int MSG_DISPLAY_DRAW_INVERS = 308;
    public static final int MSG_DISPLAY_DRAW_ROP3 = 309;
    public static final int MSG_DISPLAY_DRAW_STROKE = 310;
    public static final int MSG_DISPLAY_DRAW_TEXT = 311;
    public static final int MSG_DISPLAY_DRAW_TRANSPARENT = 312;
    public static final int MSG_DISPLAY_DRAW_ALPHA_BLEND = 313;
    public static final int MSG_DISPLAY_SURFACE_CREATE = 314;
    public static final int MSG_DISPLAY_SURFACE_DESTROY = 315;
    public static final int MSG_DISPLAY_STREAM_DATA_SIZED = 316;
    public static final int MSG_DISPLAY_MONITORS_CONFIG = 317;
    public static final int MSG_DISPLAY_DRAW_COMPOSITE = 318;
    public static final int MSG_DISPLAY_STREAM_ACTIVATE_REPORT = 319;

    /* Display client -> server messages */
    public static final int MSGC_DISPLAY_INIT = 101;
    public static final int MSGC_DISPLAY_STREAM_REPORT = 102;
    public static final int MSGC_DISPLAY_PREFERRED_COMPRESSION = 103;
    public static final int MSGC_DISPLAY_GL_DRAW_DONE = 104;
    public static final int MSGC_DISPLAY_PREFERRED_VIDEO_CODEC_TYPE = 105;

    /* Surface flags & formats */
    public static final int SURFACE_FLAG_PRIMARY = (1 << 0);
    public static final int SURFACE_FMT_INVALID = 0;
    public static final int SURFACE_FMT_1_A = 1;
    public static final int SURFACE_FMT_8_A = 8;
    public static final int SURFACE_FMT_16_555 = 16;
    public static final int SURFACE_FMT_32_xRGB = 32;
    public static final int SURFACE_FMT_16_565 = 80;
    public static final int SURFACE_FMT_32_ARGB = 96;

    /* Image types & flags */
    public static final int IMAGE_TYPE_BITMAP = 0;
    public static final int IMAGE_TYPE_QUIC = 1;
    public static final int IMAGE_TYPE_LZ_PLT = 100;
    public static final int IMAGE_TYPE_LZ_RGB = 101;
    public static final int IMAGE_TYPE_GLZ_RGB = 102;
    public static final int IMAGE_TYPE_FROM_CACHE = 103;
    public static final int IMAGE_TYPE_SURFACE = 104;
    public static final int IMAGE_TYPE_JPEG = 105;
    public static final int IMAGE_TYPE_FROM_CACHE_LOSSLESS = 106;
    public static final int IMAGE_TYPE_ZLIB_GLZ_RGB = 107;
    public static final int IMAGE_TYPE_JPEG_ALPHA = 108;
    public static final int IMAGE_TYPE_LZ4 = 109;

    public static final int IMAGE_FLAG_CACHE_ME = (1 << 0);
    public static final int IMAGE_FLAG_HIGH_BITS_SET = (1 << 1);
    public static final int IMAGE_FLAG_CACHE_REPLACE_ME = (1 << 2);

    /* Bitmap formats & flags */
    public static final int BITMAP_FMT_INVALID = 0;
    public static final int BITMAP_FMT_1BIT_LE = 1;
    public static final int BITMAP_FMT_1BIT_BE = 2;
    public static final int BITMAP_FMT_4BIT_LE = 3;
    public static final int BITMAP_FMT_4BIT_BE = 4;
    public static final int BITMAP_FMT_8BIT = 5;
    public static final int BITMAP_FMT_16BIT = 6;
    public static final int BITMAP_FMT_24BIT = 7;
    public static final int BITMAP_FMT_32BIT = 8;
    public static final int BITMAP_FMT_RGBA = 9;
    public static final int BITMAP_FMT_8BIT_A = 10;

    public static final int BITMAP_FLAG_PAL_CACHE_ME = (1 << 0);
    public static final int BITMAP_FLAG_PAL_FROM_CACHE = (1 << 1);
    public static final int BITMAP_FLAG_TOP_DOWN = (1 << 2);

    /* Clip, Stream, Brush, Mask, Alpha, ROP descriptors */
    public static final int CLIP_NONE = 0;
    public static final int CLIP_RECTS = 1;

    public static final int STREAM_FLAG_TOP_DOWN = (1 << 0);

    public static final int BRUSH_NONE = 0;
    public static final int BRUSH_SOLID = 1;
    public static final int BRUSH_PATTERN = 2;

    public static final int MASK_FLAG_INVERS = (1 << 0);

    public static final int ALPHA_FLAG_DEST_HAS_ALPHA = (1 << 0);
    public static final int ALPHA_FLAG_SRC_SURFACE_HAS_ALPHA = (1 << 1);

    public static final int ROPD_INVERS_SRC = (1 << 0);
    public static final int ROPD_INVERS_BRUSH = (1 << 1);
    public static final int ROPD_INVERS_DEST = (1 << 2);
    public static final int ROPD_OP_PUT = (1 << 3);
    public static final int ROPD_OP_OR = (1 << 4);
    public static final int ROPD_OP_AND = (1 << 5);
    public static final int ROPD_OP_XOR = (1 << 6);
    public static final int ROPD_OP_BLACKNESS = (1 << 7);
    public static final int ROPD_OP_WHITENESS = (1 << 8);
    public static final int ROPD_OP_INVERS = (1 << 9);
    public static final int ROPD_INVERS_RES = (1 << 10);

    /* Image compression preferences */
    public static final int IMAGE_COMPRESSION_OFF = 1;
    public static final int IMAGE_COMPRESSION_AUTO_GLZ = 2;
    public static final int IMAGE_COMPRESSION_AUTO_LZ = 3;
    public static final int IMAGE_COMPRESSION_QUIC = 4;
    public static final int IMAGE_COMPRESSION_GLZ = 5;
    public static final int IMAGE_COMPRESSION_LZ = 6;
    public static final int IMAGE_COMPRESSION_LZ4 = 7;

    /* Video codec types */
    public static final int VIDEO_CODEC_MJPEG = 1;
    public static final int VIDEO_CODEC_VP8 = 2;
    public static final int VIDEO_CODEC_H264 = 3;
    public static final int VIDEO_CODEC_VP9 = 4;
    public static final int VIDEO_CODEC_H265 = 5;

    /* Inputs channel client -> server messages */
    public static final int MSGC_INPUTS_KEY_DOWN = 101;
    public static final int MSGC_INPUTS_KEY_UP = 102;
    public static final int MSGC_INPUTS_KEY_MODIFIERS = 103;
    public static final int MSGC_INPUTS_KEY_SCANCODE = 104;
    public static final int MSGC_INPUTS_MOUSE_MOTION = 111;
    public static final int MSGC_INPUTS_MOUSE_POSITION = 112;
    public static final int MSGC_INPUTS_MOUSE_PRESS = 113;
    public static final int MSGC_INPUTS_MOUSE_RELEASE = 114;

    /* Inputs channel server -> client messages */
    public static final int MSG_INPUTS_INIT = 101;
    public static final int MSG_INPUTS_KEY_MODIFIERS = 102;
    public static final int MSG_INPUTS_MOUSE_MOTION_ACK = 111;

    /* Keyboard lock modifiers */
    public static final int MOD_SCROLL_LOCK = (1 << 0);
    public static final int MOD_NUM_LOCK = (1 << 1);
    public static final int MOD_CAPS_LOCK = (1 << 2);

    /* Mouse buttons & masks */
    public static final int MOUSE_BUTTON_INVALID = 0;
    public static final int MOUSE_BUTTON_LEFT = 1;
    public static final int MOUSE_BUTTON_MIDDLE = 2;
    public static final int MOUSE_BUTTON_RIGHT = 3;
    public static final int MOUSE_BUTTON_UP = 4;
    public static final int MOUSE_BUTTON_DOWN = 5;
    public static final int MOUSE_BUTTON_SIDE = 6;
    public static final int MOUSE_BUTTON_EXTRA = 7;

    public static final int MOUSE_BUTTON_MASK_LEFT = (1 << 0);
    public static final int MOUSE_BUTTON_MASK_MIDDLE = (1 << 1);
    public static final int MOUSE_BUTTON_MASK_RIGHT = (1 << 2);
    public static final int MOUSE_BUTTON_MASK_UP = (1 << 3);
    public static final int MOUSE_BUTTON_MASK_DOWN = (1 << 4);
    public static final int MOUSE_BUTTON_MASK_SIDE = (1 << 5);
    public static final int MOUSE_BUTTON_MASK_EXTRA = (1 << 6);

    /* Cursor channel server -> client messages */
    public static final int MSG_CURSOR_INIT = 101;
    public static final int MSG_CURSOR_RESET = 102;
    public static final int MSG_CURSOR_SET = 103;
    public static final int MSG_CURSOR_MOVE = 104;
    public static final int MSG_CURSOR_HIDE = 105;
    public static final int MSG_CURSOR_TRAIL = 106;
    public static final int MSG_CURSOR_INVAL_ONE = 107;
    public static final int MSG_CURSOR_INVAL_ALL = 108;

    public static final int CURSOR_TYPE_ALPHA = 0;
    public static final int CURSOR_TYPE_MONO = 1;
    public static final int CURSOR_TYPE_COLOR4 = 2;
    public static final int CURSOR_TYPE_COLOR8 = 3;
    public static final int CURSOR_TYPE_COLOR16 = 4;
    public static final int CURSOR_TYPE_COLOR24 = 5;
    public static final int CURSOR_TYPE_COLOR32 = 6;

    public static final int CURSOR_FLAG_NONE = (1 << 0);
    public static final int CURSOR_FLAG_CACHE_ME = (1 << 1);
    public static final int CURSOR_FLAG_FROM_CACHE = (1 << 2);

    /* Mouse modes */
    public static final int MOUSE_MODE_SERVER = (1 << 0);
    public static final int MOUSE_MODE_CLIENT = (1 << 1);

    /* Audio data modes and formats */
    public static final int AUDIO_DATA_MODE_INVALID = 0;
    public static final int AUDIO_DATA_MODE_RAW = 1;
    public static final int AUDIO_DATA_MODE_CELT_0_5_1 = 2;
    public static final int AUDIO_DATA_MODE_OPUS = 3;

    public static final int AUDIO_FMT_INVALID = 0;
    public static final int AUDIO_FMT_S16 = 1;

    /* Playback channel (ch 5) capabilities & messages */
    public static final int PLAYBACK_CAP_CELT_0_5_1 = 0;
    public static final int PLAYBACK_CAP_VOLUME = 1;
    public static final int PLAYBACK_CAP_LATENCY = 2;
    public static final int PLAYBACK_CAP_OPUS = 3;

    public static final int MSG_PLAYBACK_DATA = 101;
    public static final int MSG_PLAYBACK_MODE = 102;
    public static final int MSG_PLAYBACK_START = 103;
    public static final int MSG_PLAYBACK_STOP = 104;
    public static final int MSG_PLAYBACK_VOLUME = 105;
    public static final int MSG_PLAYBACK_MUTE = 106;
    public static final int MSG_PLAYBACK_LATENCY = 107;

    /* Record channel (ch 6) capabilities & messages */
    public static final int RECORD_CAP_CELT_0_5_1 = 0;
    public static final int RECORD_CAP_VOLUME = 1;
    public static final int RECORD_CAP_OPUS = 2;

    public static final int MSG_RECORD_START = 101;
    public static final int MSG_RECORD_STOP = 102;
    public static final int MSG_RECORD_VOLUME = 103;
    public static final int MSG_RECORD_MUTE = 104;

    public static final int MSGC_RECORD_DATA = 101;
    public static final int MSGC_RECORD_MODE = 102;
    public static final int MSGC_RECORD_START_MARK = 103;

    /* SpiceVMC / Port / WebDAV channels (ch 10, ch 11) */
    public static final int MSG_SPICEVMC_DATA = 101;
    public static final int MSG_SPICEVMC_COMPRESSED_DATA = 102;
    public static final int MSGC_SPICEVMC_DATA = 101;
    public static final int MSGC_SPICEVMC_COMPRESSED_DATA = 102;
    public static final int MSG_PORT_INIT = 201;
    public static final int MSG_PORT_EVENT = 202;
    public static final int MSGC_PORT_EVENT = 201;

    public static final int PORT_EVENT_OPENED = 0;
    public static final int PORT_EVENT_CLOSED = 1;
    public static final int PORT_EVENT_BREAK = 2;

    /* SASL limits */
    public static final int SASL_MAX_MECHLIST = 4096;
    public static final int SASL_MAX_DATA_LEN = 65536;
    public static final int SASL_MAX_USERNAME_LEN = 256;
    public static final int SASL_MAX_PASSWORD_LEN = 256;
    public static final int SASL_MAX_STEPS = 16;

    private SpiceProto() {}

    public static int getU16LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    public static int getI32LE(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    public static long getU32LE(byte[] b, int off) {
        return getI32LE(b, off) & 0xFFFFFFFFL;
    }

    public static long getU64LE(byte[] b, int off) {
        return getU32LE(b, off) | (getU32LE(b, off + 4) << 32);
    }

    public static int getU16BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    public static int getI32BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    public static long getU32BE(byte[] b, int off) {
        return getI32BE(b, off) & 0xFFFFFFFFL;
    }

    public static long getU64BE(byte[] b, int off) {
        return (getU32BE(b, off) << 32) | getU32BE(b, off + 4);
    }

    public static int imageCompressionFromName(String name) {
        if (name == null) return IMAGE_COMPRESSION_AUTO_GLZ;
        String n = name.trim().toLowerCase(java.util.Locale.US);
        if ("off".equals(n)) return IMAGE_COMPRESSION_OFF;
        if ("auto_lz".equals(n)) return IMAGE_COMPRESSION_AUTO_LZ;
        if ("quic".equals(n)) return IMAGE_COMPRESSION_QUIC;
        if ("glz".equals(n)) return IMAGE_COMPRESSION_GLZ;
        if ("lz".equals(n)) return IMAGE_COMPRESSION_LZ;
        if ("lz4".equals(n)) return IMAGE_COMPRESSION_LZ4;
        return IMAGE_COMPRESSION_AUTO_GLZ;
    }

    public static void putU16LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    public static void putI32LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    public static void putU32LE(byte[] b, int off, long v) {
        putI32LE(b, off, (int) v);
    }

    public static void putU64LE(byte[] b, int off, long v) {
        putI32LE(b, off, (int) v);
        putI32LE(b, off + 4, (int) (v >>> 32));
    }

    public static int defaultMaxMsgBytes(int channelType) {
        switch (channelType) {
            case CH_DISPLAY:
            case CH_WEBDAV:
                return DEFAULT_MAX_MSG_BYTES;
            case CH_MAIN:
            case CH_CURSOR:
            case CH_PLAYBACK:
            case CH_RECORD:
            case CH_USBREDIR:
                return 4 * 1024 * 1024;
            default:
                return 1 * 1024 * 1024;
        }
    }

    public static String linkErrorName(int code) {
        switch (code) {
            case LINK_ERR_OK: return "OK";
            case LINK_ERR_ERROR: return "ERROR";
            case LINK_ERR_INVALID_MAGIC: return "INVALID_MAGIC";
            case LINK_ERR_INVALID_DATA: return "INVALID_DATA";
            case LINK_ERR_VERSION_MISMATCH: return "VERSION_MISMATCH";
            case LINK_ERR_NEED_SECURED: return "NEED_SECURED";
            case LINK_ERR_NEED_UNSECURED: return "NEED_UNSECURED";
            case LINK_ERR_PERMISSION_DENIED: return "PERMISSION_DENIED";
            case LINK_ERR_BAD_CONNECTION_ID: return "BAD_CONNECTION_ID";
            case LINK_ERR_CHANNEL_NOT_AVAILABLE: return "CHANNEL_NOT_AVAILABLE";
            default: return "UNKNOWN(" + code + ")";
        }
    }

    public static String imageTypeName(int type) {
        switch (type) {
            case IMAGE_TYPE_BITMAP: return "BITMAP";
            case IMAGE_TYPE_QUIC: return "QUIC";
            case IMAGE_TYPE_LZ_PLT: return "LZ_PLT";
            case IMAGE_TYPE_LZ_RGB: return "LZ_RGB";
            case IMAGE_TYPE_GLZ_RGB: return "GLZ_RGB";
            case IMAGE_TYPE_FROM_CACHE: return "FROM_CACHE";
            case IMAGE_TYPE_SURFACE: return "SURFACE";
            case IMAGE_TYPE_JPEG: return "JPEG";
            case IMAGE_TYPE_FROM_CACHE_LOSSLESS: return "FROM_CACHE_LOSSLESS";
            case IMAGE_TYPE_ZLIB_GLZ_RGB: return "ZLIB_GLZ_RGB";
            case IMAGE_TYPE_JPEG_ALPHA: return "JPEG_ALPHA";
            case IMAGE_TYPE_LZ4: return "LZ4";
            default: return "IMG(" + type + ")";
        }
    }

    public static String channelTypeName(int type) {
        switch (type) {
            case CH_MAIN: return "main";
            case CH_DISPLAY: return "display";
            case CH_INPUTS: return "inputs";
            case CH_CURSOR: return "cursor";
            case CH_PLAYBACK: return "playback";
            case CH_RECORD: return "record";
            case CH_TUNNEL: return "tunnel";
            case CH_SMARTCARD: return "smartcard";
            case CH_USBREDIR: return "usbredir";
            case CH_PORT: return "port";
            case CH_WEBDAV: return "webdav";
            default: return "ch" + type;
        }
    }
}
