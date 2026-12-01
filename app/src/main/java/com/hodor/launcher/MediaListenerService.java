package com.hodor.launcher;

import android.service.notification.NotificationListenerService;

/**
 * Exists so the launcher can read the TV's media sessions
 * (MediaSessionManager.getActiveSessions requires an enabled
 * notification-listener component from the calling app). It does
 * not read, store or act on any notification — the component is
 * the key that unlocks the media-session door, nothing more.
 * Access is granted over ADB (cmd notification allow_listener);
 * no settings screen is involved.
 */
public class MediaListenerService extends NotificationListenerService {
}
