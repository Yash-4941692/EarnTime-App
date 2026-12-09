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
import android.net.Uri;
import android.os.Build;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONObject;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Local notification delivery and Firebase-free background invite polling. */
final class StudyInviteNotifications {
    static final String CHANNEL_ID = "study_nudges";
    private static final String PREFS = "earntime_study_notifications";
    private static final String KEY_NOTIFIED_INVITES = "notified_study_invite_ids";
    private static final String KEY_ACCESS_RECOVERY_SHOWN = "accessibility_recovery_notification_shown";
    private static final String PERIODIC_WORK = "earntime-study-invite-poll-periodic";
    private static final String IMMEDIATE_WORK = "earntime-study-invite-poll-now";
    private static final int ACCESSIBILITY_NOTIFICATION_ID = 841026;
    private static final int MAX_REMEMBERED_INVITES = 200;
    private static volatile boolean mainActivityVisible;

    private StudyInviteNotifications() { }

    static void setMainActivityVisible(boolean visible) {
        mainActivityVisible = visible;
    }

    static boolean isMainActivityVisible() {
        return mainActivityVisible;
    }

    static boolean notificationsAllowed(Context context) {
        if (Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return false;
        NotificationManager manager = notificationManager(context);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID);
            return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
        }
        return true;
    }

    static void createNotificationChannel(Context context) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = notificationManager(context);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Study nudges",
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("Alerts when a group friend nudges you to study.");
        manager.createNotificationChannel(channel);
    }

    /** WorkManager is the no-FCM path; Android may defer its 15-minute minimum periodic interval. */
    static void syncBackgroundWork(Context context, SupabaseRepository cloud, boolean trackingEnabled) {
        Context app = context.getApplicationContext();
        boolean canPollInvites = cloud != null && cloud.isBackendConfigured() && cloud.isSignedIn();
        if (!notificationsAllowed(app) || (!canPollInvites && !trackingEnabled)) {
            cancelBackgroundWork(app);
            return;
        }

        Constraints network = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(
                StudyInviteNotificationWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(network)
                .build();
        WorkManager manager = WorkManager.getInstance(app);
        manager.enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, periodic);
        OneTimeWorkRequest immediate = new OneTimeWorkRequest.Builder(StudyInviteNotificationWorker.class)
                .setConstraints(network)
                .build();
        manager.enqueueUniqueWork(IMMEDIATE_WORK, ExistingWorkPolicy.KEEP, immediate);
    }

    static void cancelBackgroundWork(Context context) {
        WorkManager manager = WorkManager.getInstance(context.getApplicationContext());
        manager.cancelUniqueWork(IMMEDIATE_WORK);
        manager.cancelUniquePeriodicWork(PERIODIC_WORK);
    }

    static synchronized boolean notifyStudyInviteIfNew(Context context, JSONObject invitation) {
        if (invitation == null || !notificationsAllowed(context)) return false;
        String inviteId = invitation.optString("id", "").trim();
        if (inviteId.isEmpty()) return false;
        SharedPreferences prefs = preferences(context);
        Set<String> saved = prefs.getStringSet(KEY_NOTIFIED_INVITES, new HashSet<>());
        LinkedHashSet<String> notified = new LinkedHashSet<>(saved == null ? new HashSet<>() : saved);
        if (notified.contains(inviteId)) return false;

        String sender = invitation.optString("sender_name", "An EarnTime friend").trim();
        String group = invitation.optString("group_name", "your group").trim();
        if (sender.isEmpty()) sender = "An EarnTime friend";
        if (group.isEmpty()) group = "your group";
        String title = sender + " nudged you to study";
        String body = "Study together in " + group + ". Tap to open the invitation.";
        int notificationId = stableNotificationId(inviteId);
        if (!postNotification(context, notificationId, title, body, inviteId, false)) return false;

        notified.add(inviteId);
        while (notified.size() > MAX_REMEMBERED_INVITES) {
            Iterator<String> iterator = notified.iterator();
            if (iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            } else break;
        }
        prefs.edit().putStringSet(KEY_NOTIFIED_INVITES, notified).apply();
        return true;
    }

    static void dismissStudyInviteNotification(Context context, String inviteId) {
        if (inviteId == null || inviteId.trim().isEmpty()) return;
        NotificationManager manager = notificationManager(context);
        if (manager != null) manager.cancel(stableNotificationId(inviteId));
    }

    static void showAccessibilityRecoveryNotification(Context context) {
        if (!notificationsAllowed(context)) return;
        SharedPreferences prefs = preferences(context);
        if (prefs.getBoolean(KEY_ACCESS_RECOVERY_SHOWN, false)) return;
        String title = "EarnTime access is off";
        String body = "Time tracking and app blocking are paused. Tap to restore Accessibility access.";
        if (postNotification(context, ACCESSIBILITY_NOTIFICATION_ID, title, body, "accessibility-recovery", true)) {
            prefs.edit().putBoolean(KEY_ACCESS_RECOVERY_SHOWN, true).apply();
        }
    }

    static void clearAccessibilityRecoveryNotification(Context context) {
        NotificationManager manager = notificationManager(context);
        if (manager != null) manager.cancel(ACCESSIBILITY_NOTIFICATION_ID);
        preferences(context).edit().remove(KEY_ACCESS_RECOVERY_SHOWN).apply();
    }

    private static boolean postNotification(Context context, int notificationId, String title,
                                            String body, String identity, boolean accessibilityRecovery) {
        if (!notificationsAllowed(context)) return false;
        createNotificationChannel(context);
        Intent open = new Intent(context, MainActivity.class)
                .setAction(accessibilityRecovery ? "com.earntime.app.RESTORE_ACCESSIBILITY"
                        : "com.earntime.app.OPEN_STUDY_INVITES")
                .setData(Uri.parse("earntime://notification/" + Uri.encode(identity)))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!accessibilityRecovery) open.putExtra("study_invite_id", identity);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentIntent = PendingIntent.getActivity(context, notificationId, open, flags);
        Notification notification = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setCategory(accessibilityRecovery ? Notification.CATEGORY_STATUS : Notification.CATEGORY_SOCIAL)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .build();
        NotificationManager manager = notificationManager(context);
        if (manager == null) return false;
        try {
            manager.notify(notificationId, notification);
            return true;
        } catch (SecurityException ignored) {
            return false;
        }
    }

    private static NotificationManager notificationManager(Context context) {
        return (NotificationManager) context.getApplicationContext()
                .getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static int stableNotificationId(String value) {
        int id = value.hashCode() & 0x7fffffff;
        return id == 0 ? 1 : id;
    }
}
