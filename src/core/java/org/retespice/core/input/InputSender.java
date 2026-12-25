/* SPDX-License-Identifier: MIT */
package org.retespice.core.input;

import java.io.IOException;
import java.util.LinkedList;

import org.retespice.core.diag.LogRing;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;

/**
 * Queue between the UI and the Inputs channel. The UI never waits: one thread in run() does all sending.
 *
 * When the server stops reading, pointer moves and wheel steps merge and key repeats are dropped, but a
 * press or release never is. Past HARD_LIMIT everything is dropped and all held keys are released, so
 * nothing can stay down in the guest.
 */
public final class InputSender implements Runnable {

    public static final int SOFT_LIMIT = 256;
    public static final int HARD_LIMIT = 1024;
    private static final int MAX_WHEEL_STEPS = 32;
    private static final long MOTION_ACK_WAIT_MS = 150L;

    public interface Command {
        void send(SpiceChannel ch) throws IOException;
    }

    public interface Listener {
        /** Called once, when the channel failed and not because of close(). */
        void onInputsLost();
    }

    private static final class Entry {
        final Command cmd;
        int wheel; /* used when cmd is null */

        Entry(Command cmd, int wheel) {
            this.cmd = cmd;
            this.wheel = wheel;
        }
    }

    public final InputTracker tracker = new InputTracker();

    private final Object lock = new Object();
    private final SpiceChannel ch;
    private final LogRing log;
    private final Listener listener;
    private final LinkedList<Entry> queue = new LinkedList<Entry>();
    private final InputsState.MotionCoalescer moves = new InputsState.MotionCoalescer();
    private final InputsState state = new InputsState();
    private long lastMoveMs;
    private volatile int activeButtons;
    private volatile boolean closed;
    private volatile boolean lost;

    /** @param ch null when the server offers no Inputs channel; then everything is ignored */
    public InputSender(SpiceChannel ch, LogRing log, Listener listener) {
        this.ch = ch;
        this.log = log;
        this.listener = listener;
    }

    public boolean isLost() { return lost; }

    /** Buttons as the UI pressed them, before they are sent. */
    public int activeButtons() { return activeButtons; }

    int queued() {
        synchronized (lock) { return queue.size(); }
    }

    // ------------------------------------------------------------------ from the UI

    /** For presses, releases and text. */
    public void enqueue(Command c) {
        synchronized (lock) {
            if (ignored()) return;
            addLocked(new Entry(c, 0));
        }
    }

    /** For what the guest can miss, such as a key repeat. */
    public void enqueueDroppable(Command c) {
        synchronized (lock) {
            if (ignored() || queue.size() >= SOFT_LIMIT) return;
            addLocked(new Entry(c, 0));
        }
    }

    public void moveTo(int x, int y, int displayId) {
        synchronized (lock) {
            if (ignored()) return;
            moves.enqueuePosition(x, y, displayId);
            lock.notifyAll();
        }
    }

    public void moveBy(int dx, int dy) {
        synchronized (lock) {
            if (ignored()) return;
            moves.enqueueMotion(dx, dy);
            lock.notifyAll();
        }
    }

    public void button(final int button, final boolean down) {
        synchronized (lock) {
            if (ignored()) return;
            int bit = InputTracker.buttonToMask(button);
            activeButtons = down ? (activeButtons | bit) : (activeButtons & ~bit);
            // The guest must be at this place when the button changes.
            final int[] at = new int[3];
            final boolean moved = moves.takePosition(at);
            addLocked(new Entry(new Command() {
                @Override public void send(SpiceChannel ch) throws IOException {
                    if (moved) sendPosition(at);
                    tracker.onMouseButton(button, down);
                    int mask = tracker.buttonsMask();
                    if (down) InputsState.sendMousePress(ch, button, mask);
                    else InputsState.sendMouseRelease(ch, button, mask);
                }
            }, 0));
        }
    }

    public void wheel(int steps) {
        synchronized (lock) {
            if (steps == 0 || ignored()) return;
            Entry last = queue.isEmpty() ? null : queue.getLast();
            if (last != null && last.cmd == null && (last.wheel > 0) == (steps > 0)) {
                last.wheel = clampWheel(last.wheel + steps);
            } else if (queue.size() < SOFT_LIMIT) {
                addLocked(new Entry(null, clampWheel(steps)));
            }
        }
    }

    private static int clampWheel(int steps) {
        return Math.max(-MAX_WHEEL_STEPS, Math.min(MAX_WHEEL_STEPS, steps));
    }

