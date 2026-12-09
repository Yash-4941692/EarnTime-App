package com.earntime.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.Manifest;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.auth.api.signin.GoogleSignInClient;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.common.api.ApiException;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Native EarnTime dashboard with Home, Apps, Insights, Groups, and Settings pages. */
public final class MainActivity extends Activity {
    private static final String TAB_HOME = "home";
    private static final String TAB_APPS = "apps";
    private static final String TAB_INSIGHTS = "insights";
    private static final String TAB_GROUPS = "groups";
    private static final String TAB_SETTINGS = "settings";
    private static final int REQUEST_GOOGLE_SIGN_IN = 503;
    private static final int REQUEST_STUDY_NOTIFICATIONS = 504;
    private static final String SUPABASE_SCHEMA_URL =
            "https://raw.githubusercontent.com/Yash-4941692/EarnTime-App/arena/d7e325e1-earntime-app/supabase/schema.sql";
    private static final String INVITE_PAGE_BASE_URL =
            "https://yash-4941692.github.io/EarnTime-App/join/";

    private final int bg = Color.rgb(9, 14, 25);
    private final int surface = Color.rgb(19, 28, 45);
    private final int surfaceLight = Color.rgb(27, 39, 59);
    private final int muted = Color.rgb(155, 170, 195);
    private final int white = Color.rgb(245, 248, 255);
    private final int mint = Color.rgb(114, 232, 190);
    private final int blue = Color.rgb(126, 174, 255);
    private final int gold = Color.rgb(255, 201, 115);

    private EarnTimeStore store;
    private SupabaseRepository cloud;
    private GoogleSignInClient googleSignInClient;
    private ExecutorService cloudExecutor;
    private JSONArray joinedGroups = new JSONArray();
    private JSONArray discoverGroups = new JSONArray();
    private boolean groupLoading;
    private boolean updateCheckInFlight;
    private boolean accountSyncInFlight;
    private boolean accountSyncRetryRequested;
    private boolean schemaSetupRequired;
    private boolean autoUpdateCheckStarted;
    private boolean inviteJoinInFlight;
    private boolean groupAppsSyncInFlight;
    private boolean groupAppsSyncRetryRequested;
    private boolean studyInviteCheckInFlight;
    private boolean studyInviteDialogVisible;
    private boolean accessibilityRecoveryDialogVisible;
    private boolean accessibilityRecoveryPromptShown;
    private long lastStudyInviteCheckAt;
    private JSONArray queuedStudyInvites = new JSONArray();
    private int nextStudyInviteIndex;
    private String pendingInviteCode = "";
    private String accountSyncStatus = "Sign in to share your wallet and combine focus activity across devices.";
    private long lastCloudSyncAt;
    private String currentTab = TAB_HOME;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private TextView balanceValue;
    private TextView walletAvailabilityValue;
    private TextView todayValue;
    private TextView streakValue;
    private TextView xpValue;
    private TextView categoryBalanceValue;
    private TextView trackingTimeValue;
    private TextView nextMilestoneValue;
    private ProgressRing balanceRing;
    private boolean milestoneDialogVisible;
    private ProgressLine dailyProgress;
    private TextView dailyProgressText;
    private int draftStudyMinutes;
    private int draftBreakMinutes;
    private TextView draftStudyValue;
    private TextView draftBreakValue;
    private TextView ratioPreview;
    private Button saveRatioButton;

