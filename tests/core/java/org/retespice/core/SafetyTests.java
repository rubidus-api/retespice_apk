/* SPDX-License-Identifier: MIT */
package org.retespice.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.List;

import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.webdav.WebDavServer;

/** Data-loss and robustness cases of RFC 0005, stage 1 (T058 to T061). */
final class SafetyTests {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private SafetyTests() {}

    static void runAll(DisplayCodecTests.Checker c) throws Exception {
        File dir = Files.createTempDirectory("retespice-safety").toFile();
        try {
            testMoveCopyKeepsSource(c, new File(dir, "a"));
            testFailedReplaceKeepsTarget(c, new File(dir, "b"));
            testServerSurvivesErrors(c, new File(dir, "c"));
            testAtomicFiles(c, new File(dir, "d"));
        } finally {
            deleteTree(dir);
        }
        testOverlaps(c);
        testPixmapCacheAfterLargeImage(c);
        testExtremeSourceRect(c);
    }

    // ------------------------------------------------------------------ T058, T059: shared folder

    /** Keeps one server for several requests, like a session does. */
    private static final class Dav {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final WebDavServer srv;
        long id;
        int closes;

        Dav(WebDavServer.FsBackend fs) {
            srv = new WebDavServer(fs, false, new WebDavServer.TxCallback() {
                @Override public void onTxMuxFrame(byte[] f) {
                    if (f.length == WebDavServer.MUX_HDR_BYTES) closes++;
                    out.write(f, WebDavServer.MUX_HDR_BYTES, f.length - WebDavServer.MUX_HDR_BYTES);
                }
            });
        }

        String req(String raw) {
            id++;
            return more(raw);
        }

        /** Another frame of the same client. Returns what the server sent, or the exception that got out. */
        String more(String raw) {
            out.reset();
            byte[] b = raw.getBytes(UTF8);
            try {
                srv.onFrame(id, b, b.length);
            } catch (Exception ex) {
                return "ESCAPED " + ex;
            }
            return new String(out.toByteArray(), UTF8);
        }

        int status(String raw) { return code(req(raw)); }

        static int code(String resp) {
            return resp.startsWith("HTTP/1.1 ") ? Integer.parseInt(resp.substring(9, 12)) : -1;
        }
    }

    private static File tree(File root) throws IOException {
        File sub = new File(root, "dir/sub");
        sub.mkdirs();
        put(new File(sub, "f.txt"), "hello");
        put(new File(root, "a.txt"), "data");
        return root;
    }

    private static String dest(String method, String from, String to) {
        return method + " " + from + " HTTP/1.1\r\nDestination: " + to + "\r\n\r\n";
    }

    private static void testMoveCopyKeepsSource(DisplayCodecTests.Checker c, File base) throws Exception {
        String[][] bad = {
            {"/a.txt", "/a.txt"}, {"/dir", "/dir"}, {"/dir/sub", "/dir"},
            {"/dir", "/dir/x"}, {"/dir", "/dir/sub"}, {"/dir", "/dir/sub/deep"},
        };
        String[] methods = {"MOVE", "COPY"};
        for (int m = 0; m < 2; m++) {
            for (int i = 0; i < bad.length; i++) {
                File root = tree(new File(base, m + "-" + i));
                Dav dav = new Dav(new WebDavServer.LocalFileBackend(root));
                String what = methods[m] + " " + bad[i][0] + " to " + bad[i][1];
                c.checkEq(what + " is refused", 403, dav.status(dest(methods[m], bad[i][0], bad[i][1])));
                c.checkEq(what + " keeps everything", "a.txt=data dir/ dir/sub/ dir/sub/f.txt=hello ", listing(root));
            }
        }
        File root = tree(new File(base, "ok"));
        Dav dav = new Dav(new WebDavServer.LocalFileBackend(root));
        c.checkEq("similar name is not nested", 201, dav.status(dest("COPY", "/dir", "/dir2")));
        c.checkEq("COPY over a file", 204, dav.status(dest("COPY", "/dir/sub/f.txt", "/a.txt")));
        c.checkEq("MOVE over a folder", 204, dav.status(dest("MOVE", "/dir", "/dir2")));
        c.checkEq("missing parent", 409, dav.status(dest("MOVE", "/a.txt", "/none/a.txt")));
        c.checkEq("replaced and nothing left behind", "a.txt=hello dir2/ dir2/sub/ dir2/sub/f.txt=hello ", listing(root));
    }

