package com.termux.app.api;

import android.service.notification.NotificationListenerService;

/**
 * Notification listener used by the bridge to list active notifications.
 * The user must grant notification access in system settings.
 */
public final class CcNotificationListener extends NotificationListenerService {

    private static volatile CcNotificationListener instance;

    public static CcNotificationListener get() {
        return instance;
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
        super.onListenerDisconnected();
    }
}
