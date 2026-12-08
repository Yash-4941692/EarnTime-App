package com.earntime.app;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

/** Receives FCM study nudges and refreshes this installation's private device token. */
public final class EarnTimeMessagingService extends FirebaseMessagingService {
    @Override public void onCreate() {
        super.onCreate();
        EarnTimePushNotifications.initializeFirebase(this);
        EarnTimePushNotifications.createNotificationChannel(this);
    }

    @Override public void onNewToken(String token) {
        super.onNewToken(token);
        SupabaseRepository cloud = new SupabaseRepository(this);
        if (!cloud.isSignedIn() || !EarnTimePushNotifications.notificationsAllowed(this)) return;
        EarnTimeStore store = EarnTimeStore.getInstance(this);
        String userId = cloud.userId();
        String deviceId = store.deviceId();
        new Thread(() -> {
            try {
                cloud.registerStudyPushToken(deviceId, token);
                EarnTimePushNotifications.markRegistered(this, userId, deviceId, token);
            } catch (Exception ignored) {
                // The app retries when the signed-in user next opens EarnTime.
            }
        }, "earntime-study-push-token").start();
    }

    @Override public void onMessageReceived(RemoteMessage message) {
        super.onMessageReceived(message);
        Map<String, String> data = message.getData();
        if (!"study_invite".equals(data.get("type"))) return;
        RemoteMessage.Notification notification = message.getNotification();
        String title = notification == null ? "Study nudge" : notification.getTitle();
        String body = notification == null ? null : notification.getBody();
        EarnTimePushNotifications.showStudyNotification(this, title, body, data.get("invite_id"));
    }
}