    private static void testFailedReplaceKeepsTarget(DisplayCodecTests.Checker c, File base) throws Exception {
        File root = tree(new File(base, "share"));
        File outside = new File(base, "outside");
        outside.mkdirs();
        put(new File(outside, "keep.txt"), "mine");
        // A link cannot be copied, so the copy fails after it has started.
        Files.createSymbolicLink(new File(root, "dir/zlink").toPath(), outside.toPath());
        new File(root, "old").mkdirs();
        put(new File(root, "old/o.txt"), "old");
        Dav dav = new Dav(new WebDavServer.LocalFileBackend(root));
        c.checkEq("COPY with a link fails", 403, dav.status(dest("COPY", "/dir", "/old")));
        c.checkEq("target of a failed COPY stays", "old", text(new File(root, "old/o.txt")));
        c.checkEq("no partial copy is left", 3, root.list().length);
        c.checkEq("DELETE of a folder with a link", 204, dav.status("DELETE /dir HTTP/1.1\r\n\r\n"));
        c.checkEq("the link's target stays", "mine", text(new File(outside, "keep.txt")));
        File inner = new File(root, "old/link");
        Files.createSymbolicLink(inner.toPath(), new File(root, "a.txt").toPath());
        c.checkEq("DELETE of a link", 204, dav.status("DELETE /old/link HTTP/1.1\r\n\r\n"));
        c.check("DELETE removes the link, not the file",
                new File(root, "a.txt").exists() && !Files.isSymbolicLink(inner.toPath()));
        // The target became a folder while the upload ran.
        c.checkEq("PUT starts", "", dav.req("PUT /new HTTP/1.1\r\nContent-Length: 2\r\n\r\nh"));
        new File(root, "new/in").mkdirs();
        c.checkEq("PUT over a new folder", 405, Dav.code(dav.more("i")));
        c.check("folder stays", new File(root, "new/in").isDirectory());
    }

