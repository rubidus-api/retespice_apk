/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.os.Process;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

import org.retespice.core.Leftovers;
import org.retespice.core.Quiet;
import org.retespice.core.agent.AgentChannel;
import org.retespice.core.agent.VdAgent;
import org.retespice.core.audio.AudioState;
import org.retespice.core.codec.CodecException;
import org.retespice.core.config.GlobalSettings;
import org.retespice.core.config.Profile;
import org.retespice.core.cursor.CursorState;
import org.retespice.core.diag.LogRing;
import org.retespice.core.display.DisplayBudget;
import org.retespice.core.display.DisplayState;
import org.retespice.core.input.InputSender;
import org.retespice.core.input.InputTracker;
import org.retespice.core.input.InputsState;
import org.retespice.core.input.XtScancode;
import org.retespice.core.proto.SpiceChannel;
import org.retespice.core.proto.SpiceProto;
import org.retespice.core.video.VideoNegotiator;
import org.retespice.core.video.StreamReport;
import org.retespice.core.webdav.WebDavServer;

/**
 * Holds a live SPICE session (Main, Display, Inputs, Cursor channels), runs background
 * reader threads, a FIFO input-tx queue, and a separate agent-tx queue for vdagent
 * (auto-resize, clipboard, file transfer) so transfers never stall input.
 * Passwords are never retained here.
 */
final class SpiceSession implements Closeable {

    private static final long RELEASE_KEYS_MS = 300L;

    interface SessionListener {
        void onFrameDirty();
        void onCursorChanged();
        void onDisconnected(String reason);
        void onAgentStateChanged(boolean connected);
        void onGuestClipboardText(String text);
        void onIncomingFileOffer(int xferId, String safeName, long sizeBytes);
        void onFileXferNotice(String message);
        /** The guest no longer gets keys, mouse or touch, although the picture goes on. */
        void onInputsLost();
        void onGuestClipboardTooLarge();
    }

    private static final Object ACTIVE_LOCK = new Object();
    private static SpiceSession activeSession;

    static void setActive(SpiceSession session) {
        SpiceSession prev;
        synchronized (ACTIVE_LOCK) {
            prev = activeSession;
            activeSession = session;
        }
        if (prev != null && prev != session) {
            prev.close();
        }
    }

    static SpiceSession getActive() {
        synchronized (ACTIVE_LOCK) {
            return activeSession;
        }
    }

    static void clearActive(SpiceSession expected) {
        synchronized (ACTIVE_LOCK) {
            if (activeSession == expected) {
                activeSession = null;
            }
        }
    }

    final Profile profile;
    /** True when the server took the connection without a password. */
    volatile boolean openAccess;
    /**
     * The settings of the app, for the UI thread alone. A change reaches the threads of the session
     * through settingsChanged(); until then they work with the copy from before.
     */
    final GlobalSettings settings;
    private final boolean webdavReadonly;
    final LogRing logRing;
    final DisplayBudget budget;
    final DisplayState display;
    final VideoPipeline video;
    final CursorState cursor = new CursorState();
    final InputSender inputs;
    final InputTracker tracker;
    final AgentChannel agent;
    final SpiceChannel mainCh;
    final SpiceChannel displayCh;
    final SpiceChannel inputsCh;
    final SpiceChannel cursorCh;
    final SpiceChannel playbackCh;
    final SpiceChannel recordCh;
    final SpiceChannel webdavCh;
    final SpiceChannel.MainInit mainInit;
    final SpiceChannel.ChannelId[] channels;
    private final Runnable onPersistSettings;
    private final File webdavDir;

    /* Audio & WebDAV state */
    private final AudioState.PlaybackState playbackState = new AudioState.PlaybackState();
    private final AudioState.RecordState recordState = new AudioState.RecordState();
    private final AudioPlaybackEngine playbackEngine = new AudioPlaybackEngine();
    private final AudioRecordEngine recordEngine;
    private volatile WebDavServer webDavServer;
    private final WebDavServer.MuxDemux webDavDemux = new WebDavServer.MuxDemux();
    private volatile boolean webdavPortOpened;

    private int cursorDecodeErrCount;
    volatile int renderFps;
    /** "GL", "HW" or "SW" canvas. */
    volatile String renderPath = "";

    /* Synchronized vdagent Unicode clipboard-paste state */
    private final Object unicodePasteLock = new Object();
    private int unicodePasteSeq;
    private int unicodePasteServedSeq;

    private final StreamReport.Clock mmClock = new StreamReport.Clock();

    volatile long supportedMouseModes;
    volatile long currentMouseMode;

    private final AtomicBoolean closed = new AtomicBoolean(false);

    int activeMouseButtonsMask() {
        return inputs.activeButtons();
    }

