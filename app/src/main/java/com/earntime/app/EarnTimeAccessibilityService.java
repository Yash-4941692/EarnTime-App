package com.earntime.app;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Foreground-app timer and app-blocking overlay. YouTube text is inspected only for home/search UI state. */
public final class EarnTimeAccessibilityService extends AccessibilityService {
    private static final String YOUTUBE = "com.google.android.youtube";
    private static final String OVERLAY_NONE = "";
    private static final String OVERLAY_MODE = "mode";
    private static final String OVERLAY_TIME = "time";
    private static final String OVERLAY_HOME = "home";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private EarnTimeStore store;
    private SupabaseRepository cloud;
    private ExecutorService cloudExecutor;
    private long lastCloudSyncAt;
    private WindowManager windowManager;
    private android.view.View blocker;
    private String overlayKind = OVERLAY_NONE;
    private String foreground = "";
    private boolean searchTransition;
    private boolean screenReceiverRegistered;
    private final Map<String, String> halfModesThisVisit = new HashMap<>();
    private final Map<String, Runnable> pendingHalfModeResets = new HashMap<>();

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                scheduleHalfModeReset(foreground);
                foreground = "";
                removeBlocker();
                if (store != null) store.clearActive(SystemClock.elapsedRealtime());
            }
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (store != null) {
                long now = SystemClock.elapsedRealtime();
                store.checkpoint(now);
                if (store.trackingActive()) {
                    updateBlocker();
                } else {
                    removeBlocker();
                    if (!store.activePackage().isEmpty()) store.pauseActive(now);
                }
                if (cloud != null && cloud.isConfigured() && cloud.isSignedIn()
                        && now - lastCloudSyncAt >= 60_000L && cloudExecutor != null && !cloudExecutor.isShutdown()) {
                    lastCloudSyncAt = now;
                    String userId = cloud.userId();
                    if (store.canSyncWithAccount(userId)) {
                        cloudExecutor.execute(() -> syncAccountSnapshot(userId));
                    } else {
                        cloudExecutor.execute(() -> { try { cloud.syncProductiveProfile(0L); } catch (Exception ignored) { } });
                    }
                }
            }
            handler.postDelayed(this, 1000L);
        }
    };

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        store = new EarnTimeStore(this);
        cloud = new SupabaseRepository(this);
        cloudExecutor = Executors.newSingleThreadExecutor();
        store.resetActiveAfterRestart(SystemClock.elapsedRealtime());
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenReceiver, filter);
        screenReceiverRegistered = true;
        handler.post(ticker);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null || store == null) return;
        String packageName = event.getPackageName().toString();
        if (packageName.equals(getPackageName())) {
            // Our own accessibility overlay can emit window events. Do not mistake it for foreground navigation.
            if (blocker != null) return;
            scheduleHalfModeReset(foreground);
            foreground = "";
            store.clearActive(SystemClock.elapsedRealtime());
            return;
        }
        if (!store.trackingActive()) {
            foreground = packageName;
            store.clearActive(SystemClock.elapsedRealtime());
            removeBlocker();
            return;
        }
        if (!packageName.equals(foreground)) {
            if (!isTransientSystemUi(packageName)) scheduleHalfModeReset(foreground);
            Runnable reset = pendingHalfModeResets.remove(packageName);
            if (reset != null) handler.removeCallbacks(reset);
            foreground = packageName;
            long now = SystemClock.elapsedRealtime();
            store.setActivePackage(packageName, now);
            if (EarnTimeStore.HALF.equals(store.category(packageName))) {
                String remembered = halfModesThisVisit.get(packageName);
                if (remembered != null) store.setActiveMode(remembered, now);
            }
        }
        if (!searchTransition) updateBlocker();
    }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        handler.removeCallbacks(ticker);
        if (cloudExecutor != null) cloudExecutor.shutdownNow();
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
            screenReceiverRegistered = false;
        }
        if (store != null) store.clearActive(SystemClock.elapsedRealtime());
        removeBlocker();
        super.onDestroy();
    }

    private void syncAccountSnapshot(String userId) {
        try {
            JSONObject local = store.exportAccountState();
            JSONObject canonical = cloud.syncAccountState(local);
            store.restoreAccountStateIfNewer(canonical);
            store.markAccountOwner(userId);
            cloud.syncProductiveProfile(store.productiveFocusTimeMs());
        } catch (Exception ignored) {
            // A temporary network/schema error keeps the local copy intact; the next interval retries.
        }
    }

    private boolean isTransientSystemUi(String packageName) {
        if ("com.android.systemui".equals(packageName)
                || "com.android.permissioncontroller".equals(packageName)
                || "com.google.android.packageinstaller".equals(packageName)) return true;
        String defaultIme = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        if (defaultIme != null && defaultIme.startsWith(packageName + "/")) return true;
        return getPackageManager().getLaunchIntentForPackage(packageName) == null;
    }

    /** Keep a Half-unproductive choice through keyboard/system UI interruptions; reset after leaving for 2 minutes. */
    private void scheduleHalfModeReset(String packageName) {
        if (packageName == null || packageName.isEmpty()
                || !EarnTimeStore.HALF.equals(store.category(packageName))) return;
        Runnable old = pendingHalfModeResets.remove(packageName);
        if (old != null) handler.removeCallbacks(old);
        Runnable reset = () -> {
            if (!packageName.equals(foreground)) halfModesThisVisit.remove(packageName);
            pendingHalfModeResets.remove(packageName);
        };
        pendingHalfModeResets.put(packageName, reset);
        handler.postDelayed(reset, 2 * 60_000L);
    }

    private void updateBlocker() {
        if (foreground.isEmpty() || foreground.equals(getPackageName())) {
            removeBlocker();
            return;
        }
        if (searchTransition) return;

        String category = store.category(foreground);
        String mode = store.activeMode();
        if (OVERLAY_MODE.equals(overlayKind)) {
            if (EarnTimeStore.HALF.equals(category) && mode.isEmpty()) return;
            removeBlocker();
        } else if (OVERLAY_TIME.equals(overlayKind)) {
            if (store.shouldBlock(foreground, mode)) return;
            removeBlocker();
        } else if (OVERLAY_HOME.equals(overlayKind)) {
            // Keep the Home page covered until the user chooses Search or leaves YouTube.
            if (YOUTUBE.equals(foreground)) return;
            removeBlocker();
        }

        if (EarnTimeStore.HALF.equals(category) && mode.isEmpty()) {
            showModeChooser();
            return;
        }
        if (store.shouldBlock(foreground, mode)) {
            showTimeBlocker();
            return;
        }

        if (isYoutubeProductive(category, mode) && isYoutubeHome()) {
            showHomepageBlocker();
            return;
        }
        // An overlay pauses tracked time. Resume only once the foreground page is permitted again.
        if (!foreground.equals(store.activePackage())) {
            store.setActivePackage(foreground, SystemClock.elapsedRealtime());
            if (!mode.isEmpty()) store.setActiveMode(mode, SystemClock.elapsedRealtime());
        }
    }

    private boolean isYoutubeProductive(String category, String mode) {
        return YOUTUBE.equals(foreground) && (EarnTimeStore.PRODUCTIVE.equals(category)
                || (EarnTimeStore.HALF.equals(category) && EarnTimeStore.MODE_STUDY.equals(mode)));
    }

    private void showModeChooser() {
        showOverlay(OVERLAY_MODE, "Choose your mode", "This app is half-unproductive. Choose how this session counts.",
                "Study mode", () -> chooseHalfMode(EarnTimeStore.MODE_STUDY),
                "Break mode", () -> chooseHalfMode(EarnTimeStore.MODE_BREAK));
    }

    private void chooseHalfMode(String mode) {
        removeBlocker();
        halfModesThisVisit.put(foreground, mode);
        store.setActivePackage(foreground, SystemClock.elapsedRealtime());
        store.setActiveMode(mode, SystemClock.elapsedRealtime());
        updateBlocker();
    }

    private void showTimeBlocker() {
        boolean halfBreak = EarnTimeStore.HALF.equals(store.category(foreground))
                && EarnTimeStore.MODE_BREAK.equals(store.activeMode());
        showOverlay(OVERLAY_TIME, "Your screen time is up", "Study in a productive app to earn more time. Unproductive apps stay blocked until you earn it.",
                "Open EarnTime", () -> {
                    removeBlocker();
                    scheduleHalfModeReset(foreground);
                    foreground = "";
                    store.clearActive(SystemClock.elapsedRealtime());
                    try {
                        Intent intent = new Intent(this, MainActivity.class);
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        startActivity(intent);
                    } catch (Exception ignored) { }
                }, halfBreak ? "Switch to Study Mode" : null, halfBreak ? () -> {
                    removeBlocker();
                    halfModesThisVisit.put(foreground, EarnTimeStore.MODE_STUDY);
                    store.setActivePackage(foreground, SystemClock.elapsedRealtime());
                    store.setActiveMode(EarnTimeStore.MODE_STUDY, SystemClock.elapsedRealtime());
                    updateBlocker();
                } : null);
    }

    private void showHomepageBlocker() {
        showOverlay(OVERLAY_HOME, "Homepage detected", "Go directly to Search in Productive Mode. YouTube Home is not available during a study session.",
                "Go to Search", this::goToYoutubeSearch, null, null);
    }

    private void goToYoutubeSearch() {
        removeBlocker();
        searchTransition = true;
        handler.postDelayed(() -> {
            boolean opened = clickYoutubeSearchControl();
            if (!opened) openYoutubeSearchUrl();
            handler.postDelayed(() -> {
                searchTransition = false;
                if (!foreground.isEmpty()) {
                    store.setActivePackage(foreground, SystemClock.elapsedRealtime());
                    if (EarnTimeStore.HALF.equals(store.category(foreground))) {
                        halfModesThisVisit.put(foreground, EarnTimeStore.MODE_STUDY);
                        store.setActiveMode(EarnTimeStore.MODE_STUDY, SystemClock.elapsedRealtime());
                    }
                }
                updateBlocker();
            }, 1200L);
        }, 250L);
    }

    private boolean clickYoutubeSearchControl() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        return root != null && clickSearchNode(root);
    }

    private boolean clickSearchNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        String id = node.getViewIdResourceName();
        CharSequence description = node.getContentDescription();
        CharSequence text = node.getText();
        String label = ((description == null ? "" : description.toString()) + " "
                + (text == null ? "" : text.toString())).trim().toLowerCase(java.util.Locale.ROOT);
        boolean searchButton = ((id != null && id.toLowerCase(java.util.Locale.ROOT).contains("search"))
                || label.equals("search") || label.startsWith("search button")) && node.isClickable();
        if (searchButton && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        for (int i = 0; i < node.getChildCount(); i++) {
            if (clickSearchNode(node.getChild(i))) return true;
        }
        return false;
    }

    private void openYoutubeSearchUrl() {
        try {
            Intent search = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=study"));
            search.setPackage(YOUTUBE);
            search.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(search);
        } catch (Exception ignored) { }
    }

    /** Inspect only UI IDs and the Home tab state; never retain or transmit visible text. */
    private boolean isYoutubeHome() {
        if (!YOUTUBE.equals(foreground)) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        UiState state = new UiState();
        inspectYoutubeUi(root, state, 0);
        return !state.searchResults && (state.homeSelected || state.homeFeedId);
    }

    private static final class UiState {
        boolean homeSelected;
        boolean homeFeedId;
        boolean searchResults;
    }

    private void inspectYoutubeUi(AccessibilityNodeInfo node, UiState state, int depth) {
        if (node == null || depth > 35) return;
        String id = node.getViewIdResourceName();
        if (id != null) {
            String normalized = id.toLowerCase(java.util.Locale.ROOT);
            if (normalized.contains("feed_recycler_view") || normalized.contains("home_feed")
                    || normalized.contains("browse_fragment")) state.homeFeedId = true;
            if (normalized.contains("search_results") || normalized.contains("search_result")
                    || normalized.contains("search_edit_text") || normalized.contains("search_query")) state.searchResults = true;
        }
        CharSequence label = node.getText() != null ? node.getText() : node.getContentDescription();
        if (label != null && "home".equalsIgnoreCase(label.toString().trim()) && node.isSelected()) {
            state.homeSelected = true;
        }
        for (int i = 0; i < node.getChildCount(); i++) inspectYoutubeUi(node.getChild(i), state, depth + 1);
    }

    private void showOverlay(String kind, String titleText, String message,
                             String firstLabel, Runnable firstAction,
                             String secondLabel, Runnable secondAction) {
        if (blocker != null && kind.equals(overlayKind)) return;
        removeBlocker();
        // Do not keep earning or spending while a gate covers the foreground app.
        store.pauseActive(SystemClock.elapsedRealtime());
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(dp(30), dp(36), dp(30), dp(36));
        root.setBackgroundColor(Color.rgb(13, 20, 36));
        TextView icon = new TextView(this);
        icon.setText("⏳"); icon.setTextSize(42); icon.setGravity(Gravity.CENTER);
        root.addView(icon, new LinearLayout.LayoutParams(-1, -2));
        TextView title = new TextView(this);
        title.setText(titleText); title.setTextColor(Color.WHITE); title.setTextSize(25);
        title.setTypeface(null, Typeface.BOLD); title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(14), 0, dp(8)); root.addView(title, new LinearLayout.LayoutParams(-1, -2));
        TextView detail = new TextView(this);
        detail.setText(message); detail.setTextColor(Color.rgb(190, 201, 221));
        detail.setTextSize(16); detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, dp(8), 0, dp(22)); root.addView(detail, new LinearLayout.LayoutParams(-1, -2));
        addOverlayButton(root, firstLabel, firstAction);
        if (secondLabel != null) {
            LinearLayout.LayoutParams secondLp = new LinearLayout.LayoutParams(-1, -2);
            secondLp.topMargin = dp(9);
            Button second = createButton(secondLabel);
            second.setOnClickListener(v -> secondAction.run());
            root.addView(second, secondLp);
        }
        blocker = root;
        overlayKind = kind;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        try { windowManager.addView(blocker, params); }
        catch (Exception e) { blocker = null; overlayKind = OVERLAY_NONE; }
    }

    private void addOverlayButton(LinearLayout root, String label, Runnable action) {
        Button button = createButton(label);
        button.setOnClickListener(v -> action.run());
        root.addView(button, new LinearLayout.LayoutParams(-1, -2));
    }

    private Button createButton(String label) {
        Button button = new Button(this);
        button.setText(label); button.setAllCaps(false); button.setTextSize(15);
        button.setTextColor(Color.rgb(13, 20, 36));
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(117, 225, 181)));
        return button;
    }

    private void removeBlocker() {
        if (blocker != null && windowManager != null) {
            try { windowManager.removeView(blocker); } catch (Exception ignored) { }
        }
        blocker = null;
        overlayKind = OVERLAY_NONE;
    }

    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }
}
