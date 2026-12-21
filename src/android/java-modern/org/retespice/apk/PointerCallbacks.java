/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

/**
 * Pure-Java callback interface implemented by ViewerActivity and called by PointerModern.
 * Lives in java-modern so javac pass 1 compiles it; contains zero Android references so
 * Dalvik on API 9-10 loads it safely.
 */
public interface PointerCallbacks {
    void onHover(int toolType, int action, float x, float y, int buttonState);
    void onScroll(float vScroll, float hScroll);
    void onCapturedPointer(int action, float dx, float dy, int buttonState, float vScroll);
}
