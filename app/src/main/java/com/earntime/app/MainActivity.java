package com.earntime.app;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class MainActivity extends Activity {
    private EarnTimeStore store;
    private boolean showingApps;
    private final int navy = Color.rgb(13, 20, 36);
    private final int card = Color.rgb(25, 36, 57);
    private final int muted = Color.rgb(179, 193, 215);
    private final int accent = Color.rgb(117, 225, 181);

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = new EarnTimeStore(this);
        render();
    }

    @Override protected void onResume() { super.onResume(); if (store != null) render(); }

    private void render() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(22), dp(24), dp(22), dp(32));
        page.setBackgroundColor(navy);
        scroll.addView(page);
        setContentView(scroll);

        page.addView(text("EarnTime", 29, Color.WHITE, true));
        TextView strap = text("Study a little. Earn your break.", 15, muted, false);
        strap.setPadding(0, dp(5), 0, dp(20)); page.addView(strap);
        if (showingApps) renderApps(page); else renderDashboard(page);
    }

    private void renderDashboard(LinearLayout page) {
        LinearLayout balanceCard = panel();
        page.addView(balanceCard, matchWrap());
        balanceCard.addView(text("AVAILABLE SCREEN TIME", 12, muted, true));
        balanceCard.addView(text(EarnTimeStore.formatDuration(store.balance()), 40, Color.WHITE, true));
        balanceCard.addView(text("Study 60 minutes → earn 5 minutes", 14, accent, true));

        LinearLayout gameCard = panel();
        LinearLayout.LayoutParams gameLp = matchWrap(); gameLp.topMargin = dp(12); page.addView(gameCard, gameLp);
        gameCard.addView(text("YOUR STUDY JOURNEY", 12, muted, true));
        LinearLayout stats = new LinearLayout(this); stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setPadding(0, dp(12), 0, 0); gameCard.addView(stats);
        stats.addView(stat("TODAY", EarnTimeStore.formatDuration(store.todayStudyMs())), new LinearLayout.LayoutParams(0, -2, 1f));
        stats.addView(stat("STREAK", store.streak() + " days  🔥"), new LinearLayout.LayoutParams(0, -2, 1f));
        stats.addView(stat("XP / LEVEL", store.xp() + " XP · Lv " + (1 + store.xp() / 60)), new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout access = panel();
        LinearLayout.LayoutParams accessLp = matchWrap(); accessLp.topMargin = dp(12); page.addView(access, accessLp);
        access.addView(text("SCREEN-TIME ACCESS", 12, muted, true));
        boolean enabled = isAccessibilityEnabled();
        access.addView(text(enabled ? "Protection is on" : "Turn on app monitoring", 18,
                enabled ? accent : Color.rgb(255, 193, 120), true));
        TextView explanation = text(enabled
                ? "EarnTime watches which app is in front, not what you type or read."
                : "Enable the EarnTime accessibility service to count foreground app time and show blockers.", 14, muted, false);
        explanation.setPadding(0, dp(8), 0, dp(12)); access.addView(explanation);
        Button permission = button(enabled ? "Accessibility settings" : "Enable screen-time access");
        permission.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        access.addView(permission);

        Button rules = button("Set app categories");
        rules.setOnClickListener(v -> { showingApps = true; render(); });
        LinearLayout.LayoutParams ruleLp = matchWrap(); ruleLp.topMargin = dp(14); page.addView(rules, ruleLp);
        TextView policy = text("Unproductive apps use your balance and are covered at zero. Tightening rules is free; loosening an app rule after setup costs 10 minutes. Android cannot force-close another app, so EarnTime overlays the blocker instead.", 13, muted, false);
        policy.setPadding(dp(2), dp(16), dp(2), 0); page.addView(policy);
    }

    private TextView stat(String label, String value) {
        TextView view = text(label + "\n" + value, 13, Color.WHITE, true);
        view.setGravity(Gravity.CENTER_VERTICAL); return view;
    }

    private void renderApps(LinearLayout page) {
        Button back = button("‹  Back to dashboard");
        back.setOnClickListener(v -> { showingApps = false; render(); }); page.addView(back);
        TextView heading = text("App categories", 24, Color.WHITE, true);
        heading.setPadding(0, dp(20), 0, dp(5)); page.addView(heading);
        TextView help = text("Tap a category to cycle: Productive → Unproductive → Half-unproductive → Unmentioned. Unmentioned apps are ignored. Half-unproductive apps ask you to choose Study or Break each time.", 14, muted, false);
        help.setPadding(0, 0, 0, dp(12)); page.addView(help);
        if (!store.setupComplete()) {
            LinearLayout setupCard = panel(); page.addView(setupCard, matchWrap());
            setupCard.addView(text("First-time setup: choose app rules now. Initial rules are free. Later changes that loosen a rule cost 10 minutes; tightening stays free.", 14, Color.WHITE, false));
            Button finish = button("Finish first configuration");
            LinearLayout.LayoutParams finishLp = matchWrap(); finishLp.topMargin = dp(8); setupCard.addView(finish, finishLp);
            finish.setOnClickListener(v -> {
                store.finishSetup();
                Toast.makeText(this, "Setup saved. Future rule loosening costs 10 minutes.", Toast.LENGTH_LONG).show();
                render();
            });
        }

        LinearLayout rows = new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rowsLp = matchWrap(); rowsLp.topMargin = dp(12); page.addView(rows, rowsLp);
        for (ApplicationInfo info : getLaunchableApps()) {
            String pkg = info.packageName;
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(dp(12), dp(8), dp(8), dp(8));
            row.setBackgroundColor(card);
            LinearLayout.LayoutParams lp = matchWrap(); lp.bottomMargin = dp(7); rows.addView(row, lp);
            TextView name = text(String.valueOf(getPackageManager().getApplicationLabel(info)), 15, Color.WHITE, true);
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
            Button category = button(categoryLabel(store.category(pkg)));
            category.setTextSize(11); category.setMinHeight(dp(42));
            category.setOnClickListener(v -> {
                String next = nextCategory(store.category(pkg));
                if (!store.changeCategory(pkg, next)) {
                    Toast.makeText(this, "Need 10 available minutes to loosen this rule. Tighten another rule or study to earn more.", Toast.LENGTH_LONG).show();
                }
                render();
            });
            row.addView(category);
        }
        if (rows.getChildCount() == 0) rows.addView(text("No launchable apps found.", 15, muted, false));
    }

    private String nextCategory(String current) {
        if (EarnTimeStore.PRODUCTIVE.equals(current)) return EarnTimeStore.UNPRODUCTIVE;
        if (EarnTimeStore.UNPRODUCTIVE.equals(current)) return EarnTimeStore.HALF;
        if (EarnTimeStore.HALF.equals(current)) return EarnTimeStore.UNMENTIONED;
        return EarnTimeStore.PRODUCTIVE;
    }

    private String categoryLabel(String category) {
        if (EarnTimeStore.PRODUCTIVE.equals(category)) return "Productive";
        if (EarnTimeStore.UNPRODUCTIVE.equals(category)) return "Unproductive";
        if (EarnTimeStore.HALF.equals(category)) return "Half-unproductive";
        return "Unmentioned";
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
        AccessibilityManager manager = (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
        if (manager == null) return false;
        List<AccessibilityServiceInfo> services = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
        for (AccessibilityServiceInfo service : services) {
            if (service.getId() != null && service.getId().contains(getPackageName())) return true;
        }
        return false;
    }

    private LinearLayout panel() {
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(18), dp(18), dp(18)); box.setBackgroundColor(card); return box;
    }
    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        if (bold) view.setTypeface(null, Typeface.BOLD); return view;
    }
    private Button button(String label) {
        Button button = new Button(this); button.setText(label); button.setAllCaps(false);
        button.setTextColor(navy); button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(accent)); return button;
    }
    private LinearLayout.LayoutParams matchWrap() { return new LinearLayout.LayoutParams(-1, -2); }
    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }
}