    private static void testServerSurvivesErrors(DisplayCodecTests.Checker c, File base) throws Exception {
        final WebDavServer.LocalFileBackend real = new WebDavServer.LocalFileBackend(tree(base));
        final String[] fail = {""};
        final boolean[] unchecked = new boolean[1];
        WebDavServer.FsBackend fs = new WebDavServer.FsBackend() {
            private void at(String op) throws IOException {
                if (!op.equals(fail[0])) return;
                if (unchecked[0]) throw new IllegalStateException(op);
                throw new IOException("write failed: ENOSPC (No space left on device)");
            }
            @Override public WebDavServer.Entry stat(String p) throws IOException { at("stat"); return real.stat(p); }
            @Override public List<WebDavServer.Entry> listDir(String p, int cap) throws IOException {
                at("list"); return real.listDir(p, cap);
            }
            @Override public int readRange(String p, long o, byte[] b, int off, int n) throws IOException {
                at("read"); return real.readRange(p, o, b, off, n);
            }
            @Override public WebDavServer.WriteHandle openWrite(String p, boolean[] ex) throws IOException {
                at("open");
                final WebDavServer.WriteHandle h = real.openWrite(p, ex);
                return new WebDavServer.WriteHandle() {
                    @Override public void write(byte[] d, int off, int len) throws IOException { at("write"); h.write(d, off, len); }
                    @Override public void close(boolean commit) throws IOException { h.close(commit); }
                };
            }
            @Override public void mkdir(String p) throws IOException { at("mkdir"); real.mkdir(p); }
            @Override public void remove(String p) throws IOException { at("remove"); real.remove(p); }
            @Override public void move(String a, String b, boolean o) throws IOException { at("move"); real.move(a, b, o); }
            @Override public void copy(String a, String b, boolean o) throws IOException { at("move"); real.copy(a, b, o); }
        };
        Dav dav = new Dav(fs);
        c.checkEq("LOCK in a missing folder", 409, dav.status("LOCK /none/f HTTP/1.1\r\n\r\n"));
        String put = "PUT /n.txt HTTP/1.1\r\nContent-Length: 2\r\n\r\nhi";
        String[][] cases = {
            {"stat", "GET /a.txt HTTP/1.1\r\n\r\n"}, {"stat", "LOCK /a.txt HTTP/1.1\r\n\r\n"},
            {"stat", dest("MOVE", "/a.txt", "/b.txt")}, {"stat", "PROPFIND / HTTP/1.1\r\n\r\n"},
            {"list", "PROPFIND / HTTP/1.1\r\n\r\n"}, {"open", "LOCK /new.txt HTTP/1.1\r\n\r\n"},
            {"open", put}, {"write", put}, {"mkdir", "MKCOL /m HTTP/1.1\r\n\r\n"},
            {"remove", "DELETE /a.txt HTTP/1.1\r\n\r\n"}, {"move", dest("COPY", "/a.txt", "/b.txt")},
            {"write", "PUT /n.txt HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nhi\r\n0\r\n\r\n"},
        };
        for (int u = 0; u < 2; u++) {
            unchecked[0] = u == 1;
            for (int i = 0; i < cases.length; i++) {
                fail[0] = cases[i][0];
                c.checkEq("error in " + cases[i][0] + " #" + i, u == 1 ? 500 : 507, dav.status(cases[i][1]));
                fail[0] = "";
                c.checkEq("next request after #" + i, 200, dav.status("GET /a.txt HTTP/1.1\r\n\r\n"));
            }
        }
        unchecked[0] = false;
        c.checkEq("failed uploads leave nothing", "a.txt=data dir/ dir/sub/ dir/sub/f.txt=hello ", listing(base));

        // The header has gone out already: only the connection can be closed.
        fail[0] = "read";
        int closes = dav.closes;
        String resp = dav.req("GET /a.txt HTTP/1.1\r\n\r\n");
        c.check("read error ends the answer", resp.indexOf("HTTP/1.1", 1) < 0 && dav.closes == closes + 1);

        // The rest of a refused upload is not a request.
        fail[0] = "write";
        c.checkEq("upload fails", 507, dav.status("PUT /n.txt HTTP/1.1\r\nContent-Length: 90\r\n\r\nhi"));
        fail[0] = "";
        c.checkEq("rest of the upload is dropped", "", dav.more("DELETE /a.txt HTTP/1.1\r\n\r\n"));
        c.check("nothing was deleted", new File(base, "a.txt").exists());
        dav.srv.onFrame(dav.id, new byte[0], 0);
        c.checkEq("the id works again after its end", 200, Dav.code(dav.more("GET /a.txt HTTP/1.1\r\n\r\n")));

        final IOException broken = new IOException("channel gone");
        WebDavServer dead = new WebDavServer(real, false, new WebDavServer.TxCallback() {
            @Override public void onTxMuxFrame(byte[] f) throws IOException { throw broken; }
        });
        Throwable got = null;
        byte[] get = "GET /a.txt HTTP/1.1\r\n\r\n".getBytes(UTF8);
        try { dead.onFrame(1, get, get.length); } catch (IOException ex) { got = ex; }
        c.check("a broken channel is still reported", got != null && (got == broken || got.getCause() == broken));
    }

    private static void testOverlaps(DisplayCodecTests.Checker c) {
        String[][] p = {{"/s/a", "/s/a", "yy"}, {"/s/a", "/s/a/b", "yy"}, {"/s/a/b", "/s/a", "yy"},
            {"/s/a", "/s/ab", "nn"}, {"/s/Dir", "/s/dir/x", "ny"}, {"/s/File", "/s/file", "ny"}, {"/s/a", "/s/b", "nn"}};
        for (int i = 0; i < p.length; i++) {
            for (int f = 0; f < 2; f++) {
                c.checkEq(p[i][0] + " and " + p[i][1] + " overlap, fold=" + f, p[i][2].charAt(f) == 'y',
                        WebDavServer.LocalFileBackend.overlaps(p[i][0], p[i][1], f == 1));
            }
        }
    }

