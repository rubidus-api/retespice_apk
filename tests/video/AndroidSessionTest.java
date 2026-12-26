/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;

import org.retespice.core.ViewportMath;
import org.retespice.core.audio.AudioState;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/** Life and end of a session on Android, without an app or a server: T063, T064 and T087. */
public final class AndroidSessionTest {

    private static volatile Throwable uncaught;

    private static void check(boolean pass, String label) {
        if (!pass) throw new AssertionError(label);
        System.out.println("ok " + label);
    }

    public static void main(String[] args) throws Exception {
        try {
            Looper.prepareMainLooper();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override public void uncaughtException(Thread t, Throwable e) { uncaught = e; }
            });
            failureEndsOnlyTheSession();
            lostMainEndsEveryThread();
            lostInputsAreReported();
            closeReleasesKeys();
            closeDoesNotWait();
            fingersLeftOver();
            recordRestarts();
            check(uncaught == null, "no exception reached the default handler: " + uncaught);
            System.out.println("AndroidSessionTest PASS");
            System.exit(0);
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    /** A channel that stays silent until it is told to fail or is closed. */
    private static final class Fake implements SpiceChannel.SpiceTransport {
        private Throwable failure;
        private boolean closed;
        private boolean stalled;
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final SpiceChannel channel = new SpiceChannel(this, 0);

        synchronized void fail(Throwable t) { failure = t; notifyAll(); }
        synchronized void stall() { stalled = true; }
        synchronized byte[] sent() { return sent.toByteArray(); }

        @Override public InputStream in() {
            return new InputStream() {
                @Override public int read() throws IOException {
                    synchronized (Fake.this) {
                        while (failure == null && !closed) await();
                        if (failure instanceof Error) throw (Error) failure;
                        if (failure != null) throw (IOException) failure;
                        throw new IOException("closed");
                    }
                }
            };
        }

        @Override public OutputStream out() {
            return new OutputStream() {
                @Override public void write(int b) throws IOException { write(new byte[] { (byte) b }, 0, 1); }
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    synchronized (Fake.this) {
                        while (stalled && !closed) await();
                        if (closed) throw new IOException("closed");
                        sent.write(b, off, len);
                    }
                }
            };
        }

        private void await() throws IOException {
            try { wait(); } catch (InterruptedException e) { throw new IOException("interrupted"); }
        }

