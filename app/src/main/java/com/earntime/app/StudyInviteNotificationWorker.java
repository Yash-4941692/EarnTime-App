package com.earntime.app;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

/** Checks the signed-in user's pending invitations without relying on a push provider. */
public final class StudyInviteNotificationWorker extends Worker {
    public StudyInviteNotificationWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    @NonNull @Override public Result doWork() {
        Context context = getApplicationContext();
        if (!StudyInviteNotifications.notificationsAllowed(context)) return Result.success();

        EarnTimeStore store = EarnTimeStore.getInstance(context);
        if (store.trackingEnabled() && !EarnTimeStore.hasMonitoringPermission(context)
                && !StudyInviteNotifications.isMainActivityVisible()) {
            StudyInviteNotifications.showAccessibilityRecoveryNotification(context);
        } else if (EarnTimeStore.hasMonitoringPermission(context) || !store.trackingEnabled()) {
            StudyInviteNotifications.clearAccessibilityRecoveryNotification(context);
        }

        if (StudyInviteNotifications.isMainActivityVisible()) return Result.success();
        SupabaseRepository cloud = new SupabaseRepository(context);
        if (!cloud.isBackendConfigured() || !cloud.isSignedIn()) return Result.success();
        try {
            JSONArray invitations = cloud.pendingStudyInvites();
            for (int i = 0; i < invitations.length(); i++) {
                JSONObject invitation = invitations.optJSONObject(i);
                if (invitation != null) StudyInviteNotifications.notifyStudyInviteIfNew(context, invitation);
            }
            return Result.success();
        } catch (Exception ignored) {
            return Result.retry();
        }
    }
}