    // ------------------------------------------------------------------ T061: settings and certificate records

    private static void testAtomicFiles(DisplayCodecTests.Checker c, File dir) throws Exception {
        dir.mkdirs();
        File f = new File(dir, "retespice.ini");
        AtomicFiles.write(f, "one".getBytes(UTF8), true);
        AtomicFiles.write(f, "two".getBytes(UTF8), false);
        c.checkEq("replaced", "retespice.ini=two ", listing(dir));
        AtomicFiles.write(f, new byte[0], true);
        c.checkEq("empty content", 0L, f.length());
        AtomicFiles.write(f, "two".getBytes(UTF8), true);

        File block = new File(dir, "retespice.ini.tmp/x"); /* the new file cannot be written */
        block.mkdirs();
        boolean threw = false;
        try { AtomicFiles.write(f, "three".getBytes(UTF8), true); } catch (IOException ex) { threw = true; }
        c.check("a failed write is reported and keeps the old file", threw && "two".equals(text(f)));
        deleteTree(block.getParentFile());

        File d = new File(dir, "folder");
        new File(d, "in").mkdirs(); /* the new file cannot take the place */
        threw = false;
        try { AtomicFiles.write(d, "x".getBytes(UTF8), true); } catch (IOException ex) { threw = true; }
        c.check("a failed replace is reported and leaves nothing", threw && new File(d, "in").exists() && dir.list().length == 2);
    }

    // ------------------------------------------------------------------ T060: display