        @Override public String tlsSummary() { return ""; }
        @Override public void setReadTimeout(int ms) {}
        @Override public synchronized void close() { closed = true; notifyAll(); }
    }

    private static final class Events implements SpiceSession.SessionListener {
        volatile String reason;
        volatile int inputsLost;
        @Override public void onFrameDirty() {}
        @Override public void onCursorChanged() {}
        @Override public void onDisconnected(String r) { reason = r; }
        @Override public void onAgentStateChanged(boolean connected) {}
        @Override public void onGuestClipboardText(String text) {}
        @Override public void onIncomingFileOffer(int id, String name, long size) {}
        @Override public void onFileXferNotice(String message) {}
        @Override public void onInputsLost() { inputsLost++; }
        @Override public void onGuestClipboardTooLarge() {}
    }

    private static final class Rig {
        final Fake main = new Fake(), display = new Fake(), inputs = new Fake(),
                cursor = new Fake(), playback = new Fake(), record = new Fake();
        final Events events = new Events();
        final SpiceSession session = new SpiceSession(new Profile(), new GlobalSettings(), new LogRing(64),
                DisplayBudget.forHeapMb(128), main.channel, display.channel, inputs.channel, cursor.channel,
                playback.channel, record.channel, null, null, null, null, null, 0, null);

        Rig() {
            session.setListener(events);
            session.start();
        }
    }

    private static int sessionThreads() {
        int n = 0;
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            if (e.getKey().getName().startsWith("retespice-") && e.getKey().isAlive()) n++;
        }
        return n;
    }

    private static boolean threadsGone() throws Exception {
        for (int i = 0; i < 100 && sessionThreads() > 0; i++) Thread.sleep(50);
        return sessionThreads() == 0;
    }

    private static void failureEndsOnlyTheSession() throws Exception {
        for (int i = 0; i < 4; i++) {
            Rig r = new Rig();
            check(sessionThreads() >= 8, "session threads run");
            Fake f = i == 0 ? r.cursor : i == 1 ? r.display : i == 2 ? r.playback : r.inputs;
            f.fail(new OutOfMemoryError("test"));
            check(threadsGone(), "no memory on channel " + i + " ends every thread");
            check(r.session.isClosed() && r.events.reason != null && r.events.reason.contains("out of memory"),
                    "no memory on channel " + i + " is reported: " + r.events.reason);
        }
    }

    private static void lostMainEndsEveryThread() throws Exception {
        Rig r = new Rig();
        r.main.fail(new IOException("server gone"));
        check(threadsGone(), "a lost main channel ends every thread");
        check(r.session.isClosed() && r.events.reason != null && r.events.reason.contains("server gone"),
                "a lost main channel is reported");
    }

    private static void lostInputsAreReported() throws Exception {
        Rig r = new Rig();
        r.inputs.fail(new IOException("no inputs"));
        for (int i = 0; i < 60 && r.events.inputsLost == 0; i++) Thread.sleep(50);
        check(r.events.inputsLost == 1 && !r.session.isClosed(), "lost inputs are reported once, the picture goes on");
        r.session.close();
        check(threadsGone(), "threads end after lost inputs");
        check(r.events.inputsLost == 1, "closing does not report lost inputs");
    }

    private static int count(byte[] sent, int type) {
        int n = 0;
        for (int at = 0; at + SpiceProto.FULL_HEADER_SIZE <= sent.length;
                at += SpiceProto.FULL_HEADER_SIZE + (int) SpiceProto.getU32LE(sent, at + 10)) {
            if (SpiceProto.getU16LE(sent, at + 8) == type) n++;
        }
        return n;
    }

    /** Two fingers go down at y=100, move 60 down, one is lifted and the other moves on: T087. */
    private static void fingersLeftOver() throws Exception {
        for (final String mode : new String[] { "direct", "touchpad", "zoom" }) {
            for (int lifted = 0; lifted < 2; lifted++) {
                final Rig r = new Rig();
                r.session.currentMouseMode = SpiceProto.MOUSE_MODE_CLIENT;
                final float[] pan = new float[2];
                final float[] jump = new float[1];
                ViewerTouchController t = new ViewerTouchController(new ViewerTouchController.Host() {
                    @Override public SpiceSession session() { return r.session; }
                    @Override public ViewportMath.ViewerLayout currentLayout() {
                        return ViewportMath.computeViewerLayout("1:1", new ViewportMath.RectI(0, 0, 800, 600),
                                800, 600, 1f, 0f, 0f, 0);
                    }
                    @Override public int guestWidth() { return 800; }
                    @Override public int guestHeight() { return 600; }
                    @Override public int activeHeadIndex() { return 0; }
                    @Override public int imeBottomPx() { return 0; }
                    @Override public int viewHeightPx() { return 600; }
                    @Override public float zoom() { return 2f; }
                    @Override public void setZoomAndPan(float z, float x, float y) {
                        jump[0] = Math.max(jump[0], Math.abs(x - pan[0]) + Math.abs(y - pan[1]));
                        pan[0] = x;
                        pan[1] = y;
                    }
                    @Override public float panX() { return pan[0]; }
                    @Override public float panY() { return pan[1]; }
                    @Override public boolean isZoomMode() { return "zoom".equals(mode); }
                    @Override public boolean isTouchpadMode() { return "touchpad".equals(mode); }
                    @Override public boolean isPointerTaken() { return false; }
                    @Override public void onVirtualCursorMoved(int gx, int gy) {}
                    @Override public void onUserInteractionStart() {}
                    @Override public void onUserInteractionEnd() {}
                });
                touch(t, MotionEvent.ACTION_DOWN, 100, 100);
                touch(t, MotionEvent.ACTION_POINTER_DOWN | 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT, 100, 100, 500, 100);
                for (int y = 110; y <= 160; y += 10) touch(t, MotionEvent.ACTION_MOVE, 100, y, 500, y);
                touch(t, MotionEvent.ACTION_POINTER_UP | lifted << MotionEvent.ACTION_POINTER_INDEX_SHIFT, 100, 160, 500, 160);
                Thread.sleep(150);
                int moves = count(r.inputs.sent(), SpiceProto.MSGC_INPUTS_MOUSE_POSITION);
                int x = lifted == 0 ? 500 : 100;
                for (int y = 170; y <= 260; y += 10) touch(t, MotionEvent.ACTION_MOVE, x, y);
                touch(t, MotionEvent.ACTION_UP, x, 260);
                Thread.sleep(150);
                byte[] sent = r.inputs.sent();
                String what = mode + ", finger " + lifted + " lifted first: ";
                if ("zoom".equals(mode)) {
                    check(jump[0] <= 20f, what + "the picture does not jump, most " + jump[0]);
                } else {
                    int wheel = count(sent, SpiceProto.MSGC_INPUTS_MOUSE_PRESS);
                    check(wheel == 2, what + "two wheel steps and no other button, presses " + wheel);
                    check(count(sent, SpiceProto.MSGC_INPUTS_MOUSE_POSITION) == moves, what + "the pointer stays");
                }
                r.session.close();
                check(threadsGone(), what + "threads end");
            }
        }
    }

    private static void touch(ViewerTouchController t, int action, float... xy) {
        int n = xy.length / 2;
        MotionEvent.PointerProperties[] p = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] c = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            p[i] = new MotionEvent.PointerProperties();
            p[i].id = i;
            p[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            c[i] = new MotionEvent.PointerCoords();
            c[i].x = xy[2 * i];
            c[i].y = xy[2 * i + 1];
            c[i].pressure = 1f;
        }
        long now = SystemClock.uptimeMillis();
        MotionEvent ev = MotionEvent.obtain(now, now, action, n, p, c, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        t.onTouchEvent(ev);
        ev.recycle();
    }

    private static void closeReleasesKeys() throws Exception {
        Rig r = new Rig();
        r.session.sendKey(0x1d, true);
        r.session.sendMouseButton(SpiceProto.MOUSE_BUTTON_LEFT, true);
        for (int i = 0; i < 60 && count(r.inputs.sent(), SpiceProto.MSGC_INPUTS_MOUSE_PRESS) == 0; i++) Thread.sleep(50);
        r.session.close();
        check(threadsGone(), "threads end after a close");
        check(count(r.inputs.sent(), SpiceProto.MSGC_INPUTS_KEY_UP) == 1
                && count(r.inputs.sent(), SpiceProto.MSGC_INPUTS_MOUSE_RELEASE) == 1,
                "a close releases the key and the button that are down");
    }

    private static void closeDoesNotWait() throws Exception {
        Rig r = new Rig();
        r.session.sendKey(0x1d, true);
        for (int i = 0; i < 60 && count(r.inputs.sent(), SpiceProto.MSGC_INPUTS_KEY_DOWN) == 0; i++) Thread.sleep(50);
        r.inputs.stall();
        r.main.stall();
        r.session.sendKey(0x1e, true);
        Thread.sleep(300);
        long t0 = System.nanoTime();
        r.session.close();
        long ms = (System.nanoTime() - t0) / 1000000L;
        check(ms < 200, "close returns at once with a stalled server, ms=" + ms);
        check(threadsGone(), "threads end with a stalled server");
    }

    private static void recordRestarts() throws Exception {
        Fake f = new Fake();
        LogRing log = new LogRing(64);
        AudioState.RecordState state = new AudioState.RecordState();
        AudioRecordEngine engine = new AudioRecordEngine(state, log);
        engine.start(f.channel, 1, 44100);
        for (int i = 0; i < 60 && state.packetsTx == 0; i++) Thread.sleep(50);
        check(state.packetsTx > 0, "the microphone records " + log.snapshotText());
        int most = 0;
        for (int i = 0; i < 100; i++) {
            engine.start(f.channel, 1, 44100);
            most = Math.max(most, sessionThreads());
            Thread.sleep(i % 10);
        }
        check(sessionThreads() > 0, "the last recording runs, most threads at once " + most);
        long before = state.packetsTx;
        for (int i = 0; i < 60 && state.packetsTx == before; i++) Thread.sleep(50);
        check(state.packetsTx > before, "it still records after 100 restarts");
        check(log.size() == 0, "every restart opened the microphone " + log.snapshotText());
        engine.close();
        check(threadsGone(), "no recording thread is left");
        before = state.packetsTx;
        Thread.sleep(200);
        check(state.packetsTx == before, "nothing is recorded after the close");
    }
}
