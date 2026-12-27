package com.panelmoto;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/** Solo se usa para leer la sesion de musica activa (titulo y controles). */
public class MediaListener extends NotificationListenerService {
    public static MediaListener instance;

    @Override
    public void onListenerConnected() {
        instance = this;
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) {
            instance = null;
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
    }
}