    private volatile SessionListener listener;
    private volatile String disconnectReason;
    private volatile boolean started;
    private volatile Thread mainThread;
    private volatile Thread inputsThread;
    private volatile Thread cursorThread;
    private volatile Thread playbackThread;
    private volatile Thread recordThread;
    private volatile Thread webdavThread;
    private volatile Thread inputTxThread;
    private volatile Thread agentTxThread;

    SpiceSession(
            Profile profile,
            GlobalSettings settings,
            LogRing logRing,
            DisplayBudget budget,
            SpiceChannel mainCh,
            SpiceChannel displayCh,
            SpiceChannel inputsCh,
            SpiceChannel cursorCh,
            SpiceChannel playbackCh,
            SpiceChannel recordCh,
            SpiceChannel webdavCh,
            File webdavDir,
            SpiceChannel.MainInit mainInit,
            SpiceChannel.ChannelId[] channels,
            Runnable onPersistSettings,
            int videoDecMask,
            File receivedDir) {
        this.profile = profile;
        this.settings = settings;
        this.webdavReadonly = settings.webdavReadonly;
        this.logRing = logRing;
        this.budget = budget;
        this.display = new DisplayState(budget);
        this.mainCh = mainCh;
        this.displayCh = displayCh;
        this.inputsCh = inputsCh;
        this.cursorCh = cursorCh;
        this.playbackCh = playbackCh;
        this.recordCh = recordCh;
        this.webdavCh = webdavCh;
        this.webdavDir = webdavDir;
        this.mainInit = mainInit;
        if (settings.streamReport && mainInit != null) {
            mmClock.set(mainInit.multiMediaTime, mainInit.multiMediaNanos / 1000000L);
            display.mmClock = mmClock;
        }
        this.channels = channels;
        this.onPersistSettings = onPersistSettings;
        this.recordEngine = new AudioRecordEngine(recordState, logRing);
        this.inputs = new InputSender(inputsCh, logRing, new InputSender.Listener() {
            @Override public void onInputsLost() {
                SessionListener l = listener;
                if (l != null) l.onInputsLost();
            }
        });
        this.tracker = inputs.tracker;
        this.agent = new AgentChannel(new AgentLink(), new AgentHost(), settings.copy(), logRing, receivedDir);
        this.video = new VideoPipeline(display, displayCh, budget, videoDecMask, logRing, new VideoPipeline.Host() {
            @Override public Thread spawn(String name, Runnable r) { return spawnDaemon(name, r); }
            @Override public void onFrame() {
                SessionListener l = listener;
                if (l != null && !closed.get()) l.onFrameDirty();
            }
            @Override public void onGuestSize(int w, int h) { agent.guestSizeChanged(w, h); }
            @Override public void onLost(String reason) {
                if (closed.get()) return;
                notifyDisconnected(reason);
                close();
            }
        });

        if (mainInit != null) {
            this.supportedMouseModes = mainInit.supportedMouseModes;
            this.currentMouseMode = mainInit.currentMouseMode;
        }
    }

    /** Call on the UI thread after changing settings: tells the session and saves. */
    void persistSettings() {
        settingsChanged();
        if (onPersistSettings != null) onPersistSettings.run();
    }

    /** Call on the UI thread when somebody else has changed and saved the settings. */
    void settingsChanged() { agent.useSettings(settings.copy()); }

    /** Does nothing when another screen has taken over already. */
    void removeListener(SessionListener l) {
        if (listener == l) listener = null;
    }

    void setListener(SessionListener l) {
        this.listener = l;
        if (l != null) {
            if (disconnectReason != null) {
                l.onDisconnected(disconnectReason);
            }
            if (agent.isConnected()) {
                l.onAgentStateChanged(true);
            }
            for (AgentChannel.Offer o : agent.openOffers()) l.onIncomingFileOffer(o.id, o.name, o.size);
            if (inputs.isLost() && !closed.get()) l.onInputsLost();
            boolean hasPrimary;
            synchronized (display.lock) {
                hasPrimary = (display.primarySurface() != null);
            }
            if (hasPrimary) {
                l.onFrameDirty();
            }
        }
    }

    boolean isClosed() {
        return closed.get();
    }

    boolean isAgentConnected() {
        return agent.isConnected();
    }

    boolean isServerMouseMode() {
        return currentMouseMode == SpiceProto.MOUSE_MODE_SERVER;
    }

    String disconnectReason() {
        return disconnectReason;
    }

    synchronized void start() {
        if (started || closed.get()) return;
        started = true;
        try {
            startThreads();
        } catch (Throwable t) {
            fail("start", t);
        }
    }

