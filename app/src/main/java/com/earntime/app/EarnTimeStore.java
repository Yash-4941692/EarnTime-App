package com.earntime.app;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Map;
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
    private static final String PRODUCTIVE_FOCUS_MS = "productive_focus_ms";
    private static final String LAST_MILESTONE_HOURS = "last_milestone_hours";
    private static final String STATE_UPDATED_AT = "state_updated_at_ms";
    private static final String ACCOUNT_META = "earntime_account_meta";
    private static final String ACCOUNT_OWNER = "account_owner_user_id";
    private static final long MAX_CATCHUP_MS = 24L * 60 * 60_000L;
    private static final long MAX_BALANCE_MS = 24L * 60 * 60_000L;

    private final SharedPreferences prefs;
    private final SharedPreferences accountMeta;
    private final Context context;

    EarnTimeStore(Context context) {
        this.context = context.getApplicationContext();
        prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        accountMeta = this.context.getSharedPreferences(ACCOUNT_META, Context.MODE_PRIVATE);
        boolean existedBeforeThisInstall = prefs.getBoolean(INITIALIZED, false);
        if (!existedBeforeThisInstall) {
            prefs.edit().putBoolean(INITIALIZED, true)
                    .putLong(BALANCE, 5 * 60_000L)
                    .putInt(RATIO_STUDY, DEFAULT_STUDY_MINUTES)
                    .putInt(RATIO_BREAK, DEFAULT_BREAK_MINUTES)
                    .putBoolean(TRACKING_ENABLED, false)
                    .putLong(STATE_UPDATED_AT, 0L)
                    .putLong(LAST_TICK, SystemClock.elapsedRealtime())
                    .putString(TODAY_DATE, today()).apply();
        } else if (!prefs.contains(STATE_UPDATED_AT)) {
            // Mark legacy data as a seed: any real cloud snapshot with a later timestamp wins on first sync.
            // Fresh installs start at zero and stay paused until the user grants Accessibility.
            SharedPreferences.Editor migration = prefs.edit()
                    .putLong(STATE_UPDATED_AT, 1L);
            if (!prefs.contains(TRACKING_ENABLED)) migration.putBoolean(TRACKING_ENABLED, true);
            migration.apply();
        }
        if (!prefs.contains(RATIO_STUDY) || !prefs.contains(RATIO_BREAK)) {
            prefs.edit().putInt(RATIO_STUDY, DEFAULT_STUDY_MINUTES)
                    .putInt(RATIO_BREAK, DEFAULT_BREAK_MINUTES).apply();
        }
        if (!prefs.contains(PRODUCTIVE_FOCUS_MS)) {
            // Preserve the current day's already-accounted productive study time during upgrade.
            prefs.edit().putLong(PRODUCTIVE_FOCUS_MS, Math.max(0L, prefs.getLong(TODAY_STUDY_MS, 0L))).apply();
        }
    }

    synchronized String category(String packageName) {
        return prefs.getString("rule:" + packageName, UNMENTIONED);
    }

    /** Returns false if the 10-minute unlock cannot be paid. Tightening is always free. */
    synchronized boolean changeCategory(String packageName, String nextCategory) {
        String oldCategory = category(packageName);
        long balance = prefs.getLong(BALANCE, 0L);
        boolean loosening = prefs.getBoolean(SETUP_COMPLETE, false)
                && permissiveness(nextCategory) > permissiveness(oldCategory);
        if (loosening && balance < SETTINGS_UNLOCK_MS) return false;

        SharedPreferences.Editor edit = prefs.edit().putString("rule:" + packageName, nextCategory);
        if (loosening) edit.putLong(BALANCE, balance - SETTINGS_UNLOCK_MS);
        touchState(edit);
        edit.apply();
        return true;
    }

    synchronized boolean setupComplete() { return prefs.getBoolean(SETUP_COMPLETE, false); }
    synchronized void finishSetup() {
        SharedPreferences.Editor edit = prefs.edit().putBoolean(SETUP_COMPLETE, true);
        touchState(edit);
        edit.apply();
    }

    private int permissiveness(String category) {
        if (UNPRODUCTIVE.equals(category)) return 0;
        if (HALF.equals(category)) return 1;
        if (PRODUCTIVE.equals(category)) return 2;
        return 3; // unmentioned apps are unrestricted and untracked
    }

    synchronized long balance() { return prefs.getLong(BALANCE, 0L); }
    synchronized boolean trackingEnabled() { return prefs.getBoolean(TRACKING_ENABLED, false); }
    synchronized boolean trackingActive() { return trackingEnabled() && hasMonitoringPermission(context); }

    synchronized boolean setTrackingEnabled(boolean enabled, long elapsedNow) {
        if (enabled && !hasMonitoringPermission(context)) return false;
        if (trackingEnabled() == enabled) return true;
        checkpoint(elapsedNow);
        SharedPreferences.Editor edit = prefs.edit().putBoolean(TRACKING_ENABLED, enabled)
                .putLong(LAST_TICK, elapsedNow);
        if (!enabled) edit.putString(ACTIVE_PACKAGE, "").putString(ACTIVE_MODE, "");
        touchState(edit);
        edit.apply();
        return true;
    }

    synchronized long trackingTimeMs() {
        checkpoint(SystemClock.elapsedRealtime());
        return prefs.getLong(TRACKING_HOURS_MS, 0L);
    }

    synchronized long productiveFocusTimeMs() {
        checkpoint(SystemClock.elapsedRealtime());
        return prefs.getLong(PRODUCTIVE_FOCUS_MS, 0L);
    }

    synchronized boolean sharesGroupApps(String userId) {
        return userId != null && !userId.isEmpty()
                && accountMeta.getBoolean("share_group_apps:" + userId, false);
    }

    synchronized void setSharesGroupApps(String userId, boolean enabled) {
        if (userId != null && !userId.isEmpty()) {
            accountMeta.edit().putBoolean("share_group_apps:" + userId, enabled).apply();
        }
    }

    /** Only these explicitly categorized app names are shared with group members; no usage durations. */
    synchronized JSONArray exportGroupShareableApps() throws JSONException {
        JSONArray apps = new JSONArray();
        PackageManager packageManager = context.getPackageManager();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith("rule:") || !(entry.getValue() instanceof String)) continue;
            String category = (String) entry.getValue();
            if (!PRODUCTIVE.equals(category) && !HALF.equals(category)) continue;
            String packageName = key.substring("rule:".length());
            if (!isPackageName(packageName) || apps.length() >= 500) continue;
            String appName = packageName;
            try {
                ApplicationInfo info = packageManager.getApplicationInfo(packageName, 0);
                CharSequence label = packageManager.getApplicationLabel(info);
                if (label != null && !label.toString().trim().isEmpty()) appName = label.toString().trim();
            } catch (PackageManager.NameNotFoundException ignored) { }
            if (appName.length() > 160) appName = appName.substring(0, 160);
            JSONObject item = new JSONObject();
            item.put("package_name", packageName);
            item.put("app_name", appName);
            item.put("category", category);
            apps.put(item);
        }
        return apps;
    }

    /** A local-first account snapshot. Session-only foreground state is deliberately excluded. */
    synchronized JSONObject exportAccountState() throws JSONException {
        checkpoint(SystemClock.elapsedRealtime());
        resetDayIfNeeded();
        JSONObject state = new JSONObject();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (isAccountStateKey(entry.getKey())) state.put(entry.getKey(), entry.getValue());
        }
        state.put(STATE_UPDATED_AT, prefs.getLong(STATE_UPDATED_AT, 0L));
        state.put("state_format_version", 1);
        return state;
    }

    /** Only a strictly newer cloud snapshot can replace local state. */
    synchronized boolean restoreAccountStateIfNewer(JSONObject cloudState) {
        if (cloudState == null) return false;
        JSONObject state = cloudState.optJSONObject("state");
        if (state == null) state = cloudState;
        long cloudUpdatedAt = state.optLong(STATE_UPDATED_AT, -1L);
        if (cloudUpdatedAt < 0L || cloudUpdatedAt <= prefs.getLong(STATE_UPDATED_AT, 0L)
                || !state.optBoolean(INITIALIZED, false)) return false;

        int study = checkedRange(state.optInt(RATIO_STUDY, DEFAULT_STUDY_MINUTES), 15, 180, DEFAULT_STUDY_MINUTES);
        int breakMinutes = checkedRange(state.optInt(RATIO_BREAK, DEFAULT_BREAK_MINUTES), 1, 30, DEFAULT_BREAK_MINUTES);
        long balance = clamp(state.optLong(BALANCE, 5 * 60_000L), 0L, MAX_BALANCE_MS);
        long tracked = Math.max(0L, state.optLong(TRACKING_HOURS_MS, 0L));
        long todayStudy = Math.max(0L, state.optLong(TODAY_STUDY_MS, 0L));
        long productiveFocus = Math.max(0L, state.optLong(PRODUCTIVE_FOCUS_MS, todayStudy));
        long xp = Math.max(0L, state.optLong(XP, 0L));
        long earnRemainder = clamp(state.optLong(EARN_REMAINDER, 0L), 0L, study - 1L);
        long xpRemainder = clamp(state.optLong(XP_REMAINDER, 0L), 0L, 59_999L);
        int milestone = validMilestone(state.optInt(LAST_MILESTONE_HOURS, 0));
        String cloudToday = state.optString(TODAY_DATE, today());

        SharedPreferences.Editor edit = prefs.edit();
        for (String key : prefs.getAll().keySet()) {
            if (isAccountStateKey(key) || LAST_TICK.equals(key)
                    || ACTIVE_PACKAGE.equals(key) || ACTIVE_MODE.equals(key)) edit.remove(key);
        }
        edit.putBoolean(INITIALIZED, true)
                .putBoolean(SETUP_COMPLETE, state.optBoolean(SETUP_COMPLETE, false))
                .putBoolean(TRACKING_ENABLED, state.optBoolean(TRACKING_ENABLED, false))
                .putInt(RATIO_STUDY, study).putInt(RATIO_BREAK, breakMinutes)
                .putLong(BALANCE, balance).putLong(EARN_REMAINDER, earnRemainder).putLong(XP_REMAINDER, xpRemainder)
                .putLong(TRACKING_HOURS_MS, tracked).putLong(PRODUCTIVE_FOCUS_MS, productiveFocus)
                .putLong(XP, xp).putInt(STREAK, Math.max(0, state.optInt(STREAK, 0)))
                .putLong(TODAY_STUDY_MS, todayStudy).putString(TODAY_DATE, cloudToday)
                .putString(LAST_STUDY_DATE, state.optString(LAST_STUDY_DATE, ""))
                .putInt(LAST_MILESTONE_HOURS, milestone)
                .putLong(STATE_UPDATED_AT, cloudUpdatedAt)
                .putLong(LAST_TICK, SystemClock.elapsedRealtime())
                .putString(ACTIVE_PACKAGE, "").putString(ACTIVE_MODE, "");
        for (java.util.Iterator<String> keys = state.keys(); keys.hasNext();) {
            String key = keys.next();
            if (!key.startsWith("rule:")) continue;
            String packageName = key.substring("rule:".length());
            String category = state.optString(key, "");
            if (isPackageName(packageName) && isKnownCategory(category)) edit.putString(key, category);
        }
        edit.apply();
        resetDayIfNeeded();
        return true;
    }

    synchronized String accountOwnerId() { return accountMeta.getString(ACCOUNT_OWNER, ""); }

    synchronized boolean canSyncWithAccount(String userId) {
        String owner = accountOwnerId();
        return owner.isEmpty() || owner.equals(userId);
    }

    synchronized void markAccountOwner(String userId) {
        if (userId != null && !userId.isEmpty() && canSyncWithAccount(userId)) {
            accountMeta.edit().putString(ACCOUNT_OWNER, userId).apply();
        }
    }

    private boolean isAccountStateKey(String key) {
        return BALANCE.equals(key) || RATIO_STUDY.equals(key) || RATIO_BREAK.equals(key)
                || EARN_REMAINDER.equals(key) || XP_REMAINDER.equals(key) || INITIALIZED.equals(key)
                || SETUP_COMPLETE.equals(key) || XP.equals(key) || STREAK.equals(key)
                || LAST_STUDY_DATE.equals(key) || TODAY_STUDY_MS.equals(key) || TODAY_DATE.equals(key)
                || TRACKING_ENABLED.equals(key) || TRACKING_HOURS_MS.equals(key)
                || PRODUCTIVE_FOCUS_MS.equals(key) || LAST_MILESTONE_HOURS.equals(key) || STATE_UPDATED_AT.equals(key) || key.startsWith("rule:");
    }

    private boolean isKnownCategory(String category) {
        return PRODUCTIVE.equals(category) || UNPRODUCTIVE.equals(category)
                || HALF.equals(category) || UNMENTIONED.equals(category);
    }

    private boolean isPackageName(String packageName) {
        return packageName != null && packageName.length() <= 255
                && packageName.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+");
    }

    private int validMilestone(int value) {
        return value == 50 || value == 100 || value == 200 || value == 500 || value == 1000 ? value : 0;
    }

    private int checkedRange(int value, int min, int max, int fallback) {
        return value >= min && value <= max ? value : fallback;
    }

    private long clamp(long value, long min, long max) { return Math.max(min, Math.min(max, value)); }

    /** One-time milestones; returns the next newly earned milestone in hours, or zero. */
    synchronized int claimNextTrackingMilestone() {
        long tracked = prefs.getLong(TRACKING_HOURS_MS, 0L);
        int lastClaimed = prefs.getInt(LAST_MILESTONE_HOURS, 0);
        int[] milestones = {50, 100, 200, 500, 1000};
        int[] bonusMinutes = {15, 30, 60, 120, 240};
        int[] bonusXp = {50, 100, 200, 500, 1000};
        for (int i = 0; i < milestones.length; i++) {
            if (milestones[i] > lastClaimed && tracked >= milestones[i] * 60L * 60_000L) {
                SharedPreferences.Editor reward = prefs.edit();
                reward.putInt(LAST_MILESTONE_HOURS, milestones[i])
                        .putLong(BALANCE, Math.min(24L * 60 * 60_000L,
                                prefs.getLong(BALANCE, 0L) + bonusMinutes[i] * 60_000L))
                        .putLong(XP, prefs.getLong(XP, 0L) + bonusXp[i]);
                touchState(reward);
                reward.apply();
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
        SharedPreferences.Editor edit = prefs.edit().putInt(RATIO_STUDY, studyMinutes).putInt(RATIO_BREAK, breakMinutes)
                .putLong(BALANCE, balance).putLong(EARN_REMAINDER, 0L).putLong(LAST_TICK, elapsedNow);
        touchState(edit);
        edit.apply();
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

        boolean enabled = prefs.getBoolean(TRACKING_ENABLED, false) && hasMonitoringPermission(context);
        if (enabled && elapsed > 0L) {
            edit.putLong(TRACKING_HOURS_MS, prefs.getLong(TRACKING_HOURS_MS, 0L) + elapsed);
        }
        boolean studying = enabled && (PRODUCTIVE.equals(rule) || (HALF.equals(rule) && MODE_STUDY.equals(mode)));
        boolean spending = enabled && (UNPRODUCTIVE.equals(rule)
                || (HALF.equals(rule) && MODE_BREAK.equals(mode)));

        if (studying && elapsed > 0L) {
            long productiveFocus = Math.max(0L, prefs.getLong(PRODUCTIVE_FOCUS_MS, 0L));
            edit.putLong(PRODUCTIVE_FOCUS_MS,
                    productiveFocus > Long.MAX_VALUE - elapsed ? Long.MAX_VALUE : productiveFocus + elapsed);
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
        edit.putLong(BALANCE, balance).putLong(LAST_TICK, now);
        if (enabled && elapsed > 0L) touchState(edit);
        edit.apply();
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
            SharedPreferences.Editor edit = prefs.edit().putString(TODAY_DATE, today).putLong(TODAY_STUDY_MS, 0L);
            touchState(edit);
            edit.apply();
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

    private void touchState(SharedPreferences.Editor edit) {
        long previous = prefs.getLong(STATE_UPDATED_AT, 0L);
        long next = Math.max(System.currentTimeMillis(), previous == Long.MAX_VALUE ? previous : previous + 1L);
        edit.putLong(STATE_UPDATED_AT, next);
    }

    static boolean hasMonitoringPermission(Context context) {
        AccessibilityManager manager = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (manager == null || !manager.isEnabled()) return false;
        List<AccessibilityServiceInfo> enabledServices =
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
        for (AccessibilityServiceInfo service : enabledServices) {
            String id = service.getId();
            if (id != null && id.contains(context.getPackageName())
                    && id.contains(EarnTimeAccessibilityService.class.getSimpleName())) return true;
        }
        return false;
    }

    private static String today() { return dateAt(System.currentTimeMillis()); }
    private static String dateAt(long time) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(time));
    }
}
