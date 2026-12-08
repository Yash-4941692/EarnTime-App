package com.earntime.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Small Supabase Auth/PostgREST client. Calls are made off the main thread by MainActivity. */
final class SupabaseRepository {
    private static final String PREFS = "earntime_cloud_session";
    private final SharedPreferences session;
    private final String baseUrl = BuildConfig.SUPABASE_URL == null ? "" : BuildConfig.SUPABASE_URL.replaceAll("/+$", "");
    private final String anonKey = BuildConfig.SUPABASE_ANON_KEY == null ? "" : BuildConfig.SUPABASE_ANON_KEY;

    SupabaseRepository(Context context) {
        session = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    boolean isBackendConfigured() {
        return baseUrl.startsWith("https://") && !anonKey.trim().isEmpty();
    }

    String backendConfigurationIssue() {
        if (!baseUrl.startsWith("https://")) return "The Supabase Project URL is missing or invalid in this build.";
        if (anonKey.trim().isEmpty()) return "The Supabase anon/publishable key is missing in this build.";
        return "";
    }

    boolean isConfigured() {
        return isBackendConfigured() && !BuildConfig.GOOGLE_WEB_CLIENT_ID.isEmpty();
    }

    boolean isSignedIn() { return !session.getString("access_token", "").isEmpty(); }
    String userId() { return session.getString("user_id", ""); }
    String displayName() { return session.getString("display_name", ""); }

    JSONObject signInWithGoogleIdToken(String idToken, String name, String email) throws Exception {
        JSONObject request = new JSONObject();
        request.put("provider", "google");
        request.put("id_token", idToken);
        JSONObject response = call("/auth/v1/token?grant_type=id_token", "POST", request, false, false);
        JSONObject user = response.optJSONObject("user");
        if (user == null) throw new IllegalStateException("Supabase did not return a signed-in user.");
        String id = user.getString("id");
        String preferred = name == null || name.trim().isEmpty() ? email : name;
        session.edit().putString("access_token", response.getString("access_token"))
                .putString("refresh_token", response.optString("refresh_token", ""))
                .putString("user_id", id).putString("display_name", preferred)
                .putLong("session_time", System.currentTimeMillis()).apply();
        // Treat the Supabase Auth response as sign-in success. Profile and group sync happen
        // separately so a slow PostgREST write cannot turn a completed login into a timeout.
        return user;
    }

    /** Stores non-wallet settings and progress in a device-scoped row, never a shared account snapshot. */
    JSONObject syncDeviceState(String deviceId, JSONObject state) throws Exception {
        if (state == null) throw new IllegalArgumentException("Device state is empty.");
        JSONObject request = new JSONObject();
        request.put("p_device_id", deviceId);
        request.put("p_state", state);
        request.put("p_state_updated_at_ms", Math.max(0L, state.optLong("state_updated_at_ms", 0L)));
        JSONObject response = call("/rest/v1/rpc/sync_earntime_device_state", "POST", request, true, false);
        JSONObject canonical = response.optJSONObject("state");
        return canonical == null ? response : canonical;
    }

    /** Applies idempotent per-device activity and transactional wallet changes on the server. */
    JSONObject syncSharedWallet(String deviceId, long initialBalanceMs, JSONObject migrationState,
                                long allowanceTargetMs, JSONArray events) throws Exception {
        JSONObject request = new JSONObject();
        request.put("p_device_id", deviceId);
        request.put("p_initial_balance_ms", Math.max(0L, initialBalanceMs));
        JSONObject migration = migrationState == null ? new JSONObject() : migrationState;
        request.put("p_initial_productive_focus_ms", Math.max(0L, migration.optLong("productive_focus_ms", 0L)));
        request.put("p_initial_tracking_ms", Math.max(0L, migration.optLong("tracking_hours_ms", 0L)));
        request.put("p_initial_milestone_hours", Math.max(0, migration.optInt("last_milestone_hours", 0)));
        request.put("p_allowance_target_ms", Math.max(0L, allowanceTargetMs));
        request.put("p_events", events == null ? new JSONArray() : events);
        return call("/rest/v1/rpc/sync_earntime_shared_wallet", "POST", request, true, false);
    }

    void syncProductiveProfile() throws Exception {
        JSONObject profile = new JSONObject();
        profile.put("p_display_name", displayName());
        call("/rest/v1/rpc/sync_earntime_productive_profile", "POST", profile, true, false);
    }

    private void ensureProfile() throws Exception {
        syncProductiveProfile();
    }

    void signOut() {
        session.edit().clear().apply();
    }

    JSONArray myGroups() throws Exception {
        String id = encode(userId());
        return array(call("/rest/v1/group_members?select=group_id,groups(id,name,visibility,invite_code,created_by)&user_id=eq." + id
                + "&order=joined_at.desc", "GET", null, true, false));
    }

    JSONArray publicGroups() throws Exception {
        return array(call("/rest/v1/groups?select=id,name,visibility,created_by&visibility=eq.public&order=created_at.desc&limit=30",
                "GET", null, true, false));
    }

    JSONObject createGroup(String name, boolean isPublic) throws Exception {
        ensureProfile();
        JSONObject group = new JSONObject();
        group.put("name", name.trim()); group.put("visibility", isPublic ? "public" : "private");
        group.put("created_by", userId());
        JSONArray created = array(call("/rest/v1/groups?select=id,name,visibility,invite_code,created_by", "POST", group, true, false));
        if (created.length() == 0) throw new IllegalStateException("The group was created without a returned ID.");
        JSONObject result = created.getJSONObject(0);
        String id = result.getString("id");
        JSONObject member = new JSONObject(); member.put("group_id", id); member.put("user_id", userId());
        call("/rest/v1/group_members", "POST", member, true, true);
        return result;
    }

    void joinPublicGroup(String groupId) throws Exception {
        ensureProfile();
        JSONObject member = new JSONObject(); member.put("group_id", groupId); member.put("user_id", userId());
        call("/rest/v1/group_members", "POST", member, true, true);
    }

    void joinPrivateGroup(String inviteCode) throws Exception {
        ensureProfile();
        JSONObject body = new JSONObject(); body.put("p_invite_code", inviteCode.trim());
        call("/rest/v1/rpc/join_private_group", "POST", body, true, true);
    }

    void leaveGroup(String groupId) throws Exception {
        JSONObject body = new JSONObject(); body.put("p_group_id", groupId);
        call("/rest/v1/rpc/leave_earntime_group", "POST", body, true, true);
    }

    void deleteGroup(String groupId) throws Exception {
        JSONObject body = new JSONObject(); body.put("p_group_id", groupId);
        call("/rest/v1/rpc/delete_earntime_group", "POST", body, true, true);
    }

    JSONArray leaderboard(String groupId) throws Exception {
        String path = "/rest/v1/group_members?select=user_id,profiles!inner(display_name,wallet_remaining_ms)"
                + "&group_id=eq." + encode(groupId)
                + "&order=profiles(wallet_remaining_ms).desc&limit=50";
        return array(call(path, "GET", null, true, false));
    }

    JSONArray studyGroupMembers(String groupId) throws Exception {
        String path = "/rest/v1/group_members?select=user_id,profiles!inner(display_name)"
                + "&group_id=eq." + encode(groupId)
                + "&user_id=neq." + encode(userId()) + "&order=joined_at.asc";
        return array(call(path, "GET", null, true, false));
    }

    JSONObject sendStudyInvite(String groupId, String recipientId) throws Exception {
        JSONObject request = new JSONObject();
        request.put("p_group_id", groupId);
        request.put("p_recipient_id", recipientId);
        return call("/rest/v1/rpc/send_earntime_study_invite", "POST", request, true, false);
    }

    void registerStudyPushToken(String deviceId, String fcmToken) throws Exception {
        if (deviceId == null || deviceId.trim().isEmpty() || fcmToken == null || fcmToken.trim().isEmpty()) {
            throw new IllegalArgumentException("A device ID and notification token are required.");
        }
        JSONObject request = new JSONObject();
        request.put("p_device_id", deviceId);
        request.put("p_fcm_token", fcmToken);
        call("/rest/v1/rpc/register_earntime_study_push_token", "POST", request, true, false);
    }

    void unregisterStudyPushToken(String deviceId) throws Exception {
        if (deviceId == null || deviceId.trim().isEmpty()) return;
        JSONObject request = new JSONObject();
        request.put("p_device_id", deviceId);
        call("/rest/v1/rpc/unregister_earntime_study_push_token", "POST", request, true, false);
    }

    JSONObject sendStudyInviteNotification(String inviteId) throws Exception {
        if (inviteId == null || inviteId.trim().isEmpty()) throw new IllegalArgumentException("Study invitation ID is required.");
        JSONObject request = new JSONObject();
        request.put("invite_id", inviteId);
        return call("/functions/v1/send-study-notification", "POST", request, true, false);
    }

    JSONArray pendingStudyInvites() throws Exception {
        return array(call("/rest/v1/rpc/list_earntime_study_invites", "POST", new JSONObject(), true, false));
    }

    void respondStudyInvite(String inviteId, boolean accept) throws Exception {
        JSONObject request = new JSONObject();
        request.put("p_invite_id", inviteId);
        request.put("p_accept", accept);
        call("/rest/v1/rpc/respond_earntime_study_invite", "POST", request, true, false);
    }

    JSONArray groupApps(String groupId, String userId) throws Exception {
        String path = "/rest/v1/group_app_rules?select=app_name,package_name,category"
                + "&group_id=eq." + encode(groupId) + "&user_id=eq." + encode(userId)
                + "&order=category.asc,app_name.asc";
        return array(call(path, "GET", null, true, false));
    }

    void syncGroupApps(String groupId, JSONArray apps) throws Exception {
        JSONObject request = new JSONObject();
        request.put("p_group_id", groupId);
        request.put("p_apps", apps == null ? new JSONArray() : apps);
        call("/rest/v1/rpc/sync_earntime_group_apps", "POST", request, true, false);
    }

    String inviteCode(String groupId) throws Exception {
        String path = "/rest/v1/groups?select=invite_code&id=eq." + encode(groupId) + "&limit=1";
        JSONArray result = array(call(path, "GET", null, true, false));
        return result.length() == 0 ? "" : result.getJSONObject(0).optString("invite_code", "");
    }

    private JSONObject call(String path, String method, JSONObject body, boolean authenticated, boolean minimal) throws Exception {
        if (!isBackendConfigured()) throw new IllegalStateException(backendConfigurationIssue());
        if (authenticated) refreshIfNeeded();
        HttpURLConnection connection = (HttpURLConnection) new URL(baseUrl + path).openConnection();
        connection.setRequestMethod(method);
        // Sync runs off the UI thread; tolerate slower mobile networks and cold database starts.
        connection.setConnectTimeout(10_000); connection.setReadTimeout(15_000);
        connection.setRequestProperty("apikey", anonKey);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Content-Type", "application/json");
        String access = authenticated ? session.getString("access_token", "") : anonKey;
        connection.setRequestProperty("Authorization", "Bearer " + (access.isEmpty() ? anonKey : access));
        if (method.equals("POST") && minimal) connection.setRequestProperty("Prefer", "return=minimal,resolution=merge-duplicates");
        else if (method.equals("POST")) connection.setRequestProperty("Prefer", "return=representation");
        if (body != null) {
            connection.setDoOutput(true);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = connection.getResponseCode();
        InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
        String text = stream == null ? "" : readAll(stream);
        connection.disconnect();
        if (status < 200 || status >= 300) {
            if (status == 401 && authenticated && refreshSession()) return call(path, method, body, true, minimal);
            String detail = text;
            try {
                JSONObject errorBody = new JSONObject(text);
                String code = errorBody.optString("code", "");
                String message = errorBody.optString("message", errorBody.optString("msg", text));
                String hint = errorBody.optString("hint", "");
                detail = (code.isEmpty() ? "" : code + ": ") + message;
                if (!hint.isEmpty()) detail += " (" + hint + ")";
            } catch (Exception ignored) { }
            throw new IllegalStateException("Supabase request failed (" + status + "): " + detail);
        }
        if (text.trim().isEmpty()) return new JSONObject();
        try { return new JSONObject(text); } catch (Exception ignored) {
            JSONObject wrapper = new JSONObject(); wrapper.put("_array", new JSONArray(text)); return wrapper;
        }
    }


    private void refreshIfNeeded() throws Exception {
        long savedAt = session.getLong("session_time", 0L);
        if (System.currentTimeMillis() - savedAt > 45L * 60_000L && !refreshSession()) {
            throw new IllegalStateException("Your sign-in expired. Please sign in with Google again.");
        }
    }

    private boolean refreshSession() throws Exception {
        String refresh = session.getString("refresh_token", "");
        if (refresh.isEmpty()) return false;
        JSONObject body = new JSONObject(); body.put("refresh_token", refresh);
        JSONObject response = call("/auth/v1/token?grant_type=refresh_token", "POST", body, false, false);
        if (!response.has("access_token")) return false;
        session.edit().putString("access_token", response.getString("access_token"))
                .putString("refresh_token", response.optString("refresh_token", refresh))
                .putLong("session_time", System.currentTimeMillis()).apply();
        return true;
    }

    private JSONArray array(JSONObject value) { return value.optJSONArray("_array") == null ? new JSONArray() : value.optJSONArray("_array"); }
    private String encode(String value) throws Exception { return URLEncoder.encode(value, "UTF-8"); }
    private String readAll(InputStream input) throws Exception {
        try (InputStream in = input; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return bytes.toString("UTF-8");
        }
    }
}
