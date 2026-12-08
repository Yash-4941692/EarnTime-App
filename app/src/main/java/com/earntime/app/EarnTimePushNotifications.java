package com.earntime.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Firebase registration and Android notification helpers for study invitations. */
final class EarnTimePushNotifications {
    static final String CHANNEL_ID = "study_nudges";
    private static final String PREFS = "earntime_study_notifications";
    private static final String KEY_REGISTERED_USER = "registered_user";
    private static final String KEY_REGISTERED_DEVICE = "registered_device";
    private static final String KEY_REGISTERED_TOKEN_HASH = "registered_token_sha256";
    private static final AtomicBoolean REGISTRATION_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean UNREGISTRATION_IN_FLIGHT = new AtomicBoolean(false);
    private static volatile FirebaseApp firebaseApp;

    private EarnTimePushNotifications() { }

    static boolean isFirebaseConfigured() {
        return !BuildConfig.FIREBASE_API_KEY.trim().isEmpty()
                && !BuildConfig.FIREBASE_APP_ID.trim().isEmpty()
                && !BuildConfig.FIREBASE_PROJECT_ID.trim().isEmpty()
                && !BuildConfig.FIREBASE_SENDER_ID.trim().isEmpty();
    }

    static FirebaseApp initializeFirebase(Context context) {
        FirebaseApp current = firebaseApp;
        if (current != null) return current;
        synchronized (EarnTimePushNotifications.class) {
            if (firebaseApp != null) return firebaseApp;
            try {
                firebaseApp = FirebaseApp.getInstance();
                return firebaseApp;
            } catch (IllegalStateException ignored) { }
            if (!isFirebaseConfigured()) return null;
            FirebaseOptions options = new FirebaseOptions.Builder()
                    .setApiKey(BuildConfig.FIREBASE_API_KEY)
                    .setApplicationId(BuildConfig.FIREBASE_APP_ID)
                    .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
                    .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
                    .build();
            firebaseApp = FirebaseApp.initializeApp(context.getApplicationContext(), options);
            return firebaseApp;
        }
    }

    static boolean notificationsAllowed(Context context) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return false;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        return manager != null && manager.areNotificationsEnabled();
    }

    static void createNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Study nudges",
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("Alerts from EarnTime friends inviting you to study.");
        manager.createNotificationChannel(channel);
    }

    static void registerTokenForSignedInDevice(Context context, SupabaseRepository cloud,
                                               EarnTimeStore store, ExecutorService executor) {
        if (cloud == null || store == null || executor == null || executor.isShutdown()
                || !cloud.isSignedIn() || !notificationsAllowed(context)) return;
        FirebaseApp app = initializeFirebase(context);
        if (app == null) return;
        String userId = cloud.userId();
        String deviceId = store.deviceId();
        if (!REGISTRATION_IN_FLIGHT.compareAndSet(false, true)) return;
        FirebaseMessaging.getInstance(app).getToken().addOnCompleteListener(task -> {
            if (!task.isSuccessful() || task.getResult() == null || task.getResult().trim().isEmpty()) {
                REGISTRATION_IN_FLIGHT.set(false);
                return;
            }
            String token = task.getResult();
            if (isAlreadyRegistered(context, userId, deviceId, token)) {
                REGISTRATION_IN_FLIGHT.set(false);
                return;
            }
            try {
                executor.execute(() -> {
                    try {
                        cloud.registerStudyPushToken(deviceId, token);
                        markRegistered(context, userId, deviceId, token);
                    } catch (Exception ignored) {
                        // Keep the invitation in-app; a later resume/token refresh retries registration.
                    } finally {
                        REGISTRATION_IN_FLIGHT.set(false);
                    }
                });
            } catch (RejectedExecutionException ignored) {
                REGISTRATION_IN_FLIGHT.set(false);
            }
        });
    }

    static boolean hasRegistration(Context context, String userId, String deviceId) {
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return userId.equals(prefs.getString(KEY_REGISTERED_USER, ""))
                && deviceId.equals(prefs.getString(KEY_REGISTERED_DEVICE, ""))
                && !prefs.getString(KEY_REGISTERED_TOKEN_HASH, "").isEmpty();
    }

    static void unregisterDeviceIfNotificationsDisabled(Context context, SupabaseRepository cloud,
                                                        EarnTimeStore store, ExecutorService executor) {
        if (cloud == null || store == null || executor == null || executor.isShutdown()
                || !cloud.isSignedIn() || notificationsAllowed(context)) return;
        String userId = cloud.userId();
        String deviceId = store.deviceId();
        if (!hasRegistration(context, userId, deviceId)
                || !UNREGISTRATION_IN_FLIGHT.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                try {
                    cloud.unregisterStudyPushToken(deviceId);
                    clearRegistration(context);
                } catch (Exception ignored) {
                    // Retry revocation on a later resume if the phone is offline.
                } finally {
                    UNREGISTRATION_IN_FLIGHT.set(false);
                }
            });
        } catch (RejectedExecutionException ignored) {
            UNREGISTRATION_IN_FLIGHT.set(false);
        }
    }

    static void markRegistered(Context context, String userId, String deviceId, String token) {
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_REGISTERED_USER, userId)
                .putString(KEY_REGISTERED_DEVICE, deviceId)
                .putString(KEY_REGISTERED_TOKEN_HASH, sha256(token))
                .apply();
    }

    static void clearRegistration(Context context) {
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_REGISTERED_USER)
                .remove(KEY_REGISTERED_DEVICE)
                .remove(KEY_REGISTERED_TOKEN_HASH)
                .apply();
    }

    static void showStudyNotification(Context context, String title, String body, String inviteId) {
        if (!notificationsAllowed(context)) return;
        createNotificationChannel(context);
        Intent open = new Intent(context, MainActivity.class)
                .setAction("com.earntime.app.OPEN_STUDY_INVITES")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("study_invite_id", inviteId == null ? "" : inviteId);
        int notificationId = inviteId == null || inviteId.isEmpty()
                ? (int) System.currentTimeMillis() : inviteId.hashCode() & 0x7fffffff;
        PendingIntent contentIntent = PendingIntent.getActivity(context, notificationId, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title == null || title.trim().isEmpty() ? "Study nudge" : title)
                .setContentText(body == null || body.trim().isEmpty() ? "A friend invited you to study." : body)
                .setStyle(new Notification.BigTextStyle().bigText(
                        body == null || body.trim().isEmpty() ? "A friend invited you to study." : body))
                .setCategory(Notification.CATEGORY_SOCIAL)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .build();
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(notificationId, notification);
    }

    private static boolean isAlreadyRegistered(Context context, String userId, String deviceId, String token) {
        SharedPreferences prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!userId.equals(prefs.getString(KEY_REGISTERED_USER, ""))
                || !deviceId.equals(prefs.getString(KEY_REGISTERED_DEVICE, ""))) return false;
        String registeredHash = prefs.getString(KEY_REGISTERED_TOKEN_HASH, "");
        return !registeredHash.isEmpty() && (token == null || registeredHash.equals(sha256(token)));
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte item : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", item & 0xff));
            return hex.toString();
        } catch (Exception impossible) {
            return Integer.toHexString(value.hashCode());
        }
    }
}