    private void startThreads() {
        SpiceChannel[] all = { mainCh, displayCh, inputsCh, cursorCh, playbackCh, recordCh, webdavCh };
        for (SpiceChannel ch : all) {
            if (ch != null) waitForever(ch);
        }

        agentTxThread = spawnDaemon("retespice-agent-tx", new Runnable() {
            @Override public void run() {
                try {
                    agent.runSender();
                } catch (InterruptedException ignored) {
                    /* the session ends */
                }
            }
        });
        mainThread = spawnDaemon("retespice-main", new Runnable() {
            @Override public void run() { runMainLoop(); }
        });
        video.start();
        if (inputsCh != null) {
            inputsThread = spawnDaemon("retespice-inputs", new Runnable() {
                @Override public void run() { runInputsLoop(); }
            });
            inputTxThread = spawnDaemon("retespice-input-tx", new Runnable() {
                @Override public void run() {
                    raisePriority(logRing);
                    inputs.run();
                }
            });
        }
        if (cursorCh != null) {
            cursorThread = spawnDaemon("retespice-cursor", new Runnable() {
                @Override public void run() { runCursorLoop(); }
            });
        }
        if (playbackCh != null) {
            playbackThread = spawnDaemon("retespice-playback", new Runnable() {
                @Override public void run() { runPlaybackLoop(); }
            });
        }
        if (recordCh != null) {
            recordThread = spawnDaemon("retespice-record", new Runnable() {
                @Override public void run() { runRecordLoop(); }
            });
        }
        if (webdavCh != null && webdavDir != null) {
            try {
                WebDavServer.LocalFileBackend backend = new WebDavServer.LocalFileBackend(webdavDir);
                if (!webdavReadonly) {
                    spawnDaemon("retespice-cleanup", new Runnable() {
                        @Override public void run() { Leftovers.clean(webdavDir, Leftovers.SHARED); }
                    });
                }
                final SpiceChannel wd = webdavCh;
                webDavServer = new WebDavServer(backend, webdavReadonly,
                        new WebDavServer.TxCallback() {
                            @Override public void onTxMuxFrame(byte[] muxFrame) throws IOException {
                                wd.sendSpiceVmcData(muxFrame, 0, muxFrame.length);
                            }
                        });
                webdavThread = spawnDaemon("retespice-webdav", new Runnable() {
                    @Override public void run() { runWebDavLoop(); }
                });
            } catch (IOException ex) {
                logRing.append("[WebDAV] init failed: " + ex.getMessage());
            }
        }
    }

