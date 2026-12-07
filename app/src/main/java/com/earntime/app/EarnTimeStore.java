package com.earntime.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Device-local rules, balance, study progress, and earned-time accounting. */
final class EarnTimeStore {
    static final String PRODUCTIVE = "productive";
    static final String UNPRODUCTIVE = "unproductive";
    static final String HALF = "half";
    static final String UNMENTIONED = "unmentioned";
    static final String MODE_STUDY = "study";
    static final String MODE_BREAK = "break";

    static final long SETTINGS_UNLOCK_MS = 10 * 60_000L;
    static final int RATIO_UNCHANGED = 0;
    static final int RATIO_UPDATED = 1;
    static final int RATIO_NEEDS_BALANCE = 2;
    static final int DEFAULT_STUDY_MINUTES = 60;
    static final int DEFAULT_BREAK_MINUTES = 5;
    private static final String PREFS = "earntime_local_v2";
    private static final String BALANCE = "balance_ms";
    private static final String RATIO_STUDY = "ratio_study_minutes";
    private static final String RATIO_BREAK = "ratio_break_minutes";
    private static final String LAST_TICK = "last_tick_ms";
    private static final String EARN_REMAINDER = "earn_remainder";
    private static final String XP_REMAINDER = "xp_remainder";
    private static final String ACTIVE_PACKAGE = "active_package";
    private static final String ACTIVE_MODE = "active_mode";
    private static final String INITIALIZED = "initialized";
    private static final String SETUP_COMPLETE = "setup_complete";
    private static final String XP = "xp";
    private static final String STREAK = "streak";
    private static final String LAST_STUDY_DATE = "last_study_date";
    private static final String TODAY_STUDY_MS = "today_study_ms";
    private static final String TODAY_DATE = "today_date";
    private static final String TRACKING_ENABLED = "tracking_enabled";
    private static final String TRACKING_HOURS_MS = "tracking_hours_ms";
    private static final String LAST_MILESTONE_HOURS = "last_milestone_hours";
    private static final long MAX_CATCHUP_MS = 24L * 60 * 60_000L;

    private final SharedPreferences prefs;