    private final Runnable uiTicker = new Runnable() {
        @Override public void run() {
            updateLiveValues();
            if (cloud != null && cloud.isSignedIn()) checkStudyInvites();
            int milestone = store == null ? 0 : store.claimNextTrackingMilestone();
            if (milestone > 0) {
                syncSharedAccount(true);
                if (!milestoneDialogVisible) showMilestoneCelebration(milestone);
            }
            uiHandler.postDelayed(this, 1000L);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) currentTab = state.getString("current_tab", TAB_HOME);
        store = EarnTimeStore.getInstance(this);
        cloud = new SupabaseRepository(this);
        cloudExecutor = Executors.newFixedThreadPool(4);
        StudyInviteNotifications.createNotificationChannel(this);
        GoogleSignInOptions.Builder signInBuilder = new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestEmail();
        if (!BuildConfig.GOOGLE_WEB_CLIENT_ID.isEmpty()) signInBuilder.requestIdToken(BuildConfig.GOOGLE_WEB_CLIENT_ID);
        GoogleSignInOptions signInOptions = signInBuilder.build();
        googleSignInClient = GoogleSignIn.getClient(this, signInOptions);
        render();
        handleInviteIntent(getIntent());
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        outState.putString("current_tab", currentTab);
        super.onSaveInstanceState(outState);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleInviteIntent(intent);
        if (intent != null && "com.earntime.app.RESTORE_ACCESSIBILITY".equals(intent.getAction())) {
            accessibilityRecoveryPromptShown = false;
            maybeShowAccessibilityRecoveryPrompt();
        }
        if (intent != null && intent.hasExtra("study_invite_id")) {
            lastStudyInviteCheckAt = 0L;
            intent.removeExtra("study_invite_id");
            setIntent(intent);
            if (cloud != null && cloud.isSignedIn()) checkStudyInvites();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        StudyInviteNotifications.setMainActivityVisible(true);
        if (store != null) {
            render();
            maybeShowAccessibilityRecoveryPrompt();
        }
        StudyInviteNotifications.syncBackgroundWork(this, cloud, store != null && store.trackingEnabled());
        if (cloud != null && cloud.isSignedIn()) {
            syncSharedAccount(false);
            Intent activeIntent = getIntent();
            if (activeIntent != null && activeIntent.hasExtra("study_invite_id")) {
                lastStudyInviteCheckAt = 0L;
                activeIntent.removeExtra("study_invite_id");
                setIntent(activeIntent);
                checkStudyInvites();
            }
        }
        if (!resumePendingUpdateInstall() && !autoUpdateCheckStarted) {
            autoUpdateCheckStarted = true;
            checkForAppUpdate(false);
        }
        if (TAB_GROUPS.equals(currentTab)) uiHandler.postDelayed(this::maybePromptForStudyNotifications, 450L);
        uiHandler.removeCallbacks(uiTicker);
        uiHandler.post(uiTicker);
    }

    @Override protected void onPause() {
        StudyInviteNotifications.setMainActivityVisible(false);
        uiHandler.removeCallbacks(uiTicker);
        super.onPause();
    }

    @Override protected void onDestroy() {
        StudyInviteNotifications.setMainActivityVisible(false);
        if (cloudExecutor != null) cloudExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_GOOGLE_SIGN_IN || data == null) return;
        try {
            GoogleSignInAccount account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException.class);
            if (account == null || account.getIdToken() == null) {
                showCloudError("Google did not return an ID token. Check the configured Web OAuth client ID.");
                return;
            }
            setGroupLoading(true);
            AtomicBoolean completed = new AtomicBoolean(false);
            AtomicReference<Future<?>> pendingSignIn = new AtomicReference<>();
            Runnable signInDeadline = () -> {
                if (!completed.compareAndSet(false, true)) return;
                Future<?> pending = pendingSignIn.get();
                if (pending != null) pending.cancel(true);
                groupLoading = false;
                render();
                showCloudError("Supabase sign-in timed out after 10 seconds. Check your connection and try again.");
            };
            uiHandler.postDelayed(signInDeadline, 10_000L);
            Future<?> signInRequest = cloudExecutor.submit(() -> {
                try {
                    cloud.signInWithGoogleIdToken(account.getIdToken(), account.getDisplayName(), account.getEmail());
                    if (!completed.compareAndSet(false, true)) return;
                    uiHandler.removeCallbacks(signInDeadline);
                    runOnUiThread(() -> {
                        groupLoading = false;
                        render();
                        Toast.makeText(this, "Signed in with Google", Toast.LENGTH_SHORT).show();
                        StudyInviteNotifications.syncBackgroundWork(this, cloud, store.trackingEnabled());
                        uiHandler.postDelayed(this::maybePromptForStudyNotifications, 450L);
                        // Reconcile account data; a link recipient is joined as soon as sign-in completes.
                        syncSharedAccount(true);
                        if (!pendingInviteCode.isEmpty()) acceptPendingGroupInvite();
                        else refreshGroups();
                    });
                } catch (Exception error) {
                    if (!completed.compareAndSet(false, true)) return;
                    uiHandler.removeCallbacks(signInDeadline);
                    runOnUiThread(() -> { groupLoading = false; showCloudError(error.getMessage()); render(); });
                }
            });
            pendingSignIn.set(signInRequest);
        } catch (ApiException error) {
            showCloudError("Google sign-in did not complete (" + error.getStatusCode() + ").");
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_STUDY_NOTIFICATIONS) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            StudyInviteNotifications.syncBackgroundWork(this, cloud, store != null && store.trackingEnabled());
            Toast.makeText(this, "Alerts are on. EarnTime checks for study nudges in the background; Android may delay delivery.", Toast.LENGTH_LONG).show();
        } else {
            StudyInviteNotifications.syncBackgroundWork(this, cloud, store != null && store.trackingEnabled());
            Toast.makeText(this, "In-app study invitations still work. Enable alerts later in Android settings.", Toast.LENGTH_LONG).show();
        }
        if (TAB_GROUPS.equals(currentTab)) render();
    }

    @Override public void onBackPressed() {
        if (!TAB_HOME.equals(currentTab)) {
            currentTab = TAB_HOME;
            render();
        } else {
            super.onBackPressed();
        }
    }

    private void render() {
        balanceValue = null; walletAvailabilityValue = null; todayValue = null; streakValue = null; xpValue = null;
        categoryBalanceValue = null; trackingTimeValue = null; nextMilestoneValue = null;
        balanceRing = null; dailyProgress = null; dailyProgressText = null;
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(0);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);

        FrameLayout headerHost = new FrameLayout(this);
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(22), dp(15), dp(22), dp(12));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        logo.setPadding(dp(5), dp(5), dp(5), dp(5));
        logo.setBackground(surfaceDrawable(surfaceLight, 14));
        logo.setContentDescription("EarnTime app logo");
        header.addView(logo, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(dp(11), 0, 0, 0);
        titleBox.addView(text("EARN\u2009TIME", 19, white, true));
        titleBox.addView(text(tabSubtitle(), 11, muted, false));
        header.addView(titleBox, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView statusDot = text(isAccessibilityEnabled() ? "●" : "○", 14,
                isAccessibilityEnabled() ? mint : gold, true);
        statusDot.setGravity(Gravity.CENTER);
        statusDot.setContentDescription(isAccessibilityEnabled() ? "Protection enabled" : "Protection needs setup");
        header.addView(statusDot, new LinearLayout.LayoutParams(dp(32), dp(32)));
        FrameLayout.LayoutParams headerLp = new FrameLayout.LayoutParams(contentColumnWidthPx(), -2,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        headerHost.addView(header, headerLp);
        root.addView(headerHost, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(true);
        FrameLayout pageHost = new FrameLayout(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(7), dp(20), dp(22));
        FrameLayout.LayoutParams pageLp = new FrameLayout.LayoutParams(contentColumnWidthPx(), -2,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        pageHost.addView(page, pageLp);
        scroll.addView(pageHost, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        if (TAB_HOME.equals(currentTab)) renderHome(page);
        else if (TAB_APPS.equals(currentTab)) renderApps(page);
        else if (TAB_INSIGHTS.equals(currentTab)) renderInsights(page);
        else if (TAB_GROUPS.equals(currentTab)) renderGroups(page);
        else renderSettings(page);

        FrameLayout navigationHost = new FrameLayout(this);
        FrameLayout.LayoutParams navigationLp = new FrameLayout.LayoutParams(contentColumnWidthPx(), -2,
                Gravity.CENTER_HORIZONTAL);
        navigationHost.addView(buildBottomNavigation(), navigationLp);
        root.addView(navigationHost, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
    }

    private String walletAvailabilityText() {
        if (!store.sharedWalletActive()) return "available to spend";
        return EarnTimeStore.formatDuration(store.deviceReservedMs()) + " reserved on this device · offline spending cap";
    }

    private String tabSubtitle() {
        if (TAB_APPS.equals(currentTab)) return "Your app rules";
        if (TAB_INSIGHTS.equals(currentTab)) return "Your progress";
        if (TAB_GROUPS.equals(currentTab)) return "Focus together";
        if (TAB_SETTINGS.equals(currentTab)) return "Make EarnTime yours";
        return "FOCUS THAT FEELS GOOD";
    }

    private void renderHome(LinearLayout page) {
        page.addView(text("YOUR FOCUS BALANCE", 11, mint, true));
        TextView headline = text("Earn your\nnext break.", 31, white, true);
        headline.setLineSpacing(0, 0.98f);
        LinearLayout.LayoutParams headlineLp = wrap(); headlineLp.topMargin = dp(6); headlineLp.bottomMargin = dp(17);
        page.addView(headline, headlineLp);

        LinearLayout hero = gradientPanel(new int[]{Color.rgb(24, 54, 65), Color.rgb(23, 35, 60)}, 27);
        hero.setPadding(dp(20), dp(19), dp(17), dp(19));
        hero.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout left = new LinearLayout(this); left.setOrientation(LinearLayout.VERTICAL);
        left.addView(text(store.sharedWalletActive() ? "SHARED BREAK-TIME WALLET" : "BREAK-TIME WALLET",
                10, Color.rgb(185, 219, 219), true));
        balanceValue = text(EarnTimeStore.formatDuration(store.displayBalanceMs()), 35, white, true);
        LinearLayout.LayoutParams timeLp = wrap(); timeLp.topMargin = dp(7); left.addView(balanceValue, timeLp);
        walletAvailabilityValue = text(walletAvailabilityText(), 12, Color.rgb(190, 207, 220), false);
        walletAvailabilityValue.setMaxLines(2);
        left.addView(walletAvailabilityValue);
        TextView ratioLine = text(store.ratioStudyMinutes() + "m study  →  " + store.ratioBreakMinutes() + "m break", 13, mint, true);
        LinearLayout.LayoutParams ratioLp = wrap(); ratioLp.topMargin = dp(15); left.addView(ratioLine, ratioLp);
        hero.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));
        balanceRing = new ProgressRing(this, mint);
        balanceRing.setValue(store.displayBalanceMs());
        LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(dp(94), dp(94));
        ringLp.leftMargin = dp(8); hero.addView(balanceRing, ringLp);
        LinearLayout.LayoutParams heroLp = match(); heroLp.bottomMargin = dp(16); page.addView(hero, heroLp);

        LinearLayout tracking = panel();
        tracking.setOrientation(LinearLayout.HORIZONTAL);
        tracking.setGravity(Gravity.CENTER_VERTICAL);
        tracking.addView(text("EARN TIME TRACKING", 10, muted, true));
        View trackingSpacer = new View(this);
        tracking.addView(trackingSpacer, new LinearLayout.LayoutParams(0, 1, 1f));
        boolean monitoringPermission = isAccessibilityEnabled();
        String trackingLabel = store.trackingEnabled()
                ? (monitoringPermission ? "ON  ·  Tap to pause" : "WAITING FOR ACCESS  ·  Not counting")
                : (monitoringPermission ? "OFF  ·  Tap to start" : "ACCESS NEEDED  ·  Enable first");
        int trackingColor = store.trackingEnabled() && monitoringPermission ? Color.rgb(35, 75, 74)
                : (monitoringPermission ? surfaceLight : Color.rgb(74, 61, 38));
        Button trackingToggle = pillButton(trackingLabel, trackingColor);
        tracking.addView(trackingToggle);
        trackingToggle.setOnClickListener(v -> {
            boolean turnOn = !store.trackingEnabled();
            if (turnOn && !isAccessibilityEnabled()) {
                showAccessDisclosure();
                return;
            }
            if (!store.setTrackingEnabled(turnOn, SystemClock.elapsedRealtime())) {
                showAccessDisclosure();
                return;
            }
            Toast.makeText(this, turnOn ? "EarnTime is on. Your enabled time is counting." : "EarnTime paused. No tracking or blocking while off.", Toast.LENGTH_LONG).show();
            StudyInviteNotifications.syncBackgroundWork(this, cloud, store.trackingEnabled());
            syncSharedAccount(true);
            render();
        });
        LinearLayout.LayoutParams trackingLp = match(); trackingLp.bottomMargin = dp(12); page.addView(tracking, trackingLp);
        LinearLayout hoursCard = panel();
        hoursCard.setOrientation(LinearLayout.VERTICAL);
        LinearLayout hourRow = new LinearLayout(this); hourRow.setGravity(Gravity.CENTER_VERTICAL);
        hourRow.addView(text("TOTAL TIME ON", 10, muted, true));
        View hourSpacer = new View(this); hourRow.addView(hourSpacer, new LinearLayout.LayoutParams(0, 1, 1f));
        trackingTimeValue = text(EarnTimeStore.formatDuration(store.displayTrackingTimeMs()), 17, mint, true);
        hourRow.addView(trackingTimeValue); hoursCard.addView(hourRow);
        nextMilestoneValue = text("Next celebration: " + store.nextTrackingMilestoneHours() + " hours  ·  earn bonus time + XP", 12, white, true);
        LinearLayout.LayoutParams milestoneLp = wrap(); milestoneLp.topMargin = dp(8); hoursCard.addView(nextMilestoneValue, milestoneLp);
        LinearLayout.LayoutParams hoursLp = match(); hoursLp.bottomMargin = dp(16); page.addView(hoursCard, hoursLp);

        TextView section = text("TODAY, IN MOTION", 11, muted, true);
        LinearLayout.LayoutParams sectionLp = wrap(); sectionLp.bottomMargin = dp(9); page.addView(section, sectionLp);
        LinearLayout statRow = new LinearLayout(this);
        statRow.setOrientation(LinearLayout.HORIZONTAL);
        todayValue = statValue(EarnTimeStore.formatDuration(store.todayStudyMs()));
        streakValue = statValue(store.streak() + " days");
        xpValue = statValue("Lv " + (1 + store.xp() / 60));
        statRow.addView(statCard("STUDY", todayValue, "◷", blue),
                new LinearLayout.LayoutParams(0, dp(98), 1f));
        LinearLayout.LayoutParams gapLp = new LinearLayout.LayoutParams(dp(9), 1);
        statRow.addView(new View(this), gapLp);
        statRow.addView(statCard("STREAK", streakValue, "✦", gold),
                new LinearLayout.LayoutParams(0, dp(98), 1f));
        statRow.addView(new View(this), gapLp);
        statRow.addView(statCard("LEVEL", xpValue, "⬆", mint),
                new LinearLayout.LayoutParams(0, dp(98), 1f));
        LinearLayout.LayoutParams statsLp = match(); statsLp.bottomMargin = dp(16); page.addView(statRow, statsLp);

        LinearLayout goal = panel();
        goal.addView(text("DAILY STUDY GOAL", 11, muted, true));
        dailyProgressText = text(goalText(), 14, white, true);
        LinearLayout.LayoutParams goalTextLp = wrap(); goalTextLp.topMargin = dp(8); goal.addView(dailyProgressText, goalTextLp);
        dailyProgress = new ProgressLine(this, mint);
        LinearLayout.LayoutParams progressLp = matchHeight(dp(8)); progressLp.topMargin = dp(11); goal.addView(dailyProgress, progressLp);
        dailyProgress.setFraction(Math.min(1f, store.todayStudyMs() / (60f * 60_000f)));
        LinearLayout.LayoutParams goalLp = match(); goalLp.bottomMargin = dp(16); page.addView(goal, goalLp);

        TextView quickTitle = text("QUICK ACCESS", 11, muted, true);
        LinearLayout.LayoutParams quickTitleLp = wrap(); quickTitleLp.bottomMargin = dp(8); page.addView(quickTitle, quickTitleLp);
        LinearLayout quick = new LinearLayout(this);
        quick.addView(quickButton("App rules", "▦", () -> goTo(TAB_APPS)), new LinearLayout.LayoutParams(0, dp(54), 1f));
        LinearLayout.LayoutParams quickGap = new LinearLayout.LayoutParams(dp(10), 1);
        quick.addView(new View(this), quickGap);
        quick.addView(quickButton("Earn ratio", "↗", () -> goTo(TAB_SETTINGS)), new LinearLayout.LayoutParams(0, dp(54), 1f));
        page.addView(quick);

        LinearLayout access = panel();
        LinearLayout.LayoutParams accessLp = match(); accessLp.topMargin = dp(16); page.addView(access, accessLp);
        boolean enabled = isAccessibilityEnabled();
        boolean accessWasLost = !enabled && store.trackingEnabled();
        access.addView(text(enabled ? "PROTECTION IS ON" : accessWasLost ? "TRACKING PAUSED · ACCESS NEEDED" : "ONE LAST SETUP STEP",
                11, enabled ? mint : gold, true));
        TextView accessCopy = text(enabled
                ? "EarnTime monitors the foreground app and blocks restricted apps when your balance runs out."
                : accessWasLost
                    ? "Android Accessibility access is off, so EarnTime is not counting or blocking. Restore the app-time monitor in Accessibility settings."
                    : "Allow EarnTime's app-time monitor to count foreground use and show focus overlays.", 13, muted, false);
        LinearLayout.LayoutParams copyLp = wrap(); copyLp.topMargin = dp(7); access.addView(accessCopy, copyLp);
        Button accessAction = pillButton(enabled ? "Review access" : accessWasLost ? "Restore access" : "Enable access",
                enabled ? surfaceLight : mint);
        LinearLayout.LayoutParams accessButtonLp = wrap(); accessButtonLp.topMargin = dp(11); access.addView(accessAction, accessButtonLp);
        accessAction.setOnClickListener(v -> showAccessDisclosure());
    }

    private String goalText() {
        return EarnTimeStore.formatDuration(store.todayStudyMs()) + "  /  60m " +
                (store.todayStudyMs() >= 60 * 60_000L ? "· goal reached" : "· daily target");
    }

    private LinearLayout statCard(String label, TextView valueView, String icon, int tint) {
        LinearLayout card = panel();
        card.setPadding(dp(11), dp(12), dp(8), dp(10));
        LinearLayout top = new LinearLayout(this); top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text(icon, 16, tint, true));
        TextView labelView = text(label, 9, muted, true); labelView.setPadding(dp(5), 0, 0, 0);
        top.addView(labelView); card.addView(top);
        valueView.setTextSize(14); valueView.setTextColor(white); valueView.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams valueLp = wrap(); valueLp.topMargin = dp(7); card.addView(valueView, valueLp);
        return card;
    }

    private TextView statValue(String value) {
        TextView view = text(value, 13, white, true); view.setGravity(Gravity.CENTER_VERTICAL); return view;
    }

    private void renderApps(LinearLayout page) {
        page.addView(text("YOUR APPS", 11, mint, true));
        TextView title = text("Shape your\ndigital space.", 29, white, true);
        LinearLayout.LayoutParams titleLp = wrap(); titleLp.topMargin = dp(5); page.addView(title, titleLp);
        TextView help = text("Choose how each app earns, spends, or stays outside your plan.", 14, muted, false);
        LinearLayout.LayoutParams helpLp = wrap(); helpLp.topMargin = dp(6); helpLp.bottomMargin = dp(15); page.addView(help, helpLp);

        LinearLayout balanceCard = panel(); balanceCard.setOrientation(LinearLayout.HORIZONTAL);
        balanceCard.setGravity(Gravity.CENTER_VERTICAL);
        categoryBalanceValue = text((store.sharedWalletActive() ? "RESERVED HERE  ·  " : "WALLET  ·  ")
                + EarnTimeStore.formatDuration(store.balance()), 12, mint, true);
        balanceCard.addView(categoryBalanceValue, new LinearLayout.LayoutParams(0, -2, 1f));
        balanceCard.addView(text("loosening a rule costs 10m", 10, muted, false));
        LinearLayout.LayoutParams walletLp = match(); walletLp.bottomMargin = dp(12); page.addView(balanceCard, walletLp);

        if (!store.setupComplete()) {
            LinearLayout setup = gradientPanel(new int[]{Color.rgb(48, 44, 57), Color.rgb(29, 37, 56)}, 21);
            setup.setOrientation(LinearLayout.VERTICAL);
            setup.addView(text("FIRST CONFIGURATION", 10, gold, true));
            TextView setupCopy = text("Set your baseline app rules now. Tightening is always free; later loosening costs 10 minutes.", 13, white, false);
            LinearLayout.LayoutParams setupCopyLp = wrap(); setupCopyLp.topMargin = dp(6); setup.addView(setupCopy, setupCopyLp);
            Button finish = pillButton("Finish setup", gold);
            LinearLayout.LayoutParams finishLp = wrap(); finishLp.topMargin = dp(10); setup.addView(finish, finishLp);
            finish.setOnClickListener(v -> {
                store.finishSetup();
                Toast.makeText(this, "Setup complete. Rule loosening now costs 10 minutes.", Toast.LENGTH_LONG).show();
                syncSharedAccount(true);
                render();
            });
            LinearLayout.LayoutParams setupLp = match(); setupLp.bottomMargin = dp(13); page.addView(setup, setupLp);
        }

        EditText search = new EditText(this);
        search.setSingleLine(true); search.setTextColor(white); search.setHintTextColor(muted);
        search.setHint("Search installed apps"); search.setTextSize(14);
        search.setPadding(dp(15), dp(7), dp(15), dp(7));
        search.setBackground(surfaceDrawable(surfaceLight, 16));
        LinearLayout.LayoutParams searchLp = matchHeight(dp(50)); searchLp.bottomMargin = dp(12); page.addView(search, searchLp);

        LinearLayout rows = new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL); page.addView(rows);
        for (ApplicationInfo info : getLaunchableApps()) {
            String packageName = info.packageName;
            String appName = String.valueOf(getPackageManager().getApplicationLabel(info));
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(9), dp(10), dp(9));
            row.setBackground(surfaceDrawable(surface, 19));
            row.setTag((appName + " " + packageName).toLowerCase(java.util.Locale.ROOT));
            LinearLayout.LayoutParams rowLp = matchHeight(dp(68)); rowLp.bottomMargin = dp(8); rows.addView(row, rowLp);

            ImageView icon = new ImageView(this);
            icon.setImageDrawable(getPackageManager().getApplicationIcon(info));
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(43), dp(43));
            iconLp.rightMargin = dp(11); row.addView(icon, iconLp);

            LinearLayout nameBox = new LinearLayout(this); nameBox.setOrientation(LinearLayout.VERTICAL);
            TextView name = text(appName, 14, white, true);
            name.setMaxLines(1); name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            TextView packageLine = text(packageName, 9, muted, false);
            packageLine.setMaxLines(1); packageLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
            nameBox.addView(name); nameBox.addView(packageLine);
            row.addView(nameBox, new LinearLayout.LayoutParams(0, -2, 1f));

            Button category = pillButton(categoryLabel(store.category(packageName)), categoryTint(store.category(packageName)));
            category.setTextSize(9); category.setMinWidth(dp(98)); category.setMaxLines(2);
            category.setPadding(dp(7), 0, dp(7), 0);
            category.setOnClickListener(v -> {
                String old = store.category(packageName);
                String next = nextCategory(old);
                if (!store.changeCategory(packageName, next)) {
                    Toast.makeText(this, "You need 10 available minutes to loosen this rule.", Toast.LENGTH_LONG).show();
                    return;
                }
                category.setText(categoryLabel(next));
                category.setBackground(surfaceDrawable(categoryTint(next), 14));
                if (categoryBalanceValue != null) categoryBalanceValue.setText((store.sharedWalletActive() ? "RESERVED HERE  ·  " : "WALLET  ·  ")
                        + EarnTimeStore.formatDuration(store.balance()));
                if (store.setupComplete() && permissiveness(next) > permissiveness(old)) {
                    Toast.makeText(this, "Rule loosened · 10 minutes spent", Toast.LENGTH_SHORT).show();
                }
                syncSharedAccount(true);
                syncSharedAppsToGroups();
            });
            row.addView(category);
        }
        TextView empty = text("No matching apps", 14, muted, false);
        empty.setGravity(Gravity.CENTER); rows.addView(empty);
        empty.setVisibility(rows.getChildCount() == 1 ? View.VISIBLE : View.GONE);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                String query = s.toString().trim().toLowerCase(java.util.Locale.ROOT);
                boolean found = false;
                for (int i = 0; i < rows.getChildCount() - 1; i++) {
                    View child = rows.getChildAt(i);
                    Object tag = child.getTag();
                    boolean matches = tag != null && (query.isEmpty() || tag.toString().contains(query));
                    child.setVisibility(matches ? View.VISIBLE : View.GONE);
                    found |= matches;
                }
                empty.setVisibility(found ? View.GONE : View.VISIBLE);
            }
            @Override public void afterTextChanged(Editable s) { }
        });
    }

    private void renderInsights(LinearLayout page) {
        page.addView(text("YOUR PROGRESS", 11, mint, true));
        TextView title = text("Small steps.\nReal momentum.", 29, white, true);
        LinearLayout.LayoutParams titleLp = wrap(); titleLp.topMargin = dp(5); page.addView(title, titleLp);
        TextView subtitle = text("A clear picture of the focus you’ve put in.", 14, muted, false);
        LinearLayout.LayoutParams subtitleLp = wrap(); subtitleLp.topMargin = dp(6); subtitleLp.bottomMargin = dp(16); page.addView(subtitle, subtitleLp);

        LinearLayout today = gradientPanel(new int[]{Color.rgb(26, 47, 64), Color.rgb(26, 31, 53)}, 25);
        today.setOrientation(LinearLayout.VERTICAL);
        today.addView(text("TODAY'S STUDY", 10, muted, true));
        LinearLayout bigToday = new LinearLayout(this); bigToday.setGravity(Gravity.CENTER_VERTICAL);
        todayValue = text(EarnTimeStore.formatDuration(store.todayStudyMs()), 35, white, true);
        bigToday.addView(todayValue, new LinearLayout.LayoutParams(0, -2, 1f));
        TimeRing studyRing = new TimeRing(this, blue);
        studyRing.setValue(store.todayStudyMs(), 60L * 60_000L, "GOAL");
        bigToday.addView(studyRing, new LinearLayout.LayoutParams(dp(74), dp(74)));
        LinearLayout.LayoutParams bigLp = wrap(); bigLp.topMargin = dp(8); today.addView(bigToday, bigLp);
        TextView target = text("Daily focus target  ·  60 minutes", 12, muted, false);
        LinearLayout.LayoutParams targetLp = wrap(); targetLp.topMargin = dp(6); today.addView(target, targetLp);
        LinearLayout.LayoutParams todayLp = match(); todayLp.bottomMargin = dp(13); page.addView(today, todayLp);

        LinearLayout metrics = new LinearLayout(this); metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.addView(metricCard("STREAK", store.streak() + " days", "Days practiced in a row", gold), new LinearLayout.LayoutParams(0, dp(132), 1f));
        metrics.addView(new View(this), new LinearLayout.LayoutParams(dp(10), 1));
        metrics.addView(metricCard("TOTAL XP", store.xp() + " points", "Level " + (1 + store.xp() / 60), mint), new LinearLayout.LayoutParams(0, dp(132), 1f));
        LinearLayout.LayoutParams metricsLp = match(); metricsLp.bottomMargin = dp(13); page.addView(metrics, metricsLp);

        LinearLayout level = panel();
        level.addView(text("NEXT LEVEL", 10, muted, true));
        int xpWithinLevel = (int) (store.xp() % 60);
        TextView nextLevel = text((60 - xpWithinLevel) + " XP to Level " + (2 + store.xp() / 60), 16, white, true);
        LinearLayout.LayoutParams nextLp = wrap(); nextLp.topMargin = dp(7); level.addView(nextLevel, nextLp);
        ProgressLine levelProgress = new ProgressLine(this, mint);
        LinearLayout.LayoutParams levelLp = matchHeight(dp(8)); levelLp.topMargin = dp(12); level.addView(levelProgress, levelLp);
        levelProgress.setFraction(xpWithinLevel / 60f);
        xpValue = nextLevel;
        page.addView(level);

        LinearLayout note = panel();
        LinearLayout.LayoutParams noteLp = match(); noteLp.topMargin = dp(13); page.addView(note, noteLp);
        note.addView(text("YOUR EARNING RATE", 10, muted, true));
        TextView currentRate = text(store.ratioStudyMinutes() + " minutes of study  →  " + store.ratioBreakMinutes() + " minutes of screen time", 15, white, true);
        LinearLayout.LayoutParams rateLp = wrap(); rateLp.topMargin = dp(8); note.addView(currentRate, rateLp);
        Button adjust = pillButton("Adjust ratio", surfaceLight);
        LinearLayout.LayoutParams adjustLp = wrap(); adjustLp.topMargin = dp(10); note.addView(adjust, adjustLp);
        adjust.setOnClickListener(v -> goTo(TAB_SETTINGS));
    }

    private LinearLayout metricCard(String title, String value, String foot, int tint) {
        LinearLayout card = panel();
        card.addView(text(title, 10, tint, true));
        TextView main = text(value, 20, white, true);
        LinearLayout.LayoutParams mainLp = wrap(); mainLp.topMargin = dp(13); card.addView(main, mainLp);
        TextView bottom = text(foot, 11, muted, false);
        LinearLayout.LayoutParams footLp = wrap(); footLp.topMargin = dp(5); card.addView(bottom, footLp);
        return card;
    }

    private void renderGroupAppSharing(LinearLayout account) {
        TextView heading = text("FOCUS APP SHARING", 9, muted, true);
        LinearLayout.LayoutParams headingLp = wrap(); headingLp.topMargin = dp(12); account.addView(heading, headingLp);
        if (!store.canSyncWithAccount(cloud.userId())) {
            TextView warning = text("This device's app rules belong to a different Google account and will not be shared.", 11, gold, false);
            LinearLayout.LayoutParams warningLp = wrap(); warningLp.topMargin = dp(5); account.addView(warning, warningLp);
            return;
        }
        boolean enabled = store.sharesGroupApps(cloud.userId());
        TextView description = text("When enabled, group members can see names you marked Productive or Half-unproductive. No Unproductive apps or per-app time is shared.", 11, muted, false);
        LinearLayout.LayoutParams descriptionLp = wrap(); descriptionLp.topMargin = dp(5); account.addView(description, descriptionLp);
        Button share = pillButton(enabled ? "Stop sharing app categories" : "Share my app categories", surfaceLight);
        LinearLayout.LayoutParams shareLp = wrap(); shareLp.topMargin = dp(7); account.addView(share, shareLp);
        share.setOnClickListener(v -> confirmGroupAppSharing(!enabled));
    }

    private void confirmGroupAppSharing(boolean enable) {
        String title = enable ? "Share your focus app categories?" : "Stop sharing app categories?";
        String message = enable
                ? "Members of your EarnTime groups will see app names you marked Productive or Half-unproductive. Unproductive apps and app usage durations are not shared."
                : "EarnTime will remove your shared app categories from your groups. Your private account backup and local rules are unchanged.";
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setPositiveButton(enable ? "Share apps" : "Stop sharing", (dialog, which) -> {
                    store.setSharesGroupApps(cloud.userId(), enable);
                    render();
                    syncSharedAppsToGroups();
                }).setNegativeButton("Cancel", null).show();
    }

    private void renderGroups(LinearLayout page) {
        page.addView(text("COMMUNITY", 11, mint, true));
        TextView title = text("A little focus\ngoes a long way.", 29, white, true);
        LinearLayout.LayoutParams titleLp = wrap(); titleLp.topMargin = dp(5); page.addView(title, titleLp);
        TextView intro = text("Create a crew, share opted-in app names, compare wallet time, and invite friends to study.", 14, muted, false);
        LinearLayout.LayoutParams introLp = wrap(); introLp.topMargin = dp(6); introLp.bottomMargin = dp(15); page.addView(intro, introLp);
        if (groupLoading) {
            LinearLayout loading = panel(); loading.setOrientation(LinearLayout.HORIZONTAL); loading.setGravity(Gravity.CENTER_VERTICAL);
            ProgressBar spinner = new ProgressBar(this); spinner.setIndeterminate(true);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(mint));
            loading.addView(spinner, new LinearLayout.LayoutParams(dp(24), dp(24)));
            TextView loadingText = text("  Connecting securely…", 13, white, true); loading.addView(loadingText);
            LinearLayout.LayoutParams loadingLp = match(); loadingLp.bottomMargin = dp(12); page.addView(loading, loadingLp);
        }

        if (!cloud.isConfigured()) {
            LinearLayout setup = panel();
            setup.addView(text("CONNECT YOUR SUPABASE PROJECT", 10, gold, true));
            TextView message = text("Google login and shared groups are ready to connect, but this APK needs your Supabase Project URL, anon/publishable key, and Google Web OAuth Client ID. Set SUPABASE_URL, SUPABASE_ANON_KEY, and GOOGLE_WEB_CLIENT_ID in the build environment. Run supabase/schema.sql in the Supabase SQL Editor and enable Google as an Auth provider.", 13, white, false);
            LinearLayout.LayoutParams msgLp = wrap(); msgLp.topMargin = dp(8); setup.addView(message, msgLp);
            LinearLayout.LayoutParams setupLp = match(); page.addView(setup, setupLp);
            return;
        }
        if (!cloud.isSignedIn()) {
            LinearLayout login = gradientPanel(new int[]{Color.rgb(27, 51, 61), Color.rgb(25, 33, 55)}, 24);
            login.setOrientation(LinearLayout.VERTICAL);
            login.addView(text("ONE ACCOUNT, ALL YOUR GROUPS", 10, mint, true));
            String loginMessage = pendingInviteCode.isEmpty()
                    ? "Sign in with Google to share one break-time wallet across devices, combine focus activity safely, create groups, and invite friends."
                    : "Sign in with Google and EarnTime will join the invited group automatically. Invite code: " + pendingInviteCode;
            TextView loginNote = text(loginMessage, 13, white, false);
            LinearLayout.LayoutParams noteLp = wrap(); noteLp.topMargin = dp(8); login.addView(loginNote, noteLp);
            Button signIn = pillButton(groupLoading ? "Connecting…" : "Continue with Google", mint);
            LinearLayout.LayoutParams signInLp = wrap(); signInLp.topMargin = dp(12); login.addView(signIn, signInLp);
            signIn.setEnabled(!groupLoading);
            signIn.setOnClickListener(v -> {
                if (googleSignInClient == null) { showCloudError("Google sign-in is not configured for this build."); return; }
                startActivityForResult(googleSignInClient.getSignInIntent(), REQUEST_GOOGLE_SIGN_IN);
            });
            LinearLayout.LayoutParams loginLp = match(); page.addView(login, loginLp);
            return;
        }

        LinearLayout account = panel();
        LinearLayout accountTop = new LinearLayout(this); accountTop.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout accountCopy = new LinearLayout(this); accountCopy.setOrientation(LinearLayout.VERTICAL);
        accountCopy.addView(text("SIGNED IN WITH GOOGLE", 9, muted, true));
        TextView accountName = text(cloud.displayName(), 15, white, true);
        LinearLayout.LayoutParams nameLp = wrap(); nameLp.topMargin = dp(4); accountCopy.addView(accountName, nameLp);
        accountTop.addView(accountCopy, new LinearLayout.LayoutParams(0, -2, 1f));
        Button signOut = pillButton("Sign out", surfaceLight); signOut.setTextSize(10); accountTop.addView(signOut);
        signOut.setOnClickListener(v -> {
            if (accountSyncInFlight || groupAppsSyncInFlight || groupLoading) {
                Toast.makeText(this, "Please wait for the shared-wallet sync and group-sharing update to finish before signing out.", Toast.LENGTH_LONG).show();
                return;
            }
            groupLoading = true;
            render();
            cloudExecutor.execute(() -> {
                cloud.signOut();
                runOnUiThread(() -> {
                    groupLoading = false;
                    StudyInviteNotifications.syncBackgroundWork(this, cloud, store.trackingEnabled());
                    if (googleSignInClient != null) googleSignInClient.signOut();
                    joinedGroups = new JSONArray(); discoverGroups = new JSONArray(); render();
                });
            });
        });
        account.addView(accountTop);
        boolean localDataBelongsToAccount = store.canSyncWithAccount(cloud.userId());
        TextView onTime = text(localDataBelongsToAccount
                ? "Total EarnTime on  ·  " + EarnTimeStore.formatDuration(store.displayTrackingTimeMs())
                : "Device activity belongs to a different Google account", 12,
                localDataBelongsToAccount ? mint : gold, true);
        LinearLayout.LayoutParams onLp = wrap(); onLp.topMargin = dp(7); account.addView(onTime, onLp);
        TextView backupStatus = text(accountSyncStatus, 11,
                accountSyncStatus.startsWith("Sync pending") || accountSyncStatus.startsWith("Sync unavailable")
                        || accountSyncStatus.startsWith("This device") || schemaSetupRequired ? gold : muted, false);
        LinearLayout.LayoutParams backupLp = wrap(); backupLp.topMargin = dp(7); account.addView(backupStatus, backupLp);
        Button syncNow = pillButton(accountSyncInFlight ? "Syncing account…" : "Sync now", surfaceLight);
        syncNow.setEnabled(!accountSyncInFlight);
        LinearLayout.LayoutParams syncLp = wrap(); syncLp.topMargin = dp(8); account.addView(syncNow, syncLp);
        syncNow.setOnClickListener(v -> syncSharedAccount(true));
        if (schemaSetupRequired) {
            Button openSchema = pillButton("Open Supabase setup SQL", gold);
            LinearLayout.LayoutParams schemaLp = wrap(); schemaLp.topMargin = dp(7); account.addView(openSchema, schemaLp);
            openSchema.setOnClickListener(v -> openSupabaseSchema());
            TextView setupHint = text("Run the full script once in Supabase Dashboard → SQL Editor, then tap Sync now.", 11, muted, false);
            LinearLayout.LayoutParams hintLp = wrap(); hintLp.topMargin = dp(5); account.addView(setupHint, hintLp);
        }
        renderGroupAppSharing(account);
        LinearLayout.LayoutParams accountLp = match(); accountLp.bottomMargin = dp(13); page.addView(account, accountLp);
        renderStudyNotificationAccess(page);

        LinearLayout actions = new LinearLayout(this);
        Button create = pillButton("＋ Create a group", mint);
        Button join = pillButton("Join by invite code", surfaceLight);
        actions.addView(create, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams actionGap = new LinearLayout.LayoutParams(dp(9), 1); actions.addView(new View(this), actionGap);
        actions.addView(join, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams actionsLp = match(); actionsLp.bottomMargin = dp(16); page.addView(actions, actionsLp);
        create.setOnClickListener(v -> showCreateGroupDialog());
        join.setOnClickListener(v -> showJoinGroupDialog());
        if (!pendingInviteCode.isEmpty()) {
            LinearLayout pending = panel();
            pending.addView(text("PENDING GROUP INVITE  ·  " + pendingInviteCode, 11, gold, true));
            TextView pendingNote = text("Tap to retry joining from this invite link.", 11, muted, false);
            LinearLayout.LayoutParams pendingNoteLp = wrap(); pendingNoteLp.topMargin = dp(5); pending.addView(pendingNote, pendingNoteLp);
            pending.setOnClickListener(v -> acceptPendingGroupInvite());
            LinearLayout.LayoutParams pendingLp = match(); pendingLp.bottomMargin = dp(13); page.addView(pending, pendingLp);
        }

        page.addView(text(groupLoading ? "YOUR GROUPS  ·  LOADING" : "YOUR GROUPS", 11, muted, true));
        if (joinedGroups.length() == 0) {
            TextView empty = text(groupLoading ? "Fetching your groups…" : "No groups yet. Create one or join with a friend's invite code.", 13, muted, false);
            LinearLayout.LayoutParams emptyLp = wrap(); emptyLp.topMargin = dp(9); emptyLp.bottomMargin = dp(13); page.addView(empty, emptyLp);
        }
        for (int i = 0; i < joinedGroups.length(); i++) {
            JSONObject row = joinedGroups.optJSONObject(i);
            if (row == null) continue;
            JSONObject group = row.optJSONObject("groups");
            if (group == null || group.isNull("id")) continue;
            addGroupCard(page, group, true);
        }

        TextView publicHeading = text("PUBLIC GROUPS TO JOIN", 11, muted, true);
        LinearLayout.LayoutParams publicLp = wrap(); publicLp.topMargin = dp(8); publicLp.bottomMargin = dp(8); page.addView(publicHeading, publicLp);
        for (int i = 0; i < discoverGroups.length(); i++) {
            JSONObject group = discoverGroups.optJSONObject(i);
            if (group == null || group.optString("created_by").equals(cloud.userId())) continue;
            boolean alreadyMember = containsGroup(joinedGroups, group.optString("id"));
            if (alreadyMember) continue;
            addGroupCard(page, group, false);
        }
    }

    private void renderStudyNotificationAccess(LinearLayout page) {
        boolean allowed = StudyInviteNotifications.notificationsAllowed(this);
        boolean signedIn = cloud != null && cloud.isSignedIn();
        LinearLayout card = panel();
        card.addView(text("STUDY NUDGE ALERTS", 10, mint, true));
        String note = !allowed
                ? "Allow alerts so EarnTime can notify you when a group friend nudges you to study. In-app invitations still work if you say no."
                : !signedIn
                    ? "Sign in to receive group study invitations. No Firebase project or push-service setup is required."
                    : "Alerts are on. EarnTime checks for new group nudges in the background about every 15 minutes; Android may defer delivery for battery saving. No Firebase is required.";
        TextView detail = text(note, 12, white, false);
        LinearLayout.LayoutParams detailLp = wrap(); detailLp.topMargin = dp(7); card.addView(detail, detailLp);
        Button notifications = pillButton(allowed ? "Manage notification settings" : "Enable notifications",
                allowed ? surfaceLight : mint);
        LinearLayout.LayoutParams buttonLp = wrap(); buttonLp.topMargin = dp(9); card.addView(notifications, buttonLp);
        notifications.setOnClickListener(v -> {
            if (StudyInviteNotifications.notificationsAllowed(this)) openNotificationSettings();
            else requestStudyNotificationAccess();
        });
        LinearLayout.LayoutParams cardLp = match(); cardLp.bottomMargin = dp(13); page.addView(card, cardLp);
    }

    private void requestStudyNotificationAccess() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            boolean alreadyAsked = getSharedPreferences("earntime_study_notifications", MODE_PRIVATE)
                    .getBoolean("notification_permission_asked", false);
            if (alreadyAsked && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                openNotificationSettings();
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle("Get study nudges from friends?")
                    .setMessage("Allow EarnTime to check for new group invitations in the background and show an alert. Android checks periodically and may delay alerts to save battery. This works without Firebase, and in-app invitations remain available if you decline.")
                    .setNegativeButton("Not now", null)
                    .setPositiveButton("Allow alerts", (dialog, which) -> {
                        getSharedPreferences("earntime_study_notifications", MODE_PRIVATE).edit()
                                .putBoolean("notification_permission_asked", true).apply();
                        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_STUDY_NOTIFICATIONS);
                    })
                    .show();
            return;
        }
        if (!StudyInviteNotifications.notificationsAllowed(this)) {
            openNotificationSettings();
            return;
        }
        StudyInviteNotifications.syncBackgroundWork(this, cloud, store != null && store.trackingEnabled());
        Toast.makeText(this, "Alerts are enabled. EarnTime will check for new study nudges in the background; Android may delay delivery.", Toast.LENGTH_LONG).show();
    }

    private void maybePromptForStudyNotifications() {
        if (!TAB_GROUPS.equals(currentTab) || cloud == null || !cloud.isSignedIn()
                || accessibilityRecoveryDialogVisible || isFinishing() || Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        android.content.SharedPreferences prefs = getSharedPreferences("earntime_study_notifications", MODE_PRIVATE);
        if (prefs.getBoolean("notification_intro_prompt_shown", false)) return;
        prefs.edit().putBoolean("notification_intro_prompt_shown", true).apply();
        requestStudyNotificationAccess();
    }

    private void openNotificationSettings() {
        try {
            Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(settings);
        } catch (Exception ignored) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        }
    }

    private void addGroupCard(LinearLayout page, JSONObject group, boolean member) {
        String groupId = group.optString("id");
        String name = group.optString("name", "Focus group");
        String visibility = group.optString("visibility", "public");
        boolean owner = cloud != null && cloud.userId().equals(group.optString("created_by", ""));
        LinearLayout card = panel();
        LinearLayout.LayoutParams cardLp = match(); cardLp.bottomMargin = dp(9); page.addView(card, cardLp);
        LinearLayout heading = new LinearLayout(this); heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView groupName = text(name, 16, white, true); heading.addView(groupName, new LinearLayout.LayoutParams(0, -2, 1f));
        heading.addView(text("private".equals(visibility) ? "PRIVATE" : "PUBLIC", 11, "private".equals(visibility) ? gold : mint, true));
        card.addView(heading);
        TextView hint = text(member ? "Leaderboard ranks wallet time on the last-synced phone" : "Public group · signed-in members can join", 13, muted, false);
        LinearLayout.LayoutParams hintLp = wrap(); hintLp.topMargin = dp(4); card.addView(hint, hintLp);
        LinearLayout buttons = new LinearLayout(this);
        LinearLayout.LayoutParams buttonsLp = wrap(); buttonsLp.topMargin = dp(9); card.addView(buttons, buttonsLp);
        if (member) {
            Button leaderboard = pillButton("Leaderboard", surfaceLight);
            Button invite = pillButton("Invite friends", surfaceLight);
            buttons.addView(leaderboard);
            LinearLayout.LayoutParams inviteGap = new LinearLayout.LayoutParams(dp(8), 1); buttons.addView(new View(this), inviteGap);
            buttons.addView(invite);
            leaderboard.setOnClickListener(v -> loadLeaderboard(groupId, name));
            invite.setOnClickListener(v -> shareInvite(groupId, name));
        } else {
            Button join = pillButton("Join group", mint);
            buttons.addView(join);
            join.setOnClickListener(v -> performCloud("Joining group…", () -> cloud.joinPublicGroup(groupId)));
        }
        if (member) {
            Button studyInvite = pillButton("Ask a friend to study", mint);
            studyInvite.setTextColor(Color.rgb(10, 36, 32));
            LinearLayout.LayoutParams studyInviteLp = matchHeight(dp(46));
            studyInviteLp.topMargin = dp(8);
            card.addView(studyInvite, studyInviteLp);
            studyInvite.setOnClickListener(v -> chooseStudyInviteRecipient(groupId, name));
        }
        if (member) {
            Button manageMembership = pillButton(owner ? "Delete group" : "Leave group",
                    owner ? Color.rgb(91, 39, 48) : surfaceLight);
            LinearLayout.LayoutParams manageLp = wrap(); manageLp.topMargin = dp(7);
            card.addView(manageMembership, manageLp);
            manageMembership.setOnClickListener(v -> {
                if (owner) confirmDeleteGroup(groupId, name);
                else confirmLeaveGroup(groupId, name);
            });
        }
    }

    private void chooseStudyInviteRecipient(String groupId, String groupName) {
        if (groupLoading || cloudExecutor == null || cloudExecutor.isShutdown()) return;
        groupLoading = true;
        if (TAB_GROUPS.equals(currentTab)) render();
        cloudExecutor.execute(() -> {
            try {
                JSONArray members = cloud.studyGroupMembers(groupId);
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (TAB_GROUPS.equals(currentTab)) render();
                    ArrayList<String> memberIds = new ArrayList<>();
                    ArrayList<String> memberNames = new ArrayList<>();
                    for (int i = 0; i < members.length(); i++) {
                        JSONObject member = members.optJSONObject(i);
                        JSONObject profile = member == null ? null : member.optJSONObject("profiles");
                        if (member == null || profile == null) continue;
                        String id = member.optString("user_id", "");
                        String name = profile.optString("display_name", "EarnTime friend").trim();
                        if (id.isEmpty() || id.equals(cloud.userId())) continue;
                        memberIds.add(id);
                        memberNames.add(name.isEmpty() ? "EarnTime friend" : name);
                    }
                    if (memberIds.isEmpty()) {
                        showGroupInfoDialog("No study partners yet", "Invite a friend to join " + groupName
                                + " first, then you can send them a study nudge. They can enable Android notifications to receive alerts outside EarnTime.");
                        return;
                    }
                    String[] labels = memberNames.toArray(new String[0]);
                    new AlertDialog.Builder(this)
                            .setTitle("Invite a friend to study")
                            .setItems(labels, (dialog, which) -> confirmStudyInvite(groupId,
                                    memberIds.get(which), memberNames.get(which), groupName))
                            .setNegativeButton("Cancel", null)
                            .show();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (TAB_GROUPS.equals(currentTab)) render();
                    reportCloudError(error, "Group members could not load");
                });
            }
        });
    }

    private void confirmStudyInvite(String groupId, String recipientId, String recipientName, String groupName) {
        new AlertDialog.Builder(this)
                .setTitle("Invite " + recipientName + "?")
                .setMessage("Send a study nudge in " + groupName + "? It will appear in EarnTime. If your friend enabled notifications, EarnTime checks for it in the background and shows an alert; Android may delay delivery, and no Firebase setup is needed.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Send invite", (dialog, which) -> sendStudyInvite(groupId, recipientId, recipientName))
                .show();
    }

    private void sendStudyInvite(String groupId, String recipientId, String recipientName) {
        if (groupLoading || cloudExecutor == null || cloudExecutor.isShutdown()) return;
        groupLoading = true;
        if (TAB_GROUPS.equals(currentTab)) render();
        cloudExecutor.execute(() -> {
            try {
                cloud.sendStudyInvite(groupId, recipientId);
                String completedMessage = "Study nudge sent to " + recipientName
                        + ". EarnTime will alert them if notifications are enabled; Android may delay background delivery. The invite is saved in EarnTime either way.";
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (TAB_GROUPS.equals(currentTab)) render();
                    Toast.makeText(this, completedMessage, Toast.LENGTH_LONG).show();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (TAB_GROUPS.equals(currentTab)) render();
                    reportCloudError(error, "Study invite could not send");
                });
            }
        });
    }

    private void checkStudyInvites() {
        if (cloud == null || !cloud.isConfigured() || !cloud.isSignedIn()
                || cloudExecutor == null || cloudExecutor.isShutdown()
                || studyInviteCheckInFlight || studyInviteDialogVisible || groupLoading
                || accountSyncInFlight || milestoneDialogVisible || isFinishing()) return;
        long now = SystemClock.elapsedRealtime();
        if (lastStudyInviteCheckAt != 0L && now - lastStudyInviteCheckAt < 60_000L) return;
        lastStudyInviteCheckAt = now;
        studyInviteCheckInFlight = true;
        cloudExecutor.execute(() -> {
            JSONArray invitations = null;
            try { invitations = cloud.pendingStudyInvites(); }
            catch (Exception ignored) { }
            JSONArray result = invitations;
            runOnUiThread(() -> {
                studyInviteCheckInFlight = false;
                if (result != null && result.length() > 0 && !studyInviteDialogVisible && !isFinishing()) {
                    queuedStudyInvites = result;
                    nextStudyInviteIndex = 0;
                    showNextStudyInvite();
                }
            });
        });
    }

    private void showNextStudyInvite() {
        if (studyInviteDialogVisible || isFinishing()) return;
        if (nextStudyInviteIndex >= queuedStudyInvites.length()) {
            queuedStudyInvites = new JSONArray();
            nextStudyInviteIndex = 0;
            return;
        }
        JSONObject invitation = queuedStudyInvites.optJSONObject(nextStudyInviteIndex);
        if (invitation == null) {
            nextStudyInviteIndex++;
            showNextStudyInvite();
            return;
        }
        String sender = invitation.optString("sender_name", "An EarnTime friend");
        String group = invitation.optString("group_name", "your group");
        String message = invitation.optString("message", "Let's study together!")
                + "\n\n" + sender + " · " + group;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Study with a friend?")
                .setMessage(message)
                .setPositiveButton("Let's study", (shown, which) -> respondToStudyInvite(invitation, true))
                .setNegativeButton("Dismiss", (shown, which) -> respondToStudyInvite(invitation, false))
                .create();
        dialog.setOnCancelListener(shown -> {
            studyInviteDialogVisible = false;
            queuedStudyInvites = new JSONArray();
            nextStudyInviteIndex = 0;
        });
        dialog.setOnDismissListener(shown -> studyInviteDialogVisible = false);
        studyInviteDialogVisible = true;
        dialog.show();
    }

    private void respondToStudyInvite(JSONObject invitation, boolean accept) {
        String inviteId = invitation.optString("id", "");
        if (inviteId.isEmpty() || cloudExecutor == null || cloudExecutor.isShutdown()) return;
        nextStudyInviteIndex++;
        cloudExecutor.execute(() -> {
            String failure = "";
            try { cloud.respondStudyInvite(inviteId, accept); }
            catch (Exception error) { failure = conciseError(error); }
            String errorText = failure;
            runOnUiThread(() -> {
                if (!errorText.isEmpty()) {
                    queuedStudyInvites = new JSONArray();
                    nextStudyInviteIndex = 0;
                    showCloudError("Study invite response failed: " + errorText);
                    return;
                }
                StudyInviteNotifications.dismissStudyInviteNotification(this, inviteId);
                if (accept) {
                    currentTab = TAB_HOME;
                    render();
                    Toast.makeText(this, "Invite accepted · open a Productive app to study together.", Toast.LENGTH_LONG).show();
                }
                showNextStudyInvite();
            });
        });
    }

    private void confirmLeaveGroup(String groupId, String groupName) {
        new AlertDialog.Builder(this)
                .setTitle("Leave " + groupName + "?")
                .setMessage("You will be removed from this group, and your shared app categories for it will be deleted. You can rejoin later with an invite or by joining the public group again.")
                .setNegativeButton("Keep group", null)
                .setPositiveButton("Leave group", (dialog, which) ->
                        performCloud("Leaving group…", () -> cloud.leaveGroup(groupId)))
                .show();
    }

    private void confirmDeleteGroup(String groupId, String groupName) {
        new AlertDialog.Builder(this)
                .setTitle("Delete " + groupName + "?")
                .setMessage("This permanently deletes the group, all memberships, and all shared app categories. This cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete group", (dialog, which) ->
                        performCloud("Deleting group…", () -> cloud.deleteGroup(groupId)))
                .show();
    }

    private boolean containsGroup(JSONArray membershipRows, String id) {
        for (int i = 0; i < membershipRows.length(); i++) {
            JSONObject row = membershipRows.optJSONObject(i);
            JSONObject group = row == null ? null : row.optJSONObject("groups");
            if (group != null && id.equals(group.optString("id"))) return true;
        }
        return false;
    }

    private void showCreateGroupDialog() {
        Dialog dialog = new Dialog(this);
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(Color.argb(208, 5, 10, 20));
        scrim.setClickable(true);

        LinearLayout card = gradientPanel(new int[]{Color.rgb(27, 42, 61), Color.rgb(18, 26, 42)}, 28);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(18), dp(22), dp(20));
        card.setClickable(true);
        card.setOnClickListener(v -> { });
        int maxHeight = Math.max(dp(260), getResources().getDisplayMetrics().heightPixels - dp(80));
        int cardHeight = Math.min(dp(610), maxHeight);
        int cardWidth = Math.min(dp(460), getResources().getDisplayMetrics().widthPixels - dp(32));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardWidth, cardHeight, Gravity.CENTER);
        scrim.addView(card, cardLp);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView eyebrow = text("FOCUS CREW  ·  NEW GROUP", 10, mint, true);
        header.addView(eyebrow, new LinearLayout.LayoutParams(0, -2, 1f));
        Button close = pillButton("×", surfaceLight);
        close.setTextSize(19); close.setMinWidth(dp(42)); close.setMinHeight(dp(42));
        close.setPadding(0, 0, 0, 0); close.setContentDescription("Close group creation");
        header.addView(close);
        card.addView(header);

        TextView title = text("Create your\nfocus circle", 26, white, true);
        LinearLayout.LayoutParams titleLp = wrap(); titleLp.topMargin = dp(12); card.addView(title, titleLp);
        TextView subtitle = text("Build a small space to stay motivated, share progress, and celebrate focused time together.", 13, muted, false);
        LinearLayout.LayoutParams subtitleLp = wrap(); subtitleLp.topMargin = dp(6); subtitleLp.bottomMargin = dp(13); card.addView(subtitle, subtitleLp);

        ScrollView formScroll = new ScrollView(this);
        formScroll.setFillViewport(false);
        formScroll.setClipToPadding(false);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        formScroll.addView(form, new FrameLayout.LayoutParams(-1, -2));
        card.addView(formScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        TextView nameLabel = text("GROUP NAME", 10, muted, true);
        LinearLayout.LayoutParams nameLabelLp = wrap(); nameLabelLp.bottomMargin = dp(7); form.addView(nameLabel, nameLabelLp);
        EditText name = new EditText(this);
        name.setSingleLine(true); name.setHint("e.g. Morning Study Crew");
        name.setTextColor(white); name.setHintTextColor(muted); name.setTextSize(15);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(48)});
        name.setPadding(dp(14), dp(9), dp(14), dp(9));
        name.setBackground(surfaceDrawable(surfaceLight, 14));
        form.addView(name, matchHeight(dp(52)));
        TextView characterCount = text("0 / 48", 10, muted, false);
        characterCount.setGravity(Gravity.RIGHT);
        LinearLayout.LayoutParams countLp = match(); countLp.topMargin = dp(4); form.addView(characterCount, countLp);
        TextView visibilityLabel = text("WHO CAN JOIN?", 10, muted, true);
        LinearLayout.LayoutParams visibilityLp = wrap(); visibilityLp.topMargin = dp(14); visibilityLp.bottomMargin = dp(7); form.addView(visibilityLabel, visibilityLp);

        boolean[] isPublic = {true};
        LinearLayout choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout publicOption = panel();
        publicOption.setPadding(dp(12), dp(12), dp(10), dp(12));
        LinearLayout privateOption = panel();
        privateOption.setPadding(dp(12), dp(12), dp(10), dp(12));
        TextView publicName = text("PUBLIC", 12, white, true);
        TextView publicHelp = text("Listed for signed-in users", 12, muted, false);
        TextView privateName = text("PRIVATE", 12, white, true);
        TextView privateHelp = text("Hidden; join by invite link or code", 12, muted, false);
        publicOption.addView(publicName);
        LinearLayout.LayoutParams publicHelpLp = wrap(); publicHelpLp.topMargin = dp(5); publicOption.addView(publicHelp, publicHelpLp);
        privateOption.addView(privateName);
        LinearLayout.LayoutParams privateHelpLp = wrap(); privateHelpLp.topMargin = dp(5); privateOption.addView(privateHelp, privateHelpLp);
        choices.addView(publicOption, new LinearLayout.LayoutParams(0, dp(96), 1f));
        LinearLayout.LayoutParams privateOptionLp = new LinearLayout.LayoutParams(0, dp(96), 1f);
        privateOptionLp.leftMargin = dp(9); choices.addView(privateOption, privateOptionLp);
        form.addView(choices);
        Runnable updateSelection = () -> {
            publicOption.setBackground(surfaceDrawable(isPublic[0] ? Color.rgb(35, 75, 74) : surfaceLight, 15));
            privateOption.setBackground(surfaceDrawable(isPublic[0] ? surfaceLight : Color.rgb(74, 61, 38), 15));
            publicName.setTextColor(isPublic[0] ? mint : white);
            privateName.setTextColor(isPublic[0] ? white : gold);
            publicOption.setContentDescription("Public group, " + (isPublic[0] ? "selected" : "not selected"));
            privateOption.setContentDescription("Private group, " + (!isPublic[0] ? "selected" : "not selected"));
        };
        updateSelection.run();
        publicOption.setOnClickListener(v -> { isPublic[0] = true; updateSelection.run(); });
        privateOption.setOnClickListener(v -> { isPublic[0] = false; updateSelection.run(); });

        TextView feedback = text("", 11, gold, false);
        feedback.setVisibility(View.GONE);
        LinearLayout.LayoutParams feedbackLp = wrap(); feedbackLp.topMargin = dp(8); form.addView(feedback, feedbackLp);
        name.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                characterCount.setText(s.length() + " / 48");
                if (feedback.getVisibility() == View.VISIBLE && s.toString().trim().length() >= 2) feedback.setVisibility(View.GONE);
            }
            @Override public void afterTextChanged(Editable s) { }
        });

        LinearLayout footer = new LinearLayout(this);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerLp = match(); footerLp.topMargin = dp(12); card.addView(footer, footerLp);
        Button create = pillButton("Create group", mint);
        create.setTextColor(Color.rgb(10, 36, 32));
        footer.addView(create, new LinearLayout.LayoutParams(0, dp(50), 1f));
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminate(true); spinner.setIndeterminateTintList(ColorStateList.valueOf(mint));
        spinner.setVisibility(View.GONE);
        LinearLayout.LayoutParams spinnerLp = new LinearLayout.LayoutParams(dp(25), dp(25)); spinnerLp.leftMargin = dp(12);
        footer.addView(spinner, spinnerLp);

        boolean[] requestInFlight = {false};
        Runnable closeDialog = () -> { if (!requestInFlight[0]) dismissCreateDialog(dialog, card); };
        scrim.setOnClickListener(v -> closeDialog.run());
        close.setOnClickListener(v -> closeDialog.run());
        create.setOnClickListener(v -> {
            String groupName = name.getText().toString().trim();
            if (groupName.length() < 2) {
                feedback.setText("Please use at least two characters for the group name.");
                feedback.setVisibility(View.VISIBLE); name.requestFocus(); return;
            }
            if (groupName.length() > 48) {
                feedback.setText("Group names can be up to 48 characters.");
                feedback.setVisibility(View.VISIBLE); name.requestFocus(); return;
            }
            feedback.setVisibility(View.GONE);
            requestInFlight[0] = true;
            submitCreateGroup(groupName, isPublic[0], dialog, card, create, spinner, feedback, requestInFlight);
        });

        dialog.setContentView(scrim);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        card.setAlpha(0f); card.setScaleX(0.94f); card.setScaleY(0.94f); card.setTranslationY(dp(16));
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(220L).setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator()).start();
    }

    private void submitCreateGroup(String groupName, boolean isPublic, Dialog dialog, LinearLayout card,
                                   Button create, ProgressBar spinner, TextView feedback, boolean[] requestInFlight) {
        if (cloudExecutor == null || cloudExecutor.isShutdown()) {
            requestInFlight[0] = false;
            feedback.setText("EarnTime is closing. Please reopen the app and try again.");
            feedback.setVisibility(View.VISIBLE); return;
        }
        create.setEnabled(false); create.setText("Creating your group…"); spinner.setVisibility(View.VISIBLE);
        dialog.setCancelable(false);
        cloudExecutor.execute(() -> {
            try {
                JSONObject created = cloud.createGroup(groupName, isPublic);
                String inviteCode = created.optString("invite_code", "");
                runOnUiThread(() -> {
                    requestInFlight[0] = false;
                    if (isFinishing() || !dialog.isShowing()) return;
                    showCreateGroupSuccess(dialog, card, groupName, isPublic, inviteCode);
                    refreshGroups();
                });
            } catch (Exception error) {
                String detail = conciseError(error);
                boolean missingSchema = isDatabaseSchemaError(detail);
                runOnUiThread(() -> {
                    if (isFinishing() || !dialog.isShowing()) return;
                    requestInFlight[0] = false;
                    create.setEnabled(true); create.setText("Try again"); spinner.setVisibility(View.GONE);
                    dialog.setCancelable(true);
                    feedback.setText(missingSchema ? "Supabase database setup is required. Run supabase/schema.sql, then try again."
                            : "We couldn't create the group: " + detail);
                    feedback.setVisibility(View.VISIBLE);
                    if (missingSchema) {
                        schemaSetupRequired = true;
                        accountSyncStatus = "Database setup needed — run supabase/schema.sql.";
                        showCloudError(databaseSetupMessage("Group creation", detail));
                    }
                });
            }
        });
    }

    private void showCreateGroupSuccess(Dialog dialog, LinearLayout card, String groupName,
                                        boolean isPublic, String inviteCode) {
        card.removeAllViews();
        card.setGravity(Gravity.CENTER);
        TextView check = text("✓", 45, mint, true); check.setGravity(Gravity.CENTER);
        card.addView(check, new LinearLayout.LayoutParams(-1, dp(72)));
        TextView title = text("Your group is ready", 25, white, true); title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = match(); titleLp.topMargin = dp(9); card.addView(title, titleLp);
        TextView name = text(groupName, 17, mint, true); name.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nameLp = match(); nameLp.topMargin = dp(7); card.addView(name, nameLp);
        TextView message = text(isPublic ? "Your group is discoverable in Public Groups. Share the link or code so friends can join."
                : "Your private group is ready. Share the join link or code with the people you'd like to invite.", 13, muted, false);
        message.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams messageLp = match(); messageLp.topMargin = dp(9); card.addView(message, messageLp);
        if (inviteCode != null && !inviteCode.isEmpty()) {
            TextView code = text(inviteCode, 22, gold, true); code.setGravity(Gravity.CENTER);
            code.setLetterSpacing(0.12f);
            code.setPadding(dp(12), dp(14), dp(12), dp(14));
            code.setBackground(surfaceDrawable(surfaceLight, 15));
            LinearLayout.LayoutParams codeLp = match(); codeLp.topMargin = dp(17); card.addView(code, codeLp);
            Button copy = pillButton("Copy invite code", surfaceLight);
            LinearLayout.LayoutParams copyLp = matchHeight(dp(46)); copyLp.topMargin = dp(8); card.addView(copy, copyLp);
            copy.setOnClickListener(v -> {
                android.content.ClipboardManager clipboard = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText("EarnTime invite code", inviteCode));
                Toast.makeText(this, "Invite code copied", Toast.LENGTH_SHORT).show();
            });
        }
        LinearLayout actions = new LinearLayout(this);
        LinearLayout.LayoutParams actionsLp = match(); actionsLp.topMargin = dp(15); card.addView(actions, actionsLp);
        Button invite = pillButton("Invite friends", mint); invite.setTextColor(Color.rgb(10, 36, 32));
        Button done = pillButton("Done", surfaceLight);
        actions.addView(invite, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(0, dp(48), 1f); doneLp.leftMargin = dp(9);
        actions.addView(done, doneLp);
        invite.setOnClickListener(v -> dismissCreateDialog(dialog, card, () -> shareGroupInvite(groupName, inviteCode)));
        done.setOnClickListener(v -> dismissCreateDialog(dialog, card, () -> { if (TAB_GROUPS.equals(currentTab)) render(); }));
        dialog.setCancelable(true);
        check.setScaleX(0.5f); check.setScaleY(0.5f); check.setAlpha(0f);
        check.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(260L).start();
    }

    private void dismissCreateDialog(Dialog dialog, View card) { dismissCreateDialog(dialog, card, null); }

    private void dismissCreateDialog(Dialog dialog, View card, Runnable afterDismiss) {
        if (!dialog.isShowing()) return;
        card.animate().alpha(0f).translationY(dp(12)).setDuration(150L)
                .withEndAction(() -> {
                    dialog.dismiss();
                    if (afterDismiss != null) afterDismiss.run();
                }).start();
    }

    private void shareGroupInvite(String groupName, String inviteCode) {
        if (inviteCode == null || inviteCode.isEmpty()) {
            showCloudError("The group was created, but its invite code could not be loaded. Open Groups and try Invite friends.");
            return;
        }
        String safeCode = inviteCode.trim();
        String safeName = groupName == null ? "my group" : groupName.replace('\n', ' ').replace('\r', ' ').trim();
        if (safeName.isEmpty()) safeName = "my group";
        String inviteUrl = Uri.parse(INVITE_PAGE_BASE_URL).buildUpon()
                .appendQueryParameter("code", safeCode)
                .appendQueryParameter("name", safeName)
                .build().toString();
        String plainText = "You're invited to join \"" + safeName + "\" on EarnTime!\n\n"
                + "Open this link to join:\n" + inviteUrl + "\n\nInvite code: " + safeCode;
        String htmlText = "You're invited to join <b>\"" + escapeHtml(safeName) + "\"</b> on EarnTime!<br><br>"
                + "<a href=\"" + escapeHtml(inviteUrl) + "\">Open this link to join</a><br><br>"
                + "Invite code: <b>" + escapeHtml(safeCode) + "</b>";
        Intent share = new Intent(Intent.ACTION_SEND); share.setType("text/plain");
        // Keep EXTRA_TEXT a plain String for share targets that use getStringExtra().
        share.putExtra(Intent.EXTRA_TEXT, plainText);
        share.putExtra(Intent.EXTRA_HTML_TEXT, htmlText);
        startActivity(Intent.createChooser(share, "Invite friends"));
    }

    private void showJoinGroupDialog() {
        LinearLayout form = new LinearLayout(this); form.setPadding(dp(18), dp(9), dp(18), dp(12));
        form.setBackground(surfaceDrawable(surface, 18));
        EditText code = new EditText(this); code.setSingleLine(true); code.setHint("Invite code");
        code.setTextColor(white); code.setHintTextColor(muted); code.setTextSize(15);
        code.setPadding(dp(14), dp(9), dp(14), dp(9)); code.setBackground(surfaceDrawable(surfaceLight, 14));
        form.addView(code, matchHeight(dp(52)));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Join with an invite code").setView(form)
                .setPositiveButton("Join", (d, which) -> {
                    String invite = code.getText().toString().trim();
                    if (invite.isEmpty()) { showCloudError("Enter your friend's invite code."); return; }
                    performCloud("Joining group…", () -> cloud.joinPrivateGroup(invite));
                }).setNegativeButton("Cancel", null).create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Color.rgb(25, 112, 91));
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(Color.rgb(75, 91, 112));
        });
        dialog.show();
    }

    private interface CloudAction { void run() throws Exception; }

    private void syncSharedAccount(boolean force) {
        if (cloud == null || store == null || cloudExecutor == null || cloudExecutor.isShutdown()) return;
        if (!cloud.isBackendConfigured()) {
            accountSyncStatus = "Sync unavailable — " + cloud.backendConfigurationIssue();
            if (TAB_GROUPS.equals(currentTab)) render();
            if (force) showCloudError(accountSyncStatus);
            return;
        }
        if (!cloud.isSignedIn()) return;
        if (accountSyncInFlight) {
            if (force) accountSyncRetryRequested = true;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!force && lastCloudSyncAt != 0L && now - lastCloudSyncAt < 60_000L) return;
        lastCloudSyncAt = now;
        String userId = cloud.userId();
        if (!store.canSyncWithAccount(userId)) {
            accountSyncStatus = "This device's local data is linked to a different Google account. It has not been uploaded to this account.";
            if (TAB_GROUPS.equals(currentTab)) render();
            // Create/update only this account's leaderboard profile; never send the other account's local score.
            cloudExecutor.execute(() -> { try { cloud.syncProductiveProfile(); } catch (Exception ignored) { } });
            return;
        }
        long initialBalanceMs = store.beginSharedWallet(userId);
        if (initialBalanceMs < 0L) {
            accountSyncStatus = "This device's local data is linked to a different Google account. It has not been uploaded to this account.";
            if (TAB_GROUPS.equals(currentTab)) render();
            cloudExecutor.execute(() -> { try { cloud.syncProductiveProfile(); } catch (Exception ignored) { } });
            return;
        }
        accountSyncInFlight = true;
        accountSyncStatus = "Syncing this device's progress and shared wallet…";
        if (TAB_GROUPS.equals(currentTab)) render();
        final long walletSeed = initialBalanceMs;
        cloudExecutor.execute(() -> {
            try {
                JSONObject localDeviceState = store.exportDeviceState();
                JSONObject canonicalDeviceState = cloud.syncDeviceState(store.deviceId(), localDeviceState);
                boolean restored = store.restoreDeviceStateIfNewer(canonicalDeviceState);
                JSONArray activities = store.exportPendingActivityEvents();
                JSONObject migrationState = store.walletMigrationState(userId);
                JSONObject wallet = cloud.syncSharedWallet(store.deviceId(), walletSeed, migrationState,
                        store.offlineAllowanceTargetMinutes() * 60_000L, activities);
                if (!store.applySharedWalletSnapshot(userId, wallet)) {
                    throw new IllegalStateException("This device could not apply the shared wallet response. Please retry.");
                }
                cloud.syncProductiveProfile();
                runOnUiThread(() -> {
                    accountSyncInFlight = false;
                    schemaSetupRequired = false;
                    boolean retry = accountSyncRetryRequested;
                    accountSyncRetryRequested = false;
                    accountSyncStatus = "Shared wallet synced · " + EarnTimeStore.formatDuration(store.deviceReservedMs())
                            + " reserved here · " + EarnTimeStore.formatDuration(store.sharedProductiveFocusTimeMs())
                            + " combined focus across devices.";
                    if (restored || TAB_GROUPS.equals(currentTab)) render();
                    if (restored) {
                        Toast.makeText(this, "This device's app settings and progress were restored.", Toast.LENGTH_LONG).show();
                        syncSharedAppsToGroups();
                    }
                    if (retry) uiHandler.postDelayed(() -> syncSharedAccount(true), 250L);
                });
            } catch (Exception error) {
                String reason = conciseError(error);
                boolean missingSchema = isDatabaseSchemaError(reason);
                String message = missingSchema ? databaseSetupMessage("Shared wallet and device sync", reason)
                        : "Shared account sync failed: " + reason + ". This device can spend only its previously reserved offline allowance; retry when connected.";
                runOnUiThread(() -> {
                    accountSyncInFlight = false;
                    schemaSetupRequired = missingSchema;
                    boolean retry = accountSyncRetryRequested;
                    accountSyncRetryRequested = false;
                    accountSyncStatus = missingSchema ? "Database setup needed — run supabase/schema.sql."
                            : "Sync pending — " + reason;
                    if (TAB_GROUPS.equals(currentTab)) render();
                    if (force) showCloudError(message);
                    if (retry) uiHandler.postDelayed(() -> syncSharedAccount(true), 500L);
                });
            }
        });
    }

    private String conciseError(Exception error) {
        Exception source = error;
        while (source != null && source.getCause() instanceof Exception
                && (source instanceof java.util.concurrent.ExecutionException
                || source instanceof java.util.concurrent.CompletionException)) {
            source = (Exception) source.getCause();
        }
        String message = source == null ? null : source.getMessage();
        if (message == null || message.trim().isEmpty()) message = source == null ? "Unknown sync error." : source.getClass().getSimpleName();
        message = message.replace('\n', ' ').replace('\r', ' ').trim();
        return message.length() <= 220 ? message : message.substring(0, 217) + "…";
    }

    private boolean isDatabaseSchemaError(String message) {
        if (message == null) return false;
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("supabase database setup is incomplete")
                || lower.contains("supabase request failed (404)")
                || lower.contains("pgrst200") || lower.contains("pgrst202") || lower.contains("pgrst204") || lower.contains("pgrst205")
                || lower.contains("42p01") || lower.contains("42703") || lower.contains("42883")
                || lower.contains("schema cache") || lower.contains("could not find the table")
                || lower.contains("could not find the function")
                || (lower.contains("relation") && lower.contains("does not exist"))
                || (lower.contains("function") && lower.contains("does not exist"));
    }

    private String databaseSetupMessage(String operation, String detail) {
        return "Supabase database setup is incomplete. " + operation
                + " needs the current supabase/schema.sql to be run once in Supabase Dashboard → SQL Editor. "
                + "Your local data is safe. After running the full script, return to Groups and tap Sync now.\n\nDetails: " + detail;
    }

    private void reportCloudError(Exception error, String operation) {
        String detail = conciseError(error);
        if (isDatabaseSchemaError(detail)) {
            schemaSetupRequired = true;
            accountSyncStatus = "Database setup needed — run supabase/schema.sql.";
            if (TAB_GROUPS.equals(currentTab)) render();
            showCloudError(databaseSetupMessage(operation, detail));
        } else {
            showCloudError(operation + ": " + detail);
        }
    }

    private void performCloud(String progressMessage, CloudAction action) {
        if (groupLoading) return;
        groupLoading = true; render();
        cloudExecutor.execute(() -> {
            try {
                action.run();
                runOnUiThread(() -> {
                    groupLoading = false;
                    Toast.makeText(this, progressMessage.replace("…", " complete"), Toast.LENGTH_SHORT).show();
                    refreshGroups();
                });
            } catch (Exception error) {
                String detail = conciseError(error);
                boolean missingSchema = isDatabaseSchemaError(detail);
                String message = missingSchema ? databaseSetupMessage("Group actions", detail)
                        : progressMessage.replace("…", " failed") + ": " + detail;
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (missingSchema) {
                        schemaSetupRequired = true;
                        accountSyncStatus = "Database setup needed — run supabase/schema.sql.";
                    }
                    showCloudError(message);
                    render();
                });
            }
        });
    }

    private void setGroupLoading(boolean loading) { groupLoading = loading; if (TAB_GROUPS.equals(currentTab)) render(); }

    private void refreshGroups() {
        if (cloud == null || !cloud.isConfigured() || !cloud.isSignedIn() || cloudExecutor == null || cloudExecutor.isShutdown()) return;
        groupLoading = true;
        cloudExecutor.execute(() -> {
            Future<JSONArray> mine = null;
            Future<JSONArray> discover = null;
            try {
                long deadline = SystemClock.elapsedRealtime() + 8_000L;
                mine = cloudExecutor.submit(() -> cloud.myGroups());
                discover = cloudExecutor.submit(() -> cloud.publicGroups());
                JSONArray memberships = mine.get(remainingMillis(deadline), TimeUnit.MILLISECONDS);
                JSONArray publicList = discover.get(remainingMillis(deadline), TimeUnit.MILLISECONDS);
                runOnUiThread(() -> {
                    joinedGroups = memberships; discoverGroups = publicList; groupLoading = false;
                    if (TAB_GROUPS.equals(currentTab)) render();
                    syncSharedAppsToGroups();
                });
            } catch (Exception error) {
                if (mine != null) mine.cancel(true);
                if (discover != null) discover.cancel(true);
                String detail = conciseError(error);
                boolean missingSchema = isDatabaseSchemaError(detail);
                String message = missingSchema ? databaseSetupMessage("Group loading", detail)
                        : error instanceof TimeoutException
                        ? "Signed in successfully. Group loading took over 8 seconds; tap Groups to retry."
                        : "Signed in successfully, but groups could not load: " + detail;
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (missingSchema) {
                        schemaSetupRequired = true;
                        accountSyncStatus = "Database setup needed — run supabase/schema.sql.";
                    }
                    if (TAB_GROUPS.equals(currentTab)) {
                        render();
                        showCloudError(message);
                    }
                });
            }
        });
    }

    private long remainingMillis(long deadlineElapsedRealtime) {
        return Math.max(1L, deadlineElapsedRealtime - SystemClock.elapsedRealtime());
    }

    private void loadLeaderboard(String groupId, String groupName) {
        if (groupLoading) return;
        groupLoading = true;
        cloudExecutor.execute(() -> {
            try {
                JSONArray results = cloud.leaderboard(groupId);
                runOnUiThread(() -> {
                    groupLoading = false;
                    showLeaderboardDialog(groupId, groupName, results);
                });
            } catch (Exception error) {
                String detail = conciseError(error);
                String message = leaderboardErrorMessage(error);
                boolean missingSchema = isDatabaseSchemaError(detail);
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (missingSchema) {
                        schemaSetupRequired = true;
                        accountSyncStatus = "Database setup needed — run supabase/schema.sql.";
                        render();
                    }
                    showCloudError(message);
                });
            }
        });
    }

    private void showLeaderboardDialog(String groupId, String groupName, JSONArray results) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(Color.TRANSPARENT);
        overlay.setClickable(true);
        LinearLayout card = gradientPanel(new int[]{Color.rgb(25, 43, 61), Color.rgb(17, 26, 42)}, 26);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setClickable(true);
        card.setOnClickListener(v -> { });

        int availableHeight = Math.max(dp(280), getResources().getDisplayMetrics().heightPixels - dp(48));
        int cardHeight = Math.min(dp(680), availableHeight);
        int cardWidth = Math.min(dp(500), getResources().getDisplayMetrics().widthPixels - dp(28));
        overlay.addView(card, new FrameLayout.LayoutParams(cardWidth, cardHeight, Gravity.CENTER));
        overlay.setOnClickListener(v -> dialog.dismiss());

        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView eyebrow = text("GROUP LEADERBOARD", 12, mint, true);
        heading.addView(eyebrow, new LinearLayout.LayoutParams(0, -2, 1f));
        Button close = pillButton("×", surfaceLight);
        close.setTextSize(23);
        close.setMinWidth(dp(44)); close.setMinHeight(dp(44)); close.setPadding(0, 0, 0, 0);
        close.setContentDescription("Close leaderboard");
        heading.addView(close);
        card.addView(heading);
        close.setOnClickListener(v -> dialog.dismiss());

        TextView title = text(groupName, 25, white, true);
        title.setMaxLines(2);
        title.setLineSpacing(dp(1), 1f);
        LinearLayout.LayoutParams titleLp = match(); titleLp.topMargin = dp(10); card.addView(title, titleLp);
        TextView subtitle = text("Ranked by wallet time on each member's last-synced phone", 14, muted, false);
        LinearLayout.LayoutParams subtitleLp = wrap(); subtitleLp.topMargin = dp(4); card.addView(subtitle, subtitleLp);

        LinearLayout rule = panel();
        rule.setPadding(dp(13), dp(11), dp(13), dp(11));
        TextView ruleText = text("Each score is the remaining offline reserve reported by that member's most recently synced phone. Other devices' reserves are not added.",
                13, white, false);
        rule.addView(ruleText);
        LinearLayout.LayoutParams ruleLp = match(); ruleLp.topMargin = dp(14); ruleLp.bottomMargin = dp(12);
        card.addView(rule, ruleLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.setClipToPadding(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        TextView listHeading = text("MEMBER RANKING", 12, blue, true);
        LinearLayout.LayoutParams listHeadingLp = wrap(); listHeadingLp.bottomMargin = dp(9);
        list.addView(listHeading, listHeadingLp);
        int rank = 0;
        for (int i = 0; i < results.length(); i++) {
            JSONObject row = results.optJSONObject(i);
            JSONObject profile = row == null ? null : row.optJSONObject("profiles");
            if (profile == null) continue;
            rank++;
            String memberId = row.optString("user_id", "");
            String rawName = profile.optString("display_name", "Member").trim();
            String memberName = rawName.isEmpty() ? "Member" : rawName;
            boolean firstPlace = rank == 1;
            int rowColor = firstPlace ? Color.rgb(29, 61, 59) : surface;
            int badgeColor = firstPlace ? Color.rgb(83, 66, 34) : surfaceLight;
            int badgeTextColor = firstPlace ? gold : mint;

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(11), dp(11), dp(11), dp(11));
            item.setBackground(surfaceDrawable(rowColor, 18));
            LinearLayout.LayoutParams itemLp = match(); itemLp.bottomMargin = dp(8); list.addView(item, itemLp);

            TextView place = text(String.valueOf(rank), 15, badgeTextColor, true);
            place.setGravity(Gravity.CENTER);
            place.setContentDescription("Rank " + rank);
            place.setBackground(surfaceDrawable(badgeColor, 14));
            item.addView(place, new LinearLayout.LayoutParams(dp(44), dp(44)));

            LinearLayout memberCopy = new LinearLayout(this);
            memberCopy.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams memberLp = new LinearLayout.LayoutParams(0, -2, 1f);
            memberLp.leftMargin = dp(11); memberLp.rightMargin = dp(8);
            item.addView(memberCopy, memberLp);
            TextView name = text(memberName, 16, white, true);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            TextView score = text(EarnTimeStore.formatDuration(profile.optLong("wallet_remaining_ms", 0L)),
                    14, mint, false);
            score.setSingleLine(true);
            score.setEllipsize(android.text.TextUtils.TruncateAt.END);
            memberCopy.addView(name);
            LinearLayout.LayoutParams scoreLp = wrap(); scoreLp.topMargin = dp(3); memberCopy.addView(score, scoreLp);

            Button apps = pillButton("Apps", surfaceLight);
            apps.setTextSize(12);
            apps.setMinWidth(dp(64)); apps.setMinHeight(dp(44));
            apps.setPadding(dp(10), dp(4), dp(10), dp(4));
            apps.setContentDescription("View shared app categories for " + memberName);
            item.addView(apps);
            apps.setOnClickListener(v -> loadGroupMemberApps(groupId, memberId, memberName));
        }
        if (rank == 0) {
            LinearLayout empty = panel();
            empty.addView(text("No scores yet", 17, white, true));
            TextView emptyCopy = text("Sync a wallet reserve from EarnTime to appear on this leaderboard.",
                    14, muted, false);
            LinearLayout.LayoutParams emptyLp = wrap(); emptyLp.topMargin = dp(6); empty.addView(emptyCopy, emptyLp);
            list.addView(empty, match());
        }
        scroll.addView(list);
        card.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        Button done = pillButton("Done", mint);
        done.setTextColor(Color.rgb(10, 36, 32));
        LinearLayout.LayoutParams doneLp = matchHeight(dp(48)); doneLp.topMargin = dp(12); card.addView(done, doneLp);
        done.setOnClickListener(v -> dialog.dismiss());

        dialog.setContentView(overlay);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.68f);
            window.setLayout(-1, -1);
        }
    }

    private String leaderboardErrorMessage(Exception error) {
        String detail = conciseError(error);
        String lower = detail.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("failed to parse order") || lower.contains("parse order")) {
            return "Supabase rejected the leaderboard sort query. This is a query-format issue, not a missing-table error; update EarnTime to the latest build. Details: " + detail;
        }
        if (isDatabaseSchemaError(detail)) return databaseSetupMessage("Leaderboard loading", detail);
        return "Leaderboard could not load: " + detail;
    }

    private void loadGroupMemberApps(String groupId, String memberId, String memberName) {
        if (groupLoading || memberId == null || memberId.isEmpty()) return;
        groupLoading = true;
        Toast.makeText(this, "Loading shared apps…", Toast.LENGTH_SHORT).show();
        cloudExecutor.execute(() -> {
            try {
                JSONArray apps = cloud.groupApps(groupId, memberId);
                runOnUiThread(() -> {
                    groupLoading = false;
                    if (apps.length() == 0) {
                        showGroupInfoDialog(memberName + "'s shared apps",
                                "No shared Productive or Half-unproductive app names yet. This member can enable app sharing from the Groups account card.");
                        return;
                    }
                    StringBuilder details = new StringBuilder();
                    for (int i = 0; i < apps.length(); i++) {
                        JSONObject app = apps.optJSONObject(i);
                        if (app == null) continue;
                        String category = EarnTimeStore.HALF.equals(app.optString("category"))
                                ? "Half-unproductive" : "Productive";
                        details.append("•  ").append(app.optString("app_name", app.optString("package_name", "App")))
                                .append("\n   ").append(category).append("\n\n");
                    }
                    showGroupInfoDialog(memberName + "'s shared apps", details.toString().trim());
                });
            } catch (Exception error) {
                runOnUiThread(() -> { groupLoading = false; reportCloudError(error, "Shared app categories could not load"); });
            }
        });
    }

    private void showGroupInfoDialog(String titleText, String bodyText) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(Color.TRANSPARENT);
        overlay.setClickable(true);

        LinearLayout card = gradientPanel(new int[]{Color.rgb(25, 43, 61), Color.rgb(17, 26, 42)}, 26);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setClickable(true);
        card.setOnClickListener(v -> { });
        int availableHeight = Math.max(dp(280), getResources().getDisplayMetrics().heightPixels - dp(72));
        int cardHeight = Math.min(dp(560), availableHeight);
        int cardWidth = Math.min(dp(460), getResources().getDisplayMetrics().widthPixels - dp(32));
        overlay.addView(card, new FrameLayout.LayoutParams(cardWidth, cardHeight, Gravity.CENTER));
        overlay.setOnClickListener(v -> dialog.dismiss());

        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView eyebrow = text("MEMBER APP SHARING", 12, mint, true);
        heading.addView(eyebrow, new LinearLayout.LayoutParams(0, -2, 1f));
        Button close = pillButton("×", surfaceLight);
        close.setTextSize(23); close.setMinWidth(dp(44)); close.setMinHeight(dp(44));
        close.setPadding(0, 0, 0, 0); close.setContentDescription("Close shared apps");
        heading.addView(close);
        card.addView(heading);
        close.setOnClickListener(v -> dialog.dismiss());

        TextView title = text(titleText, 23, white, true);
        title.setMaxLines(2);
        LinearLayout.LayoutParams titleLp = match(); titleLp.topMargin = dp(10); card.addView(title, titleLp);
        TextView note = text("Only opted-in app names are shown; per-app time is never shared.", 13, muted, false);
        LinearLayout.LayoutParams noteLp = wrap(); noteLp.topMargin = dp(6); noteLp.bottomMargin = dp(13); card.addView(note, noteLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        TextView body = text(bodyText, 15, white, false);
        body.setLineSpacing(dp(4), 1f);
        body.setPadding(dp(14), dp(13), dp(14), dp(13));
        body.setBackground(surfaceDrawable(surface, 18));
        scroll.addView(body);
        card.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        Button done = pillButton("Done", mint);
        done.setTextColor(Color.rgb(10, 36, 32));
        LinearLayout.LayoutParams doneLp = matchHeight(dp(48)); doneLp.topMargin = dp(12); card.addView(done, doneLp);
        done.setOnClickListener(v -> dialog.dismiss());

        dialog.setContentView(overlay);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.68f);
            window.setLayout(-1, -1);
        }
    }

    private void shareInvite(String groupId, String groupName) {
        if (groupLoading) return;
        groupLoading = true;
        cloudExecutor.execute(() -> {
            try {
                String code = cloud.inviteCode(groupId);
                runOnUiThread(() -> {
                    groupLoading = false;
                    shareGroupInvite(groupName, code);
                });
            } catch (Exception error) {
                runOnUiThread(() -> { groupLoading = false; reportCloudError(error, "Could not load group invite"); });
            }
        });
    }

    private void handleInviteIntent(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null || !"earntime".equalsIgnoreCase(data.getScheme())
                || !"join".equalsIgnoreCase(data.getHost())) return;
        String code = data.getQueryParameter("code");
        if (code == null || !code.trim().matches("[A-Za-z0-9_-]{4,64}")) {
            showCloudError("This EarnTime invite link is invalid.");
            return;
        }
        pendingInviteCode = code.trim().toUpperCase(java.util.Locale.ROOT);
        currentTab = TAB_GROUPS;
        render();
        if (cloud != null && cloud.isSignedIn()) acceptPendingGroupInvite();
        else Toast.makeText(this, "Sign in with Google and EarnTime will join this group automatically.", Toast.LENGTH_LONG).show();
    }

    private void acceptPendingGroupInvite() {
        if (pendingInviteCode.isEmpty() || cloud == null || !cloud.isSignedIn()
                || inviteJoinInFlight || cloudExecutor == null || cloudExecutor.isShutdown()) return;
        if (groupLoading) {
            uiHandler.postDelayed(this::acceptPendingGroupInvite, 350L);
            return;
        }
        String code = pendingInviteCode;
        inviteJoinInFlight = true;
        groupLoading = true;
        currentTab = TAB_GROUPS;
        render();
        cloudExecutor.execute(() -> {
            try {
                cloud.joinPrivateGroup(code);
                runOnUiThread(() -> {
                    inviteJoinInFlight = false;
                    groupLoading = false;
                    pendingInviteCode = "";
                    Toast.makeText(this, "You joined the EarnTime group!", Toast.LENGTH_LONG).show();
                    render();
                    refreshGroups();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    inviteJoinInFlight = false;
                    groupLoading = false;
                    render();
                    if (isDatabaseSchemaError(conciseError(error))) {
                        reportCloudError(error, "Could not join this group");
                    } else {
                        showCloudError("Could not join this group: " + conciseError(error)
                                + ". The invite is still available in Groups.");
                    }
                });
            }
        });
    }

    private void syncSharedAppsToGroups() {
        if (cloud == null || store == null || !cloud.isConfigured() || !cloud.isSignedIn()
                || cloudExecutor == null || cloudExecutor.isShutdown()
                || !store.canSyncWithAccount(cloud.userId()) || joinedGroups.length() == 0) return;
        if (groupAppsSyncInFlight) {
            groupAppsSyncRetryRequested = true;
            return;
        }
        JSONArray apps;
        try {
            apps = store.sharesGroupApps(cloud.userId()) ? store.exportGroupShareableApps() : new JSONArray();
        } catch (Exception error) {
            return;
        }
        JSONArray memberships = joinedGroups;
        groupAppsSyncInFlight = true;
        cloudExecutor.execute(() -> {
            String failure = "";
            for (int i = 0; i < memberships.length(); i++) {
                JSONObject membership = memberships.optJSONObject(i);
                if (membership == null) continue;
                String groupId = membership.optString("group_id", "");
                if (groupId.isEmpty()) continue;
                try { cloud.syncGroupApps(groupId, apps); }
                catch (Exception error) { failure = conciseError(error); break; }
            }
            String errorMessage = failure;
            runOnUiThread(() -> {
                groupAppsSyncInFlight = false;
                boolean retry = groupAppsSyncRetryRequested;
                groupAppsSyncRetryRequested = false;
                if (!errorMessage.isEmpty() && TAB_GROUPS.equals(currentTab)) {
                    boolean missingSchema = isDatabaseSchemaError(errorMessage);
                    if (missingSchema) {
                        schemaSetupRequired = true;
                        accountSyncStatus = "Database setup needed — run supabase/schema.sql.";
                        render();
                    }
                    showCloudError(missingSchema ? databaseSetupMessage("App-category sharing", errorMessage)
                            : "Shared app categories could not sync: " + errorMessage);
                }
                if (retry) syncSharedAppsToGroups();
            });
        });
    }

    private void showCloudError(String message) {
        String safe = message == null || message.trim().isEmpty() ? "Please try again." : message;
        if (isDatabaseSchemaError(safe)) {
            if (isFinishing()) return;
            new AlertDialog.Builder(this)
                    .setTitle("Supabase database setup needed")
                    .setMessage(safe)
                    .setPositiveButton("Open setup SQL", (dialog, which) -> openSupabaseSchema())
                    .setNegativeButton("Close", null)
                    .show();
            return;
        }
        Toast.makeText(this, safe, Toast.LENGTH_LONG).show();
    }

    private void openSupabaseSchema() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(SUPABASE_SCHEMA_URL)));
        } catch (Exception error) {
            Toast.makeText(this, "Open supabase/schema.sql from the EarnTime repository, then run it in Supabase SQL Editor.", Toast.LENGTH_LONG).show();
        }
    }

    private String escapeHtml(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private void renderOfflineAllowance(LinearLayout page) {
        LinearLayout card = panel();
        card.setOrientation(LinearLayout.VERTICAL);
        card.addView(text("OFFLINE SPENDING ALLOWANCE", 10, mint, true));
        TextView explanation = text("This device can spend only its reserved minutes while offline. The default target is 5 minutes; change it in 5-minute steps. Releasing, transferring, or topping up the reserve happens only when this device reconnects, and only from the shared wallet's unreserved time.", 12, muted, false);
        LinearLayout.LayoutParams explanationLp = wrap(); explanationLp.topMargin = dp(7); card.addView(explanation, explanationLp);

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams controlsLp = matchHeight(dp(48)); controlsLp.topMargin = dp(9); card.addView(controls, controlsLp);
        TextView label = text("TARGET", 10, muted, true);
        controls.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));
        Button minus = smallStepButton("−");
        controls.addView(minus, new LinearLayout.LayoutParams(dp(40), dp(38)));
        TextView value = text(store.offlineAllowanceTargetMinutes() + " min", 14, white, true);
        value.setGravity(Gravity.CENTER);
        controls.addView(value, new LinearLayout.LayoutParams(dp(82), -2));
        Button plus = smallStepButton("+");
        controls.addView(plus, new LinearLayout.LayoutParams(dp(40), dp(38)));
        minus.setContentDescription("Reduce offline reserve by five minutes");
        plus.setContentDescription("Increase offline reserve by five minutes");
        minus.setOnClickListener(v -> {
            int next = Math.max(0, store.offlineAllowanceTargetMinutes() - 5);
            store.setOfflineAllowanceTargetMinutes(next);
            value.setText(next + " min");
        });
        plus.setOnClickListener(v -> {
            int next = Math.min(120, store.offlineAllowanceTargetMinutes() + 5);
            store.setOfflineAllowanceTargetMinutes(next);
            value.setText(next + " min");
        });

        TextView reserve = text("Currently reserved here  ·  " + EarnTimeStore.formatDuration(store.deviceReservedMs()), 12,
                store.sharedWalletActive() ? mint : gold, true);
        LinearLayout.LayoutParams reserveLp = wrap(); reserveLp.topMargin = dp(6); card.addView(reserve, reserveLp);
        Button sync = pillButton(cloud != null && cloud.isSignedIn()
                ? "Sync & update this reserve" : "Sign in to reserve shared time", surfaceLight);
        LinearLayout.LayoutParams syncLp = wrap(); syncLp.topMargin = dp(9); card.addView(sync, syncLp);
        sync.setEnabled(cloud != null && cloud.isConfigured() && cloud.isSignedIn());
        sync.setOnClickListener(v -> syncSharedAccount(true));
        LinearLayout.LayoutParams cardLp = match(); cardLp.bottomMargin = dp(14); page.addView(card, cardLp);
    }

    private void renderSettings(LinearLayout page) {
        page.addView(text("PERSONALIZE", 11, mint, true));
        TextView title = text("Your rules.\nYour rhythm.", 29, white, true);
        LinearLayout.LayoutParams titleLp = wrap(); titleLp.topMargin = dp(5); page.addView(title, titleLp);
        TextView subtitle = text("Tune how study time turns into a well-earned break.", 14, muted, false);
        LinearLayout.LayoutParams subtitleLp = wrap(); subtitleLp.topMargin = dp(6); subtitleLp.bottomMargin = dp(16); page.addView(subtitle, subtitleLp);

        draftStudyMinutes = store.ratioStudyMinutes();
        draftBreakMinutes = store.ratioBreakMinutes();
        LinearLayout ratioCard = gradientPanel(new int[]{Color.rgb(27, 51, 61), Color.rgb(25, 33, 55)}, 25);
        ratioCard.setOrientation(LinearLayout.VERTICAL);
        ratioCard.addView(text("EARNING RATIO", 10, mint, true));
        TextView current = text("Current: " + store.ratioStudyMinutes() + "m study  →  " + store.ratioBreakMinutes() + "m break", 16, white, true);
        LinearLayout.LayoutParams currentLp = wrap(); currentLp.topMargin = dp(8); ratioCard.addView(current, currentLp);
        TextView ratioHelp = text("Choose how much focused time earns each break. More generous earning rates cost 10 minutes after first setup; stricter rates are free.", 12, muted, false);
        LinearLayout.LayoutParams ratioHelpLp = wrap(); ratioHelpLp.topMargin = dp(5); ratioCard.addView(ratioHelp, ratioHelpLp);

        draftStudyValue = text(draftStudyMinutes + " min", 16, white, true);
        draftBreakValue = text(draftBreakMinutes + " min", 16, white, true);
        ratioCard.addView(stepper("STUDY REQUIRED", draftStudyValue, -15, 15));
        ratioCard.addView(stepper("BREAK EARNED", draftBreakValue, -1, 1));
        ratioPreview = text("", 12, mint, true);
        LinearLayout.LayoutParams previewLp = wrap(); previewLp.topMargin = dp(10); ratioCard.addView(ratioPreview, previewLp);
        saveRatioButton = pillButton("Save ratio", mint);
        LinearLayout.LayoutParams saveLp = matchHeight(dp(48)); saveLp.topMargin = dp(12); ratioCard.addView(saveRatioButton, saveLp);
        saveRatioButton.setOnClickListener(v -> saveRatio());
        LinearLayout.LayoutParams ratioCardLp = match(); ratioCardLp.bottomMargin = dp(14); page.addView(ratioCard, ratioCardLp);
        updateRatioPreview();
        renderOfflineAllowance(page);

        LinearLayout access = panel();
        LinearLayout.LayoutParams accessLp = match(); accessLp.bottomMargin = dp(13); page.addView(access, accessLp);
        boolean enabled = isAccessibilityEnabled();
        access.addView(text("APP MONITORING", 10, muted, true));
        TextView accessStatus = text(enabled ? "Enabled" : "Not enabled", 18, enabled ? mint : gold, true);
        LinearLayout.LayoutParams statusLp = wrap(); statusLp.topMargin = dp(7); access.addView(accessStatus, statusLp);
        TextView accessDescription = text(enabled
                ? "The timer counts only while this access and the EarnTime tracking switch are both on. In YouTube only, EarnTime checks UI labels to detect Home and guide you to Search; screen text is never stored or sent."
                : "Tracking and blocking stay paused until you grant this access and turn the EarnTime switch on. In YouTube only, labels are checked transiently to detect Home; screen text is never stored or sent.", 12, muted, false);
        LinearLayout.LayoutParams descLp = wrap(); descLp.topMargin = dp(5); access.addView(accessDescription, descLp);
        Button accessButton = pillButton("Review Android access", surfaceLight);
        LinearLayout.LayoutParams accessButtonLp = wrap(); accessButtonLp.topMargin = dp(10); access.addView(accessButton, accessButtonLp);
        accessButton.setOnClickListener(v -> showAccessDisclosure());

        LinearLayout policy = panel();
        LinearLayout.LayoutParams policyLp = match(); policyLp.bottomMargin = dp(15); page.addView(policy, policyLp);
        policy.addView(text("PRIVACY & PROTECTION", 10, muted, true));
        TextView privacy = text("Without sign-in, your rules, balance, earning ratio and progress stay on this device. If you choose Google sign-in, EarnTime keeps one shared break-time wallet and combines idempotent focus activity in your configured Supabase account. Each device reserves its own offline spending allowance; an allowance changes or transfers only when that device reconnects. This device's rules, ratio and progress are backed up separately so one device cannot overwrite another device's activity or wallet. If you opt in under Groups, members can see app names marked Productive or Half-unproductive; per-app time, Unproductive apps, screen content, and Accessibility labels are never shared. Android permissions are not copied to a new install and must be granted again.", 12, muted, false);
        LinearLayout.LayoutParams privacyLp = wrap(); privacyLp.topMargin = dp(7); policy.addView(privacy, privacyLp);

        LinearLayout updates = panel();
        LinearLayout.LayoutParams updatesLp = match(); updatesLp.bottomMargin = dp(14); page.addView(updates, updatesLp);
        updates.addView(text("APP UPDATES", 10, muted, true));
        TextView updateDescription = text("EarnTime checks this project's signed update feed automatically. Android will ask you to approve an install; updates are never installed silently.", 12, muted, false);
        LinearLayout.LayoutParams updateDescriptionLp = wrap(); updateDescriptionLp.topMargin = dp(6); updates.addView(updateDescription, updateDescriptionLp);
        Button checkUpdates = pillButton("Check for updates", surfaceLight);
        LinearLayout.LayoutParams checkUpdatesLp = wrap(); checkUpdatesLp.topMargin = dp(9); updates.addView(checkUpdates, checkUpdatesLp);
        checkUpdates.setOnClickListener(v -> checkForAppUpdate(true));

        TextView version = text("EarnTime Android  ·  v" + getVersionName(), 11, muted, false);
        version.setGravity(Gravity.CENTER);
        page.addView(version);
    }

    private LinearLayout stepper(String label, TextView value, int decrement, int increment) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(13), 0, dp(4));
        LinearLayout labelBox = new LinearLayout(this); labelBox.setOrientation(LinearLayout.VERTICAL);
        labelBox.addView(text(label, 9, muted, true));
        row.addView(labelBox, new LinearLayout.LayoutParams(0, -2, 1f));
        Button minus = smallStepButton("−");
        row.addView(minus, new LinearLayout.LayoutParams(dp(40), dp(38)));
        value.setGravity(Gravity.CENTER);
        row.addView(value, new LinearLayout.LayoutParams(dp(70), -2));
        Button plus = smallStepButton("+");
        row.addView(plus, new LinearLayout.LayoutParams(dp(40), dp(38)));
        minus.setOnClickListener(v -> {
            if ("STUDY REQUIRED".equals(label)) draftStudyMinutes = Math.max(15, draftStudyMinutes + decrement);
            else draftBreakMinutes = Math.max(1, draftBreakMinutes + decrement);
            updateRatioDraftValues();
        });
        plus.setOnClickListener(v -> {
            if ("STUDY REQUIRED".equals(label)) draftStudyMinutes = Math.min(180, draftStudyMinutes + increment);
            else draftBreakMinutes = Math.min(30, draftBreakMinutes + increment);
            updateRatioDraftValues();
        });
        return row;
    }

    private void updateRatioDraftValues() {
        if (draftStudyValue != null) draftStudyValue.setText(draftStudyMinutes + " min");
        if (draftBreakValue != null) draftBreakValue.setText(draftBreakMinutes + " min");
        updateRatioPreview();
    }

    private boolean ratioIsMoreGenerous() {
        return (long) draftBreakMinutes * store.ratioStudyMinutes()
                > (long) store.ratioBreakMinutes() * draftStudyMinutes;
    }

    private void updateRatioPreview() {
        if (ratioPreview == null || saveRatioButton == null) return;
        boolean unchanged = draftStudyMinutes == store.ratioStudyMinutes()
                && draftBreakMinutes == store.ratioBreakMinutes();
        ratioPreview.setText("Preview  ·  " + draftStudyMinutes + "m study earns " + draftBreakMinutes + "m");
        if (unchanged) {
            saveRatioButton.setText("Ratio is up to date"); saveRatioButton.setEnabled(false);
        } else {
            saveRatioButton.setEnabled(true);
            boolean charged = store.setupComplete() && ratioIsMoreGenerous();
            saveRatioButton.setText(charged ? "Apply change  ·  spend 10 min" : "Apply change  ·  free");
        }
    }

    private void saveRatio() {
        int result = store.updateEarnRatio(draftStudyMinutes, draftBreakMinutes, SystemClock.elapsedRealtime());
        if (result == EarnTimeStore.RATIO_NEEDS_BALANCE) {
            Toast.makeText(this, "Earn 10 available minutes before making the ratio more generous.", Toast.LENGTH_LONG).show();
            return;
        }
        if (result == EarnTimeStore.RATIO_UNCHANGED) return;
        Toast.makeText(this, "Earn ratio updated", Toast.LENGTH_SHORT).show();
        syncSharedAccount(true);
        render();
    }

    private void checkForAppUpdate(boolean manual) {
        if (updateCheckInFlight || cloudExecutor == null || cloudExecutor.isShutdown()) {
            if (manual) Toast.makeText(this, "An update check is already running.", Toast.LENGTH_SHORT).show();
            return;
        }
        updateCheckInFlight = true;
        if (manual) Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show();
        cloudExecutor.execute(() -> {
            AppUpdater.UpdateInfo update = null;
            Exception failure = null;
            try { update = AppUpdater.check(this); }
            catch (Exception error) { failure = error; }
            AppUpdater.UpdateInfo result = update;
            Exception error = failure;
            runOnUiThread(() -> {
                updateCheckInFlight = false;
                if (isFinishing()) return;
                if (result != null) showAvailableUpdate(result);
                else if (manual) Toast.makeText(this, error == null ? "You're on the latest version." : "Could not check for updates. Check your connection and try again.", Toast.LENGTH_LONG).show();
            });
        });
    }

    private void showAvailableUpdate(AppUpdater.UpdateInfo update) {
        new AlertDialog.Builder(this)
                .setTitle("EarnTime " + update.versionName + " is ready")
                .setMessage("An update is available. EarnTime will download it, verify the file, then Android will ask you to approve installation. Nothing installs silently.")
                .setPositiveButton("Download & install", (dialog, which) -> downloadAndInstall(update))
                .setNegativeButton("Later", null)
                .show();
    }

    private void downloadAndInstall(AppUpdater.UpdateInfo update) {
        if (cloudExecutor == null || cloudExecutor.isShutdown()) return;
        Toast.makeText(this, "Downloading and verifying EarnTime…", Toast.LENGTH_LONG).show();
        cloudExecutor.execute(() -> {
            try {
                File apk = AppUpdater.download(this, update);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    getSharedPreferences("earntime_update_state", MODE_PRIVATE).edit()
                            .putString("pending_install_path", apk.getAbsolutePath()).apply();
                    resumePendingUpdateInstall();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (!isFinishing()) new AlertDialog.Builder(this).setTitle("Update download failed")
                            .setMessage(error.getMessage() == null ? "Check your connection and try again." : error.getMessage())
                            .setPositiveButton("OK", null).show();
                });
            }
        });
    }

    private boolean resumePendingUpdateInstall() {
        android.content.SharedPreferences prefs = getSharedPreferences("earntime_update_state", MODE_PRIVATE);
        String path = prefs.getString("pending_install_path", "");
        if (path.isEmpty()) return false;
        File apk = new File(path);
        if (!apk.isFile()) { prefs.edit().remove("pending_install_path").apply(); return false; }
        if (!getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this).setTitle("Allow EarnTime to update")
                    .setMessage("Android needs your approval before EarnTime can start an APK update. Allow installs for EarnTime in the next screen, then return here.")
                    .setPositiveButton("Open Android settings", (dialog, which) -> {
                        Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(settings);
                    }).setNegativeButton("Not now", (dialog, which) -> prefs.edit().remove("pending_install_path").apply()).show();
            return true;
        }
        try {
            Uri contentUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apk);
            Intent install = new Intent(Intent.ACTION_INSTALL_PACKAGE);
            install.setDataAndType(contentUri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            prefs.edit().remove("pending_install_path").apply();
            startActivity(install);
            return true;
        } catch (Exception error) {
            Toast.makeText(this, "Android could not open the installer. Check the app-install permission in Settings.", Toast.LENGTH_LONG).show();
            return true;
        }
    }

    private void showMilestoneCelebration(int hours) {
        milestoneDialogVisible = true;
        int bonusMinutes;
        int bonusXp;
        if (hours == 50) { bonusMinutes = 15; bonusXp = 50; }
        else if (hours == 100) { bonusMinutes = 30; bonusXp = 100; }
        else if (hours == 200) { bonusMinutes = 60; bonusXp = 200; }
        else if (hours == 500) { bonusMinutes = 120; bonusXp = 500; }
        else { bonusMinutes = 240; bonusXp = 1000; }
        new AlertDialog.Builder(this)
                .setTitle("Amazing — " + hours + " hours on!")
                .setMessage("You kept EarnTime on for " + hours + " hours. That's a serious commitment to your goals.\n\nMilestone reward: " + bonusMinutes + " bonus break minutes and " + bonusXp + " XP. Keep the momentum going!")
                .setPositiveButton("Claim celebration", (dialog, which) -> {
                    milestoneDialogVisible = false;
                    updateLiveValues();
                })
                .setOnCancelListener(dialog -> milestoneDialogVisible = false)
                .show();
    }

    private void updateLiveValues() {
        if (store == null) return;
        String balance = EarnTimeStore.formatDuration(store.displayBalanceMs());
        if (balanceValue != null) balanceValue.setText(balance);
        if (walletAvailabilityValue != null) walletAvailabilityValue.setText(walletAvailabilityText());
        if (balanceRing != null) balanceRing.setValue(store.displayBalanceMs());
        if (categoryBalanceValue != null) categoryBalanceValue.setText("WALLET  ·  " + balance);
        if (trackingTimeValue != null) trackingTimeValue.setText(EarnTimeStore.formatDuration(store.displayTrackingTimeMs()));
        if (nextMilestoneValue != null) {
            int next = store.nextTrackingMilestoneHours();
            nextMilestoneValue.setText(next == 0 ? "All celebrations unlocked — amazing work!"
                    : "Next celebration: " + next + " hours  ·  earn bonus time + XP");
        }
        if (todayValue != null) todayValue.setText(EarnTimeStore.formatDuration(store.todayStudyMs()));
        if (streakValue != null) streakValue.setText(store.streak() + " days");
        if (xpValue != null) {
            int xpWithinLevel = (int) (store.xp() % 60);
            if (TAB_INSIGHTS.equals(currentTab)) xpValue.setText((60 - xpWithinLevel) + " XP to Level " + (2 + store.xp() / 60));
            else xpValue.setText("Lv " + (1 + store.xp() / 60));
        }
        if (dailyProgress != null) dailyProgress.setFraction(Math.min(1f, store.todayStudyMs() / (60f * 60_000f)));
        if (dailyProgressText != null) dailyProgressText.setText(goalText());
        if (cloud != null && cloud.isConfigured() && cloud.isSignedIn()) syncSharedAccount(false);
    }

    private LinearLayout buildBottomNavigation() {
        LinearLayout outer = new LinearLayout(this);
        outer.setPadding(dp(13), dp(8), dp(13), dp(10));
        outer.setGravity(Gravity.CENTER);
        outer.setBackgroundColor(bg);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(5), dp(5), dp(5), dp(5));
        bar.setBackground(surfaceDrawable(Color.rgb(18, 26, 41), 24));
        String[] tabs = {TAB_HOME, TAB_APPS, TAB_INSIGHTS, TAB_GROUPS, TAB_SETTINGS};
        String[] labels = {"Home", "Apps", "Insights", "Groups", "Settings"};
        for (int i = 0; i < tabs.length; i++) {
            final String tab = tabs[i];
            boolean selected = tab.equals(currentTab);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL); item.setGravity(Gravity.CENTER);
            item.setPadding(dp(4), dp(7), dp(4), dp(6));
            if (selected) item.setBackground(surfaceDrawable(Color.rgb(37, 55, 74), 18));
            BottomTabIcon icon = new BottomTabIcon(this, tabs[i], selected ? mint : muted);
            item.addView(icon, new LinearLayout.LayoutParams(dp(22), dp(22)));
            TextView label = text(labels[i], 10, selected ? white : muted, selected);
            label.setGravity(Gravity.CENTER); label.setPadding(0, dp(2), 0, 0); item.addView(label);
            item.setContentDescription(labels[i]);
            item.setClickable(true); item.setFocusable(true);
            item.setOnClickListener(v -> {
                item.animate().scaleX(0.96f).scaleY(0.96f).setDuration(70L)
                        .withEndAction(() -> item.animate().scaleX(1f).scaleY(1f).setDuration(90L).start()).start();
                goTo(tab);
            });
            bar.addView(item, new LinearLayout.LayoutParams(0, dp(55), 1f));
        }
        outer.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        return outer;
    }

    private LinearLayout quickButton(String label, String icon, Runnable action) {
        LinearLayout item = new LinearLayout(this); item.setGravity(Gravity.CENTER);
        item.setBackground(surfaceDrawable(surfaceLight, 16));
        TextView t = text(icon + "   " + label, 13, white, true); t.setGravity(Gravity.CENTER); item.addView(t);
        item.setOnClickListener(v -> action.run()); return item;
    }

    private String nextCategory(String current) {
        if (EarnTimeStore.PRODUCTIVE.equals(current)) return EarnTimeStore.UNPRODUCTIVE;
        if (EarnTimeStore.UNPRODUCTIVE.equals(current)) return EarnTimeStore.HALF;
        if (EarnTimeStore.HALF.equals(current)) return EarnTimeStore.UNMENTIONED;
        return EarnTimeStore.PRODUCTIVE;
    }

    private int permissiveness(String category) {
        if (EarnTimeStore.UNPRODUCTIVE.equals(category)) return 0;
        if (EarnTimeStore.HALF.equals(category)) return 1;
        if (EarnTimeStore.PRODUCTIVE.equals(category)) return 2;
        return 3;
    }

    private String categoryLabel(String category) {
        if (EarnTimeStore.PRODUCTIVE.equals(category)) return "Productive";
        if (EarnTimeStore.UNPRODUCTIVE.equals(category)) return "Unproductive";
        if (EarnTimeStore.HALF.equals(category)) return "Half-unproductive";
        return "Unmentioned";
    }

    private int categoryTint(String category) {
        if (EarnTimeStore.PRODUCTIVE.equals(category)) return Color.rgb(35, 75, 74);
        if (EarnTimeStore.UNPRODUCTIVE.equals(category)) return Color.rgb(75, 47, 57);
        if (EarnTimeStore.HALF.equals(category)) return Color.rgb(74, 61, 38);
        return surfaceLight;
    }

    private List<ApplicationInfo> getLaunchableApps() {
        List<ApplicationInfo> result = new ArrayList<>();
        PackageManager pm = getPackageManager();
        for (ApplicationInfo info : pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
            if (!info.packageName.equals(getPackageName()) && pm.getLaunchIntentForPackage(info.packageName) != null) result.add(info);
        }
        Collections.sort(result, new Comparator<ApplicationInfo>() {
            @Override public int compare(ApplicationInfo a, ApplicationInfo b) {
                return String.valueOf(pm.getApplicationLabel(a)).compareToIgnoreCase(String.valueOf(pm.getApplicationLabel(b)));
            }
        });
        return result;
    }

    private boolean isAccessibilityEnabled() {
        return EarnTimeStore.hasMonitoringPermission(this);
    }

    private void maybeShowAccessibilityRecoveryPrompt() {
        if (store == null) return;
        if (isAccessibilityEnabled()) {
            accessibilityRecoveryPromptShown = false;
            StudyInviteNotifications.clearAccessibilityRecoveryNotification(this);
            return;
        }
        if (!store.trackingEnabled() || accessibilityRecoveryPromptShown
                || accessibilityRecoveryDialogVisible || isFinishing()) return;
        accessibilityRecoveryPromptShown = true;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("EarnTime access needs restoring")
                .setMessage("Android Accessibility access for EarnTime is off. Time tracking and app blocking are paused until it is turned back on. Open Android Accessibility settings and enable EarnTime app time monitor. EarnTime cannot re-enable this access automatically; display-over-other-apps permission cannot replace it and is not required for EarnTime's accessibility overlay.")
                .setPositiveButton("Open Accessibility settings", (shown, which) -> {
                    try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                    catch (Exception ignored) { showCloudError("Android Accessibility settings could not be opened."); }
                })
                .setNegativeButton("Not now", null)
                .create();
        dialog.setOnDismissListener(shown -> accessibilityRecoveryDialogVisible = false);
        accessibilityRecoveryDialogVisible = true;
        dialog.show();
    }

    private void showAccessDisclosure() {
        new AlertDialog.Builder(this)
                .setTitle("Why EarnTime needs Accessibility")
                .setMessage("EarnTime needs this user-granted Accessibility service to identify the foreground app and show focus overlays. The timer will not count or block until you enable this access and turn EarnTime tracking on. In YouTube only, it checks accessibility labels and view IDs to recognize Home and guide you to Search. EarnTime does not collect passwords, capture screenshots, save page text, or send screen content off this device. If you choose Google sign-in, your shared break-time wallet and idempotent focus activity sync to your configured Supabase project; this device's rules and progress are stored separately, and its reserved offline allowance transfers only when it reconnects. Android displays a system permission warning for Accessibility, and Play Protect may separately warn about sideloaded apps. EarnTime cannot bypass Play Protect; do not disable it globally.")
                .setPositiveButton("Continue to Android Settings", (dialog, which) ->
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void goTo(String tab) {
        currentTab = tab;
        render();
        if (TAB_GROUPS.equals(tab)) {
            refreshGroups();
            uiHandler.postDelayed(this::maybePromptForStudyNotifications, 450L);
        }
    }

    private String getVersionName() {
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return version == null ? "1.0.16" : version;
        } catch (PackageManager.NameNotFoundException ignored) { return "1.0.16"; }
    }

    private Button smallStepButton(String label) {
        Button button = pillButton(label, surfaceLight); button.setTextSize(18); button.setPadding(0, 0, 0, 0);
        return button;
    }

    private Button pillButton(String label, int color) {
        Button button = new Button(this);
        button.setText(label); button.setAllCaps(false); button.setTextColor(white); button.setTextSize(12);
        button.setPadding(dp(14), dp(6), dp(14), dp(6)); button.setMinHeight(dp(42));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.argb(55, 255, 255, 255)),
                surfaceDrawable(color, 16), null));
        return button;
    }

    private LinearLayout panel() {
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(17), dp(16), dp(17), dp(16)); box.setElevation(dp(2));
        box.setBackground(surfaceDrawable(surface, 22)); return box;
    }

    private LinearLayout gradientPanel(int[] colors, int radius) {
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.HORIZONTAL);
        box.setPadding(dp(17), dp(16), dp(17), dp(16)); box.setElevation(dp(2));
        GradientDrawable drawable = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        drawable.setCornerRadius(dp(radius)); drawable.setStroke(dp(1), Color.rgb(47, 68, 86));
        box.setBackground(drawable); return box;
    }

    private GradientDrawable surfaceDrawable(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable(); drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        drawable.setStroke(dp(1), Color.rgb(39, 52, 72)); return drawable;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        if (bold) view.setTypeface(null, Typeface.BOLD); return view;
    }

    private LinearLayout.LayoutParams match() { return new LinearLayout.LayoutParams(-1, -2); }
    private LinearLayout.LayoutParams wrap() { return new LinearLayout.LayoutParams(-2, -2); }
    private LinearLayout.LayoutParams matchHeight(int height) { return new LinearLayout.LayoutParams(-1, height); }
    private int contentColumnWidthPx() {
        int widthPx = getResources().getDisplayMetrics().widthPixels;
        if (Build.VERSION.SDK_INT >= 30) {
            try { widthPx = getWindowManager().getCurrentWindowMetrics().getBounds().width(); }
            catch (Exception ignored) { }
        }
        return Math.max(dp(1), Math.min(widthPx, dp(760)));
    }

    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }

    /** Crisp vector-drawn bottom-bar icons avoid missing-glyph boxes on devices with limited symbol fonts. */
    private final class BottomTabIcon extends View {
        private final String type;
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int tint;
        BottomTabIcon(android.content.Context context, String type, int tint) {
            super(context); this.type = type; this.tint = tint;
            iconPaint.setStyle(Paint.Style.STROKE); iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND); iconPaint.setStrokeWidth(2f);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float scale = Math.min(getWidth(), getHeight()) / 24f;
            canvas.save(); canvas.translate((getWidth() - 24f * scale) / 2f, (getHeight() - 24f * scale) / 2f);
            canvas.scale(scale, scale); iconPaint.setColor(tint);
            Path path = new Path();
            if (TAB_HOME.equals(type)) {
                path.moveTo(3, 11); path.lineTo(12, 3.5f); path.lineTo(21, 11);
                path.moveTo(5.5f, 10); path.lineTo(5.5f, 20.5f); path.lineTo(18.5f, 20.5f); path.lineTo(18.5f, 10);
                path.moveTo(10, 20.5f); path.lineTo(10, 14.5f); path.lineTo(14, 14.5f); path.lineTo(14, 20.5f);
                canvas.drawPath(path, iconPaint);
            } else if (TAB_APPS.equals(type)) {
                canvas.drawRoundRect(3, 3, 10, 10, 1.5f, 1.5f, iconPaint);
                canvas.drawRoundRect(14, 3, 21, 10, 1.5f, 1.5f, iconPaint);
                canvas.drawRoundRect(3, 14, 10, 21, 1.5f, 1.5f, iconPaint);
                canvas.drawRoundRect(14, 14, 21, 21, 1.5f, 1.5f, iconPaint);
            } else if (TAB_INSIGHTS.equals(type)) {
                canvas.drawCircle(12, 12, 9, iconPaint);
                path.moveTo(12, 6); path.lineTo(12, 12); path.lineTo(16.5f, 14.5f); canvas.drawPath(path, iconPaint);
            } else if (TAB_GROUPS.equals(type)) {
                canvas.drawCircle(9, 8, 3.2f, iconPaint); canvas.drawCircle(17, 9, 2.6f, iconPaint);
                canvas.drawArc(2.5f, 12, 15.5f, 22, 190, 160, false, iconPaint);
                canvas.drawArc(12, 13, 22, 21.5f, 195, 145, false, iconPaint);
            } else {
                canvas.drawCircle(12, 12, 3.1f, iconPaint);
                canvas.drawCircle(12, 12, 8.1f, iconPaint);
                for (int i = 0; i < 8; i++) {
                    canvas.save(); canvas.rotate(i * 45f, 12, 12);
                    canvas.drawLine(12, 1.5f, 12, 4, iconPaint); canvas.drawLine(12, 20, 12, 22.5f, iconPaint);
                    canvas.restore();
                }
            }
            canvas.restore();
        }
    }

    private final class ProgressRing extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progress = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint large = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint small = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private long value;
        private final long max = 60L * 60_000L;
        private String caption = "LEFT";
        private final int tint;

        ProgressRing(android.content.Context context, int tint) {
            super(context); this.tint = tint;
            track.setStyle(Paint.Style.STROKE); track.setStrokeCap(Paint.Cap.ROUND); track.setColor(Color.rgb(70, 94, 106));
            progress.setStyle(Paint.Style.STROKE); progress.setStrokeCap(Paint.Cap.ROUND); progress.setColor(tint);
            large.setColor(white); large.setTextAlign(Paint.Align.CENTER); large.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            small.setColor(muted); small.setTextAlign(Paint.Align.CENTER); small.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        void setValue(long value) { this.value = value; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float stroke = dp(7); track.setStrokeWidth(stroke); progress.setStrokeWidth(stroke);
            float pad = stroke + dp(3); float cx = getWidth() / 2f, cy = getHeight() / 2f;
            bounds.set(pad, pad, getWidth() - pad, getHeight() - pad);
            canvas.drawArc(bounds, -90, 360, false, track);
            canvas.drawArc(bounds, -90, 360f * Math.min(1f, value / (float) max), false, progress);
            large.setTextSize(dp(17)); small.setTextSize(dp(8));
            canvas.drawText(EarnTimeStore.formatDuration(value), cx, cy + dp(2), large);
            canvas.drawText(caption, cx, cy + dp(17), small);
        }
    }

    private final class TimeRing extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progress = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private final int tint;
        private long value, max;
        private String caption;
        TimeRing(android.content.Context context, int tint) {
            super(context); this.tint = tint; track.setStyle(Paint.Style.STROKE); track.setColor(Color.rgb(54, 68, 90));
            progress.setStyle(Paint.Style.STROKE); progress.setStrokeCap(Paint.Cap.ROUND); progress.setColor(tint);
            label.setColor(white); label.setTextAlign(Paint.Align.CENTER); label.setTypeface(Typeface.DEFAULT_BOLD);
        }
        void setValue(long value, long max, String caption) { this.value = value; this.max = max; this.caption = caption; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas); float stroke = dp(6); track.setStrokeWidth(stroke); progress.setStrokeWidth(stroke);
            float pad = stroke + dp(2); bounds.set(pad, pad, getWidth() - pad, getHeight() - pad);
            canvas.drawArc(bounds, -90, 360, false, track);
            canvas.drawArc(bounds, -90, 360f * Math.min(1f, value / (float) Math.max(1L, max)), false, progress);
            label.setTextSize(dp(11)); canvas.drawText(Math.min(100, value * 100 / Math.max(1L, max)) + "%", getWidth() / 2f, getHeight() / 2f + dp(4), label);
        }
    }

    private final class ProgressLine extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float fraction;
        ProgressLine(android.content.Context context, int tint) {
            super(context); track.setColor(Color.rgb(43, 54, 72)); fill.setColor(tint);
        }
        void setFraction(float fraction) { this.fraction = Math.max(0f, Math.min(1f, fraction)); invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas); float radius = getHeight() / 2f;
            rect.set(0, 0, getWidth(), getHeight()); canvas.drawRoundRect(rect, radius, radius, track);
            rect.set(0, 0, Math.max(getHeight(), getWidth() * fraction), getHeight());
            canvas.drawRoundRect(rect, radius, radius, fill);
        }
    }
}