    /** Every thread of the session starts here: what it does not handle ends this session, not the app. */
    private Thread spawnDaemon(final String name, final Runnable r) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    r.run();
                } catch (Throwable failure) {
                    fail(name, failure);
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Ends the session after a failure that no channel can handle, such as no memory. */
    void fail(String where, Throwable failure) {
        try {
            if (!closed.get()) {
                notifyDisconnected(failure instanceof OutOfMemoryError
                        ? "out of memory (" + where + ")" : where + ": " + failure);
            }
        } catch (Throwable ignored) {
            // Out of memory again: closing below is what frees it.
        } finally {
            close();
        }
    }

    private void waitForever(SpiceChannel ch) {
        try {
            ch.setReadTimeout(0);
        } catch (IOException ex) {
            logRing.append("Read limit not lifted: " + ex.getMessage()); // reading fails next and says why
        }
    }

    static void raisePriority(LogRing log) {
        try {
            Process.setThreadPriority(-2);
        } catch (RuntimeException ex) {
            log.append("Thread priority not raised: " + ex.getMessage());
        }
    }

    /* ================= input ================= */

    void sendMouseMoveAbsolute(int gx, int gy, int displayId) { inputs.moveTo(gx, gy, displayId); }

    void sendMouseMoveRelative(int dx, int dy) { inputs.moveBy(dx, dy); }

    void sendMouseButton(int button, boolean down) { inputs.button(button, down); }

    void sendMouseWheel(int steps) { inputs.wheel(Math.max(-8, Math.min(8, steps))); }

    void sendKey(int xtMake, boolean down) { inputs.key(xtMake, down); }

    void sendKeyRepeatDown(final int xtMake) {
        if (xtMake == 0) return;
        inputs.enqueueDroppable(new InputSender.Command() {
            @Override public void send(SpiceChannel ch) throws IOException {
                tracker.onKey(xtMake, true);
                InputsState.sendKeyDown(ch, xtMake);
            }
        });
    }

    void sendKeyWithModifiers(
            final int xtMake, final boolean down,
            final boolean needCtrl, final boolean needAlt,
            final boolean needShift, final boolean needMeta) {
        if (xtMake == 0) return;
        final int[] mods = {
            needCtrl ? XtScancode.LCTRL : 0, needAlt ? XtScancode.LALT : 0,
            needShift ? XtScancode.LSHIFT : 0, needMeta ? XtScancode.LWIN : 0
        };
        inputs.enqueue(new InputSender.Command() {
            @Override public void send(SpiceChannel ch) throws IOException {
                if (down) {
                    for (int i = 0; i < mods.length; i++) hold(ch, mods[i], true);
                    hold(ch, xtMake, true);
                } else {
                    hold(ch, xtMake, false);
                    for (int i = mods.length - 1; i >= 0; i--) hold(ch, mods[i], false);
                }
                ch.flushTx();
            }
        });
    }

    private void hold(SpiceChannel ch, int xtMake, boolean down) throws IOException {
        if (xtMake == 0) return;
        tracker.onKey(xtMake, down);
        if (down) InputsState.sendKeyDownBuffered(ch, xtMake);
        else InputsState.sendKeyUpBuffered(ch, xtMake);
    }

    void sendKeyTap(int xtMake) { sendTaps(xtMake, 1); }

    void sendBackspaces(int count) { sendTaps(XtScancode.BACKSPACE, count); }

    void sendForwardDeletes(int count) { sendTaps(XtScancode.DELETE, count); }

    private void sendTaps(final int xtMake, int count) {
        final int n = Math.min(64, count);
        if (xtMake == 0 || n <= 0) return;
        inputs.enqueue(new InputSender.Command() {
            @Override public void send(SpiceChannel ch) throws IOException {
                for (int i = 0; i < n; i++) {
                    InputsState.sendKeyDownBuffered(ch, xtMake);
                    InputsState.sendKeyUpBuffered(ch, xtMake);
                }
                ch.flushTx();
            }
        });
    }

    void sendAsciiText(final String text) {
        if (text == null || text.length() == 0) return;
        inputs.enqueue(new InputSender.Command() {
            @Override public void send(SpiceChannel ch) throws IOException { typeAscii(ch, text); }
        });
    }

    private static void typeAscii(SpiceChannel ch, String text) throws IOException {
        for (int i = 0; i < text.length(); i++) {
            int packed = XtScancode.asciiToKey(text.charAt(i));
            if (packed == 0) continue;
            boolean shift = (packed & XtScancode.SHIFT_FLAG) != 0;
            int make = packed & ~XtScancode.SHIFT_FLAG;
            if (shift) InputsState.sendKeyDownBuffered(ch, XtScancode.LSHIFT);
            InputsState.sendKeyDownBuffered(ch, make);
            InputsState.sendKeyUpBuffered(ch, make);
            if (shift) InputsState.sendKeyUpBuffered(ch, XtScancode.LSHIFT);
        }
        ch.flushTx();
    }

    boolean canUnicodeClipboardPaste() { return agent.canPushClipboard(); }

    void sendHangulAs2Beolsik(String text) {
        sendAsciiText(XtScancode.hangulTo2BeolsikAscii(text));
    }

    void sendUnicodeTextViaClipboard(final String text) {
        if (text == null || text.length() == 0) return;
        if (!canUnicodeClipboardPaste()) {
            sendHangulAs2Beolsik(text);
            return;
        }
        inputs.enqueue(new InputSender.Command() {
            @Override public void send(SpiceChannel ch) throws IOException {
                try {
                    if (!offerPaste(text)) {
                        typeAscii(ch, XtScancode.hangulTo2BeolsikAscii(text));
                        return;
                    }
                    Thread.sleep(15L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                InputsState.sendKeyDownBuffered(ch, XtScancode.LCTRL);
                InputsState.sendKeyDownBuffered(ch, 0x2F /* V */);
                InputsState.sendKeyUpBuffered(ch, 0x2F /* V */);
                InputsState.sendKeyUpBuffered(ch, XtScancode.LCTRL);
                ch.flushTx();
            }
        });
    }

    /** Puts the text on the guest clipboard. False when the guest does not fetch it within 250 ms. */
    private boolean offerPaste(String text) throws InterruptedException {
        int mySeq;
        synchronized (unicodePasteLock) {
            mySeq = ++unicodePasteSeq;
            unicodePasteServedSeq = 0;
        }
        if (!agent.pushClipboard(text)) return false;
        long deadline = System.nanoTime() / 1000000L + 250L;
        synchronized (unicodePasteLock) {
            while (!closed.get() && unicodePasteServedSeq != mySeq) {
                long rem = deadline - System.nanoTime() / 1000000L;
                if (rem <= 0L) return false;
                unicodePasteLock.wait(rem);
            }
            return !closed.get();
        }
    }

    void sendCtrlAltDel() {
        inputs.enqueue(new InputSender.Command() {
            @Override public void send(SpiceChannel ch) throws IOException { InputsState.sendCtrlAltDel(ch); }
        });
    }

    void releaseAllInputs() { inputs.releaseAll(); }

    /* ================= guest agent ================= */

    private final class AgentLink implements AgentChannel.Link {
        @Override public void start(int tokens) throws IOException { mainCh.sendAgentStart(tokens); }
        @Override public void data(byte[] chunk) throws IOException { mainCh.sendAgentData(chunk); }
        @Override public void tokens(int count) throws IOException { mainCh.sendAgentTokens(count); }
    }

    private final class AgentHost implements AgentChannel.Host {
        @Override public void onAgentState(boolean connected) {
            SessionListener l = listener;
            if (l != null) l.onAgentStateChanged(connected);
        }
        @Override public void onGuestClipboard(String text) {
            SessionListener l = listener;
            if (l != null) l.onGuestClipboardText(text);
        }
        @Override public void onGuestClipboardTooLarge() {
            SessionListener l = listener;
            if (l != null) l.onGuestClipboardTooLarge();
        }
        @Override public void onClipboardServed() {
            synchronized (unicodePasteLock) {
                unicodePasteServedSeq = unicodePasteSeq;
                unicodePasteLock.notifyAll();
            }
        }
        @Override public void onFileOffer(int id, String name, long size) {
            SessionListener l = listener;
            if (l != null) l.onIncomingFileOffer(id, name, size);
        }
        @Override public void onNotice(String message) {
            SessionListener l = listener;
            if (l != null) l.onFileXferNotice(message);
        }
    }

    boolean sendMonitorsConfig(int width, int height, boolean force) {
        return agent.sendMonitors(width, height, force);
    }

    boolean applyCustomResolution(int width, int height, boolean keepFixed) {
        settings.forceResolution = keepFixed;
        settings.forcedWidth = width;
        settings.forcedHeight = height;
        settings.normalize();
        persistSettings();
        return agent.forceResolution(settings.forcedWidth, settings.forcedHeight);
    }

    boolean redrawGuestScreen(final int curW, final int curH) {
        if (!agent.isConnected() || curW < 320 || curH < 200) return false;
        agent.sendMonitors(Math.max(320, curW - 8), curH, true);
        spawnDaemon("retespice-redraw-bounce", new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException ignored) {
                    return;
                }
                agent.sendMonitors(curW, curH, true);
            }
        });
        return true;
    }

    boolean pushHostClipboardText(String text) { return agent.pushClipboard(text); }

    void respondIncomingDownload(int xferId, boolean accept) { agent.answerOffer(xferId, accept); }

    /** Finds and reads the file off the UI thread: a file in the cloud can take a while. */
    interface UploadSource {
        String name() throws IOException;
        long size() throws IOException;
        InputStream open() throws IOException;
        /** Shows the user why nothing is sent; cause is null when the guest takes no files now. */
        void onRefused(Exception cause);
        void onStarted(String name);
    }

    void uploadFile(final UploadSource src) {
        spawnDaemon("retespice-upload", new Runnable() {
            @Override public void run() {
                InputStream in = null;
                try {
                    if (!agent.takesFiles()) {
                        src.onRefused(null);
                        return;
                    }
                    String name = src.name();
                    long size = src.size();
                    in = src.open();
                    src.onStarted(name);
                    if (!agent.upload(name, size, in)) src.onRefused(null);
                } catch (InterruptedException ignored) {
                    /* the session ends */
                } catch (IOException ex) {
                    src.onRefused(ex);
                } catch (RuntimeException ex) { // what a document provider throws, such as SecurityException
                    src.onRefused(ex);
                } finally {
                    Quiet.close(in);
                }
            }
        });
    }

    private void runMainLoop() {
        if (mainInit != null && mainInit.agentConnected != 0L) {
            int initTok = mainInit.agentTokens > 0L ? (int) mainInit.agentTokens : VdAgent.DEFAULT_RX_TOKENS;
            agent.connected(initTok);
        }
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = mainCh.readMsg(hdr);
                mainCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        if (type == SpiceProto.MSG_MAIN_MOUSE_MODE && subBody.length >= 4) {
                            long sup;
                            long cur;
                            if (subBody.length >= 8) {
                                sup = SpiceProto.getU32LE(subBody, 0);
                                cur = SpiceProto.getU32LE(subBody, 4);
                            } else {
                                sup = SpiceProto.getU16LE(subBody, 0);
                                cur = SpiceProto.getU16LE(subBody, 2);
                            }
                            boolean changed = (sup != supportedMouseModes || cur != currentMouseMode);
                            supportedMouseModes = sup;
                            currentMouseMode = cur;
                            if (changed) {
                                logRing.append("Mouse mode: cur=" + cur + " sup=" + sup);
                            }
                            if (inputs.shouldRequestClientMouse(sup, cur)) {
                                mainCh.sendMouseModeRequest(SpiceProto.MOUSE_MODE_CLIENT);
                            }
                        } else if (type == SpiceProto.MSG_MAIN_MULTI_MEDIA_TIME && subBody.length >= 4) {
                            mmClock.set(SpiceProto.getU32LE(subBody, 0), System.nanoTime() / 1000000L);
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED) {
                            agent.connected(VdAgent.DEFAULT_RX_TOKENS);
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_CONNECTED_TOKENS) {
                            int tok = (subBody.length >= 4)
                                    ? (int) SpiceProto.getU32LE(subBody, 0) : VdAgent.DEFAULT_RX_TOKENS;
                            agent.connected(tok);
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_DISCONNECTED) {
                            agent.disconnected();
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_TOKEN && subBody.length >= 4) {
                            agent.addTokens(SpiceProto.getU32LE(subBody, 0));
                        } else if (type == SpiceProto.MSG_MAIN_AGENT_DATA) {
                            agent.receive(subBody);
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                notifyDisconnected("Main channel: " + ex.getMessage());
                close();
            }
        }
    }

    private void runInputsLoop() {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = inputsCh.readMsg(hdr);
                inputsCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        inputs.handleMsg(type, subBody);
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) inputs.fail(ex);
        }
    }

    private void runCursorLoop() {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = cursorCh.readMsg(hdr);
                cursorCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        try {
                            synchronized (cursor.lock) {
                                cursor.handleMsg(type, subBody);
                            }
                        } catch (CodecException ex) {
                            cursorDecodeErrCount++;
                            if (cursorDecodeErrCount <= 8 || (cursorDecodeErrCount & (cursorDecodeErrCount - 1)) == 0) {
                                logRing.append("[Cursor] decode error #" + cursorDecodeErrCount
                                        + " msg=" + type + " size=" + (subBody == null ? 0 : subBody.length)
                                        + ": " + ex.getMessage());
                            }
                        }
                    }
                });
                SessionListener l = listener;
                if (l != null) l.onCursorChanged();
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("Cursor channel closed: " + ex.getMessage());
            }
        }
    }

    private void runPlaybackLoop() {
        final AudioState.PlaybackCallbacks cbs = new AudioState.PlaybackCallbacks() {
            @Override public void onStart(int channels, int freq, int mode) {
                playbackEngine.start(channels, freq, mode);
                logRing.append("[Audio] Playback start " + freq + "Hz " + channels + "ch " + AudioState.modeName(mode));
            }
            @Override public void onStop() {
                playbackEngine.stop();
                logRing.append("[Audio] Playback stop");
            }
            @Override public void onMode(int mode) {
                logRing.append("[Audio] Playback mode=" + AudioState.modeName(mode));
            }
            @Override public void onData(long timeMs, int mode, byte[] data, int off, int len) {
                playbackEngine.writeData(mode, data, off, len);
            }
            @Override public void onVolume(int nchannels, int[] vol) {
                playbackEngine.setVolume(AudioState.volumeToFloat(nchannels, vol));
            }
            @Override public void onMute(boolean muted) {
                playbackEngine.setServerMute(muted);
            }
        };
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = playbackCh.readMsg(hdr);
                playbackCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        try {
                            playbackState.handleMsg(type, subBody, cbs);
                        } catch (RuntimeException ex) {
                            logRing.append("[Audio] playback msg=" + type + " error: " + ex.getMessage());
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("Playback channel closed: " + ex.getMessage());
            }
        } finally {
            playbackEngine.stop();
        }
    }

    private void runRecordLoop() {
        final AudioState.RecordCallbacks cbs = new AudioState.RecordCallbacks() {
            @Override public void onStart(int channels, int freq) {
                recordEngine.start(recordCh, channels, freq);
                logRing.append("[AudioRec] Start " + freq + "Hz " + channels + "ch");
            }
            @Override public void onStop() {
                recordEngine.stop();
                logRing.append("[AudioRec] Stop");
            }
            @Override public void onVolume(int nchannels, int[] vol) {
                /* hardware mic gain managed by Android */
            }
            @Override public void onMute(boolean muted) {
                recordEngine.setMuted(muted);
            }
        };
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = recordCh.readMsg(hdr);
                recordCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) {
                        try {
                            recordState.handleMsg(type, subBody, cbs);
                        } catch (RuntimeException ex) {
                            logRing.append("[AudioRec] msg=" + type + " error: " + ex.getMessage());
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("Record channel closed: " + ex.getMessage());
            }
        } finally {
            recordEngine.stop();
        }
    }

    private void runWebDavLoop() {
        SpiceChannel.MsgHeader hdr = new SpiceChannel.MsgHeader();
        try {
            while (!closed.get()) {
                byte[] body = webdavCh.readMsg(hdr);
                webdavCh.dispatchMsg(hdr, body, new SpiceChannel.SubMsgHandler() {
                    @Override public void onSubMsg(int type, byte[] subBody) throws IOException {
                        if (type == SpiceProto.MSG_PORT_INIT) {
                            WebDavServer.PortInit pi = WebDavServer.parsePortInit(subBody);
                            logRing.append("[WebDAV] PORT_INIT name=" + pi.name + " opened=" + pi.opened);
                            if (WebDavServer.PORT_NAME.equals(pi.name)) {
                                webdavPortOpened = pi.opened;
                                webdavCh.sendPortEvent(SpiceProto.PORT_EVENT_OPENED);
                            }
                        } else if (type == SpiceProto.MSG_PORT_EVENT && subBody.length >= 1) {
                            int ev = subBody[0] & 0xFF;
                            if (ev == SpiceProto.PORT_EVENT_OPENED) {
                                webdavPortOpened = true;
                                logRing.append("[WebDAV] Guest opened port");
                            } else if (ev == SpiceProto.PORT_EVENT_CLOSED) {
                                webdavPortOpened = false;
                                webDavDemux.reset();
                                if (webDavServer != null) webDavServer.closeAll();
                                logRing.append("[WebDAV] Guest closed port");
                            }
                        } else if (type == SpiceProto.MSG_SPICEVMC_DATA && webDavServer != null) {
                            webDavDemux.feed(subBody, 0, subBody.length,
                                    new WebDavServer.FrameCallback() {
                                        @Override public void onFrame(long cid, byte[] pl, int len) throws IOException {
                                            webDavServer.onFrame(cid, pl, len);
                                        }
                                    });
                        }
                    }
                });
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                logRing.append("WebDAV channel closed: " + ex.getMessage());
            }
        } finally {
            if (webDavServer != null) webDavServer.closeAll();
        }
    }

    boolean hasAudioPlayback() {
        return playbackCh != null;
    }

    boolean isAudioMuted() {
        return playbackEngine.isLocalMuted();
    }

    void toggleAudioMute() {
        playbackEngine.setLocalMute(!playbackEngine.isLocalMuted());
    }

    String webdavStatusSummary() {
        WebDavServer.ShareState st = WebDavServer.shareState(
                settings.webdavEnabled,
                webdavDir != null ? webdavDir.getAbsolutePath() : settings.webdavDir,
                webdavCh != null && webdavPortOpened,
                webdavReadonly);
        return st.name();
    }

    private void notifyDisconnected(String reason) {
        if (disconnectReason == null) {
            disconnectReason = reason;
            logRing.append("Disconnected: " + reason);
        }
        SessionListener l = listener;
        if (l != null) {
            l.onDisconnected(reason);
        }
    }

    String shortSummaryLine() {
        int w = 0, h = 0;
        synchronized (display.lock) {
            DisplayState.Surface prim = display.primarySurface();
            if (prim != null) { w = prim.width; h = prim.height; }
        }
        String sec = profile.useTls ? "TLS" : "Plain!";
        String mm = isServerMouseMode() ? "SrvMouse" : "CliMouse";
        String ag = agent.isConnected() ? "Agent:ON" : "Agent:OFF";
        return w + "x" + h + " · " + sec + " · " + mm + " · " + ag;
    }

    String buildStatsText() {
        DisplayState.DisplayStats st;
        int w = 0, h = 0, heads, surfs, cacheN, curCache;
        long cacheB;
        synchronized (display.lock) {
            st = display.stats.copy();
            DisplayState.Surface prim = display.primarySurface();
            if (prim != null) { w = prim.width; h = prim.height; }
            heads = display.headCount();
            surfs = display.surfaceCount();
            cacheN = display.cacheCount();
            cacheB = display.cacheBytes();
        }
        synchronized (cursor.lock) {
            curCache = cursor.cacheSize();
        }
        String decName = video.decoderName();
        long rx = mainCh.rxBytes() + displayCh.rxBytes()
                + (inputsCh != null ? inputsCh.rxBytes() : 0L)
                + (cursorCh != null ? cursorCh.rxBytes() : 0L);
        long tx = mainCh.txBytes() + displayCh.txBytes()
                + (inputsCh != null ? inputsCh.txBytes() : 0L)
                + (cursorCh != null ? cursorCh.txBytes() : 0L);
        StringBuilder sb = new StringBuilder();
        sb.append("Profile: ").append(profile.name).append(" (").append(profile.host).append(':').append(profile.port).append(")\n");
        sb.append("Transport: ").append(displayCh.tlsSummary()).append('\n');
        sb.append("Auth: ").append(mainCh.authMech()).append('\n');
        sb.append("Channels: main=ok display=ok")
          .append(" inputs=").append(inputsCh != null ? "ok" : "none")
          .append(" cursor=").append(cursorCh != null ? "ok" : "none")
          .append(" pb=").append(playbackCh != null ? "ok" : "none")
          .append(" rec=").append(recordCh != null ? "ok" : "none")
          .append(" webdav=").append(webdavCh != null ? "ok" : "none").append('\n');
        sb.append("Audio: pb=").append(AudioState.modeName(playbackState.mode))
          .append(" pkts=").append(playbackState.packetsRx)
          .append(playbackEngine.isLocalMuted() ? " (muted)" : "")
          .append(" | rec pkts=").append(recordState.packetsTx).append('\n');
        sb.append("WebDAV: ").append(webdavStatusSummary())
          .append(" (reqs=").append(webDavServer != null ? webDavServer.requestCount() : 0L)
          .append(", ro=").append(webdavReadonly).append(")\n");
        sb.append("vdagent: ").append(agent.isConnected() ? "connected" : "disconnected")
          .append(" | clipboard=").append(settings.clipboardMode)
          .append(" | fileXfer=").append(settings.fileXferEnabled ? settings.downloadPolicy : "off").append('\n');
        sb.append("Video probed: ").append(VideoNegotiator.maskText(video.decoders())).append('\n');
        sb.append("Video dropped: ").append(VideoNegotiator.maskText(video.droppedCodecs()))
          .append(" | verdict=").append(VideoNegotiator.verdictText(video.verdict())).append('\n');
        if (decName != null && decName.length() > 0) {
            sb.append("MediaCodec decoder: ").append(decName).append('\n');
        }
        sb.append("Mouse mode: cur=").append(currentMouseMode).append(" sup=").append(supportedMouseModes).append('\n');
        sb.append("Primary: ").append(w).append('x').append(h)
          .append(" (surfaces=").append(surfs).append(", heads=").append(heads).append(")\n");
        sb.append("Pixmap cache: ").append(cacheN).append(" items, ").append(cacheB / 1024L).append(" KB")
          .append(" | Cursor cache: ").append(curCache).append('\n');
        sb.append("Bitmap=").append(st.imgBitmap)
          .append(" LZ=").append(st.imgLz)
          .append(" GLZ=").append(st.imgGlz)
          .append(" LZ4=").append(st.imgLz4)
          .append(" QUIC=").append(st.imgQuic)
          .append(" JPEG=").append(st.imgJpeg)
          .append(" Hit=").append(st.imgCacheHits).append('\n');
        sb.append("Draws: copy=").append(st.drawCopy)
          .append(" fill=").append(st.drawFill)
          .append(" copyBits=").append(st.copyBits)
          .append(" stream=").append(st.streamFrames).append('\n');
        if (st.streamFrames > 0L) {
            sb.append("Stream codecs: MJPEG=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_MJPEG])
              .append(" H264=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_H264])
              .append(" VP9=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_VP9])
              .append(" VP8=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_VP8])
              .append(" H265=").append(st.streamFramesByCodec[SpiceProto.VIDEO_CODEC_H265])
              .append('\n');
        }
        sb.append("Render: ").append(renderPath)
          .append(" (").append(renderFps).append(" fps)");
        long mjpegDroppedFrames = video.droppedFrames();
        if (mjpegDroppedFrames > 0L) {
            sb.append(" dropped=").append(mjpegDroppedFrames);
        }
        sb.append('\n');
        sb.append(video.timings.summary());
        if (settings.streamReport) sb.append("Stream reports: ").append(video.reportsSent()).append('\n');
        sb.append("Unhandled: ").append(st.unhandledMsgs)
          .append(" (last=").append(st.lastUnhandledType).append(")\n");
        sb.append("RX: ").append(rx / 1024L).append(" KB | TX: ").append(tx / 1024L).append(" KB");
        if (disconnectReason != null) {
            sb.append("\nState: ").append(disconnectReason);
        }
        return sb.toString();
    }

    /** Marks the session closed and returns. Nothing here waits, so the UI thread may call it. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        video.close();
        clearActive(this);
        Runnable rest = new Runnable() {
            @Override public void run() { releaseEverything(); }
        };
        try {
            Thread t = new Thread(rest, "retespice-close");
            t.setDaemon(true);
            t.start();
        } catch (Throwable noThread) {
            rest.run();
        }
    }

    /**
     * The sockets close before anything takes a lock that a thread may hold while it waits for the
     * network. Only the release of held keys comes earlier, and it gets RELEASE_KEYS_MS at most.
     */
    private void releaseEverything() {
        inputs.close();
        agent.close();
        synchronized (unicodePasteLock) {
            unicodePasteLock.notifyAll();
        }
        Thread tx = inputTxThread;
        if (tx != null && tx != Thread.currentThread()) {
            join(tx, RELEASE_KEYS_MS);
        }
        Closeable[] channels = { mainCh, displayCh, inputsCh, cursorCh, playbackCh, recordCh, webdavCh };
        for (int i = 0; i < channels.length; i++) Quiet.close(channels[i]);
        Thread[] threads = { mainThread, inputsThread, inputTxThread,
                agentTxThread, cursorThread, playbackThread, recordThread, webdavThread };
        for (int i = 0; i < threads.length; i++) {
            if (threads[i] != null) threads[i].interrupt();
        }
        video.interrupt();
        recordEngine.close();
        playbackEngine.close();
        if (webDavServer != null) {
            // The files of a request belong to this thread while it runs.
            if (webdavThread != null) join(webdavThread, 1000L);
            webDavServer.closeAll();
        }
        video.releaseIfIdle();
        synchronized (cursor.lock) { cursor.reset(); }
        logRing.append("Session closed (" + profile.name + ")");
    }

    private static void join(Thread t, long ms) {
        try {
            t.join(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