    public void key(final int make, final boolean down) {
        if (make == 0) return;
        enqueue(new Command() {
            @Override public void send(SpiceChannel ch) throws IOException {
                tracker.onKey(make, down);
                if (down) InputsState.sendKeyDown(ch, make);
                else InputsState.sendKeyUp(ch, make);
            }
        });
    }

    public void releaseAll() {
        synchronized (lock) {
            if (ignored()) return;
            activeButtons = 0;
            addLocked(releaseEntry());
        }
    }

    private Entry releaseEntry() {
        return new Entry(new Command() {
            @Override public void send(SpiceChannel ch) throws IOException {
                IOException failed = tracker.releaseAll(ch);
                if (failed != null) throw failed;
            }
        }, 0);
    }

    private boolean ignored() { return closed || lost || ch == null; }

    private void addLocked(Entry e) {
        if (queue.size() >= HARD_LIMIT) {
            queue.clear();
            activeButtons = 0;
            queue.addLast(releaseEntry());
            log.append("[Inputs] The server does not read; waiting input dropped, keys released");
        }
        queue.addLast(e);
        lock.notifyAll();
    }

    // ------------------------------------------------------------------ from the channel

    public void handleMsg(int type, byte[] body) {
        synchronized (lock) {
            state.handleMsg(type, body);
            lock.notifyAll();
        }
    }

    /** True when the caller should ask the server for client mouse mode now. */
    public boolean shouldRequestClientMouse(long supported, long current) {
        synchronized (lock) { return state.shouldRequestClientMouseOnce(supported, current); }
    }

    public void clientMouseRequested() {
        synchronized (lock) { state.clientMouseReqSent = true; }
    }

    public void fail(Exception cause) {
        synchronized (lock) {
            if (closed || lost) return;
            lost = true;
            queue.clear();
            moves.clear();
            lock.notifyAll();
        }
        log.append("Inputs channel lost: " + cause.getMessage());
        listener.onInputsLost();
    }

    // ------------------------------------------------------------------ sending thread

    /** Drops what waits and ends run(), which releases held keys first. */
    public void close() {
        synchronized (lock) {
            closed = true;
            queue.clear();
            moves.clear();
            lock.notifyAll();
        }
    }

    @Override
    public void run() {
        int[] at = new int[3];
        int[] by = new int[2];
        try {
            while (true) {
                Entry e = null;
                boolean position = false;
                synchronized (lock) {
                    while (true) {
                        if (closed || lost) return;
                        if (!queue.isEmpty()) {
                            e = queue.removeFirst();
                            break;
                        }
                        if (!moves.hasPending()) {
                            lock.wait();
                        } else if (state.motionsInFlight < InputsState.MOTION_ACK_LIMIT
                                || System.currentTimeMillis() - lastMoveMs > MOTION_ACK_WAIT_MS) {
                            position = moves.takePosition(at);
                            if (!position) moves.takeMotion(by);
                            break;
                        } else {
                            lock.wait(20L);
                        }
                    }
                }
                try {
                    if (e != null) sendEntry(e);
                    else if (position) sendPosition(at);
                    else {
                        InputsState.sendMouseMotion(ch, by[0], by[1], tracker.buttonsMask());
                        moveSent();
                    }
                } catch (IOException ex) {
                    fail(ex);
                } catch (RuntimeException ex) {
                    log.append("[Inputs] Command failed: " + ex);
                }
            }
        } catch (InterruptedException ignored) {
            /* the session ends */
        } finally {
            // Keys and buttons still down would stay down in the guest.
            if (!lost) tracker.releaseAll(ch);
        }
    }

    private void sendEntry(Entry e) throws IOException {
        if (e.cmd != null) {
            e.cmd.send(ch);
            return;
        }
        int button = e.wheel > 0 ? SpiceProto.MOUSE_BUTTON_UP : SpiceProto.MOUSE_BUTTON_DOWN;
        for (int i = Math.abs(e.wheel); i > 0; i--) {
            int mask = tracker.buttonsMask();
            ch.writeMsgBuffered(SpiceProto.MSGC_INPUTS_MOUSE_PRESS,
                    InputsState.encodeMouseButton(button, mask | InputTracker.buttonToMask(button)));
            ch.writeMsgBuffered(SpiceProto.MSGC_INPUTS_MOUSE_RELEASE,
                    InputsState.encodeMouseButton(button, mask));
        }
        ch.flushTx();
    }

    private void sendPosition(int[] at) throws IOException {
        InputsState.sendMousePosition(ch, at[0], at[1], tracker.buttonsMask(), at[2]);
        moveSent();
    }

    private void moveSent() {
        synchronized (lock) {
            state.motionsInFlight++;
            lastMoveMs = System.currentTimeMillis();
        }
    }
}
