/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.accessibilityservice.AccessibilityService;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Optional key filter (API 18+), off until the user turns it on in the Android settings. It hands
 * system shortcuts to the viewer while the viewer asks for them and passes every other key on.
 * It reads no screen content and keeps nothing.
 */
public final class SystemKeyService extends AccessibilityService {

    public interface Target {
        /** Returns true when the key went to the guest. */
        boolean onSystemKey(KeyEvent event);
    }

    private static Target target;
    private static boolean running;

    /** Main thread only, like every call below. */
    static void setTarget(Target t) { target = t; }

    static void clearTarget(Target t) { if (target == t) target = null; }

    static boolean isRunning() { return running; }

    @Override
    protected void onServiceConnected() { running = true; }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        running = false;
        return super.onUnbind(intent);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        Target t = target;
        return t != null && t.onSystemKey(event);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}
}
