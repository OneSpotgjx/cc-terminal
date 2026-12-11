package com.termux.app.api;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

/**
 * Minimal accessibility service used by the loopback bridge to read the screen,
 * perform taps/swipes and take screenshots. The user must enable it manually in
 * system settings; until then the screen endpoints return an error.
 */
public final class CcAccessibilityService extends AccessibilityService {

    private static volatile CcAccessibilityService instance;

    public static CcAccessibilityService get() {
        return instance;
    }

    public static boolean isConnected() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // No event processing; tools query the tree on demand.
    }

    @Override
    public void onInterrupt() {
        // No continuous feedback to interrupt.
    }
}
