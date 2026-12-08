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
import java.util.UUID;
import java.util.ArrayList;
import java.util.Collections;
import java.util.TimeZone;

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
    private static final String DEVICE_ID = "shared_wallet_device_id";
    private static final String DEVICE_RESERVE_MS = "device_reserved_ms";
    private static final String SERVER_RESERVE_MS = "server_device_reserved_ms";
    private static final String SHARED_BALANCE_MS = "shared_balance_ms";
    private static final String SERVER_SHARED_BALANCE_MS = "server_shared_balance_ms";
    private static final String SHARED_WALLET_REVISION = "shared_wallet_revision";
    private static final String SHARED_PRODUCTIVE_FOCUS_MS = "shared_productive_focus_ms";
    private static final String SHARED_TRACKING_MS = "shared_tracking_ms";
    private static final String OFFLINE_ALLOWANCE_TARGET_MINUTES = "offline_allowance_target_minutes";
    private static final String ACTIVE_ACTIVITY_EVENT_ID = "active_activity_event_id";
    private static final String ACTIVITY_EVENT_PREFIX = "activity_event:";
    private static final int DEFAULT_OFFLINE_ALLOWANCE_MINUTES = 5;
    private static final int MAX_OFFLINE_ALLOWANCE_MINUTES = 120;
    private static final long MAX_ACTIVITY_EVENT_MS = 60L * 60_000L;
    private static final long MAX_CATCHUP_MS = 24L * 60 * 60_000L;
    private static final long MAX_BALANCE_MS = 24L * 60 * 60_000L;

    private static EarnTimeStore instance;
    private final SharedPreferences prefs;
    private final SharedPreferences accountMeta;
    private final Context context;

    static synchronized EarnTimeStore getInstance(Context context) {
        if (instance == null) instance = new EarnTimeStore(context.getApplicationContext());
        return instance;
    }

    private EarnTimeStore(Context context) {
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
        migrateUnscopedSharedActivityCaches();
    }

    private void migrateUnscopedSharedActivityCaches() {
        String owner = accountMeta.getString(ACCOUNT_OWNER, "");
        if (owner.isEmpty()) return;
        SharedPreferences.Editor edit = prefs.edit();
        boolean changed = false;
        if (prefs.contains(SHARED_PRODUCTIVE_FOCUS_MS)) {
            if (!prefs.contains(sharedProductiveFocusKey(owner))) {
                edit.putLong(sharedProductiveFocusKey(owner), Math.max(0L,
                        prefs.getLong(SHARED_PRODUCTIVE_FOCUS_MS, 0L)));
            }
            edit.remove(SHARED_PRODUCTIVE_FOCUS_MS);
            changed = true;
        }
        if (prefs.contains(SHARED_TRACKING_MS)) {
            if (!prefs.contains(sharedTrackingKey(owner))) {
                edit.putLong(sharedTrackingKey(owner), Math.max(0L,
                        prefs.getLong(SHARED_TRACKING_MS, 0L)));
            }
            edit.remove(SHARED_TRACKING_MS);
            changed = true;
        }
        if (changed) edit.apply();
    }

    synchronized String category(String packageName) {
        return prefs.getString("rule:" + packageName, UNMENTIONED);
    }

    /** Returns false if the 10-minute unlock cannot be paid. Tightening is always free. */
    synchronized boolean changeCategory(String packageName, String nextCategory) {
        checkpoint(SystemClock.elapsedRealtime());
        closeActiveActivityEvent();
        String oldCategory = category(packageName);
        long balance = balance();
        boolean loosening = prefs.getBoolean(SETUP_COMPLETE, false)
                && permissiveness(nextCategory) > permissiveness(oldCategory);
        if (loosening && balance < SETTINGS_UNLOCK_MS) return false;

        SharedPreferences.Editor edit = prefs.edit().putString("rule:" + packageName, nextCategory);
        if (loosening) {
            if (sharedWalletActive()) {
                edit.putLong(deviceReserveKey(accountOwnerId()), balance - SETTINGS_UNLOCK_MS);
                addStandaloneSpendEvent(edit, SETTINGS_UNLOCK_MS);
            } else {
                edit.putLong(BALANCE, balance - SETTINGS_UNLOCK_MS);
            }
        }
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

    /** Spendable time on this device. A signed-in account can spend only its server-reserved allowance. */
    synchronized long balance() {
        String owner = accountOwnerId();
        return !owner.isEmpty() ? Math.max(0L, prefs.getLong(deviceReserveKey(owner), 0L))
                : Math.max(0L, prefs.getLong(BALANCE, 0L));
    }

    /** Shared account total (including amounts reserved by offline devices), cached at last sync. */
    synchronized long sharedBalanceMs() {
        String owner = accountOwnerId();
        return !owner.isEmpty() ? Math.max(0L, prefs.getLong(sharedBalanceKey(owner), 0L)) : balance();
    }

    synchronized long displayBalanceMs() { return sharedBalanceMs(); }
    synchronized long deviceReservedMs() { return balance(); }
    synchronized long displayTrackingTimeMs() {
        String owner = accountOwnerId();
        String key = owner.isEmpty() ? "" : sharedTrackingKey(owner);
        return !key.isEmpty() && prefs.contains(key)
                ? Math.max(0L, prefs.getLong(key, 0L)) : trackingTimeMs();
    }
    synchronized long sharedProductiveFocusTimeMs() {
        String owner = accountOwnerId();
        String key = owner.isEmpty() ? "" : sharedProductiveFocusKey(owner);
        return !key.isEmpty() && prefs.contains(key)
                ? Math.max(0L, prefs.getLong(key, 0L)) : productiveFocusTimeMs();
    }
    synchronized boolean sharedWalletActive() { return !accountOwnerId().isEmpty(); }

    synchronized String deviceId() {
        String id = accountMeta.getString(DEVICE_ID, "");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
            accountMeta.edit().putString(DEVICE_ID, id).apply();
        }
        return id;
    }

    synchronized int offlineAllowanceTargetMinutes() {
        return checkedRange(prefs.getInt(OFFLINE_ALLOWANCE_TARGET_MINUTES,
                DEFAULT_OFFLINE_ALLOWANCE_MINUTES), 0, MAX_OFFLINE_ALLOWANCE_MINUTES,
                DEFAULT_OFFLINE_ALLOWANCE_MINUTES);
    }

    synchronized void setOfflineAllowanceTargetMinutes(int minutes) {
        prefs.edit().putInt(OFFLINE_ALLOWANCE_TARGET_MINUTES,
                checkedRange(minutes, 0, MAX_OFFLINE_ALLOWANCE_MINUTES, DEFAULT_OFFLINE_ALLOWANCE_MINUTES)).apply();
    }

    /** Locks local-only funds before the first account sync; unreserved time is never spendable offline. */
    synchronized long beginSharedWallet(String userId) {
        if (userId == null || userId.isEmpty() || !canSyncWithAccount(userId)) return -1L;
        String owner = accountOwnerId();
        if (owner.isEmpty()) checkpoint(SystemClock.elapsedRealtime());
        if (owner.isEmpty()) {
            long seed = Math.max(0L, prefs.getLong(BALANCE, 0L));
            accountMeta.edit().putString(ACCOUNT_OWNER, userId)
                    .putLong("pending_wallet_seed:" + userId, seed)
                    .putLong("pending_wallet_focus:" + userId, Math.max(0L, prefs.getLong(PRODUCTIVE_FOCUS_MS, 0L)))
                    .putLong("pending_wallet_tracking:" + userId, Math.max(0L, prefs.getLong(TRACKING_HOURS_MS, 0L)))
                    .putInt("pending_wallet_milestone:" + userId, validMilestone(prefs.getInt(LAST_MILESTONE_HOURS, 0)))
                    .apply();
            prefs.edit().putLong(deviceReserveKey(userId), 0L)
                    .putLong(serverReserveKey(userId), 0L)
                    .putLong(sharedBalanceKey(userId), 0L)
                    .putLong(serverSharedBalanceKey(userId), 0L)
                    .putLong(walletRevisionKey(userId), 0L)
                    .putLong(sharedProductiveFocusKey(userId), 0L)
                    .putLong(sharedTrackingKey(userId), 0L).apply();
            return seed;
        }
        if (!accountMeta.getBoolean("shared_wallet_initialized:" + userId, false)) {
            return Math.max(0L, accountMeta.getLong("pending_wallet_seed:" + userId,
                    prefs.getLong(BALANCE, 0L)));
        }
        return Math.max(0L, prefs.getLong(BALANCE, 0L));
    }

    synchronized JSONObject walletMigrationState(String userId) throws JSONException {
        JSONObject state = new JSONObject();
        state.put("productive_focus_ms", Math.max(0L,
                accountMeta.getLong("pending_wallet_focus:" + userId, 0L)));
        state.put("tracking_hours_ms", Math.max(0L,
                accountMeta.getLong("pending_wallet_tracking:" + userId, 0L)));
        state.put("last_milestone_hours", validMilestone(
                accountMeta.getInt("pending_wallet_milestone:" + userId, 0)));
        return state;
    }

    synchronized boolean applySharedWalletSnapshot(String userId, JSONObject snapshot) {
        if (userId == null || userId.isEmpty() || snapshot == null || !canSyncWithAccount(userId)
                || !snapshot.has("wallet_revision") || !snapshot.has("device_reserved_ms")
                || !snapshot.has("shared_balance_ms") || snapshot.optJSONArray("events") == null) return false;
        String owner = accountOwnerId();
        if (!owner.isEmpty() && !owner.equals(userId)) return false;

        JSONArray accepted = snapshot.optJSONArray("events");
        Map<String, JSONObject> acceptedById = new java.util.HashMap<>();
        if (accepted != null) {
            for (int i = 0; i < accepted.length(); i++) {
                JSONObject item = accepted.optJSONObject(i);
                if (item != null) acceptedById.put(item.optString("event_id", ""), item);
            }
        }

        SharedPreferences.Editor edit = prefs.edit();
        long unacknowledgedSpendMs = 0L;
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(ACTIVITY_EVENT_PREFIX) || !(entry.getValue() instanceof String)) continue;
            JSONObject event;
            try { event = new JSONObject((String) entry.getValue()); }
            catch (JSONException ignored) { edit.remove(key); continue; }
            String id = event.optString("event_id", key.substring(ACTIVITY_EVENT_PREFIX.length()));
            JSONObject ack = acceptedById.get(id);
            if (ack != null) {
                try {
                    event.put("server_tracking_ms", Math.max(event.optLong("server_tracking_ms", 0L), ack.optLong("tracking_ms", 0L)));
                    event.put("server_focus_ms", Math.max(event.optLong("server_focus_ms", 0L), ack.optLong("focus_ms", 0L)));
                    event.put("server_spend_ms", Math.max(event.optLong("server_spend_ms", 0L), ack.optLong("spend_ms", 0L)));
                } catch (JSONException ignored) { }
            }
            long tracking = event.optLong("tracking_ms", 0L);
            long focus = event.optLong("focus_ms", 0L);
            long spend = event.optLong("spend_ms", 0L);
            long ackTracking = event.optLong("server_tracking_ms", 0L);
            long ackFocus = event.optLong("server_focus_ms", 0L);
            long ackSpend = event.optLong("server_spend_ms", 0L);
            unacknowledgedSpendMs = safeAdd(unacknowledgedSpendMs, Math.max(0L, spend - ackSpend));
            boolean active = id.equals(prefs.getString(ACTIVE_ACTIVITY_EVENT_ID, ""));
            if (event.optBoolean("closed", false) && !active
                    && ackTracking >= tracking && ackFocus >= focus && ackSpend >= spend) {
                edit.remove(key);
            } else if (ack != null) {
                edit.putString(key, event.toString());
            }
        }

        long incomingRevision = Math.max(0L, snapshot.optLong("wallet_revision", 0L));
        long storedRevision = prefs.getLong(walletRevisionKey(userId), 0L);
        boolean newestSnapshot = incomingRevision >= storedRevision;
        long serverReserve = newestSnapshot
                ? Math.max(0L, snapshot.optLong("device_reserved_ms", 0L))
                : Math.max(0L, prefs.getLong(serverReserveKey(userId), 0L));
        long serverBalance = newestSnapshot
                ? Math.max(0L, snapshot.optLong("shared_balance_ms", 0L))
                : Math.max(0L, prefs.getLong(serverSharedBalanceKey(userId), 0L));
        long localSpendable = Math.max(0L, serverReserve - unacknowledgedSpendMs);
        if (newestSnapshot) {
            edit.putLong(serverReserveKey(userId), serverReserve)
                    .putLong(serverSharedBalanceKey(userId), serverBalance)
                    .putLong(walletRevisionKey(userId), incomingRevision)
                    .putLong(sharedProductiveFocusKey(userId), Math.max(0L,
                            snapshot.optLong("productive_focus_ms", 0L)))
                    .putLong(sharedTrackingKey(userId), Math.max(0L,
                            snapshot.optLong("total_tracking_ms", 0L)));
        }
        edit.putLong(deviceReserveKey(userId), localSpendable)
                .putLong(sharedBalanceKey(userId), Math.max(0L, serverBalance - unacknowledgedSpendMs))
                .putInt(LAST_MILESTONE_HOURS, Math.max(prefs.getInt(LAST_MILESTONE_HOURS, 0),
                        validMilestone(snapshot.optInt("last_milestone_hours", 0))));
        edit.apply();
        accountMeta.edit().putString(ACCOUNT_OWNER, userId)
                .putBoolean("shared_wallet_initialized:" + userId, true)
                .remove("pending_wallet_seed:" + userId)
                .remove("pending_wallet_focus:" + userId)
                .remove("pending_wallet_tracking:" + userId)
                .remove("pending_wallet_milestone:" + userId)
                .putLong("shared_wallet_last_sync:" + userId, System.currentTimeMillis()).apply();
        return true;
    }

    synchronized JSONArray exportPendingActivityEvents() {
        JSONArray result = new JSONArray();
        ArrayList<String> keys = new ArrayList<>();
        for (String key : prefs.getAll().keySet()) if (key.startsWith(ACTIVITY_EVENT_PREFIX)) keys.add(key);
        Collections.sort(keys);
        for (String key : keys) {
            if (result.length() >= 500) break;
            Object saved = prefs.getAll().get(key);
            if (!(saved instanceof String)) continue;
            try {
                JSONObject event = new JSONObject((String) saved);
                if (event.optLong("tracking_ms", 0L) <= event.optLong("server_tracking_ms", 0L)
                        && event.optLong("focus_ms", 0L) <= event.optLong("server_focus_ms", 0L)
                        && event.optLong("spend_ms", 0L) <= event.optLong("server_spend_ms", 0L)) continue;
                JSONObject upload = new JSONObject();
                upload.put("event_id", event.getString("event_id"));
                upload.put("activity_date", event.getString("activity_date"));
                upload.put("tracking_ms", Math.max(0L, event.optLong("tracking_ms", 0L)));
                upload.put("focus_ms", Math.max(0L, event.optLong("focus_ms", 0L)));
                upload.put("spend_ms", Math.max(0L, event.optLong("spend_ms", 0L)));
                upload.put("ratio_study_minutes", event.optInt("ratio_study_minutes", DEFAULT_STUDY_MINUTES));
                upload.put("ratio_break_minutes", event.optInt("ratio_break_minutes", DEFAULT_BREAK_MINUTES));
                result.put(upload);
            } catch (JSONException ignored) { }
        }
        return result;
    }

    synchronized boolean trackingEnabled() { return prefs.getBoolean(TRACKING_ENABLED, false); }
    synchronized boolean trackingActive() { return trackingEnabled() && hasMonitoringPermission(context); }

    synchronized boolean setTrackingEnabled(boolean enabled, long elapsedNow) {
        if (enabled && !hasMonitoringPermission(context)) return false;
        if (trackingEnabled() == enabled) return true;
        checkpoint(elapsedNow);
        closeActiveActivityEvent();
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

    /** A local-first per-device snapshot. Session-only foreground state is deliberately excluded. */
    synchronized JSONObject exportDeviceState() throws JSONException {
        checkpoint(SystemClock.elapsedRealtime());
        resetDayIfNeeded();
        JSONObject state = new JSONObject();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (isAccountStateKey(entry.getKey())) state.put(entry.getKey(), entry.getValue());
        }
        state.put(STATE_UPDATED_AT, prefs.getLong(STATE_UPDATED_AT, 0L));
        state.remove(BALANCE);
        state.remove(PRODUCTIVE_FOCUS_MS);
        return state;
    }

    /** Only a strictly newer per-device cloud state can replace local state. */
    synchronized boolean restoreDeviceStateIfNewer(JSONObject cloudState) {
        if (cloudState == null) return false;
        JSONObject state = cloudState.optJSONObject("state");
        if (state == null) state = cloudState;
        long cloudUpdatedAt = state.optLong(STATE_UPDATED_AT, -1L);
        if (cloudUpdatedAt < 0L || cloudUpdatedAt <= prefs.getLong(STATE_UPDATED_AT, 0L)
                || !state.optBoolean(INITIALIZED, false)) return false;
        closeActiveActivityEvent();

        int study = checkedRange(state.optInt(RATIO_STUDY, DEFAULT_STUDY_MINUTES), 15, 180, DEFAULT_STUDY_MINUTES);
        int breakMinutes = checkedRange(state.optInt(RATIO_BREAK, DEFAULT_BREAK_MINUTES), 1, 30, DEFAULT_BREAK_MINUTES);
        long balance = sharedWalletActive() ? prefs.getLong(BALANCE, 0L)
                : clamp(state.optLong(BALANCE, prefs.getLong(BALANCE, 5 * 60_000L)), 0L, MAX_BALANCE_MS);
        long tracked = Math.max(0L, state.optLong(TRACKING_HOURS_MS, 0L));
        long todayStudy = Math.max(0L, state.optLong(TODAY_STUDY_MS, 0L));
        long productiveFocus = Math.max(0L, state.optLong(PRODUCTIVE_FOCUS_MS,
                prefs.getLong(PRODUCTIVE_FOCUS_MS, todayStudy)));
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
                reward.putInt(LAST_MILESTONE_HOURS, milestones[i]);
                if (!sharedWalletActive()) {
                    reward.putLong(BALANCE, Math.min(MAX_BALANCE_MS,
                            prefs.getLong(BALANCE, 0L) + bonusMinutes[i] * 60_000L));
                }
                reward.putLong(XP, prefs.getLong(XP, 0L) + bonusXp[i]);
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
        closeActiveActivityEvent();
        boolean moreGenerous = (long) breakMinutes * oldStudy > (long) oldBreak * studyMinutes;
        long balance = balance();
        boolean charge = prefs.getBoolean(SETUP_COMPLETE, false) && moreGenerous;
        if (charge && balance < SETTINGS_UNLOCK_MS) return RATIO_NEEDS_BALANCE;
        if (charge) balance -= SETTINGS_UNLOCK_MS;
        SharedPreferences.Editor edit = prefs.edit().putInt(RATIO_STUDY, studyMinutes).putInt(RATIO_BREAK, breakMinutes)
                .putLong(EARN_REMAINDER, 0L).putLong(LAST_TICK, elapsedNow);
        if (sharedWalletActive()) {
            edit.putLong(deviceReserveKey(accountOwnerId()), balance);
            if (charge) addStandaloneSpendEvent(edit, SETTINGS_UNLOCK_MS);
        } else {
            edit.putLong(BALANCE, balance);
        }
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
        boolean sharedWallet = sharedWalletActive();
        String walletOwner = sharedWallet ? accountOwnerId() : "";
        long balance = sharedWallet ? Math.max(0L, prefs.getLong(deviceReserveKey(walletOwner), 0L))
                : Math.max(0L, prefs.getLong(BALANCE, 0L));
        SharedPreferences.Editor edit = prefs.edit();

        boolean enabled = prefs.getBoolean(TRACKING_ENABLED, false) && hasMonitoringPermission(context);
        if (enabled && elapsed > 0L) {
            edit.putLong(TRACKING_HOURS_MS, safeAdd(prefs.getLong(TRACKING_HOURS_MS, 0L), elapsed));
        }
        boolean studying = enabled && (PRODUCTIVE.equals(rule) || (HALF.equals(rule) && MODE_STUDY.equals(mode)));
        boolean spending = enabled && (UNPRODUCTIVE.equals(rule)
                || (HALF.equals(rule) && MODE_BREAK.equals(mode)));
        long chargedSpendMs = 0L;

        if (studying && elapsed > 0L) {
            long productiveFocus = Math.max(0L, prefs.getLong(PRODUCTIVE_FOCUS_MS, 0L));
            edit.putLong(PRODUCTIVE_FOCUS_MS, safeAdd(productiveFocus, elapsed));
            int studyMinutes = ratioStudyMinutes();
            int breakMinutes = ratioBreakMinutes();
            long numerator = elapsed * breakMinutes + prefs.getLong(EARN_REMAINDER, 0L);
            long earned = numerator / studyMinutes;
            edit.putLong(EARN_REMAINDER, numerator % studyMinutes);
            if (!sharedWallet) balance = Math.min(MAX_BALANCE_MS, safeAdd(balance, earned));
            recordStudy(edit, elapsed, System.currentTimeMillis());
        } else if (spending && elapsed > 0L) {
            chargedSpendMs = Math.min(balance, elapsed);
            balance -= chargedSpendMs;
        }

        if (sharedWallet) edit.putLong(deviceReserveKey(walletOwner), balance);
        else edit.putLong(BALANCE, balance);
        edit.putLong(LAST_TICK, now);
        if (sharedWallet && enabled && elapsed > 0L) {
            recordSharedActivity(edit, elapsed, studying ? elapsed : 0L, chargedSpendMs,
                    ratioStudyMinutes(), ratioBreakMinutes(), System.currentTimeMillis());
        }
        if (enabled && elapsed > 0L) touchState(edit);
        edit.apply();
    }

    private void recordSharedActivity(SharedPreferences.Editor edit, long trackingDeltaMs,
                                      long focusDeltaMs, long spendDeltaMs,
                                      int studyMinutes, int breakMinutes, long wallNow) {
        String id = prefs.getString(ACTIVE_ACTIVITY_EVENT_ID, "");
        JSONObject event = null;
        String key = id.isEmpty() ? "" : ACTIVITY_EVENT_PREFIX + id;
        if (!key.isEmpty()) {
            try { event = new JSONObject(prefs.getString(key, "{}")); }
            catch (JSONException ignored) { event = null; }
        }
        String activityDate = utcDateAt(wallNow);
        if (event == null || !activityDate.equals(event.optString("activity_date", ""))
                || studyMinutes != event.optInt("ratio_study_minutes", studyMinutes)
                || breakMinutes != event.optInt("ratio_break_minutes", breakMinutes)
                || event.optLong("tracking_ms", 0L) >= MAX_ACTIVITY_EVENT_MS) {
            if (event != null) closeActivityEvent(edit, id, event);
            id = UUID.randomUUID().toString();
            key = ACTIVITY_EVENT_PREFIX + id;
            event = new JSONObject();
            try {
                event.put("event_id", id);
                event.put("activity_date", activityDate);
                event.put("tracking_ms", 0L);
                event.put("focus_ms", 0L);
                event.put("spend_ms", 0L);
                event.put("server_tracking_ms", 0L);
                event.put("server_focus_ms", 0L);
                event.put("server_spend_ms", 0L);
                event.put("ratio_study_minutes", studyMinutes);
                event.put("ratio_break_minutes", breakMinutes);
                event.put("closed", false);
            } catch (JSONException ignored) { return; }
        }
        try {
            event.put("tracking_ms", safeAdd(event.optLong("tracking_ms", 0L), trackingDeltaMs));
            event.put("focus_ms", safeAdd(event.optLong("focus_ms", 0L), focusDeltaMs));
            event.put("spend_ms", safeAdd(event.optLong("spend_ms", 0L), spendDeltaMs));
            boolean close = event.optLong("tracking_ms", 0L) >= MAX_ACTIVITY_EVENT_MS;
            event.put("closed", close);
            edit.putString(key, event.toString());
            if (close) edit.remove(ACTIVE_ACTIVITY_EVENT_ID);
            else edit.putString(ACTIVE_ACTIVITY_EVENT_ID, id);
        } catch (JSONException ignored) { }
    }

    private void closeActiveActivityEvent() {
        String id = prefs.getString(ACTIVE_ACTIVITY_EVENT_ID, "");
        if (id.isEmpty()) return;
        String key = ACTIVITY_EVENT_PREFIX + id;
        JSONObject event;
        try { event = new JSONObject(prefs.getString(key, "{}")); }
        catch (JSONException ignored) { prefs.edit().remove(ACTIVE_ACTIVITY_EVENT_ID).remove(key).apply(); return; }
        SharedPreferences.Editor edit = prefs.edit();
        closeActivityEvent(edit, id, event);
        edit.remove(ACTIVE_ACTIVITY_EVENT_ID).apply();
    }

    private void closeActivityEvent(SharedPreferences.Editor edit, String id, JSONObject event) {
        try { event.put("closed", true); } catch (JSONException ignored) { }
        long tracking = event.optLong("tracking_ms", 0L);
        long focus = event.optLong("focus_ms", 0L);
        long spend = event.optLong("spend_ms", 0L);
        boolean acknowledged = event.optLong("server_tracking_ms", 0L) >= tracking
                && event.optLong("server_focus_ms", 0L) >= focus
                && event.optLong("server_spend_ms", 0L) >= spend;
        String key = ACTIVITY_EVENT_PREFIX + id;
        if (acknowledged) edit.remove(key);
        else edit.putString(key, event.toString());
        edit.remove(ACTIVE_ACTIVITY_EVENT_ID);
    }

    private void addStandaloneSpendEvent(SharedPreferences.Editor edit, long amountMs) {
        if (amountMs <= 0L || !sharedWalletActive()) return;
        String id = UUID.randomUUID().toString();
        JSONObject event = new JSONObject();
        try {
            event.put("event_id", id);
            event.put("activity_date", utcDateAt(System.currentTimeMillis()));
            event.put("tracking_ms", 0L);
            event.put("focus_ms", 0L);
            event.put("spend_ms", amountMs);
            event.put("server_tracking_ms", 0L);
            event.put("server_focus_ms", 0L);
            event.put("server_spend_ms", 0L);
            event.put("ratio_study_minutes", ratioStudyMinutes());
            event.put("ratio_break_minutes", ratioBreakMinutes());
            event.put("closed", true);
            edit.putString(ACTIVITY_EVENT_PREFIX + id, event.toString());
        } catch (JSONException ignored) { }
    }

    private String deviceReserveKey(String userId) { return DEVICE_RESERVE_MS + ":" + userId; }
    private String serverReserveKey(String userId) { return SERVER_RESERVE_MS + ":" + userId; }
    private String sharedBalanceKey(String userId) { return SHARED_BALANCE_MS + ":" + userId; }
    private String serverSharedBalanceKey(String userId) { return SERVER_SHARED_BALANCE_MS + ":" + userId; }
    private String walletRevisionKey(String userId) { return SHARED_WALLET_REVISION + ":" + userId; }
    private String sharedProductiveFocusKey(String userId) { return SHARED_PRODUCTIVE_FOCUS_MS + ":" + userId; }
    private String sharedTrackingKey(String userId) { return SHARED_TRACKING_MS + ":" + userId; }

    private long safeAdd(long left, long right) {
        if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        if (right < 0L && left < Long.MIN_VALUE - right) return Long.MIN_VALUE;
        return left + right;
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
        closeActiveActivityEvent();
        prefs.edit().putString(ACTIVE_PACKAGE, packageName == null ? "" : packageName)
                .putString(ACTIVE_MODE, "").putLong(LAST_TICK, now).apply();
    }

    synchronized void setActiveMode(String mode, long now) {
        checkpoint(now);
        closeActiveActivityEvent();
        prefs.edit().putString(ACTIVE_MODE, mode == null ? "" : mode)
                .putLong(LAST_TICK, now).apply();
    }

    synchronized void clearActive(long now) { setActivePackage("", now); }

    /** Drop stale foreground state after Android restarts the service; don't charge the service gap. */
    synchronized void resetActiveAfterRestart(long now) {
        closeActiveActivityEvent();
        prefs.edit().putString(ACTIVE_PACKAGE, "").putString(ACTIVE_MODE, "")
                .putLong(LAST_TICK, now).apply();
    }

    synchronized void pauseActive(long now) {
        checkpoint(now);
        closeActiveActivityEvent();
        prefs.edit().putString(ACTIVE_PACKAGE, "").putLong(LAST_TICK, now).apply();
    }

    synchronized String activeMode() { return prefs.getString(ACTIVE_MODE, ""); }

    synchronized boolean shouldBlock(String packageName, String mode) {
        String rule = category(packageName);
        boolean isStudy = PRODUCTIVE.equals(rule) || (HALF.equals(rule) && MODE_STUDY.equals(mode));
        boolean isBreak = UNPRODUCTIVE.equals(rule) || (HALF.equals(rule) && MODE_BREAK.equals(mode));
        return isBreak && balance() <= 0L;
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
    private static String utcDateAt(long time) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(time));
    }
}
