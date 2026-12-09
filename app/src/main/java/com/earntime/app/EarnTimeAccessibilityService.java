package com.earntime.app;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
    private static final String[] ZERO_TIME_QUOTES = {
            "Small progress is still progress.",
            "Begin again. A reset is progress, too.",
            "Your future self is cheering for your next good choice.",
            "One focused minute is a strong place to start.",
            "You can do hard things, one step at a time.",
            "A calm restart can change the whole day.",
            "Choose the next good step; it does not have to be perfect.",
            "Focus is a practice. Take a breath and come back to it.",
            "Little by little, a little becomes a lot.",
            "Your goals are worth one more try.",
            "A pause is not a setback. It is a chance to reset.",
            "Give your attention to what matters next."
    };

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
    private String transientReturnPackage = "";

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                halfModesThisVisit.clear();
                transientReturnPackage = "";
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
                        cloudExecutor.execute(() -> syncSharedAccountState(userId));
                    } else {
                        cloudExecutor.execute(() -> { try { cloud.syncProductiveProfile(); } catch (Exception ignored) { } });
                    }
                }
            }
            handler.postDelayed(this, 1000L);
        }
    };

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        StudyInviteNotifications.clearAccessibilityRecoveryNotification(this);
        store = EarnTimeStore.getInstance(this);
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
            halfModesThisVisit.clear();
            transientReturnPackage = "";
            foreground = "";
            store.clearActive(SystemClock.elapsedRealtime());
            return;
        }
        if (!store.trackingActive()) {
            halfModesThisVisit.clear();
            transientReturnPackage = "";
            foreground = packageName;
            store.clearActive(SystemClock.elapsedRealtime());
            removeBlocker();
            return;
        }
        if (!packageName.equals(foreground)) {
            boolean transientUi = isTransientSystemUi(packageName);
            boolean restorePreviousHalfMode = false;
            if (transientUi) {
                if (!foreground.isEmpty() && !isTransientSystemUi(foreground)
                        && EarnTimeStore.HALF.equals(store.category(foreground))) {
                    transientReturnPackage = foreground;
                }
            } else {
                restorePreviousHalfMode = !transientReturnPackage.isEmpty()
                        && packageName.equals(transientReturnPackage);
                if (!restorePreviousHalfMode) {
                    // A normal app switch ends the current Half-unproductive session, even on a quick return.
                    halfModesThisVisit.clear();
                } else {
                    String remembered = halfModesThisVisit.get(packageName);
                    halfModesThisVisit.clear();
                    if (remembered != null) halfModesThisVisit.put(packageName, remembered);
                }
                transientReturnPackage = "";
            }
            foreground = packageName;
            long now = SystemClock.elapsedRealtime();
            store.setActivePackage(packageName, now);
            if (restorePreviousHalfMode && EarnTimeStore.HALF.equals(store.category(packageName))) {
                String remembered = halfModesThisVisit.get(packageName);
                if (remembered != null) store.setActiveMode(remembered, now);
            }
        }
        if (!searchTransition) updateBlocker();
    }

    @Override public void onInterrupt() { }

    @Override public boolean onUnbind(Intent intent) {
        if (store != null && store.trackingEnabled() && !EarnTimeStore.hasMonitoringPermission(this)) {
            StudyInviteNotifications.showAccessibilityRecoveryNotification(this);
        }
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(ticker);
        if (cloudExecutor != null) cloudExecutor.shutdownNow();
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
            screenReceiverRegistered = false;
        }
        if (store != null) {
            store.clearActive(SystemClock.elapsedRealtime());
            if (store.trackingEnabled() && !EarnTimeStore.hasMonitoringPermission(this)) {
                StudyInviteNotifications.showAccessibilityRecoveryNotification(this);
            }
        }
        removeBlocker();
        super.onDestroy();
    }

    private void syncSharedAccountState(String userId) {
        try {
            long initialBalanceMs = store.beginSharedWallet(userId);
            if (initialBalanceMs < 0L) return;
            JSONObject local = store.exportDeviceState();
            JSONObject canonical = cloud.syncDeviceState(store.deviceId(), local);
            store.restoreDeviceStateIfNewer(canonical);
            JSONObject wallet = cloud.syncSharedWallet(store.deviceId(), initialBalanceMs,
                    store.walletMigrationState(userId), store.offlineAllowanceTargetMinutes() * 60_000L,
                    store.exportPendingActivityEvents());
            if (!store.applySharedWalletSnapshot(userId, wallet)) {
                throw new IllegalStateException("This device could not apply the shared wallet response.");
            }
            cloud.syncProductiveProfile();
        } catch (Exception ignored) {
            // The next connection/sync retries; spending remains limited to this device's reserved balance.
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
        showOverlay(OVERLAY_MODE, "How will you use this app?",
                "Choose Productive for Study or Unproductive for a Break. EarnTime will ask again when you reopen this app.",
                "Productive · Study mode", () -> chooseHalfMode(EarnTimeStore.MODE_STUDY),
                "Unproductive · Break mode", () -> chooseHalfMode(EarnTimeStore.MODE_BREAK));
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
        if (store.balance() <= 0L) {
            showZeroTimeQuoteBlocker(halfBreak);
            return;
        }
        showOverlay(OVERLAY_TIME, "Your screen time is up", "Study in a productive app to earn more time. Unproductive apps stay blocked until you earn it.",
                "Open EarnTime", this::openEarnTimeFromBlocker,
                halfBreak ? "Switch to Study Mode" : null, halfBreak ? this::switchHalfAppToStudy : null);
    }

    private void showZeroTimeQuoteBlocker(boolean halfBreak) {
        removeBlocker();
        store.pauseActive(SystemClock.elapsedRealtime());

        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(Color.argb(238, 6, 12, 23));
        scrim.setPadding(dp(22), dp(24), dp(22), dp(24));
        scrim.setClickable(true);
        scrim.setFocusable(true);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(24), dp(27), dp(24), dp(24));
        GradientDrawable cardBackground = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.rgb(30, 65, 69), Color.rgb(19, 31, 51)});
        cardBackground.setCornerRadius(dp(28));
        cardBackground.setStroke(dp(1), Color.rgb(73, 132, 124));
        card.setBackground(cardBackground);

        TextView icon = new TextView(this);
        icon.setText("🌱");
        icon.setTextSize(38);
        icon.setGravity(Gravity.CENTER);
        card.addView(icon, new LinearLayout.LayoutParams(-1, -2));

        TextView eyebrow = new TextView(this);
        eyebrow.setText("A MOMENT FOR YOU");
        eyebrow.setTextColor(Color.rgb(140, 236, 202));
        eyebrow.setTextSize(11);
        eyebrow.setTypeface(null, Typeface.BOLD);
        eyebrow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams eyebrowLp = new LinearLayout.LayoutParams(-1, -2);
        eyebrowLp.topMargin = dp(12);
        card.addView(eyebrow, eyebrowLp);

        TextView title = new TextView(this);
        title.setText("Time for a fresh start");
        title.setTextColor(Color.WHITE);
        title.setTextSize(25);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(8), 0, dp(5));
        card.addView(title, new LinearLayout.LayoutParams(-1, -2));

        TextView detail = new TextView(this);
        detail.setText("There is no spendable break time on this phone right now. Take a breath, then earn more in a Productive app.");
        detail.setTextColor(Color.rgb(190, 205, 220));
        detail.setTextSize(15);
        detail.setGravity(Gravity.CENTER);
        detail.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(-1, -2);
        detailLp.topMargin = dp(3);
        detailLp.bottomMargin = dp(17);
        card.addView(detail, detailLp);

        LinearLayout quotePanel = new LinearLayout(this);
        quotePanel.setOrientation(LinearLayout.VERTICAL);
        quotePanel.setGravity(Gravity.CENTER);
        quotePanel.setPadding(dp(18), dp(20), dp(18), dp(20));
        GradientDrawable quoteBackground = new GradientDrawable();
        quoteBackground.setColor(Color.rgb(13, 25, 41));
        quoteBackground.setCornerRadius(dp(20));
        quoteBackground.setStroke(dp(1), Color.rgb(51, 82, 94));
        quotePanel.setBackground(quoteBackground);

        int quoteIndex = java.util.concurrent.ThreadLocalRandom.current().nextInt(ZERO_TIME_QUOTES.length);
        TextView quote = new TextView(this);
        quote.setText("“" + ZERO_TIME_QUOTES[quoteIndex] + "”");
        quote.setTextColor(Color.rgb(245, 248, 255));
        quote.setTextSize(20);
        quote.setTypeface(Typeface.create("sans-serif-medium", Typeface.ITALIC));
        quote.setGravity(Gravity.CENTER);
        quote.setLineSpacing(dp(4), 1f);
        quotePanel.addView(quote, new LinearLayout.LayoutParams(-1, -2));
        TextView quoteCredit = new TextView(this);
        quoteCredit.setText("— A little encouragement from EarnTime");
        quoteCredit.setTextColor(Color.rgb(130, 207, 187));
        quoteCredit.setTextSize(11);
        quoteCredit.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams creditLp = new LinearLayout.LayoutParams(-1, -2);
        creditLp.topMargin = dp(13);
        quotePanel.addView(quoteCredit, creditLp);
        card.addView(quotePanel, new LinearLayout.LayoutParams(-1, -2));

        Button openEarnTime = createButton("Open EarnTime");
        LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(-1, dp(50));
        openLp.topMargin = dp(19);
        card.addView(openEarnTime, openLp);
        openEarnTime.setOnClickListener(v -> openEarnTimeFromBlocker());

        if (halfBreak) {
            Button study = createButton("Switch to Study Mode");
            study.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(126, 174, 255)));
            LinearLayout.LayoutParams studyLp = new LinearLayout.LayoutParams(-1, dp(50));
            studyLp.topMargin = dp(8);
            card.addView(study, studyLp);
            study.setOnClickListener(v -> switchHalfAppToStudy());
        }

        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int cardWidth = Math.min(dp(480), Math.max(dp(240), screenWidth - dp(44)));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.addView(card, new ScrollView.LayoutParams(-1, -2));
        scrim.addView(scroll, new FrameLayout.LayoutParams(cardWidth, -1, Gravity.CENTER));
        blocker = scrim;
        overlayKind = OVERLAY_TIME;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        try { windowManager.addView(blocker, params); }
        catch (Exception e) { blocker = null; overlayKind = OVERLAY_NONE; }
    }

    private void openEarnTimeFromBlocker() {
        removeBlocker();
        halfModesThisVisit.clear();
        transientReturnPackage = "";
        foreground = "";
        store.clearActive(SystemClock.elapsedRealtime());
        try {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
        } catch (Exception ignored) { }
    }

    private void switchHalfAppToStudy() {
        removeBlocker();
        halfModesThisVisit.put(foreground, EarnTimeStore.MODE_STUDY);
        store.setActivePackage(foreground, SystemClock.elapsedRealtime());
        store.setActiveMode(EarnTimeStore.MODE_STUDY, SystemClock.elapsedRealtime());
        updateBlocker();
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