    private static DisplayState screen(int w, int h) throws Exception {
        DisplayState st = new DisplayState(DisplayBudget.forHeapMb(256));
        byte[] sc = new byte[20];
        SpiceProto.putU32LE(sc, 4, w);
        SpiceProto.putU32LE(sc, 8, h);
        SpiceProto.putU32LE(sc, 12, SpiceProto.SURFACE_FMT_32_xRGB);
        SpiceProto.putU32LE(sc, 16, SpiceProto.SURFACE_FLAG_PRIMARY);
        st.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_SURFACE_CREATE, sc);
        return st;
    }

    /** DRAW_COPY of a w x h image with all pixels {@code rgb}; rectangles are top, left, bottom, right. */
    private static byte[] drawCopy(long id, int type, int flags, int w, int h, int rgb, int[] box, int[] src) {
        boolean bitmap = type == SpiceProto.IMAGE_TYPE_BITMAP;
        byte[] m = new byte[57 + 18 + (bitmap ? 18 + w * h * 4 : 0)];
        for (int i = 0; i < 4; i++) {
            SpiceProto.putI32LE(m, 4 + i * 4, box[i]);
            SpiceProto.putI32LE(m, 25 + i * 4, src[i]);
        }
        SpiceProto.putU32LE(m, 21, 57);
        SpiceProto.putU16LE(m, 41, SpiceProto.ROPD_OP_PUT);
        SpiceProto.putU64LE(m, 57, id);
        m[65] = (byte) type;
        m[66] = (byte) flags;
        SpiceProto.putU32LE(m, 67, w);
        SpiceProto.putU32LE(m, 71, h);
        if (bitmap) {
            m[75] = SpiceProto.BITMAP_FMT_32BIT;
            m[76] = SpiceProto.BITMAP_FLAG_TOP_DOWN;
            SpiceProto.putU32LE(m, 77, w);
            SpiceProto.putU32LE(m, 81, h);
            SpiceProto.putU32LE(m, 85, w * 4L);
            for (int i = 0; i < w * h; i++) SpiceProto.putI32LE(m, 93 + i * 4, rgb);
        }
        return m;
    }

    private static void testPixmapCacheAfterLargeImage(DisplayCodecTests.Checker c) throws Exception {
        DisplayState st = screen(1920, 1080);
        int[] full = {0, 0, 1080, 1920};
        int[] small = {0, 0, 16, 16};
        int draw = SpiceProto.MSG_DISPLAY_DRAW_COPY;
        st.handleMsgAsyncDecode(draw, drawCopy(1, SpiceProto.IMAGE_TYPE_BITMAP, 0, 1920, 1080, 0, full, full));
        for (int i = 0; i < 10; i++) {
            st.handleMsgAsyncDecode(draw, drawCopy(100 + i, SpiceProto.IMAGE_TYPE_BITMAP,
                    SpiceProto.IMAGE_FLAG_CACHE_ME, 16, 16, 0x101010 * (i + 1), small, small));
        }
        c.checkEq("cache counts image bytes only", 10L * 16 * 16 * 4, st.cacheBytes());
        int right = 0;
        for (int i = 0; i < 10; i++) {
            try {
                st.handleMsgAsyncDecode(draw, drawCopy(100 + i, SpiceProto.IMAGE_TYPE_FROM_CACHE, 0, 16, 16, 0, small, small));
                int[] px = st.primarySurface().pixels;
                int want = 0xFF000000 | 0x101010 * (i + 1);
                if (px[0] == want && px[15 * 1920 + 15] == want) right++;
            } catch (Exception miss) { /* counted by right */ }
        }
        c.checkEq("small images stay cached after a large one", 10, right);
    }

    private static void testExtremeSourceRect(DisplayCodecTests.Checker c) throws Exception {
        int min = Integer.MIN_VALUE;
        int max = Integer.MAX_VALUE;
        int[][] boxes = {{1, 0, 17, 16}, {0, 1, 16, 17}, {-10, -10, 6, 6}, {min + 6, 0, 6, 16}, {1, 0, max, 16}, {1, 1, 17, 17}};
        int[][] srcs = {{min, 0, min + 16, 16}, {0, min, 16, min + 16}, {max - 16, max - 16, max, max},
            {0, 0, max, 16}, {min + 1, 0, -1, 16}, {-4, -4, 12, 12}};
        DisplayState st = screen(64, 64);
        for (int i = 0; i < boxes.length; i++) {
            if (i == boxes.length - 1) st = screen(64, 64);
            String got = "ok";
            try {
                st.handleMsgAsyncDecode(SpiceProto.MSG_DISPLAY_DRAW_COPY,
                        drawCopy(1, SpiceProto.IMAGE_TYPE_BITMAP, 0, 16, 16, 0xABCDEF, boxes[i], srcs[i]));
            } catch (Exception ex) {
                got = ex.toString();
            }
            c.checkEq("extreme rectangles #" + i, "ok", got);
        }
        int[] px = st.primarySurface().pixels;
        c.check("a source partly outside draws the part inside",
                px[5 * 64 + 5] == 0xFFABCDEF && px[4 * 64 + 5] != 0xFFABCDEF && px[16 * 64 + 16] == 0xFFABCDEF);
    }

    // ------------------------------------------------------------------ helpers

    private static String listing(File root) throws IOException {
        StringBuilder sb = new StringBuilder();
        list(root, "", sb);
        return sb.toString();
    }

    private static void list(File dir, String prefix, StringBuilder sb) throws IOException {
        File[] files = dir.listFiles();
        java.util.Arrays.sort(files);
        for (int i = 0; i < files.length; i++) {
            if (sb.length() > 500) return;
            String name = prefix + files[i].getName();
            if (files[i].isDirectory()) {
                sb.append(name).append("/ ");
                list(files[i], name + "/", sb);
            } else {
                sb.append(name).append('=').append(text(files[i])).append(' ');
            }
        }
    }

    private static void put(File f, String s) throws IOException { Files.write(f.toPath(), s.getBytes(UTF8)); }

    private static String text(File f) throws IOException { return new String(Files.readAllBytes(f.toPath()), UTF8); }

    private static void deleteTree(File f) {
        if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory()) {
            File[] kids = f.listFiles();
            for (int i = 0; kids != null && i < kids.length; i++) deleteTree(kids[i]);
        }
        f.delete();
    }
}