    EarnTimeStore(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(INITIALIZED, false)) {
            prefs.edit().putBoolean(INITIALIZED, true)
                    .putLong(BALANCE, 5 * 60_000L)
                    .putInt(RATIO_STUDY, DEFAULT_STUDY_MINUTES)
                    .putInt(RATIO_BREAK, DEFAULT_BREAK_MINUTES)
                    .putLong(LAST_TICK, SystemClock.elapsedRealtime())
                    .putString(TODAY_DATE, today()).apply();
        }
        if (!prefs.contains(RATIO_STUDY) || !prefs.contains(RATIO_BREAK)) {
            prefs.edit().putInt(RATIO_STUDY, DEFAULT_STUDY_MINUTES)
                    .putInt(RATIO_BREAK, DEFAULT_BREAK_MINUTES).apply();
        }
    }

    synchronized String category(String packageName) {
        return prefs.getString("rule:" + packageName, UNMENTIONED);
    }

    /** Returns false if the 10-minute unlock cannot be paid. Tightening is always free. */
    synchronized boolean changeCategory(String packageName, String nextCategory) {
        String oldCategory = category(packageName);
        if (prefs.getBoolean(SETUP_COMPLETE, false)
                && permissiveness(nextCategory) > permissiveness(oldCategory)) {
            if (prefs.getLong(BALANCE, 0L) < SETTINGS_UNLOCK_MS) return false;
            prefs.edit().putLong(BALANCE, prefs.getLong(BALANCE, 0L) - SETTINGS_UNLOCK_MS).apply();
        }
        prefs.edit().putString("rule:" + packageName, nextCategory).apply();
        return true;
    }

    synchronized boolean setupComplete() { return prefs.getBoolean(SETUP_COMPLETE, false); }
    synchronized void finishSetup() { prefs.edit().putBoolean(SETUP_COMPLETE, true).apply(); }

    private int permissiveness(String category) {
        if (UNPRODUCTIVE.equals(category)) return 0;
        if (HALF.equals(category)) return 1;
        if (PRODUCTIVE.equals(category)) return 2;
        return 3; // unmentioned apps are unrestricted and untracked
    }

    synchronized long balance() { return prefs.getLong(BALANCE, 0L); }
    synchronized boolean trackingEnabled() { return prefs.getBoolean(TRACKING_ENABLED, true); }

    synchronized void setTrackingEnabled(boolean enabled, long elapsedNow) {
        if (trackingEnabled() == enabled) return;
        checkpoint(elapsedNow);
        SharedPreferences.Editor edit = prefs.edit().putBoolean(TRACKING_ENABLED, enabled)
                .putLong(LAST_TICK, elapsedNow);
        if (!enabled) edit.putString(ACTIVE_PACKAGE, "").putString(ACTIVE_MODE, "");
        edit.apply();
    }

    synchronized long trackingTimeMs() {
        checkpoint(SystemClock.elapsedRealtime());
        return prefs.getLong(TRACKING_HOURS_MS, 0L);
    }

    /** One-time milestones; returns the next newly earned milestone in hours, or zero. */
    synchronized int claimNextTrackingMilestone() {
        long tracked = prefs.getLong(TRACKING_HOURS_MS, 0L);
        int lastClaimed = prefs.getInt(LAST_MILESTONE_HOURS, 0);
        int[] milestones = {50, 100, 200, 500, 1000};
        int[] bonusMinutes = {15, 30, 60, 120, 240};
        int[] bonusXp = {50, 100, 200, 500, 1000};
        for (int i = 0; i < milestones.length; i++) {
            if (milestones[i] > lastClaimed && tracked >= milestones[i] * 60L * 60_000L) {
                prefs.edit().putInt(LAST_MILESTONE_HOURS, milestones[i])
                        .putLong(BALANCE, Math.min(24L * 60 * 60_000L,
                                prefs.getLong(BALANCE, 0L) + bonusMinutes[i] * 60_000L))
                        .putLong(XP, prefs.getLong(XP, 0L) + bonusXp[i]).apply();
                return milestones[i];
            }
        }
        return 0;
    }

    synchronized int nextTrackingMilestoneHours() {
        int lastClaimed = prefs.getInt(LAST_MILESTONE_HOURS, 0);
        int[] milestones = {50, 100, 200, 500, 1000};
        for (int milestone : milestones) if (milestone > lastClaimed) return milestone;
        return 0;
    }

    synchronized int ratioStudyMinutes() { return prefs.getInt(RATIO_STUDY, DEFAULT_STUDY_MINUTES); }
    synchronized int ratioBreakMinutes() { return prefs.getInt(RATIO_BREAK, DEFAULT_BREAK_MINUTES); }

    /** Higher break-time-per-study ratios are more permissive and unlock for ten minutes after setup. */
    synchronized int updateEarnRatio(int studyMinutes, int breakMinutes, long elapsedNow) {
        if (studyMinutes < 15 || studyMinutes > 180 || breakMinutes < 1 || breakMinutes > 30) return RATIO_UNCHANGED;
        int oldStudy = ratioStudyMinutes();
        int oldBreak = ratioBreakMinutes();
        if (studyMinutes == oldStudy && breakMinutes == oldBreak) return RATIO_UNCHANGED;
        checkpoint(elapsedNow);
        boolean moreGenerous = (long) breakMinutes * oldStudy > (long) oldBreak * studyMinutes;
        long balance = prefs.getLong(BALANCE, 0L);
        if (prefs.getBoolean(SETUP_COMPLETE, false) && moreGenerous) {
            if (balance < SETTINGS_UNLOCK_MS) return RATIO_NEEDS_BALANCE;
            balance -= SETTINGS_UNLOCK_MS;
        }
        prefs.edit().putInt(RATIO_STUDY, studyMinutes).putInt(RATIO_BREAK, breakMinutes)
                .putLong(BALANCE, balance).putLong(EARN_REMAINDER, 0L).putLong(LAST_TICK, elapsedNow).apply();
        return RATIO_UPDATED;
    }

    synchronized String activePackage() { return prefs.getString(ACTIVE_PACKAGE, ""); }
    synchronized long todayStudyMs() {
        resetDayIfNeeded();
        return prefs.getLong(TODAY_STUDY_MS, 0L);
    }
    synchronized long xp() { return prefs.getLong(XP, 0L); }
    synchronized int streak() { return prefs.getInt(STREAK, 0); }

    /** Account time under the last foreground app, capped to avoid counting long service gaps. */
    synchronized void checkpoint(long now) {
        long previous = prefs.getLong(LAST_TICK, now);
        long elapsed = Math.max(0L, Math.min(MAX_CATCHUP_MS, now - previous));
        String active = prefs.getString(ACTIVE_PACKAGE, "");
        String rule = active.isEmpty() ? UNMENTIONED : category(active);
        String mode = prefs.getString(ACTIVE_MODE, "");
        long balance = prefs.getLong(BALANCE, 0L);
        SharedPreferences.Editor edit = prefs.edit();

        boolean enabled = prefs.getBoolean(TRACKING_ENABLED, true);
        if (enabled && elapsed > 0L) {
            edit.putLong(TRACKING_HOURS_MS, prefs.getLong(TRACKING_HOURS_MS, 0L) + elapsed);
        }
        boolean studying = enabled && (PRODUCTIVE.equals(rule) || (HALF.equals(rule) && MODE_STUDY.equals(mode)));
        boolean spending = enabled && (UNPRODUCTIVE.equals(rule)
                || (HALF.equals(rule) && MODE_BREAK.equals(mode)));

        if (studying && elapsed > 0L) {
            int studyMinutes = ratioStudyMinutes();
            int breakMinutes = ratioBreakMinutes();
            long numerator = elapsed * breakMinutes + prefs.getLong(EARN_REMAINDER, 0L);
            long earned = numerator / studyMinutes;
            edit.putLong(EARN_REMAINDER, numerator % studyMinutes);
            balance = Math.min(24L * 60 * 60_000L, balance + earned);
            recordStudy(edit, elapsed, System.currentTimeMillis());
        } else if (spending && elapsed > 0L) {
            balance = Math.max(0L, balance - elapsed);
        }
        edit.putLong(BALANCE, balance).putLong(LAST_TICK, now).apply();
    }

    private void recordStudy(SharedPreferences.Editor edit, long elapsed, long now) {
        resetDayIfNeeded();
        long numerator = elapsed + prefs.getLong(XP_REMAINDER, 0L);
        long earnedXp = numerator / 60_000L;
        edit.putLong(XP_REMAINDER, numerator % 60_000L);
        edit.putLong(XP, prefs.getLong(XP, 0L) + earnedXp);
        edit.putLong(TODAY_STUDY_MS, prefs.getLong(TODAY_STUDY_MS, 0L) + elapsed);
        String today = dateAt(now);
        String previous = prefs.getString(LAST_STUDY_DATE, "");
        if (!today.equals(previous)) {
            int streak = prefs.getInt(STREAK, 0);
            String yesterday = dateAt(now - 24L * 60 * 60_000L);
            edit.putInt(STREAK, yesterday.equals(previous) ? streak + 1 : 1);
            edit.putString(LAST_STUDY_DATE, today);
        }
    }

    private void resetDayIfNeeded() {
        String today = today();
        if (!today.equals(prefs.getString(TODAY_DATE, ""))) {
            prefs.edit().putString(TODAY_DATE, today).putLong(TODAY_STUDY_MS, 0L).apply();
        }
    }

    synchronized void setActivePackage(String packageName, long now) {
        checkpoint(now);
        prefs.edit().putString(ACTIVE_PACKAGE, packageName == null ? "" : packageName)
                .putString(ACTIVE_MODE, "").putLong(LAST_TICK, now).apply();
    }

    synchronized void setActiveMode(String mode, long now) {
        checkpoint(now);
        prefs.edit().putString(ACTIVE_MODE, mode == null ? "" : mode)
                .putLong(LAST_TICK, now).apply();
    }

    synchronized void clearActive(long now) { setActivePackage("", now); }

    /** Drop stale foreground state after Android restarts the service; don't charge the service gap. */
    synchronized void resetActiveAfterRestart(long now) {
        prefs.edit().putString(ACTIVE_PACKAGE, "").putString(ACTIVE_MODE, "")
                .putLong(LAST_TICK, now).apply();
    }

    synchronized void pauseActive(long now) {
        checkpoint(now);
        prefs.edit().putString(ACTIVE_PACKAGE, "").putLong(LAST_TICK, now).apply();
    }

    synchronized String activeMode() { return prefs.getString(ACTIVE_MODE, ""); }

    synchronized boolean shouldBlock(String packageName, String mode) {
        String rule = category(packageName);
        boolean isStudy = PRODUCTIVE.equals(rule) || (HALF.equals(rule) && MODE_STUDY.equals(mode));
        boolean isBreak = UNPRODUCTIVE.equals(rule) || (HALF.equals(rule) && MODE_BREAK.equals(mode));
        return isBreak && prefs.getLong(BALANCE, 0L) <= 0L;
    }

    static String formatDuration(long millis) {
        long totalSeconds = Math.max(0L, millis / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0L) return String.format(Locale.US, "%dh %02dm", hours, minutes);
        if (minutes > 0L) return String.format(Locale.US, "%dm %02ds", minutes, seconds);
        return seconds + "s";
    }

    private static String today() { return dateAt(System.currentTimeMillis()); }
    private static String dateAt(long time) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(time));
    }
}
